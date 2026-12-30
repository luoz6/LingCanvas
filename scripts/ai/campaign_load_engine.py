"""V9.2 Stage F11 reusable engines for time-segmented load generation, streaming JSONL,
independent live lookup & terminal (pay/cancel/natural-expiry) scheduling, and segmented ledger verification.

All schedulers accept injectable clocks, sleep functions, RNG seeds, and callables so F11 logic can be
exhaustively verified offline without running any live QPS load test.
"""

from __future__ import annotations

from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
import heapq
import json
from pathlib import Path
import random
import threading
import time
from typing import Any, Callable, Dict, Iterable, Iterator, List, Optional, Sequence, Set, Tuple


def percentile(values: Sequence[float], percent: int) -> Optional[float]:
    """Nearest-rank percentile matching Test-CampaignLoad.py semantics. Returns None for empty samples."""
    if not values:
        return None
    ordered = sorted(values)
    idx = (percent * len(ordered) + 99) // 100 - 1
    idx = max(0, min(len(ordered) - 1, idx))
    return ordered[idx]


def latency_summary(values: Sequence[float]) -> Dict[str, Any]:
    """Latency summary that never fabricates P99 on empty samples."""
    if not values:
        return {"samples": 0, "p50": None, "p95": None, "p99": None, "max": None}
    ordered = sorted(values)
    return {
        "samples": len(ordered),
        "p50": percentile(ordered, 50),
        "p95": percentile(ordered, 95),
        "p99": percentile(ordered, 99),
        "max": ordered[-1],
    }


@dataclass(frozen=True)
class WindowPlan:
    window_index: int
    start_s: int
    end_s: int
    index_start: int
    index_end: int
    base_user_id: int
    campaign_id: int

    @property
    def planned_count(self) -> int:
        return max(0, self.index_end - self.index_start)

    @property
    def user_start(self) -> int:
        return self.base_user_id + self.index_start

    @property
    def user_end_exclusive(self) -> int:
        return self.base_user_id + self.index_end

    def iter_requests(self) -> Iterator[Tuple[int, int, str]]:
        for idx in range(self.index_start, self.index_end):
            yield idx, self.base_user_id + idx, f"load-{self.campaign_id}-{idx}"


def plan_windows(
    arrival_rate: int,
    duration_s: int,
    window_seconds: int,
    base_user_id: int,
    campaign_id: int,
) -> List[WindowPlan]:
    """Partition [0, arrival_rate * duration_s) into contiguous non-overlapping time windows."""
    if arrival_rate < 1 or duration_s < 1 or window_seconds < 1:
        raise ValueError("arrival_rate, duration_s and window_seconds must all be >= 1")
    total = arrival_rate * duration_s
    windows: List[WindowPlan] = []
    w_idx = 0
    for start_s in range(0, duration_s, window_seconds):
        end_s = min(duration_s, start_s + window_seconds)
        idx_start = start_s * arrival_rate
        idx_end = min(total, end_s * arrival_rate)
        windows.append(
            WindowPlan(
                window_index=w_idx,
                start_s=start_s,
                end_s=end_s,
                index_start=idx_start,
                index_end=idx_end,
                base_user_id=base_user_id,
                campaign_id=campaign_id,
            )
        )
        w_idx += 1
    return windows


def validate_capacity_guard(
    *,
    stock: int,
    planned_requests: int,
    max_holds_limit: int,
    allow_exceed_max_holds: bool,
) -> Dict[str, Any]:
    """Enforce explicit separation between default max-holds capacity protection and raised-capacity soak runs."""
    exceeds = stock > 10_000 or planned_requests > 10_000
    if stock > max_holds_limit and not allow_exceed_max_holds:
        raise ValueError(
            f"stock ({stock}) exceeds configured max_holds_limit ({max_holds_limit}); "
            "pass --allow-exceed-max-holds (and raise AI_CAMPAIGN_MAX_HOLDS or rotate campaigns) "
            "to avoid conflating default capacity protection with long-soak throughput"
        )
    return {
        "max_holds_limit": max_holds_limit,
        "stock": stock,
        "planned_requests": planned_requests,
        "exceeds_default_max_holds": exceeds,
        "capacity_mode": "raised_capacity" if (max_holds_limit > 10_000 or stock > max_holds_limit) else "default_capacity_guard",
    }


class JsonlStreamWriter:
    """Thread-safe streaming JSONL writer that keeps memory bounded on long soak runs."""

    def __init__(self, path: Optional[Path] = None, *, flush_every: int = 100):
        self.path = path
        self.flush_every = max(1, flush_every)
        self._lock = threading.Lock()
        self._fp = None
        self._written = 0
        if path is not None:
            path.parent.mkdir(parents=True, exist_ok=True)
            self._fp = path.open("w", encoding="utf-8", newline="\n")

    @property
    def written_count(self) -> int:
        return self._written

    def write(self, record_type: str, payload: Dict[str, Any]) -> None:
        if self._fp is None:
            return
        line = json.dumps({"type": record_type, **payload}, ensure_ascii=False, separators=(",", ":"))
        with self._lock:
            self._fp.write(line + "\n")
            self._written += 1
            if self._written % self.flush_every == 0:
                self._fp.flush()

    def flush(self) -> None:
        if self._fp is None:
            return
        with self._lock:
            self._fp.flush()

    def close(self) -> None:
        if self._fp is not None:
            with self._lock:
                self._fp.flush()
                self._fp.close()
                self._fp = None

    def __enter__(self) -> "JsonlStreamWriter":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()


@dataclass
class PurchaseAttempt:
    window_index: int
    index: int
    user_id: int
    request_id: str
    reason: str
    elapsed_ms: float
    purchase_no: Optional[str]
    submit_mono_s: float
    complete_mono_s: float = 0.0


