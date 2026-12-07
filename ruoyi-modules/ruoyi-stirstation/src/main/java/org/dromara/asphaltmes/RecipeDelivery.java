package org.dromara.asphaltmes;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.dromara.asphaltmes.MesInput.Component;
import org.dromara.common.json.utils.JsonUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.dromara.asphaltmes.MesQueries.*;
import static org.dromara.asphaltmes.MesRules.require;
import static org.dromara.asphaltmes.MesService.*;

@Service
@RequiredArgsConstructor
class RecipeDelivery {
    private final JdbcTemplate db;
    private final MesQueries queries;
    private final MesAlerts alerts;

    record Formula(@NotBlank @Size(max = 48) String code, @NotNull @Positive Integer revision,
                   @NotNull @DecimalMin("0") @DecimalMax("300") @Digits(integer = 3, fraction = 2) BigDecimal tempMin,
                   @NotNull @DecimalMin("0") @DecimalMax("300") @Digits(integer = 3, fraction = 2) BigDecimal tempMax,
                   @NotNull @Size(min = 2, max = 32) List<@NotNull @Valid Component> components) {
        Formula normalized() {
            var normalized = components.stream().map(c -> new Component(c.materialId(), MesRules.bin(c.bin()),
                    c.targetPct().stripTrailingZeros(), c.tolerancePct().stripTrailingZeros()))
                .sorted(Comparator.comparing(Component::bin)).toList();
            return new Formula(code.strip(), revision, tempMin.stripTrailingZeros(), tempMax.stripTrailingZeros(), normalized);
        }
    }

    private static final String FIELDS = """
        SELECT id,recipe_id,CAST(facility_id AS CHAR) facility_id,status,formula,readback,requested_by,requested_at,
               replied_by,replied_at,cancelled_by,cancelled_at,
               NOT EXISTS (SELECT 1 FROM asphalt_mes_recipe_delivery newer
                 WHERE newer.tenant_id=asphalt_mes_recipe_delivery.tenant_id
                   AND newer.facility_id=asphalt_mes_recipe_delivery.facility_id
                   AND newer.seq>asphalt_mes_recipe_delivery.seq) latest_on_device
        FROM asphalt_mes_recipe_delivery WHERE tenant_id=?
        """;

    List<Map<String, Object>> history(MesInput.Actor actor, String recipe) {
        return queries.rows(FIELDS + " AND recipe_id=? ORDER BY seq DESC LIMIT 30", actor.tenant(), recipe);
    }

    @Transactional
    public Map<String, Object> enqueue(MesInput.Actor actor, String recipeId) {
        String tenant = actor.tenant();
        var target = queries.required("SELECT facility_id,status FROM asphalt_mes_recipe WHERE tenant_id=? AND id=?",
            "配合比不存在", tenant, recipeId);
        expect(target, "ACTIVE", "仅已审核发布的配合比可以下发");
        long facility = number(target, "facility_id");
        lockFacility(actor, facility);
        var recipe = queries.required("SELECT * FROM asphalt_mes_recipe WHERE tenant_id=? AND id=? FOR UPDATE",
            "配合比不存在", tenant, recipeId);
        expect(recipe, "ACTIVE", "仅已审核发布的配合比可以下发");
        var latest = latest(tenant, facility);
        if (!latest.isEmpty() && recipeId.equals(latest.get("recipe_id"))
            && List.of("PENDING", "CONFIRMED").contains(status(latest))) {
            return latest;
        }
        if (!latest.isEmpty() && "PENDING".equals(status(latest))) {
            boolean stillActive = !queries.rows(
                "SELECT id FROM asphalt_mes_recipe WHERE tenant_id=? AND id=? AND status='ACTIVE' FOR SHARE",
                tenant, latest.get("recipe_id")).isEmpty();
            if (!stillActive) {
                db.update("UPDATE asphalt_mes_recipe_delivery SET status='CANCELLED',cancelled_by=?,cancelled_at=? WHERE tenant_id=? AND id=?",
                    actor.userId(), now(), tenant, latest.get("id"));
                latest = Map.of();
            }
        }
        require(latest.isEmpty() || !"PENDING".equals(status(latest)), "目标设备有待确认的配合比，请先确认或撤销");
        require(queries.rows("SELECT id FROM asphalt_mes_task WHERE tenant_id=? AND running_facility_id=? FOR UPDATE",
            tenant, facility).isEmpty(), "设备正在生产，完工后才能切换配合比");
        require(!queries.rows("SELECT user_id FROM asphalt_mes_device_access WHERE tenant_id=? AND facility_id=? LIMIT 1",
            tenant, facility).isEmpty(), "目标设备尚未绑定采集账号");
        var components = JsonUtils.parseArray(recipe.get("components").toString(), MesRules.Target.class).stream()
            .map(c -> new Component(c.materialId(), c.bin(), c.targetPct(), c.tolerancePct())).toList();
        var formula = new Formula((String) recipe.get("code"), (int) number(recipe, "revision"),
            decimal(recipe, "temp_min"), decimal(recipe, "temp_max"), components);
        String id = newId();
        db.update("""
            INSERT INTO asphalt_mes_recipe_delivery
            (tenant_id,id,facility_id,recipe_id,status,formula,requested_by,requested_at)
            VALUES (?,?,?,?,'PENDING',?,?,?)
            """, tenant, id, facility, recipeId, JsonUtils.toJsonString(formula), actor.userId(), now());
        return command(tenant, id, false);
    }

