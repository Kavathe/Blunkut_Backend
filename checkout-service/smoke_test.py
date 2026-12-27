"""Run only against the isolated local evaluation stack. Requires Python 3.9+."""
import argparse
import json
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError
from urllib.request import Request, urlopen

INVENTORY = "http://127.0.0.1:8081"
CHECKOUT = "http://127.0.0.1:8083"


def call(url, payload=None, token=None, key=None, expected=200):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    body = None if payload is None else json.dumps(payload).encode()
    try:
        with urlopen(Request(url, data=body, headers=headers), timeout=8) as response:
            code, data = response.status, response.read()
    except HTTPError as exc:
        code, data = exc.code, exc.read()
    if code != expected:
        raise RuntimeError(f"{url} returned HTTP {code}, expected {expected}")
    return json.loads(data) if code == 200 else None


def run(expected, timeout):
    sku = {"store_id": "demo", "product_id": "saga-" + uuid.uuid4().hex}
    users = call(INVENTORY + "/api/eval/setup", {**sku, "stock": 1, "users": 2})["users"]
    buyer, other = [user["token"] for user in users]
    reserve = INVENTORY + "/api/cart/reserve"
    item = {**sku, "qty": 1}
    hold = call(reserve, item, buyer)
    checkout = CHECKOUT + "/api/checkout"
    key = str(uuid.uuid4())
    call(checkout, hold, other, key, expected=404)

    def attempt(_):
        return call(checkout, hold, buyer, key)["id"]

    with ThreadPoolExecutor(max_workers=8) as workers:
        ids = set(workers.map(attempt, range(24)))
    if len(ids) != 1:
        raise RuntimeError("Retries returned multiple order IDs")
    order = ids.pop()
    print(f"24 checkout attempts returned one order {order}")
    url = CHECKOUT + "/api/orders/" + order
    call(url, token=other, expected=404)
    end = time.monotonic() + timeout
    last = None
    while time.monotonic() < end:
        status = call(url, token=buyer)["status"]
        if status != last:
            print(status)
            last = status
        if status == expected:
            break
        time.sleep(0.2)
    else:
        raise RuntimeError(f"Expected {expected}, last observed {last}")
    if attempt(0) != order:
        raise RuntimeError("Replay after settlement changed order ID")
    # A confirmed order consumes the only unit. A compensated order returns it.
    call(reserve, item, other, expected=409 if expected == "CONFIRMED" else 200)
    print("PASS. Buyer isolation, duplicate checkout, terminal replay and stock checked.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--expect", choices=("CONFIRMED", "CANCELLED", "REFUNDED"), default="CONFIRMED")
    parser.add_argument("--timeout", type=int, default=20)
    args = parser.parse_args()
    run(args.expect, args.timeout)
