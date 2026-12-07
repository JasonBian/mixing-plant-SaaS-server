package org.dromara.asphaltmes;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.domain.R;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.log.annotation.Log;
import org.dromara.common.log.enums.BusinessType;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.common.tenant.helper.TenantHelper;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/asphalt-mes")
@RequiredArgsConstructor
public class AsphaltMesController {
    private static final String VIEW = "asphaltmes:workbench:view";
    private final MesService service;
    private final MesQueries queries;
    private final RecipeDelivery deliveries;
    private final DeviceScale scales;
    private final MesAlerts alerts;

    @SaCheckPermission(value = {VIEW, "asphaltmes:weigh:view", "asphaltmes:weigh:inbound",
        "asphaltmes:order:view", "asphaltmes:order:write", "asphaltmes:report:view", "asphaltmes:report:stocktake"}, mode = SaMode.OR)
    @GetMapping("/catalog")
    public R<Map<String, Object>> catalog() {
        return R.ok(queries.catalog(actor()));
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:order:view", "asphaltmes:order:write"}, mode = SaMode.OR)
    @GetMapping("/recipes")
    public R<MesQueries.Page> recipes(@RequestParam(defaultValue = "") String status,
                                      @RequestParam(defaultValue = "1") int page) {
        return R.ok(queries.recipes(actor(), status, page));
    }

    @Log(title = "沥青配合比", businessType = BusinessType.INSERT)
    @SaCheckPermission("asphaltmes:recipe:write")
    @PostMapping("/recipes")
    public R<Map<String, String>> addRecipe(@Valid @RequestBody MesInput.Recipe input) {
        return id(service.saveRecipe(actor(), null, input));
    }

    @Log(title = "沥青配合比", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:recipe:write")
    @PutMapping("/recipes/{id}")
    public R<Map<String, String>> editRecipe(@PathVariable UUID id, @Valid @RequestBody MesInput.Recipe input) {
        return id(service.saveRecipe(actor(), id.toString(), input));
    }

    @Log(title = "沥青配合比发布", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:recipe:publish")
    @PostMapping("/recipes/{id}/publish")
    public R<Void> publish(@PathVariable UUID id) {
        service.publish(actor(), id.toString());
        return R.ok();
    }

    @Log(title = "沥青配合比停用", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:recipe:publish")
    @PostMapping("/recipes/{id}/retire")
    public R<Void> retire(@PathVariable UUID id) {
        service.retire(actor(), id.toString());
        return R.ok();
    }

    @SaCheckPermission(VIEW)
    @GetMapping("/recipes/{id}/deliveries")
    public R<java.util.List<Map<String, Object>>> deliveries(@PathVariable UUID id) {
        return R.ok(deliveries.history(actor(), id.toString()));
    }

    @Log(title = "配合比下发设备", businessType = BusinessType.OTHER)
    @SaCheckPermission("asphaltmes:recipe:publish")
    @PostMapping("/recipes/{id}/deliveries")
    public R<Map<String, Object>> deliver(@PathVariable UUID id) {
        return R.ok(deliveries.enqueue(actor(), id.toString()));
    }

    @Log(title = "撤销配合比下发", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:recipe:publish")
    @PostMapping("/recipe-deliveries/{id}/cancel")
    public R<Map<String, Object>> cancelDelivery(@PathVariable UUID id) {
        return R.ok(deliveries.cancel(actor(), id.toString()));
    }

    @SaCheckPermission(value = {"asphaltmes:recipe:publish", "asphaltmes:directory:view"}, mode = SaMode.OR)
    @GetMapping("/device-access")
    public R<java.util.List<Map<String, Object>>> deviceAccess() {
        return R.ok(queries.deviceAccess(actor()));
    }

    @SaCheckPermission(value = {"asphaltmes:recipe:publish", "asphaltmes:directory:write"}, mode = SaMode.OR)
    @GetMapping("/device-access/users")
    public R<java.util.List<Map<String, Object>>> deviceAccessUsers() {
        return R.ok(alerts.tenantUsers(actor()));
    }

    @Log(title = "设备采集账号绑定", businessType = BusinessType.GRANT)
    @SaCheckPermission(value = {"asphaltmes:recipe:publish", "asphaltmes:directory:write"}, mode = SaMode.OR)
    @PostMapping("/device-access/{facility}/{userId}")
    public R<Void> bindDevice(@PathVariable long facility, @PathVariable long userId) {
        service.bindDevice(actor(), facility, userId);
        return R.ok();
    }

    @Log(title = "设备采集账号解绑", businessType = BusinessType.GRANT)
    @SaCheckPermission(value = {"asphaltmes:recipe:publish", "asphaltmes:directory:write"}, mode = SaMode.OR)
    @DeleteMapping("/device-access/{facility}/{userId}")
    public R<Void> unbindDevice(@PathVariable long facility, @PathVariable long userId) {
        service.unbindDevice(actor(), facility, userId);
        return R.ok();
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:weigh:view", "asphaltmes:report:view"}, mode = SaMode.OR)
    @GetMapping("/alerts")
    public R<MesQueries.Page> alerts(@RequestParam(defaultValue = "") String status,
                                     @RequestParam(defaultValue = "") String category,
                                     @RequestParam(defaultValue = "1") int page) {
        return R.ok(alerts.list(actor(), status, category, page));
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:weigh:view", "asphaltmes:order:view", "asphaltmes:report:view"}, mode = SaMode.OR)
    @GetMapping("/alerts/open-count")
    public R<Map<String, Long>> openAlertCount() {
        return R.ok(Map.of("count", alerts.openCount(actor())));
    }

    @Log(title = "MES 异常告警处置", businessType = BusinessType.UPDATE)
    @SaCheckPermission(value = {"asphaltmes:quality:write", "asphaltmes:task:write", "asphaltmes:recipe:publish"}, mode = SaMode.OR)
    @PostMapping("/alerts/{id}/ack")
    public R<Void> ackAlert(@PathVariable UUID id, @Valid @RequestBody MesInput.Note input) {
        alerts.ack(actor(), id.toString(), input);
        return R.ok();
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:directory:view", "asphaltmes:report:view"}, mode = SaMode.OR)
    @GetMapping("/station-config")
    public R<MesAlerts.Config> stationConfig() {
        return R.ok(alerts.config(actor().tenant()));
    }

    @Log(title = "站点运行参数配置", businessType = BusinessType.UPDATE)
    @SaCheckPermission(value = {"asphaltmes:directory:write", "asphaltmes:recipe:publish"}, mode = SaMode.OR)
    @PutMapping("/station-config")
    public R<MesAlerts.Config> saveStationConfig(@Valid @RequestBody MesInput.StationConfig input) {
        return R.ok(alerts.saveConfig(actor(), input));
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:directory:view", "asphaltmes:report:view"}, mode = SaMode.OR)
    @GetMapping("/material-thresholds")
    public R<java.util.List<Map<String, Object>>> materialThresholds() {
        return R.ok(alerts.thresholds(actor()));
    }

    @Log(title = "原料储罐及阈值配置", businessType = BusinessType.UPDATE)
    @SaCheckPermission(value = {"asphaltmes:directory:write", "asphaltmes:stock:write"}, mode = SaMode.OR)
    @PutMapping("/material-thresholds/{materialId}")
    public R<Void> saveMaterialThreshold(@PathVariable long materialId, @Valid @RequestBody MesInput.MaterialThreshold input) {
        alerts.saveThreshold(actor(), materialId, input);
        return R.ok();
    }

    @SaCheckPermission("asphaltmes:device:ingest")
    @GetMapping("/devices/facilities/{facility}/recipe-delivery")
    public ResponseEntity<R<Map<String, Object>>> pendingDelivery(@PathVariable long facility) {
        return deviceCall(actor -> deliveries.pending(actor, facility));
    }

    @SaCheckPermission("asphaltmes:device:ingest")
    @PostMapping("/devices/facilities/{facility}/recipe-deliveries/{id}/readback")
    public ResponseEntity<R<Map<String, Object>>> confirmDelivery(@PathVariable long facility, @PathVariable UUID id,
                                                                   @Valid @RequestBody RecipeDelivery.Formula input) {
        return deviceCall(actor -> deliveries.confirm(actor, facility, id.toString(), input));
    }

    @SaCheckPermission("asphaltmes:device:ingest")
    @PostMapping("/devices/facilities/{facility}/scale-events")
    public ResponseEntity<R<Map<String, Object>>> scaleEvent(@PathVariable long facility,
                                                              @Valid @RequestBody DeviceScale.Event input) {
        return deviceCall(actor -> scales.record(actor, facility, input));
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:weigh:view", "asphaltmes:ticket:write",
        "asphaltmes:order:view", "asphaltmes:order:write"}, mode = SaMode.OR)
    @GetMapping("/tasks")
    public R<MesQueries.Page> tasks(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                   @RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "1") int page) {
        return R.ok(queries.tasks(actor(), from, to, status, page));
    }

    @Log(title = "生产任务创建", businessType = BusinessType.INSERT)
    @SaCheckPermission("asphaltmes:task:write")
    @PostMapping("/tasks")
    public R<Map<String, String>> addTask(@Valid @RequestBody MesInput.Plan input) {
        return id(service.createTask(actor(), input));
    }

    @SaCheckPermission(VIEW)
    @GetMapping("/tasks/{task}")
    public R<Map<String, Object>> task(@PathVariable UUID task) {
        return R.ok(queries.taskDetail(actor(), task.toString()));
    }

    @Log(title = "生产任务开工", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:task:write")
    @PostMapping("/tasks/{task}/start")
    public R<Void> start(@PathVariable UUID task) {
        service.startTask(actor(), task.toString());
        return R.ok();
    }

    @Log(title = "生产任务完工", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:task:write")
    @PostMapping("/tasks/{task}/finish")
    public R<Void> finish(@PathVariable UUID task, @Valid @RequestBody MesInput.Note input) {
        service.endTask(actor(), task.toString(), false, input);
        return R.ok();
    }

    @Log(title = "生产任务取消", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:task:write")
    @PostMapping("/tasks/{task}/cancel")
    public R<Void> cancel(@PathVariable UUID task, @Valid @RequestBody MesInput.Note input) {
        service.endTask(actor(), task.toString(), true, input);
        return R.ok();
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:weigh:view", "asphaltmes:ticket:release"}, mode = SaMode.OR)
    @GetMapping("/tasks/{task}/batches")
    public R<MesQueries.Page> batches(@PathVariable UUID task, @RequestParam(defaultValue = "") String quality,
                                     @RequestParam(defaultValue = "1") int page) {
        return R.ok(queries.batches(actor(), task.toString(), quality, page));
    }

    @SaCheckPermission("asphaltmes:batch:write")
    @PostMapping("/tasks/{task}/batches")
    public R<MesService.BatchReceipt> batch(@PathVariable UUID task, @Valid @RequestBody MesInput.Batch input) {
        return R.ok(service.recordBatch(actor(), task.toString(), input, false));
    }

    @SaCheckPermission("asphaltmes:device:ingest")
    @GetMapping("/devices/facilities/{facility}/context")
    public ResponseEntity<R<Map<String, Object>>> deviceContext(@PathVariable long facility) {
        return deviceCall(actor -> queries.deviceContext(actor, facility));
    }

    @SaCheckPermission("asphaltmes:device:ingest")
    @PostMapping("/devices/tasks/{task}/batches")
    public ResponseEntity<R<MesService.BatchReceipt>> deviceBatch(@PathVariable UUID task, @Valid @RequestBody MesInput.Batch input) {
        return deviceCall(actor -> service.recordBatch(actor, task.toString(), input, true));
    }

    @SaCheckPermission("asphaltmes:device:ingest")
    @PostMapping("/devices/tasks/{task}/tickets/{ticket}/weights")
    public ResponseEntity<R<Map<String, Object>>> deviceWeight(@PathVariable UUID task, @PathVariable UUID ticket,
                                                                @Valid @RequestBody MesInput.DeviceWeight input) {
        return deviceCall(actor -> service.deviceWeight(actor, task.toString(), ticket.toString(), input));
    }

    @Log(title = "盘次质检", businessType = BusinessType.INSERT)
    @SaCheckPermission("asphaltmes:quality:write")
    @PostMapping("/tasks/{task}/batches/{batch}/inspect")
    public R<Void> inspect(@PathVariable UUID task, @PathVariable UUID batch, @Valid @RequestBody MesInput.Inspection input) {
        service.inspect(actor(), task.toString(), batch.toString(), input);
        return R.ok();
    }

    @Log(title = "批量抽检质检", businessType = BusinessType.INSERT)
    @SaCheckPermission("asphaltmes:quality:write")
    @PostMapping("/tasks/{task}/batches/inspect-batch")
    public R<Map<String, Integer>> inspectBatch(@PathVariable UUID task, @Valid @RequestBody MesInput.BatchInspection input) {
        return R.ok(Map.of("count", service.inspectBatch(actor(), task.toString(), input)));
    }

    @SaCheckPermission(VIEW)
    @GetMapping("/tasks/{task}/tickets")
    public R<MesQueries.Page> tickets(@PathVariable UUID task, @RequestParam(defaultValue = "1") int page) {
        return R.ok(queries.tickets(actor(), task.toString(), page));
    }

    @SaCheckPermission(value = {VIEW, "asphaltmes:weigh:view"}, mode = SaMode.OR)
    @GetMapping("/tasks/{task}/tickets/{ticket}")
    public R<Map<String, Object>> ticket(@PathVariable UUID task, @PathVariable UUID ticket) {
        return R.ok(queries.ticketDetail(actor(), task.toString(), ticket.toString()));
    }

    @SaCheckPermission("asphaltmes:ticket:write")
    @PostMapping("/tasks/{task}/tickets")
    public R<Map<String, String>> queue(@PathVariable UUID task, @Valid @RequestBody MesInput.Ticket input) {
        return id(service.queue(actor(), task.toString(), input));
    }

    @SaCheckPermission("asphaltmes:ticket:write")
    @PostMapping("/tasks/{task}/tickets/{ticket}/tare")
    public R<Void> tare(@PathVariable UUID task, @PathVariable UUID ticket, @Valid @RequestBody MesInput.Weight input) {
        service.weigh(actor(), task.toString(), ticket.toString(), false, input);
        return R.ok();
    }

    @SaCheckPermission("asphaltmes:ticket:write")
    @PostMapping("/tasks/{task}/tickets/{ticket}/gross")
    public R<Void> gross(@PathVariable UUID task, @PathVariable UUID ticket, @Valid @RequestBody MesInput.Weight input) {
        service.weigh(actor(), task.toString(), ticket.toString(), true, input);
        return R.ok();
    }

    @Log(title = "出厂磅单放行", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:ticket:release")
    @PostMapping("/tasks/{task}/tickets/{ticket}/release")
    public R<Void> release(@PathVariable UUID task, @PathVariable UUID ticket, @Valid @RequestBody MesInput.Release input) {
        service.release(actor(), task.toString(), ticket.toString(), input);
        return R.ok();
    }

    @Log(title = "出厂磅单作废", businessType = BusinessType.UPDATE)
    @SaCheckPermission("asphaltmes:ticket:write")
    @PostMapping("/tasks/{task}/tickets/{ticket}/cancel")
    public R<Void> cancelTicket(@PathVariable UUID task, @PathVariable UUID ticket, @Valid @RequestBody MesInput.Note input) {
        service.cancelTicket(actor(), task.toString(), ticket.toString(), input);
        return R.ok();
    }

    @SaCheckPermission(VIEW)
    @GetMapping("/reports/daily")
    public R<MesQueries.Page> daily(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day,
                                   @RequestParam(defaultValue = "1") int page) {
        return R.ok(queries.daily(actor(), day, page));
    }

    @SaCheckPermission(VIEW)
    @GetMapping("/stock")
    public R<Map<String, Object>> stock(@RequestParam(defaultValue = "1") int page) {
        return R.ok(queries.stock(actor(), page));
    }

    @SaCheckPermission("asphaltmes:stock:write")
    @PostMapping("/stock")
    public R<Void> stock(@Valid @RequestBody MesInput.Movement input) {
        service.stock(actor(), input);
        return R.ok();
    }

    static <T> ResponseEntity<R<T>> deviceCall(java.util.function.Function<MesInput.Actor, T> action) {
        MesInput.Actor actor = actor();
        if (!actor.tenant().equals(LoginHelper.getTenantId())) {
            return ResponseEntity.status(403).body(R.fail(403, "采集接口仅接受登录账号所属站点"));
        }
        try {
            return ResponseEntity.ok(R.ok(action.apply(actor)));
        } catch (ServiceException e) {
            return ResponseEntity.unprocessableEntity().body(R.fail(422, e.getMessage()));
        }
    }

    static MesInput.Actor actor() {
        String tenant = TenantHelper.getTenantId();
        Long user = LoginHelper.getUserId();
        if (tenant == null || tenant.isBlank() || user == null) {
            throw new ServiceException("缺少有效的站点或用户身份");
        }
        return new MesInput.Actor(tenant, user);
    }

    private R<Map<String, String>> id(String id) {
        return R.ok(Map.of("id", id));
    }
}
