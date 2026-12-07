package org.dromara.asphaltmes;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.common.websocket.dto.WebSocketMessageDto;
import org.dromara.common.websocket.utils.WebSocketUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

import static org.dromara.asphaltmes.MesQueries.decimal;
import static org.dromara.asphaltmes.MesRules.require;
import static org.dromara.asphaltmes.MesService.newId;
import static org.dromara.asphaltmes.MesService.now;

@Slf4j
@Service
@RequiredArgsConstructor
class MesAlerts {
    private final JdbcTemplate db;
    private final MesQueries queries;

    record Config(String shiftMode, boolean allowNegativeStock) {
        static final Config DEFAULT = new Config("THREE_SHIFT", true);
    }

    record Threshold(String siloName, BigDecimal minKg) {
        static final Threshold NONE = new Threshold(null, BigDecimal.ZERO);
    }

    void raise(String tenant, String category, String severity, Long facilityId,
               String refType, String refId, String title, String detail) {
        try {
            String id = newId();
            db.update("""
                INSERT INTO asphalt_mes_alert
                (tenant_id,id,category,severity,facility_id,ref_type,ref_id,title,detail,status,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,'OPEN',?)
                """, tenant, id, category, severity, facilityId, refType, refId,
                clip(title, 160), clip(detail, 500), now());
            pushToTenant(tenant, "[MES告警][" + severityLabel(severity) + "] " + title + "：" + detail);
        } catch (DataAccessException e) {
            // Gracefully skip if v2 migration table has not been applied yet.
            log.debug("Skip recording MES alert (table may not be migrated): {}", e.getMessage());
        }
    }

    MesQueries.Page list(MesInput.Actor actor, String status, String category, int page) {
        try {
            return queries.page("""
                SELECT a.*, f.facility_name
                """, """
                FROM asphalt_mes_alert a LEFT JOIN stirstation_facility f
                  ON f.tenant_id=a.tenant_id AND f.id=a.facility_id
                WHERE a.tenant_id=? AND (?='' OR a.status=?) AND (?='' OR a.category=?)
                """, "CASE WHEN a.status='OPEN' THEN 0 ELSE 1 END, a.created_at DESC, a.id",
                page, actor.tenant(), status, status, category, category);
        } catch (DataAccessException e) {
            return new MesQueries.Page(List.of(), 0);
        }
    }

    long openCount(MesInput.Actor actor) {
        try {
            Long count = db.queryForObject(
                "SELECT COUNT(*) FROM asphalt_mes_alert WHERE tenant_id=? AND status='OPEN'",
                Long.class, actor.tenant());
            return count == null ? 0 : count;
        } catch (DataAccessException e) {
            return 0;
        }
    }

    @Transactional
    public void ack(MesInput.Actor actor, String id, MesInput.Note input) {
        String note = input.note() == null ? "" : input.note().strip();
        require(!note.isBlank(), "请填写告警处置说明");
        var row = queries.required("SELECT status FROM asphalt_mes_alert WHERE tenant_id=? AND id=? FOR UPDATE",
            "告警记录不存在", actor.tenant(), id);
        require("OPEN".equals(row.get("status")), "该告警已处置");
        db.update("""
            UPDATE asphalt_mes_alert SET status='ACKED',ack_by=?,ack_at=?,ack_note=?
            WHERE tenant_id=? AND id=?
            """, actor.userId(), now(), note, actor.tenant(), id);
    }

    Config config(String tenant) {
        try {
            var rows = db.queryForList(
                "SELECT shift_mode,allow_negative_stock FROM asphalt_mes_station_config WHERE tenant_id=?", tenant);
            if (rows.isEmpty()) {
                return Config.DEFAULT;
            }
            var row = rows.get(0);
            String mode = String.valueOf(row.getOrDefault("shift_mode", "THREE_SHIFT"));
            Object allow = row.get("allow_negative_stock");
            boolean allowNeg = allow == null || Boolean.TRUE.equals(allow)
                || (allow instanceof Number n && n.intValue() != 0);
            return new Config(mode, allowNeg);
        } catch (DataAccessException e) {
            return Config.DEFAULT;
        }
    }

