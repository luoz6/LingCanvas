#!/usr/bin/env python3
"""
V9.2 E02 Read-only MySQL 8.0 Lock-Wait, Blocking SQL, Index, and Per-Service Outbox Sampler.

Samples:
1. Global InnoDB row-lock status deltas (Innodb_row_lock_waits, Innodb_row_lock_time, max, current_waits)
   so short waits missed between polling ticks are explicitly quantified.
2. Live lock waits via performance_schema.data_lock_waits + data_locks + information_schema.innodb_trx
   + performance_schema.events_statements_current, classifying objects into:
   queue_bucket | stock | quota | intent | reservation | outbox | order_pay_credit | other
   and classifying transactions into T1 / T2 / OUTBOX / RECOVERY / ORDER_PAY_GRANT / OTHER.
3. Table/index I/O wait deltas (performance_schema.table_io_waits_summary_by_index_usage) and top SQL
   digests with lock times (performance_schema.events_statements_summary_by_digest) across all 4 AI schemas.
4. Per-service, per-topic Outbox backlog snapshot explicitly separating:
   - due PENDING (next_send_at <= UTC_TIMESTAMP(3))
   - broker-delayed due PENDING (deliver_at > UTC_TIMESTAMP(3), e.g. ai-order-expire waiting handoff)
   - future-scheduled PENDING (next_send_at > UTC_TIMESTAMP(3), NOT counted as due backlog)
   - SENDING and FAILED counts + oldest due age in seconds.

Read-only: executes only SELECT and SHOW GLOBAL STATUS queries.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional, Tuple


AI_SCHEMAS = [
    ("campaign", "ai_campaign_db"),
    ("order", "ai_order_db"),
    ("pay", "ai_pay_db"),
    ("creation", "ai_creation_db"),
]

OBJECT_CATEGORIES = {
    "campaign_queue_bucket": "queue_bucket",
    "campaign_admission_control": "queue_bucket",
    "campaign": "stock",
    "campaign_stock_flow": "stock",
    "campaign_user_quota": "quota",
    "campaign_intent": "intent",
    "campaign_hold_guard": "intent",
    "purchase_request": "intent",
    "campaign_reservation": "reservation",
    "outbox_event": "outbox",
    "consumed_event": "outbox",
    "orders": "order_pay_credit",
    "payment": "order_pay_credit",
    "credit_account": "order_pay_credit",
    "credit_ledger": "order_pay_credit",
}


def classify_object(table_name: Optional[str]) -> str:
    if not table_name:
        return "other"
    return OBJECT_CATEGORIES.get(table_name.lower(), "other")


def classify_stage(table_name: Optional[str], sql_text: Optional[str]) -> str:
    tbl = (table_name or "").lower()
    sql = (sql_text or "").lower()
    if "outbox_event" in sql or tbl == "outbox_event":
        return "OUTBOX"
    if "campaign_queue_bucket" in sql or tbl == "campaign_queue_bucket":
        if "queued=queued-" in sql.replace(" ", "") or "queued - " in sql:
            return "T2_BUCKET_RELEASE"
        return "T1_BUCKET_RESERVE"
    if tbl in ("campaign_intent", "campaign_hold_guard", "purchase_request") or "campaign_intent" in sql:
        if "insert" in sql and ("purchase_request" in sql or "campaign_intent" in sql):
            return "T1_ADMISSION"
        return "T2_CONFIRM"
    if tbl in ("campaign", "campaign_stock_flow") or "update campaign set available" in sql:
        if "available=available+" in sql.replace(" ", ""):
            return "TERMINAL_RELEASE"
        return "T2_STOCK_DEDUCT"
    if tbl == "campaign_user_quota":
        if "sold" in sql or "released" in sql:
            return "TERMINAL_QUOTA"
        return "T2_QUOTA"
    if tbl == "campaign_reservation":
        if "next_check_at" in sql or "order_no" in sql:
            return "RECOVERY_BIND"
        return "T2_RESERVATION"
    if tbl in ("orders", "payment", "credit_account", "credit_ledger"):
        return "ORDER_PAY_GRANT"
    return "OTHER"


class MysqlRunner:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args

    def query_tsv(self, sql: str) -> List[List[str]]:
        env = os.environ.copy()
        if self.args.password is not None:
            env["MYSQL_PWD"] = self.args.password

        if self.args.docker_container:
            cmd = [
                "docker", "exec", "-i",
                "-e", f"MYSQL_PWD={self.args.password or ''}",
                self.args.docker_container,
                "mysql", f"-u{self.args.user}", "--batch", "--raw", "--skip-column-names",
                "--default-character-set=utf8mb4",
            ]
        elif self.args.compose_file:
            cmd = ["docker", "compose"]
            files = self.args.compose_file if isinstance(self.args.compose_file, list) else [self.args.compose_file]
            for cf in files:
                cmd += ["-f", cf]
            if getattr(self.args, "env_file", None):
                cmd += ["--env-file", self.args.env_file]
            if self.args.project:
                cmd += ["-p", self.args.project]
            cmd += [
                "exec", "-T", self.args.mysql_service,
                "sh", "-c",
                f'MYSQL_PWD="{self.args.password or "$MYSQL_ROOT_PASSWORD"}" mysql -u{self.args.user} --batch --raw --skip-column-names --default-character-set=utf8mb4',
            ]
        else:
            cmd = [
                "mysql",
                f"-h{self.args.host}",
                f"-P{self.args.port}",
                f"-u{self.args.user}",
                "--batch", "--raw", "--skip-column-names",
                "--default-character-set=utf8mb4",
            ]

        proc = subprocess.run(
            cmd,
            input=sql.encode("utf-8"),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=env,
            check=False,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise RuntimeError(f"mysql query failed (rc={proc.returncode}): {err}")
        lines = proc.stdout.decode("utf-8", errors="replace").splitlines()
        return [line.split("\t") for line in lines if line != ""]


def read_global_lock_status(runner: MysqlRunner) -> Dict[str, int]:
    rows = runner.query_tsv("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock%';")
    out: Dict[str, int] = {}
    for row in rows:
        if len(row) >= 2:
            try:
                out[row[0]] = int(row[1])
            except ValueError:
                pass
    return out


def sample_live_lock_waits(runner: MysqlRunner) -> List[Dict[str, Any]]:
    sql = """
