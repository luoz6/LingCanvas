"""Offline unit tests for V9.2 Stage F tools (F11, F12, F13).

Uses mock clocks, deterministic seeds, fixed responses, and offline fixtures only.
NEVER starts a live load/QPS benchmark.
"""

from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest


ROOT = Path(__file__).resolve().parents[3]
SCRIPTS_DIR = ROOT / "scripts/ai"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import campaign_load_engine as f11  # noqa: E402


def _load_module(name: str, filename: str):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS_DIR / filename)
    mod = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(mod)
    return mod


prep = _load_module("prepare_load_test_stack", "Prepare-LoadTestStack.py")
stats = _load_module("summarize_load_pairs", "Summarize-LoadPairs.py")
artifacts = _load_module("verify_release_artifacts", "Verify-ReleaseArtifacts.py")


class FakeClock:
    def __init__(self, start: float = 1000.0):
        self._now = start
        self._lock = threading.Lock()

    def __call__(self) -> float:
        with self._lock:
            return self._now

    def advance(self, dt: float) -> None:
        with self._lock:
            self._now += max(0.0, dt)


class TestStageFF11(unittest.TestCase):
    def test_f11_segmented_windows_exact_partition_no_gaps_no_duplicates(self):
        # 150 QPS x 1800s = 270,000 requests across 30 windows of 60s
        windows = f11.plan_windows(
            arrival_rate=150, duration_s=1800, window_seconds=60, base_user_id=900_000, campaign_id=12345
        )
        self.assertEqual(len(windows), 30)
        self.assertEqual(sum(w.planned_count for w in windows), 270_000)
        self.assertEqual(windows[0].index_start, 0)
        self.assertEqual(windows[-1].index_end, 270_000)
        for a, b in zip(windows, windows[1:]):
            self.assertEqual(a.end_s, b.start_s)
            self.assertEqual(a.index_end, b.index_start)

        # Non-divisible duration: 10 QPS x 25s, window 10s -> [100, 100, 50]
        w2 = f11.plan_windows(arrival_rate=10, duration_s=25, window_seconds=10, base_user_id=100, campaign_id=7)
        self.assertEqual([w.planned_count for w in w2], [100, 100, 50])
        indices = [idx for w in w2 for idx, _, _ in w.iter_requests()]
        self.assertEqual(indices, list(range(250)))

    def test_f11_segmented_arrivals_mock_clock_accounting_and_streaming_jsonl(self):
        clock = FakeClock(500.0)
        windows = f11.plan_windows(arrival_rate=10, duration_s=4, window_seconds=2, base_user_id=1000, campaign_id=88)

        sleep_calls = [0]

        def fake_sleep(dt: float) -> None:
            sleep_calls[0] += 1
            # Simulate a deterministic 0.25s OS scheduler stall (> 1/10s tick) on the 5th tick
            if sleep_calls[0] == 5:
                clock.advance(dt + 0.25)
            else:
                clock.advance(dt)

        def submit_fn(idx: int, uid: int, req_key: str):
            if idx % 7 == 0:
                return "campaign_busy", 12.5, None
            return "accepted", 8.0, str(50_000 + idx)

        started_windows = []
        with tempfile.TemporaryDirectory() as tmp:
            jsonl_path = Path(tmp) / "run.jsonl"
            with f11.JsonlStreamWriter(jsonl_path, flush_every=5) as writer:
                res = f11.run_segmented_arrivals(
                    windows=windows,
                    arrival_rate=10,
                    workers=1,  # single worker makes fake_clock tick jump deterministic
                    submit_fn=submit_fn,
                    clock=clock,
                    sleep_fn=fake_sleep,
                    on_window_start=lambda w: started_windows.append(w.window_index),
                    writer=writer,
                )
            self.assertEqual(started_windows, [0, 1])
            self.assertEqual(res["planned"], 40)
            self.assertEqual(res["sent"] + res["not_sent"], 40)
            self.assertGreaterEqual(res["missed"].get("client_missed_tick", 0), 1)
            for ws in res["windows"]:
                self.assertEqual(ws["sent"] + ws["not_sent"], ws["planned"])

            lines = [json.loads(line) for line in jsonl_path.read_text(encoding="utf-8").splitlines()]
            types = {rec["type"] for rec in lines}
            self.assertTrue({"window_start", "purchase", "purchase_skipped", "window_summary"}.issubset(types))

    def test_f11_live_lookup_scheduler_200qps_client_to_payable_and_empty_p99(self):
        # Empty samples never fabricate P99
        empty = f11.latency_summary([])
        self.assertEqual(empty["samples"], 0)
        self.assertIsNone(empty["p99"])
        self.assertIsNone(empty["p50"])

        observed_payable = []
        attempts = {}

        def fetch_fn(uid: int, key: str, pno: str):
            n = attempts.get(pno, 0) + 1
            attempts[pno] = n
            if n == 1:
                return 200, "QUEUED", None, ""
            return 200, "PENDING_PAYMENT", f"900{pno}", ""

        sched = f11.LiveLookupScheduler(
            qps=200,
            workers=4,
            fetch_fn=fetch_fn,
            on_payable=lambda uid, key, pno, ono, t: observed_payable.append((pno, ono)),
            seed=42,
            poll_window_s=10.0,
        )
        sched.start()
        try:
            for i in range(10):
                sched.schedule(1000 + i, f"k-{i}", str(100 + i))
            # Wait up to 4s for all 10 items to finish two poll cycles
            import time
            deadline = time.monotonic() + 5.0
            while len(observed_payable) < 10 and time.monotonic() < deadline:
                time.sleep(0.05)
        finally:
            summary = sched.stop()

        self.assertEqual(summary["qps_cap"], 200)
        self.assertEqual(summary["payable_observed"], 10)
        self.assertEqual(len(observed_payable), 10)
        self.assertEqual(summary["client_to_payable_ms"]["samples"], 10)
        self.assertIsNotNone(summary["client_to_payable_ms"]["p99"])

    def test_f11_immediate_on_accepted_during_60s_virtual_window_and_drain_pending(self):
        """Regression for review finding #3: request #0 in a 60s window MUST trigger on_accepted at t=0s, NOT t=59s."""
        clock = FakeClock(0.0)
        windows = f11.plan_windows(arrival_rate=1, duration_s=60, window_seconds=60, base_user_id=2000, campaign_id=55)

        callback_times = {}
        accepted_event = threading.Event()
        expected_next = [0]

        def submit_fn(idx: int, uid: int, req_key: str):
            return "accepted", 1.0, str(70_000 + idx)

        def on_accepted(att):
            callback_times[att.index] = clock()
            if att.index == expected_next[0]:
                accepted_event.set()

        def synced_sleep(dt: float):
            # Ensure previous worker completed before advancing virtual clock (models instant HTTP completion)
            accepted_event.wait(timeout=2.0)
            accepted_event.clear()
            expected_next[0] += 1
            clock.advance(dt)

        prep_times = []
        res = f11.run_segmented_arrivals(
            windows=windows,
            arrival_rate=1,
            workers=1,
            submit_fn=submit_fn,
            clock=clock,
            sleep_fn=synced_sleep,
            prepare_window_fn=lambda w: prep_times.append((w.window_index, clock())),
            on_accepted=on_accepted,
        )
        self.assertEqual(res["planned"], 60)
        self.assertEqual(res["sent"], 60)
        # Window 0 preparation ran before t=0 arrival clock started
        self.assertEqual(prep_times, [(0, 0.0)])
        # Request #0 triggered callback at t=0.0s (NOT 59.0s!), request #10 at t=10.0s, request #59 at t=59.0s!
        self.assertEqual(callback_times[0], 0.0)
        self.assertEqual(callback_times[10], 10.0)
        self.assertEqual(callback_times[59], 59.0)

        # Verify LiveLookupScheduler.drain_pending waits for last-window scheduled items before stop()
        seen = []

        def fetch_fn(uid: int, key: str, pno: str):
            return 200, "PENDING_PAYMENT", f"ord-{pno}", ""

        sched = f11.LiveLookupScheduler(
            qps=200,
            workers=4,
            fetch_fn=fetch_fn,
            on_payable=lambda uid, key, pno, ono, t: seen.append(pno),
            seed=7,
            poll_window_s=10.0,
        )
        sched.start()
        for i in range(5):
            sched.schedule(3000 + i, f"k-{i}", str(500 + i))
        drained = sched.drain_pending(timeout_s=5.0)
        summary = sched.stop()
        self.assertTrue(drained)
        self.assertEqual(len(seen), 5)
        self.assertEqual(summary["pending_on_stop"], 0)

    def test_f11_terminal_action_planner_and_scheduler_reproducible_60_20_20_ratios(self):
        p1 = f11.TerminalActionPlanner(0.6, 0.2, 0.2, seed=999)
        p2 = f11.TerminalActionPlanner(0.6, 0.2, 0.2, seed=999)
        seq1 = [p1.next_action() for _ in range(1000)]
        seq2 = [p2.next_action() for _ in range(1000)]
        self.assertEqual(seq1, seq2)
        self.assertEqual(seq1.count("pay"), 600)
        self.assertEqual(seq1.count("cancel"), 200)
        self.assertEqual(seq1.count("natural_expiry"), 200)

        with self.assertRaises(ValueError):
            f11.TerminalActionPlanner(0.6, 0.3, 0.3)

        called_pay = []
        called_cancel = []
        clock = FakeClock(10.0)

        def pay_fn(uid, key, pno, ono):
            called_pay.append((pno, ono))
            return (500 if pno == "fail-pay" else 200), 15.0

        def cancel_fn(uid, key, pno, ono):
            called_cancel.append((pno, ono))
            return 202, 9.0

        planner = f11.TerminalActionPlanner(0.6, 0.2, 0.2, seed=123)
        sched = f11.TerminalActionScheduler(
            planner=planner,
            qps=1000,
            workers=4,
            pay_fn=pay_fn,
            cancel_fn=cancel_fn,
            clock=clock,
            sleep_fn=lambda dt: clock.advance(dt),
        )
        sched.start()
        for i in range(100):
            sched.assign_and_submit(1000 + i, f"req-{i}", str(i), str(8000 + i))
        summary = sched.drain_and_close()

        self.assertEqual(summary["assigned"], {"pay": 60, "cancel": 20, "natural_expiry": 20})
        self.assertEqual(summary["achieved_ratios"], {"pay": 0.6, "cancel": 0.2, "natural_expiry": 0.2})
        self.assertEqual(len(called_pay), 60)
        self.assertEqual(len(called_cancel), 20)
        # Ensure ZERO natural_expiry purchases received pay/cancel calls
        expiry_pnos = {pno for pno, act in sched.assignments.items() if act == "natural_expiry"}
        self.assertTrue(expiry_pnos.isdisjoint({p for p, _ in called_pay}))
        self.assertTrue(expiry_pnos.isdisjoint({p for p, _ in called_cancel}))
        self.assertEqual(summary["payment_samples"], 60)
        self.assertFalse(summary["payment_samples_sufficient"])  # < 1000

    def test_f11_segmented_ledger_verification_and_natural_expiry_assertions(self):
        accepted = {
            "1": (101, "load-9-0", 0, 1.0),
            "2": (102, "load-9-1", 0, 1.1),
            "3": (103, "load-9-2", 0, 1.2),
            "4": (104, "load-9-3", 1, 1.3),
        }
        assignments = {"1": "pay", "2": "cancel", "3": "natural_expiry"}
        rows_converged = [
            f11.LedgerRow("1", "101", "load-9-0", "REDIS_MQ", "CONFIRMED", "-", "r1", "SOLD", "101", "o1",
                          1, 1, 0, "o1", "PAID", "101", "r1", 45, 20, "GRANTED", "PAID", 45, 1, "101", 20, 120, 60),
            f11.LedgerRow("2", "102", "load-9-1", "REDIS_MQ", "CONFIRMED", "-", "r2", "RELEASED", "102", "o2",
                          1, 0, 1, "o2", "CLOSED", "102", "r2", 45, 20, "NONE", None, None, 0, None, None, 110, 55),
            f11.LedgerRow("3", "103", "load-9-2", "REDIS_MQ", "CONFIRMED", "-", "r3", "RELEASED", "103", "o3",
                          1, 0, 1, "o3", "CLOSED", "103", "r3", 45, 20, "NONE", None, None, 0, None, None, 130, 65),
            f11.LedgerRow("4", "104", "load-9-3", "REDIS_MQ", "REJECTED", "QUEUE_EXPIRED", None, None, None, None,
                          0, 0, 0, None, None, None, None, None, None, None, None, None, 0, None, None, None, None),
        ]
        # stock=10, 3 reserved flows, 2 released flows -> available = 10 - 3 + 2 = 9; reserved=0, sold=1 -> 9+0+1=10
        res = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ",
            stock_total=10,
            available_stock=9,
            accepted_purchases=accepted,
            terminal_assignments=assignments,
            chunk_iter=[rows_converged[:2], rows_converged[2:]],
            require_natural_expiry_converged=True,
        )
        self.assertTrue(res["ok"], f"Expected clean ledger, got anomalies={res['anomalies_sample']}")
        self.assertEqual(res["chunks_checked"], 2)
        self.assertEqual(res["natural_expiry"]["closed_released"], 1)
        self.assertEqual(res["natural_expiry"]["still_pending"], 0)

        # Short-run pending natural expiry: allowed when require_natural_expiry_converged=False, rejected when True
        rows_pending = list(rows_converged)
        rows_pending[2] = f11.LedgerRow(
            "3", "103", "load-9-2", "REDIS_MQ", "CONFIRMED", "-", "r3", "RESERVED", "103", "o3",
            1, 0, 0, "o3", "PENDING_PAYMENT", "103", "r3", 45, 20, "NONE", None, None, 0, None, None, 130, 65
        )
        res_short = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ", stock_total=10, available_stock=8,
            accepted_purchases=accepted, terminal_assignments=assignments,
            chunk_iter=[rows_pending], require_natural_expiry_converged=False,
        )
        self.assertTrue(res_short["ok"])
        self.assertEqual(res_short["natural_expiry"]["still_pending"], 1)

        res_strict = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ", stock_total=10, available_stock=8,
            accepted_purchases=accepted, terminal_assignments=assignments,
            chunk_iter=[rows_pending], require_natural_expiry_converged=True,
        )
        self.assertFalse(res_strict["ok"])
        self.assertTrue(any(a["error"] == "NATURAL_EXPIRY_STILL_PENDING" for a in res_strict["anomalies_sample"]))

        # Corrupt swapped linkage (order points to wrong reservation) + natural expiry wrongly PAID
        rows_bad = list(rows_converged)
        rows_bad[2] = f11.LedgerRow(
            "3", "103", "load-9-2", "REDIS_MQ", "CONFIRMED", "-", "r3", "SOLD", "103", "o3",
            1, 1, 0, "o3", "PAID", "103", "r999", 45, 20, "GRANTED", "PAID", 45, 1, "103", 20, 130, 65
        )
        res_bad = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ", stock_total=10, available_stock=8,
            accepted_purchases=accepted, terminal_assignments=assignments,
            chunk_iter=[rows_bad], require_natural_expiry_converged=True,
        )
        self.assertFalse(res_bad["ok"])
        err_codes = {a["error"] for a in res_bad["anomalies_sample"]}
        self.assertIn("ORDER_RESERVATION_MISMATCH", err_codes)
        self.assertIn("NATURAL_EXPIRY_INVALID_STATE", err_codes)

    def test_f11_ledger_rejects_all_review_counterexamples_and_computes_fulfillment_p99(self):
        """Regression for review finding #4 (counterexamples 1, 2, 3) + per-order PAID->GRANT P99."""
        # Counterexample 1: CONFIRMED intent missing reservation and order, stock still 1/1 -> MUST FAIL!
        ce1 = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ",
            stock_total=1,
            available_stock=1,
            accepted_purchases={"1": (101, "load-1-0", 0, 1.0)},
            terminal_assignments={},
            chunk_iter=[[
                f11.LedgerRow("1", "101", "load-1-0", "REDIS_MQ", "CONFIRMED", "-", None, None, None, None,
                              0, 0, 0, None, None, None, None, None, None, None, None, None, 0, None, None)
            ]],
            require_natural_expiry_converged=False,
        )
        self.assertFalse(ce1["ok"])
        ce1_errs = {a["error"] for a in ce1["anomalies_sample"]}
        self.assertIn("CONFIRMED_MISSING_RESERVATION", ce1_errs)
        self.assertIn("CONFIRMED_MISSING_ORDER", ce1_errs)

        # Counterexample 2: PENDING_PAYMENT + RESERVED order unassigned with require_natural_expiry_converged=True -> MUST FAIL!
        ce2 = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ",
            stock_total=1,
            available_stock=0,
            accepted_purchases={"1": (101, "load-1-0", 0, 1.0)},
            terminal_assignments={},
            chunk_iter=[[
                f11.LedgerRow("1", "101", "load-1-0", "REDIS_MQ", "CONFIRMED", "-", "r1", "RESERVED", "101", "o1",
                              1, 0, 0, "o1", "PENDING_PAYMENT", "101", "r1", 45, 20, "NONE", None, None, 0, None, None)
            ]],
            require_natural_expiry_converged=True,
        )
        self.assertFalse(ce2["ok"])
        ce2_errs = {a["error"] for a in ce2["anomalies_sample"]}
        self.assertIn("CONFIRMED_ORDER_UNASSIGNED_TERMINAL_ACTION", ce2_errs)
        self.assertIn("UNASSIGNED_ORDER_NOT_CONVERGED", ce2_errs)
        self.assertEqual(ce2["coverage"]["unassigned_orders"], 1)

        # Counterexample 3: Payment PAID on CLOSED order with no grant and no reservation -> MUST FAIL!
        ce3 = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ",
            stock_total=1,
            available_stock=1,
            accepted_purchases={"1": (101, "load-1-0", 0, 1.0)},
            terminal_assignments={"1": "cancel"},
            chunk_iter=[[
                f11.LedgerRow("1", "101", "load-1-0", "REDIS_MQ", "CONFIRMED", "-", None, None, None, None,
                              0, 0, 0, "o1", "CLOSED", "101", None, 45, 20, "NONE", "PAID", 45, 0, None, None,
                              order_exception_reason="PAYMENT_AFTER_CLOSE", order_exception_status="OPEN")
            ]],
            require_natural_expiry_converged=False,
        )
        self.assertFalse(ce3["ok"])
        ce3_errs = {a["error"] for a in ce3["anomalies_sample"]}
        self.assertIn("LATE_PAYMENT_AFTER_CLOSE", ce3_errs)
        self.assertIn("ORDER_MISSING_RESERVATION", ce3_errs)
        self.assertEqual(ce3["fulfillment"]["late_payment_after_close_count"], 1)

        # Verify per-order PAID->GRANT / PAID->SELL / PAID->FULFILLED quantiles
        ok_paid = f11.verify_segmented_ledger(
            expected_mode="REDIS_MQ",
            stock_total=2,
            available_stock=0,
            accepted_purchases={"1": (101, "load-2-0", 0, 1.0), "2": (102, "load-2-1", 0, 1.1)},
            terminal_assignments={"1": "pay", "2": "pay"},
            chunk_iter=[[
                f11.LedgerRow("1", "101", "load-2-0", "REDIS_MQ", "CONFIRMED", "-", "r1", "SOLD", "101", "o1",
                              1, 1, 0, "o1", "PAID", "101", "r1", 45, 20, "GRANTED", "PAID", 45, 1, "101", 20,
                              120, 60, paid_to_grant_ms=250, paid_to_sell_ms=180, paid_to_fulfilled_ms=310),
                f11.LedgerRow("2", "102", "load-2-1", "REDIS_MQ", "CONFIRMED", "-", "r2", "SOLD", "102", "o2",
                              1, 1, 0, "o2", "PAID", "102", "r2", 45, 20, "GRANTED", "PAID", 45, 1, "102", 20,
                              140, 70, paid_to_grant_ms=900, paid_to_sell_ms=400, paid_to_fulfilled_ms=1100),
            ]],
            require_natural_expiry_converged=True,
        )
        self.assertTrue(ok_paid["ok"], ok_paid["anomalies_sample"])
        self.assertEqual(ok_paid["fulfillment"]["paid_and_granted"], 2)
        self.assertEqual(ok_paid["fulfillment"]["paid_to_grant_ms"]["p99"], 900)
        self.assertEqual(ok_paid["fulfillment"]["paid_to_sell_ms"]["p99"], 400)
        self.assertEqual(ok_paid["fulfillment"]["paid_to_fulfilled_ms"]["p99"], 1100)
        self.assertTrue(ok_paid["fulfillment"]["paid_to_grant_p99_within_3s"])

    def test_f11_capacity_guard_and_cli_validation(self):
        with self.assertRaises(ValueError):
            f11.validate_capacity_guard(stock=180_000, planned_requests=180_000, max_holds_limit=10_000, allow_exceed_max_holds=False)
        ok = f11.validate_capacity_guard(stock=180_000, planned_requests=180_000, max_holds_limit=10_000, allow_exceed_max_holds=True)
        self.assertEqual(ok["capacity_mode"], "raised_capacity")

        # Verify Test-CampaignLoad.py CLI parses --help cleanly and refuses invalid segmented ratio sum
        help_proc = subprocess.run([sys.executable, "-B", str(SCRIPTS_DIR / "Test-CampaignLoad.py"), "--help"],
                                   capture_output=True, text=True, check=False)
        self.assertEqual(help_proc.returncode, 0)
        self.assertIn("--segmented", help_proc.stdout)
        self.assertIn("--require-natural-expiry-converged", help_proc.stdout)

        bad_ratio = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS_DIR / "Test-CampaignLoad.py"),
             "--segmented", "--arrival-rate", "100", "--duration", "30", "--pay-ratio", "0.8", "--cancel-ratio", "0.5"],
            capture_output=True, text=True, check=False,
        )
        self.assertNotEqual(bad_ratio.returncode, 0)


