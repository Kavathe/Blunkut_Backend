"""Local evaluation only. Test a sale or read a store report with a short-lived operator token."""
import argparse
import base64
import hmac
import json
import os
import time
import uuid
from urllib.parse import quote

from smoke_test import eventually, send


def local_operator():
    # No new HTTP token issuer. The evaluator already has the local signing key.
    if os.environ.get("INVENTORY_EVAL_ENABLED", "").lower() != "true":
        raise SystemExit("Use the isolated evaluation stack with INVENTORY_EVAL_ENABLED=true.")
    secret = base64.b64decode(os.environ.get("INVENTORY_JWT_SECRET_BASE64", ""), validate=True)
    if len(secret) < 32:
        raise SystemExit("Use the same shell and local JWT key as the running evaluation stack.")

    def b64(data):
        return base64.urlsafe_b64encode(data).rstrip(b"=")

    now = int(time.time())
    claims = {"sub": "local-operator-" + uuid.uuid4().hex, "iss": "blinkut-eval",
              "aud": ["blinkut-catalog"], "scope": "restock:read", "iat": now, "exp": now + 300}
    payload = b64(b'{"alg":"HS256","typ":"JWT"}') + b"." + b64(json.dumps(claims).encode())
    return (payload + b"." + b64(hmac.digest(secret, payload, "sha256"))).decode("ascii")


def report_path(store):
    if not store.strip() or store in (".", "..") or "/" in store or len(store) > 64:
        raise SystemExit("Supply a valid store ID.")
    return "/api/stores/" + quote(store, safe="") + "/restock-suggestions"


def run(operator):
    store = "restock-" + uuid.uuid4().hex
    item = {"store_id": store, "product_id": "tea"}
    path = report_path(store)
    buyer = send("/api/eval/setup", {**item, "stock": 5, "users": 1})["users"][0]["token"]
    send(path, token=buyer, expected=403)

    def status(available, sold):
        rows = send(path, token=operator)["products"]
        return len(rows) == 1 and rows[0]["available"] == available and rows[0]["units_sold"] == sold

    eventually(lambda: status(5, 0), "stock baseline")
    hold = send("/api/cart/reserve", {**item, "qty": 3}, buyer, "reserve-tea")
    eventually(lambda: status(2, 0), "a hold with no sale")
    order = send("/api/checkout", hold, buyer, "buy-tea")
    eventually(lambda: send("/api/orders/" + order["id"], token=buyer)["status"] == "CONFIRMED", "payment")
    eventually(lambda: status(2, 3), "confirmed units")
    again = send("/api/checkout", hold, buyer, "buy-tea")
    if again["id"] != order["id"]:
        raise RuntimeError("Checkout retry changed the order")
    result = send(path, token=operator)
    row = result["products"][0]
    window, cover = result["window_minutes"], result["cover_minutes"]
    target = (3 * cover + window - 1) // window
    if (row["units_sold"], row["target_stock"], row["suggested_qty"]) != (3, target, max(0, target - 2)):
        raise RuntimeError("Unexpected restock calculation after checkout retry")
    print("PASS. A hold counted zero sales, one confirmed order counted three units and buyer access was denied.")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--store", help="Read an existing local store without creating test data")
    options = parser.parse_args()
    token = local_operator()
    if options.store is None:
        run(token)
    else:
        print(json.dumps(send(report_path(options.store), token=token), indent=2))
