"""Run against an isolated local evaluation stack with default successful mock payments."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
import json
import time
import uuid
from urllib.error import HTTPError
from urllib.request import Request, urlopen

BASE = "http://127.0.0.1:8080"


def request(path, data=None, token=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    payload = None if data is None else json.dumps(data).encode()
    try:
        with urlopen(Request(BASE + path, data=payload, headers=headers), timeout=8) as response:
            code, raw, retry = response.status, response.read(), response.headers.get("Retry-After")
    except HTTPError as exc:
        code, raw, retry = exc.code, exc.read(), exc.headers.get("Retry-After")
    if code == 429 and (retry is None or not retry.isdigit() or int(retry) < 1):
        raise RuntimeError("Missing Retry-After")
    return code, json.loads(raw) if raw else {}, retry


def send(path, body=None, token=None, key=None, expected=200):
    # Admission can return 429 while the waiting room, Redis or a route is busy.
    for attempt in range(10):
        code, payload, retry = request(path, body, token, key)
        if code == 429:
            time.sleep(int(retry) + 0.05)
            continue
        # The first read can exceed the gateway deadline on a cold local JVM.
        if body is None and code in (502, 503, 504) and attempt < 3:
            print(f"Read returned {code}. Retrying after startup.")
            time.sleep(1)
            continue
        if code != expected:
            raise RuntimeError(f"{path} returned {code}, expected {expected}")
        return payload
    raise RuntimeError(f"{path} still waiting after ten attempts")


def call(path, data=None, token=None, key=None, expected=200):
    code, payload, retry = request(path, data, token, key)
    if code != expected:
        raise RuntimeError(f"{path} returned {code}, expected {expected}. Check service logs and demo settings.")
    return payload, retry


def eventually(action, description):
    end = time.monotonic() + 30
    while time.monotonic() < end:
        if action():
            return
        time.sleep(0.35)
    raise RuntimeError("Timed out waiting for " + description)


def run(queue):
    store = "m5-" + uuid.uuid4().hex
    item = {"store_id": store, "product_id": "HOT"}
    setup, _ = call("/api/eval/setup", {**item, "stock": 1, "users": 2})
    first, second = [u["token"] for u in setup["users"]]

    def available():
        listing = send(f"/api/stores/{store}/products", token=first)
        return next((p["available"] for p in listing["products"] if p["product_id"] == "HOT"), None)

    eventually(lambda: available() == 1, "the initial stock snapshot")
    body = {**item, "qty": 1}
    hold, _ = call("/api/cart/reserve", body, first, "cart-one")
    if queue:
        waiting, retry = call("/api/cart/reserve", body, second, "cart-two", 429)
        if waiting["code"] != "WAITING_ROOM" or waiting["position"] != 1:
            raise RuntimeError("Expected the first waiting-room position")
        print(f"HTTP 429, position 1. Retrying after {retry} second(s).")
        time.sleep(int(retry) + 0.1)
    sold, _ = call("/api/cart/reserve", body, second, "cart-two", 409)
    if sold["code"] != "SOLD_OUT":
        raise RuntimeError("Expected a sold-out response from Inventory")
    order, _ = call("/api/checkout", hold, first, "checkout-one")
    replay, _ = call("/api/checkout", hold, first, "checkout-one")
    if replay["id"] != order["id"]:
        raise RuntimeError("Checkout retry changed the order ID")
    eventually(lambda: call("/api/orders/" + order["id"], token=first)[0]["status"] == "CONFIRMED", "payment")
    eventually(lambda: available() == 0, "cache invalidation")
    eventually(lambda: len(call("/api/notifications", token=first)[0]["notifications"]) == 1, "delivery")
    print("PASS. Stock 1 to 0, second buyer sold out, one confirmed order and one inbox message.")


def burst():
    sku = {"store_id": "burst-" + uuid.uuid4().hex, "product_id": "REGULAR"}
    setup, _ = call("/api/eval/setup", {**sku, "stock": 8, "users": 64})
    users = setup["users"]
    barrier = Barrier(64, timeout=15)

    def buy(i):
        barrier.wait()
        return request("/api/cart/reserve", {**sku, "qty": 1}, users[i]["token"], f"reserve-{i}")

    with ThreadPoolExecutor(max_workers=64) as pool:
        attempts = list(pool.map(buy, range(64)))
    counts = Counter(code for code, _, _ in attempts)
    holds = {reply["reservation_id"] for code, reply, _ in attempts if code == 200}
    print("64 simultaneous attempts against eight units. HTTP counts", dict(counts))
    if set(counts) - {200, 409, 429} or counts[200] != 8 or len(holds) != 8:
        raise RuntimeError("Expected eight distinct holds. Use the documented demo limits.")
    if any(reply.get("code") != "SOLD_OUT" for code, reply, _ in attempts if code == 409):
        raise RuntimeError("Unexpected conflict")
    print("PASS. Eight distinct reservations, zero oversell. Every 429 included Retry-After.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--queue", action="store_true", help="Requires FLASH_PRODUCTS=HOT, FLASH_RATE=1 and FLASH_BURST=1")
    parser.add_argument("--burst", action="store_true", help="Also run a separate 64-buyer capacity check")
    options = parser.parse_args()
    run(options.queue)
    if options.burst:
        burst()