def run_segmented_arrivals(
    *,
    windows: Sequence[WindowPlan],
    arrival_rate: int,
    workers: int,
    submit_fn: Callable[[int, int, str], Tuple[str, float, Optional[str]]],
    clock: Callable[[], float] = time.perf_counter,
    sleep_fn: Callable[[float], None] = time.sleep,
    on_window_start: Optional[Callable[[WindowPlan], None]] = None,
    prepare_window_fn: Optional[Callable[[WindowPlan], None]] = None,
    on_window_end: Optional[Callable[[WindowPlan, Dict[str, Any]], None]] = None,
    on_accepted: Optional[Callable[[PurchaseAttempt], None]] = None,
    writer: Optional[JsonlStreamWriter] = None,
) -> Dict[str, Any]:
    """Execute fixed-rate arrivals window-by-window, triggering on_accepted immediately upon request completion
    (never deferred to window end) and pre-staging window sessions outside the timed arrival clock."""
    if workers < 1 or arrival_rate < 1:
        raise ValueError("workers and arrival_rate must be >= 1")
    slots = threading.BoundedSemaphore(workers)
    accept_lock = threading.Lock()
    totals: Counter = Counter()
    missed_total: Counter = Counter()
    latencies_by_reason: Dict[str, List[float]] = {}
    accepted_purchases: Dict[str, Tuple[int, str, int, float]] = {}
    window_summaries: List[Dict[str, Any]] = []
    seen_indices: Set[int] = set()
    session_prepare_ms: List[float] = []

    prefetch_pool = ThreadPoolExecutor(max_workers=1) if prepare_window_fn is not None else None
    prefetch_future = None

    def _prepare_one(win: WindowPlan) -> float:
        assert prepare_window_fn is not None
        t0 = time.perf_counter()
        prepare_window_fn(win)
        return round((time.perf_counter() - t0) * 1000.0, 1)

    try:
        # Pre-stage window 0 BEFORE starting the timed arrival clock so session setup does not stall arrivals.
        if prepare_window_fn is not None and windows:
            session_prepare_ms.append(_prepare_one(windows[0]))

        started = clock()
        total_planned = sum(w.planned_count for w in windows)
        total_sent = 0

        with ThreadPoolExecutor(max_workers=workers) as pool:
            for pos, window in enumerate(windows):
                if prefetch_future is not None:
                    session_prepare_ms.append(prefetch_future.result())
                    prefetch_future = None
                # Kick off next window session pre-staging asynchronously while current window executes.
                if prefetch_pool is not None and (pos + 1) < len(windows):
                    prefetch_future = prefetch_pool.submit(_prepare_one, windows[pos + 1])

                if on_window_start is not None:
                    on_window_start(window)
                if writer is not None:
                    writer.write(
                        "window_start",
                        {
                            "window": window.window_index,
                            "start_s": window.start_s,
                            "end_s": window.end_s,
                            "planned": window.planned_count,
                            "index_start": window.index_start,
                            "index_end": window.index_end,
                        },
                    )
                w_started = clock()
                w_futures = []
                w_missed: Counter = Counter()
                w_responses: Counter = Counter()
                w_latencies: List[float] = []

                def _run_one(w_idx: int, req_idx: int, uid: int, req_key: str, submit_t: float) -> PurchaseAttempt:
                    try:
                        reason, elapsed_ms, purchase_no = submit_fn(req_idx, uid, req_key)
                        complete_t = clock()
                        attempt = PurchaseAttempt(
                            w_idx, req_idx, uid, req_key, reason, elapsed_ms, purchase_no, submit_t, complete_t
                        )
                        if writer is not None:
                            writer.write(
                                "purchase",
                                {
                                    "window": attempt.window_index,
                                    "index": attempt.index,
                                    "user_id": attempt.user_id,
                                    "request_id": attempt.request_id,
                                    "outcome": attempt.reason,
                                    "elapsed_ms": attempt.elapsed_ms,
                                    "purchase_no": attempt.purchase_no,
                                },
                            )
                        if attempt.reason == "accepted" and attempt.purchase_no is not None:
                            with accept_lock:
                                if attempt.purchase_no in accepted_purchases:
                                    raise RuntimeError(f"Distinct requests shared purchase_no {attempt.purchase_no}")
                                accepted_purchases[attempt.purchase_no] = (
                                    attempt.user_id,
                                    attempt.request_id,
                                    attempt.window_index,
                                    attempt.submit_mono_s,
                                )
                            if on_accepted is not None:
                                on_accepted(attempt)
                        return attempt
                    finally:
                        slots.release()

                for req_idx, uid, req_key in window.iter_requests():
                    if req_idx in seen_indices:
                        raise RuntimeError(f"Duplicate scheduled request index {req_idx}")
                    seen_indices.add(req_idx)
                    target = started + req_idx / arrival_rate
                    delay = target - clock()
                    if delay > 0:
                        sleep_fn(delay)
                    now = clock()
                    if now >= target + 1.0 / arrival_rate:
                        w_missed["client_missed_tick"] += 1
                        missed_total["client_missed_tick"] += 1
                        if writer is not None:
                            writer.write(
                                "purchase_skipped",
                                {
                                    "window": window.window_index,
                                    "index": req_idx,
                                    "user_id": uid,
                                    "request_id": req_key,
                                    "reason": "client_missed_tick",
                                },
                            )
                    elif not slots.acquire(blocking=False):
                        w_missed["client_saturated"] += 1
                        missed_total["client_saturated"] += 1
                        if writer is not None:
                            writer.write(
                                "purchase_skipped",
                                {
                                    "window": window.window_index,
                                    "index": req_idx,
                                    "user_id": uid,
                                    "request_id": req_key,
                                    "reason": "client_saturated",
                                },
                            )
                    else:
                        w_futures.append(pool.submit(_run_one, window.window_index, req_idx, uid, req_key, now))

                for fut in w_futures:
                    attempt = fut.result()
                    total_sent += 1
                    w_responses[attempt.reason] += 1
                    totals[attempt.reason] += 1
                    w_latencies.append(attempt.elapsed_ms)
                    latencies_by_reason.setdefault(attempt.reason, []).append(attempt.elapsed_ms)

                w_elapsed = max(0.001, clock() - w_started)
                w_sent = len(w_futures)
                w_not_sent = sum(w_missed.values())
                if w_sent + w_not_sent != window.planned_count:
                    raise RuntimeError(
                        f"Window {window.window_index} accounting mismatch: sent={w_sent}, not_sent={w_not_sent}, planned={window.planned_count}"
                    )
                w_summary = {
                    "window": window.window_index,
                    "start_s": window.start_s,
                    "end_s": window.end_s,
                    "planned": window.planned_count,
                    "sent": w_sent,
                    "not_sent": w_not_sent,
                    "missed": dict(w_missed),
                    "responses": dict(w_responses),
                    "accepted": w_responses["accepted"],
                    "actual_qps": round(w_sent / w_elapsed, 2),
                    "admission_ms": latency_summary(w_latencies),
                }
                window_summaries.append(w_summary)
                if writer is not None:
                    writer.write("window_summary", w_summary)
                    writer.flush()
                if on_window_end is not None:
                    on_window_end(window, w_summary)

        admitted_at = clock()
        total_not_sent = sum(missed_total.values())
        if total_sent + total_not_sent != total_planned:
            raise RuntimeError(f"Total accounting mismatch: sent={total_sent}, not_sent={total_not_sent}, planned={total_planned}")

        return {
            "started_mono_s": started,
            "admitted_mono_s": admitted_at,
            "elapsed_s": round(max(0.0, admitted_at - started), 3),
            "planned": total_planned,
            "sent": total_sent,
            "not_sent": total_not_sent,
            "missed": dict(missed_total),
            "responses": dict(totals),
            "accepted_purchases": accepted_purchases,
            "admission_ms": {reason: latency_summary(vals) for reason, vals in latencies_by_reason.items()},
            "session_prepare_ms": latency_summary(session_prepare_ms),
            "windows": window_summaries,
        }
    finally:
        if prefetch_pool is not None:
            prefetch_pool.shutdown(wait=True)


