package org.dromara.asphaltmes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.dromara.asphaltmes.MesRules.require;

@Repository
@RequiredArgsConstructor
class MesQueries {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    record Page(List<Map<String, Object>> rows, long total) {}

    private static final String TASK_COLUMNS = """
        SELECT t.*, r.code recipe_code,r.revision recipe_revision,r.mix_name,r.facility_name
        """;
    private static final String TASK_FROM = """
        FROM asphalt_mes_task t JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
        WHERE t.tenant_id=?
        """;

    private static final String REMAINING = """
        b.output_kg - COALESCE((SELECT SUM(a.allocated_kg) FROM asphalt_mes_allocation a
          WHERE a.tenant_id=b.tenant_id AND a.batch_id=b.id),0) remaining_kg
        """;
    private static final String BATCH_COLUMNS = """
        SELECT b.*, i.result,i.sample_no,i.report_no,i.note inspection_note,i.attachment_url,
               i.created_at inspected_at,i.created_by inspected_by,
        """ + REMAINING;
    private static final String BATCH_FROM = """
        FROM asphalt_mes_batch b LEFT JOIN asphalt_mes_inspection i ON i.tenant_id=b.tenant_id AND i.batch_id=b.id
        WHERE b.tenant_id=? AND b.task_id=?
        """;

    List<Map<String, Object>> deviceAccess(MesInput.Actor actor) {
        return rows("""
            SELECT CAST(a.facility_id AS CHAR) facility_id,f.facility_name,f.facility_number,
                   CAST(a.user_id AS CHAR) user_id,u.user_name,u.nick_name
            FROM asphalt_mes_device_access a
            JOIN stirstation_facility f ON f.tenant_id=a.tenant_id AND f.id=a.facility_id
            JOIN sys_user u ON u.tenant_id=a.tenant_id AND u.user_id=a.user_id
            WHERE a.tenant_id=? ORDER BY f.facility_name,u.user_name
            """, actor.tenant());
    }

