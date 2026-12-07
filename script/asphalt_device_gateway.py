"""Local simulated mixer and durable scale gateway. The simulator never talks to physical equipment."""
import argparse
import json
import os
import re
import sqlite3
import time
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, Request, build_opener

MES = "/asphalt-mes"
STATION_ZONE = timezone(timedelta(hours=8))


class Unavailable(Exception):
    """Keep pending events in the local queue."""


class Rejected(Exception):
    """The server has refused the event or readback."""


class EquipmentAdapter:
    """现场拌和楼 PLC/工控机及地磅串口适配器预留基类，现场定制时继承并替换 SimulatedAdapter。"""

    def write_and_readback_recipe(self, formula):
        raise NotImplementedError("请在现场定制适配器中实现工控机配方写入与回读")

    def read_stable_scale(self):
        return None


class SimulatedAdapter(EquipmentAdapter):
    """默认本机模拟适配器：使用本地 SQLite 保存模拟控制器配方寄存器。"""

    def __init__(self, get_fn, put_fn):
        self._get = get_fn
        self._put = put_fn

    def write_and_readback_recipe(self, formula):
        self._put("simulated_controller", formula)
        return self._get("simulated_controller")


class Gateway:
    def __init__(self, state, base, facility, client, tenant, username, password, timeout=10):
        self.state = sqlite3.connect(state, timeout=15, isolation_level=None)
        self.state.row_factory = sqlite3.Row
        self.state.executescript("""
            PRAGMA journal_mode=WAL;
            PRAGMA busy_timeout=15000;
            PRAGMA synchronous=FULL;
            CREATE TABLE IF NOT EXISTS gateway (key TEXT PRIMARY KEY, value TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS outbox (
                seq INTEGER PRIMARY KEY, key TEXT NOT NULL UNIQUE, path TEXT NOT NULL, body TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'PENDING', result TEXT
            );
        """)
        self.base = base.rstrip("/")
        self.facility = str(facility)
        self.client = client
        self.timeout = timeout
        self.credentials = {"username": username, "password": password, "tenantId": tenant,
                            "clientId": client, "grantType": "password"}
        self.token = None
        self.http = build_opener(ProxyHandler({}))
        self.path = MES + "/devices/facilities/" + self.facility
        self.adapter = SimulatedAdapter(self.get, self.put)
        scope = [self.base, str(tenant), self.facility, username]
        self._tx(lambda: self._init_scope(scope))

    def _tx(self, fn):
        self.state.execute("BEGIN IMMEDIATE")
        try:
            res = fn()
            self.state.execute("COMMIT")
            return res
        except Exception:
            self.state.execute("ROLLBACK")
            raise

    def _init_scope(self, scope):
        self.state.execute("INSERT OR IGNORE INTO gateway VALUES('scope',?)", (self.dump(scope),))
        if self.get("scope") != scope:
            raise ValueError("队列文件已绑定另一套服务、站点、设备或账号")

    @staticmethod
    def dump(data):
        return json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":"))

    def get(self, key):
        row = self.state.execute("SELECT value FROM gateway WHERE key=?", (key,)).fetchone()
        return json.loads(row["value"]) if row else None

    def put(self, key, value):
        self.state.execute("INSERT OR REPLACE INTO gateway VALUES(?,?)", (key, self.dump(value)))

    def request(self, path, body=None, *, login=False, _retried=False):
        if not login and self.token is None:
            self.token = self.request("/auth/login", self.credentials, login=True)["access_token"]
        headers = {"clientid": self.client, "Content-Type": "application/json"}
        if not login:
            headers["Authorization"] = "Bearer " + self.token
        request = Request(self.base + path, headers=headers, data=self.dump(body).encode() if body is not None else None)
        try:
            with self.http.open(request, timeout=self.timeout) as response:
                status, payload = response.status, json.load(response)
        except HTTPError as error:
            status = error.code
            try:
                payload = json.load(error)
            except (ValueError, OSError):
                payload = {}
        except (URLError, OSError, ValueError) as error:
            raise Unavailable("服务暂不可达，等待补传") from error
        code = payload.get("code")
        if status == 200 and code == 200:
            return payload.get("data")
        reason = str(payload.get("msg") or f"HTTP {status}")
        if not login and (status == 422 or code == 422 or status == 400):
            raise Rejected(reason)
        if not login and (status == 401 or code == 401):
            self.token = None
            if not _retried:
                return self.request(path, body, login=False, _retried=True)
        if status in (401, 403) or code in (401, 403):
            self.token = None
        raise Unavailable(reason)

    def _rematch_unmatched(self):
        tickets_by_dir = self.get("tickets") or {}
        rows = self.state.execute("SELECT seq,body FROM outbox WHERE status='UNMATCHED' ORDER BY seq").fetchall()
        for row in rows:
            data = json.loads(row["body"])
            direction = data.get("direction")
            vehicle = data.get("vehicle")
            matches = [t for t in tickets_by_dir.get(direction, [])
                       if t["vehicle"] == vehicle and t["status"] in ("QUEUED", "GROSSED", "TARED")]
            if len(matches) == 1:
                bound = matches[0]
                data["ticketId"] = bound["id"]
                if direction == "OUT":
                    data["taskId"] = bound["taskId"]
                self.state.execute("UPDATE outbox SET body=?,status='PENDING',result=NULL WHERE seq=? AND status='UNMATCHED'",
                                   (self.dump(data), row["seq"]))

    def sync(self):
        context_err = None
        try:
            context = self.request(self.path + "/context")
            inbound = self.request(MES + "/station/devices/facilities/" + self.facility + "/inbound")
            def _save_ctx():
                self.put("tickets", {
                    "IN": inbound["tickets"],
                    "OUT": [dict(ticket, taskId=context["task"]["id"]) for ticket in context["tickets"]]
                           if context["active"] else [],
                })
                if context["active"]:
                    self.put("active_task_id", context["task"]["id"])
                else:
                    self.state.execute("DELETE FROM gateway WHERE key='active_task_id'")
                self._rematch_unmatched()
            self._tx(_save_ctx)
        except Unavailable as error:
            context_err = error
        # Deliver pending confirmations/events even if context refresh temporarily failed.
        sent = self.flush()
        if context_err is not None:
            if sent:
                return sent
            raise context_err
        command = self.request(self.path + "/recipe-delivery")
        if command:
            key = "recipe:" + command["id"]
            def _queue_readback():
                if not self.state.execute("SELECT 1 FROM outbox WHERE key=?", (key,)).fetchone():
                    formula = command["formula"]
                    parsed = json.loads(formula) if isinstance(formula, str) else formula
                    actual = self.adapter.write_and_readback_recipe(parsed)
                    self.enqueue(key, self.path + "/recipe-deliveries/" + command["id"] + "/readback", actual)
            self._tx(_queue_readback)
            sent.extend(self.flush())
        return sent

    def enqueue(self, key, path, body):
        payload = self.dump(body)
        self.state.execute("INSERT OR IGNORE INTO outbox(key,path,body) VALUES(?,?,?)", (key, path, payload))
        existing = self.state.execute("SELECT path,body FROM outbox WHERE key=?", (key,)).fetchone()
        if existing["path"] != path or existing["body"] != payload:
            raise ValueError("同一事件编号已关联不同报文")

    def capture(self, direction, stage, vehicle, kg, event_id, measured, stable):
        if not stable:
            return {"state": "IGNORED", "reason": "示值未稳定"}
        if direction not in ("IN", "OUT") or stage not in ("TARE", "GROSS"):
            raise ValueError("必须指定进厂或出厂及称重阶段")
        if not re.fullmatch(r"[A-Za-z0-9_.:-]{1,100}", event_id):
            raise ValueError("事件编号格式无效")
        vehicle = vehicle.strip().upper()
        if not vehicle or len(vehicle) > 32:
            raise ValueError("车牌长度必须为 1–32 字符")
        amount = Decimal(kg)
        if not amount.is_finite() or amount <= 0 or amount >= Decimal("1e12") or amount.normalize().as_tuple().exponent < -3:
            raise ValueError("重量必须为正数，单位 kg，最多三位小数")
        measured = datetime.fromisoformat(measured).replace(microsecond=0)
        if measured.utcoffset() is None:
            raise ValueError("称重时间须带时区偏移")
        data = {"direction": direction, "stage": stage, "vehicle": vehicle, "kg": format(amount.normalize(), "f"),
                "eventId": event_id, "measuredAt": measured.astimezone(STATION_ZONE).isoformat(), "stable": True}
        key = "scale:" + event_id
        def _capture_tx():
            seen = self.state.execute("SELECT body,status FROM outbox WHERE key=?", (key,)).fetchone()
            if seen:
                bound = json.loads(seen["body"])
                if any(bound[k] != v for k, v in data.items()):
                    raise ValueError("同一事件编号已关联不同报文")
                return {"state": seen["status"], "ticketId": bound.get("ticketId"), "duplicate": True}
            tickets = (self.get("tickets") or {}).get(direction, [])
            matches = [ticket for ticket in tickets if ticket["vehicle"] == vehicle
                       and ticket["status"] in ("QUEUED", "GROSSED", "TARED")]
            if len(matches) != 1:
                reason = "未匹配唯一待称磅单，已暂存等待联网重匹配"
                self.state.execute("INSERT INTO outbox(key,path,body,status,result) VALUES(?,?,?,'UNMATCHED',?)",
                                   (key, self.path + "/scale-events", self.dump(data), self.dump({"error": reason})))
                return {"state": "UNMATCHED", "reason": reason}
            bound = matches[0]
            data["ticketId"] = bound["id"]
            if direction == "OUT":
                data["taskId"] = bound["taskId"]
            self.enqueue(key, self.path + "/scale-events", data)
            return {"state": "PENDING", "ticketId": data["ticketId"], "duplicate": False}
        return self._tx(_capture_tx)

    def capture_batch(self, task_id, event_id, batch_no, produced_at, output_kg, temperature, readings):
        if not task_id:
            task_id = self.get("active_task_id")
        if not task_id:
            raise ValueError("未指定 taskId 且本地无缓存活动生产任务，请先执行 sync")
        measured = datetime.fromisoformat(produced_at).replace(microsecond=0)
        if measured.utcoffset() is None:
            raise ValueError("生产时间须带时区偏移")
        data = {
            "eventId": event_id,
            "batchNo": batch_no.strip(),
            "producedAt": measured.astimezone(STATION_ZONE).isoformat(),
            "outputKg": format(Decimal(output_kg).normalize(), "f"),
            "temperature": format(Decimal(temperature).normalize(), "f"),
            "readings": readings,
        }
        key = "batch:" + event_id
        path = MES + "/devices/tasks/" + str(task_id) + "/batches"
        def _batch_tx():
            self.enqueue(key, path, data)
            return {"state": "PENDING", "taskId": str(task_id), "eventId": event_id}
        return self._tx(_batch_tx)

    def flush(self):
        results = []
        for row in self.state.execute("SELECT * FROM outbox WHERE status='PENDING' ORDER BY seq").fetchall():
            try:
                result = self.request(row["path"], json.loads(row["body"]))
                status = "SENT"
            except Rejected as error:
                result, status = {"error": str(error)}, "REJECTED"
            except Unavailable as error:
                results.append({"key": row["key"], "status": "PENDING", "error": str(error)})
                continue
            self._tx(lambda r=row, s=status, res=result: self.state.execute(
                "UPDATE outbox SET status=?,result=? WHERE seq=? AND status='PENDING'",
                (s, self.dump(res), r["seq"])))
            results.append({"key": row["key"], "status": status, "result": result})
        return results

    def close(self):
        self.state.close()


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--state", type=Path, required=True)
    cli.add_argument("--base", default=os.environ.get("MES_GATEWAY_BASE", "http://127.0.0.1:18093/dev-api"))
    cli.add_argument("--allow-insecure-remote", action="store_true", help="允许通过非 HTTPS 访问局域网远端服务")
    cli.add_argument("--facility", required=True, type=int)
    sub = cli.add_subparsers(dest="command", required=True)
    sub.add_parser("sync")
    sub.add_parser("watch")
    sub.add_parser("status")
    capture = sub.add_parser("capture")
    capture.add_argument("direction", choices=["IN", "OUT"])
    capture.add_argument("stage", choices=["TARE", "GROSS"])
    capture.add_argument("vehicle")
    capture.add_argument("kg")
    capture.add_argument("event_id")
    capture.add_argument("--measured-at")
    capture.add_argument("--stable", action="store_true")
    batch = sub.add_parser("batch")
    batch.add_argument("event_id")
    batch.add_argument("batch_no")
    batch.add_argument("output_kg")
    batch.add_argument("temperature")
    batch.add_argument("--readings", required=True, help='JSON 数组，如 [{"bin":"AGG","actualKg":950}]')
    batch.add_argument("--task-id")
    batch.add_argument("--produced-at")
    options = cli.parse_args()
    url = urlsplit(options.base)
    is_loopback = url.hostname in ("127.0.0.1", "::1", "localhost")
    if url.scheme not in ("http", "https") or (url.scheme == "http" and not is_loopback and not options.allow_insecure_remote):
        cli.error("远端服务必须使用 HTTPS，或显式传入 --allow-insecure-remote（仅限内网）")
    credentials = [os.environ.get("MES_GATEWAY_" + key, "") for key in ("CLIENT_ID", "TENANT", "USER", "PASSWORD")]
    if not all(credentials[:3]) or (options.command in ("sync", "watch") and not credentials[-1]):
        cli.error("请提供 MES_GATEWAY_CLIENT_ID、MES_GATEWAY_TENANT、MES_GATEWAY_USER，联网命令需要 MES_GATEWAY_PASSWORD")
    gateway = Gateway(options.state, options.base, options.facility, *credentials)
    try:
        if options.command == "capture":
            instant = options.measured_at or datetime.now(STATION_ZONE).replace(microsecond=0).isoformat()
            print(gateway.dump(gateway.capture(options.direction, options.stage, options.vehicle, options.kg,
                                               options.event_id, instant, options.stable)))
        elif options.command == "batch":
            instant = options.produced_at or datetime.now(STATION_ZONE).replace(microsecond=0).isoformat()
            print(gateway.dump(gateway.capture_batch(options.task_id, options.event_id, options.batch_no,
                                                     instant, options.output_kg, options.temperature,
                                                     json.loads(options.readings))))
        elif options.command == "status":
            print(gateway.dump([dict(row) for row in gateway.state.execute("SELECT * FROM outbox ORDER BY seq")]))
        elif options.command == "sync":
            print(gateway.dump(gateway.sync()))
        else:
            backoff = 3
            while True:
                try:
                    results = gateway.sync()
                    backoff = 3
                    if results:
                        print(gateway.dump(results), flush=True)
                except Unavailable as error:
                    print(str(error), flush=True)
                    backoff = min(backoff * 2, 60)
                time.sleep(backoff)
    except (Unavailable, Rejected, ValueError, InvalidOperation) as error:
        cli.exit(1, str(error) + "\n")
    except KeyboardInterrupt:
        pass
    finally:
        gateway.close()


if __name__ == "__main__":
    main()
