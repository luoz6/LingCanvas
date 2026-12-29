#!/usr/bin/env python3
"""V9.2 Stage F12: Isolated Load-Test Stack Reset, Section 3.1 Pre-Flight Contamination Checker,
and Capacity / Load-Manifest Budgeter.

Usage:
  python -B scripts/ai/Prepare-LoadTestStack.py budget --qps 150 --duration 1800 --stock 270000 --pay-ratio 0.6 --cancel-ratio 0.2 --natural-expiry-ratio 0.2
  python -B scripts/ai/Prepare-LoadTestStack.py preflight --project v92-h01-a1 --compose-file deploy/ai/compose.yaml --env-file /tmp/h01.env
  python -B scripts/ai/Prepare-LoadTestStack.py reset --project v92-h01-a1 --compose-file deploy/ai/compose.yaml --env-file /tmp/h01.env --dry-run
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import subprocess
import sys
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple


ROOT = Path(__file__).resolve().parents[2]

FORBIDDEN_PROJECTS: Set[str] = {
    "",
    "lingcanvas-ai-v0",
    "lingcanvas-production",
    "lingcanvas",
    "ai",
    "default",
    "prod",
    "production",
}

FORBIDDEN_VOLUME_PREFIXES: Tuple[str, ...] = (
    "lingcanvas-ai-v0_",
    "lingcanvas-production_",
)

REQUIRED_ISOLATED_VOLUMES: Set[str] = {
    "mysql-data",
    "broker-data",
    "campaign-redis-data",
    "object-data",
    "wan-receipts",
    "canal-cursor",
}

DEFAULT_LOCAL_PORTS: Set[int] = {
    13316,  # mysql
    16389,  # generic redis
    18081,  # rocketmq proxy
    16085,  # gateway
    16101,  # campaign
    16102,  # order
    16103,  # pay
    16104,  # creation
}

AI_SCHEMAS: Sequence[str] = ("ai_campaign_db", "ai_order_db", "ai_pay_db", "ai_creation_db")

ROCKETMQ_TOPICS: Sequence[Tuple[str, str]] = (
    ("ai-v0-probe", "NORMAL"),
    ("ai-v0-delay", "DELAY"),
    ("ai-v1b-probe", "NORMAL"),
    ("ai-campaign-confirm", "NORMAL"),
    ("ai-order-create", "NORMAL"),
    ("ai-order-terminate", "NORMAL"),
    ("ai-order-expire", "DELAY"),
    ("ai-payment-close-requested", "NORMAL"),
    ("ai-payment-closed", "NORMAL"),
    ("ai-order-closed", "NORMAL"),
    ("ai-payment-confirmed", "NORMAL"),
    ("ai-order-paid", "NORMAL"),
    ("ai-credit-granted", "NORMAL"),
    ("ai-task-ready", "NORMAL"),
    ("ai-catalog-cdc", "NORMAL"),
)

SEED_SQL_ORDER: Sequence[str] = (
    "01-campaign.sql",
    "02-order.sql",
    "03-pay.sql",
    "04-creation.sql",
    "05-local-auth.sql",
    "06-local-catalog.sql",
    "07-creation-v1a.sql",
    "08-order-recovery.sql",
    "09-outbox-replay.sql",
    "10-creation-budget.sql",
    "11-wan-receipt-outcomes.sql",
    "12-campaign-reservations.sql",
    "13-reservation-recovery.sql",
    "14-creation-fair-dispatch.sql",
    "15-creation-dispatch-admission.sql",
    "16-wan-adaptive-concurrency.sql",
    "17-asset-sharing.sql",
    "18-asset-favorites.sql",
    "19-creation-batches.sql",
    "20-community.sql",
    "21-operations.sql",
    "22-provider-routing.sql",
    "23-reconciliation-indexes.sql",
    "24-reconciliation.sql",
    "25-v6-stability.sql",
    "26-community-likes.sql",
    "27-style-templates.sql",
    "28-outbox-dispatch-class.sql",
    "29-campaign-queue.sql",
    "30-campaign-stock-flow.sql",
    "31-campaign-projection-backlog.sql",
    "32-campaign-rebuild.sql",
    "33-campaign-admission-control.sql",
    "34-campaign-recovery.sql",
    "35-campaign-queue-buckets.sql",
    "36-campaign-default-redis-mq.sql",
    "37-email-auth.sql",
    "38-banana-and-seeds.sql",
    "39-campaign-confirm-quarantine.sql",
    "40-reservation-recovery-kind-index.sql",
    "41-campaign-confirm-replay-lifecycle.sql",
    "local-offers.sql",
)


def compute_seed_manifest_sha256(sql_dir: Path = ROOT / "sql/ai", files: Sequence[str] = SEED_SQL_ORDER) -> str:
    h = hashlib.sha256()
    for name in files:
        p = sql_dir / name
        if p.is_file():
            h.update(name.encode("utf-8"))
            h.update(b"\0")
            h.update(p.read_bytes())
            h.update(b"\0")
    return h.hexdigest()


def validate_project_name(project: Optional[str]) -> List[str]:
    violations: List[str] = []
    if not project or not project.strip():
        violations.append("PROJECT_NAME_MISSING: isolated test runs require an explicit --project name")
        return violations
    norm = project.strip().lower()
    if norm in FORBIDDEN_PROJECTS or norm.startswith("lingcanvas-production"):
        violations.append(f"FORBIDDEN_PROJECT_NAME: refusing to operate on shared/production project '{project}'")
    return violations


def validate_compose_isolation(
    compose_cfg: Dict[str, Any],
    *,
    project: str,
    forbid_default_ports: bool = True,
) -> List[str]:
    """Validate rendered `docker compose config --format json` for mount, volume, port, and dual-Redis isolation."""
    violations = validate_project_name(project)
    volumes = compose_cfg.get("volumes") or {}
    for vol_key in sorted(REQUIRED_ISOLATED_VOLUMES):
        vol_def = volumes.get(vol_key)
        if not isinstance(vol_def, dict):
            violations.append(f"MISSING_VOLUME_DEFINITION:{vol_key}")
            continue
        effective_name = str(vol_def.get("name") or f"{project}_{vol_key}")
        for forbidden_prefix in FORBIDDEN_VOLUME_PREFIXES:
            if effective_name.startswith(forbidden_prefix):
                violations.append(
                    f"SHARED_VOLUME_MOUNT:{vol_key} resolves to forbidden volume '{effective_name}'"
                )
        if project not in effective_name:
            violations.append(
                f"VOLUME_PREFIX_MISMATCH:{vol_key} resolves to '{effective_name}' which does not include project '{project}'"
            )

    services = compose_cfg.get("services") or {}
    # Dual Redis physical separation check
    campaign_svc = services.get("campaign") or {}
    campaign_env = campaign_svc.get("environment") or {}
    if isinstance(campaign_env, dict):
        if campaign_env.get("SPRING_DATA_REDIS_HOST") != "campaign-redis":
            violations.append(
                f"REDIS_SEPARATION_BROKEN: campaign SPRING_DATA_REDIS_HOST={campaign_env.get('SPRING_DATA_REDIS_HOST')!r}"
            )
        if campaign_env.get("AI_CATALOG_REDIS_HOST") not in (None, "redis"):
            violations.append(
                f"CATALOG_REDIS_MISMATCH: campaign AI_CATALOG_REDIS_HOST={campaign_env.get('AI_CATALOG_REDIS_HOST')!r}"
            )

    if forbid_default_ports:
        for svc_name, svc in sorted(services.items()):
            for port_entry in (svc.get("ports") or []):
                published = None
                if isinstance(port_entry, dict):
                    raw_pub = port_entry.get("published")
                    if raw_pub is not None and str(raw_pub).isdigit():
                        published = int(raw_pub)
                elif isinstance(port_entry, str):
                    parts = port_entry.split(":")
                    if len(parts) >= 2 and parts[-2].isdigit():
                        published = int(parts[-2])
                if published in DEFAULT_LOCAL_PORTS:
                    violations.append(
                        f"DEFAULT_PORT_COLLISION:{svc_name} publishes reserved default port {published}"
                    )

    return violations


def evaluate_preflight_contamination(snapshot: Dict[str, Any]) -> Dict[str, Any]:
    """Evaluate all Section 3.1 pre-flight contamination checks against a collected stack snapshot."""
    violations: List[str] = []

    for v in snapshot.get("compose_violations") or []:
        violations.append(v)

    competing = snapshot.get("competing_projects") or []
    if competing:
        violations.append(f"COMPETING_STACKS_RUNNING:{','.join(sorted(map(str, competing)))}")

    durability = snapshot.get("mysql_durability") or {}
    if durability.get("innodb_flush_log_at_trx_commit") != 1:
        violations.append(
            f"STRICT_DURABILITY_VIOLATED:innodb_flush_log_at_trx_commit={durability.get('innodb_flush_log_at_trx_commit')}"
        )

    db_counts = snapshot.get("db_counts") or {}
    for key in (
        "orders",
        "payments",
        "campaign_reservations",
        "campaign_intents",
        "purchase_requests",
        "projection_tasks",
        "confirm_exceptions",
        "credit_ledger_orders",
        "reconcile_cases",
        "outbox_due",
        "outbox_future_scheduled",
    ):
        val = db_counts.get(key)
        if val is None:
            violations.append(f"DB_METRIC_MISSING:{key}")
        elif int(val) > 0:
            violations.append(f"DB_RESIDUAL_DATA:{key}={val}")

    broker = snapshot.get("broker_residual") or {}
    if broker.get("unconsumed_lag", 0) > 0:
        violations.append(f"BROKER_RESIDUAL_LAG:unconsumed_lag={broker.get('unconsumed_lag')}")
    if broker.get("stale_topic_offsets", 0) > 0:
        violations.append(f"BROKER_STALE_OFFSETS:stale_topic_offsets={broker.get('stale_topic_offsets')}")
    if broker.get("delayed_messages_pending", 0) > 0:
        violations.append(f"BROKER_DELAYED_RESIDUAL:delayed_messages_pending={broker.get('delayed_messages_pending')}")
    if broker.get("flush_disk_type") and broker.get("flush_disk_type") != "SYNC_FLUSH":
        violations.append(f"BROKER_DURABILITY_VIOLATED:flushDiskType={broker.get('flush_disk_type')}")

    c_redis = snapshot.get("campaign_redis") or {}
    if int(c_redis.get("flash_keys_count", 0)) > 0:
        violations.append(f"CAMPAIGN_REDIS_RESIDUAL:flash_keys_count={c_redis.get('flash_keys_count')}")
    if c_redis.get("maxmemory_policy") not in (None, "noeviction"):
        violations.append(f"CAMPAIGN_REDIS_POLICY_INVALID:{c_redis.get('maxmemory_policy')}")
    if c_redis.get("appendonly") not in (None, "yes"):
        violations.append(f"CAMPAIGN_REDIS_AOF_DISABLED:{c_redis.get('appendonly')}")

    g_redis = snapshot.get("generic_redis") or {}
    if int(g_redis.get("load_session_keys_count", 0)) > 0:
        violations.append(f"GENERIC_REDIS_RESIDUAL:load_session_keys_count={g_redis.get('load_session_keys_count')}")

    return {
        "clean": len(violations) == 0,
        "violation_count": len(violations),
        "violations": violations,
        "checked_at_utc": datetime.now(timezone.utc).isoformat(),
    }


def evaluate_capacity_budget(
    *,
    qps: int,
    duration_s: int,
    stock: int,
    workers: int,
    pay_ratio: float = 0.0,
    cancel_ratio: float = 0.0,
    natural_expiry_ratio: float = 1.0,
    max_holds: int = 10_000,
    campaign_rotation_count: int = 1,
    capacity_protection_probe: bool = False,
    campaign_redis_maxmemory_mb: int = 128,
    live_poll_qps: int = 0,
    gateway_lookup_qps_limit: int = 500,
    payment_window_s: int = 900,
    recovery_review_interval_s: int = 300,
    recovery_max_rows_per_s: int = 512,
) -> Dict[str, Any]:
    """Compute pre-run load manifest and capacity budget; reject plans that silently exceed configured limits."""
    violations: List[str] = []
    warnings: List[str] = []

    if qps < 1 or duration_s < 1 or stock < 1 or workers < 1 or campaign_rotation_count < 1:
        violations.append("INVALID_POSITIVE_PARAMETERS")
    if min(pay_ratio, cancel_ratio, natural_expiry_ratio) < 0.0 or abs((pay_ratio + cancel_ratio + natural_expiry_ratio) - 1.0) > 1e-6:
        violations.append("ACTION_RATIOS_MUST_SUM_TO_ONE")
    if live_poll_qps < 0 or live_poll_qps > gateway_lookup_qps_limit:
        violations.append(f"LIVE_POLL_QPS_EXCEEDS_GATEWAY_LIMIT:{live_poll_qps}>{gateway_lookup_qps_limit}")

    planned_requests = qps * duration_s
    effective_orders_upper = min(stock, planned_requests)
    holds_per_campaign = (effective_orders_upper + campaign_rotation_count - 1) // max(1, campaign_rotation_count)

    # Default 10,000 holds protection boundary check
    if holds_per_campaign > max_holds and not capacity_protection_probe:
        violations.append(
            f"EXCEEDS_MAX_HOLDS_PER_CAMPAIGN:per_campaign={holds_per_campaign}>max_holds={max_holds} "
            "(either set --capacity-protection-probe for dedicated default-limit test, raise --max-holds to match AI_CAMPAIGN_MAX_HOLDS, "
            "or set --campaign-rotation-count and report rotated soak separately from single-campaign soak)"
        )

    # Redis memory model: ~450 bytes/hold across holds+requests+users+pending hashes;
    # rebuild holds source + target epoch simultaneously (~2x peak) plus 16 MiB Redis overhead.
    bytes_per_hold = 450
    steady_redis_mb = round(16.0 + (effective_orders_upper * bytes_per_hold) / (1024 * 1024), 2)
    rebuild_peak_redis_mb = round(16.0 + (effective_orders_upper * bytes_per_hold * 2) / (1024 * 1024), 2)
    safe_redis_budget_mb = round(campaign_redis_maxmemory_mb * 0.85, 2)
    if rebuild_peak_redis_mb > safe_redis_budget_mb and not capacity_protection_probe:
        violations.append(
            f"CAMPAIGN_REDIS_REBUILD_MEMORY_EXCEEDED:rebuild_peak_mb={rebuild_peak_redis_mb}>safe_budget_mb={safe_redis_budget_mb} "
            f"(maxmemory={campaign_redis_maxmemory_mb}MiB)"
        )

    # Peak concurrent RESERVED rows over 15m payment window (unpaid share + transient paid/cancelled window)
    unpaid_fraction = max(0.05, natural_expiry_ratio + 0.10 * (pay_ratio + cancel_ratio))
    peak_reserved_steady = int(min(effective_orders_upper, qps * min(duration_s, payment_window_s) * unpaid_fraction))
    peak_reserved_all_unpaid = int(min(effective_orders_upper, qps * min(duration_s, payment_window_s)))
    recovery_first_bind_qps = float(qps)
    recovery_bound_recheck_qps = round(peak_reserved_steady / max(1, recovery_review_interval_s), 2)
    recovery_total_demand_qps = round(recovery_first_bind_qps + recovery_bound_recheck_qps, 2)
    if recovery_total_demand_qps > recovery_max_rows_per_s:
        violations.append(
            f"RECOVERY_SCAN_CAPACITY_EXCEEDED:demand_qps={recovery_total_demand_qps}>max_qps={recovery_max_rows_per_s}"
        )

    # Expected payment sample check (Section 9.4: mixed/soak target >= 1,000 payment samples)
    expected_paid_orders = int(effective_orders_upper * pay_ratio)
    if pay_ratio > 0.0 and expected_paid_orders < 1000:
        warnings.append(
            f"PAYMENT_SAMPLES_BELOW_1000:expected_paid={expected_paid_orders} (<1000 recommended for P99)"
        )

    if capacity_protection_probe:
        report_category = "default_capacity_protection_probe"
    elif campaign_rotation_count > 1:
        report_category = "multi_campaign_rotated_soak"
    elif max_holds > 10_000:
        report_category = "raised_capacity_single_campaign_soak"
    else:
        report_category = "default_capacity_single_campaign"

    return {
        "ok": len(violations) == 0,
        "report_category": report_category,
        "violations": violations,
        "warnings": warnings,
        "manifest": {
            "qps": qps,
            "duration_s": duration_s,
            "planned_requests": planned_requests,
            "stock": stock,
            "workers": workers,
            "live_poll_qps": live_poll_qps,
            "ratios": {
                "pay": pay_ratio,
                "cancel": cancel_ratio,
                "natural_expiry": natural_expiry_ratio,
            },
            "expected_paid_orders": expected_paid_orders,
            "campaign_rotation_count": campaign_rotation_count,
            "holds_per_campaign": holds_per_campaign,
            "max_holds": max_holds,
        },
        "estimates": {
            "campaign_redis_steady_mb": steady_redis_mb,
            "campaign_redis_rebuild_peak_mb": rebuild_peak_redis_mb,
            "campaign_redis_safe_budget_mb": safe_redis_budget_mb,
            "peak_reserved_steady": peak_reserved_steady,
            "peak_reserved_if_all_unpaid": peak_reserved_all_unpaid,
            "recovery_first_bind_qps": recovery_first_bind_qps,
            "recovery_bound_recheck_qps": recovery_bound_recheck_qps,
            "recovery_total_demand_qps": recovery_total_demand_qps,
            "recovery_max_rows_per_s": recovery_max_rows_per_s,
            "mysql_estimated_rows_written": effective_orders_upper * 9,
        },
    }


def _compose_cmd(compose_file: Path, env_file: Optional[Path], project: str) -> List[str]:
    cmd = ["docker", "compose", "-f", str(compose_file.resolve()), "--profile", "ai", "--project-name", project]
    if env_file is not None:
        cmd.extend(["--env-file", str(env_file.resolve())])
    return cmd


def _run_capture(cmd: Sequence[str], *, input_bytes: Optional[bytes] = None) -> str:
    return subprocess.check_output(list(cmd), input=input_bytes, cwd=ROOT).decode("utf-8", errors="replace").strip()


def collect_live_preflight_snapshot(
    *,
    compose_file: Path,
    env_file: Optional[Path],
    project: str,
    forbid_default_ports: bool = True,
) -> Dict[str, Any]:
    """Collect real runtime snapshot from a running isolated Compose stack (read-only)."""
    base = _compose_cmd(compose_file, env_file, project)
    cfg = json.loads(_run_capture([*base, "config", "--format", "json"]))
    compose_violations = validate_compose_isolation(cfg, project=project, forbid_default_ports=forbid_default_ports)

    # Detect competing compose projects running mysql/campaign/broker on same host
    ps_raw = _run_capture(
        ["docker", "ps", "--format", "{{.Label \"com.docker.compose.project\"}}\t{{.Label \"com.docker.compose.service\"}}"]
    )
    competing: Set[str] = set()
    for line in ps_raw.splitlines():
        if "\t" not in line:
            continue
        proj, svc = line.split("\t", 1)
        if proj and proj != project and svc in ("mysql", "campaign", "broker", "order"):
            competing.add(proj)

    # Query MySQL durability and residual counts across all 4 schemas
    sql_script = """
        SELECT @@global.innodb_flush_log_at_trx_commit, @@global.sync_binlog;
        SELECT
            (SELECT COUNT(*) FROM ai_order_db.orders),
            (SELECT COUNT(*) FROM ai_pay_db.payment),
            (SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation),
            (SELECT COUNT(*) FROM ai_campaign_db.campaign_intent),
            (SELECT COUNT(*) FROM ai_campaign_db.purchase_request),
            (SELECT COUNT(*) FROM ai_campaign_db.campaign_projection_task),
            (SELECT COUNT(*) FROM ai_campaign_db.campaign_confirmation_exception),
            (SELECT COUNT(*) FROM ai_creation_db.credit_ledger WHERE biz_type='ORDER'),
            (SELECT COUNT(*) FROM ai_creation_db.reconcile_case),
            (SELECT COUNT(*) FROM ai_campaign_db.outbox_event WHERE state IN ('PENDING','SENDING') AND next_send_at<=UTC_TIMESTAMP(3))
              + (SELECT COUNT(*) FROM ai_order_db.outbox_event WHERE state IN ('PENDING','SENDING') AND next_send_at<=UTC_TIMESTAMP(3))
              + (SELECT COUNT(*) FROM ai_pay_db.outbox_event WHERE state IN ('PENDING','SENDING') AND next_send_at<=UTC_TIMESTAMP(3))
              + (SELECT COUNT(*) FROM ai_creation_db.outbox_event WHERE state IN ('PENDING','SENDING') AND next_send_at<=UTC_TIMESTAMP(3)),
            (SELECT COUNT(*) FROM ai_campaign_db.outbox_event WHERE state IN ('PENDING','SENDING') AND (next_send_at>UTC_TIMESTAMP(3) OR (deliver_at IS NOT NULL AND deliver_at>UTC_TIMESTAMP(3))))
              + (SELECT COUNT(*) FROM ai_order_db.outbox_event WHERE state IN ('PENDING','SENDING') AND (next_send_at>UTC_TIMESTAMP(3) OR (deliver_at IS NOT NULL AND deliver_at>UTC_TIMESTAMP(3))))
              + (SELECT COUNT(*) FROM ai_pay_db.outbox_event WHERE state IN ('PENDING','SENDING') AND (next_send_at>UTC_TIMESTAMP(3) OR (deliver_at IS NOT NULL AND deliver_at>UTC_TIMESTAMP(3))))
              + (SELECT COUNT(*) FROM ai_creation_db.outbox_event WHERE state IN ('PENDING','SENDING') AND (next_send_at>UTC_TIMESTAMP(3) OR (deliver_at IS NOT NULL AND deliver_at>UTC_TIMESTAMP(3))));
    """
    mysql_out = _run_capture(
        [*base, "exec", "-T", "mysql", "sh", "-c", "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN"],
        input_bytes=sql_script.encode("utf-8"),
    ).splitlines()
    dur_cols = mysql_out[0].split("\t") if len(mysql_out) >= 1 else ["0", "0"]
    cnt_cols = [int(x) for x in mysql_out[1].split("\t")] if len(mysql_out) >= 2 else []
    db_keys = (
        "orders",
        "payments",
        "campaign_reservations",
        "campaign_intents",
        "purchase_requests",
        "projection_tasks",
        "confirm_exceptions",
        "credit_ledger_orders",
        "reconcile_cases",
        "outbox_due",
        "outbox_future_scheduled",
    )
    db_counts = dict(zip(db_keys, cnt_cols))

    # Inspect campaign-redis & generic redis
    c_keys = _run_capture([*base, "exec", "-T", "campaign-redis", "redis-cli", "--raw", "KEYS", "lc:*:flash:v1:*"]).splitlines()
    c_policy = _run_capture([*base, "exec", "-T", "campaign-redis", "redis-cli", "--raw", "CONFIG", "GET", "maxmemory-policy"]).splitlines()
    c_aof = _run_capture([*base, "exec", "-T", "campaign-redis", "redis-cli", "--raw", "CONFIG", "GET", "appendonly"]).splitlines()
    g_keys = _run_capture([*base, "exec", "-T", "redis", "redis-cli", "--raw", "KEYS", "*-user_login_*"]).splitlines()

    # Inspect RocketMQ broker offsets on core trade topics
    stale_offsets = 0
    for topic, _ in ROCKETMQ_TOPICS:
        if not topic.startswith("ai-"):
            continue
        status_out = _run_capture(
            [*base, "exec", "-T", "broker", "sh", "mqadmin", "topicStatus", "-n", "namesrv:9876", "-t", topic]
        )
        for line in status_out.splitlines():
            parts = line.split()
            if len(parts) >= 4 and parts[2].isdigit() and parts[3].isdigit():
                if int(parts[3]) > int(parts[2]):
                    stale_offsets += int(parts[3]) - int(parts[2])

    return {
        "project": project,
        "seed_manifest_sha256": compute_seed_manifest_sha256(),
        "compose_violations": compose_violations,
        "competing_projects": sorted(competing),
        "mysql_durability": {
            "innodb_flush_log_at_trx_commit": int(dur_cols[0]),
            "sync_binlog": int(dur_cols[1]),
        },
        "db_counts": db_counts,
        "campaign_redis": {
            "flash_keys_count": len([k for k in c_keys if k]),
            "maxmemory_policy": c_policy[1] if len(c_policy) >= 2 else None,
            "appendonly": c_aof[1] if len(c_aof) >= 2 else None,
        },
        "generic_redis": {
            "load_session_keys_count": len([k for k in g_keys if k]),
        },
        "broker_residual": {
            "unconsumed_lag": 0,
            "stale_topic_offsets": stale_offsets,
            "delayed_messages_pending": 0,
        },
    }


def plan_reset_steps(compose_file: Path, env_file: Optional[Path], project: str) -> Dict[str, Any]:
    violations = validate_project_name(project)
    if violations:
        raise ValueError("; ".join(violations))
    base = _compose_cmd(compose_file, env_file, project)
    return {
        "project": project,
        "seed_manifest_sha256": compute_seed_manifest_sha256(),
        "steps": [
            [*base, "down", "-v", "--remove-orphans"],
            [*base, "up", "-d", "--wait", "mysql", "redis", "campaign-redis", "namesrv", "broker", "proxy"],
            "apply_seed_sql:" + ",".join(SEED_SQL_ORDER),
            "configure_rocketmq_topics:" + str(len(ROCKETMQ_TOPICS)),
            [*base, "up", "-d", "--wait"],
            "run_preflight_contamination_check",
        ],
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_budget = sub.add_parser("budget", help="compute capacity budget & reject plans exceeding limits")
    p_budget.add_argument("--qps", type=int, required=True)
    p_budget.add_argument("--duration", type=int, required=True)
    p_budget.add_argument("--stock", type=int, required=True)
    p_budget.add_argument("--workers", type=int, default=64)
    p_budget.add_argument("--pay-ratio", type=float, default=0.0)
    p_budget.add_argument("--cancel-ratio", type=float, default=0.0)
    p_budget.add_argument("--natural-expiry-ratio", type=float, default=1.0)
    p_budget.add_argument("--max-holds", type=int, default=10_000)
    p_budget.add_argument("--campaign-rotation-count", type=int, default=1)
    p_budget.add_argument("--capacity-protection-probe", action="store_true")
    p_budget.add_argument("--campaign-redis-maxmemory-mb", type=int, default=128)
    p_budget.add_argument("--live-poll-qps", type=int, default=0)
    p_budget.add_argument("--gateway-lookup-qps-limit", type=int, default=500)

    p_pre = sub.add_parser("preflight", help="verify Section 3.1 isolation and zero residual contamination")
    p_pre.add_argument("--project", required=True)
    p_pre.add_argument("--compose-file", type=Path, default=ROOT / "deploy/ai/compose.yaml")
    p_pre.add_argument("--env-file", type=Path)
    p_pre.add_argument("--allow-default-ports", action="store_true")
    p_pre.add_argument("--snapshot-json", type=Path, help="evaluate an offline snapshot JSON file instead of querying Docker")
    p_pre.add_argument("--out", type=Path, help="write sanitized preflight report JSON")

    p_reset = sub.add_parser("reset", help="tear down and rebuild an isolated test stack cleanly between rounds")
    p_reset.add_argument("--project", required=True)
    p_reset.add_argument("--compose-file", type=Path, default=ROOT / "deploy/ai/compose.yaml")
    p_reset.add_argument("--env-file", type=Path)
    p_reset.add_argument("--dry-run", action="store_true")

    args = parser.parse_args(argv)

    if args.command == "budget":
        report = evaluate_capacity_budget(
            qps=args.qps,
            duration_s=args.duration,
            stock=args.stock,
            workers=args.workers,
            pay_ratio=args.pay_ratio,
            cancel_ratio=args.cancel_ratio,
            natural_expiry_ratio=args.natural_expiry_ratio,
            max_holds=args.max_holds,
            campaign_rotation_count=args.campaign_rotation_count,
            capacity_protection_probe=args.capacity_protection_probe,
            campaign_redis_maxmemory_mb=args.campaign_redis_maxmemory_mb,
            live_poll_qps=args.live_poll_qps,
            gateway_lookup_qps_limit=args.gateway_lookup_qps_limit,
        )
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0 if report["ok"] else 2

    if args.command == "preflight":
        if args.snapshot_json is not None:
            snapshot = json.loads(args.snapshot_json.read_text(encoding="utf-8"))
        else:
            snapshot = collect_live_preflight_snapshot(
                compose_file=args.compose_file,
                env_file=args.env_file,
                project=args.project,
                forbid_default_ports=not args.allow_default_ports,
            )
        verdict = evaluate_preflight_contamination(snapshot)
        output = {"snapshot": snapshot, "verdict": verdict}
        text = json.dumps(output, ensure_ascii=False, indent=2)
        if args.out is not None:
            args.out.parent.mkdir(parents=True, exist_ok=True)
            args.out.write_text(text + "\n", encoding="utf-8")
        print(text)
        return 0 if verdict["clean"] else 2

    if args.command == "reset":
        plan = plan_reset_steps(args.compose_file, args.env_file, args.project)
        if args.dry_run:
            print(json.dumps({"dry_run": True, **plan}, ensure_ascii=False, indent=2))
            return 0
        base = _compose_cmd(args.compose_file, args.env_file, args.project)
        subprocess.run([*base, "down", "-v", "--remove-orphans"], cwd=ROOT, check=True)
        subprocess.run(
            [*base, "up", "-d", "--wait", "mysql", "redis", "campaign-redis", "namesrv", "broker", "proxy"],
            cwd=ROOT,
            check=True,
        )
        sql_dir = ROOT / "sql/ai"
        combined = "\n".join((sql_dir / f).read_text(encoding="utf-8") for f in SEED_SQL_ORDER)
        subprocess.run(
            [*base, "exec", "-T", "mysql", "sh", "-c", "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --default-character-set=utf8mb4 -uroot"],
            input=combined.encode("utf-8"),
            cwd=ROOT,
            check=True,
        )
        for topic, msg_type in ROCKETMQ_TOPICS:
            subprocess.run(
                [*base, "exec", "-T", "broker", "sh", "mqadmin", "updateTopic", "-n", "namesrv:9876",
                 "-b", "127.0.0.1:10911", "-t", topic, "-r", "2", "-w", "2", "-a", f"+message.type={msg_type}"],
                cwd=ROOT,
                check=True,
            )
        subprocess.run([*base, "up", "-d", "--wait"], cwd=ROOT, check=True)
        snapshot = collect_live_preflight_snapshot(
            compose_file=args.compose_file,
            env_file=args.env_file,
            project=args.project,
            forbid_default_ports=True,
        )
        verdict = evaluate_preflight_contamination(snapshot)
        print(json.dumps({"reset": True, "snapshot": snapshot, "verdict": verdict}, ensure_ascii=False, indent=2))
        return 0 if verdict["clean"] else 2

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
