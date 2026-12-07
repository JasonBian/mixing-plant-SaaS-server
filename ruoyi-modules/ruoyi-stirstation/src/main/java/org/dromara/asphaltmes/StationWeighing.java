package org.dromara.asphaltmes;

import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.dromara.asphaltmes.MesQueries.*;
import static org.dromara.asphaltmes.MesRules.require;
import static org.dromara.asphaltmes.MesService.*;

@Service
@RequiredArgsConstructor
class StationWeighing {
    private final JdbcTemplate db;
    private final MesQueries queries;
    private final MesService mes;

    private static final String INBOUND = """
        FROM asphalt_mes_inbound i LEFT JOIN stirstation_facility f ON f.tenant_id=i.tenant_id AND f.id=i.facility_id
        WHERE i.tenant_id=?
        """;

    MesQueries.Page directory(MesInput.Actor actor, StationInput.Kind kind, boolean active, int page, String query) {
        String raw = query == null ? "" : query.strip();
        String term = contains(raw);
        return queries.page("SELECT *", """
            FROM asphalt_mes_directory WHERE tenant_id=? AND kind=? AND (?=0 OR active=1)
              AND (?='' OR code LIKE ? ESCAPE '\\\\' OR name LIKE ? ESCAPE '\\\\')
            """, "active DESC,code", page, actor.tenant(), kind.name(), active ? 1 : 0, raw, term, term);
    }

    @Transactional
    public void directory(MesInput.Actor actor, StationInput.Kind kind, String code, StationInput.Directory input) {
        code = key(code);
        String fleet = optionalKey(input.fleetCode());
        if (fleet != null) {
            require(kind == StationInput.Kind.VEHICLE || kind == StationInput.Kind.DRIVER, "仅车辆和司机可绑定车队");
            active(actor, StationInput.Kind.FLEET, fleet);
        }
        require((kind == StationInput.Kind.RATE) == (input.ratePerTonne() != null), "仅运价档案需要填写每吨单价");
        String name = kind == StationInput.Kind.VEHICLE ? plate(input.name()) : input.name().strip();
        db.update("""
            INSERT INTO asphalt_mes_directory (tenant_id,kind,code,name,contact,phone,fleet_code,rate_per_tonne,note,
                active,created_by,created_at,updated_by,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) AS incoming
            ON DUPLICATE KEY UPDATE name=incoming.name,contact=incoming.contact,phone=incoming.phone,
                fleet_code=incoming.fleet_code,rate_per_tonne=incoming.rate_per_tonne,note=incoming.note,active=incoming.active,
                updated_by=incoming.updated_by,updated_at=incoming.updated_at
            """, actor.tenant(), kind.name(), code, name, input.contact(), input.phone(), fleet,
            input.ratePerTonne(), input.note(), input.active(), actor.userId(), now(), actor.userId(), now());
    }

    @Transactional
    public String inbound(MesInput.Actor actor, StationInput.Inbound input) {
        var supplier = active(actor, StationInput.Kind.SUPPLIER, input.supplierCode());
        queries.required("SELECT id FROM stirstation_facility WHERE tenant_id=? AND id=?",
            "生产设备不存在", actor.tenant(), input.facilityId());
        String material = mes.lockMaterial(actor.tenant(), input.materialId());
        String id = newId();
        try {
            db.update("""
                INSERT INTO asphalt_mes_inbound (tenant_id,id,ticket_no,facility_id,material_id,material_name,supplier_code,
                  supplier,vehicle,driver,lot_no,status,created_by,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,'QUEUED',?,?)
                """, actor.tenant(), id, input.ticketNo().strip(), input.facilityId(), input.materialId(), material,
                supplier.get("code"), supplier.get("name"), plate(input.vehicle()), input.driver(),
                input.lotNo().strip(), actor.userId(), now());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("进厂磅单号已使用，或车辆已有未结案的进厂单");
        }
        return id;
    }

