import json
from unittest import TestCase, main
from unittest.mock import patch

from incident import CHECKOUT, GATEWAY, OUTCOMES, evidence, explain, metrics, minute

AT = "2026-12-20T20:03+05:30"
START, END = minute(AT)


def event(service, status, cid="trace-42", reason=None, **kwargs):
    fields = {"@timestamp": "2026-12-20T14:33:30.123456789Z", "route": "/api/checkout",
              "method": "POST", "event": "http_request", "service": service, "status": status,
              "correlation_id": cid, "reason": reason, "message": "should-never-leave-the-log"}
    return json.dumps({**fields, **kwargs})


def snapshot(end, width):
    counts = {key: 0.0 for key in OUTCOMES}
    counts["server_error"] = 4.0 if width == 1 else 0.2
    return {"estimated_per_minute": {GATEWAY: counts, CHECKOUT: counts},
            "successful_scrapes": {GATEWAY: width * 12, CHECKOUT: width * 12}, "expected_per_target": width * 12}


class Investigation(TestCase):
    def test_local_minute_is_half_open_and_only_the_exact_checkout_route_counts(self):
        data = evidence([
            "Maven starting", "{bad json with \"event\"",
            event(GATEWAY, 400, **{"@timestamp": "2026-12-20T14:33:00Z"}),
            event(GATEWAY, 500, **{"@timestamp": "2026-12-20T14:34:00Z"}),
            event(GATEWAY, 501, route="/api/orders/{id}"),
            event(GATEWAY, 502, method="GET"),
            event(CHECKOUT, 503, event="saga_retry"),
        ], START, END)
        self.assertEqual({"400": 1}, data["status_by_hop"][GATEWAY])
        self.assertEqual(1, data["saga_retries"])
        self.assertEqual(1, data["malformed_lines"])

    @patch("incident.metrics", side_effect=snapshot)
    def test_correlates_different_hops_without_counting_twice(self, mock):
        rows = [event(GATEWAY, 503), event(CHECKOUT, 503, reason="INVENTORY_TIMEOUT"),
                event(GATEWAY, 429, "queued", "RATE_LIMITED"), event(GATEWAY, 409, "conflict")]
        with patch("incident.lines", return_value=rows):
            result = explain(AT)
        self.assertEqual({"INVENTORY_TIMEOUT": 1}, result["logs"]["matched_5xx"])
        self.assertEqual(["trace-42"], result["logs"]["example_correlation_ids"])
        self.assertIn("timed out calling Inventory", result["answer"])
        self.assertIn("0.2/min", result["answer"])
        self.assertIn("request limit", result["answer"])
        self.assertNotIn("should-never-leave", json.dumps(result))
        self.assertEqual([], result["warnings"])

    def test_repeated_untrusted_ids_and_different_statuses_do_not_join(self):
        rows = [event(GATEWAY, 503), event(GATEWAY, 503), event(CHECKOUT, 503, reason="INVENTORY_IO"),
                event(GATEWAY, 504, "timeout"), event(CHECKOUT, 503, "timeout", "INVENTORY_IO"),
                event(GATEWAY, 500, "bad id", "untrusted string"), event(CHECKOUT, 500, "bad id")]
        result = evidence(rows, START, END)
        self.assertFalse(result["matched_5xx"])
        self.assertNotIn("untrusted string", json.dumps(result))

    def test_absent_telemetry_is_not_zero_and_never_invents_a_cause(self):
        with patch("incident.lines", side_effect=OSError), patch("incident.query", return_value=[]):
            result = explain(AT)
        self.assertTrue(result["warnings"])
        self.assertEqual({}, result["incident"]["estimated_per_minute"][GATEWAY])
        self.assertIn("insufficient evidence", result["answer"])

    def test_metrics_are_normalized_per_minute(self):
        rows = [({"service": GATEWAY, "outcome": "server_error"}, 20.0)]
        with patch("incident.query", side_effect=[rows, [({"app": GATEWAY}, 58)]]):
            result = metrics(START, 5)
        self.assertEqual(4.0, result["estimated_per_minute"][GATEWAY]["server_error"])
        self.assertEqual(60, result["expected_per_target"])

    def test_reports_partial_baseline_and_inventory_scrape_evidence(self):
        base = snapshot(START, 5)
        base["successful_scrapes"][GATEWAY] = 17
        current = snapshot(END, 1)
        current["successful_scrapes"]["inventory-service"] = 5
        rows = [event(GATEWAY, 503), event(CHECKOUT, 503, reason="INVENTORY_IO")]
        with patch("incident.metrics", side_effect=[current, base]), patch("incident.lines", return_value=rows):
            result = explain(AT)
        self.assertIn("17/60", result["answer"])
        self.assertIn("Inventory passed 5/12", result["answer"])
        self.assertTrue(result["warnings"])

    def test_requires_an_explicit_date_minute_and_offset(self):
        for bad in ["20:03", "2026-12-20T20:03", "2026-12-20T14:33:02Z", "2026-12-20T14:33Z --follow"]:
            with self.assertRaises(ValueError):
                minute(bad)
        self.assertEqual((START, END), minute("2026-12-20T14:33Z"))


if __name__ == "__main__":
    main()
