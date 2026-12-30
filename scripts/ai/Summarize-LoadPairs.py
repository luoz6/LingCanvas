#!/usr/bin/env python3
"""V9.2 Stage F12: Historical口径 Calibration, A/A Variability & AB/BA Paired Statistics Summarizer.

Implements Section 9.4 statistical rules:
- Exact linear-interpolation quantiles at 0-based position (n - 1) * p (median, Q1, Q3, IQR, max).
- Missing / None values are NEVER coerced to 0; counted explicitly in `missing`.
- Empty latency sample sets NEVER emit a numeric P99 (always None).
- Per-tier independent evaluation (100 / 150 / 200 QPS never offset each other).
- Contaminated pairs, admission 503 > 0, or failed ledger checks immediately block PASS verdicts.
"""

from __future__ import annotations

import argparse
from collections import Counter
import json
import math
import re
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple


def quantile_linear(values: Sequence[Optional[float]], p: float) -> Optional[float]:
    """Compute linear-interpolation quantile at 0-indexed position (n - 1) * p. Ignores None (never coerces to 0)."""
    if not 0.0 <= p <= 1.0:
        raise ValueError(f"Quantile p must be in [0, 1], got {p}")
    clean = sorted(float(v) for v in values if v is not None and not math.isnan(float(v)))
    if not clean:
        return None
    n = len(clean)
    pos = (n - 1) * p
    lo = int(math.floor(pos))
    hi = int(math.ceil(pos))
    if lo == hi:
        return round(clean[lo], 4)
    return round(clean[lo] + (pos - lo) * (clean[hi] - clean[lo]), 4)


def distribution_summary(values: Sequence[Optional[float]]) -> Dict[str, Any]:
    """Summarize numeric samples with exact missing count and linear-interpolated median/Q1/Q3/IQR/max."""
    total = len(values)
    clean = sorted(float(v) for v in values if v is not None and not math.isnan(float(v)))
    missing = total - len(clean)
    if not clean:
        return {
            "n": 0,
            "missing": missing,
            "median": None,
            "q1": None,
            "q3": None,
            "iqr": None,
            "min": None,
            "max": None,
        }
    q1 = quantile_linear(clean, 0.25)
    median = quantile_linear(clean, 0.50)
    q3 = quantile_linear(clean, 0.75)
    iqr = round(q3 - q1, 4) if (q1 is not None and q3 is not None) else None
    return {
        "n": len(clean),
        "missing": missing,
        "median": median,
        "q1": q1,
        "q3": q3,
        "iqr": iqr,
        "min": round(clean[0], 4),
        "max": round(clean[-1], 4),
    }


def _safe_p99(block: Any) -> Optional[float]:
    """Return numeric P99 ONLY when sample set is non-empty and P99 is present (never fabricate on empty samples)."""
    if not isinstance(block, dict):
        return None
    samples = block.get("samples")
    if type(samples) is not int or samples <= 0:
        return None
    val = block.get("p99")
    return None if val is None else float(val)


