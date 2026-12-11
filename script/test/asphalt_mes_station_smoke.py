"""Station parity regression. Uses the same two-tenant loopback fixture as asphalt_mes_smoke."""
from decimal import Decimal

from asphalt_mes_smoke import MES, SUFFIX, OTHER_TENANT, call, current, sign_in

STATION = MES + "/station"


def kg(value):
    return Decimal(str(value))


def main():
    ops = sign_in("ops")
    reviewer = sign_in("review")
    device = sign_in("device")
    unbound = sign_in("unbound")
    reader = sign_in("reader", OTHER_TENANT)
    today = current().date().isoformat()
    datetime = current().strftime("%Y-%m-%d %H:%M:%S")

    def create_master(kind, code, name, **fields):
        call(f"{STATION}/directory/{kind}/{code}", ops, {"name": name, "active": True, **fields}, method="PUT")

    name = "供应商" + SUFFIX
    for kind in ("SUPPLIER", "FLEET", "VEHICLE", "DRIVER", "RATE"):
        value = {"SUPPLIER": name, "FLEET": "验收车队", "VEHICLE": "QA" + SUFFIX, "DRIVER": "验收司机", "RATE": "验收价"}[kind]
        extra = {"fleetCode": SUFFIX} if kind in ("VEHICLE", "DRIVER") else {"ratePerTonne": 50} if kind == "RATE" else {}
        create_master(kind, SUFFIX, value, **extra)
    assert call(f"{STATION}/directory/SUPPLIER?q={SUFFIX}", ops)["total"] == 1
    assert call(f"{STATION}/directory/SUPPLIER?q={SUFFIX}", reader)["total"] == 0

    catalog = call(MES + "/catalog", ops)
    line = next(row["id"] for row in catalog["facilities"] if row["code"] == "QA-L1")
    target = next(row["id"] for row in catalog["facilities"] if row["code"] == "QA-L2")
    mix = next(row["id"] for row in catalog["mixes"] if row["name"] == "QA AC-13")
    ids = {row["name"]: row["id"] for row in catalog["materials"]}
    aggregate, asphalt = ids["QA 粗骨料"], ids["QA 沥青"]
    inbound = call(STATION + "/inbound", ops, {"ticketNo": "IN-" + SUFFIX, "facilityId": line, "materialId": aggregate,
                                              "supplierCode": SUFFIX, "lotNo": "LOT-" + SUFFIX, "vehicle": "IN" + SUFFIX})["id"]
    path = STATION + "/inbound/" + inbound
    in_weight = STATION + "/devices/inbound/" + inbound + "/weights"
    ctx = f"{STATION}/devices/facilities/{line}/inbound"
    call(ctx, unbound, ok=False, http=422, contains="未绑定")
    assert next(row for row in call(ctx, device)["tickets"] if row["id"] == inbound)["status"] == "QUEUED"
    call(path + "/weight/TARE", ops, {"kg": 10000}, ok=False, contains="先录毛重")
    plate = f"{STATION}/tickets/IN/{inbound}/plate"
    call(plate, ops, {"vehicle":"FIX" + SUFFIX,"reason":"更正验收车牌"})
    assert call(f"{STATION}/tickets/IN/{inbound}", ops)["corrections"][0]["corrected_vehicle"] == "FIX" + SUFFIX.upper()
    payload = {"eventId": "station:" + SUFFIX + ":in:gross", "stage": "GROSS", "kg": 11500, "measuredAt": current().isoformat(), "vehicle":"FIX" + SUFFIX}
    call(in_weight, device, {**payload, "vehicle":"WRONG"}, ok=False, http=422, contains="车牌与磅单不符")
    assert not call(in_weight, device, payload)["duplicate"]
    assert call(in_weight, device, payload)["duplicate"]
    call(plate, ops, {"vehicle":"SECOND" + SUFFIX,"reason":"迟到更正"}, ok=False, contains="首次称重")
    call(in_weight, device, {**payload, "kg": 11501}, ok=False, http=422, contains="报文内容不同")
    call(path + "/weight/TARE", ops, {"kg": 11501}, ok=False, contains="必须小于")
    call(path + "/weight/TARE", ops, {"kg": 10000})
    call(path + "/receive", ops, {"note": "隔离验收入库"})
    call(path + "/receive", ops, {}, ok=False, contains="完成毛重")
    assert call(in_weight, device, payload)["duplicate"]
    detail = call(f"{STATION}/tickets/IN/{inbound}", ops)
    assert kg(detail["ticket"]["net_kg"]) == 1500 and detail["ticket"]["status"] == "RECEIVED"
    assert detail["printIssueCount"] == 0
    call(f"{STATION}/tickets/IN/{inbound}", reader, ok=False, contains="不存在")
    print_path = f"{STATION}/tickets/IN/{inbound}/print"
    call(print_path, reader, {}, ok=False)
    assert call(print_path, ops, {})["issueNo"] == 1
    call(print_path, ops, {}, ok=False, contains="补打")
    assert call(print_path, ops, {"note": "验收补打"})["issueNo"] == 2
    assert call(f"{STATION}/prints?q=IN-{SUFFIX}&from={today}&to={today}", ops)["total"] == 2
    stock = call(MES + "/stock", ops)
    credited = [row for row in stock["ledger"]["rows"] if row["reference_no"] == "IN-" + SUFFIX]
    assert len(credited) == 1 and kg(credited[0]["delta_kg"]) == 1500

    def recipe(facility_id):
        rec = call(MES + "/recipes", ops, {"code": "P-" + SUFFIX, "revision": 1, "facilityId": facility_id, "mixId": mix,
            "tempMin": 145, "tempMax": 175, "components": [
                {"materialId": aggregate, "bin": "AGG", "targetPct": 95, "tolerancePct": 0.5},
                {"materialId": asphalt, "bin": "BINDER", "targetPct": 5, "tolerancePct": 0.5},
            ]})["id"]
        call(MES + "/recipes/" + rec + "/publish", reviewer, {})
        return rec

    source_recipe, target_recipe = recipe(line), recipe(target)
    order_data = {"orderNo": "SO-" + SUFFIX, "contractNo": "CON-" + SUFFIX, "customer": "验收客户", "project": "验收工程",
                  "destination": "验收标段", "mixId": mix, "orderedKg": 1000, "requestedAt": datetime}
    order = call(STATION + "/orders", ops, order_data)["id"]
    order_path = STATION + "/orders/" + order
    call(order_path, reader, ok=False, contains="不存在")
    call(order_path, ops, {**order_data, "destination": "验收施工区"}, method="PUT")
    schedule = {"taskNo": "TS-" + SUFFIX, "recipeId": source_recipe, "plannedAt": datetime, "plannedKg": 1000}
    call(order_path + "/schedule", ops, schedule, ok=False, contains="审核通过")
    call(order_path + "/submit", ops, {})
    review = {"result": "APPROVE", "note": "验收复核通过"}
    call(order_path + "/review", ops, review, ok=False, contains="提交人")
    call(order_path + "/review", reviewer, review)
    call(order_path + "/schedule", ops, {**schedule, "plannedKg": 1001}, ok=False, contains="超出")
    source_task = call(order_path + "/schedule", ops, schedule)["id"]

    transfer = call(STATION + "/transfers", ops, {"taskId": source_task, "replacementRecipeId": target_recipe, "reason": "测试转线"})["id"]
    call(f"{STATION}/transfers/{transfer}/review", ops, review, ok=False, contains="申请人")
    call(f"{STATION}/transfers/{transfer}/review", reviewer, review)
    state = call(order_path, ops)
    assert sum(row["status"] == "CANCELLED" for row in state["tasks"]) == 1
    task = next(row["id"] for row in state["tasks"] if row["status"] == "PLANNED")
    call(order_path + "/complete", reviewer, {"note": "测试"}, ok=False, contains="未完成")
    task_path = MES + "/tasks/" + task
    call(task_path + "/start", ops, {})
    ticket = call(STATION + "/dispatch", ops, {"taskId": task, "ticketNo": "OUT-" + SUFFIX, "vehicleCode": SUFFIX,
                                             "driverCode": SUFFIX, "rateCode": SUFFIX})["id"]
    create_master("RATE", SUFFIX, "验收新运价", ratePerTonne=100)
    ticket_path = task_path + "/tickets/" + ticket
    call(ticket_path + "/tare", ops, {"kg": 10000})
    call(ticket_path + "/gross", ops, {"kg": 11000})
    batch = call(task_path + "/batches", ops, {"eventId": "station:" + SUFFIX + ":batch", "batchNo": "P1",
        "producedAt": current().isoformat(), "outputKg": 1000, "temperature": 155,
        "readings": [{"bin":"AGG","actualKg":950}, {"bin":"BINDER","actualKg":50}]})["id"]
    call(task_path + "/batches/" + batch + "/inspect", ops, {
        "result": "PASS", "sampleNo": "S1", "reportNo": "R1", "note": "验收",
        "attachmentUrl": "https://example.invalid/reports/R1.pdf"
    })
    assert any(row["id"] == batch and row.get("attachment_url") == "https://example.invalid/reports/R1.pdf"
               for row in call(task_path + "/batches", ops)["rows"])
    call(ticket_path + "/release", ops, {"batchIds": [batch]})
    assert call(f"{STATION}/tickets/OUT/{ticket}/print", ops, {})["issueNo"] == 1
    assert call(ticket_path, ops)["printIssueCount"] == 1
    call(task_path + "/finish", ops, {})
    call(order_path + "/complete", reviewer, {"note": "任务完成"})

    return_body = {"ticketId":ticket,"referenceNo":"RETURN-"+SUFFIX,"returnedKg":100,"evidenceNo":"RET-SCALE-01","reason":"验收退货"}
    returned = call(STATION + "/returns", ops, return_body)["id"]
    call(STATION + "/returns", ops, {**return_body,"referenceNo":"OTHER-"+SUFFIX,"returnedKg":901}, ok=False, contains="超出")
    call(STATION + "/returns/" + returned + "/review", reviewer, review)

    material = next(row for row in call(MES + "/stock", ops)["balance"] if str(row["material_id"]) == aggregate)
    ledger = kg(material["balance_kg"])
    take = {"materialId":aggregate,"referenceNo":"TAKE-"+SUFFIX,"countedKg":float(ledger - 10),"note":"验收盘亏"}
    call(STATION + "/stocktake", ops, take)
    call(STATION + "/stocktake", ops, take, ok=False, contains="已使用")

    def report(type_name):
        return call(f"{STATION}/reports/{type_name}?from={today}&to={today}", ops)["rows"]

    freight = next(row for row in report("FREIGHT") if row["rate_code"].lower() == SUFFIX)
    assert kg(freight["rate_per_tonne"]) == 50 and kg(freight["calculated_amount"]) == 45
    assert any(row["ticket_no"] == "OUT-" + SUFFIX and kg(row["returned_kg"]) == 100 for row in report("SHIPMENTS"))
    assert any(row["reference_no"] == "IN-" + SUFFIX and row["lot_no"] == "LOT-" + SUFFIX for row in report("RECEIPTS"))
    material_by_vehicle = {row["material_name"]: kg(row["apportioned_kg"]) for row in report("VEHICLE_MATERIAL") if row["ticket_no"] == "OUT-" + SUFFIX}
    assert material_by_vehicle == {"QA 粗骨料": 950, "QA 沥青": 50}
    assert any(row["reference_no"] == "TAKE-" + SUFFIX and kg(row["delta_kg"]) == -10 for row in report("STOCKTAKE"))
    for kind in ("PROGRESS", "PLAN", "SALES", "SHIFT_OUTPUT", "SHIFT_SHIPMENT", "MATERIAL", "BALANCE"):
        assert report(kind), kind
    assert call(f"{STATION}/reports/FREIGHT?from={today}&to={today}", reader)["total"] == 0

    # v2 验收：站点参数配置、原料储罐阈值、设备账号绑定管理及告警中心
    orig_cfg = call(MES + "/station-config", ops)
    updated_cfg = call(MES + "/station-config", ops, {"shiftMode": "TWO_SHIFT_08_20", "allowNegativeStock": True}, method="PUT")
    assert updated_cfg["shiftMode"] == "TWO_SHIFT_08_20"
    call(MES + "/station-config", ops, {
        "shiftMode": orig_cfg.get("shiftMode", "THREE_SHIFT"),
        "allowNegativeStock": bool(orig_cfg.get("allowNegativeStock", True))
    }, method="PUT")

    call(f"{MES}/material-thresholds/{aggregate}", ops, {"siloName": "1号冷料仓", "minKg": 100.0}, method="PUT")
    thresholds = call(MES + "/material-thresholds", ops)
    assert any(str(row["material_id"]) == str(aggregate) and row.get("silo_name") == "1号冷料仓" for row in thresholds)

    tenant_users = call(MES + "/device-access/users", ops)
    assert tenant_users
    device_access_rows = call(MES + "/device-access", ops)
    assert any(str(row["facility_id"]) == str(facility1) for row in device_access_rows)

    open_count = call(MES + "/alerts/open-count", ops)["count"]
    alerts_page = call(MES + "/alerts?status=OPEN", ops)
    assert isinstance(open_count, int) and "rows" in alerts_page
    if alerts_page["rows"]:
        call(f"{MES}/alerts/{alerts_page['rows'][0]['id']}/ack", ops, {"note": "自动化回归确认"})

    print("PASS: archives, inbound scale/replay, atomic inventory receipt, print issue/reprint audit, order review, transfer, dispatch, return limits, stocktake, all 12 station reports, v2 config/thresholds/device-access/alerts.")


if __name__ == "__main__":
    main()
