package org.dromara.asphaltmes;

import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

import static org.dromara.asphaltmes.MesRules.require;
import static org.dromara.asphaltmes.MesService.*;

@Service
@RequiredArgsConstructor
class StationReporting {
    private final JdbcTemplate db;
    private final MesQueries queries;
    private final MesService mes;
    private final MesAlerts alerts;

    enum Report { PROGRESS, PLAN, SHIPMENTS, RECEIPTS, SALES, SHIFT_OUTPUT, SHIFT_SHIPMENT, VEHICLE_MATERIAL, MATERIAL, BALANCE, STOCKTAKE, FREIGHT }

    private static final String SHIPMENT = """
        FROM asphalt_mes_ticket w JOIN asphalt_mes_task t ON t.tenant_id=w.tenant_id AND t.id=w.task_id
        JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
        LEFT JOIN asphalt_mes_transport_terms tr ON tr.tenant_id=w.tenant_id AND tr.ticket_id=w.id
        WHERE w.tenant_id=? AND w.status='RELEASED' AND w.ended_at>=? AND w.ended_at<?
        """;

    private static final String RETURNS = """
        COALESCE((SELECT SUM(a.returned_kg) FROM asphalt_mes_return a
          WHERE a.tenant_id=w.tenant_id AND a.ticket_id=w.id AND a.status='APPROVED' AND a.reviewed_at<?),0)
        """;

    private static final String MATERIAL = """
        FROM asphalt_mes_stock s WHERE s.tenant_id=? AND s.created_at>=? AND s.created_at<?
        """;