def extract_round_metrics(raw_round: Dict[str, Any]) -> Dict[str, Any]:
    """Normalize either a legacy ai-v91-loadtest-raw.json round object or an F11 round summary dict."""
    summary = raw_round.get("summary") if isinstance(raw_round.get("summary"), dict) else raw_round
    responses = summary.get("responses") or {}

    planned = summary.get("requests")
    sent = summary.get("sent_requests")
    not_sent = summary.get("not_sent_requests")
    if not_sent is None and planned is not None and sent is not None:
        not_sent = max(0, int(planned) - int(sent))

    accepted = summary.get("accepted")
    if accepted is None and "accepted" in responses:
        accepted = responses["accepted"]

    orders_confirmed = summary.get("orders_confirmed")
    throughput = summary.get("orders_per_second_with_drain")
    order_drain_s = summary.get("order_drain_s")

    acc_planned_pct = (
        round(100.0 * float(accepted) / float(planned), 2)
        if (accepted is not None and planned is not None and int(planned) > 0)
        else None
    )
    acc_sent_pct = (
        round(100.0 * float(accepted) / float(sent), 2)
        if (accepted is not None and sent is not None and int(sent) > 0)
        else None
    )

    # V9.1 recorded the sample count separately from its percentile block.
    order_create_p99 = _safe_p99({"samples": orders_confirmed, **(summary.get("order_create_ms") or {})})
    live_polls = summary.get("live_status_polls") or {}
    client_to_payable_p99 = _safe_p99(live_polls.get("client_to_payable_ms"))

    admission_503 = summary.get("admission_unavailable")
    if admission_503 is None:
        admission_503 = responses.get("admission_unavailable")
    if type(admission_503) is not int or admission_503 < 0:
        admission_503 = None
    elif responses.get("admission_unavailable", 0) > admission_503:
        admission_503 = responses["admission_unavailable"]
    unknown_cnt = responses.get("unknown", 0)
    other_http = sum(int(v) for k, v in responses.items() if str(k).startswith("http_"))

    fulfillment = summary.get("fulfillment") or {}
    terminal_actions = summary.get("terminal_actions") or {}
    payment_samples = fulfillment.get("paid_and_granted")
    if payment_samples is None:
        payment_samples = terminal_actions.get("payment_samples")
    if payment_samples is None and isinstance(raw_round.get("after_terminal_probes"), dict):
        payment_samples = raw_round["after_terminal_probes"].get("paid_and_granted")
    paid_to_grant_p99 = _safe_p99(fulfillment.get("paid_to_grant_ms"))

    queue_rejections = summary.get("queue_rejections") or {}
    queue_rejected_total = sum(int(v) for v in queue_rejections.values())

    raw_ledger_ok = raw_round.get("ledger_ok", summary.get("ledger_ok"))
    ledger_ok = raw_ledger_ok if type(raw_ledger_ok) is bool else None
    if summary.get("ledger_ok") is False or summary.get("ledger_anomalies"):
        ledger_ok = False

    return {
        "label": raw_round.get("label") or summary.get("label"),
        "tier_qps": summary.get("offered_qps"),
        "duration_s": summary.get("offer_duration_s"),
        "workers": summary.get("workers"),
        "planned": planned,
        "sent": sent,
        "not_sent": not_sent,
        "accepted_202": accepted,
        "orders_confirmed": orders_confirmed,
        "queue_rejected": queue_rejected_total,
        "gateway_busy": summary.get("gateway_busy", responses.get("gateway_busy", 0)),
        "campaign_busy": summary.get("campaign_busy", responses.get("campaign_busy", 0)),
        "sold_out": summary.get("sold_out", responses.get("sold_out", 0)),
        "admission_503": (int(admission_503) if admission_503 is not None else None),
        "unknown": int(unknown_cnt),
        "other_errors": int(other_http),
        "throughput_with_drain": None if throughput is None else float(throughput),
        "acceptance_rate_planned_pct": acc_planned_pct,
        "acceptance_rate_sent_pct": acc_sent_pct,
        "order_create_p99_ms": order_create_p99,
        "client_to_payable_p99_ms": client_to_payable_p99,
        "paid_to_grant_p99_ms": paid_to_grant_p99,
        "order_drain_s": None if order_drain_s is None else float(order_drain_s),
        "payment_samples": payment_samples,
        "payment_samples_sufficient": (int(payment_samples) >= 1000) if payment_samples is not None else None,
        "contaminated": bool(raw_round.get("contaminated") or summary.get("contaminated") or summary.get("broker_outage")
                             or summary.get("capacity_probe")),
        "mode": summary.get("mode"),
        "window_seconds": summary.get("window_seconds"),
        "lookup_qps": live_polls.get("qps_cap"),
        "ledger_ok": ledger_ok,
    }


def _rel_pct(base: Optional[float], candidate: Optional[float]) -> Optional[float]:
    if base is None or candidate is None or base == 0:
        return None
    return round((candidate - base) / base * 100.0, 4)


def _abs_rel_pct(v1: Optional[float], v2: Optional[float]) -> Optional[float]:
    rel = _rel_pct(v1, v2)
    return None if rel is None else round(abs(rel), 4)


def _pp_diff(base: Optional[float], candidate: Optional[float]) -> Optional[float]:
    if base is None or candidate is None:
        return None
    return round(candidate - base, 4)


def _abs_pp_diff(v1: Optional[float], v2: Optional[float]) -> Optional[float]:
    diff = _pp_diff(v1, v2)
    return None if diff is None else round(abs(diff), 4)


def _complete(r: Dict[str, Any]) -> bool:
    counts = [r[k] for k in ("planned", "sent", "not_sent", "accepted_202")]
    return (
        all(type(n) is int and n >= 0 for n in counts)
        and r["planned"] == r["sent"] + r["not_sent"]
        and 0 < r["accepted_202"] <= r["sent"]
        and type(r["tier_qps"]) is int and r["tier_qps"] > 0
        and all(r[k] is not None and math.isfinite(r[k]) and r[k] >= 0
                for k in ("throughput_with_drain", "order_create_p99_ms", "order_drain_s"))
    )