    @Transactional
    public String dispatch(MesInput.Actor actor, StationInput.Outbound input) {
        var vehicle = active(actor, StationInput.Kind.VEHICLE, input.vehicleCode());
        var driver = active(actor, StationInput.Kind.DRIVER, input.driverCode());
        String fleetCode = optionalKey(input.fleetCode());
        if (fleetCode == null) {
            fleetCode = (String) vehicle.get("fleet_code");
        }
        var fleet = fleetCode == null ? Map.<String, Object>of() : active(actor, StationInput.Kind.FLEET, fleetCode);
        require(vehicle.get("fleet_code") == null || vehicle.get("fleet_code").equals(fleetCode), "车辆所属车队与派车车队不一致");
        require(driver.get("fleet_code") == null || driver.get("fleet_code").equals(fleetCode), "司机所属车队与派车车队不一致");
        String rateCode = optionalKey(input.rateCode());
        var rate = rateCode == null ? Map.<String, Object>of() : active(actor, StationInput.Kind.RATE, rateCode);
        require(rate.isEmpty() || !fleet.isEmpty(), "运价需要绑定车队");
        String id = mes.queue(actor, input.taskId().toString(),
            new MesInput.Ticket(input.ticketNo(), (String) vehicle.get("name"), (String) driver.get("name")));
        db.update("""
            INSERT INTO asphalt_mes_transport_terms
            (tenant_id,ticket_id,fleet_code,fleet_name,rate_code,rate_name,rate_per_tonne,created_by,created_at)
            VALUES (?,?,?,?,?,?,?,?,?)
            """, actor.tenant(), id, fleet.get("code"), fleet.get("name"), rate.get("code"), rate.get("name"),
            rate.get("rate_per_tonne"), actor.userId(), now());
        return id;
    }

    @Transactional
    public void weight(MesInput.Actor actor, String id, MesInput.Stage stage, MesInput.Weight input) {
        saveWeight(actor, inboundRow(actor, id), stage, input.kg(), now(), null);
    }

    @Transactional
    public Map<String, Object> deviceWeight(MesInput.Actor actor, String id, MesInput.DeviceWeight input) {
        var inbound = inboundRow(actor, id);
        queries.requireDevice(actor, number(inbound, "facility_id"));
        verifyPlate(inbound, input.vehicle());
        LocalDateTime at = input.measuredAt().atZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalDateTime()
            .truncatedTo(ChronoUnit.SECONDS);
        String prefix = input.stage() == MesInput.Stage.GROSS ? "gross" : "tare";
        if (input.eventId().equals(inbound.get(prefix + "_event_id"))) {
            require(decimal(inbound, prefix + "_kg").compareTo(input.kg()) == 0
                && at.equals(dateTime(inbound.get(prefix + "_at"))), "称重事件编号已存在且报文内容不同");
            return Map.of("id", id, "duplicate", true);
        }
        require(!at.isBefore(dateTime(inbound.get("created_at"))) && !at.isAfter(now().plusMinutes(5)), "称重时间超出磅单有效范围");
        if (input.stage() == MesInput.Stage.TARE && inbound.get("gross_at") != null) {
            require(!at.isBefore(dateTime(inbound.get("gross_at"))), "回皮时间不能早于进厂毛重");
        }
        try {
            saveWeight(actor, inbound, input.stage(), input.kg(), at, input.eventId());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("称重事件编号已用于其他进厂单");
        }
        return Map.of("id", id, "duplicate", false);
    }

    Map<String, Object> deviceContext(MesInput.Actor actor, long facility) {
        queries.requireDevice(actor, facility);
        return Map.of("tickets", queries.rows("""
            SELECT id,ticket_no,vehicle,status,gross_kg,gross_at,tare_at
            FROM asphalt_mes_inbound WHERE tenant_id=? AND facility_id=? AND status IN ('QUEUED','GROSSED','WEIGHED')
            ORDER BY created_at,id
            """, actor.tenant(), facility));
    }