    Map<String, Object> pending(MesInput.Actor actor, long facility) {
        queries.requireDevice(actor, facility);
        var rows = queries.rows(FIELDS + """
             AND facility_id=? AND status='PENDING'
             AND EXISTS (SELECT 1 FROM asphalt_mes_recipe r WHERE r.tenant_id=asphalt_mes_recipe_delivery.tenant_id
                         AND r.id=recipe_id AND r.status='ACTIVE')
             ORDER BY seq DESC LIMIT 1
            """, actor.tenant(), facility);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    @Transactional
    public Map<String, Object> confirm(MesInput.Actor actor, long facility, String id, Formula input) {
        queries.requireDevice(actor, facility);
        String tenant = actor.tenant();
        var cmd = command(tenant, id, true);
        require(Long.toString(facility).equals(cmd.get("facility_id")), "下发指令不属于该设备");
        Formula actual = input.normalized();
        if (List.of("CONFIRMED", "MISMATCH").contains(status(cmd))) {
            require(actual.equals(formula(cmd, "readback")), "回读结果已记录，重复请求内容不一致");
            return cmd;
        }
        expect(cmd, "PENDING", "下发指令已撤销");
        require(!queries.rows("SELECT id FROM asphalt_mes_recipe WHERE tenant_id=? AND id=? AND status='ACTIVE' FOR SHARE",
            tenant, cmd.get("recipe_id")).isEmpty(), "配合比已停用，无法确认生效");
        String state = actual.equals(formula(cmd, "formula")) ? "CONFIRMED" : "MISMATCH";
        db.update("""
            UPDATE asphalt_mes_recipe_delivery SET status=?,readback=?,replied_by=?,replied_at=? WHERE tenant_id=? AND id=?
            """, state, JsonUtils.toJsonString(input), actor.userId(), now(), tenant, id);
        if ("MISMATCH".equals(state)) {
            alerts.raise(tenant, "RECIPE_MISMATCH", "HIGH", facility, "RECIPE_DELIVERY", id,
                "配合比回读不一致：" + actual.code() + " v" + actual.revision(),
                "设备实际生效参数与下发配方不一致，已禁止按该版本开工");
        }
        return command(tenant, id, false);
    }

    @Transactional
    public Map<String, Object> cancel(MesInput.Actor actor, String id) {
        String tenant = actor.tenant();
        var cmd = command(tenant, id, true);
        expect(cmd, "PENDING", "仅待确认的下发指令可以撤销");
        db.update("UPDATE asphalt_mes_recipe_delivery SET status='CANCELLED',cancelled_by=?,cancelled_at=? WHERE tenant_id=? AND id=?",
            actor.userId(), now(), tenant, id);
        return command(tenant, id, false);
    }

    void requireConfirmed(String tenant, long facility, String recipe) {
        var latest = latest(tenant, facility);
        require(latest.isEmpty() || recipe.equals(latest.get("recipe_id")) && "CONFIRMED".equals(status(latest)),
            "设备尚未回读确认该配合比版本，不能开工");
    }

    void lockFacility(MesInput.Actor actor, long facility) {
        queries.required("SELECT id FROM stirstation_facility WHERE tenant_id=? AND id=? FOR UPDATE",
            "生产设备不存在", actor.tenant(), facility);
    }

    private Map<String, Object> latest(String tenant, long facility) {
        var rows = queries.rows(FIELDS + " AND facility_id=? ORDER BY seq DESC LIMIT 1 FOR UPDATE", tenant, facility);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private Map<String, Object> command(String tenant, String id, boolean lock) {
        return queries.required(FIELDS + " AND id=?" + (lock ? " FOR UPDATE" : ""), "下发指令不存在", tenant, id);
    }

    private Formula formula(Map<String, Object> row, String field) {
        return JsonUtils.parseObject(row.get(field).toString(), Formula.class).normalized();
    }
}