    void requireDevice(MesInput.Actor actor, long facilityId) {
        required("""
            SELECT user_id FROM asphalt_mes_device_access WHERE tenant_id=? AND facility_id=? AND user_id=?
            """, "采集账号未绑定该设备", actor.tenant(), facilityId, actor.userId());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> deviceContext(MesInput.Actor actor, long facilityId) {
        requireDevice(actor, facilityId);
        var tasks = rows("""
            SELECT t.id, t.order_no,t.started_at,r.code recipe_code,r.revision recipe_revision,
                   r.mix_name,r.components,r.temp_min,r.temp_max
            FROM asphalt_mes_task t JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
            WHERE t.tenant_id=? AND t.running_facility_id=?
            """, actor.tenant(), facilityId);
        if (tasks.isEmpty()) {
            return Map.of("active", false, "tickets", List.of());
        }
        var task = tasks.get(0);
        var tickets = rows("""
            SELECT id,ticket_no,vehicle,status,tare_kg,tare_at,gross_at
            FROM asphalt_mes_ticket
            WHERE tenant_id=? AND task_id=? AND status IN ('QUEUED','TARED','WEIGHED')
            ORDER BY created_at,id
            """, actor.tenant(), task.get("id"));
        return Map.of("active", true, "task", task, "tickets", tickets);
    }

    List<Map<String, Object>> selectedBatches(String tenant, String task, Collection<UUID> ids) {
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        var params = new ArrayList<Object>(List.of(tenant, task));
        ids.forEach(id -> params.add(id.toString()));
        return db.queryForList("SELECT b.id,b.produced_at," + REMAINING + BATCH_FROM
            + " AND i.result='PASS' AND b.process_pass=1 AND b.id IN (" + placeholders + ") ORDER BY b.produced_at,b.id",
            params.toArray());
    }

    Map<String, Object> catalog(MesInput.Actor actor) {
        return Map.of("facilities", rows("""
                SELECT CAST(id AS CHAR) id,facility_name name,facility_number code
                FROM stirstation_facility WHERE tenant_id=? ORDER BY facility_name,id
                """, actor.tenant()),
            "materials", rows("""
                SELECT CAST(id AS CHAR) id,materials_name name,specification_type specification
                FROM stirstation_materials WHERE tenant_id=? ORDER BY materials_name,id
                """, actor.tenant()),
            "mixes", rows("""
                SELECT CAST(id AS CHAR) id,hybridmateria_name name
                FROM stirstation_hybridmateria WHERE tenant_id=? ORDER BY hybridmateria_name,id
                """, actor.tenant()));
    }

    Page recipes(MesInput.Actor actor, String status, int page) {
        String where = " FROM asphalt_mes_recipe WHERE tenant_id=? AND (?='' OR status=?)";
        return page("SELECT *,CAST(facility_id AS CHAR) facility_id_text,CAST(mix_id AS CHAR) mix_id_text", where,
            "created_at DESC,id", page, actor.tenant(), status, status);
    }

    Page tasks(MesInput.Actor actor, LocalDate from, LocalDate to, String status, int page) {
        require((from == null || from.getYear() >= 2000 && from.getYear() < 2100)
            && (to == null || to.getYear() >= 2000 && to.getYear() < 2100), "计划日期超出范围");
        var start = from == null ? LocalDate.of(2000, 1, 1) : from;
        var end = to == null ? LocalDate.of(2100, 1, 1) : to.plusDays(1);
        require(start.isBefore(end), "计划日期范围错误");
        String filter = " AND t.planned_at>=? AND t.planned_at<? AND (?='' OR t.status=?)";
        Object[] params = {actor.tenant(), start.atStartOfDay(), end.atStartOfDay(), status, status};
        return page(TASK_COLUMNS, TASK_FROM + filter, "t.planned_at DESC,t.id", page, params);
    }

    Map<String, Object> taskDetail(MesInput.Actor actor, String id) {
        var task = required(TASK_COLUMNS + TASK_FROM + " AND t.id=?", "生产任务不存在", actor.tenant(), id);
        var recipe = required("SELECT components,temp_min,temp_max FROM asphalt_mes_recipe WHERE tenant_id=? AND id=?",
            "配合比不存在", actor.tenant(), task.get("recipe_id"));
        return Map.of("task", task, "recipe", recipe, "totals", totals(actor.tenant(), id));
    }

    Map<String, Object> totals(String tenant, String task) {
        var result = db.queryForMap("""
            SELECT COUNT(*) batch_count,COALESCE(SUM(b.output_kg),0) produced_kg,
              COALESCE(SUM(CASE WHEN i.result='PASS' THEN b.output_kg ELSE 0 END),0) qualified_kg,
              COALESCE(SUM(CASE WHEN i.result='FAIL' THEN b.output_kg ELSE 0 END),0) rejected_kg,
              COUNT(CASE WHEN i.result IS NULL THEN 1 END) pending_count
            FROM asphalt_mes_batch b LEFT JOIN asphalt_mes_inspection i ON i.tenant_id=b.tenant_id AND i.batch_id=b.id
            WHERE b.tenant_id=? AND b.task_id=?
            """, tenant, task);
        result.putAll(db.queryForMap("""
            SELECT COALESCE(SUM(CASE WHEN status='RELEASED' THEN net_kg ELSE 0 END),0) shipped_kg,
              COUNT(CASE WHEN status IN ('QUEUED','TARED','WEIGHED') THEN 1 END) open_tickets
            FROM asphalt_mes_ticket WHERE tenant_id=? AND task_id=?
            """, tenant, task));
        result.put("unshipped_kg", decimal(result, "qualified_kg").subtract(decimal(result, "shipped_kg")));
        return result;
    }

    Page batches(MesInput.Actor actor, String task, String quality, int page) {
        String filter = """
             AND (?='' OR (?='PENDING' AND i.result IS NULL) OR i.result=?)
            """;
        return page(BATCH_COLUMNS, BATCH_FROM + filter, "b.produced_at DESC,b.id", page,
            actor.tenant(), task, quality, quality, quality);
    }

    Page tickets(MesInput.Actor actor, String task, int page) {
        return page("SELECT *", " FROM asphalt_mes_ticket WHERE tenant_id=? AND task_id=?",
            "created_at DESC,id", page, actor.tenant(), task);
    }

    Map<String, Object> ticketDetail(MesInput.Actor actor, String task, String ticket) {
        var record = required("SELECT * FROM asphalt_mes_ticket WHERE tenant_id=? AND task_id=? AND id=?",
            "磅单不存在", actor.tenant(), task, ticket);
        var allocations = rows("""
            SELECT a.batch_id,b.batch_no,b.produced_at,i.sample_no,i.report_no,a.allocated_kg
            FROM asphalt_mes_allocation a
            JOIN asphalt_mes_batch b ON b.tenant_id=a.tenant_id AND b.id=a.batch_id
            JOIN asphalt_mes_inspection i ON i.tenant_id=b.tenant_id AND i.batch_id=b.id
            WHERE a.tenant_id=? AND a.ticket_id=? ORDER BY b.produced_at,b.id
            """, actor.tenant(), ticket);
        return Map.of("ticket", record, "allocations", allocations,
            "printIssueCount", printIssueCount(actor.tenant(), "OUT", ticket));
    }

    int printIssueCount(String tenant, String direction, String ticket) {
        return db.queryForObject("""
            SELECT COALESCE(MAX(issue_no),0) FROM asphalt_mes_print_issue WHERE tenant_id=? AND direction=? AND ticket_id=?
            """, Integer.class, tenant, direction, ticket);
    }

    Page daily(MesInput.Actor actor, LocalDate date, int page) {
        require(date.getYear() >= 2000 && date.getYear() < 2100, "统计日期超出范围");
        var start = date.atStartOfDay();
        var end = start.plusDays(1);
        String tenant = actor.tenant();
        String from = """
             FROM (
               SELECT id task_id,planned_kg,0 produced_kg,0 shipped_kg,0 batches,0 tickets
                 FROM asphalt_mes_task WHERE tenant_id=? AND planned_at>=? AND planned_at<? AND status<>'CANCELLED'
               UNION ALL
               SELECT task_id,0,SUM(output_kg),0,COUNT(*),0 FROM asphalt_mes_batch
                 WHERE tenant_id=? AND produced_at>=? AND produced_at<? GROUP BY task_id
               UNION ALL
               SELECT task_id,0,0,SUM(net_kg),0,COUNT(*) FROM asphalt_mes_ticket
                 WHERE tenant_id=? AND status='RELEASED' AND ended_at>=? AND ended_at<? GROUP BY task_id
             ) m
             JOIN asphalt_mes_task t ON t.tenant_id=? AND t.id=m.task_id
             JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
             GROUP BY t.id,t.order_no,t.project,t.customer,r.facility_name,r.mix_name
            """;
        Object[] params = {tenant, start, end, tenant, start, end, tenant, start, end, tenant};
        return page("""
            SELECT t.id,t.order_no,t.project,t.customer,r.facility_name,r.mix_name,
              SUM(m.planned_kg) planned_kg,SUM(m.produced_kg) produced_kg,SUM(m.shipped_kg) shipped_kg,
              SUM(m.batches) batch_count,SUM(m.tickets) ticket_count
            """, from, "r.facility_name,t.order_no,t.id", page, params);
    }

    Map<String, Object> stock(MesInput.Actor actor, int page) {
        var balance = rows("""
            SELECT CAST(s.material_id AS CHAR) material_id,COALESCE(m.materials_name,MAX(s.material_name)) material_name,
                   SUM(s.delta_kg) balance_kg
            FROM asphalt_mes_stock s LEFT JOIN stirstation_materials m
              ON m.tenant_id=s.tenant_id AND m.id=s.material_id
            WHERE s.tenant_id=? GROUP BY s.material_id,m.materials_name ORDER BY material_name,s.material_id
            """, actor.tenant());
        return Map.of("balance", balance, "ledger", page("SELECT *",
            " FROM asphalt_mes_stock WHERE tenant_id=?", "created_at DESC,id", page, actor.tenant()));
    }

    Page page(String columns, String from, String order, int page, Object... params) {
        require(page >= 1 && page <= 100000, "页码超出范围");
        long total = db.queryForObject("SELECT COUNT(*) FROM (SELECT 1 " + from + ") counted", Long.class, params);
        Object[] paged = Arrays.copyOf(params, params.length + 1);
        paged[params.length] = (page - 1) * 50;
        return new Page(rows(columns + " " + from + " ORDER BY " + order + " LIMIT 50 OFFSET ?", paged), total);
    }

    List<Map<String, Object>> rows(String sql, Object... params) {
        var rows = db.queryForList(sql, params);
        for (var row : rows) {
            for (String field : List.of("components", "readings")) {
                if (row.get(field) instanceof String value) {
                    row.put(field, read(value));
                }
            }
        }
        return rows;
    }

    Map<String, Object> required(String sql, String error, Object... params) {
        var rows = rows(sql, params);
        require(rows.size() == 1, error);
        return rows.get(0);
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("MES JSON 数据损坏", e);
        }
    }

    static BigDecimal decimal(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value == null) {
            return BigDecimal.ZERO;
        }
        return value instanceof BigDecimal bd ? bd : new BigDecimal(value.toString());
    }

    static long number(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value == null) {
            throw new IllegalStateException("缺少数值字段: " + column);
        }
        return ((Number) value).longValue();
    }

    static String status(Map<String, Object> row) {
        return (String) row.get("status");
    }
}