def _settings(r: Dict[str, Any]) -> list:
    return [r[k] for k in ("tier_qps", "planned", "workers", "duration_s", "mode", "window_seconds", "lookup_qps")]


def summarize_aa_pairs(aa_pairs: Sequence[Dict[str, Any]]) -> Dict[str, Any]:
    """Compute per-tier A/A absolute paired difference distributions (median, Q1, Q3, IQR, max)."""
    by_tier: Dict[str, List[Dict[str, Any]]] = {}
    ids = Counter(p.get("pair_id") for p in aa_pairs)
    for pair in aa_pairs:
        a1 = extract_round_metrics(pair["a1"])
        a2 = extract_round_metrics(pair["a2"])
        tier = str(pair.get("tier_qps") or a1.get("tier_qps") or "unknown")
        by_tier.setdefault(tier, []).append(
            {
                "pair_id": pair.get("pair_id"),
                "settings": _settings(a1),
                "contaminated": (
                    not pair.get("pair_id") or ids[pair.get("pair_id")] != 1 or bool(pair.get("contaminated"))
                    or _settings(a1) != _settings(a2)
                    or any(r["contaminated"] or not _complete(r) or str(r["tier_qps"]) != tier
                           or r["ledger_ok"] is not True or r["admission_503"] != 0 for r in (a1, a2))
                    or any(not a1[k] for k in ("throughput_with_drain", "order_create_p99_ms", "order_drain_s"))
                ),
                "throughput_abs_rel_pct": _abs_rel_pct(a1["throughput_with_drain"], a2["throughput_with_drain"]),
                "acceptance_planned_abs_pp": _abs_pp_diff(a1["acceptance_rate_planned_pct"], a2["acceptance_rate_planned_pct"]),
                "order_create_p99_abs_rel_pct": _abs_rel_pct(a1["order_create_p99_ms"], a2["order_create_p99_ms"]),
                "order_drain_abs_rel_pct": _abs_rel_pct(a1["order_drain_s"], a2["order_drain_s"]),
            }
        )

    tiers_out: Dict[str, Any] = {}
    for tier, rows in sorted(by_tier.items()):
        valid = [r for r in rows if not r["contaminated"]]
        tiers_out[tier] = {
            "settings": valid[0]["settings"] if valid and all(r["settings"] == valid[0]["settings"] for r in valid) else None,
            "total_pairs": len(rows),
            "valid_pairs": len(valid),
            "contaminated_pairs": len(rows) - len(valid),
            "metrics": {
                "throughput_abs_rel_pct": distribution_summary([r["throughput_abs_rel_pct"] for r in valid]),
                "acceptance_planned_abs_pp": distribution_summary([r["acceptance_planned_abs_pp"] for r in valid]),
                "order_create_p99_abs_rel_pct": distribution_summary([r["order_create_p99_abs_rel_pct"] for r in valid]),
                "order_drain_abs_rel_pct": distribution_summary([r["order_drain_abs_rel_pct"] for r in valid]),
            },
            "pairs": rows,
        }
    return {"tiers": tiers_out}


# (metric_key_in_ab, matching_aa_key, higher_is_better)
CORE_METRICS: Sequence[Tuple[str, str, bool]] = (
    ("throughput_rel_pct", "throughput_abs_rel_pct", True),
    ("acceptance_planned_pp", "acceptance_planned_abs_pp", True),
    ("order_create_p99_rel_pct", "order_create_p99_abs_rel_pct", False),
    ("order_drain_rel_pct", "order_drain_abs_rel_pct", False),
)