    @Transactional
    public Config saveConfig(MesInput.Actor actor, MesInput.StationConfig input) {
        String mode = input.shiftMode().name();
        db.update("""
            INSERT INTO asphalt_mes_station_config (tenant_id,shift_mode,allow_negative_stock,updated_by,updated_at)
            VALUES (?,?,?,?,?) AS incoming
            ON DUPLICATE KEY UPDATE shift_mode=incoming.shift_mode,
              allow_negative_stock=incoming.allow_negative_stock,
              updated_by=incoming.updated_by,updated_at=incoming.updated_at
            """, actor.tenant(), mode, input.allowNegativeStock(), actor.userId(), now());
        return new Config(mode, input.allowNegativeStock());
    }

    List<Map<String, Object>> thresholds(MesInput.Actor actor) {
        try {
            return queries.rows("""
                SELECT CAST(m.id AS CHAR) material_id, m.materials_name material_name, m.specification_type specification,
                       t.silo_name, COALESCE(t.min_kg, 0) min_kg, t.updated_at
                FROM stirstation_materials m
                LEFT JOIN asphalt_mes_material_threshold t
                  ON t.tenant_id=m.tenant_id AND t.material_id=m.id
                WHERE m.tenant_id=? ORDER BY m.materials_name, m.id
                """, actor.tenant());
        } catch (DataAccessException e) {
            return queries.rows("""
                SELECT CAST(m.id AS CHAR) material_id, m.materials_name material_name, m.specification_type specification,
                       NULL silo_name, 0 min_kg, NULL updated_at
                FROM stirstation_materials m WHERE m.tenant_id=? ORDER BY m.materials_name, m.id
                """, actor.tenant());
        }
    }

    Threshold threshold(String tenant, long materialId) {
        try {
            var rows = db.queryForList(
                "SELECT silo_name,min_kg FROM asphalt_mes_material_threshold WHERE tenant_id=? AND material_id=?",
                tenant, materialId);
            if (rows.isEmpty()) {
                return Threshold.NONE;
            }
            var row = rows.get(0);
            return new Threshold((String) row.get("silo_name"), decimal(row, "min_kg"));
        } catch (DataAccessException e) {
            return Threshold.NONE;
        }
    }

    @Transactional
    public void saveThreshold(MesInput.Actor actor, long materialId, MesInput.MaterialThreshold input) {
        queries.required("SELECT id FROM stirstation_materials WHERE tenant_id=? AND id=?",
            "原料不存在", actor.tenant(), materialId);
        String silo = input.siloName() == null ? null : input.siloName().strip();
        if (silo != null && silo.isBlank()) {
            silo = null;
        }
        db.update("""
            INSERT INTO asphalt_mes_material_threshold (tenant_id,material_id,silo_name,min_kg,updated_by,updated_at)
            VALUES (?,?,?,?,?,?) AS incoming
            ON DUPLICATE KEY UPDATE silo_name=incoming.silo_name,min_kg=incoming.min_kg,
              updated_by=incoming.updated_by,updated_at=incoming.updated_at
            """, actor.tenant(), materialId, silo, input.minKg(), actor.userId(), now());
    }

    List<Map<String, Object>> tenantUsers(MesInput.Actor actor) {
        return queries.rows("""
            SELECT CAST(user_id AS CHAR) user_id, user_name, nick_name
            FROM sys_user WHERE tenant_id=? AND del_flag='0' AND status='0'
            ORDER BY user_name, user_id
            """, actor.tenant());
    }

    private void pushToTenant(String tenant, String message) {
        try {
            List<Long> userIds = db.queryForList(
                "SELECT user_id FROM sys_user WHERE tenant_id=? AND del_flag='0' AND status='0'",
                Long.class, tenant);
            if (!userIds.isEmpty()) {
                WebSocketMessageDto dto = new WebSocketMessageDto();
                dto.setSessionKeys(userIds);
                dto.setMessage(message);
                WebSocketUtils.publishMessage(dto);
            }
        } catch (Exception e) {
            log.debug("Skip WebSocket alert push: {}", e.getMessage());
        }
    }

    private static String severityLabel(String severity) {
        return "HIGH".equals(severity) ? "严重" : "WARN".equals(severity) ? "预警" : severity;
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        String trimmed = value.strip();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
