package org.dromara.asphaltmes;

import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.dromara.common.json.utils.JsonUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import static org.dromara.asphaltmes.MesQueries.number;
import static org.dromara.asphaltmes.MesRules.require;
import static org.dromara.asphaltmes.MesService.*;

@Service
@RequiredArgsConstructor
class DeviceScale {
    private final JdbcTemplate db;
    private final MesQueries queries;
    private final StationWeighing inbound;
    private final MesService production;

    record Event(@NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,100}") String eventId,
                 @NotNull StationInput.Direction direction, @NotNull MesInput.Stage stage,
                 @NotNull OffsetDateTime measuredAt, @NotBlank @Size(max = 32) String vehicle,
                 @NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal kg,
                 @NotNull Boolean stable, @NotNull UUID ticketId, UUID taskId) {}

    @Transactional
    public Map<String, Object> record(MesInput.Actor actor, long facility, Event event) {
        queries.requireDevice(actor, facility);
        require(Boolean.TRUE.equals(event.stable()), "仅接收地磅稳定示值");
        boolean incoming = event.direction() == StationInput.Direction.IN;
        require(incoming == (event.taskId() == null), "仅成品出厂称重需要生产任务编号");

        String vehicle = StationWeighing.plate(event.vehicle());
        String ticket = event.ticketId().toString();
        String task = event.taskId() == null ? null : event.taskId().toString();
        String payloadHash = hash(JsonUtils.toJsonString(Arrays.asList(event.direction(), event.stage(),
            event.measuredAt().toInstant().toString(), vehicle, event.kg().stripTrailingZeros().toPlainString(), ticket, task)));
        String tenant = actor.tenant();
        try {
            db.update("""
                INSERT INTO asphalt_mes_scale_event
                (tenant_id,facility_id,event_id,payload_hash,direction,ticket_id,task_id,received_at,received_by)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, tenant, facility, event.eventId(), payloadHash, event.direction().name(), ticket, task, now(), actor.userId());
        } catch (DuplicateKeyException e) {
            var recorded = queries.required("""
                SELECT payload_hash FROM asphalt_mes_scale_event
                WHERE tenant_id=? AND facility_id=? AND event_id=? FOR UPDATE
                """, "称重事件未找到", tenant, facility, event.eventId());
            require(payloadHash.equals(recorded.get("payload_hash")), "称重事件编号已存在且报文内容不同");
            return Map.of("id", ticket, "duplicate", true);
        }

        var reading = new MesInput.DeviceWeight(event.eventId(), event.stage(), event.measuredAt(), vehicle, event.kg());
        if (incoming) {
            var target = queries.required("SELECT facility_id FROM asphalt_mes_inbound WHERE tenant_id=? AND id=?",
                "来料磅单不存在", tenant, ticket);
            require(facility == number(target, "facility_id"), "进厂磅单与设备不匹配");
            return inbound.deviceWeight(actor, ticket, reading);
        }
        var target = queries.required("SELECT facility_id FROM asphalt_mes_task WHERE tenant_id=? AND id=?",
            "生产任务不存在", tenant, task);
        require(facility == number(target, "facility_id"), "生产任务与设备不匹配");
        return production.deviceWeight(actor, task, ticket, reading);
    }
}