    private void saveWeight(MesInput.Actor actor, Map<String, Object> row, MesInput.Stage stage,
                            BigDecimal kg, LocalDateTime at, String event) {
        if (stage == MesInput.Stage.GROSS) {
            require("QUEUED".equals(status(row)), "仅排队中的进厂单可登记毛重");
            db.update("""
                UPDATE asphalt_mes_inbound SET status='GROSSED',gross_kg=?,gross_by=?,gross_at=?,gross_event_id=?
                WHERE tenant_id=? AND id=?
                """, kg, actor.userId(), at, event, actor.tenant(), row.get("id"));
        } else {
            require("GROSSED".equals(status(row)), "进厂须先录毛重再回皮");
            BigDecimal net = decimal(row, "gross_kg").subtract(kg);
            require(net.signum() > 0, "回皮重量必须小于进厂毛重");
            db.update("""
                UPDATE asphalt_mes_inbound SET status='WEIGHED',tare_kg=?,net_kg=?,tare_by=?,tare_at=?,tare_event_id=?
                WHERE tenant_id=? AND id=?
                """, kg, net, actor.userId(), at, event, actor.tenant(), row.get("id"));
        }
    }

    @Transactional
    public void finishInbound(MesInput.Actor actor, String id, boolean cancel, MesInput.Note input) {
        var row = inboundRow(actor, id);
        String note = input.note() == null ? "" : input.note().strip();
        if (cancel) {
            require(List.of("QUEUED", "GROSSED", "WEIGHED").contains(status(row)) && !note.isBlank(), "仅可作废未入库磅单，须填写原因");
        } else {
            require("WEIGHED".equals(status(row)), "请先完成毛重和回皮登记");
            String ticketNo = (String) row.get("ticket_no");
            String refNo = "INBOUND:" + ticketNo;
            if (refNo.length() > 100) {
                refNo = refNo.substring(0, 100);
            }
            mes.stock(actor, new MesInput.Movement(number(row, "material_id"), MesInput.StockSource.RECEIPT,
                decimal(row, "net_kg"), refNo, (String) row.get("supplier"),
                "来料批号 " + row.get("lot_no") + (note.isBlank() ? "" : " · " + note.substring(0, Math.min(390, note.length())))));
        }
        db.update("""
            UPDATE asphalt_mes_inbound SET status=?,ended_by=?,ended_at=?,end_note=? WHERE tenant_id=? AND id=?
            """, cancel ? "CANCELLED" : "RECEIVED", actor.userId(), now(), note, actor.tenant(), id);
    }

    MesQueries.Page tickets(MesInput.Actor actor, StationInput.Direction direction, String status, String query,
                            LocalDate from, LocalDate to, int page) {
        String raw = query == null ? "" : query.strip();
        String term = contains(raw);
        var range = period(from, to);
        if (direction == StationInput.Direction.IN) {
            return queries.page("SELECT i.*, f.facility_name", INBOUND + """
                 AND (?='' OR i.status=? OR (?='ACTIVE' AND i.status IN ('QUEUED','GROSSED','WEIGHED')))
                 AND i.created_at>=? AND i.created_at<?
                 AND (?='' OR i.ticket_no LIKE ? ESCAPE '\\\\' OR i.vehicle LIKE ? ESCAPE '\\\\'
                      OR i.supplier LIKE ? ESCAPE '\\\\' OR i.lot_no LIKE ? ESCAPE '\\\\')
                """, "i.created_at DESC,i.id", page, actor.tenant(), status, status, status, range[0], range[1], raw, term, term, term, term);
        }
        return queries.page("""
            SELECT w.*,t.order_no,t.project,r.facility_name,r.mix_name,tr.fleet_name,tr.rate_per_tonne
            """, """
            FROM asphalt_mes_ticket w JOIN asphalt_mes_task t ON t.tenant_id=w.tenant_id AND t.id=w.task_id
            JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
            LEFT JOIN asphalt_mes_transport_terms tr ON tr.tenant_id=w.tenant_id AND tr.ticket_id=w.id
            WHERE w.tenant_id=? AND (?='' OR w.status=? OR (?='ACTIVE' AND w.status IN ('QUEUED','TARED','WEIGHED')))
              AND w.created_at>=? AND w.created_at<?
              AND (?='' OR w.ticket_no LIKE ? ESCAPE '\\\\' OR w.vehicle LIKE ? ESCAPE '\\\\'
                   OR t.order_no LIKE ? ESCAPE '\\\\' OR t.project LIKE ? ESCAPE '\\\\')
            """, "w.created_at DESC,w.id", page, actor.tenant(), status, status, status, range[0], range[1], raw, term, term, term, term);
    }

