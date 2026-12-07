package org.dromara.asphaltmes;

import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

import static org.dromara.asphaltmes.MesQueries.*;
import static org.dromara.asphaltmes.MesRules.require;
import static org.dromara.asphaltmes.MesService.*;
import static org.dromara.asphaltmes.StationWeighing.contains;

@Service
@RequiredArgsConstructor
class StationOrders {
    private final JdbcTemplate db;
    private final MesQueries queries;
    private final MesService mes;
    private final StationWeighing weighing;

    MesQueries.Page orders(MesInput.Actor actor, String status, String search, int page) {
        String raw = search == null ? "" : search.strip();
        String term = contains(raw);
        return queries.page("""
            SELECT o.*,CAST(o.mix_id AS CHAR) mix_id_text,
              COALESCE((SELECT SUM(t.planned_kg) FROM asphalt_mes_order_task a JOIN asphalt_mes_task t
                 ON t.tenant_id=a.tenant_id AND t.id=a.task_id
                 WHERE a.tenant_id=o.tenant_id AND a.order_id=o.id AND t.status<>'CANCELLED'),0) scheduled_kg,
              COALESCE((SELECT SUM(w.net_kg) FROM asphalt_mes_order_task a JOIN asphalt_mes_ticket w
                 ON w.tenant_id=a.tenant_id AND w.task_id=a.task_id
                 WHERE a.tenant_id=o.tenant_id AND a.order_id=o.id AND w.status='RELEASED'),0) shipped_kg
            """, """
            FROM asphalt_mes_order o WHERE o.tenant_id=? AND (?='' OR o.status=?)
              AND (?='' OR o.order_no LIKE ? ESCAPE '\\\\' OR o.customer LIKE ? ESCAPE '\\\\' OR o.project LIKE ? ESCAPE '\\\\' OR o.contract_no LIKE ? ESCAPE '\\\\')
            """, "o.requested_at DESC,o.id", page, actor.tenant(), status, status, raw, term, term, term, term);
    }

    Map<String, Object> order(MesInput.Actor actor, String id) {
        var order = queries.required("SELECT * FROM asphalt_mes_order WHERE tenant_id=? AND id=?",
            "订单不存在", actor.tenant(), id);
        var tasks = queries.rows("""
            SELECT t.id,t.order_no,t.status,t.planned_kg,t.planned_at,r.facility_name,r.code recipe_code
            FROM asphalt_mes_order_task a JOIN asphalt_mes_task t ON t.tenant_id=a.tenant_id AND t.id=a.task_id
            JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
            WHERE a.tenant_id=? AND a.order_id=? ORDER BY t.planned_at,t.id
            """, actor.tenant(), id);
        return Map.of("order", order, "tasks", tasks);
    }

    @Transactional
    public String save(MesInput.Actor actor, String id, StationInput.Order input) {
        String tenant = actor.tenant();
        var mix = queries.required("SELECT hybridmateria_name FROM stirstation_hybridmateria WHERE tenant_id=? AND id=?",
            "混合料不存在", tenant, input.mixId());
        require(input.requestedAt().getYear() >= 2000 && input.requestedAt().getYear() < 2100, "预约时间超出范围");
        try {
            if (id == null) {
                String created = newId();
                db.update("""
                    INSERT INTO asphalt_mes_order (tenant_id,id,order_no,contract_no,customer,project,destination,mix_id,mix_name,
                      ordered_kg,requested_at,status,created_by,created_at,changed_by,changed_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,'BOOKED',?,?,?,?)
                    """, tenant, created, input.orderNo().strip(), input.contractNo(), input.customer().strip(), input.project().strip(),
                    input.destination().strip(), input.mixId(), mix.get("hybridmateria_name"), input.orderedKg(), input.requestedAt(),
                    actor.userId(), now(), actor.userId(), now());
                return created;
            }
            require(List.of("BOOKED","REJECTED").contains(status(lockedOrder(actor, id))), "仅预约订单和驳回订单可修改");
            db.update("""
                UPDATE asphalt_mes_order SET order_no=?,contract_no=?,customer=?,project=?,destination=?,mix_id=?,mix_name=?,
                  ordered_kg=?,requested_at=?,status='BOOKED',changed_by=?,changed_at=? WHERE tenant_id=? AND id=?
                """, input.orderNo().strip(), input.contractNo(), input.customer().strip(), input.project().strip(), input.destination().strip(),
                input.mixId(), mix.get("hybridmateria_name"), input.orderedKg(), input.requestedAt(), actor.userId(), now(), tenant, id);
            return id;
        } catch (DuplicateKeyException e) {
            throw new ServiceException("预约订单编号已存在");
        }
    }

