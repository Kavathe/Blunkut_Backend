"""Read-only checkout investigation. CLI uses only the Python standard library."""
import argparse
from collections import Counter
from datetime import datetime, timedelta, timezone
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import threading
from urllib.parse import urlencode
from urllib.request import build_opener, ProxyHandler

HERE = Path(__file__).resolve().parent
GATEWAY, CHECKOUT = "api-gateway", "checkout-service"
OUTCOMES = {"ok", "client_error", "shed", "server_error"}
ID = re.compile(r"[A-Za-z0-9._-]{1,64}")
REASONS = {
    "INVENTORY_IO": "Checkout could not complete the Inventory HTTP exchange",
    "INVENTORY_TIMEOUT": "Checkout timed out calling Inventory",
    "INVENTORY_HTTP_ERROR": "Inventory returned an unexpected HTTP status",
    "INVENTORY_AUTH": "Inventory rejected the service credentials",
    "INVENTORY_INVALID_REPLY": "Checkout could not read the Inventory reply",
    "INVENTORY_OVERLOADED": "Inventory returned HTTP 429 to Checkout",
    "INVENTORY_INTERRUPTED": "The Inventory call was interrupted",
    "UPSTREAM_TIMEOUT": "The gateway timed out waiting for Checkout",
    "UPSTREAM_UNAVAILABLE": "The gateway could not complete the Checkout HTTP exchange",
    "GATEWAY_STOPPING": "The gateway was interrupted during forwarding",
    "ADMISSION_UNAVAILABLE": "The gateway could not reach admission control",
    "OVERLOADED": "The gateway had no free checkout slots",
    "RATE_LIMITED": "The gateway enforced its request limit",
}


def minute(at):
    if not re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d(?::00)?(?:Z|[+-]\d\d:\d\d)", at):
        raise ValueError("Provide a minute with its date and UTC offset, e.g. 2026-12-27T20:03+05:30")
    start = datetime.fromisoformat(at.replace("Z", "+00:00"))
    return start, start + timedelta(minutes=1)


def query(expression, end):
    # Fixed loopback destination and query templates. No user-supplied URLs or PromQL.
    params = urlencode({"query": expression, "time": end.timestamp() - 0.001})
    with build_opener(ProxyHandler({})).open("http://127.0.0.1:9090/api/v1/query?" + params, timeout=4) as r:
        response = json.load(r)
    if response["status"] != "success" or response.get("warnings"):
        raise ValueError("Incomplete Prometheus result")
    for row in response["data"]["result"]:
        value = float(row["value"][1])
        if math.isfinite(value):
            yield row["metric"], value


def metrics(end, minutes):
    window = f"[{minutes}m]"
    expr = "sum by (service, outcome) (increase(blinkut_checkout_requests_total" + window + "))"
    values = {GATEWAY: {}, CHECKOUT: {}}
    for tags, value in query(expr, end):
        service, outcome = tags["service"], tags["outcome"]
        if service in values and outcome in OUTCOMES:
            values[service][outcome] = round(value / minutes, 3)
    # The bundled collector polls once per five seconds. Missing samples are evidence gaps.
    samples = {tags["app"]: int(count) for tags, count in
               query('sum_over_time(up{job="blinkut"}' + window + ')', end)}
    return {"estimated_per_minute": values, "successful_scrapes": samples,
            "expected_per_target": 12 * minutes}


def lines(start, end):
    # The host can set this for a saved JSONL export. Tool callers cannot select files.
    if path := os.getenv("BLINKUT_LOG_FILE"):
        with open(path, encoding="utf-8", errors="replace") as source:
            yield from source
        return
    # Use the existing gateway Compose file to avoid requiring monitoring secrets for log reads.
    command = ["docker", "compose", "-p", "blinkut-inventory-dev", "-f",
               str(HERE.parent / "api-gateway" / "compose.yaml"), "logs", "--no-color",
               "--no-log-prefix", "--since", start.isoformat(), "--until", end.isoformat(),
               "gateway", "checkout"]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          text=True, encoding="utf-8", errors="replace") as child:
        timeout = threading.Timer(45, child.kill)
        timeout.start()
        try:
            yield from child.stdout
            if child.wait():
                raise OSError("Could not read the requested Compose logs")
        finally:
            timeout.cancel()
            if child.poll() is None:
                child.kill()


