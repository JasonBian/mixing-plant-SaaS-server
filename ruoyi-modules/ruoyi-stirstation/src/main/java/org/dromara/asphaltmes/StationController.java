package org.dromara.asphaltmes;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.domain.R;
import org.dromara.common.log.annotation.Log;
import org.dromara.common.log.enums.BusinessType;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.dromara.asphaltmes.AsphaltMesController.actor;
import static org.dromara.asphaltmes.AsphaltMesController.deviceCall;

@RestController
@RequestMapping("/asphalt-mes/station")
@RequiredArgsConstructor
public class StationController {
    private static final String WEIGH_VIEW = "asphaltmes:weigh:view";
    private static final String INBOUND = "asphaltmes:weigh:inbound";
    private static final String PRINT = "asphaltmes:weigh:print";
    private static final String ORDER_VIEW = "asphaltmes:order:view";
    private static final String ORDER_WRITE = "asphaltmes:order:write";
    private static final String ORDER_REVIEW = "asphaltmes:order:review";
    private static final String INGEST = "asphaltmes:device:ingest";
    private static final String REPORT = "asphaltmes:report:view";

    private final StationWeighing weighing;
    private final StationOrders orders;
    private final StationReporting reporting;

    @SaCheckPermission(value = {"asphaltmes:directory:view", WEIGH_VIEW}, mode = SaMode.OR)
    @GetMapping("/directory/{kind}")
    public R<MesQueries.Page> directory(@PathVariable StationInput.Kind kind, @RequestParam(defaultValue = "true") boolean active,
                                        @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "1") int page) {
        return R.ok(weighing.directory(actor(), kind, active, page, q));
    }

    @SaCheckPermission("asphaltmes:directory:write")
    @PutMapping("/directory/{kind}/{code}")
    public R<Void> directory(@PathVariable StationInput.Kind kind, @PathVariable String code, @Valid @RequestBody StationInput.Directory input) {
        weighing.directory(actor(), kind, code, input);
        return R.ok();
    }

    @SaCheckPermission(value = {WEIGH_VIEW, ORDER_VIEW}, mode = SaMode.OR)
    @GetMapping("/tickets")
    public R<MesQueries.Page> tickets(@RequestParam StationInput.Direction direction, @RequestParam(defaultValue = "") String status,
                                      @RequestParam(defaultValue = "") String q,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                      @RequestParam(defaultValue = "1") int page) {
        if (direction == StationInput.Direction.IN) {
            cn.dev33.satoken.stp.StpUtil.checkPermission(WEIGH_VIEW);
        }
        return R.ok(weighing.tickets(actor(), direction, status, q, from, to, page));
    }

    @SaCheckPermission(WEIGH_VIEW)
    @GetMapping("/tickets/{direction}/{id}")
    public R<Map<String, Object>> ticket(@PathVariable StationInput.Direction direction, @PathVariable UUID id) {
        return R.ok(weighing.ticket(actor(), direction, id.toString()));
    }

    @SaCheckPermission(INBOUND)
    @PostMapping("/inbound")
    public R<Map<String, String>> inbound(@Valid @RequestBody StationInput.Inbound input) {
        return id(weighing.inbound(actor(), input));
    }

    @SaCheckPermission(INBOUND)
    @PostMapping("/inbound/{id}/weight/{stage}")
    public R<Void> weight(@PathVariable UUID id, @PathVariable MesInput.Stage stage, @Valid @RequestBody MesInput.Weight input) {
        weighing.weight(actor(), id.toString(), stage, input);
        return R.ok();
    }

    @SaCheckPermission(INGEST)
    @GetMapping("/devices/facilities/{facility}/inbound")
    public ResponseEntity<R<Map<String, Object>>> inboundContext(@PathVariable long facility) {
        return deviceCall(actor -> weighing.deviceContext(actor, facility));
    }

    @SaCheckPermission(INGEST)
    @PostMapping("/devices/inbound/{id}/weights")
    public ResponseEntity<R<Map<String, Object>>> inboundWeight(@PathVariable UUID id, @Valid @RequestBody MesInput.DeviceWeight input) {
        return deviceCall(actor -> weighing.deviceWeight(actor, id.toString(), input));
    }

    @Log(title = "来料入库确认", businessType = BusinessType.UPDATE)
    @SaCheckPermission(INBOUND)
    @PostMapping("/inbound/{id}/receive")
    public R<Void> receive(@PathVariable UUID id, @Valid @RequestBody MesInput.Note input) {
        weighing.finishInbound(actor(), id.toString(), false, input);
        return R.ok();
    }

    @Log(title = "来料磅单作废", businessType = BusinessType.UPDATE)
    @SaCheckPermission(INBOUND)
    @PostMapping("/inbound/{id}/cancel")
    public R<Void> cancelInbound(@PathVariable UUID id, @Valid @RequestBody MesInput.Note input) {
        weighing.finishInbound(actor(), id.toString(), true, input);
        return R.ok();
    }

    @Log(title = "档案派车", businessType = BusinessType.INSERT)
    @SaCheckPermission("asphaltmes:ticket:write")
    @PostMapping("/dispatch")
    public R<Map<String, String>> dispatch(@Valid @RequestBody StationInput.Outbound input) {
        return id(weighing.dispatch(actor(), input));
    }

    @Log(title = "磅单打印", businessType = BusinessType.OTHER)
    @SaCheckPermission(PRINT)
    @PostMapping("/tickets/{direction}/{id}/print")
    public R<Map<String, Integer>> print(@PathVariable StationInput.Direction direction, @PathVariable UUID id, @Valid @RequestBody MesInput.Note input) {
        return R.ok(Map.of("issueNo", weighing.issue(actor(), direction, id.toString(), input)));
    }

    @SaCheckPermission(WEIGH_VIEW)
    @GetMapping("/prints")
    public R<MesQueries.Page> prints(@RequestParam(defaultValue = "") String q,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                     @RequestParam(defaultValue = "1") int page) {
        return R.ok(weighing.printHistory(actor(), q, from, to, page));
    }

    @Log(title = "磅单车牌更正", businessType = BusinessType.UPDATE)
    @SaCheckPermission(value = {INBOUND, "asphaltmes:ticket:write"}, mode = SaMode.OR)
    @PostMapping("/tickets/{direction}/{id}/plate")
    public R<Void> correctPlate(@PathVariable StationInput.Direction direction, @PathVariable UUID id,
                                @Valid @RequestBody StationInput.PlateCorrection input) {
        cn.dev33.satoken.stp.StpUtil.checkPermission(direction == StationInput.Direction.IN ? INBOUND : "asphaltmes:ticket:write");
        weighing.correctPlate(actor(), direction, id.toString(), input);
        return R.ok();
    }

    @SaCheckPermission(ORDER_VIEW)
    @GetMapping("/orders")
    public R<MesQueries.Page> orders(@RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "") String q,
                                     @RequestParam(defaultValue = "1") int page) {
        return R.ok(orders.orders(actor(), status, q, page));
    }

    @SaCheckPermission(ORDER_VIEW)
    @GetMapping("/orders/{id}")
    public R<Map<String, Object>> order(@PathVariable UUID id) {
        return R.ok(orders.order(actor(), id.toString()));
    }

    @SaCheckPermission(ORDER_WRITE)
    @PostMapping("/orders")
    public R<Map<String, String>> addOrder(@Valid @RequestBody StationInput.Order input) {
        return id(orders.save(actor(), null, input));
    }

    @SaCheckPermission(ORDER_WRITE)
    @PutMapping("/orders/{id}")
    public R<Map<String, String>> editOrder(@PathVariable UUID id, @Valid @RequestBody StationInput.Order input) {
        return id(orders.save(actor(), id.toString(), input));
    }

    @SaCheckPermission(ORDER_WRITE)
    @PostMapping("/orders/{id}/submit")
    public R<Void> submit(@PathVariable UUID id) {
        orders.submit(actor(), id.toString());
        return R.ok();
    }

    @Log(title = "订单审核", businessType = BusinessType.UPDATE)
    @SaCheckPermission(ORDER_REVIEW)
    @PostMapping("/orders/{id}/review")
    public R<Void> review(@PathVariable UUID id, @Valid @RequestBody StationInput.Review input) {
        orders.review(actor(), id.toString(), input);
        return R.ok();
    }

    @Log(title = "订单完成", businessType = BusinessType.UPDATE)
    @SaCheckPermission(ORDER_REVIEW)
    @PostMapping("/orders/{id}/complete")
    public R<Void> complete(@PathVariable UUID id, @Valid @RequestBody MesInput.Note input) {
        orders.close(actor(), id.toString(), false, input);
        return R.ok();
    }

    @Log(title = "订单取消", businessType = BusinessType.UPDATE)
    @SaCheckPermission(ORDER_REVIEW)
    @PostMapping("/orders/{id}/cancel")
    public R<Void> cancel(@PathVariable UUID id, @Valid @RequestBody MesInput.Note input) {
        orders.close(actor(), id.toString(), true, input);
        return R.ok();
    }

    @Log(title = "订单排产", businessType = BusinessType.INSERT)
    @SaCheckPermission(ORDER_WRITE)
    @PostMapping("/orders/{id}/schedule")
    public R<Map<String, String>> schedule(@PathVariable UUID id, @Valid @RequestBody StationInput.Schedule input) {
        return id(orders.schedule(actor(), id.toString(), input));
    }

    @SaCheckPermission(ORDER_VIEW)
    @GetMapping("/transfers")
    public R<MesQueries.Page> transfers(@RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "1") int page) {
        return R.ok(orders.transfers(actor(), status, page));
    }

    @SaCheckPermission(ORDER_WRITE)
    @PostMapping("/transfers")
    public R<Map<String, String>> transfer(@Valid @RequestBody StationInput.Transfer input) {
        return id(orders.requestTransfer(actor(), input));
    }

    @Log(title = "转线审核", businessType = BusinessType.UPDATE)
    @SaCheckPermission(ORDER_REVIEW)
    @PostMapping("/transfers/{id}/review")
    public R<Void> reviewTransfer(@PathVariable UUID id, @Valid @RequestBody StationInput.Review input) {
        orders.reviewTransfer(actor(), id.toString(), input);
        return R.ok();
    }

    @SaCheckPermission(ORDER_VIEW)
    @GetMapping("/returns")
    public R<MesQueries.Page> returns(@RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "1") int page) {
        return R.ok(orders.returns(actor(), status, page));
    }

    @Log(title = "退货申请", businessType = BusinessType.INSERT)
    @SaCheckPermission(ORDER_WRITE)
    @PostMapping("/returns")
    public R<Map<String, String>> returned(@Valid @RequestBody StationInput.Returned input) {
        return id(orders.requestReturn(actor(), input));
    }

    @Log(title = "退货审核", businessType = BusinessType.UPDATE)
    @SaCheckPermission(ORDER_REVIEW)
    @PostMapping("/returns/{id}/review")
    public R<Void> reviewReturn(@PathVariable UUID id, @Valid @RequestBody StationInput.Review input) {
        orders.reviewReturn(actor(), id.toString(), input);
        return R.ok();
    }

    @SaCheckPermission(REPORT)
    @GetMapping("/reports/{kind}")
    public R<MesQueries.Page> report(@PathVariable StationReporting.Report kind,
                                    @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                    @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                    @RequestParam(defaultValue = "1") int page) {
        return R.ok(reporting.report(actor(), kind, from, to, page));
    }

    @Log(title = "原料实盘记账", businessType = BusinessType.INSERT)
    @SaCheckPermission("asphaltmes:report:stocktake")
    @PostMapping("/stocktake")
    public R<Void> stocktake(@Valid @RequestBody StationInput.Stocktake input) {
        reporting.stocktake(actor(), input);
        return R.ok();
    }

    private R<Map<String, String>> id(String id) {
        return R.ok(Map.of("id", id));
    }
}