    MesQueries.Page report(MesInput.Actor actor, Report kind, LocalDate from, LocalDate to, int page) {
        require(!from.isAfter(to) && ChronoUnit.DAYS.between(from, to) <= 366
            && from.getYear() >= 2000 && to.getYear() < 2100, "请选择有效日期，单次最多查询 367 天");
        var start = from.atStartOfDay();
        var end = to.plusDays(1).atStartOfDay();
        Object[] range = {actor.tenant(), start, end};
        Object[] rangeWithCutoff = {end, actor.tenant(), start, end};
        return switch (kind) {
            case PROGRESS -> progress(page, range);
            case PLAN -> queries.page("""
                SELECT DATE(t.planned_at) day,r.facility_name,r.mix_name,COUNT(*) task_count,SUM(t.planned_kg) planned_kg
                """, """
                FROM asphalt_mes_task t JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
                WHERE t.tenant_id=? AND t.planned_at>=? AND t.planned_at<? AND t.status<>'CANCELLED'
                GROUP BY DATE(t.planned_at),r.facility_name,r.mix_name
                """, "day DESC,facility_name,mix_name", page, range);
            case SHIPMENTS -> queries.page("SELECT *",
                "FROM (SELECT w.id,w.task_id,w.ticket_no,w.vehicle,w.driver,w.net_kg,w.tare_kg,w.gross_kg,w.ended_at,"
                    + "t.order_no,t.customer,t.project,r.facility_name,r.mix_name,tr.fleet_name,"
                    + RETURNS + " returned_kg " + SHIPMENT + ") shipments",
                "ended_at DESC,id", page, rangeWithCutoff);
            case RECEIPTS -> queries.page("""
                SELECT s.id,COALESCE(i.ticket_no,s.reference_no) reference_no,s.material_name,s.supplier,s.delta_kg,s.created_at,i.vehicle,i.lot_no
                """, """
                FROM asphalt_mes_stock s LEFT JOIN asphalt_mes_inbound i ON i.tenant_id=s.tenant_id
                  AND (i.ticket_no=s.reference_no OR CONCAT('INBOUND:',i.ticket_no)=s.reference_no)
                  AND i.material_id=s.material_id AND i.status='RECEIVED'
                WHERE s.tenant_id=? AND s.created_at>=? AND s.created_at<? AND s.source='RECEIPT'
                """, "s.created_at DESC,s.id", page, range);
            case SALES -> queries.page("""
                SELECT customer,project,mix_name,COUNT(*) ticket_count,SUM(net_kg) shipped_kg,
                  SUM(returned_kg) returned_kg,SUM(net_kg-returned_kg) adjusted_kg
                """, "FROM (SELECT t.customer,t.project,r.mix_name,w.net_kg," + RETURNS + " returned_kg " + SHIPMENT
                    + ") totals GROUP BY customer,project,mix_name", "customer,project,mix_name", page, rangeWithCutoff);
            case SHIFT_OUTPUT -> shiftOutput(actor.tenant(), page, range);
            case SHIFT_SHIPMENT -> shiftShipment(actor.tenant(), page, range);
            case VEHICLE_MATERIAL -> queries.page("""
                SELECT w.id,w.ticket_no,w.vehicle,m.material_id,MAX(m.material_name) material_name,w.ended_at,
                  ROUND(SUM(m.actual_kg * a.allocated_kg / b.output_kg),3) apportioned_kg
                """, """
                FROM asphalt_mes_ticket w JOIN asphalt_mes_allocation a ON a.tenant_id=w.tenant_id AND a.ticket_id=w.id
                JOIN asphalt_mes_batch b ON b.tenant_id=a.tenant_id AND b.id=a.batch_id
                JOIN JSON_TABLE(b.readings,'$[*]' COLUMNS (material_id BIGINT PATH '$.materialId',
                  material_name VARCHAR(160) PATH '$.materialName',actual_kg DECIMAL(15,3) PATH '$.actualKg')) m
                WHERE w.tenant_id=? AND w.status='RELEASED' AND w.ended_at>=? AND w.ended_at<?
                GROUP BY w.id,w.ticket_no,w.vehicle,w.ended_at,m.material_id
                """, "ended_at DESC,id,material_id", page, range);
            case MATERIAL -> queries.page("""
                SELECT s.material_id,MAX(s.material_name) material_name,
                  SUM(CASE WHEN s.source='RECEIPT' THEN s.delta_kg ELSE 0 END) received_kg,
                  -SUM(CASE WHEN s.source='BATCH' THEN s.delta_kg ELSE 0 END) consumed_kg,
                  SUM(CASE WHEN s.source='ADJUSTMENT' THEN s.delta_kg ELSE 0 END) adjustment_kg,
                  -SUM(CASE WHEN s.source='ADJUSTMENT' AND s.delta_kg<0 THEN s.delta_kg ELSE 0 END) shortage_kg
                """, MATERIAL + " GROUP BY s.material_id", "material_name,material_id", page, range);
            case BALANCE -> queries.page("""
                SELECT s.material_id,MAX(s.material_name) material_name,SUM(s.delta_kg) balance_kg
                """, "FROM asphalt_mes_stock s WHERE s.tenant_id=? AND s.created_at<? GROUP BY s.material_id",
                "material_name,material_id", page, actor.tenant(), end);
            case STOCKTAKE -> queries.page("SELECT *", """
                FROM asphalt_mes_stocktake WHERE tenant_id=? AND created_at>=? AND created_at<?
                """, "created_at DESC,id", page, range);
            case FREIGHT -> queries.page("""
                SELECT fleet_code,fleet_name,rate_code,rate_name,rate_per_tonne,COUNT(*) ticket_count,
                  SUM(net_kg) shipped_kg,SUM(returned_kg) returned_kg,
                  ROUND(SUM((net_kg-returned_kg)*rate_per_tonne/1000),2) calculated_amount
                """, """
                FROM (SELECT tr.fleet_code,tr.fleet_name,tr.rate_code,tr.rate_name,tr.rate_per_tonne,w.net_kg,
                """ + RETURNS + " returned_kg " + SHIPMENT + """
                AND tr.rate_per_tonne IS NOT NULL) fleet
                GROUP BY fleet_code,fleet_name,rate_code,rate_name,rate_per_tonne
                """, "fleet_name,rate_code,rate_per_tonne,fleet_code", page, rangeWithCutoff);
        };
    }

    private MesQueries.Page shiftOutput(String tenant, int page, Object[] range) {
        boolean twoShift = "TWO_SHIFT_08_20".equals(alerts.config(tenant).shiftMode());
        String dayExpr = twoShift ? "DATE(DATE_SUB(b.produced_at, INTERVAL 8 HOUR))" : "DATE(b.produced_at)";
        String shiftExpr = twoShift ? "CASE WHEN HOUR(b.produced_at)>=8 AND HOUR(b.produced_at)<20 THEN 11 ELSE 12 END"
            : "FLOOR(HOUR(b.produced_at)/8)+1";
        return queries.page(
            "SELECT " + dayExpr + " day," + shiftExpr + " shift_no,r.facility_name,r.mix_name,COUNT(*) batch_count,SUM(b.output_kg) produced_kg",
            """
            FROM asphalt_mes_batch b JOIN asphalt_mes_task t ON t.tenant_id=b.tenant_id AND t.id=b.task_id
            JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
            WHERE b.tenant_id=? AND b.produced_at>=? AND b.produced_at<?
            """ + " GROUP BY " + dayExpr + "," + shiftExpr + ",r.facility_name,r.mix_name",
            "day DESC,shift_no,facility_name,mix_name", page, range);
    }