class LiveLookupScheduler:
    """Independent multi-worker rate-limited live purchase status poller (supports 100-500+ QPS)."""

    def __init__(
        self,
        *,
        qps: int,
        workers: int,
        fetch_fn: Callable[[int, str, str], Tuple[int, Optional[str], Optional[str], str]],
        on_payable: Optional[Callable[[int, str, str, str, float], None]] = None,
        seed: int = 20261229,
        poll_window_s: float = 30.0,
        clock: Callable[[], float] = time.monotonic,
        sleep_fn: Callable[[float], None] = time.sleep,
        writer: Optional[JsonlStreamWriter] = None,
    ):
        if qps < 0 or qps > 500:
            raise ValueError("qps must be in [0, 500]")
        if workers < 1 or workers > 64:
            raise ValueError("workers must be in [1, 64]")
        self.qps = qps
        self.workers = workers
        self.fetch_fn = fetch_fn
        self.on_payable = on_payable
        self.rng = random.Random(seed)
        self.poll_window_s = poll_window_s
        self.clock = clock
        self.sleep_fn = sleep_fn
        self.writer = writer

        self._lock = threading.Lock()
        self._cond = threading.Condition(self._lock)
        self._heap: List[Tuple[float, int, str, str, float, float, int]] = []
        self._stopped = False
        self._next_dispatch_s = 0.0
        self._outcomes: Counter = Counter()
        self._per_sec: Counter = Counter()
        self._delays_ms: List[float] = []
        self._lags_ms: List[float] = []
        self._client_to_payable_ms: List[float] = []
        self._payable_seen: Set[str] = set()
        self._scheduled_items = 0
        self._in_flight = 0
        self._failure = None
        self._pool: Optional[ThreadPoolExecutor] = None
        self._threads: List[threading.Thread] = []

    def start(self) -> None:
        if self.qps <= 0:
            return
        self._stopped = False
        self._threads = []
        for i in range(self.workers):
            t = threading.Thread(target=self._worker_loop, name=f"live-lookup-{i}", daemon=True)
            t.start()
            self._threads.append(t)

    def schedule(self, user_id: int, request_id: str, purchase_no: str, submit_mono_s: Optional[float] = None) -> None:
        if self.qps <= 0:
            return
        now = self.clock()
        submitted = now if submit_mono_s is None else submit_mono_s
        with self._cond:
            if self._stopped:
                return
            jitter = self.rng.uniform(0.3, 0.8)
            heapq.heappush(
                self._heap,
                (now + jitter, user_id, request_id, purchase_no, submitted, now + self.poll_window_s, 0),
            )
            self._scheduled_items += 1
            self._cond.notify()

    def _pop_next_ready(self) -> Optional[Tuple[float, int, str, str, float, float, int]]:
        while True:
            with self._cond:
                if self._stopped:
                    return None
                if not self._heap:
                    self._cond.wait(timeout=0.1)
                    continue
                due, uid, key, pno, submitted, expires, attempt = self._heap[0]
                now = self.clock()
                dispatch_at = max(due, self._next_dispatch_s)
                if now < min(expires, dispatch_at):
                    wait = min(expires, dispatch_at) - now
                    self._cond.wait(timeout=min(wait, 0.1))
                    continue
                heapq.heappop(self._heap)
                if now >= expires:
                    self._outcomes["window_expired"] += 1
                    self._cond.notify_all()
                    continue
                self._next_dispatch_s = max(now, self._next_dispatch_s) + 1.0 / self.qps
                self._in_flight += 1
                return (due, uid, key, pno, submitted, expires, attempt)

    def _worker_loop(self) -> None:
        while True:
            item = self._pop_next_ready()
            if item is None:
                return
            due, uid, key, pno, submitted, expires, attempt = item
            try:
                started = self.clock()
                status, order_status, order_no, retry_after = self.fetch_fn(uid, key, pno)
                finished = self.clock()
                elapsed_ms = round(max(0.0, (finished - started) * 1000.0), 1)
                lag_ms = round(max(0.0, (started - due) * 1000.0), 1)

                notify_payable = False
                c2p_ms: Optional[float] = None
                with self._cond:
                    self._delays_ms.append(elapsed_ms)
                    self._lags_ms.append(lag_ms)
                    self._per_sec[int(started)] += 1
                    self._outcomes[f"http_{status}"] += 1
                    if order_status == "PENDING_PAYMENT" and order_no and pno not in self._payable_seen:
                        self._payable_seen.add(pno)
                        c2p_ms = round(max(0.0, (finished - submitted) * 1000.0), 1)
                        self._client_to_payable_ms.append(c2p_ms)
                        notify_payable = True

                if self.writer is not None:
                    self.writer.write(
                        "live_poll",
                        {
                            "purchase_no": pno,
                            "status": status,
                            "order_status": order_status,
                            "order_no": order_no,
                            "elapsed_ms": elapsed_ms,
                            "lag_ms": lag_ms,
                            "client_to_payable_ms": c2p_ms,
                        },
                    )

                if notify_payable and self.on_payable is not None and order_no is not None:
                    self.on_payable(uid, key, pno, order_no, finished)

                done = order_status in ("PENDING_PAYMENT", "PAID", "CLOSED", "REJECTED") and (
                    order_status != "PENDING_PAYMENT" or order_no is not None
                )
                if not done:
                    ceiling = (1.0, 2.0, 4.0, 5.0)[min(attempt, 3)]
                    with self._cond:
                        if not self._stopped:
                            delay = ceiling * self.rng.uniform(0.5, 1.0)
                            if retry_after and retry_after.isdecimal() and int(retry_after) >= delay:
                                delay = int(retry_after) + self.rng.uniform(0.0, 0.5)
                            next_due = self.clock() + delay
                            if next_due < expires:
                                heapq.heappush(self._heap, (next_due, uid, key, pno, submitted, expires, attempt + 1))
                                self._cond.notify()
                            else:
                                self._outcomes["window_expired"] += 1
            except Exception as exc:
                with self._cond:
                    self._failure = exc
                    self._stopped = True
            finally:
                with self._cond:
                    self._in_flight -= 1
                    self._cond.notify_all()

    def drain_pending(self, timeout_s: float = 35.0) -> bool:
        """Wait until every scheduled accepted purchase finishes polling or expires (prevents last-window drop)."""
        if self.qps <= 0:
            return True
        deadline = self.clock() + max(0.0, timeout_s)
        with self._cond:
            while not self._stopped and (self._heap or self._in_flight > 0):
                remaining = deadline - self.clock()
                if remaining <= 0:
                    return False
                self._cond.wait(timeout=min(remaining, 0.1))
            return not self._heap and self._in_flight == 0

    def stop(self) -> Dict[str, Any]:
        with self._cond:
            self._stopped = True
            self._cond.notify_all()
        for t in self._threads:
            t.join(timeout=5.0)
        self._threads = []
        if self._failure:
            raise RuntimeError("Live polling failed") from self._failure
        return self.summary()

    def summary(self) -> Dict[str, Any]:
        with self._lock:
            return {
                "qps_cap": self.qps,
                "workers": self.workers,
                "scheduled_items": self._scheduled_items,
                "outcomes": dict(self._outcomes),
                "max_queries_per_second": max(self._per_sec.values(), default=0),
                "request_ms": latency_summary(self._delays_ms),
                "client_schedule_delay_ms": latency_summary(self._lags_ms),
                "client_to_payable_ms": latency_summary(self._client_to_payable_ms),
                "payable_observed": len(self._payable_seen),
                "pending_on_stop": len(self._heap),
            }


