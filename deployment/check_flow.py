"""Local disposable evaluation stack. Uses only the gateway for business requests."""
import argparse
import hmac
import json
import os
from pathlib import Path
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import uuid

import nearest_store_test
import restock_test
import smoke_test as api


KEYS = Path(os.environ.get("LAB_KEYS", "/secrets"))
SERVICES = {"gateway": 8080, "inventory": 8081, "catalog": 8082, "checkout": 8083, "notifications": 8084}


def base(service):
    host = "127.0.0.1" if os.environ.get("PROCESS_LAB") == "1" else service
    return f"http://{host}:{SERVICES[service]}"


api.BASE = base("gateway")


def ready():
    waiting = set(SERVICES)
    deadline = time.monotonic() + 240
    print("Waiting for Spring Boot, database migrations and Kafka consumers...")
    while waiting:
        for name in sorted(waiting):
            try:
                with urlopen(base(name) + "/actuator/health", timeout=3) as res:
                    if json.load(res)["status"] == "UP":
                        waiting.remove(name)
                        print("UP", name)
            except (OSError, URLError):
                pass
        if waiting and time.monotonic() >= deadline:
            raise RuntimeError("Check logs for " + ", ".join(sorted(waiting)))
        if waiting:
            time.sleep(2)
    for name in SERVICES:
        url = base(name) + "/actuator/prometheus"
        try:
            with urlopen(url, timeout=6):
                raise RuntimeError(name + " exposes anonymous metrics")
        except HTTPError as exc:
            if exc.code not in (401, 403):
                raise
        headers = {"X-Metrics-Key": (KEYS / "metrics").read_text(), "X-Correlation-ID": "lab-scrape"}
        with urlopen(Request(url, headers=headers), timeout=10) as res:
            if res.headers.get("X-Correlation-ID") != "lab-scrape" or b"http_server_requests_seconds" not in res.read():
                raise RuntimeError(name + " missing metrics or correlation ID")
    print("PASS. All five services have protected metrics and return correlation IDs.")


def webhook(event, expected=200, age=0, tamper=False):
    raw = json.dumps(event, separators=(",", ":")).encode()
    stamp = str(int(time.time()) - age)
    signature = hmac.digest(b"whsec_aiopen_r2_test", stamp.encode() + b"." + raw, "sha256").hex()
    headers = {"Content-Type": "application/json", "X-Signature": f"t={stamp},v1={signature}"}
    req = Request(api.BASE + "/api/payments/webhook", data=raw + (b" " if tamper else b""), headers=headers)
    try:
        with urlopen(req, timeout=8) as res:
            status = res.status
    except HTTPError as exc:
        status = exc.code
    if status != expected:
        raise RuntimeError(f"Webhook HTTP {status}, expected {expected}")


def compensation(timeout):
    item = {"store_id": "pay-" + uuid.uuid4().hex, "product_id": "REGULAR"}
    users = api.send("/api/eval/setup", {**item, "stock": 1, "users": 2})["users"]
    a, b = [user["token"] for user in users]
    body = {**item, "qty": 1}
    path = "/api/stores/" + item["store_id"] + "/products"

    def stock(qty):
        return any(row["product_id"] == item["product_id"] and row["available"] == qty
                   for row in api.send(path, token=a)["products"])

    api.eventually(lambda: stock(1), "catalog seed")
    api.send("/api/cart/reserve", body, expected=401)
    hold = api.send("/api/cart/reserve", body, a, "cart")
    api.eventually(lambda: stock(0), "reserved stock in catalog")
    api.send("/api/checkout", hold, a, expected=400)
    api.send("/api/checkout", hold, b, "foreign", expected=404)
    order = api.send("/api/checkout", hold, a, "pay")
    order_path = "/api/orders/" + order["id"]
    event = {"event_id": str(uuid.uuid4()), "order_id": order["id"], "status": "FAILED"}
    if not timeout:
        webhook(event, 401, tamper=True)
        webhook(event, 401, age=600)
        webhook(event)
        webhook(event)
        webhook({**event, "status": "SUCCESS"}, 409)
        print("PASS. Rejected altered and stale signatures. Accepted exact replay and rejected conflicting event.")
    api.send(order_path, token=b, expected=404)
    api.eventually(lambda: api.send(order_path, token=a)["status"] == "CANCELLED", "payment cancellation")
    api.eventually(lambda: stock(1), "return of stock to catalog")
    def delivered():
        rows = api.send("/api/notifications", token=a)["notifications"]
        return [(row["order_id"], row["event_type"]) for row in rows] == [(order["id"], "OrderCancelled")]
    api.eventually(delivered, "one cancellation notification")
    if timeout:
        webhook({**event, "status": "SUCCESS"})
        api.eventually(lambda: api.send(order_path, token=a)["status"] == "REFUNDED", "late payment refund")
        print("PASS. Payment timed out, order cancelled and late success refunded.")
    else:
        print("PASS. Checkout requires an idempotency key. Other buyers cannot check out or read this order.")
    new_hold = api.send("/api/cart/reserve", body, b, "released")
    if new_hold["reservation_id"] == hold["reservation_id"]:
        raise RuntimeError("Release reused the previous hold")
    print("PASS. One cancellation notification and the other buyer reserved the released unit.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--timeout", action="store_true", help="Requires LAB_CALLBACKS=false and LAB_TIMEOUT=5s")
    parser.add_argument("--ready", action="store_true", help="Only verify service health and metrics")
    args = parser.parse_args()
    ready()
    if args.ready:
        raise SystemExit(0)
    if args.timeout:
        compensation(True)
    else:
        os.environ["INVENTORY_EVAL_ENABLED"] = "true"
        os.environ["INVENTORY_JWT_SECRET_BASE64"] = (KEYS / "jwt").read_text()
        restock_test.run(restock_test.local_operator())
        api.run(queue=True)
        api.burst()
        compensation(False)
        nearest_store_test.run()
    print("FLOW CHECKS PASSED")