    @Transactional
    public void submit(MesInput.Actor actor, String id) {
        require("BOOKED".equals(status(lockedOrder(actor, id))), "仅预约订单可提交");
        setOrder(actor, id, "SUBMITTED", null);
    }

    @Transactional
    public void review(MesInput.Actor actor, String id, StationInput.Review review) {
        var row = lockedOrder(actor, id);
        require("SUBMITTED".equals(status(row)), "仅待审订单可审核");
        require(number(row, "created_by") != actor.userId() && number(row, "changed_by") != actor.userId(),
            "订单创建人和提交人不能审核本单");
        setOrder(actor, id, decision(review, "APPROVED"), review.note().strip());
    }

    @Transactional
    public void close(MesInput.Actor actor, String id, boolean cancel, MesInput.Note input) {
        var row = lockedOrder(actor, id);
        String reason = reason(input);
        if (cancel) {
            require(List.of("BOOKED","SUBMITTED","REJECTED","APPROVED").contains(status(row)), "订单已结案");
        } else {
            require("APPROVED".equals(status(row)), "仅已审核订单可完成");
        }
        long active = db.queryForObject("""
            SELECT COUNT(*) FROM asphalt_mes_order_task a JOIN asphalt_mes_task t
              ON t.tenant_id=a.tenant_id AND t.id=a.task_id
            WHERE a.tenant_id=? AND a.order_id=? AND t.status IN ('PLANNED','RUNNING')
            """, Long.class, actor.tenant(), id);
        require(active == 0, "请先处理未完成的生产任务");
        if (cancel) {
            long completed = db.queryForObject("""
                SELECT COUNT(*) FROM asphalt_mes_order_task a JOIN asphalt_mes_task t
                  ON t.tenant_id=a.tenant_id AND t.id=a.task_id
                WHERE a.tenant_id=? AND a.order_id=? AND t.status='COMPLETED'
                """, Long.class, actor.tenant(), id);
            require(completed == 0, "已有完工任务，请使用订单完成并记录差异");
        }
        setOrder(actor, id, cancel ? "CANCELLED" : "COMPLETED", reason);
    }

    @Transactional
    public String schedule(MesInput.Actor actor, String id, StationInput.Schedule input) {
        var order = lockedOrder(actor, id);
        require("APPROVED".equals(status(order)), "仅审核通过的订单可排产");
        var recipe = mes.recipe(actor.tenant(), input.recipeId().toString());
        require(number(order, "mix_id") == number(recipe, "mix_id"), "配合比混合料与订单不一致");
        BigDecimal scheduled = db.queryForObject("""
            SELECT COALESCE(SUM(t.planned_kg),0) FROM asphalt_mes_order_task a
            JOIN asphalt_mes_task t ON t.tenant_id=a.tenant_id AND t.id=a.task_id
            WHERE a.tenant_id=? AND a.order_id=? AND t.status<>'CANCELLED'
            """, BigDecimal.class, actor.tenant(), id);
        require(scheduled.add(input.plannedKg()).compareTo(decimal(order, "ordered_kg")) <= 0, "排产量超出订单未分配量");
        String task = mes.createTask(actor, new MesInput.Plan(input.taskNo(), (String) order.get("customer"),
            (String) order.get("project"), (String) order.get("destination"), input.recipeId(), input.plannedAt(), input.plannedKg()));
        link(actor, id, task);
        return task;
    }

