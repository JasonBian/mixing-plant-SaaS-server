"""Write synthetic data to an isolated local RuoYi/MySQL test instance only."""
import json
import os
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone, timedelta
from decimal import Decimal
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, ProxyHandler, build_opener
from uuid import uuid4

STATION_ZONE = timezone(timedelta(hours=8))
BASE = os.environ["MES_SMOKE_BASE"].rstrip("/")
CLIENT = os.environ["MES_SMOKE_CLIENT_ID"]
PASSWORD = os.environ["MES_SMOKE_PASSWORD"]
TENANT = os.environ.get("MES_SMOKE_TENANT", "747401")
OTHER_TENANT = os.environ.get("MES_SMOKE_OTHER_TENANT", "747402")
SUFFIX = uuid4().hex[:8]
MES = "/asphalt-mes"

base_url = urlsplit(BASE)
if base_url.hostname not in ("127.0.0.1", "::1") or base_url.scheme != "http" or base_url.path:
    raise SystemExit("Use a dedicated loopback HTTP fixture instance.")
if TENANT == OTHER_TENANT or "000000" in (TENANT, OTHER_TENANT):
    raise SystemExit("Use two dedicated fixture tenants.")


def call(path, token=None, body=None, *, method=None, ok=True, contains=None, http=None, check=True):
    headers = {"clientid": CLIENT, "Content-Type": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    data = None if body is None else json.dumps(body).encode()
    req = Request(BASE + path, data=data, headers=headers, method=method)
    opener = build_opener(ProxyHandler({}))
    try:
        with opener.open(req, timeout=15) as res:
            status, payload = res.status, json.load(res)
    except HTTPError as err:
        status, payload = err.code, json.load(err)
    success = status == 200 and payload.get("code") == 200
    if check:
        if http is not None:
            assert status == http, (path, status, payload.get("msg"))
        assert success == ok, (path, status, payload.get("msg"))
        if contains:
            assert contains in payload.get("msg", ""), (path, payload.get("msg"))
    return payload.get("data") if check else success


def sign_in(role, tenant=TENANT):
    return call("/auth/login", body={"username": "mes_qa_" + role, "password": PASSWORD, "tenantId": tenant,
                                    "clientId": CLIENT, "grantType": "password"})["access_token"]


def current():
    return datetime.now(STATION_ZONE).replace(microsecond=0)


def main():
    call(MES + "/catalog", ok=False)
    ops = sign_in("ops")
    reviewer = sign_in("review")
    device = sign_in("device")
    unbound = sign_in("unbound")
    reader = sign_in("reader", OTHER_TENANT)
    call(MES + "/catalog", device, ok=False)
    routes = call("/system/menu/getRouters", ops)
    assert any(node["path"] == "/asphalt-station" for node in routes), routes
    catalog = call(MES + "/catalog", ops)
    line = next(row["id"] for row in catalog["facilities"] if row["code"] == "QA-L1")
    mixes = {row["name"]: row["id"] for row in catalog["mixes"]}
    mat = {row["name"]: row["id"] for row in catalog["materials"]}
    aggregate, asphalt = mat["QA 粗骨料"], mat["QA 沥青"]
    assert call(MES + "/catalog", reader)["facilities"] == []
    context = MES + "/devices/facilities/" + line + "/context"
    call(context, unbound, ok=False, http=422, contains="未绑定")
    assert not call(context, device)["active"]

    recipe = {"code": "QA-" + SUFFIX, "revision": 1, "facilityId": line, "mixId": mixes["QA AC-13"],
              "tempMin": 145, "tempMax": 175, "components": [
                  {"materialId": aggregate, "bin": "AGG", "targetPct": 95, "tolerancePct": 0.5},
                  {"materialId": asphalt, "bin": "BINDER", "targetPct": 5, "tolerancePct": 0.5},
              ]}
    call(MES + "/recipes", ops, {**recipe, "components": [recipe["components"][0], recipe["components"][0]]},
         ok=False, contains="仓号不能重复")
    recipe_id = call(MES + "/recipes", ops, recipe)["id"]
    recipe_path = MES + "/recipes/" + recipe_id
    call(recipe_path + "/publish", ops, {}, ok=False, contains="不同于编制人")
    plan = {"orderNo": "QA-PLAN-" + SUFFIX, "customer": "隔离验收客户", "project": "隔离验收工程",
            "destination": "QA 路段", "recipeId": recipe_id, "plannedAt": current().strftime("%Y-%m-%d %H:%M:%S"),
            "plannedKg": 1200}
    call(MES + "/tasks", ops, plan, ok=False, contains="已发布")
    call(recipe_path + "/publish", reviewer, {})
    call(recipe_path, ops, recipe, method="PUT", ok=False, contains="草稿")
    assert call(MES + "/recipes?status=ACTIVE", ops)["total"] >= 1
    task_id = call(MES + "/tasks", ops, plan)["id"]
    task = MES + "/tasks/" + task_id
    call(task, reader, ok=False, contains="不存在")
    assert call(MES + "/tasks", reader)["total"] == 0
    assert call(MES + "/tasks?status=PLANNED", ops)["total"] >= 1
    other_task = MES + "/tasks/" + call(MES + "/tasks", ops, {**plan, "orderNo": plan["orderNo"] + "-2"})["id"]
    call(task + "/start", ops, {})
    active = call(context, device)
    assert active["active"] and active["task"]["id"] == task_id and active["task"]["recipe_code"] == recipe["code"]
    call(other_task + "/start", ops, {}, ok=False, contains="已有生产中")
    call(other_task + "/cancel", ops, {"note": "验收互斥校验"})
    call(recipe_path + "/retire", reviewer, {})

    for material, weight in ((aggregate, 4000), (asphalt, 200)):
        move = {"materialId": material, "source": "RECEIPT", "deltaKg": weight,
                "referenceNo": "QA-IN-" + SUFFIX, "supplier": "隔离验收供应商"}
        call(MES + "/stock", ops, move)
        call(MES + "/stock", ops, move, ok=False, contains="已登记")

    batch = {"eventId": "qa:" + SUFFIX + ":1", "batchNo": "P1", "producedAt": current().isoformat(),
             "outputKg": 1000, "temperature": 155, "readings": [
                 {"bin": "AGG", "actualKg": 950}, {"bin": "BINDER", "actualKg": 50},
             ]}
    device_path = MES + "/devices/tasks/" + task_id
    call(device_path + "/batches", unbound, batch, ok=False, http=422, contains="未绑定")
    call(device_path + "/batches", device, {**batch, "readings": [{"bin": "AGG", "actualKg": 950},
         {"bin": "UNKNOWN", "actualKg": 50}]}, ok=False, http=422, contains="缺少仓位")
    receipt = call(device_path + "/batches", device, batch)
    assert receipt["processPass"] and not receipt["duplicate"]
    replay = {**batch, "readings": list(reversed(batch["readings"]))}
    assert call(device_path + "/batches", device, replay) == {**receipt, "duplicate": True}
    call(device_path + "/batches", device, {**batch, "temperature": 160}, ok=False, http=422, contains="内容不同")

    bad = call(task + "/batches", ops, {**batch, "eventId": "qa:" + SUFFIX + ":2", "batchNo": "P2",
                                       "temperature": 130, "outputKg": 200,
                                       "readings": [{"bin": "AGG", "actualKg": 190}, {"bin": "BINDER", "actualKg": 10}]})
    assert not bad["processPass"]
    call(task + "/finish", ops, {}, ok=False, contains="未完成质检")

    ticket_ids = []
    for index in (1, 2):
        row = call(task + "/tickets", ops, {"ticketNo": f"QA-{SUFFIX}-{index}", "vehicle": f"QA{index}{SUFFIX}", "driver": "验收司机"})
        ticket_ids.append(row["id"])
        ticket = task + "/tickets/" + row["id"]
        call(ticket + "/gross", ops, {"kg": 10600}, ok=False, contains="录皮重")
        if index == 1:
            weight = {"eventId": "qa:scale:" + SUFFIX + ":1", "stage": "TARE",
                      "measuredAt": current().isoformat(), "kg": 10000}
            weight_path = device_path + "/tickets/" + row["id"] + "/weights"
            assert not call(weight_path, device, weight)["duplicate"]
            assert call(weight_path, device, weight)["duplicate"]
            call(weight_path, device, {**weight, "kg": 10001}, ok=False, http=422, contains="内容不同")
        else:
            call(ticket + "/tare", ops, {"kg": 10000})
        call(ticket + "/gross", ops, {"kg": 9999}, ok=False, contains="大于皮重")
        call(ticket + "/gross", ops, {"kg": 10600})

    active = call(context, device)
    assert {row["id"] for row in active["tickets"]} == set(ticket_ids)
    release = {"batchIds": [receipt["id"]]}
    ticket = task + "/tickets/" + ticket_ids[0]
    call(ticket + "/release", ops, release, ok=False, contains="质检通过")
    inspection = {"result": "PASS", "sampleNo": "S1", "reportNo": "R1", "note": "验收合格证据"}
    call(task + "/batches/" + receipt["id"] + "/inspect", ops, inspection)
    call(task + "/batches/" + bad["id"] + "/inspect", ops, inspection, ok=False, contains="超出")
    call(task + "/batches/" + bad["id"] + "/inspect", ops, {**inspection, "result": "FAIL", "note": "超温批次隔离"})
    call(task + "/finish", ops, {}, ok=False, contains="未放行或未作废")
    call(ticket + "/release", ops, {"batchIds": [receipt["id"], bad["id"]]}, ok=False, contains="质检通过")

    def race(ticket_id):
        return call(task + "/tickets/" + ticket_id + "/release", ops, release, check=False)

    with ThreadPoolExecutor(max_workers=2) as pool:
        race_result = list(pool.map(race, ticket_ids))
    assert sum(race_result) == 1, race_result
    winner = ticket_ids[race_result.index(True)]
    loser = ticket_ids[race_result.index(False)]
    call(task + "/tickets/" + loser + "/cancel", ops, {"note": "合格余量不足"})
    bill = call(task + "/tickets/" + winner, ops)
    assert bill["ticket"]["status"] == "RELEASED"
    assert [(x["batch_no"], x["report_no"], Decimal(str(x["allocated_kg"]))) for x in bill["allocations"]] == [
        ("P1", "R1", Decimal(600))
    ]
    totals = call(task, ops)["totals"]
    assert [Decimal(str(totals[key])) for key in ("produced_kg", "rejected_kg", "shipped_kg", "unshipped_kg")] == [1200, 200, 600, 400]
    assert call(task + "/batches?quality=PASS", ops)["total"] == 1
    stock = call(MES + "/stock", ops)
    assert sum(Decimal(str(row["delta_kg"])) for row in stock["ledger"]["rows"] if row["source"] == "BATCH"
               and row["reference_no"] in (receipt["id"], bad["id"])) == -1200
    call(task + "/finish", ops, {}, ok=False, contains="处置说明")
    call(task + "/finish", ops, {"note": "QA：返料 400 kg，不合格料 200 kg 已登记处置"})
    assert call(task, ops)["task"]["status"] == "COMPLETED"
    assert call(device_path + "/batches", device, replay)["duplicate"]
    assert not call(context, device)["active"]
    daily = call(MES + "/reports/daily?day=" + current().date().isoformat(), ops)
    report = next(item for item in daily["rows"] if item["id"] == task_id)
    assert [Decimal(str(report[k])) for k in ("planned_kg", "produced_kg", "shipped_kg", "batch_count", "ticket_count")] == [
        1200, 1200, 600, 2, 1
    ]
    assert call(MES + "/reports/daily?day=" + current().date().isoformat(), reader)["total"] == 0
    print("PASS: login, route, tenant isolation, recipe review, exclusive start, inventory, device replay, quality gates, weighing, concurrent release, traceability, reconciliation, daily report.")


if __name__ == "__main__":
    main()
