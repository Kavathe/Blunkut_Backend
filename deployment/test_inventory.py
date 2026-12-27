"""Exercise the Inventory HTTP API on an isolated, disposable PostgreSQL instance."""
from concurrent.futures import ThreadPoolExecutor
import json
from threading import Barrier
import time
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request
from uuid import UUID, uuid4

STOCK = 4
BUYERS = 16


def request(url, body=None, token=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps(body).encode() if body is not None else None
    client = build_opener(ProxyHandler({}))
    try:
        with client.open(Request(url, data, headers), timeout=12) as response:
            return response.status, json.load(response)
    except HTTPError as error:
        with error:
            return error.code, json.loads(error.read() or b"{}")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(base="http://inventory:8081"):
    deadline = time.monotonic() + 180
    print("Waiting for Inventory and PostgreSQL to start...")
    while time.monotonic() < deadline:
        try:
            status, health = request(base + "/actuator/health")
            if status == 200 and health.get("status") == "UP":
                break
        except OSError:
            pass
        time.sleep(1)
    else:
        raise RuntimeError("Inventory did not become healthy. Check the inventory and db logs.")

    sku = {"store_id": "lab-" + uuid4().hex, "product_id": "tea"}
    status, result = request(base + "/api/eval/setup", dict(sku, stock=STOCK, users=BUYERS))
    require(status == 200, f"Evaluation setup failed with HTTP {status}")
    tokens = [buyer["token"] for buyer in result["users"]]
    require(len(set(tokens)) == BUYERS, "Expected distinct test buyers")
    url = base + "/api/cart/reserve"
    body = dict(sku, qty=1)
    require(request(url, body)[0] == 401, "An anonymous reservation must return HTTP 401")
    print(f"PASS - Inventory is healthy. Anonymous access rejected. Racing {BUYERS} buyers for {STOCK} units.")

    barrier = Barrier(BUYERS, timeout=20)

    def buy(index):
        barrier.wait()
        return request(url, body, tokens[index], "cart-" + str(index))

    with ThreadPoolExecutor(max_workers=BUYERS) as pool:
        results = list(pool.map(buy, range(BUYERS)))
    holds = {}
    for index, (status, data) in enumerate(results):
        if status == 200:
            holds[index] = UUID(data["reservation_id"])
        else:
            require(status == 409 and data.get("code") == "SOLD_OUT",
                    f"Expected SOLD_OUT, received HTTP {status} with code {data.get('code')}")
    require(len(holds) == STOCK and len(set(holds.values())) == STOCK,
            f"Expected {STOCK} unique holds, received {len(holds)} successes")
    print(f"PASS - {STOCK} reservations, {BUYERS - STOCK} sold out, 0 oversell.")

    for index, hold in holds.items():
        status, data = request(url, body, tokens[index], "cart-" + str(index))
        require(status == 200 and UUID(data["reservation_id"]) == hold, "Retry changed the hold")
    print("PASS - Retrying every successful request returned the original reservation IDs.")

    # A new request for the entire stock must fail first, then succeed after expiry.
    def reserve_all():
        return request(url, dict(sku, qty=STOCK), tokens[0], "all-after-expiry")

    status, data = reserve_all()
    require(status == 409 and data.get("code") == "SOLD_OUT", "Expected the stock to remain held")
    print("Waiting for the scheduled worker to release all 4 units (20-second test TTL)...")
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        time.sleep(1)
        status, data = reserve_all()
        if status == 200:
            require(UUID(data["reservation_id"]) not in holds.values(), "Expected a new hold")
            print("PASS - All 4 units became reservable again after expiry.")
            print("INVENTORY TEST PASSED")
            return
        require(status == 409 and data.get("code") == "SOLD_OUT", f"Unexpected HTTP {status}")
    raise RuntimeError("Stock did not return within 60 seconds. Check the expiry worker.")


if __name__ == "__main__":
    run()