SELECT
    COALESCE(rl.OBJECT_SCHEMA, ''),
    COALESCE(rl.OBJECT_NAME, ''),
    COALESCE(rl.INDEX_NAME, ''),
    COALESCE(rl.LOCK_TYPE, ''),
    COALESCE(rl.LOCK_MODE, ''),
    COALESCE(rl.LOCK_DATA, ''),
    COALESCE(bl.LOCK_MODE, ''),
    COALESCE(rtrx.trx_id, ''),
    COALESCE(btrx.trx_id, ''),
    COALESCE(TIMESTAMPDIFF(MICROSECOND, rtrx.trx_wait_started, NOW(6)) DIV 1000, 0),
    COALESCE(TIMESTAMPDIFF(MICROSECOND, btrx.trx_started, NOW(6)) DIV 1000, 0),
    COALESCE(btrx.trx_rows_locked, 0),
    COALESCE(REPLACE(REPLACE(LEFT(COALESCE(rtrx.trx_query, rst.SQL_TEXT, ''), 300), '\\t', ' '), '\\n', ' '), ''),
    COALESCE(REPLACE(REPLACE(LEFT(COALESCE(btrx.trx_query, bst.SQL_TEXT, ''), 300), '\\t', ' '), '\\n', ' '), '')
FROM performance_schema.data_lock_waits w
JOIN performance_schema.data_locks rl ON rl.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
JOIN performance_schema.data_locks bl ON bl.ENGINE_LOCK_ID = w.BLOCKING_ENGINE_LOCK_ID
LEFT JOIN information_schema.innodb_trx rtrx ON rtrx.trx_id = w.REQUESTING_ENGINE_TRANSACTION_ID
LEFT JOIN information_schema.innodb_trx btrx ON btrx.trx_id = w.BLOCKING_ENGINE_TRANSACTION_ID
LEFT JOIN performance_schema.threads rth ON rth.PROCESSLIST_ID = rtrx.trx_mysql_thread_id
LEFT JOIN performance_schema.events_statements_current rst ON rst.THREAD_ID = rth.THREAD_ID
LEFT JOIN performance_schema.threads bth ON bth.PROCESSLIST_ID = btrx.trx_mysql_thread_id
LEFT JOIN performance_schema.events_statements_current bst ON bst.THREAD_ID = bth.THREAD_ID
WHERE rl.OBJECT_SCHEMA IN ('ai_campaign_db','ai_order_db','ai_pay_db','ai_creation_db');
"""
    rows = runner.query_tsv(sql)
    events = []
    for r in rows:
        if len(r) < 14:
            continue
        table = r[1]
        req_sql = r[12]
        blk_sql = r[13]
        events.append({
            "schema": r[0],
            "table": table,
            "category": classify_object(table),
            "index": r[2],
            "lockType": r[3],
            "requestingMode": r[4],
            "lockData": r[5],
            "blockingMode": r[6],
            "requestingTrxId": r[7],
            "blockingTrxId": r[8],
            "waitMs": int(r[9] or 0),
            "blockerAgeMs": int(r[10] or 0),
            "blockerRowsLocked": int(r[11] or 0),
            "requestingStage": classify_stage(table, req_sql),
            "blockingStage": classify_stage(table, blk_sql),
            "requestingSql": req_sql,
            "blockingSql": blk_sql,
        })
    return events


def sample_index_io_waits(runner: MysqlRunner) -> Dict[Tuple[str, str, str], Dict[str, int]]:
    sql = """
