#!/usr/bin/env python3
"""V9.2 Stage F12 + Pre-H Hardened Isolated Load-Test Stack Reset, Section 3.1 Pre-Flight
Contamination Checker, Variant-Aligned SQL Seeder, and Capacity / Load-Manifest Budgeter.

Safety guarantees:
- NEVER runs `docker compose down -v` until `docker compose config --format json` has been rendered and
  verified for isolated project name, isolated volumes (every mounted volume), non-default ports,
  dual-Redis separation, gateway presence, variant SQL directory alignment, and DB account secrets.
- Supports repeatable `--compose-file` (Profile L & Profile P overlays) and `--profiles` (default `auth,ai`).
- Supports `--variant benchmark-a | control-b-only | candidate-b` with exact per-variant SQL migrations
  (`01..38`, `01..39`, `01..41` + `local-offers.sql`) and schema verification.
- NEVER treats missing/unverified Broker, MySQL, or Redis evidence as 0/clean.

Usage:
  python -B scripts/ai/Prepare-LoadTestStack.py budget --qps 150 --duration 1800 --stock 270000 --pay-ratio 0.6 --cancel-ratio 0.2 --natural-expiry-ratio 0.2
  python -B scripts/ai/Prepare-LoadTestStack.py preflight --project v92-h01-a1 --variant benchmark-a --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file /path/to/isolated.env
  python -B scripts/ai/Prepare-LoadTestStack.py reset --project v92-h01-b1 --variant candidate-b --compose-file deploy/ai/compose.yaml --compose-file deploy/ai/compose.isolated.yaml --env-file /path/to/isolated.env --dry-run
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple


ROOT = Path(__file__).resolve().parents[2]

FORBIDDEN_PROJECTS: Set[str] = {
    "",
    "lingcanvas-ai-v0",
    "lingcanvas-production",
    "lingcanvas-ai-release",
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

# Core volumes always mounted by --profile auth --profile ai; canal-cursor is checked whenever canal is enabled.
CORE_ISOLATED_VOLUMES: Set[str] = {
    "mysql-data",
    "broker-data",
    "campaign-redis-data",
    "object-data",
    "wan-receipts",
}

# Full volume set including optional cdc profile (kept for callers/tests inspecting full compose volume map).
REQUIRED_ISOLATED_VOLUMES: Set[str] = CORE_ISOLATED_VOLUMES | {"canal-cursor"}

DEFAULT_LOCAL_PORTS: Set[int] = {
    80,     # production web http
    443,    # production web https
    13316,  # mysql
    16389,  # generic redis
    18081,  # rocketmq proxy
    18025,  # mailpit
    19000,  # minio api
    19001,  # minio console
    16085,  # gateway
    16101,  # campaign
    16102,  # order
    16103,  # pay
    16104,  # creation
}

CORE_INFRA_SERVICES: Sequence[str] = (
    "mysql",
    "redis",
    "campaign-redis",
    "namesrv",
    "broker",
    "proxy",
    "object-store",
    "mailpit",
)

CORE_AI_SERVICES: Sequence[str] = ("campaign", "order", "pay", "creation")

DB_SERVICE_ACCOUNTS: Sequence[Tuple[str, str, str]] = (
    ("auth", "ai_local_auth", "AI_AUTH_PASSWORD"),
    ("campaign", "ai_campaign_db", "AI_CAMPAIGN_PASSWORD"),
    ("order", "ai_order_db", "AI_ORDER_PASSWORD"),
    ("pay", "ai_pay_db", "AI_PAY_PASSWORD"),
    ("creation", "ai_creation_db", "AI_CREATION_PASSWORD"),
)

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

ROCKETMQ_SUBSCRIPTIONS = {
    "campaign-confirm": "ai-campaign-confirm", "campaign-sold": "ai-order-paid",
    "campaign-release": "ai-order-closed", "order-create": "ai-order-create",
    "order-terminate": "ai-order-terminate", "order-expire": "ai-order-expire",
    "order-payment": "ai-payment-confirmed", "order-close": "ai-payment-closed",
    "order-fulfillment": "ai-credit-granted", "pay-close": "ai-payment-close-requested",
    "creation-grant": "ai-order-paid", "task-dispatch": "ai-task-ready",
}
ROCKETMQ_CONSUMER_GROUPS = tuple(ROCKETMQ_SUBSCRIPTIONS)

_SEED_SQL_01_TO_38: Tuple[str, ...] = (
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
)

VARIANT_SQL_ORDER: Dict[str, Tuple[str, ...]] = {
    "benchmark-a": _SEED_SQL_01_TO_38 + ("local-offers.sql",),
    "control-b-only": _SEED_SQL_01_TO_38 + (
        "39-campaign-confirm-quarantine.sql",
        "local-offers.sql",
    ),
    "candidate-b": _SEED_SQL_01_TO_38 + (
        "39-campaign-confirm-quarantine.sql",
        "40-reservation-recovery-kind-index.sql",
        "41-campaign-confirm-replay-lifecycle.sql",
        "local-offers.sql",
    ),
}

VARIANT_FORBIDDEN_SQL: Dict[str, Tuple[str, ...]] = {
    "benchmark-a": (
        "39-campaign-confirm-quarantine.sql",
        "40-reservation-recovery-kind-index.sql",
        "41-campaign-confirm-replay-lifecycle.sql",
    ),
    "control-b-only": (
        "40-reservation-recovery-kind-index.sql",
        "41-campaign-confirm-replay-lifecycle.sql",
    ),
    "candidate-b": (),
}

# Default alias pointing to Candidate B full order
SEED_SQL_ORDER: Sequence[str] = VARIANT_SQL_ORDER["candidate-b"]
FROZEN_SEEDS = {
    "benchmark-a": "331672b3ca92b89d3b315ac47591a014b4292582a4c3f74cb5f77f6e9345c52c",
    "control-b-only": "58753d1d39359bccea95d1e734dcd5152b387c0b1861a8c5dbf196dc027aa6e2",
    "candidate-b": "43c82fb97918c79bbb4903f56509afd91e226306b82923a0ad82d74693d26519",
}

BASE_DB_COUNT_KEYS: Tuple[str, ...] = (
    "orders",
    "payments",
    "campaign_reservations",
    "campaign_intents",
    "purchase_requests",
    "projection_tasks",
    "credit_ledger_orders",
    "reconcile_cases",
    "outbox_due",
    "outbox_future_scheduled",
)


def required_db_count_keys(variant: str) -> Tuple[str, ...]:
    if variant not in VARIANT_SQL_ORDER:
        raise ValueError(f"Unsupported variant '{variant}'")
    if variant == "benchmark-a":
        return BASE_DB_COUNT_KEYS
    return BASE_DB_COUNT_KEYS[:6] + ("confirm_exceptions",) + BASE_DB_COUNT_KEYS[6:]


def validate_sql_dir_for_variant(
    sql_dir: Path,
    variant: str,
    *,
    strict_no_higher_migrations: bool = False,
) -> List[str]:
    if variant not in VARIANT_SQL_ORDER:
        return [f"UNSUPPORTED_VARIANT:{variant}"]
    violations: List[str] = []
    if not sql_dir.is_dir():
        return [f"SQL_DIR_MISSING:{sql_dir}"]
    for name in VARIANT_SQL_ORDER[variant]:
        if not (sql_dir / name).is_file():
            violations.append(f"MISSING_VARIANT_SQL:{variant}:{name}")
    if strict_no_higher_migrations:
        for entry in sql_dir.iterdir():
            if entry.name not in VARIANT_SQL_ORDER[variant] and entry.name.endswith((".sql", ".sql.gz", ".sql.xz", ".sql.zst", ".sh")):
                violations.append(f"UNEXPECTED_INIT_SCRIPT:{entry.name}")
        for name in VARIANT_FORBIDDEN_SQL[variant]:
            if (sql_dir / name).is_file():
                violations.append(
                    f"FORBIDDEN_HIGHER_VARIANT_SQL:{variant}:{name} present in mounted {sql_dir}"
                )
    return violations


def compute_seed_manifest_sha256(
    sql_dir: Path = ROOT / "sql/ai",
    files: Optional[Sequence[str]] = None,
    *,
    variant: str = "candidate-b",
) -> str:
    target_files = VARIANT_SQL_ORDER[variant] if files is None else files
    missing = [name for name in target_files if not (sql_dir / name).is_file()]
    if missing:
        raise FileNotFoundError(
            f"Cannot compute seed manifest for variant '{variant}' in {sql_dir}: missing {missing[:5]}"
        )
    h = hashlib.sha256()
    for name in target_files:
        p = sql_dir / name
        h.update(name.encode("utf-8"))
        h.update(b"\0")
        h.update(p.read_bytes().replace(b"\r\n", b"\n"))
        h.update(b"\0")
    return h.hexdigest()


def parse_env_file(env_file: Optional[Path]) -> Dict[str, str]:
    values: Dict[str, str] = {}
    if env_file is None or not env_file.is_file():
        return values
    for raw_line in env_file.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        k = k.strip()
        v = v.strip().strip('"').strip("'")
        values[k] = v
    return values


def validate_db_account_secrets(env_map: Dict[str, str]) -> List[str]:
    violations: List[str] = []
    for svc, _db, key in DB_SERVICE_ACCOUNTS:
        pw = env_map.get(key, "")
        if not re.fullmatch(r"[0-9a-fA-F]{64}", pw):
            violations.append(f"MISSING_OR_PLACEHOLDER_DB_PASSWORD:{key} (required for ai_{svc})")
    return violations


def validate_project_name(project: Optional[str]) -> List[str]:
    violations: List[str] = []
    if not project or not project.strip():
        violations.append("PROJECT_NAME_MISSING: isolated test runs require an explicit --project name")
        return violations
    norm = project.strip().lower()
    if norm in FORBIDDEN_PROJECTS or norm.startswith("lingcanvas-production") or norm.startswith("lingcanvas-ai-v0"):
        violations.append(f"FORBIDDEN_PROJECT_NAME: refusing to operate on shared/production project '{project}'")
    return violations


def _extract_mounted_named_volumes(services: Dict[str, Any]) -> Set[str]:
    mounted: Set[str] = set()
    for svc in services.values():
        if not isinstance(svc, dict):
            continue
        for vol in (svc.get("volumes") or []):
            if isinstance(vol, dict):
                if vol.get("type") == "volume" and vol.get("source"):
                    mounted.add(str(vol["source"]))
            elif isinstance(vol, str) and ":" in vol:
                src = vol.split(":", 1)[0]
                if src and not src.startswith((".", "/", "\\")) and not re.match(r"^[A-Za-z]:[\\/]", src):
                    mounted.add(src)
    return mounted


def _extract_mysql_initdb_host_dir(services: Dict[str, Any]) -> Optional[Path]:
    mysql_svc = services.get("mysql") or {}
    for vol in (mysql_svc.get("volumes") or []):
        if isinstance(vol, dict):
            if vol.get("target") == "/docker-entrypoint-initdb.d" and vol.get("source"):
                return Path(str(vol["source"]))
        elif isinstance(vol, str) and ":/docker-entrypoint-initdb.d" in vol:
            src = vol.split(":/docker-entrypoint-initdb.d", 1)[0]
            if src:
                return Path(src)
    return None


def validate_compose_isolation(
    compose_cfg: Dict[str, Any],
    *,
    project: str,
    variant: str = "candidate-b",
    forbid_default_ports: bool = True,
    require_gateway: bool = True,
    check_mounted_sql_dir: bool = False,
) -> List[str]:
    """Validate rendered `docker compose config --format json` for mount, volume, port, service, and dual-Redis isolation."""
    violations = validate_project_name(project)
    services = compose_cfg.get("services") or {}
    volumes = compose_cfg.get("volumes") or {}
    if compose_cfg.get("name", project) != project:
        violations.append("COMPOSE_PROJECT_MISMATCH")

    # Check required services are enabled (e.g. --profile auth --profile ai includes gateway + 4 AI services)
    if require_gateway and "gateway" not in services:
        violations.append("MISSING_GATEWAY_SERVICE: include --profiles auth,ai")
    for svc_name in CORE_AI_SERVICES:
        if svc_name not in services:
            violations.append(f"MISSING_AI_SERVICE:{svc_name}")

    # Check ALL named volumes mounted by enabled services + core isolated volumes
    mounted_named = _extract_mounted_named_volumes(services)
    volumes_to_check = set(CORE_ISOLATED_VOLUMES) | mounted_named | set(volumes)
    if "canal" in services:
        volumes_to_check.add("canal-cursor")

    for vol_key in sorted(volumes_to_check):
        vol_def = volumes.get(vol_key)
        if not isinstance(vol_def, dict):
            violations.append(f"MISSING_VOLUME_DEFINITION:{vol_key}")
            continue
        effective_name = str(vol_def.get("name") or "")
        if not effective_name:
            violations.append(
                f"IMPLICIT_VOLUME_NAME:{vol_key} has no explicit isolated volume name"
            )
            continue
        for forbidden_prefix in FORBIDDEN_VOLUME_PREFIXES:
            if effective_name.startswith(forbidden_prefix):
                violations.append(
                    f"SHARED_VOLUME_MOUNT:{vol_key} resolves to forbidden volume '{effective_name}'"
                )
        if vol_def.get("external") or vol_def.get("driver_opts"):
            violations.append(f"NONLOCAL_VOLUME:{vol_key}")
        if effective_name != f"{project}_{vol_key}":
            violations.append(
                f"VOLUME_PREFIX_MISMATCH:{vol_key} expected '{project}_{vol_key}' got '{effective_name}'"
            )

    # Dual Redis physical separation check
    campaign_svc = services.get("campaign") or {}
    campaign_env = campaign_svc.get("environment") or {}
    if isinstance(campaign_env, dict):
        if campaign_env.get("SPRING_DATA_REDIS_HOST") != "campaign-redis":
            violations.append(
                f"REDIS_SEPARATION_BROKEN: campaign SPRING_DATA_REDIS_HOST={campaign_env.get('SPRING_DATA_REDIS_HOST')!r}"
            )
        if campaign_env.get("AI_CATALOG_REDIS_HOST") != "redis":
            violations.append(
                f"CATALOG_REDIS_MISMATCH: campaign AI_CATALOG_REDIS_HOST={campaign_env.get('AI_CATALOG_REDIS_HOST')!r}"
            )

    # Optional mounted /docker-entrypoint-initdb.d alignment check against target variant
    if check_mounted_sql_dir:
        initdb_dir = _extract_mysql_initdb_host_dir(services)
        if initdb_dir is None:
            violations.append("MYSQL_INIT_MOUNT_MISSING")
        else:
            violations.extend(
                validate_sql_dir_for_variant(initdb_dir, variant, strict_no_higher_migrations=True)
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


def evaluate_preflight_contamination(
    snapshot: Dict[str, Any],
    *,
    variant: Optional[str] = None,
) -> Dict[str, Any]:
    """Evaluate all Section 3.1 pre-flight contamination checks. NEVER treats missing/unknown fields as 0/clean."""
    effective_variant = variant or snapshot.get("variant") or "candidate-b"
    violations: List[str] = []

    for v in snapshot.get("compose_violations") or []:
        violations.append(v)
    for v in snapshot.get("schema_violations") or []:
        violations.append(v)

    competing = snapshot.get("competing_projects")
    if competing is None:
        violations.append("COMPETING_STACKS_UNVERIFIED")
    elif competing:
        violations.append(f"COMPETING_STACKS_RUNNING:{','.join(sorted(map(str, competing)))}")

    durability = snapshot.get("mysql_durability")
    if not isinstance(durability, dict) or durability.get("innodb_flush_log_at_trx_commit") is None:
        violations.append("STRICT_DURABILITY_UNVERIFIED:innodb_flush_log_at_trx_commit_missing")
    elif durability.get("innodb_flush_log_at_trx_commit") != 1:
        violations.append(
            f"STRICT_DURABILITY_VIOLATED:innodb_flush_log_at_trx_commit={durability.get('innodb_flush_log_at_trx_commit')}"
        )

    db_counts = snapshot.get("db_counts") or {}
    for key in required_db_count_keys(effective_variant):
        val = db_counts.get(key)
        if val is None:
            violations.append(f"DB_METRIC_MISSING:{key}")
        elif int(val) > 0:
            violations.append(f"DB_RESIDUAL_DATA:{key}={val}")

    broker = snapshot.get("broker_residual")
    if not isinstance(broker, dict):
        violations.append("BROKER_EVIDENCE_MISSING")
    else:
        lag = broker.get("unconsumed_lag")
        if lag is None:
            violations.append("BROKER_LAG_UNVERIFIED:unconsumed_lag_missing")
        elif int(lag) > 0:
            violations.append(f"BROKER_RESIDUAL_LAG:unconsumed_lag={lag}")

        offsets = broker.get("stale_topic_offsets")
        if offsets is None:
            violations.append("BROKER_OFFSETS_UNVERIFIED:stale_topic_offsets_missing")
        elif int(offsets) > 0:
            violations.append(f"BROKER_STALE_OFFSETS:stale_topic_offsets={offsets}")

        delayed = broker.get("delayed_messages_pending")
        if delayed is None:
            violations.append("BROKER_DELAYED_UNVERIFIED:delayed_messages_pending_missing")
        elif int(delayed) > 0:
            violations.append(f"BROKER_DELAYED_RESIDUAL:delayed_messages_pending={delayed}")

        flush_type = broker.get("flush_disk_type")
        if not flush_type:
            violations.append("BROKER_DURABILITY_UNVERIFIED:flushDiskType_missing")
        elif flush_type != "SYNC_FLUSH":
            violations.append(f"BROKER_DURABILITY_VIOLATED:flushDiskType={flush_type}")

    c_redis = snapshot.get("campaign_redis")
    if not isinstance(c_redis, dict):
        violations.append("CAMPAIGN_REDIS_EVIDENCE_MISSING")
    else:
        flash_cnt = c_redis.get("flash_keys_count")
        if flash_cnt is None:
            violations.append("CAMPAIGN_REDIS_KEYS_UNVERIFIED")
        elif int(flash_cnt) > 0:
            violations.append(f"CAMPAIGN_REDIS_RESIDUAL:flash_keys_count={flash_cnt}")

        policy = c_redis.get("maxmemory_policy")
        if not policy:
            violations.append("CAMPAIGN_REDIS_POLICY_UNVERIFIED")
        elif policy != "noeviction":
            violations.append(f"CAMPAIGN_REDIS_POLICY_INVALID:{policy}")

        aof = c_redis.get("appendonly")
        if not aof:
            violations.append("CAMPAIGN_REDIS_AOF_UNVERIFIED")
        elif aof != "yes":
            violations.append(f"CAMPAIGN_REDIS_AOF_DISABLED:{aof}")

    g_redis = snapshot.get("generic_redis")
    if not isinstance(g_redis, dict):
        violations.append("GENERIC_REDIS_EVIDENCE_MISSING")
    else:
        sess_cnt = g_redis.get("load_session_keys_count")
        if sess_cnt is None:
            violations.append("GENERIC_REDIS_KEYS_UNVERIFIED")
        elif int(sess_cnt) > 0:
            violations.append(f"GENERIC_REDIS_RESIDUAL:load_session_keys_count={sess_cnt}")

    return {
        "clean": len(violations) == 0,
        "variant": effective_variant,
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

    if holds_per_campaign > max_holds and not capacity_protection_probe:
        violations.append(
            f"EXCEEDS_MAX_HOLDS_PER_CAMPAIGN:per_campaign={holds_per_campaign}>max_holds={max_holds} "
            "(either set --capacity-protection-probe for dedicated default-limit test, raise --max-holds to match AI_CAMPAIGN_MAX_HOLDS, "
            "or set --campaign-rotation-count and report rotated soak separately from single-campaign soak)"
        )

    bytes_per_hold = 450
    steady_redis_mb = round(16.0 + (effective_orders_upper * bytes_per_hold) / (1024 * 1024), 2)
    rebuild_peak_redis_mb = round(16.0 + (effective_orders_upper * bytes_per_hold * 2) / (1024 * 1024), 2)
    safe_redis_budget_mb = round(campaign_redis_maxmemory_mb * 0.85, 2)
    if rebuild_peak_redis_mb > safe_redis_budget_mb and not capacity_protection_probe:
        violations.append(
            f"CAMPAIGN_REDIS_REBUILD_MEMORY_EXCEEDED:rebuild_peak_mb={rebuild_peak_redis_mb}>safe_budget_mb={safe_redis_budget_mb} "
            f"(maxmemory={campaign_redis_maxmemory_mb}MiB)"
        )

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


def _normalize_compose_files(compose_files: Optional[Sequence[Path]]) -> List[Path]:
    if not compose_files:
        return [ROOT / "deploy/ai/compose.yaml", ROOT / "deploy/ai/compose.isolated.yaml"]
    return [Path(p).resolve() for p in compose_files]


def _normalize_profiles(profiles: Optional[Sequence[str]]) -> List[str]:
    if not profiles:
        return ["auth", "ai"]
    out: List[str] = []
    for item in profiles:
        for part in str(item).split(","):
            p = part.strip()
            if p and p not in out:
                out.append(p)
    return out or ["auth", "ai"]


def _compose_cmd(
    compose_files: Sequence[Path],
    env_file: Optional[Path],
    project: str,
    *,
    profiles: Sequence[str] = ("auth", "ai"),
) -> List[str]:
    cmd = ["docker", "compose"]
    for cf in _normalize_compose_files(compose_files):
        cmd.extend(["-f", str(cf)])
    for prof in _normalize_profiles(profiles):
        cmd.extend(["--profile", prof])
    cmd.extend(["--project-name", project])
    if env_file is not None:
        cmd.extend(["--env-file", str(env_file.resolve())])
    return cmd


def _run_capture(cmd: Sequence[str], *, input_bytes: Optional[bytes] = None) -> str:
    return subprocess.check_output(list(cmd), input=input_bytes, cwd=ROOT).decode("utf-8", errors="replace").strip()


def render_and_validate_compose(
    *,
    compose_files: Sequence[Path],
    env_file: Optional[Path],
    project: str,
    variant: str = "candidate-b",
    profiles: Sequence[str] = ("auth", "ai"),
    forbid_default_ports: bool = True,
    check_mounted_sql_dir: bool = True,
) -> Tuple[Optional[Dict[str, Any]], List[str]]:
    """Render `docker compose config --format json` and validate complete isolation BEFORE any destructive action."""
    base = _compose_cmd(compose_files, env_file, project, profiles=profiles)
    try:
        raw = _run_capture([*base, "config", "--format", "json"])
        cfg = json.loads(raw)
    except Exception as exc:
        return None, [f"COMPOSE_CONFIG_RENDER_FAILED:{exc}"]

    violations = validate_compose_isolation(
        cfg,
        project=project,
        variant=variant,
        forbid_default_ports=forbid_default_ports,
        require_gateway=True,
        check_mounted_sql_dir=check_mounted_sql_dir,
    )
    return cfg, violations


def validate_reset_preconditions(
    *,
    compose_files: Sequence[Path],
    env_file: Optional[Path],
    project: str,
    variant: str,
    sql_dir: Path,
    profiles: Sequence[str] = ("auth", "ai"),
    forbid_default_ports: bool = True,
    rendered_cfg: Optional[Dict[str, Any]] = None,
    require_env_secrets: bool = True,
) -> Tuple[Optional[Dict[str, Any]], List[str]]:
    """Mandatory safety gate executed BEFORE any `docker compose down -v` or container teardown."""
    violations: List[str] = []
    violations.extend(validate_project_name(project))
    violations.extend(validate_sql_dir_for_variant(sql_dir, variant, strict_no_higher_migrations=True))
    if not violations and compute_seed_manifest_sha256(sql_dir, variant=variant) != FROZEN_SEEDS[variant]:
        violations.append(f"SQL_MANIFEST_MISMATCH:{variant}")

    if require_env_secrets:
        if env_file is None or not env_file.is_file():
            violations.append("ENV_FILE_MISSING: isolated reset requires --env-file containing DB account passwords")
        else:
            violations.extend(validate_db_account_secrets(parse_env_file(env_file)))

    cfg = rendered_cfg
    if cfg is None:
        cfg, compose_violations = render_and_validate_compose(
            compose_files=compose_files,
            env_file=env_file,
            project=project,
            variant=variant,
            profiles=profiles,
            forbid_default_ports=forbid_default_ports,
            check_mounted_sql_dir=True,
        )
        violations.extend(compose_violations)
    else:
        violations.extend(
            validate_compose_isolation(
                cfg,
                project=project,
                variant=variant,
                forbid_default_ports=forbid_default_ports,
                require_gateway=True,
                check_mounted_sql_dir=False,
            )
        )

    if cfg and require_env_secrets:
        services = cfg["services"]
        mounted = _extract_mysql_initdb_host_dir(services)
        if mounted is None or mounted.resolve() != sql_dir.resolve():
            violations.append("SQL_SOURCE_MISMATCH")
        env_map = parse_env_file(env_file)
        for key in ("AI_DB_PASSWORD", "AI_INTERNAL_KEY", "AI_OBJECT_SECRET_KEY"):
            if not re.fullmatch(r"[0-9a-fA-F]{64}", env_map.get(key, "")):
                violations.append(f"MISSING_OR_PLACEHOLDER_SECRET:{key}")
        if services.get("pay", {}).get("environment", {}).get("AI_MOCK_PAYMENT") != "true":
            violations.append("ISOLATED_MOCK_PAYMENT_REQUIRED")
        if env_map.get("COMPOSE_PROJECT_NAME") != project or cfg.get("name") != project:
            violations.append("PROJECT_ENV_MISMATCH")
        for service, _, key in DB_SERVICE_ACCOUNTS:
            targets = ("base-data", "user") if service == "auth" else (service,)
            var = "SPRING_DATASOURCE_PASSWORD" if service == "auth" else "AI_SERVICE_PASSWORD"
            for target in targets:
                if (services.get(target) or {}).get("environment", {}).get(var) != env_map.get(key):
                    violations.append(f"DB_ENV_MISMATCH:{target}")
        if "web" in services:
            for key in ("LC_TLS_CERT_FILE", "LC_TLS_KEY_FILE", "LC_WEB_CHANNEL_KEY_FILE"):
                if not Path(env_map.get(key, "")).is_file():
                    violations.append(f"RELEASE_QA_FILE_MISSING:{key}")
        else:
            for name in (*CORE_AI_SERVICES, "base-data", "user", "gateway"):
                module = f"lingcanvas-{'ai-' if name in CORE_AI_SERVICES else ''}{name}-service"
                group = "lingcanvas-ai" if name in CORE_AI_SERVICES else "lingcanvas-server"
                jar = sql_dir.resolve().parents[1] / group / module / "target" / f"{module}-0.0.1-SNAPSHOT.jar"
                mounts = (services.get(name) or {}).get("volumes", [])
                if not jar.is_file() or not any(v.get("target") == "/app.jar" and v.get("read_only")
                        and Path(v.get("source", "")).resolve() == jar for v in mounts):
                    violations.append(f"JAR_MOUNT_MISMATCH:{name}")
    return cfg, violations


def _verify_volume_owners(project: str, volume_names: Sequence[str]) -> None:
    existing = set(_run_capture(["docker", "volume", "ls", "--format", "{{.Name}}"]).splitlines())
    for name in existing.intersection(volume_names):
        labels = json.loads(_run_capture(["docker", "volume", "inspect", "--format", "{{json .Labels}}", name])) or {}
        if (labels.get("com.docker.compose.project") != project
                or labels.get("com.docker.compose.volume") != name[len(project) + 1:]):
            raise ValueError(f"UNVERIFIED_VOLUME_OWNER:{name}")


def _topic_offset_total(output: str) -> int:
    queues = {}
    for line in output.splitlines():
        parts = line.split()
        if not parts or parts[0] != "ai-v0":
            continue
        queue, minimum, maximum = map(int, parts[1:4])
        if queue in queues or not 0 <= minimum <= maximum:
            raise ValueError("Invalid topic offsets")
        queues[queue] = maximum
    if set(queues) != {0, 1}:
        raise ValueError("Incomplete topicStatus for two-queue QA topic")
    return sum(queues.values())


def _inspect_broker_live(base: Sequence[str]) -> Dict[str, Any]:
    """Read real Broker flushDiskType, topic offsets, delayed topic offsets, and consumer lag. Never fabricates 0."""
    flush_disk_type: Optional[str] = None
    try:
        conf_out = _run_capture([*base, "exec", "-T", "broker", "sh", "mqadmin", "getBrokerConfig",
                                 "-n", "namesrv:9876", "-b", "127.0.0.1:10911"])
        match = re.search(r"(?m)^\s*flushDiskType\s*(?:=|:|\s)\s*(\w+)\s*$", conf_out)
        flush_disk_type = match.group(1) if match else None
    except Exception:
        flush_disk_type = None

    stale_offsets: Optional[int] = 0
    delayed_offsets = 0
    try:
        for topic, msg_type in ROCKETMQ_TOPICS:
            status_out = _run_capture(
                [*base, "exec", "-T", "broker", "sh", "mqadmin", "topicStatus", "-n", "namesrv:9876", "-t", topic]
            )
            topic_msgs = _topic_offset_total(status_out)
            stale_offsets += topic_msgs
            if msg_type == "DELAY":
                delayed_offsets += topic_msgs
    except Exception:
        stale_offsets = None
        delayed_offsets = None

    # Future deliveries may still be in the timer wheel, invisible to topicStatus.
    try:
        status = _run_capture([*base, "exec", "-T", "broker", "sh", "mqadmin", "brokerStatus",
                               "-n", "namesrv:9876", "-b", "127.0.0.1:10911"])
        timer = dict(re.findall(r"(?m)^\s*(timerCongestNum|timerOffsetBehind)\s*:\s*(\d+)\s*$", status))
        delayed_pending = int(timer["timerCongestNum"]) + int(timer["timerOffsetBehind"])
    except (OSError, subprocess.SubprocessError, KeyError, ValueError):
        delayed_pending = None

    unconsumed_lag: Optional[int] = 0
    groups_checked = 0
    try:
        for group in ROCKETMQ_CONSUMER_GROUPS:
            output = _run_capture(
                [*base, "exec", "-T", "broker", "sh", "mqadmin", "consumerProgress", "-n", "namesrv:9876",
                 "-g", group, "-t", ROCKETMQ_SUBSCRIPTIONS[group]],
            )
            totals = re.findall(r"(?im)^\s*Consume Diff Total:\s*(\d+)\s*$", output)
            inflight = re.findall(r"(?im)^\s*Consume Inflight Total:\s*(\d+)\s*$", output)
            if len(totals) != 1 or len(inflight) != 1:
                raise ValueError(f"Missing consumerProgress for {group}")
            unconsumed_lag += max(int(totals[0]), int(inflight[0]))
            groups_checked += 1
    except Exception:
        unconsumed_lag = None

    return {
        "flush_disk_type": flush_disk_type,
        "groups_checked": groups_checked,
        "first_unverified_group": ROCKETMQ_CONSUMER_GROUPS[groups_checked] if unconsumed_lag is None else None,
        "unconsumed_lag": unconsumed_lag,
        "stale_topic_offsets": stale_offsets,
        "delayed_topic_offsets": delayed_offsets,
        "delayed_messages_pending": delayed_pending,
    }


def _inspect_seed_keys(base: Sequence[str], environment: str) -> Dict[str, int]:
    """Only exclude the two untouched local-offers.sql snapshots, including their sentinels."""
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,40}", environment):
        raise ValueError("Invalid AI_ENV")
    query = b"""
        SELECT c.campaign_id,c.package_id,c.price_fen
        FROM ai_campaign_db.campaign c JOIN ai_campaign_db.campaign_runtime r USING(campaign_id)
        WHERE c.campaign_id=810000000000+TO_DAYS(c.start_at)
          AND c.start_at IN (UTC_DATE(),UTC_DATE()+INTERVAL 1 DAY)
          AND c.end_at=c.start_at+INTERVAL 1 DAY AND c.total=50 AND c.available=50 AND c.status='ACTIVE'
          AND c.package_id=201+MOD(TO_DAYS(c.start_at),2) AND c.package_version=1
          AND c.price_fen=IF(c.package_id=201,590,1990)
          AND r.epoch=c.campaign_id AND r.state='OPEN' AND r.mode='REDIS_MQ';
    """
    rows = _run_capture([*base, "exec", "-T", "mysql", "sh", "-c",
                         "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN"], input_bytes=query).splitlines()
    if len(rows) != 2:
        raise ValueError("Both seed campaigns must be open with full stock")
    redis = [*base, "exec", "-T", "campaign-redis", "redis-cli", "-e", "--raw"]
    keys = set(_run_capture([*redis, "KEYS", "lc:*:flash:v1:*"]).splitlines())
    expected = set()
    for row in rows:
        campaign, package, price = row.split("\t")
        ns = f"lc:{environment}:flash:v1:{{{campaign}}}:"
        epoch = f"{ns}e:{campaign}:"
        expected.update([ns + "meta", ns + "publish-fence", epoch + "stock", epoch + "pending"])
        checks = [(f"HMGET {ns}meta epoch state total package price version", [campaign, "OPEN", "50", package, price, "1"]),
                  (f"GET {epoch}stock", ["50"]), (f"ZCARD {epoch}pending", ["1"]),
                  (f"ZSCORE {epoch}pending _", ["inf"]),
                  (f"HMGET {ns}publish-fence epoch version", [campaign, "0"])]
        for suffix in ("users", "requests", "holds"):
            expected.add(epoch + suffix)
            checks.extend([(f"HLEN {epoch}{suffix}", ["1"]), (f"HGET {epoch}{suffix} _", [campaign])])
        commands = "".join(command + "\n" for command, _ in checks)
        if _run_capture(redis, input_bytes=commands.encode()).splitlines() != [v for _, values in checks for v in values]:
            raise ValueError("Unexpected seed snapshot or sentinel")
    if len(expected) != 14 or not expected.issubset(keys):
        raise ValueError("Missing seed keys")
    return {"flash_keys_count": len(keys - expected), "verified_seed_keys": len(expected), "total_flash_keys": len(keys)}


def collect_live_preflight_snapshot(
    *,
    compose_files: Sequence[Path],
    env_file: Optional[Path],
    project: str,
    variant: str = "candidate-b",
    sql_dir: Optional[Path] = None,
    profiles: Sequence[str] = ("auth", "ai"),
    forbid_default_ports: bool = True,
) -> Dict[str, Any]:
    """Collect real runtime snapshot from a running isolated Compose stack (read-only)."""
    norm_files = _normalize_compose_files(compose_files)
    base = _compose_cmd(norm_files, env_file, project, profiles=profiles)
    cfg, compose_violations = render_and_validate_compose(
        compose_files=norm_files,
        env_file=env_file,
        project=project,
        variant=variant,
        profiles=profiles,
        forbid_default_ports=forbid_default_ports,
        check_mounted_sql_dir=True,
    )

    effective_sql_dir = sql_dir
    if cfg is None or compose_violations:
        return {"project": project, "variant": variant, "compose_violations": compose_violations}
    mounted = _extract_mysql_initdb_host_dir(cfg["services"])
    if sql_dir and (not mounted or mounted.resolve() != sql_dir.resolve()):
        return {"project": project, "variant": variant, "compose_violations": ["SQL_SOURCE_MISMATCH"]}
    if effective_sql_dir is None and isinstance(cfg, dict):
        effective_sql_dir = _extract_mysql_initdb_host_dir(cfg.get("services") or {})
    if effective_sql_dir is None:
        effective_sql_dir = ROOT / "sql/ai"

    # Detect competing compose projects running mysql/campaign/broker/order on same host
    competing: Optional[List[str]]
    try:
        ps_raw = _run_capture(
            ["docker", "ps", "--format", "{{.Label \"com.docker.compose.project\"}}\t{{.Label \"com.docker.compose.service\"}}"]
        )
        found: Set[str] = set()
        for line in ps_raw.splitlines():
            if "\t" not in line:
                continue
            proj, svc = line.split("\t", 1)
            if proj and proj != project and svc in ("mysql", "campaign", "broker", "order"):
                found.add(proj)
        competing = sorted(found)
    except Exception:
        competing = None

    # Query MySQL durability, variant schema alignment, and residual counts across all 4 schemas
    schema_violations: List[str] = []
    include_confirm_exc = variant != "benchmark-a"
    confirm_exc_expr = (
        "(SELECT COUNT(*) FROM ai_campaign_db.campaign_confirmation_exception),"
        if include_confirm_exc
        else ""
    )
    sql_script = f"""
        SELECT @@global.innodb_flush_log_at_trx_commit, @@global.sync_binlog, @@global.time_zone;
        SELECT
            (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='ai_campaign_db' AND table_name='campaign_confirmation_exception'),
            (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='ai_campaign_db' AND table_name='campaign_reservation' AND column_name='recovery_kind'),
            (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='ai_campaign_db' AND table_name='campaign_confirmation_exception' AND column_name='replay_attempts');
        SELECT
            (SELECT COUNT(*) FROM ai_order_db.orders),
            (SELECT COUNT(*) FROM ai_pay_db.payment),
            (SELECT COUNT(*) FROM ai_campaign_db.campaign_reservation),
            (SELECT COUNT(*) FROM ai_campaign_db.campaign_intent),
            (SELECT COUNT(*) FROM ai_campaign_db.purchase_request),
            (SELECT COUNT(*) FROM ai_campaign_db.campaign_projection_task),
            {confirm_exc_expr}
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
    dur_cols = mysql_out[0].split("\t") if len(mysql_out) >= 1 else []
    schema_cols = [int(x) for x in mysql_out[1].split("\t")] if len(mysql_out) >= 2 else []
    cnt_cols = [int(x) for x in mysql_out[2].split("\t")] if len(mysql_out) >= 3 else []

    if len(schema_cols) == 3:
        has_exc_tbl, has_rec_kind, has_replay_col = schema_cols
        if variant == "benchmark-a" and (has_exc_tbl or has_rec_kind or has_replay_col):
            schema_violations.append(
                f"SCHEMA_VARIANT_MISMATCH:benchmark-a has V9.2 schema objects (exc_tbl={has_exc_tbl},rec_kind={has_rec_kind},replay_col={has_replay_col})"
            )
        elif variant == "control-b-only" and (not has_exc_tbl or has_rec_kind or has_replay_col):
            schema_violations.append(
                f"SCHEMA_VARIANT_MISMATCH:control-b-only expected exc_tbl=1,rec_kind=0,replay_col=0 got ({has_exc_tbl},{has_rec_kind},{has_replay_col})"
            )
        elif variant == "candidate-b" and not (has_exc_tbl and has_rec_kind and has_replay_col):
            schema_violations.append(
                f"SCHEMA_VARIANT_MISMATCH:candidate-b missing V9.2 schema objects (exc_tbl={has_exc_tbl},rec_kind={has_rec_kind},replay_col={has_replay_col})"
            )
    else:
        schema_violations.append("SCHEMA_VARIANT_UNVERIFIED")

    db_keys = required_db_count_keys(variant)
    db_counts = dict(zip(db_keys, cnt_cols))

    # Inspect campaign-redis & generic redis
    try:
        seed_keys = _inspect_seed_keys(base, cfg["services"]["campaign"]["environment"]["AI_ENV"])
        c_policy = _run_capture([*base, "exec", "-T", "campaign-redis", "redis-cli", "--raw", "CONFIG", "GET", "maxmemory-policy"]).splitlines()
        c_aof = _run_capture([*base, "exec", "-T", "campaign-redis", "redis-cli", "--raw", "CONFIG", "GET", "appendonly"]).splitlines()
        campaign_redis = {
            **seed_keys,
            "maxmemory_policy": c_policy[1] if len(c_policy) >= 2 else None,
            "appendonly": c_aof[1] if len(c_aof) >= 2 else None,
        }
    except Exception:
        campaign_redis = {"flash_keys_count": None, "maxmemory_policy": None, "appendonly": None}

    try:
        g_keys = _run_capture([*base, "exec", "-T", "redis", "redis-cli", "-e", "--raw", "KEYS", "*-user_login_*"]).splitlines()
        generic_redis = {"load_session_keys_count": len([k for k in g_keys if k])}
    except Exception:
        generic_redis = {"load_session_keys_count": None}

    broker_residual = _inspect_broker_live(base)

    seed_sha = None
    try:
        seed_sha = compute_seed_manifest_sha256(effective_sql_dir, variant=variant)
        if seed_sha != FROZEN_SEEDS[variant]:
            schema_violations.append(f"SQL_MANIFEST_MISMATCH:{variant}")
    except Exception as exc:
        schema_violations.append(f"SEED_MANIFEST_ERROR:{exc}")

    return {
        "project": project,
        "variant": variant,
        "sql_dir": str(effective_sql_dir),
        "seed_manifest_sha256": seed_sha,
        "compose_violations": compose_violations,
        "schema_violations": schema_violations,
        "competing_projects": competing,
        "mysql_durability": {
            "innodb_flush_log_at_trx_commit": int(dur_cols[0]) if len(dur_cols) >= 1 else None,
            "sync_binlog": int(dur_cols[1]) if len(dur_cols) >= 2 else None,
            "time_zone": dur_cols[2] if len(dur_cols) >= 3 else None,
        },
        "db_counts": db_counts,
        "campaign_redis": campaign_redis,
        "generic_redis": generic_redis,
        "broker_residual": broker_residual,
    }