    @Transactional
    public String requestTransfer(MesInput.Actor actor, StationInput.Transfer input) {
        String taskId = input.taskId().toString();
        var task = mes.task(actor.tenant(), taskId);
        var replacement = mes.recipe(actor.tenant(), input.replacementRecipeId().toString());
        checkTransfer(actor, task, replacement);
        require(db.queryForObject("""
            SELECT COUNT(*) FROM asphalt_mes_transfer WHERE tenant_id=? AND task_id=? AND status='PENDING'
            """, Long.class, actor.tenant(), taskId) == 0, "已有待审核转线申请");
        String id = newId();
        db.update("""
            INSERT INTO asphalt_mes_transfer (tenant_id,id,task_id,replacement_recipe_id,reason,status,created_by,created_at)
            VALUES (?,?,?,?,?,'PENDING',?,?)
            """, actor.tenant(), id, taskId, input.replacementRecipeId().toString(), input.reason().strip(), actor.userId(), now());
        return id;
    }

    @Transactional
    public void reviewTransfer(MesInput.Actor actor, String id, StationInput.Review input) {
        var row = queries.required("SELECT * FROM asphalt_mes_transfer WHERE tenant_id=? AND id=? FOR UPDATE",
            "转线申请不存在", actor.tenant(), id);
        reviewable(actor, row);
        String replacementTask = null;
        if (input.result() == StationInput.Decision.APPROVE) {
            String taskId = (String) row.get("task_id");
            var task = mes.task(actor.tenant(), taskId);
            var recipeId = UUID.fromString((String) row.get("replacement_recipe_id"));
            var recipe = mes.recipe(actor.tenant(), recipeId.toString());
            checkTransfer(actor, task, recipe);
            var linked = queries.rows("SELECT order_id FROM asphalt_mes_order_task WHERE tenant_id=? AND task_id=?", actor.tenant(), taskId);
            if (!linked.isEmpty()) {
                require("APPROVED".equals(status(lockedOrder(actor, (String) linked.get(0).get("order_id")))), "原订单已停止排产");
            }
            String orderNo = (String) task.get("order_no");
            replacementTask = mes.createTask(actor, new MesInput.Plan(orderNo.substring(0, Math.min(orderNo.length(), 51)) + "-TZ-" + id.substring(0,8),
                (String) task.get("customer"), (String) task.get("project"), (String) task.get("destination"), recipeId,
                dateTime(task.get("planned_at")), decimal(task, "planned_kg")));
            if (!linked.isEmpty()) {
                link(actor, (String) linked.get(0).get("order_id"), replacementTask);
            }
            mes.endTask(actor, taskId, true, new MesInput.Note("已审核转线，申请 " + id));
        }
        db.update("""
            UPDATE asphalt_mes_transfer SET status=?,review_note=?,replacement_task_id=?,reviewed_by=?,reviewed_at=?
            WHERE tenant_id=? AND id=?
            """, decision(input, "APPROVED"), input.note().strip(), replacementTask, actor.userId(), now(), actor.tenant(), id);
    }

    MesQueries.Page transfers(MesInput.Actor actor, String filter, int page) {
        return queries.page("""
            SELECT a.*,t.order_no,r.facility_name destination_line,o.facility_name original_line,r.code recipe_code
            """, """
            FROM asphalt_mes_transfer a JOIN asphalt_mes_task t ON t.tenant_id=a.tenant_id AND t.id=a.task_id
            JOIN asphalt_mes_recipe r ON r.tenant_id=a.tenant_id AND r.id=a.replacement_recipe_id
            JOIN asphalt_mes_recipe o ON o.tenant_id=t.tenant_id AND o.id=t.recipe_id
            WHERE a.tenant_id=? AND (?='' OR a.status=?)
            """, "a.created_at DESC,a.id", page, actor.tenant(), filter, filter);
    }

    private void checkTransfer(MesInput.Actor actor, Map<String, Object> task, Map<String, Object> recipe) {
        require("PLANNED".equals(status(task)), "仅未开工任务可以转线");
        var old = queries.required("SELECT facility_id,mix_id FROM asphalt_mes_recipe WHERE tenant_id=? AND id=?",
            "原任务配合比不存在", actor.tenant(), task.get("recipe_id"));
        require("ACTIVE".equals(status(recipe)) && number(recipe, "facility_id") != number(old, "facility_id")
             && number(recipe, "mix_id") == number(old, "mix_id"), "请选择另一生产线同混合料的已发布配合比");
    }

