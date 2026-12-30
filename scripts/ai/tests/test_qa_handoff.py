"""Offline regression coverage for the G03/H01 handoff. No containers or network."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from test_stage_f_tools import _load_module, prep, stats, SCRIPTS_DIR

load = _load_module("campaign_load", "Test-CampaignLoad.py")
sample = _load_module("sampling", "Sample-DbLocksAndOutbox.py")


class ReceiptTests(unittest.TestCase):
    def test_mysql_trailing_empty_columns(self):
        raw = ("\t".join(["x"] * 30 + ["", ""]) + "\r\n").encode()
        with patch.object(load.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, raw)):
            self.assertEqual(load.sql("SELECT ...").split("\t"), ["x"] * 30 + ["", ""])

    def test_legacy_release_and_candidate_request_binding(self):
        for variant, requests in (("benchmark-a", 1), ("control-b-only", 1), ("candidate-b", 2)):
            with patch.object(load, "sql", side_effect=["0", "1"]), patch.object(
                    load, "compose", return_value=f"50\n1\n1\n{requests}") as redis:
                self.assertTrue(load.queue_drained(123, 123, 50, 0, "qa", variant))
                self.assertIn(b"lc:qa:flash:", redis.call_args.kwargs["data"])

    def test_broker_live_output_or_unknown(self):
        values = {
            "getBrokerConfig": "flushDiskType                      =  SYNC_FLUSH",
            "topicStatus": "ai-v0  0  0  0  N/A\nai-v0  1  0  0  N/A",
            "consumerProgress": "Consume Diff Total: 0\nConsume Inflight Total: 0",
            "brokerStatus": "timerCongestNum   : 0\ntimerOffsetBehind    : 0",
        }
        with patch.object(prep, "_run_capture", side_effect=lambda cmd: values[cmd[5]]):
            good = prep._inspect_broker_live([])
            self.assertEqual(good["groups_checked"], 12)
            self.assertEqual(good["flush_disk_type"], "SYNC_FLUSH")
            self.assertEqual(good["unconsumed_lag"], 0)
            self.assertEqual(good["delayed_messages_pending"], 0)
            self.assertEqual(good["stale_topic_offsets"], 0)
            values["brokerStatus"] = "timerCongestNum : 3\ntimerOffsetBehind : 2"
            self.assertEqual(prep._inspect_broker_live([])["delayed_messages_pending"], 5)
            for command, field in [("topicStatus", "stale_topic_offsets"), ("brokerStatus", "delayed_messages_pending"),
                                   ("consumerProgress", "unconsumed_lag"), ("getBrokerConfig", "flush_disk_type")]:
                with patch.dict(values, {command: "unparseable success"}):
                    self.assertIsNone(prep._inspect_broker_live([])[field])
        self.assertEqual(prep._topic_offset_total("ai-v0 0 5 5\nai-v0 1 0 0"), 5)

    def test_only_pristine_seed_keys_excluded(self):
        rows = "100\t201\t590\n101\t202\t1990"
        keys, replies = [], []
        for row in rows.splitlines():
            cid, package, price = row.split("\t")
            ns = f"lc:qa:flash:v1:{{{cid}}}:"
            keys.extend([ns+"meta", ns+"publish-fence"])
            keys.extend(ns+f"e:{cid}:"+s for s in ["stock","users","requests","holds","pending"])
            replies.append("\n".join([cid,"OPEN","50",package,price,"1","50","1","inf",cid,"0"] + ["1",cid]*3))
        for extra in ([], ["lc:qa:flash:v1:{999}:meta"]):
            with patch.object(prep, "_run_capture", side_effect=[rows, "\n".join(keys+extra), *replies]):
                self.assertEqual(prep._inspect_seed_keys([], "qa")["flash_keys_count"], len(extra))
        with patch.object(prep, "_run_capture", side_effect=[rows, "\n".join(keys), replies[0].replace("50","49")]):
            with self.assertRaises(ValueError):
                prep._inspect_seed_keys([], "qa")

    def test_unknown_volume_owner_aborts_before_down(self):
        with patch.object(prep, "_run_capture", side_effect=["qa_mysql-data", '{"com.docker.compose.project":"other"}']):
            with self.assertRaisesRegex(ValueError, "UNVERIFIED_VOLUME_OWNER"):
                prep._verify_volume_owners("qa", ["qa_mysql-data"])
        with patch.object(prep, "plan_reset_steps", return_value={"volume_names": ["qa_mysql-data"]}), \
             patch.object(prep, "_verify_volume_owners", side_effect=ValueError("wrong owner")), \
             patch.object(prep.subprocess, "run") as run:
            self.assertEqual(prep.main(["reset", "--project", "qa"]), 2)
            run.assert_not_called()

    def test_dry_run_requires_credentials(self):
        with patch.object(prep, "render_and_validate_compose", return_value=(None, [])):
            self.assertEqual(prep.main(["reset", "--project", "qa", "--dry-run"]), 2)

    def test_failed_outbox_query_is_not_an_empty_queue(self):
        with patch.object(sample.MysqlRunner, "query_tsv", side_effect=RuntimeError("unavailable")):
            with self.assertRaises(RuntimeError):
                sample.sample_outbox_by_service_topic(sample.MysqlRunner(None))

    def test_long_run_budget(self):
        config = dict(qps=150, duration_s=1800, workers=96, stock=270000,
                      max_holds=300000, campaign_redis_maxmemory_mb=512)
        pure = prep.evaluate_capacity_budget(**config)
        mixed = prep.evaluate_capacity_budget(**config, pay_ratio=.6, cancel_ratio=.2, natural_expiry_ratio=.2)
        self.assertFalse(pure["ok"])
        self.assertEqual(pure["estimates"]["recovery_total_demand_qps"], 600)
        self.assertTrue(mixed["ok"])
        self.assertEqual(mixed["estimates"]["recovery_total_demand_qps"], 276)

    def test_invalid_broker_pause_is_rejected_before_io(self):
        cmd = [sys.executable, "-B", str(SCRIPTS_DIR / "Test-CampaignLoad.py"),
               "--segmented", "--arrival-rate", "1", "--duration", "1", "--broker-pause-seconds", "2"]
        self.assertEqual(subprocess.run(cmd, capture_output=True).returncode, 2)


class PairTests(unittest.TestCase):
    def setUp(self):
        self.row = dict(offered_qps=100, workers=64, offer_duration_s=30, window_seconds=30,
                        mode="REDIS_MQ", requests=3000, sent_requests=2998, not_sent_requests=2, accepted=2900,
                        orders_confirmed=2900, orders_per_second_with_drain=96, order_create_ms={"samples":2900,"p99":700},
                        order_drain_s=.3, admission_unavailable=0, ledger_ok=True)
        self.aa = [dict(pair_id=f"aa{i}", tier_qps=100, a1=self.row.copy(), a2=self.row.copy()) for i in range(5)]
        self.ab = [dict(pair_id=f"ab{i}", tier_qps=100, order="AB" if i%2==0 else "BA",
                        a=self.row.copy(), b=self.row.copy()) for i in range(5)]

    def verdict(self):
        baseline = stats.summarize_aa_pairs(self.aa)
        return stats.summarize_ab_pairs(self.ab, aa_summary=baseline)["tiers"]["100"]["verdict"]

    def test_one_complete_baseline_pair_does_not_count_as_five(self):
        self.assertEqual(self.verdict(), "PASS_NON_REGRESSING")
        for p in self.aa[1:]:
            p["a2"] = {}
        self.assertEqual(self.verdict(), "INSUFFICIENT_DATA_MISSING_AA_BASELINE")

    def test_no_pass_on_either_side(self):
        for rows, roles in [(self.aa, ("a1", "a2")), (self.ab, ("a", "b"))]:
            for role in roles:
                for changes in [dict(ledger_ok=False), dict(ledger_ok="false"), dict(admission_unavailable=1),
                                dict(admission_unavailable=None, responses={"accepted":2900}), dict(offered_qps=150),
                                dict(workers=96), dict(not_sent_requests=3), dict(order_drain_s=float("nan"))]:
                    with self.subTest(role=role, changes=changes), patch.dict(rows[0][role], changes):
                        self.assertNotIn(self.verdict(), ("PASS_NON_REGRESSING", "IMPROVED"))
        self.ab[0]["pair_id"] = "ab1"
        self.assertEqual(self.verdict(), "INVALID_CONTAMINATED_RERUN_PAIR")

    def test_directory_reader_checks_preflight_and_order(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for name, role, t in [("AA","a1",1), ("AA","a2",2), ("BA","b",3), ("BA","a",4)]:
                folder = root / f"100-{name}-01-{role}"
                folder.mkdir()
                variant = "candidate-b" if role == "b" else "benchmark-a"
                row = dict(self.row, variant=variant, project=role, type="final_summary", profile="L", confirm_batch=32,
                           capacity=dict(stock=3000,max_holds_limit=10000), live_status_polls=dict(qps_cap=0),
                           started_utc=f"2026-12-01T0{t}:00:00Z", finished_utc=f"2026-12-01T0{t}:01:00Z")
                (folder/"round.json").write_text(json.dumps(row))
                (folder/"preflight.json").write_text(json.dumps(dict(verdict=dict(clean=True),
                    snapshot=dict(project=role,variant=variant))))
            aa, ab = stats.read_round_pairs(root)
            self.assertEqual((len(aa), len(ab), ab[0]["order"]), (1,1,"BA"))
            (folder/"preflight.json").write_text('{"verdict":{"clean":false}}')
            with self.assertRaises(ValueError):
                stats.read_round_pairs(root)