def plan_reset_steps(
    compose_files: Sequence[Path],
    env_file: Optional[Path],
    project: str,
    *,
    variant: str = "candidate-b",
    sql_dir: Path = ROOT / "sql/ai",
    profiles: Sequence[str] = ("auth", "ai"),
    rendered_cfg: Optional[Dict[str, Any]] = None,
    forbid_default_ports: bool = True,
    require_env_secrets: bool = False,
) -> Dict[str, Any]:
    """Validate ALL isolation and variant preconditions BEFORE planning any destructive `down -v` step."""
    cfg, violations = validate_reset_preconditions(
        compose_files=compose_files,
        env_file=env_file,
        project=project,
        variant=variant,
        sql_dir=sql_dir,
        profiles=profiles,
        forbid_default_ports=forbid_default_ports,
        rendered_cfg=rendered_cfg,
        require_env_secrets=require_env_secrets,
    )
    if violations:
        raise ValueError("; ".join(violations))

    base = _compose_cmd(compose_files, env_file, project, profiles=profiles)
    sql_list = VARIANT_SQL_ORDER[variant]
    return {
        "project": project,
        "variant": variant,
        "sql_dir": str(sql_dir),
        "profiles": _normalize_profiles(profiles),
        "seed_manifest_sha256": compute_seed_manifest_sha256(sql_dir, variant=variant),
        "pre_destructive_checks_passed": True,
        "volume_names": [v["name"] for v in cfg["volumes"].values()],
        "steps": [
            "verify_compose_isolation_and_sql_manifest",
            [*base, "down", "-v", "--remove-orphans"],
            [*base, "run", "--rm", "--no-deps", "--user", "0", "--entrypoint", "chown", "broker", "3000:3000", "/home/rocketmq/store"],
            [*base, "up", "-d", "--wait", *CORE_INFRA_SERVICES],
            f"mysql_initdb_on_fresh_volume({variant}):" + ",".join(sql_list),
            "grant_service_db_accounts:" + ",".join(f"ai_{s}" for s, _, _ in DB_SERVICE_ACCOUNTS),
            "configure_rocketmq_topics:" + str(len(ROCKETMQ_TOPICS)),
            [*base, "up", "-d", "--wait"],
            f"run_preflight_contamination_check({variant})",
        ],
    }