    @Transactional
    public String requestReturn(MesInput.Actor actor, StationInput.Returned input) {
        String ticketId = input.ticketId().toString();
        var ticket = weighing.outboundRow(actor, ticketId, true);
        require("RELEASED".equals(status(ticket)), "仅已放行的出厂磅单可登记退货");
        BigDecimal booked = db.queryForObject("""
            SELECT COALESCE(SUM(returned_kg),0) FROM asphalt_mes_return WHERE tenant_id=? AND ticket_id=? AND status<>'REJECTED'
            """, BigDecimal.class, actor.tenant(), ticketId);
        require(booked.add(input.returnedKg()).compareTo(decimal(ticket, "net_kg")) <= 0, "待审和已通过的退货总量不能超出出厂净重");
        String id = newId();
        try {
            db.update("""
                INSERT INTO asphalt_mes_return (tenant_id,id,ticket_id,reference_no,returned_kg,reason,evidence_no,status,created_by,created_at)
                VALUES (?,?,?,?,?,?,?,'PENDING',?,?)
                """, actor.tenant(), id, ticketId, input.referenceNo().strip(), input.returnedKg(), input.reason().strip(),
                input.evidenceNo().strip(), actor.userId(), now());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("退货单号已使用");
        }
        return id;
    }

    @Transactional
    public void reviewReturn(MesInput.Actor actor, String id, StationInput.Review input) {
        var row = queries.required("SELECT * FROM asphalt_mes_return WHERE tenant_id=? AND id=? FOR UPDATE",
            "退货申请不存在", actor.tenant(), id);
        reviewable(actor, row);
        db.update("""
            UPDATE asphalt_mes_return SET status=?,review_note=?,reviewed_by=?,reviewed_at=? WHERE tenant_id=? AND id=?
            """, decision(input, "APPROVED"), input.note().strip(), actor.userId(), now(), actor.tenant(), id);
    }

    MesQueries.Page returns(MesInput.Actor actor, String filter, int page) {
        return queries.page("SELECT r.*,w.ticket_no,w.vehicle,w.task_id,t.order_no,t.customer,t.project", """
            FROM asphalt_mes_return r JOIN asphalt_mes_ticket w ON w.tenant_id=r.tenant_id AND w.id=r.ticket_id
            JOIN asphalt_mes_task t ON t.tenant_id=w.tenant_id AND t.id=w.task_id
            WHERE r.tenant_id=? AND (?='' OR r.status=?)
            """, "r.created_at DESC,r.id", page, actor.tenant(), filter, filter);
    }

    private void link(MesInput.Actor actor, String order, String task) {
        db.update("INSERT INTO asphalt_mes_order_task (tenant_id,order_id,task_id) VALUES (?,?,?)", actor.tenant(), order, task);
    }

    private Map<String, Object> lockedOrder(MesInput.Actor actor, String id) {
        return queries.required("SELECT * FROM asphalt_mes_order WHERE tenant_id=? AND id=? FOR UPDATE", "订单不存在", actor.tenant(), id);
    }

    private void setOrder(MesInput.Actor actor, String id, String status, String note) {
        db.update("UPDATE asphalt_mes_order SET status=?,decision_note=?,changed_by=?,changed_at=? WHERE tenant_id=? AND id=?",
            status, note, actor.userId(), now(), actor.tenant(), id);
    }

    private static void reviewable(MesInput.Actor actor, Map<String, Object> row) {
        require("PENDING".equals(status(row)), "申请已审核");
        require(number(row, "created_by") != actor.userId(), "申请人不能审核本单");
    }

    private static String decision(StationInput.Review input, String approved) {
        return input.result() == StationInput.Decision.APPROVE ? approved : "REJECTED";
    }

    private static String reason(MesInput.Note input) {
        require(input.note() != null && !input.note().isBlank(), "请填写结案原因");
        return input.note().strip();
    }
}
