"""Exercise the complete nearest-store flow against an isolated local evaluation stack."""
import uuid

from smoke_test import eventually, send


def run():
    suffix = uuid.uuid4().hex
    product = "nearest-" + suffix
    near, far = "A-" + suffix, "B-" + suffix
    path = "/api/cart/reserve/nearest"
    address = {"latitude": 18.5204, "longitude": 73.8567}

    def seed(store, latitude, units):
        return send("/api/eval/setup", {
            "store_id": store, "product_id": product, "stock": units, "users": 1,
            "location": {"latitude": latitude, "longitude": 73.8567},
        })["users"][0]["token"]

    token = seed(near, 18.521, 1)
    seed(far, 18.55, 2)

    def available(store):
        listing = send(f"/api/stores/{store}/products", token=token)
        return next((row["available"] for row in listing["products"] if row["product_id"] == product), None)

    eventually(lambda: available(near) == 1 and available(far) == 2, "seed snapshots")
    for qty, expected_store in [(2, far), (1, near)]:
        body = {"product_id": product, "qty": qty, "location": address}
        key = f"nearest-{qty}"
        hold = send(path, body, token, key)
        if hold["store_id"] != expected_store or hold != send(path, body, token, key):
            raise RuntimeError("Incorrect store or non-idempotent replay")
        # Checkout accepts only the reservation ID. Do not send coordinates or the selected store.
        order = send("/api/checkout", {"reservation_id": hold["reservation_id"]}, token, "order-" + key)
        eventually(lambda: send("/api/orders/" + order["id"], token=token)["status"] == "CONFIRMED",
                   "order confirmation")
        eventually(lambda: available(expected_store) == 0, "updated Catalog stock")
        print(f"PASS. Quantity {qty} confirmed at store {expected_store[0]}. Replay kept the same hold.")

    sold = send(path, {"product_id": product, "qty": 1, "location": address}, token, "empty", 409)
    if sold.get("code") != "SOLD_OUT":
        raise RuntimeError("Expected SOLD_OUT after the last unit")
    eventually(lambda: len(send("/api/notifications", token=token)["notifications"]) == 2, "buyer inbox")
    print("PASS. Two confirmed orders, two inbox messages and HTTP 409 after all three units sold.")


if __name__ == "__main__":
    run()
