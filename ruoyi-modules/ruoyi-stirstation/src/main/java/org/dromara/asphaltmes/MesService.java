package org.dromara.asphaltmes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.dromara.asphaltmes.MesQueries.*;
import static org.dromara.asphaltmes.MesRules.require;

@Service
@RequiredArgsConstructor
class MesService {
    private static final ZoneId STATION_ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final MesQueries queries;
    private final RecipeDelivery deliveries;
    private final MesAlerts alerts;

    record BatchReceipt(String id, boolean duplicate, boolean processPass) {}

    @Transactional
    public String saveRecipe(MesInput.Actor actor, String id, MesInput.Recipe input) {
        String tenant = actor.tenant();
        if (id != null) {
            expect(recipe(tenant, id), "DRAFT", "仅草稿配合比可以修改");
        }
        String facility = facility(tenant, input.facilityId(), false);
        String mix = (String) queries.required("""
            SELECT hybridmateria_name name FROM stirstation_hybridmateria WHERE tenant_id=? AND id=?
            """, "混合料不存在", tenant, input.mixId()).get("name");
        require(mix != null && !mix.isBlank(), "混合料名称不能为空");
        var targets = new ArrayList<MesRules.Target>();
        for (var component : input.components()) {
            targets.add(new MesRules.Target(component.materialId(), material(tenant, component.materialId()),
                MesRules.bin(component.bin()), component.targetPct(), component.tolerancePct()));
        }
        MesRules.validateRecipe(targets, input.tempMin(), input.tempMax());
        String components = encode(targets);
        String code = input.code().strip();
        try {
            if (id == null) {
                String newId = newId();
                db.update("""
                    INSERT INTO asphalt_mes_recipe
                    (tenant_id,id,code,revision,facility_id,facility_name,mix_id,mix_name,temp_min,temp_max,components,
                     status,created_by,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,'DRAFT',?,?)
                    """, tenant, newId, code, input.revision(), input.facilityId(), facility, input.mixId(), mix,
                    input.tempMin(), input.tempMax(), components, actor.userId(), now());
                return newId;
            }
            db.update("""
                UPDATE asphalt_mes_recipe SET code=?,revision=?,facility_id=?,facility_name=?,mix_id=?,mix_name=?,
                  temp_min=?,temp_max=?,components=?,updated_by=?,updated_at=? WHERE tenant_id=? AND id=?
                """, code, input.revision(), input.facilityId(), facility, input.mixId(), mix,
                input.tempMin(), input.tempMax(), components, actor.userId(), now(), tenant, id);
            return id;
        } catch (DuplicateKeyException e) {
            throw new ServiceException("同一设备下的配合比编号及版本已存在");
        }
    }

    @Transactional
    public void publish(MesInput.Actor actor, String id) {
        var recipe = recipe(actor.tenant(), id);
        expect(recipe, "DRAFT", "仅草稿配合比可以发布");
        require(number(recipe, "created_by") != actor.userId()
            && (recipe.get("updated_by") == null || number(recipe, "updated_by") != actor.userId()),
            "请由不同于编制人和最后修改人的审核员发布配合比");
        db.update("""
            UPDATE asphalt_mes_recipe SET status='ACTIVE',published_by=?,published_at=? WHERE tenant_id=? AND id=?
            """, actor.userId(), now(), actor.tenant(), id);
    }

    @Transactional
    public void retire(MesInput.Actor actor, String id) {
        expect(recipe(actor.tenant(), id), "ACTIVE", "仅已发布的配合比可以停用");
        db.update("""
            UPDATE asphalt_mes_recipe SET status='RETIRED',retired_by=?,retired_at=? WHERE tenant_id=? AND id=?
            """, actor.userId(), now(), actor.tenant(), id);
    }

    @Transactional
    public String createTask(MesInput.Actor actor, MesInput.Plan input) {
        require(input.plannedAt().getYear() >= 2000 && input.plannedAt().getYear() < 2100, "计划日期超出范围");
        var recipe = recipe(actor.tenant(), input.recipeId().toString());
        expect(recipe, "ACTIVE", "请选择已发布的配合比版本");
        String id = newId();
        try {
            db.update("""
                INSERT INTO asphalt_mes_task
                (tenant_id,id,order_no,customer,project,destination,recipe_id,facility_id,planned_at,planned_kg,
                 status,created_by,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,'PLANNED',?,?)
                """, actor.tenant(), id, input.orderNo().strip(), input.customer().strip(), input.project().strip(),
                input.destination().strip(), input.recipeId().toString(), number(recipe, "facility_id"),
                input.plannedAt(), input.plannedKg(), actor.userId(), now());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("生产单号已存在");
        }
        return id;
    }