    private MesQueries.Page shiftShipment(String tenant, int page, Object[] range) {
        boolean twoShift = "TWO_SHIFT_08_20".equals(alerts.config(tenant).shiftMode());
        String dayExpr = twoShift ? "DATE(DATE_SUB(w.ended_at, INTERVAL 8 HOUR))" : "DATE(w.ended_at)";
        String shiftExpr = twoShift ? "CASE WHEN HOUR(w.ended_at)>=8 AND HOUR(w.ended_at)<20 THEN 11 ELSE 12 END"
            : "FLOOR(HOUR(w.ended_at)/8)+1";
        return queries.page(
            "SELECT " + dayExpr + " day," + shiftExpr + " shift_no,r.facility_name,r.mix_name,COUNT(*) ticket_count,SUM(w.net_kg) shipped_kg",
            SHIPMENT + " GROUP BY " + dayExpr + "," + shiftExpr + ",r.facility_name,r.mix_name",
            "day DESC,shift_no,facility_name,mix_name", page, range);
    }

    private MesQueries.Page progress(int page, Object[] range) {
        return queries.page("""
            SELECT t.id,t.order_no,t.project,t.customer,t.planned_at,t.status,t.planned_kg,r.facility_name,r.mix_name,
              COALESCE((SELECT SUM(b.output_kg) FROM asphalt_mes_batch b WHERE b.tenant_id=t.tenant_id AND b.task_id=t.id),0) produced_kg,
              COALESCE((SELECT SUM(w.net_kg) FROM asphalt_mes_ticket w
                WHERE w.tenant_id=t.tenant_id AND w.task_id=t.id AND w.status='RELEASED'),0) shipped_kg,
              (SELECT COUNT(*) FROM asphalt_mes_ticket w WHERE w.tenant_id=t.tenant_id AND w.task_id=t.id AND w.status='QUEUED') queued_count,
              (SELECT COUNT(*) FROM asphalt_mes_ticket w WHERE w.tenant_id=t.tenant_id AND w.task_id=t.id AND w.status IN ('TARED','WEIGHED')) onsite_count,
              (SELECT COUNT(*) FROM asphalt_mes_ticket w WHERE w.tenant_id=t.tenant_id AND w.task_id=t.id AND w.status='RELEASED') released_count
            """, """
            FROM asphalt_mes_task t JOIN asphalt_mes_recipe r ON r.tenant_id=t.tenant_id AND r.id=t.recipe_id
            WHERE t.tenant_id=? AND t.planned_at>=? AND t.planned_at<?
            """, "t.planned_at DESC,t.id", page, range);
    }

    @Transactional
    public void stocktake(MesInput.Actor actor, StationInput.Stocktake input) {
        String name = mes.lockMaterial(actor.tenant(), input.materialId());
        BigDecimal ledger = db.queryForObject("SELECT COALESCE(SUM(delta_kg),0) FROM asphalt_mes_stock WHERE tenant_id=? AND material_id=?",
            BigDecimal.class, actor.tenant(), input.materialId());
        BigDecimal delta = input.countedKg().subtract(ledger);
        String reference = input.referenceNo().strip();
        try {
            db.update("""
                INSERT INTO asphalt_mes_stocktake (tenant_id,id,reference_no,material_id,material_name,ledger_kg,counted_kg,
                   delta_kg,note,created_by,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, actor.tenant(), newId(), reference, input.materialId(), name, ledger, input.countedKg(),
                delta, input.note().strip(), actor.userId(), now());
        } catch (DuplicateKeyException e) {
            throw new ServiceException("该原料的盘库单号已使用");
        }
        if (delta.signum() != 0) {
            mes.stock(actor, new MesInput.Movement(input.materialId(), MesInput.StockSource.ADJUSTMENT, delta, reference, null, input.note()));
        }
    }
}