class TestStageFF12(unittest.TestCase):
    def _clean_compose_cfg(self, project: str = "v92-h01-a1"):
        return {
            "volumes": {v: {"name": f"{project}_{v}"} for v in prep.CORE_ISOLATED_VOLUMES},
            "services": {
                "campaign": {
                    "ports": [{"published": "26101", "target": 16101}],
                    "environment": {
                        "SPRING_DATA_REDIS_HOST": "campaign-redis",
                        "AI_CATALOG_REDIS_HOST": "redis",
                    },
                },
                "order": {"ports": [{"published": "26102", "target": 16102}]},
                "pay": {"ports": [{"published": "26103", "target": 16103}]},
                "creation": {
                    "ports": [{"published": "26104", "target": 16104}],
                    "volumes": [{"type": "volume", "source": "wan-receipts", "target": "/wan-receipts"}],
                },
                "gateway": {"ports": [{"published": "26085", "target": 16085}]},
            },
        }

    def _clean_snapshot(self):
        return {
            "project": "v92-h01-a1",
            "compose_violations": [],
            "competing_projects": [],
            "mysql_durability": {"innodb_flush_log_at_trx_commit": 1, "sync_binlog": 1},
            "db_counts": {
                "orders": 0,
                "payments": 0,
                "campaign_reservations": 0,
                "campaign_intents": 0,
                "purchase_requests": 0,
                "projection_tasks": 0,
                "confirm_exceptions": 0,
                "credit_ledger_orders": 0,
                "reconcile_cases": 0,
                "outbox_due": 0,
                "outbox_future_scheduled": 0,
            },
            "broker_residual": {"unconsumed_lag": 0, "stale_topic_offsets": 0, "delayed_messages_pending": 0, "flush_disk_type": "SYNC_FLUSH"},
            "campaign_redis": {"flash_keys_count": 0, "maxmemory_policy": "noeviction", "appendonly": "yes"},
            "generic_redis": {"load_session_keys_count": 0},
        }

    def test_f12_compose_isolation_checks(self):
        clean_cfg = self._clean_compose_cfg("v92-h01-a1")
        self.assertEqual(prep.validate_compose_isolation(clean_cfg, project="v92-h01-a1"), [])

        # Forbidden default project
        self.assertTrue(any("FORBIDDEN_PROJECT_NAME" in v for v in prep.validate_compose_isolation(clean_cfg, project="lingcanvas-ai-v0")))

        # Shared campaign-redis-data volume leak
        bad_vol = self._clean_compose_cfg("v92-h01-a1")
        bad_vol["volumes"]["campaign-redis-data"] = {"name": "lingcanvas-ai-v0_campaign-redis-data"}
        self.assertTrue(any("SHARED_VOLUME_MOUNT:campaign-redis-data" in v for v in prep.validate_compose_isolation(bad_vol, project="v92-h01-a1")))

        # Default port collision
        bad_port = self._clean_compose_cfg("v92-h01-a1")
        bad_port["services"]["campaign"]["ports"] = [{"published": "16101", "target": 16101}]
        self.assertTrue(any("DEFAULT_PORT_COLLISION" in v for v in prep.validate_compose_isolation(bad_port, project="v92-h01-a1")))

        # Broken Redis separation
        bad_redis = self._clean_compose_cfg("v92-h01-a1")
        bad_redis["services"]["campaign"]["environment"]["SPRING_DATA_REDIS_HOST"] = "redis"
        self.assertTrue(any("REDIS_SEPARATION_BROKEN" in v for v in prep.validate_compose_isolation(bad_redis, project="v92-h01-a1")))

    def test_f12_preflight_refuses_to_start_on_any_contamination(self):
        clean = self._clean_snapshot()
        self.assertTrue(prep.evaluate_preflight_contamination(clean)["clean"])

        # Each Section 3.1 contaminant MUST reject preflight!
        contaminants = [
            ("orders", lambda s: s["db_counts"].__setitem__("orders", 1), "DB_RESIDUAL_DATA:orders=1"),
            ("future_outbox", lambda s: s["db_counts"].__setitem__("outbox_future_scheduled", 5), "DB_RESIDUAL_DATA:outbox_future_scheduled=5"),
            ("broker_offsets", lambda s: s["broker_residual"].__setitem__("stale_topic_offsets", 12), "BROKER_STALE_OFFSETS"),
            ("campaign_redis", lambda s: s["campaign_redis"].__setitem__("flash_keys_count", 3), "CAMPAIGN_REDIS_RESIDUAL"),
            ("generic_redis", lambda s: s["generic_redis"].__setitem__("load_session_keys_count", 9), "GENERIC_REDIS_RESIDUAL"),
            ("durability", lambda s: s["mysql_durability"].__setitem__("innodb_flush_log_at_trx_commit", 2), "STRICT_DURABILITY_VIOLATED"),
            ("competing_stack", lambda s: s.__setitem__("competing_projects", ["v92-prev-run"]), "COMPETING_STACKS_RUNNING"),
        ]
        for label, mutate, expected_code in contaminants:
            snap = json.loads(json.dumps(clean))
            mutate(snap)
            verdict = prep.evaluate_preflight_contamination(snap)
            self.assertFalse(verdict["clean"], f"Expected contamination rejection for {label}")
            self.assertTrue(any(expected_code in v for v in verdict["violations"]), f"Missing {expected_code} in {verdict['violations']}")

        # Verify CLI exit code 2 on contaminated snapshot file, exit code 0 on clean snapshot file
        with tempfile.TemporaryDirectory() as tmp:
            p_clean = Path(tmp) / "clean.json"
            p_dirty = Path(tmp) / "dirty.json"
            p_clean.write_text(json.dumps(clean), encoding="utf-8")
            dirty = json.loads(json.dumps(clean))
            dirty["db_counts"]["outbox_future_scheduled"] = 7
            p_dirty.write_text(json.dumps(dirty), encoding="utf-8")
            self.assertEqual(prep.main(["preflight", "--project", "v92-h01-a1", "--snapshot-json", str(p_clean)]), 0)
            self.assertEqual(prep.main(["preflight", "--project", "v92-h01-a1", "--snapshot-json", str(p_dirty)]), 2)

    def test_f12_capacity_budget_rejects_over_limit_and_reset_dry_run(self):
        # 150 QPS x 30m (270k) under default 10,000 max_holds & 128MiB Redis -> MUST reject!
        over = prep.evaluate_capacity_budget(
            qps=150, duration_s=1800, stock=270_000, workers=96,
            pay_ratio=0.6, cancel_ratio=0.2, natural_expiry_ratio=0.2,
            max_holds=10_000, campaign_redis_maxmemory_mb=128,
        )
        self.assertFalse(over["ok"])
        self.assertTrue(any("EXCEEDS_MAX_HOLDS_PER_CAMPAIGN" in v for v in over["violations"]))
        self.assertTrue(any("CAMPAIGN_REDIS_REBUILD_MEMORY_EXCEEDED" in v for v in over["violations"]))

        # Dedicated capacity protection probe is categorized separately
        probe = prep.evaluate_capacity_budget(
            qps=150, duration_s=90, stock=13_500, workers=96,
            max_holds=10_000, capacity_protection_probe=True,
        )
        self.assertTrue(probe["ok"])
        self.assertEqual(probe["report_category"], "default_capacity_protection_probe")

        # Raised capacity single-campaign soak (512MiB Redis + 300k max_holds) passes cleanly
        raised = prep.evaluate_capacity_budget(
            qps=150, duration_s=1800, stock=270_000, workers=96,
            pay_ratio=0.6, cancel_ratio=0.2, natural_expiry_ratio=0.2,
            max_holds=300_000, campaign_redis_maxmemory_mb=512,
        )
        self.assertTrue(raised["ok"], f"Expected ok, got {raised['violations']}")
        self.assertEqual(raised["report_category"], "raised_capacity_single_campaign_soak")
        self.assertEqual(raised["manifest"]["expected_paid_orders"], 162_000)

        # Reset --dry-run refuses shared default project & unisolated compose BEFORE down -v, succeeds with isolated cfg
        with self.assertRaises(ValueError):
            prep.plan_reset_steps(
                [ROOT / "deploy/ai/compose.yaml"], None, "lingcanvas-ai-v0",
                rendered_cfg=self._clean_compose_cfg("lingcanvas-ai-v0"),
            )
        plan = prep.plan_reset_steps(
            [ROOT / "deploy/ai/compose.yaml", ROOT / "deploy/ai/compose.isolated.yaml"],
            None,
            "v92-h01-a1",
            variant="candidate-b",
            sql_dir=ROOT / "sql/ai",
            rendered_cfg=self._clean_compose_cfg("v92-h01-a1"),
        )
        self.assertTrue(plan["pre_destructive_checks_passed"])
        self.assertEqual(len(plan["seed_manifest_sha256"]), 64)
        self.assertEqual(plan["steps"][0], "verify_compose_isolation_and_sql_manifest")
        self.assertTrue(any("grant_service_db_accounts" in str(s) for s in plan["steps"]))
        self.assertTrue(any("41-campaign-confirm-replay-lifecycle.sql" in str(s) for s in plan["steps"]))

        # Verify 3-variant SQL lists and strict unknown-evidence rejection in preflight
        self.assertNotIn("39-campaign-confirm-quarantine.sql", prep.VARIANT_SQL_ORDER["benchmark-a"])
        self.assertIn("39-campaign-confirm-quarantine.sql", prep.VARIANT_SQL_ORDER["control-b-only"])
        self.assertNotIn("40-reservation-recovery-kind-index.sql", prep.VARIANT_SQL_ORDER["control-b-only"])
        self.assertIn("41-campaign-confirm-replay-lifecycle.sql", prep.VARIANT_SQL_ORDER["candidate-b"])
        self.assertNotIn("confirm_exceptions", prep.required_db_count_keys("benchmark-a"))
        self.assertIn("confirm_exceptions", prep.required_db_count_keys("control-b-only"))

        # Missing broker flushDiskType or unverified lag MUST fail preflight (never treated as 0/clean!)
        unverified = json.loads(json.dumps(self._clean_snapshot()))
        unverified["broker_residual"]["flush_disk_type"] = None
        unverified["broker_residual"]["unconsumed_lag"] = None
        v_unv = prep.evaluate_preflight_contamination(unverified)
        self.assertFalse(v_unv["clean"])
        self.assertTrue(any("BROKER_DURABILITY_UNVERIFIED" in x for x in v_unv["violations"]))
        self.assertTrue(any("BROKER_LAG_UNVERIFIED" in x for x in v_unv["violations"]))

    def test_f12_summarize_historical_v91_exact_numbers(self):
        hist = stats.summarize_historical_file(ROOT / "docs/ai-v91-loadtest-raw.json")
        rounds = hist["rounds"]
        self.assertEqual(len(rounds), 3)
        expected = [
            (100, 96.60, 97.77, 1265.0, 0.32),
            (150, 146.08, 99.64, 1031.0, 0.41),
            (200, 154.98, 79.65, 1332.0, 0.35),
        ]
        for r, (qps, tps, acc, p99_ms, drain) in zip(rounds, expected):
            self.assertEqual(r["tier_qps"], qps)
            self.assertAlmostEqual(r["throughput_with_drain"], tps, places=2)
            self.assertAlmostEqual(r["acceptance_rate_planned_pct"], acc, places=2)
            self.assertEqual(r["order_create_p99_ms"], p99_ms)
            self.assertAlmostEqual(r["order_drain_s"], drain, places=2)

    def test_f12_linear_quantiles_missing_never_zero_and_no_p99_on_empty_samples(self):
        # Exact linear interpolation at 0-based (n - 1) * p
        d1 = stats.distribution_summary([1.0, 2.0, 3.0, 4.0, 5.0])
        self.assertEqual((d1["q1"], d1["median"], d1["q3"], d1["iqr"]), (2.0, 3.0, 4.0, 2.0))
        d2 = stats.distribution_summary([10.0, 20.0, 30.0, 40.0])
        self.assertEqual((d2["q1"], d2["median"], d2["q3"], d2["iqr"]), (17.5, 25.0, 32.5, 15.0))

        # Missing values NEVER coerced to 0!
        d_miss = stats.distribution_summary([10.0, None, 20.0, None])
        self.assertEqual(d_miss["n"], 2)
        self.assertEqual(d_miss["missing"], 2)
        self.assertEqual(d_miss["median"], 15.0)
        self.assertEqual(d_miss["min"], 10.0)

        # All missing -> all None (NEVER 0!)
        d_all_miss = stats.distribution_summary([None, None])
        self.assertEqual(d_all_miss["n"], 0)
        self.assertEqual(d_all_miss["missing"], 2)
        self.assertIsNone(d_all_miss["median"])
        self.assertIsNone(d_all_miss["q3"])

        # Empty latency sample set NEVER reports a numeric P99!
        r_empty = stats.extract_round_metrics({
            "offered_qps": 100,
            "requests": 3000,
            "sent_requests": 3000,
            "accepted": 0,
            "orders_confirmed": 0,
            "order_create_ms": {"samples": 0, "p99": 0},
            "live_status_polls": {"client_to_payable_ms": {"samples": 0, "p99": 0}},
        })
        self.assertIsNone(r_empty["order_create_p99_ms"])
        self.assertIsNone(r_empty["client_to_payable_p99_ms"])

    def test_f12_aa_and_ab_paired_gating_verdicts(self):
        def mk_round(qps, tps, acc_pct, p99_ms, drain, *, s503=0, contaminated=False, ledger_ok=True):
            planned = qps * 30
            acc = int(round(planned * acc_pct / 100.0))
            return {
                "offered_qps": qps,
                "requests": planned,
                "sent_requests": planned,
                "accepted": acc,
                "orders_confirmed": acc,
                "orders_per_second_with_drain": tps,
                "order_create_ms": {"samples": acc, "p99": p99_ms},
                "order_drain_s": drain,
                "admission_unavailable": s503,
                "contaminated": contaminated,
                "ledger_ok": ledger_ok,
            }

        # 5 A/A pairs at 100 QPS with small ~1-2% noise
        aa_pairs = [
            {"pair_id": f"aa-{i}", "tier_qps": 100,
             "a1": mk_round(100, 96.0, 98.0, 1200, 0.30),
             "a2": mk_round(100, 96.0 * (1 + d), 98.0 + dp, 1200 * (1 + dp99), 0.30 * (1 + ddrain))}
            for i, (d, dp, dp99, ddrain) in enumerate([
                (0.005, 0.1, 0.01, 0.02),
                (-0.010, -0.2, 0.02, 0.03),
                (0.015, 0.3, -0.03, 0.04),
                (-0.020, 0.4, 0.04, 0.05),
                (0.025, 0.5, 0.05, 0.06),
            ])
        ]
        aa_sum = stats.summarize_aa_pairs(aa_pairs)
        self.assertEqual(aa_sum["tiers"]["100"]["valid_pairs"], 5)
        self.assertEqual(aa_sum["tiers"]["100"]["metrics"]["throughput_abs_rel_pct"]["q3"], 2.0)

        # Case 1: IMPROVED (throughput +5% > Q3 2%, p99 -10% improved, drain -10% improved)
        ab_improved = [
            {"pair_id": f"ab-{i}", "order": "AB" if i % 2 == 0 else "BA", "tier_qps": 100,
             "a": mk_round(100, 96.0, 98.0, 1200, 0.30),
             "b": mk_round(100, 100.8, 98.5, 1080, 0.27)}
            for i in range(5)
        ]
        self.assertEqual(stats.summarize_ab_pairs(ab_improved, aa_summary=aa_sum)["tiers"]["100"]["verdict"], "IMPROVED")

        # Case 2: PAUSE_AND_INVESTIGATE (p99 regressed +10% > Q3 4%)
        ab_regressed = [
            {"pair_id": f"ab-{i}", "order": "AB", "tier_qps": 100,
             "a": mk_round(100, 96.0, 98.0, 1200, 0.30),
             "b": mk_round(100, 96.0, 98.0, 1320, 0.30)}
            for i in range(5)
        ]
        self.assertEqual(stats.summarize_ab_pairs(ab_regressed, aa_summary=aa_sum)["tiers"]["100"]["verdict"], "PAUSE_AND_INVESTIGATE")

        # Case 3: FAIL_CORRECTNESS_OR_503 when admission 503 > 0
        ab_503 = [
            {"pair_id": f"ab-{i}", "order": "AB", "tier_qps": 100,
             "a": mk_round(100, 96.0, 98.0, 1200, 0.30),
             "b": mk_round(100, 97.0, 98.0, 1150, 0.29, s503=(1 if i == 2 else 0))}
            for i in range(5)
        ]
        self.assertEqual(stats.summarize_ab_pairs(ab_503, aa_summary=aa_sum)["tiers"]["100"]["verdict"], "FAIL_CORRECTNESS_OR_503")

        # Case 4: INVALID_CONTAMINATED_RERUN_PAIR when any pair is contaminated
        ab_dirty = [
            {"pair_id": f"ab-{i}", "order": "AB", "tier_qps": 100,
             "a": mk_round(100, 96.0, 98.0, 1200, 0.30, contaminated=(i == 0)),
             "b": mk_round(100, 97.0, 98.0, 1150, 0.29)}
            for i in range(5)
        ]
        self.assertEqual(stats.summarize_ab_pairs(ab_dirty, aa_summary=aa_sum)["tiers"]["100"]["verdict"], "INVALID_CONTAMINATED_RERUN_PAIR")

        # Case 5: QUICK_SCREEN_INSUFFICIENT_PAIRS when < 5 pairs
        self.assertEqual(stats.summarize_ab_pairs(ab_improved[:3], aa_summary=aa_sum)["tiers"]["100"]["verdict"], "QUICK_SCREEN_INSUFFICIENT_PAIRS")

        # Case 6 (Review Counterexample #4): 5 empty A/B pairs with NO A/A and NO ledger_ok MUST NEVER pass!
        empty_pairs = [{"pair_id": f"e-{i}", "order": "AB", "tier_qps": 100, "a": {}, "b": {}} for i in range(5)]
        empty_res = stats.summarize_ab_pairs(empty_pairs, aa_summary=None)["tiers"]["100"]
        self.assertNotEqual(empty_res["verdict"], "PASS_NON_REGRESSING")
        self.assertEqual(empty_res["verdict"], "INSUFFICIENT_DATA_UNVERIFIED_LEDGER_OR_503")

        # Even when ledger_ok=True and admission_unavailable=0 are filled, missing 4 core metrics MUST NOT pass!
        empty_metrics_pairs = [
            {"pair_id": f"em-{i}", "order": "AB", "tier_qps": 100,
             "a": {"ledger_ok": True, "admission_unavailable": 0},
             "b": {"ledger_ok": True, "admission_unavailable": 0}}
            for i in range(5)
        ]
        em_res = stats.summarize_ab_pairs(empty_metrics_pairs, aa_summary=aa_sum)["tiers"]["100"]
        self.assertEqual(em_res["verdict"], "INSUFFICIENT_DATA_MISSING_CORE_METRICS")

        # Valid 5 A/B pairs WITHOUT A/A baseline MUST NOT pass formally!
        no_aa_res = stats.summarize_ab_pairs(ab_improved, aa_summary=None)["tiers"]["100"]
        self.assertEqual(no_aa_res["verdict"], "INSUFFICIENT_DATA_MISSING_AA_BASELINE")

        # Mismatched tier between A (100 QPS) and B (150 QPS) MUST be rejected!
        mismatched_tier = [
            {"pair_id": "mm-0", "order": "AB", "tier_qps": 100,
             "a": mk_round(100, 96.0, 98.0, 1200, 0.30),
             "b": mk_round(150, 140.0, 99.0, 1000, 0.30)}
        ]
        self.assertEqual(
            stats.summarize_ab_pairs(mismatched_tier, aa_summary=aa_sum)["tiers"]["100"]["verdict"],
            "INVALID_CONTAMINATED_RERUN_PAIR",
        )