class TerminalActionPlanner:
    """Deterministic, block-stratified seeded action planner for pay / cancel / natural_expiry proportions."""

    def __init__(self, pay_ratio: float, cancel_ratio: float, natural_expiry_ratio: float, *, seed: int = 20261229):
        if min(pay_ratio, cancel_ratio, natural_expiry_ratio) < 0.0:
            raise ValueError("Action ratios must be non-negative")
        total = pay_ratio + cancel_ratio + natural_expiry_ratio
        if abs(total - 1.0) > 1e-6:
            raise ValueError(f"Action ratios must sum to 1.0 (got {total})")
        self.pay_ratio = pay_ratio
        self.cancel_ratio = cancel_ratio
        self.natural_expiry_ratio = natural_expiry_ratio
        self._rng = random.Random(seed)
        self._block_size = 100
        self._pay_per_block = int(round(pay_ratio * self._block_size))
        self._cancel_per_block = int(round(cancel_ratio * self._block_size))
        self._expiry_per_block = self._block_size - self._pay_per_block - self._cancel_per_block
        if self._expiry_per_block < 0:
            self._cancel_per_block += self._expiry_per_block
            self._expiry_per_block = 0
        self._queue: List[str] = []
        self._lock = threading.Lock()

    def _refill_block(self) -> None:
        block = (
            ["pay"] * self._pay_per_block
            + ["cancel"] * self._cancel_per_block
            + ["natural_expiry"] * self._expiry_per_block
        )
        self._rng.shuffle(block)
        self._queue.extend(block)

    def next_action(self) -> str:
        with self._lock:
            if not self._queue:
                self._refill_block()
            return self._queue.pop()