    @Transactional
    public void startTask(MesInput.Actor actor, String id) {
        String tenant = actor.tenant();
        long line = number(queries.required("SELECT facility_id FROM asphalt_mes_task WHERE tenant_id=? AND id=?",
            "生产任务不存在", tenant, id), "facility_id");
        facility(tenant, line, true);
        var task = task(tenant, id);
        expect(task, "PLANNED", "仅已排产任务可以开工");
        expect(recipe(tenant, (String) task.get("recipe_id")), "ACTIVE", "配合比已停用，请重新排产");
        deliveries.requireConfirmed(tenant, line, (String) task.get("recipe_id"));
        try {
            db.update("""
                UPDATE asphalt_mes_task SET status='RUNNING',started_by=?,started_at=? WHERE tenant_id=? AND id=?
                """, actor.userId(), now(), tenant, id);
        } catch (DuplicateKeyException e) {
            throw new ServiceException("该设备已有生产中的任务");
        }
    }

    @Transactional
    public void endTask(MesInput.Actor actor, String id, boolean cancel, MesInput.Note note) {
        String tenant = actor.tenant();
        var task = task(tenant, id);
        String reason = note(note);
        if (cancel) {
            expect(task, "PLANNED", "仅已排产任务可以取消");
            require(!reason.isBlank(), "取消任务须注明原因");
        } else {
            expect(task, "RUNNING", "仅生产中任务可以完工");
            var totals = queries.totals(tenant, id);
            require(number(totals, "pending_count") == 0, "仍有未完成质检的盘次");
            require(number(totals, "open_tickets") == 0, "仍有未放行或未作废的磅单");
            if (decimal(totals, "unshipped_kg").signum() > 0 || decimal(totals, "rejected_kg").signum() > 0
                || decimal(totals, "produced_kg").compareTo(decimal(task, "planned_kg")) != 0) {
                require(!reason.isBlank(), "请录入计划差异、未发货混合料或不合格料的处置说明");
            }
        }
        db.update("""
            UPDATE asphalt_mes_task SET status=?,ended_by=?,ended_at=?,end_note=? WHERE tenant_id=? AND id=?
            """, cancel ? "CANCELLED" : "COMPLETED", actor.userId(), now(), reason, tenant, id);
    }