    Map<String, Object> ticket(MesInput.Actor actor, StationInput.Direction direction, String id) {
        var corrections = queries.rows("""
            SELECT original_vehicle,corrected_vehicle,reason,changed_by,changed_at FROM asphalt_mes_plate_correction
            WHERE tenant_id=? AND direction=? AND ticket_id=? ORDER BY changed_at,id
            """, actor.tenant(), direction.name(), id);
        if (direction == StationInput.Direction.IN) {
            return Map.of("corrections", corrections, "ticket", queries.required("SELECT i.*, f.facility_name " + INBOUND + " AND i.id=?",
                "来料磅单不存在", actor.tenant(), id), "allocations", List.of(),
                "printIssueCount", queries.printIssueCount(actor.tenant(), "IN", id));
        }
        var row = outboundRow(actor, id, false);
        var data = new LinkedHashMap<>(queries.ticketDetail(actor, (String) row.get("task_id"), id));
        data.put("corrections", corrections);
        data.put("task", queries.taskDetail(actor, (String) row.get("task_id")).get("task"));
        return data;
    }

    @Transactional
    public int issue(MesInput.Actor actor, StationInput.Direction direction, String id, MesInput.Note input) {
        var row = direction == StationInput.Direction.IN ? inboundRow(actor, id) : outboundRow(actor, id, true);
        require((direction == StationInput.Direction.IN ? "RECEIVED" : "RELEASED").equals(status(row)), "仅已入库或已放行的磅单可以打印");
        String reason = input.note() == null ? "" : input.note().strip();
        int next = queries.printIssueCount(actor.tenant(), direction.name(), id) + 1;
        require(next == 1 || !reason.isBlank(), "补打须填写原因");
        db.update("""
            INSERT INTO asphalt_mes_print_issue (tenant_id,direction,ticket_id,issue_no,reason,issued_by,issued_at) VALUES (?,?,?,?,?,?,?)
            """, actor.tenant(), direction.name(), id, next, reason, actor.userId(), now());
        return next;
    }

    MesQueries.Page printHistory(MesInput.Actor actor, String search, LocalDate from, LocalDate to, int page) {
        String raw = search == null ? "" : search.strip();
        String term = contains(raw);
        var range = period(from, to);
        return queries.page("""
            SELECT p.*,COALESCE(i.ticket_no,o.ticket_no) ticket_no,COALESCE(i.vehicle,o.vehicle) vehicle
            """, """
            FROM asphalt_mes_print_issue p
            LEFT JOIN asphalt_mes_inbound i ON p.direction='IN' AND i.tenant_id=p.tenant_id AND i.id=p.ticket_id
            LEFT JOIN asphalt_mes_ticket o ON p.direction='OUT' AND o.tenant_id=p.tenant_id AND o.id=p.ticket_id
            WHERE p.tenant_id=? AND p.issued_at>=? AND p.issued_at<?
              AND (?='' OR COALESCE(i.ticket_no,o.ticket_no) LIKE ? ESCAPE '\\\\' OR COALESCE(i.vehicle,o.vehicle) LIKE ? ESCAPE '\\\\')
            """, "p.issued_at DESC,p.ticket_id,p.issue_no DESC", page, actor.tenant(), range[0], range[1], raw, term, term);
    }