def summarize_ab_pairs(
    ab_pairs: Sequence[Dict[str, Any]],
    *,
    aa_summary: Optional[Dict[str, Any]] = None,
    min_formal_pairs: int = 5,
) -> Dict[str, Any]:
    """Compute per-tier AB/BA paired comparison statistics, worst rounds, and exact Section 9.4 gating verdicts."""
    by_tier: Dict[str, List[Dict[str, Any]]] = {}
    min_formal_pairs = max(5, min_formal_pairs)
    ids = Counter(p.get("pair_id") for p in ab_pairs)
    for pair in ab_pairs:
        ra = extract_round_metrics(pair["a"])
        rb = extract_round_metrics(pair["b"])
        tier_val = pair.get("tier_qps") or ra.get("tier_qps") or rb.get("tier_qps")
        tier = str(tier_val if tier_val is not None else "unknown")
        tier_mismatch = (
            ra.get("tier_qps") is not None
            and rb.get("tier_qps") is not None
            and ra.get("tier_qps") != rb.get("tier_qps")
        ) or (
            pair.get("tier_qps") is not None
            and (
                (ra.get("tier_qps") is not None and ra.get("tier_qps") != pair.get("tier_qps"))
                or (rb.get("tier_qps") is not None and rb.get("tier_qps") != pair.get("tier_qps"))
            )
        )
        by_tier.setdefault(tier, []).append(
            {
                "pair_id": pair.get("pair_id"),
                "order": pair.get("order", "AB"),
                "contaminated": (ra["contaminated"] or rb["contaminated"] or bool(pair.get("contaminated"))
                                 or not pair.get("pair_id") or ids[pair.get("pair_id")] != 1
                                 or pair.get("order") not in ("AB", "BA") or _settings(ra) != _settings(rb)),
                "tier_mismatch": tier_mismatch,
                "ledger_failed": (ra["ledger_ok"] is False) or (rb["ledger_ok"] is False),
                "ledger_unverified": (ra["ledger_ok"] is None) or (rb["ledger_ok"] is None),
                "b_admission_503": rb["admission_503"],
                "throughput_rel_pct": _rel_pct(ra["throughput_with_drain"], rb["throughput_with_drain"]),
                "acceptance_planned_pp": _pp_diff(ra["acceptance_rate_planned_pct"], rb["acceptance_rate_planned_pct"]),
                "order_create_p99_rel_pct": _rel_pct(ra["order_create_p99_ms"], rb["order_create_p99_ms"]),
                "order_drain_rel_pct": _rel_pct(ra["order_drain_s"], rb["order_drain_s"]),
                "a": ra,
                "b": rb,
            }
        )

    aa_tiers = (aa_summary or {}).get("tiers") or {}
    tiers_out: Dict[str, Any] = {}
    for tier, rows in sorted(by_tier.items()):
        valid = [r for r in rows if not r["contaminated"] and not r["tier_mismatch"]]
        contaminated_count = sum(1 for r in rows if r["contaminated"])
        tier_mismatch_count = sum(1 for r in rows if r["tier_mismatch"])
        ledger_failures = sum(1 for r in valid if r["ledger_failed"])
        ledger_unverified = sum(1 for r in valid if (not r["ledger_failed"]) and r["ledger_unverified"])
        missing_503 = {k: sum(r[k]["admission_503"] is None for r in valid) for k in ("a", "b")}
        totals_503 = {k: sum(r[k]["admission_503"] or 0 for r in valid) for k in ("a", "b")}

        metrics_out: Dict[str, Any] = {}
        worst_pair: Dict[str, Any] = {}
        aa_tier_obj = aa_tiers.get(tier) or {}
        aa_tier_valid_pairs = int(aa_tier_obj.get("valid_pairs") or 0)
        aa_tier_metrics = aa_tier_obj.get("metrics") or {}

        any_exceeds_q3_regression = False
        any_mild_regression = False
        any_exceeds_q3_improvement = False
        any_missing_core_metric = any(not _complete(r[k]) for r in valid for k in ("a", "b"))
        any_missing_aa_q3 = (
            aa_tier_valid_pairs < min_formal_pairs or bool(aa_tier_obj.get("contaminated_pairs"))
            or any(_settings(r["a"]) != aa_tier_obj.get("settings") for r in valid)
        )

        for ab_key, aa_key, higher_is_better in CORE_METRICS:
            vals = [r[ab_key] for r in valid]
            dist = distribution_summary(vals)
            aa_q3 = (aa_tier_metrics.get(aa_key) or {}).get("q3")
            if (aa_q3 is None or not math.isfinite(aa_q3)
                    or aa_tier_metrics[aa_key]["n"] != aa_tier_valid_pairs):
                any_missing_aa_q3 = True
            median = dist["median"]

            numbered = [(r["pair_id"], r[ab_key]) for r in valid if r[ab_key] is not None]
            if numbered:
                worst = min(numbered, key=lambda x: x[1]) if higher_is_better else max(numbered, key=lambda x: x[1])
                worst_pair[ab_key] = {"pair_id": worst[0], "value": worst[1]}
            else:
                worst_pair[ab_key] = None

            metric_status = "NO_DATA"
            if median is None or dist["n"] < min_formal_pairs or dist["missing"]:
                any_missing_core_metric = True
            if median is not None:
                is_adverse = (median < 0) if higher_is_better else (median > 0)
                is_favorable = (median > 0) if higher_is_better else (median < 0)
                if is_adverse:
                    if aa_q3 is not None and abs(median) > aa_q3:
                        metric_status = "REGRESSION_EXCEEDS_AA_Q3"
                        any_exceeds_q3_regression = True
                    else:
                        metric_status = "REGRESSION_WITHIN_AA_Q3"
                        any_mild_regression = True
                elif is_favorable and aa_q3 is not None and abs(median) > aa_q3:
                    metric_status = "IMPROVED_EXCEEDS_AA_Q3"
                    any_exceeds_q3_improvement = True
                else:
                    metric_status = "NON_REGRESSING"

            metrics_out[ab_key] = {**dist, "aa_q3_ref": aa_q3, "status": metric_status}

        if ledger_failures > 0 or sum(totals_503.values()) > 0:
            verdict = "FAIL_CORRECTNESS_OR_503"
        elif contaminated_count > 0 or tier_mismatch_count > 0:
            verdict = "INVALID_CONTAMINATED_RERUN_PAIR"
        elif ledger_unverified > 0 or sum(missing_503.values()) > 0:
            verdict = "INSUFFICIENT_DATA_UNVERIFIED_LEDGER_OR_503"
        elif len(valid) < min_formal_pairs:
            verdict = "QUICK_SCREEN_INSUFFICIENT_PAIRS"
        elif any_missing_core_metric:
            verdict = "INSUFFICIENT_DATA_MISSING_CORE_METRICS"
        elif any_missing_aa_q3:
            verdict = "INSUFFICIENT_DATA_MISSING_AA_BASELINE"
        elif any_exceeds_q3_regression:
            verdict = "PAUSE_AND_INVESTIGATE"
        elif any_mild_regression:
            verdict = "RETEST_ADD_5_PAIRS"
        elif any_exceeds_q3_improvement:
            verdict = "IMPROVED"
        else:
            verdict = "PASS_NON_REGRESSING"

        tiers_out[tier] = {
            "total_pairs": len(rows),
            "valid_pairs": len(valid),
            "contaminated_pairs": contaminated_count,
            "tier_mismatch_pairs": tier_mismatch_count,
            "ledger_failures": ledger_failures,
            "ledger_unverified_pairs": ledger_unverified,
            "a_admission_503_missing_pairs": missing_503["a"],
            "a_admission_503_total": totals_503["a"],
            "b_admission_503_missing_pairs": missing_503["b"],
            "b_admission_503_total": totals_503["b"],
            "aa_valid_pairs": aa_tier_valid_pairs,
            "verdict": verdict,
            "metrics": metrics_out,
            "worst_pairs": worst_pair,
        }

    return {"min_formal_pairs": min_formal_pairs, "tiers": tiers_out}