    @Transactional
    public BatchReceipt recordBatch(MesInput.Actor actor, String taskId, MesInput.Batch input, boolean device) {
        String tenant = actor.tenant();
        long line = number(queries.required("SELECT facility_id FROM asphalt_mes_task WHERE tenant_id=? AND id=?",
            "生产任务不存在", tenant, taskId), "facility_id");
        if (device) {
            queries.requireDevice(actor, line);
        }
        facility(tenant, line, true);
        var task = task(tenant, taskId);
        String source = device ? "DEVICE" : "MANUAL";
        LocalDateTime produced = input.producedAt().atZoneSameInstant(STATION_ZONE).toLocalDateTime()
            .truncatedTo(ChronoUnit.SECONDS);
        var weights = MesRules.readings(input.readings());
        String hash = hash(encode(List.of(taskId, input.batchNo().strip(), produced.toString(),
            input.outputKg().stripTrailingZeros(), input.temperature().stripTrailingZeros(), weights, source)));
        var existing = db.queryForList("""
            SELECT id,payload_hash,process_pass FROM asphalt_mes_batch
            WHERE tenant_id=? AND facility_id=? AND event_id=? FOR UPDATE
            """, tenant, line, input.eventId());
        if (!existing.isEmpty()) {
            var batch = existing.get(0);
            require(hash.equals(batch.get("payload_hash")), "事件编号已存在且报文内容不同");
            return new BatchReceipt((String) batch.get("id"), true, passed(batch.get("process_pass")));
        }
        expect(task, "RUNNING", "该任务当前不可录入盘次");
        require(!produced.isBefore(dateTime(task.get("started_at"))) && !produced.isAfter(now().plusMinutes(5)),
            "生产时间应在任务开工之后，且不得明显超出当前站点时间");
        BigDecimal actualTotal = weights.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        require(actualTotal.signum() > 0, "盘次投料总重量必须大于零");
        require(input.outputKg().subtract(actualTotal).abs()
            .compareTo(actualTotal.multiply(new BigDecimal("0.05"))) <= 0,
            "出料重量与各仓实称总重偏差超过 5%，请核对计量数据");
        var recipe = queries.required("""
            SELECT components,temp_min,temp_max FROM asphalt_mes_recipe WHERE tenant_id=? AND id=?
            """, "找不到任务的配合比版本", tenant, task.get("recipe_id"));
        List<MesRules.Target> targets = json.convertValue(recipe.get("components"),
            json.getTypeFactory().constructCollectionType(List.class, MesRules.Target.class));
        var check = MesRules.check(targets, weights, input.temperature(), decimal(recipe,"temp_min"), decimal(recipe,"temp_max"));
        String id = newId();
        try {
            db.update("""
                INSERT INTO asphalt_mes_batch
                (tenant_id,id,task_id,facility_id,event_id,batch_no,payload_hash,source,produced_at,output_kg,
                 temperature,readings,process_pass,created_by,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, tenant, id, taskId, line, input.eventId(), input.batchNo().strip(), hash, source, produced,
                input.outputKg(), input.temperature(), encode(check.readings()), check.processPass(), actor.userId(), now());
        } catch (DuplicateKeyException e) {
            var replay = db.queryForList("""
                SELECT id,payload_hash,process_pass FROM asphalt_mes_batch
                WHERE tenant_id=? AND facility_id=? AND event_id=?
                """, tenant, line, input.eventId());
            if (!replay.isEmpty()) {
                var batch = replay.get(0);
                require(hash.equals(batch.get("payload_hash")), "事件编号已存在且报文内容不同");
                return new BatchReceipt((String) batch.get("id"), true, passed(batch.get("process_pass")));
            }
            throw new ServiceException("该任务已存在相同盘号，请检查设备盘号和事件编号");
        }
        var consumption = new TreeMap<Long, BigDecimal>();
        var names = new HashMap<Long, String>();
        for (var reading : check.readings()) {
            consumption.merge(reading.materialId(), reading.actualKg(), BigDecimal::add);
            names.put(reading.materialId(), reading.materialName());
        }
        var config = alerts.config(tenant);
        for (var item : consumption.entrySet()) {
            if (item.getValue().signum() != 0) {
                db.queryForList("SELECT id FROM stirstation_materials WHERE tenant_id=? AND id=? FOR UPDATE", tenant, item.getKey());
                move(actor, item.getKey(), names.get(item.getKey()), item.getValue().negate(), id, "BATCH", id, null, null);
                BigDecimal balance = db.queryForObject(
                    "SELECT COALESCE(SUM(delta_kg),0) FROM asphalt_mes_stock WHERE tenant_id=? AND material_id=?",
                    BigDecimal.class, tenant, item.getKey());
                if (balance != null) {
                    if (!config.allowNegativeStock() && balance.signum() < 0) {
                        throw new ServiceException("原料「" + names.get(item.getKey()) + "」库存不足，站点已禁止负库存生产");
                    }
                    var th = alerts.threshold(tenant, item.getKey());
                    if (balance.signum() < 0 || (th.minKg().signum() > 0 && balance.compareTo(th.minKg()) <= 0)) {
                        String silo = th.siloName() == null ? "" : "（" + th.siloName() + "）";
                        alerts.raise(tenant, "LOW_STOCK", balance.signum() < 0 ? "HIGH" : "WARN", line,
                            "MATERIAL", String.valueOf(item.getKey()),
                            "原料库存预警：" + names.get(item.getKey()) + silo,
                            "当前账面余额 " + balance.stripTrailingZeros().toPlainString() + " kg，安全阈值 "
                                + th.minKg().stripTrailingZeros().toPlainString() + " kg");
                    }
                }
            }
        }
        if (!check.processPass()) {
            alerts.raise(tenant, "BATCH_DEVIATION", "HIGH", line, "BATCH", id,
                "盘次过程超限：" + task.get("order_no") + " / " + input.batchNo().strip(),
                "出料温度 " + input.temperature().stripTrailingZeros().toPlainString() + " ℃，请试验室核查并隔离处置");
        }
        return new BatchReceipt(id, false, check.processPass());
    }

    @Transactional
    public void inspect(MesInput.Actor actor, String taskId, String batchId, MesInput.Inspection input) {
        String tenant = actor.tenant();
        expect(task(tenant, taskId), "RUNNING", "仅生产中任务可以录入质检");
        saveInspection(actor, taskId, batchId, input.result(), input.sampleNo(), input.reportNo(),
            input.note(), input.attachmentUrl());
    }

    @Transactional
    public int inspectBatch(MesInput.Actor actor, String taskId, MesInput.BatchInspection input) {
        String tenant = actor.tenant();
        expect(task(tenant, taskId), "RUNNING", "仅生产中任务可以录入质检");
        var ids = new LinkedHashSet<>(input.batchIds());
        int count = 0;
        for (UUID batchId : ids) {
            saveInspection(actor, taskId, batchId.toString(), input.result(), input.sampleNo(),
                input.reportNo(), input.note(), input.attachmentUrl());
            count++;
        }
        return count;
    }

    private void saveInspection(MesInput.Actor actor, String taskId, String batchId, MesInput.Result result,
                                String sampleNo, String reportNo, String note, String attachmentUrl) {
        String tenant = actor.tenant();
        var batch = queries.required("""
            SELECT process_pass FROM asphalt_mes_batch WHERE tenant_id=? AND task_id=? AND id=?
            """, "盘次不存在", tenant, taskId, batchId);
        require(result != MesInput.Result.PASS || passed(batch.get("process_pass")),
            "过程实测超出发布配合比限值，禁止判为合格");
        String attachment = attachmentUrl == null || attachmentUrl.isBlank() ? null : attachmentUrl.strip();
        try {
            db.update("""
                INSERT INTO asphalt_mes_inspection (tenant_id,batch_id,result,sample_no,report_no,note,attachment_url,created_by,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, tenant, batchId, result.name(), sampleNo.strip(), reportNo.strip(),
                note.strip(), attachment, actor.userId(), now());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("盘次已有正式质检结论");
        }
    }

    @Transactional
    public String queue(MesInput.Actor actor, String taskId, MesInput.Ticket input) {
        String tenant = actor.tenant();
        expect(task(tenant, taskId), "RUNNING", "仅生产中任务可以调车");
        String id = newId();
        try {
            db.update("""
                INSERT INTO asphalt_mes_ticket (tenant_id,id,task_id,ticket_no,vehicle,driver,status,created_by,created_at)
                VALUES (?,?,?,?,?,?,'QUEUED',?,?)
                """, tenant, id, taskId, input.ticketNo().strip(), input.vehicle().strip().toUpperCase(Locale.ROOT),
                input.driver().strip(), actor.userId(), now());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("磅单编号已使用，或该车已有待处理磅单");
        }
        return id;
    }

    @Transactional
    public void weigh(MesInput.Actor actor, String taskId, String id, boolean gross, MesInput.Weight input) {
        var task = task(actor.tenant(), taskId);
        expect(task, "RUNNING", "仅生产中任务可以过磅");
        weigh(actor, ticket(actor.tenant(), taskId, id), gross, input.kg(), now(), null);
    }

    @Transactional
    public Map<String, Object> deviceWeight(MesInput.Actor actor, String taskId, String id, MesInput.DeviceWeight input) {
        var task = task(actor.tenant(), taskId);
        queries.requireDevice(actor, number(task, "facility_id"));
        var ticket = ticket(actor.tenant(), taskId, id);
        StationWeighing.verifyPlate(ticket, input.vehicle());
        boolean gross = input.stage() == MesInput.Stage.GROSS;
        String field = gross ? "gross" : "tare";
        LocalDateTime at = input.measuredAt().atZoneSameInstant(STATION_ZONE).toLocalDateTime()
            .truncatedTo(ChronoUnit.SECONDS);
        if (input.eventId().equals(ticket.get(field + "_event_id"))) {
            require(input.kg().compareTo(decimal(ticket, field + "_kg")) == 0
                    && at.equals(dateTime(ticket.get(field + "_at"))), "称重事件编号已存在且报文内容不同");
            return Map.of("id", id, "duplicate", true);
        }
        expect(task, "RUNNING", "仅生产中任务可以过磅");
        require(!at.isBefore(dateTime(ticket.get("created_at"))) && !at.isAfter(now().plusMinutes(5)), "称重时间超出磅单有效范围");
        if (gross && ticket.get("tare_at") != null) {
            require(!at.isBefore(dateTime(ticket.get("tare_at"))), "毛重时间不能早于皮重时间");
        }
        try {
            weigh(actor, ticket, gross, input.kg(), at, input.eventId());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("称重事件编号已用于其他磅单");
        }
        return Map.of("id", id, "duplicate", false);
    }

    private void weigh(MesInput.Actor actor, Map<String, Object> ticket, boolean gross, BigDecimal kg,
                       LocalDateTime at, String eventId) {
        if (gross) {
            expect(ticket, "TARED", "仅已录皮重且未录毛重的磅单可以登记毛重");
            BigDecimal net = kg.subtract(decimal(ticket, "tare_kg"));
            require(net.signum() > 0, "毛重必须大于皮重");
            db.update("""
                UPDATE asphalt_mes_ticket SET status='WEIGHED',gross_kg=?,net_kg=?,gross_by=?,gross_at=?,gross_event_id=?
                WHERE tenant_id=? AND id=?
                """, kg, net, actor.userId(), at, eventId, actor.tenant(), ticket.get("id"));
        } else {
            expect(ticket, "QUEUED", "仅排队中的磅单可以登记皮重");
            db.update("""
                UPDATE asphalt_mes_ticket SET status='TARED',tare_kg=?,tare_by=?,tare_at=?,tare_event_id=?
                WHERE tenant_id=? AND id=?
                """, kg, actor.userId(), at, eventId, actor.tenant(), ticket.get("id"));
        }
    }

    @Transactional
    public void release(MesInput.Actor actor, String taskId, String id, MesInput.Release input) {
        String tenant = actor.tenant();
        expect(task(tenant, taskId), "RUNNING", "仅生产中任务可以出厂放行");
        var ticket = ticket(tenant, taskId, id);
        expect(ticket, "WEIGHED", "需要完成皮重和毛重登记");
        var ids = new LinkedHashSet<>(input.batchIds());
        require(ids.size() == input.batchIds().size(), "盘次不可重复选择");
        var rows = queries.selectedBatches(tenant, taskId, ids);
        require(rows.size() == ids.size(), "只可选择本任务内过程合格且正式质检通过的盘次");
        var eligible = rows.stream().map(row -> new MesRules.Available((String) row.get("id"), decimal(row, "remaining_kg"))).toList();
        for (var item : MesRules.allocate(decimal(ticket, "net_kg"), eligible)) {
            db.update("INSERT INTO asphalt_mes_allocation (tenant_id,ticket_id,batch_id,allocated_kg) VALUES (?,?,?,?)",
                tenant, id, item.batchId(), item.kg());
        }
        db.update("""
            UPDATE asphalt_mes_ticket SET status='RELEASED',ended_by=?,ended_at=? WHERE tenant_id=? AND id=?
            """, actor.userId(), now(), tenant, id);
    }

    @Transactional
    public void cancelTicket(MesInput.Actor actor, String taskId, String id, MesInput.Note input) {
        String tenant = actor.tenant();
        expect(task(tenant, taskId), "RUNNING", "仅生产中任务可以作废磅单");
        var ticket = ticket(tenant, taskId, id);
        require(List.of("QUEUED", "TARED", "WEIGHED").contains(status(ticket)), "本磅单已结案");
        String note = note(input);
        require(!note.isBlank(), "作废必须注明原因");
        db.update("""
            UPDATE asphalt_mes_ticket SET status='CANCELLED',cancel_note=?,ended_by=?,ended_at=? WHERE tenant_id=? AND id=?
            """, note, actor.userId(), now(), tenant, id);
    }

    @Transactional
    public void bindDevice(MesInput.Actor actor, long facilityId, long userId) {
        String tenant = actor.tenant();
        facility(tenant, facilityId, false);
        queries.required("SELECT user_id FROM sys_user WHERE tenant_id=? AND user_id=? AND del_flag='0' AND status='0'",
            "本站点不存在该启用用户", tenant, userId);
        db.update("INSERT IGNORE INTO asphalt_mes_device_access (tenant_id,facility_id,user_id) VALUES (?,?,?)",
            tenant, facilityId, userId);
    }

    @Transactional
    public void unbindDevice(MesInput.Actor actor, long facilityId, long userId) {
        db.update("DELETE FROM asphalt_mes_device_access WHERE tenant_id=? AND facility_id=? AND user_id=?",
            actor.tenant(), facilityId, userId);
    }

    @Transactional
    public void stock(MesInput.Actor actor, MesInput.Movement input) {
        String name = lockMaterial(actor.tenant(), input.materialId());
        String supplier = input.supplier() == null ? "" : input.supplier().strip();
        String note = input.note() == null ? "" : input.note().strip();
        if (input.source() == MesInput.StockSource.RECEIPT) {
            require(input.deltaKg().signum() > 0 && !supplier.isBlank(), "进场必须填写供应商及正数净重");
        } else {
            require(input.deltaKg().signum() != 0 && !note.isBlank(), "盘点调整需填写非零差额和原因");
        }
        try {
            move(actor, input.materialId(), name, input.deltaKg(), input.referenceNo().strip(),
                input.source().name(), null, supplier, note);
        } catch (DuplicateKeyException e) {
            throw new ServiceException("同种原料已登记该单号");
        }
    }

    private void move(MesInput.Actor actor, long materialId, String name, BigDecimal kg, String reference,
                      String source, String batch, String supplier, String note) {
        db.update("""
            INSERT INTO asphalt_mes_stock
            (tenant_id,id,material_id,material_name,delta_kg,reference_no,source,batch_id,supplier,note,created_by,created_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            """, actor.tenant(), newId(), materialId, name, kg, reference, source, batch, supplier, note, actor.userId(), now());
    }

    Map<String, Object> task(String tenant, String id) {
        return queries.required("SELECT * FROM asphalt_mes_task WHERE tenant_id=? AND id=? FOR UPDATE",
            "生产任务不存在", tenant, id);
    }

    Map<String, Object> recipe(String tenant, String id) {
        return queries.required("SELECT * FROM asphalt_mes_recipe WHERE tenant_id=? AND id=? FOR UPDATE",
            "配合比不存在", tenant, id);
    }

    Map<String, Object> ticket(String tenant, String taskId, String id) {
        return queries.required("SELECT * FROM asphalt_mes_ticket WHERE tenant_id=? AND task_id=? AND id=? FOR UPDATE",
            "磅单不存在", tenant, taskId, id);
    }

    String lockMaterial(String tenant, long id) {
        var row = queries.required("""
            SELECT materials_name FROM stirstation_materials WHERE tenant_id=? AND id=? FOR UPDATE
            """, "原料不存在", tenant, id);
        String name = (String) row.get("materials_name");
        require(name != null && !name.isBlank(), "原料名称不能为空");
        return name;
    }

    private String material(String tenant, long id) {
        String name = (String) queries.required("""
            SELECT materials_name name FROM stirstation_materials WHERE tenant_id=? AND id=?
            """, "原料不存在", tenant, id).get("name");
        require(name != null && !name.isBlank(), "原料名称不能为空");
        return name;
    }

    private String facility(String tenant, long id, boolean lock) {
        String name = (String) queries.required("SELECT facility_name name FROM stirstation_facility WHERE tenant_id=? AND id=?"
            + (lock ? " FOR UPDATE" : ""), "设备不存在", tenant, id).get("name");
        require(name != null && !name.isBlank(), "设备名称不能为空");
        return name;
    }

    static void expect(Map<String, Object> row, String expected, String error) {
        require(expected.equals(status(row)), error);
    }

    private static String note(MesInput.Note input) {
        return input.note() == null ? "" : input.note().strip();
    }

    private static boolean passed(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() == 1;
    }

    static LocalDateTime dateTime(Object value) {
        return value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) value;
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    static LocalDateTime now() {
        return LocalDateTime.now(STATION_ZONE).truncatedTo(ChronoUnit.SECONDS);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("MES 数据序列化失败", e);
        }
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