class TestPreHReleaseArtifacts(unittest.TestCase):
    def test_maven_command_selects_all_seven_service_modules(self):
        cmd = artifacts.build_maven_command(clean=True, offline=True, threads="3")
        self.assertIn("-Pai", cmd)
        self.assertIn("-am", cmd)
        pl_idx = cmd.index("-pl")
        modules = cmd[pl_idx + 1].split(",")
        for expected in (
            ":lingcanvas-gateway-service",
            ":lingcanvas-base-data-service",
            ":lingcanvas-user-service",
            ":lingcanvas-ai-campaign-service",
            ":lingcanvas-ai-order-service",
            ":lingcanvas-ai-pay-service",
            ":lingcanvas-ai-creation-service",
        ):
            self.assertIn(expected, modules)

    def test_verify_artifacts_rejects_empty_dir_and_stale_embedded_lib_and_fault_leak(self):
        import zipfile
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # Empty directory fails with 10 MISSING_ARTIFACT violations (never silent success)
            empty_rep = artifacts.verify_artifacts(root, variant="candidate-b")
            self.assertFalse(empty_rep["ok"])
            self.assertEqual(empty_rep["verified_jar_count"], 0)
            self.assertEqual(len(empty_rep["violations"]), 10)

            # Populate minimal synthetic JARs with a stale embedded trade class in order & a fault leak in campaign
            for mod_key, kind, rel_path in artifacts.EXPECTED_JARS:
                p = root / rel_path
                p.parent.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(p, "w") as zf:
                    prefix = "BOOT-INF/classes/" if kind == "service" else ""
                    zf.writestr(f"{prefix}com/lingcanvas/Dummy.class", b"ok")
                    if mod_key == "trade":
                        zf.writestr("com/lingcanvas/ai/trade/Trade$BatchOrderItem.class", b"NEW_V2")
                        zf.writestr("com/lingcanvas/ai/trade/ReconciliationReservations.class", b"NEW")
                    if mod_key == "campaign":
                        zf.writestr("BOOT-INF/classes/com/lingcanvas/ai/campaign/IsolatedFaultWorkerMain.class", b"LEAK")
                    if mod_key == "order":
                        # Embed a STALE trade JAR inside BOOT-INF/lib
                        import io
                        buf = io.BytesIO()
                        with zipfile.ZipFile(buf, "w") as nested:
                            nested.writestr("com/lingcanvas/ai/trade/Trade$BatchOrderItem.class", b"OLD_V1")
                        zf.writestr("BOOT-INF/lib/lingcanvas-ai-trade-0.0.1-SNAPSHOT.jar", buf.getvalue())

            rep = artifacts.verify_artifacts(root, variant="candidate-b")
            self.assertFalse(rep["ok"])
            self.assertTrue(any("FAULT_INJECTION_CLASS_LEAK" in v for v in rep["violations"]))
            self.assertTrue(any("STALE_EMBEDDED_LIBRARY:order!" in v for v in rep["violations"]))
            self.assertTrue(any("VARIANT_MISSING_MARKER:candidate-b:pay:ai.pay.stage" in v for v in rep["violations"]))


class TestStageFF13Playbook(unittest.TestCase):
    def test_f13_playbook_covers_all_variants_tiers_and_overhead_rules(self):
        text = (ROOT / "docs-2/v92-f13-build-and-switch-playbook.md").read_text(encoding="utf-8")
        for token in (
            "ea16206",
            "fdd42f7",
            "AI_CAMPAIGN_CONFIRM_MAX_BATCH",
            "Tier-32", "Tier-24", "Tier-16", "Tier-8", "Tier-4", "Tier-1",
            "Prepare-LoadTestStack.py",
            "Summarize-LoadPairs.py",
            "Sample-DbLocksAndOutbox.py",
            "AI_RECONCILIATION_ENABLED",
            "禁止关闭任何正确性保护",
        ):
            self.assertIn(token, text, f"Missing expected F13 token: {token}")


if __name__ == "__main__":
    unittest.main()