SELECT OBJECT_SCHEMA, OBJECT_NAME, COALESCE(INDEX_NAME, 'TABLE_SCAN'),
       COUNT_STAR, SUM_TIMER_WAIT, COUNT_READ, COUNT_WRITE
FROM performance_schema.table_io_waits_summary_by_index_usage
WHERE OBJECT_SCHEMA IN ('ai_campaign_db','ai_order_db','ai_pay_db','ai_creation_db')
  AND COUNT_STAR > 0;
"""
    rows = runner.query_tsv(sql)
    snap: Dict[Tuple[str, str, str], Dict[str, int]] = {}
    for r in rows:
        if len(r) < 7:
            continue
        snap[(r[0], r[1], r[2])] = {
            "count": int(r[3] or 0),
            "waitPs": int(r[4] or 0),
            "reads": int(r[5] or 0),
            "writes": int(r[6] or 0),
        }
    return snap


def sample_top_sql_digests(runner: MysqlRunner, limit: int = 20) -> List[Dict[str, Any]]:
    sql = f"""
SELECT COALESCE(SCHEMA_NAME, ''),
       DIGEST,
       COUNT_STAR,
       ROUND(SUM_TIMER_WAIT / 1e9, 3),
       ROUND(AVG_TIMER_WAIT / 1e9, 3),
       ROUND(SUM_LOCK_TIME / 1e9, 3),
       SUM_ROWS_EXAMINED,
       SUM_ROWS_AFFECTED,
       REPLACE(REPLACE(LEFT(DIGEST_TEXT, 240), '\\t', ' '), '\\n', ' ')
FROM performance_schema.events_statements_summary_by_digest
WHERE SCHEMA_NAME IN ('ai_campaign_db','ai_order_db','ai_pay_db','ai_creation_db')
ORDER BY SUM_LOCK_TIME DESC, SUM_TIMER_WAIT DESC
LIMIT {int(limit)};
"""
    rows = runner.query_tsv(sql)
    digests = []
    for r in rows:
        if len(r) < 9:
            continue
        digests.append({
            "schema": r[0],
            "digest": r[1],
            "count": int(r[2] or 0),
            "sumTimerMs": float(r[3] or 0.0),
            "avgTimerMs": float(r[4] or 0.0),
            "sumLockTimeMs": float(r[5] or 0.0),
            "sumRowsExamined": int(r[6] or 0),
            "sumRowsAffected": int(r[7] or 0),
            "digestText": r[8],
        })
    return digests


def sample_outbox_by_service_topic(runner: MysqlRunner) -> Dict[str, List[Dict[str, Any]]]:
    result: Dict[str, List[Dict[str, Any]]] = {}
    for service, schema in AI_SCHEMAS:
        sql = f"""