def _grant_service_accounts(base: Sequence[str], env_map: Dict[str, str]) -> None:
    statements: List[str] = []
    for svc, database, key in DB_SERVICE_ACCOUNTS:
        pw = env_map[key].replace("'", "''")
        statements.append(
            f"CREATE USER IF NOT EXISTS 'ai_{svc}'@'%' IDENTIFIED BY '{pw}';\n"
            f"ALTER USER 'ai_{svc}'@'%' IDENTIFIED BY '{pw}';\n"
            f"GRANT SELECT, INSERT, UPDATE, DELETE ON {database}.* TO 'ai_{svc}'@'%';"
        )
    statements.append("FLUSH PRIVILEGES;")
    sql_bytes = ("\n".join(statements) + "\n").encode("utf-8")
    subprocess.run(
        [*base, "exec", "-T", "mysql", "sh", "-c", "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot"],
        input=sql_bytes,
        cwd=ROOT,
        check=True,
    )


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
    p_pre.add_argument("--variant", choices=sorted(VARIANT_SQL_ORDER), default="candidate-b")
    p_pre.add_argument("--compose-file", type=Path, action="append", dest="compose_files",
                       help="Compose file(s) in overlay order (repeatable; defaults to compose.yaml + compose.isolated.yaml)")
    p_pre.add_argument("--profiles", action="append", help="Compose profiles (default: auth,ai)")
    p_pre.add_argument("--env-file", type=Path)
    p_pre.add_argument("--sql-dir", type=Path, help="Explicit sql/ai directory matching --variant")
    p_pre.add_argument("--allow-default-ports", action="store_true")
    p_pre.add_argument("--snapshot-json", type=Path, help="evaluate an offline snapshot JSON file instead of querying Docker")
    p_pre.add_argument("--out", type=Path, help="write sanitized preflight report JSON")

    p_reset = sub.add_parser("reset", help="validate isolation FIRST, then tear down and rebuild an isolated test stack")
    p_reset.add_argument("--project", required=True)
    p_reset.add_argument("--variant", choices=sorted(VARIANT_SQL_ORDER), default="candidate-b")
    p_reset.add_argument("--compose-file", type=Path, action="append", dest="compose_files",
                         help="Compose file(s) in overlay order (repeatable; defaults to compose.yaml + compose.isolated.yaml)")
    p_reset.add_argument("--profiles", action="append", help="Compose profiles (default: auth,ai)")
    p_reset.add_argument("--env-file", type=Path)
    p_reset.add_argument("--sql-dir", type=Path, help="Explicit sql/ai directory matching --variant (default: <worktree>/sql/ai)")
    p_reset.add_argument("--allow-default-ports", action="store_true")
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
                compose_files=_normalize_compose_files(args.compose_files),
                env_file=args.env_file,
                project=args.project,
                variant=args.variant,
                sql_dir=args.sql_dir,
                profiles=_normalize_profiles(args.profiles),
                forbid_default_ports=not args.allow_default_ports,
            )
        verdict = evaluate_preflight_contamination(snapshot, variant=args.variant)
        output = {"snapshot": snapshot, "verdict": verdict}
        text = json.dumps(output, ensure_ascii=False, indent=2)
        if args.out is not None:
            args.out.parent.mkdir(parents=True, exist_ok=True)
            args.out.write_text(text + "\n", encoding="utf-8")
        print(text)
        return 0 if verdict["clean"] else 2

    if args.command == "reset":
        compose_files = _normalize_compose_files(args.compose_files)
        profiles = _normalize_profiles(args.profiles)
        sql_dir = (args.sql_dir.resolve() if args.sql_dir else (ROOT / "sql/ai"))

        # CRITICAL SAFETY GATE: render Compose and verify ALL isolation rules BEFORE any `down -v`!
        try:
            plan = plan_reset_steps(
                compose_files,
                args.env_file,
                args.project,
                variant=args.variant,
                sql_dir=sql_dir,
                profiles=profiles,
                forbid_default_ports=not args.allow_default_ports,
                require_env_secrets=True,
            )
        except ValueError as err:
            print(json.dumps({"ok": False, "aborted_before_destructive_action": True, "error": str(err)}, ensure_ascii=False, indent=2))
            return 2

        if args.dry_run:
            print(json.dumps({"dry_run": True, **plan}, ensure_ascii=False, indent=2))
            return 0

        base = _compose_cmd(compose_files, args.env_file, args.project, profiles=profiles)
        env_map = parse_env_file(args.env_file)

        try:
            _verify_volume_owners(args.project, plan["volume_names"])
        except (ValueError, OSError, subprocess.SubprocessError) as err:
            print(json.dumps({"ok": False, "aborted_before_destructive_action": True, "error": str(err)}))
            return 2
        subprocess.run([*base, "down", "-v", "--remove-orphans"], cwd=ROOT, check=True)
        remaining = set(_run_capture(["docker", "volume", "ls", "--format", "{{.Name}}"]).splitlines())
        if remaining.intersection(plan["volume_names"]):
            print(json.dumps({"ok": False, "error": "OLD_VOLUME_STILL_PRESENT"}))
            return 2
        subprocess.run(
            [*base, "run", "--rm", "--no-deps", "--user", "0", "--entrypoint", "chown", "broker", "3000:3000", "/home/rocketmq/store"],
            cwd=ROOT,
            check=True,
        )
        subprocess.run([*base, "up", "-d", "--wait", *CORE_INFRA_SERVICES], cwd=ROOT, check=True)
        _grant_service_accounts(base, env_map)

        # The fresh MySQL volume has already run the strictly validated initdb mount in
        # filename order before reporting healthy. Never replay the entire seed a second time.
        for topic, msg_type in ROCKETMQ_TOPICS:
            topic_result = _run_capture(
                [*base, "exec", "-T", "broker", "sh", "mqadmin", "updateTopic", "-n", "namesrv:9876",
                 "-b", "127.0.0.1:10911", "-t", topic, "-r", "2", "-w", "2", "-a", f"+message.type={msg_type}"],
            )
            if "success" not in topic_result.lower():
                raise RuntimeError(f"Topic initialization not confirmed: {topic}")
        subprocess.run([*base, "up", "-d", "--wait"], cwd=ROOT, check=True)
        snapshot = collect_live_preflight_snapshot(
            compose_files=compose_files,
            env_file=args.env_file,
            project=args.project,
            variant=args.variant,
            sql_dir=sql_dir,
            profiles=profiles,
            forbid_default_ports=not args.allow_default_ports,
        )
        verdict = evaluate_preflight_contamination(snapshot, variant=args.variant)
        print(json.dumps({"reset": True, "snapshot": snapshot, "verdict": verdict}, ensure_ascii=False, indent=2))
        return 0 if verdict["clean"] else 2

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