class TerminalActionScheduler:
    """Independent QPS-capped multi-worker scheduler for simulated payments, active cancellations, and natural expiry."""

    def __init__(
        self,
        *,
        planner: TerminalActionPlanner,
        qps: int,
        workers: int,
        pay_fn: Callable[[int, str, str, str], Tuple[int, float]],
        cancel_fn: Callable[[int, str, str, str], Tuple[int, float]],
        clock: Callable[[], float] = time.monotonic,
        sleep_fn: Callable[[float], None] = time.sleep,
        writer: Optional[JsonlStreamWriter] = None,
    ):
        if qps < 1 or workers < 1:
            raise ValueError("qps and workers must be >= 1")
        self.planner = planner
        self.qps = qps
        self.workers = workers
        self.pay_fn = pay_fn
        self.cancel_fn = cancel_fn
        self.clock = clock
        self.sleep_fn = sleep_fn
        self.writer = writer

        self._lock = threading.Lock()
        self._next_slot_s = 0.0
        self._assigned: Dict[str, str] = {}
        self._order_map: Dict[str, str] = {}
        self._attempted: Counter = Counter()
        self._succeeded: Counter = Counter()
        self._failed: Counter = Counter()
        self._latencies: Dict[str, List[float]] = {"pay": [], "cancel": []}
        self._errors: List[Dict[str, Any]] = []
        self._futures = []
        self._pool: Optional[ThreadPoolExecutor] = None

    def start(self) -> None:
        self._pool = ThreadPoolExecutor(max_workers=self.workers)

    def assign_and_submit(self, user_id: int, request_id: str, purchase_no: str, order_no: str) -> str:
        with self._lock:
            if purchase_no in self._assigned:
                return self._assigned[purchase_no]
            action = self.planner.next_action()
            self._assigned[purchase_no] = action
            self._order_map[purchase_no] = order_no
        if action == "natural_expiry":
            if self.writer is not None:
                self.writer.write(
                    "terminal_assigned",
                    {"purchase_no": purchase_no, "order_no": order_no, "action": "natural_expiry"},
                )
            return action
        if self._pool is None:
            raise RuntimeError("TerminalActionScheduler not started")
        self._futures.append(self._pool.submit(self._execute, action, user_id, request_id, purchase_no, order_no))
        return action

    def _acquire_rate_slot(self) -> None:
        with self._lock:
            now = self.clock()
            target = max(now, self._next_slot_s)
            self._next_slot_s = target + 1.0 / self.qps
        delay = target - now
        if delay > 0:
            self.sleep_fn(delay)

    def _execute(self, action: str, user_id: int, request_id: str, purchase_no: str, order_no: str) -> None:
        self._acquire_rate_slot()
        expected = 200 if action == "pay" else 202
        fn = self.pay_fn if action == "pay" else self.cancel_fn
        status, elapsed_ms = fn(user_id, request_id, purchase_no, order_no)
        ok = status == expected
        with self._lock:
            self._attempted[action] += 1
            self._latencies[action].append(elapsed_ms)
            if ok:
                self._succeeded[action] += 1
            else:
                self._failed[action] += 1
                self._errors.append(
                    {
                        "purchase_no": purchase_no,
                        "order_no": order_no,
                        "action": action,
                        "http_status": status,
                    }
                )
        if self.writer is not None:
            self.writer.write(
                "terminal_action",
                {
                    "purchase_no": purchase_no,
                    "order_no": order_no,
                    "action": action,
                    "http_status": status,
                    "ok": ok,
                    "elapsed_ms": elapsed_ms,
                },
            )

    def drain_and_close(self) -> Dict[str, Any]:
        for fut in self._futures:
            fut.result()
        if self._pool is not None:
            self._pool.shutdown(wait=True)
            self._pool = None
        return self.summary()

    @property
    def assignments(self) -> Dict[str, str]:
        with self._lock:
            return dict(self._assigned)

    def summary(self, *, confirmed_orders_total: Optional[int] = None) -> Dict[str, Any]:
        with self._lock:
            assigned_counts = Counter(self._assigned.values())
            total = len(self._assigned)
            achieved = {
                k: (round(assigned_counts[k] / total, 4) if total else None)
                for k in ("pay", "cancel", "natural_expiry")
            }
            achieved_of_confirmed = None
            unassigned_orders = None
            coverage_ratio = None
            if confirmed_orders_total is not None:
                unassigned_orders = max(0, confirmed_orders_total - total)
                coverage_ratio = round(total / confirmed_orders_total, 4) if confirmed_orders_total > 0 else None
                achieved_of_confirmed = {
                    k: (round(assigned_counts[k] / confirmed_orders_total, 4) if confirmed_orders_total > 0 else None)
                    for k in ("pay", "cancel", "natural_expiry")
                }
            pay_ok = self._succeeded["pay"]
            return {
                "target_ratios": {
                    "pay": self.planner.pay_ratio,
                    "cancel": self.planner.cancel_ratio,
                    "natural_expiry": self.planner.natural_expiry_ratio,
                },
                "assigned_total": total,
                "confirmed_orders_total": confirmed_orders_total,
                "unassigned_orders": unassigned_orders,
                "assigned_coverage_ratio": coverage_ratio,
                "assigned": {k: assigned_counts[k] for k in ("pay", "cancel", "natural_expiry")},
                "achieved_ratios": achieved,
                "achieved_ratios_of_confirmed": achieved_of_confirmed,
                "attempted": {k: self._attempted[k] for k in ("pay", "cancel")},
                "succeeded": {k: self._succeeded[k] for k in ("pay", "cancel")},
                "failed": {k: self._failed[k] for k in ("pay", "cancel")},
                "payment_http_samples": pay_ok,
                "payment_samples": pay_ok,
                "payment_samples_sufficient": pay_ok >= 1000,
                "latency_ms": {k: latency_summary(self._latencies[k]) for k in ("pay", "cancel")},
                "errors_sample": self._errors[:20],
                "error_count": len(self._errors),
            }


@dataclass(frozen=True)
class LedgerRow:
    purchase_no: str
    user_id: str
    request_id: str
    admission_mode: str
    intent_state: str
    intent_reason: str
    reservation_id: Optional[str]
    reservation_status: Optional[str]
    reservation_user_id: Optional[str]
    reservation_order_no: Optional[str]
    reserve_flows: int
    sell_flows: int
    release_flows: int
    order_no: Optional[str]
    order_status: Optional[str]
    order_user_id: Optional[str]
    order_reservation_id: Optional[str]
    order_amount_fen: Optional[int]
    order_credits: Optional[int]
    fulfillment_status: Optional[str]
    payment_status: Optional[str]
    payment_amount_fen: Optional[int]
    grant_count: int
    grant_user_id: Optional[str]
    grant_credits: Optional[int]
    order_create_ms: Optional[int] = None
    reserve_ms: Optional[int] = None
    paid_to_grant_ms: Optional[int] = None
    paid_to_sell_ms: Optional[int] = None
    paid_to_fulfilled_ms: Optional[int] = None
    order_exception_reason: Optional[str] = None
    order_exception_status: Optional[str] = None