def evidence(source, start, end):
    statuses = {GATEWAY: Counter(), CHECKOUT: Counter()}
    failed = {GATEWAY: {}, CHECKOUT: {}}
    reasons = {GATEWAY: Counter(), CHECKOUT: Counter()}
    retries, bad, truncated = 0, 0, False
    for index, line in enumerate(source):
        if index >= 1_000_000:
            truncated = True
            break
        if not line.lstrip().startswith("{") or '"event"' not in line:
            continue
        try:
            row = json.loads(line)
            moment = datetime.fromisoformat(row["@timestamp"].replace("Z", "+00:00"))
            if not start <= moment < end:
                continue
            service = row["service"]
            if service == CHECKOUT and row["event"] == "saga_retry":
                retries += 1
            if (service not in statuses or row["event"] != "http_request" or
                    row.get("route") != "/api/checkout" or row.get("method") != "POST"):
                continue
            code = int(row["status"])
            if not 100 <= code <= 599:
                raise ValueError()
            statuses[service][str(code)] += 1
            if code < 500 and code != 429:
                continue
            reason = row.get("reason")
            reason = reason if reason in REASONS else "UNKNOWN"
            reasons[service][reason] += 1
            cid = row.get("correlation_id")
            if isinstance(cid, str) and ID.fullmatch(cid):
                # Never join ambiguous retries with repeated client-supplied IDs.
                seen = failed[service]
                seen[cid] = None if cid in seen else (code, reason)
        except (ValueError, KeyError, TypeError, AttributeError):
            bad += 1
    matches = Counter()
    examples = []
    for cid, gateway in failed[GATEWAY].items():
        downstream = failed[CHECKOUT].get(cid)
        if gateway and downstream and gateway[0] == downstream[0] and gateway[0] >= 500:
            matches[downstream[1]] += 1
            if len(examples) < 3:
                examples.append(cid)
    return {"status_by_hop": statuses, "failure_reasons_by_hop": reasons,
            "matched_5xx": matches, "example_correlation_ids": examples,
            "saga_retries": retries, "malformed_lines": bad, "truncated": truncated}


def explain(at):
    start, end = minute(at)
    warnings = []
    result = {"from": start.isoformat(), "until_exclusive": end.isoformat(), "warnings": warnings}
    if end > datetime.now(timezone.utc):
        warnings.append("This minute has not finished. Counts can change.")
    for key, when, width in [("incident", end, 1), ("baseline", start, 5)]:
        try:
            snapshot = metrics(when, width)
            result[key] = snapshot
            for app in (GATEWAY, CHECKOUT):
                if set(snapshot["estimated_per_minute"][app]) != OUTCOMES or (
                        snapshot["successful_scrapes"].get(app, 0) < snapshot["expected_per_target"] - 1):
                    warnings.append(f"{key} has incomplete {app} metrics.")
        except (OSError, ValueError, TypeError, KeyError, IndexError):
            warnings.append(f"Prometheus {key} metrics unavailable.")
    try:
        result["logs"] = evidence(lines(start, end), start, end)
    except OSError:
        warnings.append("Logs unavailable. Check Docker access or the host JSONL export.")
    logs = result.get("logs", {})
    if logs and not any(logs["status_by_hop"].values()):
        warnings.append("No checkout request logs found. Traffic or retained history may be missing.")
    if logs.get("malformed_lines") or logs.get("truncated"):
        warnings.append("Log results are partial.")
    summary = []
    for app in (GATEWAY, CHECKOUT):
        now = result.get("incident", {}).get("estimated_per_minute", {}).get(app, {}).get("server_error")
        before = result.get("baseline", {}).get("estimated_per_minute", {}).get(app, {}).get("server_error")
        if now is not None:
            current = result["incident"]
            hits = current["successful_scrapes"].get(app, 0)
            exposure = " (partial minute)" if hits < current["expected_per_target"] - 1 else ""
            summary.append(f"{app} recorded approximately {now:g} HTTP 5xx/min{exposure}.")
            if before is not None:
                base = result["baseline"]
                hits = base["successful_scrapes"].get(app, 0)
                if hits < base["expected_per_target"] - 1:
                    summary.append(f"The partial baseline estimates {before:g}/min "
                                   f"from {hits}/{base['expected_per_target']} successful scrapes.")
                else:
                    summary.append(f"The preceding five minutes averaged {before:g}/min.")
    matched = logs.get("matched_5xx", Counter())
    signals = [(count, reason) for reason, count in matched.items() if reason in REASONS]
    if signals:
        count, reason = max(signals)
        summary.append(f"{REASONS[reason]} on {count} matched gateway and Checkout 5xx requests.")
    if any(name.startswith("INVENTORY_") for name in matched):
        incident = result.get("incident", {})
        hits = incident.get("successful_scrapes", {}).get("inventory-service")
        if hits is not None:
            summary.append(f"Inventory passed {hits}/{incident['expected_per_target']} expected scrapes "
                           "in that minute. A missed scrape alone cannot establish a cause.")
    if logs:
        for hop, counts in logs["failure_reasons_by_hop"].items():
            for name, count in counts.most_common():
                if name in REASONS and not (hop == CHECKOUT and name in matched):
                    summary.append(f"{REASONS[name]} ({count} {hop} log entries).")
        if logs["saga_retries"]:
            summary.append(f"Separately, {logs['saga_retries']} asynchronous saga retries were logged.")
    if not signals and not any(r in REASONS for c in logs.get("failure_reasons_by_hop", {}).values() for r in c):
        summary.append("There is insufficient evidence to identify a cause.")
    result["answer"] = " ".join(summary)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Explain one minute of POST /api/checkout failures")
    parser.add_argument("--at", required=True, help="ISO minute including offset, e.g. 2026-12-27T20:03+05:30")
    args = parser.parse_args()
    try:
        print(json.dumps(explain(args.at), indent=2))
    except ValueError as error:
        sys.exit(str(error))