SELECT topic,
       SUM(CASE WHEN state='PENDING' AND next_send_at<=UTC_TIMESTAMP(3) THEN 1 ELSE 0 END) AS due_pending,
       SUM(CASE WHEN state='PENDING' AND next_send_at<=UTC_TIMESTAMP(3) AND deliver_at IS NOT NULL AND deliver_at>UTC_TIMESTAMP(3) THEN 1 ELSE 0 END) AS broker_delay_pending,
       SUM(CASE WHEN state='PENDING' AND next_send_at>UTC_TIMESTAMP(3) THEN 1 ELSE 0 END) AS future_scheduled,
       SUM(CASE WHEN state='SENDING' THEN 1 ELSE 0 END) AS sending,
       SUM(CASE WHEN state='FAILED' THEN 1 ELSE 0 END) AS failed,
       COALESCE(TIMESTAMPDIFF(SECOND, MIN(CASE WHEN state='PENDING' AND next_send_at<=UTC_TIMESTAMP(3) THEN next_send_at END), UTC_TIMESTAMP(3)), 0) AS oldest_due_pending_sec,
       COALESCE(TIMESTAMPDIFF(SECOND, MIN(CASE WHEN state='FAILED' THEN created_at END), UTC_TIMESTAMP(3)), 0) AS oldest_failed_sec