def verify_segmented_ledger(
    *,
    expected_mode: str,
    stock_total: int,
    available_stock: int,
    accepted_purchases: Dict[str, Tuple[int, str, int, float]],
    terminal_assignments: Dict[str, str],
    chunk_iter: Iterable[Sequence[LedgerRow]],
    require_natural_expiry_converged: bool = False,
    require_all_orders_assigned: Optional[bool] = None,
    writer: Optional[JsonlStreamWriter] = None,
) -> Dict[str, Any]:
    """Verify per-purchase cross-system consistency, stock conservation, per-order fulfillment latency,
    late-payment anomalies, terminal coverage, and natural-expiry convergence in chunks."""
    if require_all_orders_assigned is None:
        require_all_orders_assigned = bool(terminal_assignments) or require_natural_expiry_converged

    seen_purchases: Set[str] = set()
    seen_reservations: Dict[str, str] = {}
    anomalies: List[Dict[str, Any]] = []

    reserved_count = 0
    sold_count = 0
    released_count = 0
    total_reserve_flows = 0
    total_sell_flows = 0
    total_release_flows = 0
    confirmed_orders = 0
    assigned_orders_count = 0
    unassigned_orders_count = 0
    unassigned_orders_sample: List[str] = []
    unresolved_intents_count = 0
    rejected_intents: Counter = Counter()
    order_states: Counter = Counter()
    order_create_delays: List[int] = []
    reserve_delays: List[int] = []
    paid_to_grant_delays: List[int] = []
    paid_to_sell_delays: List[int] = []
    paid_to_fulfilled_delays: List[int] = []
    paid_orders_count = 0
    paid_and_granted_count = 0
    paid_ungranted_count = 0
    paid_unfulfilled_count = 0
    late_payment_after_close_count = 0

    natural_expiry_assigned = 0
    natural_expiry_closed_released = 0
    natural_expiry_still_pending = 0
    natural_expiry_unexpected: List[str] = []

    chunks_checked = 0
    rows_checked = 0

    for chunk in chunk_iter:
        chunks_checked += 1
        chunk_anomalies = 0
        for row in chunk:
            rows_checked += 1
            pno = row.purchase_no
            if pno in seen_purchases:
                anomalies.append({"purchase_no": pno, "error": "DUPLICATE_PURCHASE_IN_LEDGER"})
                chunk_anomalies += 1
                continue
            seen_purchases.add(pno)

            if pno in accepted_purchases:
                exp_user, exp_key, _, _ = accepted_purchases[pno]
                if row.user_id != str(exp_user) or row.request_id != exp_key or row.admission_mode != expected_mode:
                    anomalies.append({"purchase_no": pno, "error": "ACCEPTED_IDENTITY_MISMATCH"})
                    chunk_anomalies += 1

            # Mode-specific intent & complete disposition invariants (prevents Counterexample 1 false PASS)
            if row.intent_state == "REJECTED":
                rejected_intents[row.intent_reason] += 1
                if (
                    row.reservation_id is not None
                    or row.reservation_status not in (None, "-")
                    or row.order_no not in (None, "-")
                    or row.payment_status not in (None, "-")
                    or row.grant_count > 0
                ):
                    anomalies.append({"purchase_no": pno, "error": "REJECTED_HAS_RESERVATION_OR_ORDER"})
                    chunk_anomalies += 1
                continue

            if expected_mode == "REDIS_MQ":
                if row.intent_state == "CONFIRMED":
                    if row.reservation_id is None:
                        anomalies.append({"purchase_no": pno, "error": "CONFIRMED_MISSING_RESERVATION"})
                        chunk_anomalies += 1
                    if not row.order_no:
                        anomalies.append({"purchase_no": pno, "error": "CONFIRMED_MISSING_ORDER"})
                        chunk_anomalies += 1
                elif row.intent_state == "QUEUED":
                    unresolved_intents_count += 1
                    anomalies.append({"purchase_no": pno, "error": "INTENT_STILL_QUEUED"})
                    chunk_anomalies += 1
                else:
                    unresolved_intents_count += 1
                    anomalies.append(
                        {"purchase_no": pno, "error": "INVALID_OR_MISSING_INTENT_STATE", "intent_state": row.intent_state}
                    )
                    chunk_anomalies += 1
            else:
                if row.reservation_id is None:
                    anomalies.append({"purchase_no": pno, "error": "ACCEPTED_MISSING_RESERVATION"})
                    chunk_anomalies += 1
                if not row.order_no:
                    anomalies.append({"purchase_no": pno, "error": "ACCEPTED_MISSING_ORDER"})
                    chunk_anomalies += 1

            if row.reservation_id is not None and not row.order_no:
                anomalies.append({"purchase_no": pno, "error": "RESERVATION_MISSING_ORDER"})
                chunk_anomalies += 1
            if row.order_no and row.reservation_id is None:
                anomalies.append({"purchase_no": pno, "error": "ORDER_MISSING_RESERVATION"})
                chunk_anomalies += 1

            if row.reservation_id:
                prev_pno = seen_reservations.get(row.reservation_id)
                if prev_pno is not None and prev_pno != pno:
                    anomalies.append({"purchase_no": pno, "error": "DUPLICATE_RESERVATION_BINDING", "other": prev_pno})
                    chunk_anomalies += 1
                seen_reservations[row.reservation_id] = pno

            if row.reservation_status == "RESERVED":
                reserved_count += 1
            elif row.reservation_status == "SOLD":
                sold_count += 1
            elif row.reservation_status == "RELEASED":
                released_count += 1
            elif row.reservation_id is not None:
                anomalies.append({"purchase_no": pno, "error": "INVALID_RESERVATION_STATUS", "status": row.reservation_status})
                chunk_anomalies += 1

            total_reserve_flows += row.reserve_flows
            total_sell_flows += row.sell_flows
            total_release_flows += row.release_flows

            if row.reservation_id is not None:
                if row.reserve_flows != 1:
                    anomalies.append({"purchase_no": pno, "error": "BAD_RESERVE_FLOW_COUNT", "count": row.reserve_flows})
                    chunk_anomalies += 1
                if row.sell_flows + row.release_flows > 1:
                    anomalies.append({"purchase_no": pno, "error": "DOUBLE_TERMINAL_STOCK_FLOW"})
                    chunk_anomalies += 1
                if row.reservation_user_id is not None and row.reservation_user_id != row.user_id:
                    anomalies.append({"purchase_no": pno, "error": "RESERVATION_USER_MISMATCH"})
                    chunk_anomalies += 1
                if row.reservation_status == "SOLD" and row.sell_flows != 1:
                    anomalies.append({"purchase_no": pno, "error": "SOLD_MISSING_SELL_FLOW"})
                    chunk_anomalies += 1
                if row.reservation_status == "RELEASED" and row.release_flows != 1:
                    anomalies.append({"purchase_no": pno, "error": "RELEASED_MISSING_RELEASE_FLOW"})
                    chunk_anomalies += 1

            if row.order_no:
                confirmed_orders += 1
                order_states[row.order_status or "UNKNOWN"] += 1
                if row.order_create_ms is not None:
                    order_create_delays.append(row.order_create_ms)
                if row.reserve_ms is not None:
                    reserve_delays.append(row.reserve_ms)
                if row.order_user_id != row.user_id:
                    anomalies.append({"purchase_no": pno, "error": "ORDER_USER_MISMATCH"})
                    chunk_anomalies += 1
                if row.order_reservation_id != row.reservation_id:
                    anomalies.append({"purchase_no": pno, "error": "ORDER_RESERVATION_MISMATCH"})
                    chunk_anomalies += 1
                if row.reservation_order_no is not None and row.reservation_order_no != row.order_no:
                    anomalies.append({"purchase_no": pno, "error": "RESERVATION_ORDER_NO_MISMATCH"})
                    chunk_anomalies += 1
                if row.order_status == "CLOSED" and row.reservation_status != "RELEASED":
                    anomalies.append(
                        {"purchase_no": pno, "error": "CLOSED_RESERVATION_NOT_RELEASED", "reservation_status": row.reservation_status}
                    )
                    chunk_anomalies += 1
                if row.order_status in ("PENDING_PAYMENT", "CLOSING") and row.reservation_status != "RESERVED":
                    anomalies.append(
                        {"purchase_no": pno, "error": "PENDING_RESERVATION_NOT_RESERVED", "reservation_status": row.reservation_status}
                    )
                    chunk_anomalies += 1

            # Payment & grant integrity checks (including Counterexample 3: PAID payment on CLOSED/non-PAID order!)
            if row.payment_status == "PAID" and row.order_status != "PAID":
                if row.order_status == "CLOSED":
                    late_payment_after_close_count += 1
                    anomalies.append(
                        {
                            "purchase_no": pno,
                            "error": "LATE_PAYMENT_AFTER_CLOSE",
                            "order_status": row.order_status,
                            "reservation_status": row.reservation_status,
                            "grant_count": row.grant_count,
                            "order_exception_reason": row.order_exception_reason,
                            "order_exception_status": row.order_exception_status,
                        }
                    )
                else:
                    anomalies.append(
                        {
                            "purchase_no": pno,
                            "error": "PAYMENT_PAID_ORDER_NOT_PAID",
                            "order_status": row.order_status,
                        }
                    )
                chunk_anomalies += 1

            if row.order_status == "PAID":
                paid_orders_count += 1
                if row.payment_status != "PAID" or row.payment_amount_fen != row.order_amount_fen:
                    anomalies.append({"purchase_no": pno, "error": "PAID_PAYMENT_MISMATCH"})
                    chunk_anomalies += 1
                if row.grant_count != 1 or row.grant_user_id != row.user_id or row.grant_credits != row.order_credits:
                    paid_ungranted_count += 1
                    anomalies.append({"purchase_no": pno, "error": "PAID_GRANT_MISMATCH"})
                    chunk_anomalies += 1
                else:
                    paid_and_granted_count += 1
                    if row.paid_to_grant_ms is not None:
                        paid_to_grant_delays.append(row.paid_to_grant_ms)
                if row.fulfillment_status != "GRANTED":
                    paid_unfulfilled_count += 1
                if row.paid_to_sell_ms is not None:
                    paid_to_sell_delays.append(row.paid_to_sell_ms)
                if row.paid_to_fulfilled_ms is not None:
                    paid_to_fulfilled_delays.append(row.paid_to_fulfilled_ms)
                if row.reservation_status != "SOLD":
                    anomalies.append({"purchase_no": pno, "error": "PAID_RESERVATION_NOT_SOLD"})
                    chunk_anomalies += 1
            elif row.grant_count > 0:
                anomalies.append({"purchase_no": pno, "error": "UNPAID_ORDER_HAS_GRANT", "status": row.order_status})
                chunk_anomalies += 1

            # Assigned terminal action & complete coverage / natural-expiry convergence checks (Counterexample 2!)
            assigned = terminal_assignments.get(pno)
            if row.order_no:
                if assigned is not None:
                    assigned_orders_count += 1
                else:
                    unassigned_orders_count += 1
                    if len(unassigned_orders_sample) < 20:
                        unassigned_orders_sample.append(pno)
                    if require_all_orders_assigned:
                        anomalies.append(
                            {
                                "purchase_no": pno,
                                "error": "CONFIRMED_ORDER_UNASSIGNED_TERMINAL_ACTION",
                                "order_status": row.order_status,
                                "reservation_status": row.reservation_status,
                            }
                        )
                        chunk_anomalies += 1
                    if require_natural_expiry_converged and (
                        row.order_status in ("PENDING_PAYMENT", "CLOSING") or row.reservation_status == "RESERVED"
                    ):
                        anomalies.append(
                            {
                                "purchase_no": pno,
                                "error": "UNASSIGNED_ORDER_NOT_CONVERGED",
                                "order_status": row.order_status,
                                "reservation_status": row.reservation_status,
                            }
                        )
                        chunk_anomalies += 1

            if assigned == "pay":
                if row.order_status != "PAID" or row.fulfillment_status != "GRANTED" or row.reservation_status != "SOLD":
                    anomalies.append({"purchase_no": pno, "error": "ASSIGNED_PAY_NOT_CONVERGED", "status": row.order_status})
                    chunk_anomalies += 1
            elif assigned == "cancel":
                if row.order_status != "CLOSED" or row.reservation_status != "RELEASED" or row.grant_count != 0:
                    anomalies.append({"purchase_no": pno, "error": "ASSIGNED_CANCEL_NOT_CONVERGED", "status": row.order_status})
                    chunk_anomalies += 1
            elif assigned == "natural_expiry":
                natural_expiry_assigned += 1
                if row.order_status == "CLOSED" and row.reservation_status == "RELEASED" and row.grant_count == 0:
                    natural_expiry_closed_released += 1
                elif row.order_status in ("PENDING_PAYMENT", "CLOSING") and row.reservation_status == "RESERVED" and row.grant_count == 0:
                    natural_expiry_still_pending += 1
                    if require_natural_expiry_converged:
                        anomalies.append({"purchase_no": pno, "error": "NATURAL_EXPIRY_STILL_PENDING", "status": row.order_status})
                        chunk_anomalies += 1
                else:
                    natural_expiry_unexpected.append(pno)
                    anomalies.append(
                        {
                            "purchase_no": pno,
                            "error": "NATURAL_EXPIRY_INVALID_STATE",
                            "order_status": row.order_status,
                            "reservation_status": row.reservation_status,
                            "grant_count": row.grant_count,
                        }
                    )
                    chunk_anomalies += 1

        if writer is not None:
            writer.write("ledger_chunk", {"chunk": chunks_checked, "rows": len(chunk), "anomalies": chunk_anomalies})

    # Verify every 202 accepted purchase exists in DB
    missing_accepted = sorted(set(accepted_purchases.keys()) - seen_purchases)
    for pno in missing_accepted:
        anomalies.append({"purchase_no": pno, "error": "ACCEPTED_MISSING_FROM_DB"})

    # Global stock conservation equations (Section 9.4)
    stock_state_ok = (available_stock >= 0) and (available_stock + reserved_count + sold_count == stock_total)
    stock_flow_ok = available_stock == (stock_total - total_reserve_flows + total_release_flows)
    if not stock_state_ok:
        anomalies.append(
            {
                "error": "STOCK_STATE_CONSERVATION_FAILED",
                "total": stock_total,
                "available": available_stock,
                "reserved": reserved_count,
                "sold": sold_count,
            }
        )
    if not stock_flow_ok:
        anomalies.append(
            {
                "error": "STOCK_FLOW_CONSERVATION_FAILED",
                "total": stock_total,
                "available": available_stock,
                "reserve_flows": total_reserve_flows,
                "release_flows": total_release_flows,
            }
        )

    paid_to_grant_summary = latency_summary(paid_to_grant_delays)
    paid_to_sell_summary = latency_summary(paid_to_sell_delays)
    paid_to_fulfilled_summary = latency_summary(paid_to_fulfilled_delays)

    return {
        "ok": len(anomalies) == 0,
        "chunks_checked": chunks_checked,
        "rows_checked": rows_checked,
        "missing_accepted_count": len(missing_accepted),
        "orders_confirmed": confirmed_orders,
        "order_states": dict(order_states),
        "queue_rejections": dict(rejected_intents),
        "coverage": {
            "confirmed_orders": confirmed_orders,
            "assigned_orders": assigned_orders_count,
            "unassigned_orders": unassigned_orders_count,
            "unassigned_sample": unassigned_orders_sample,
            "unresolved_intents": unresolved_intents_count,
            "require_all_orders_assigned": require_all_orders_assigned,
        },
        "inventory": {
            "total": stock_total,
            "remaining": available_stock,
            "reserved": reserved_count,
            "sold": sold_count,
            "released": released_count,
            "reserve_flows": total_reserve_flows,
            "sell_flows": total_sell_flows,
            "release_flows": total_release_flows,
            "stock_state_conserved": stock_state_ok,
            "stock_flow_conserved": stock_flow_ok,
        },
        "fulfillment": {
            "paid_orders": paid_orders_count,
            "paid_and_granted": paid_and_granted_count,
            "paid_ungranted": paid_ungranted_count,
            "paid_unfulfilled": paid_unfulfilled_count,
            "payment_samples_sufficient": paid_and_granted_count >= 1000,
            "paid_to_grant_ms": paid_to_grant_summary,
            "paid_to_sell_ms": paid_to_sell_summary,
            "paid_to_fulfilled_ms": paid_to_fulfilled_summary,
            "paid_to_grant_p99_within_3s": (
                paid_to_grant_summary["p99"] <= 3000.0
                if paid_to_grant_summary["p99"] is not None
                else None
            ),
            "late_payment_after_close_count": late_payment_after_close_count,
        },
        "natural_expiry": {
            "assigned": natural_expiry_assigned,
            "closed_released": natural_expiry_closed_released,
            "still_pending": natural_expiry_still_pending,
            "unexpected_count": len(natural_expiry_unexpected),
            "unexpected_sample": natural_expiry_unexpected[:20],
            "required_converged": require_natural_expiry_converged,
        },
        "order_create_ms": latency_summary(order_create_delays),
        "reservation_ms": latency_summary(reserve_delays),
        "anomaly_count": len(anomalies),
        "anomalies_sample": anomalies[:30],
    }