    @Transactional
    public void correctPlate(MesInput.Actor actor, StationInput.Direction direction, String id, StationInput.PlateCorrection input) {
        boolean inbound = direction == StationInput.Direction.IN;
        var ticket = inbound ? inboundRow(actor, id) : outboundRow(actor, id, true);
        require("QUEUED".equals(status(ticket)), "仅可更正尚未经首次称重的磅单");
        String newPlate = plate(input.vehicle());
        require(!newPlate.equals(ticket.get("vehicle")), "新旧车牌相同");
        if (!inbound) {
            var terms = queries.rows("SELECT fleet_code,rate_code FROM asphalt_mes_transport_terms WHERE tenant_id=? AND ticket_id=? FOR UPDATE",
                actor.tenant(), id);
            if (!terms.isEmpty()) {
                var vehicles = queries.rows("""
                    SELECT fleet_code FROM asphalt_mes_directory WHERE tenant_id=? AND kind='VEHICLE' AND name=? AND active=1 LIMIT 1
                    """, actor.tenant(), newPlate);
                if (!vehicles.isEmpty()) {
                    String nextFleetCode = (String) vehicles.get(0).get("fleet_code");
                    String currentFleetCode = (String) terms.get(0).get("fleet_code");
                    if (!Objects.equals(nextFleetCode, currentFleetCode)) {
                        if (nextFleetCode == null) {
                            require(terms.get(0).get("rate_code") == null, "新车牌未绑定车队，含运价磅单请作废后重新派车");
                            db.update("UPDATE asphalt_mes_transport_terms SET fleet_code=NULL,fleet_name=NULL WHERE tenant_id=? AND ticket_id=?",
                                actor.tenant(), id);
                        } else {
                            var fleet = active(actor, StationInput.Kind.FLEET, nextFleetCode);
                            db.update("UPDATE asphalt_mes_transport_terms SET fleet_code=?,fleet_name=? WHERE tenant_id=? AND ticket_id=?",
                                fleet.get("code"), fleet.get("name"), actor.tenant(), id);
                        }
                    }
                } else if (terms.get(0).get("rate_code") != null) {
                    throw new ServiceException("含运价的档案派车单更正为档案外车牌时，请作废后重新派车");
                }
            }
        }
        try {
            String update = inbound ? "UPDATE asphalt_mes_inbound" : "UPDATE asphalt_mes_ticket";
            db.update(update + " SET vehicle=? WHERE tenant_id=? AND id=?", newPlate, actor.tenant(), id);
        } catch (DuplicateKeyException e) {
            throw new ServiceException("新车牌已有待处理的磅单");
        }
        db.update("""
            INSERT INTO asphalt_mes_plate_correction (tenant_id,id,direction,ticket_id,original_vehicle,corrected_vehicle,
              reason,changed_by,changed_at) VALUES (?,?,?,?,?,?,?,?,?)
            """, actor.tenant(), newId(), direction.name(), id, ticket.get("vehicle"), newPlate,
            input.reason().strip(), actor.userId(), now());
    }

    private static LocalDateTime[] period(LocalDate from, LocalDate to) {
        var start = from == null ? LocalDate.of(2000,1,1) : from;
        var end = to == null ? LocalDate.of(2099,12,31) : to;
        require(start.getYear() >= 2000 && end.getYear() < 2100 && !start.isAfter(end), "日期范围无效");
        return new LocalDateTime[]{start.atStartOfDay(),end.plusDays(1).atStartOfDay()};
    }

    static void verifyPlate(Map<String, Object> ticket, String reading) {
        if (reading != null && !reading.isBlank()) {
            require(plate(reading).equals(ticket.get("vehicle")), "设备识别车牌与磅单不符");
        }
    }

    Map<String, Object> outboundRow(MesInput.Actor actor, String id, boolean lock) {
        return queries.required("SELECT * FROM asphalt_mes_ticket WHERE tenant_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
            "出厂磅单不存在", actor.tenant(), id);
    }

    private Map<String, Object> inboundRow(MesInput.Actor actor, String id) {
        return queries.required("SELECT * FROM asphalt_mes_inbound WHERE tenant_id=? AND id=? FOR UPDATE",
            "来料磅单不存在", actor.tenant(), id);
    }

    private Map<String, Object> active(MesInput.Actor actor, StationInput.Kind kind, String code) {
        return queries.required("""
            SELECT * FROM asphalt_mes_directory WHERE tenant_id=? AND kind=? AND code=? AND active=1
            """, "档案不存在或已停用：" + code, actor.tenant(), kind.name(), key(code));
    }

    static String plate(String value) {
        String plate = value.strip().toUpperCase(Locale.ROOT);
        require(!plate.isBlank() && plate.length() <= 32, "车牌应为 1–32 字符");
        return plate;
    }

    private static String key(String value) {
        String code = value.strip().toUpperCase(Locale.ROOT);
        require(code.matches("[A-Z0-9_-]{1,48}"), "档案编号应为 1–48 位字母、数字、连字符或下划线");
        return code;
    }

    private static String optionalKey(String value) {
        return value == null || value.isBlank() ? null : key(value);
    }

    static String contains(String query) {
        String escaped = (query == null ? "" : query.strip())
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_");
        return "%" + escaped + "%";
    }
}
