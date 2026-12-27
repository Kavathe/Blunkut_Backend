"""Local evaluation only. --chaos briefly blocks inbox writes and kills the dev worker."""
import argparse
import json
import subprocess
import time
import uuid
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parent
INVENTORY = "http://127.0.0.1:8081"
CHECKOUT = "http://127.0.0.1:8083"
INBOX = "http://127.0.0.1:8084/api/notifications"
COMPOSE = ["docker", "compose", "-f", str(ROOT / "compose.yaml")]
PSQL = COMPOSE + ["exec", "-T", "notification-db", "psql", "-U", "notifications", "-d",
                  "notifications", "-At", "-v", "ON_ERROR_STOP=1", "-c"]


def call(url, token=None, data=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    request = Request(url, None if data is None else json.dumps(data).encode(), headers)
    with urlopen(request, timeout=6) as response:
        return json.load(response)


def wait_for(condition, timeout, description):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if condition():
                return
        except HTTPError as error:
            if error.code not in (502, 503, 504):
                raise
        except (URLError, ConnectionError, TimeoutError):
            pass  # Tomcat may still be starting after the deliberate crash.
        time.sleep(0.35)
    raise RuntimeError("Timed out waiting for " + description)


def sql_true(query):
    return subprocess.check_output(PSQL + [query], cwd=ROOT, text=True, timeout=6).strip() == "t"


def check(chaos):
    sku = {"store_id": "demo", "product_id": "notify-" + uuid.uuid4().hex}
    users = call(INVENTORY + "/api/eval/setup", data={**sku, "stock": 1, "users": 2})["users"]
    buyer, other = [u["token"] for u in users]
    if call(INBOX, buyer)["notifications"]:
        raise RuntimeError("New buyer already has messages")
    hold = call(INVENTORY + "/api/cart/reserve", buyer, {**sku, "qty": 1})
    key = str(uuid.uuid4())
    lock = None
    killed = False
    try:
        if chaos:
            # No table edits. The lock is released automatically at the end of the sleep.
            lock = subprocess.Popen(PSQL + ["""
                begin;
                set local lock_timeout='3s';
                lock table notification in share mode;
                select pg_sleep(18);
                rollback;
                """], cwd=ROOT, stdout=subprocess.DEVNULL)
            wait_for(lambda: sql_true("""
                select exists (select 1 from pg_locks where relation='notification'::regclass
                    and mode='ShareLock' and granted)
                """), 5, "test lock")
        order = call(CHECKOUT + "/api/checkout", buyer, hold, key)["id"]
        if call(CHECKOUT + "/api/checkout", buyer, hold, key)["id"] != order:
            raise RuntimeError("Checkout replay changed order ID")
        if chaos:
            wait_for(lambda: sql_true("""
                select exists (select 1 from pg_locks where relation='notification'::regclass
                    and mode='RowExclusiveLock' and not granted)
                """), 12, "notification insert blocked before commit")
            subprocess.run(COMPOSE + ["kill", "-s", "SIGKILL", "notifications"], cwd=ROOT, check=True)
            killed = True
            print("Worker killed during the insert.")
    finally:
        try:
            if lock is not None:
                lock.wait(timeout=25)
        finally:
            if killed:
                subprocess.run(COMPOSE + ["start", "notifications"], cwd=ROOT, check=True)

    def seen(token):
        return [item["event_type"] for item in call(INBOX, token)["notifications"] if item["order_id"] == order]

    wait_for(lambda: call(CHECKOUT + "/api/orders/" + order, buyer)["status"] == "CONFIRMED", 20, "confirmation")
    wait_for(lambda: seen(buyer) == ["OrderConfirmed"], 120 if chaos else 30, "one confirmation")
    if seen(other) or seen(buyer) != ["OrderConfirmed"]:
        raise RuntimeError("Duplicate or wrong recipient")
    print("PASS. One confirmed order, one inbox item, no item for the second buyer.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--chaos", action="store_true", help="Kill and restart the local Compose worker during delivery")
    check(parser.parse_args().chaos)