def summarize_historical_file(path: Path) -> Dict[str, Any]:
    data = json.loads(path.read_text(encoding="utf-8"))
    rounds = data.get("post_optimization_rounds") or []
    extracted = [extract_round_metrics(r) for r in rounds]
    return {
        "source": str(path),
        "meta": data.get("meta") or {},
        "rounds": extracted,
    }


def read_round_pairs(directory: Path) -> tuple:
    """Read one H01/H06 profile. Directory names encode tier, chronology, pair number and role."""
    pairs = {}
    projects = set()
    profiles = set()
    batches = set()
    for folder in sorted(directory.iterdir()):
        if not folder.is_dir():
            continue
        match = re.fullmatch(r"(100|150|200)-(AA|AB|BA)-(\d+)-(a1|a2|a|b)", folder.name)
        if not match:
            raise ValueError(f"Unexpected round directory: {folder.name}")
        qps, order, number, role = match.groups()
        pair_id = f"{qps}-{order}-{number}"
        pair = pairs.setdefault(pair_id, {"pair_id": pair_id, "tier_qps": int(qps), "order": order})
        row = json.loads((folder / "round.json").read_text(encoding="utf-8"))
        pre = json.loads((folder / "preflight.json").read_text(encoding="utf-8"))
        project = row.get("project")
        variant = "candidate-b" if role == "b" else "benchmark-a"
        profiles.add(row.get("profile"))
        if role == "b":
            batches.add(row.get("confirm_batch"))
        if (not project or project in projects or row.get("variant") != variant
                or pre["verdict"]["clean"] is not True or pre["snapshot"]["project"] != project
                or pre["snapshot"]["variant"] != variant or row.get("type") != "final_summary"
                or row.get("offered_qps") != int(qps) or row.get("offer_duration_s") != 30
                or row.get("workers") != int(qps)*64//100 or row.get("window_seconds") != 30
                or row.get("mode") != "REDIS_MQ" or row.get("requests") != 30*int(qps)
                or row["capacity"]["stock"] != row["requests"] or row["capacity"]["max_holds_limit"] != 10000
                or row.get("terminal_actions") or row["live_status_polls"]["qps_cap"] != 0):
            raise ValueError(f"Invalid round, settings, or repeated project: {folder.name}")
        projects.add(project)
        pair[role] = row
    if len(profiles) != 1 or not profiles.issubset({"L", "P"}) or len(batches) != 1 or None in batches:
        raise ValueError("Require one profile and one candidate batch size")
    aa, ab = [], []
    for pair in pairs.values():
        order = pair["order"]
        first, second = {"AA": ("a1", "a2"), "AB": ("a", "b"), "BA": ("b", "a")}[order]
        if len(pair) != 5 or first not in pair or second not in pair or pair[first]["finished_utc"] > pair[second]["started_utc"]:
            raise ValueError(f"Incomplete, reversed or overlapping pair: {pair['pair_id']}")
        (aa if order == "AA" else ab).append(pair)
    return aa, ab


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--historical", type=Path, help="verify/summarize docs/ai-v91-loadtest-raw.json")
    parser.add_argument("--aa", type=Path, help="JSON file containing list of A/A pair objects ({pair_id, tier_qps, a1, a2})")
    parser.add_argument("--ab", type=Path, help="JSON file containing list of AB/BA pair objects ({pair_id, order, tier_qps, a, b})")
    parser.add_argument("--min-formal-pairs", type=int, default=5)
    parser.add_argument("--rounds-dir", type=Path, help="Read H01 folders such as 100-AA-01-a1 or 150-BA-02-b")
    parser.add_argument("--out", type=Path, help="optional output JSON file path")
    args = parser.parse_args(argv)

    result: Dict[str, Any] = {}
    if args.historical is not None:
        result["historical"] = summarize_historical_file(args.historical)
    aa_summary = None
    if args.rounds_dir is not None:
        if args.aa or args.ab:
            parser.error("--rounds-dir cannot be combined with --aa or --ab")
        aa_pairs, ab_pairs = read_round_pairs(args.rounds_dir)
        result["aa"] = summarize_aa_pairs(aa_pairs)
        result["ab"] = summarize_ab_pairs(ab_pairs, aa_summary=result["aa"], min_formal_pairs=args.min_formal_pairs)
        for tier, report in result["ab"]["tiers"].items():
            orders = [p["order"] for p in sorted(ab_pairs, key=lambda p: min(p["a"]["started_utc"], p["b"]["started_utc"]))
                      if str(p["tier_qps"]) == tier]
            if any(a == b for a, b in zip(orders, orders[1:])) and report["verdict"] in ("PASS_NON_REGRESSING", "IMPROVED"):
                report["verdict"] = "INVALID_CONTAMINATED_RERUN_PAIR"
    if args.aa is not None:
        aa_raw = json.loads(args.aa.read_text(encoding="utf-8"))
        aa_pairs = aa_raw["pairs"] if isinstance(aa_raw, dict) and "pairs" in aa_raw else aa_raw
        aa_summary = summarize_aa_pairs(aa_pairs)
        result["aa"] = aa_summary
    if args.ab is not None:
        ab_raw = json.loads(args.ab.read_text(encoding="utf-8"))
        ab_pairs = ab_raw["pairs"] if isinstance(ab_raw, dict) and "pairs" in ab_raw else ab_raw
        result["ab"] = summarize_ab_pairs(ab_pairs, aa_summary=aa_summary, min_formal_pairs=args.min_formal_pairs)

    if not result:
        parser.error("Provide at least one of --historical, --aa, or --ab")

    text = json.dumps(result, ensure_ascii=False, indent=2)
    if args.out is not None:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(text + "\n", encoding="utf-8")
    print(text)
    if args.rounds_dir:
        tiers = result["ab"]["tiers"]
        if set(tiers) != {"100", "150", "200"} or any(
                t["verdict"] not in ("PASS_NON_REGRESSING", "IMPROVED") for t in tiers.values()):
            return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