FROM {schema}.outbox_event
WHERE state IN ('PENDING','SENDING','FAILED')
GROUP BY topic
ORDER BY topic;
"""
        rows = runner.query_tsv(sql)
        items = []
        for r in rows:
            if len(r) < 8:
                raise RuntimeError(f"Incomplete Outbox counters for {service}")
            items.append({
                "topic": r[0],
                "duePending": int(r[1] or 0),
                "brokerDelayPending": int(r[2] or 0),
                "futureScheduledExcludedFromBacklog": int(r[3] or 0),
                "sending": int(r[4] or 0),
                "failed": int(r[5] or 0),
                "oldestDuePendingSec": max(0, int(r[6] or 0)),
                "oldestFailedSec": max(0, int(r[7] or 0)),
            })
        result[service] = items
    return result


def aggregate_waits(samples: List[Dict[str, Any]]) -> Dict[str, Any]:
    by_category: Dict[str, Dict[str, Any]] = {}
    by_table_index: Dict[str, Dict[str, Any]] = {}
    for ev in samples:
        cat = ev["category"]
        c = by_category.setdefault(cat, {"hits": 0, "maxWaitMs": 0, "sumWaitMs": 0, "stages": {}})
        c["hits"] += 1
        c["maxWaitMs"] = max(c["maxWaitMs"], ev["waitMs"])
        c["sumWaitMs"] += ev["waitMs"]
        stage_key = f"{ev['requestingStage']}<-{ev['blockingStage']}"
        c["stages"][stage_key] = c["stages"].get(stage_key, 0) + 1

        ti_key = f"{ev['schema']}.{ev['table']}[{ev['index']}]"
        ti = by_table_index.setdefault(ti_key, {
            "category": cat, "hits": 0, "maxWaitMs": 0, "sumWaitMs": 0, "modes": {}
        })
        ti["hits"] += 1
        ti["maxWaitMs"] = max(ti["maxWaitMs"], ev["waitMs"])
        ti["sumWaitMs"] += ev["waitMs"]
        m_key = f"req:{ev['requestingMode']}/blk:{ev['blockingMode']}"
        ti["modes"][m_key] = ti["modes"].get(m_key, 0) + 1
    return {"byCategory": by_category, "byTableIndex": by_table_index}


def diff_index_io(
    before: Dict[Tuple[str, str, str], Dict[str, int]],
    after: Dict[Tuple[str, str, str], Dict[str, int]],
) -> List[Dict[str, Any]]:
    deltas = []
    for key, a in after.items():
        b = before.get(key, {"count": 0, "waitPs": 0, "reads": 0, "writes": 0})
        dc = a["count"] - b["count"]
        dw = a["waitPs"] - b["waitPs"]
        if dc > 0 or dw > 0:
            deltas.append({
                "schema": key[0],
                "table": key[1],
                "category": classify_object(key[1]),
                "index": key[2],
                "deltaCount": dc,
                "deltaWaitMs": round(dw / 1e9, 3),
                "deltaReads": a["reads"] - b["reads"],
                "deltaWrites": a["writes"] - b["writes"],
            })
    deltas.sort(key=lambda x: x["deltaWaitMs"], reverse=True)
    return deltas


def main() -> int:
    parser = argparse.ArgumentParser(description="Read-only MySQL 8.0 lock-wait and Outbox sampler (V9.2 E02).")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=13316)
    parser.add_argument("--user", default="root")
    parser.add_argument("--password", default=None)
    parser.add_argument("--docker-container", default=None, help="Run mysql inside an existing Docker container")
    parser.add_argument("--compose-file", action="append", default=None, help="Run mysql via docker compose exec (repeatable)")
    parser.add_argument("--env-file", default=None, help="Optional Docker Compose --env-file path")
    parser.add_argument("--project", default=None, help="Docker compose project name")
    parser.add_argument("--mysql-service", default="mysql")
    parser.add_argument("--duration-seconds", type=float, default=5.0)
    parser.add_argument("--interval-ms", type=int, default=200)
    parser.add_argument("--outbox-interval-seconds", type=int, default=0,
                        help="Also capture timestamped Outbox and binding samples during a run (0 = end only)")
    parser.add_argument("--out", default=None, help="Optional JSON output file")
    args = parser.parse_args()

    runner = MysqlRunner(args)
    started_utc = datetime.now(timezone.utc).isoformat()
    global_before = read_global_lock_status(runner)
    io_before = sample_index_io_waits(runner)

    deadline = time.monotonic() + max(0.0, args.duration_seconds)
    interval_s = max(0.05, args.interval_ms / 1000.0)
    ticks = 0
    sampled_waits: List[Dict[str, Any]] = []
    timeline = []
    next_sample = time.monotonic()

    while True:
        ticks += 1
        sampled_waits.extend(sample_live_lock_waits(runner))
        if args.outbox_interval_seconds > 0 and time.monotonic() >= next_sample:
            at = datetime.now(timezone.utc).isoformat()
            bindings = runner.query_tsv("""
                SELECT COUNT(*), COALESCE(TIMESTAMPDIFF(SECOND,MIN(created_at),UTC_TIMESTAMP(3)),0)
                FROM ai_campaign_db.campaign_reservation WHERE status='RESERVED' AND order_no IS NULL;
            """)
            timeline.append({"sampledAtUtc": at, "unbound": int(bindings[0][0]),
                             "oldestUnboundSeconds": int(bindings[0][1]),
                             "outboxByServiceTopic": sample_outbox_by_service_topic(runner)})
            next_sample = time.monotonic() + args.outbox_interval_seconds
        if time.monotonic() >= deadline:
            break
        time.sleep(interval_s)

    global_after = read_global_lock_status(runner)
    io_after = sample_index_io_waits(runner)
    outbox = sample_outbox_by_service_topic(runner)
    digests = sample_top_sql_digests(runner)

    delta_waits = global_after.get("Innodb_row_lock_waits", 0) - global_before.get("Innodb_row_lock_waits", 0)
    delta_time_ms = global_after.get("Innodb_row_lock_time", 0) - global_before.get("Innodb_row_lock_time", 0)

    report = {
        "sampledAtUtc": started_utc,
        "durationSeconds": args.duration_seconds,
        "intervalMs": args.interval_ms,
        "ticks": ticks,
        "caveat": (
            f"Point-in-time polling every {args.interval_ms}ms may miss short lock waits shorter than the poll interval. "
            "Always interpret sampled lock waits together with globalRowLockDelta (instance-wide exact InnoDB counters) "
            "and tableIndexIoDelta / topSqlDigests."
        ),
        "globalRowLockDelta": {
            "waits": delta_waits,
            "timeMs": delta_time_ms,
            "maxTimeMs": global_after.get("Innodb_row_lock_time_max", 0),
            "currentWaitsEnd": global_after.get("Innodb_row_lock_current_waits", 0),
            "sampledWaitObservations": len(sampled_waits),
        },
        "lockWaitSummary": aggregate_waits(sampled_waits),
        "lockWaitSamples": sampled_waits[:100],
        "tableIndexIoDelta": diff_index_io(io_before, io_after)[:40],
        "topSqlDigests": digests,
        "outboxByServiceTopic": outbox,
        "timeline": timeline,
    }

    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as fh:
            fh.write(text + "\n")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
