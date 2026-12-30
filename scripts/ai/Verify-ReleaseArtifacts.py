#!/usr/bin/env python3
"""V9.2 Pre-H Release Artifact Builder & Bytecode / Embedded-Lib / Zero-Fault-Leak Verifier.

Replaces the broken `mvn -pl lingcanvas-ai -am package -DskipTests` aggregator command (which built 0 JARs
on a clean tree and left stale Order/Pay JARs in dirty workspaces) with an explicit multi-module build and
strict verification of:
1. All 10 expected runtime & framework JARs (7 AI + 3 Server) exist and are non-empty.
2. Zero fault-injection classes in every JAR and every nested BOOT-INF/lib/*.jar.
3. Embedded framework libraries (trade / outbox / rocketmq) inside every Spring Boot service JAR match the
   freshly built framework JARs class-for-class.
4. Variant-specific bytecode features match (--variant benchmark-a | control-b-only | candidate-b).
5. Deterministic business-class & Lua content digest (`classes_sha256`) plus full archive SHA-256.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from typing import Any, Dict, List, Optional, Sequence, Tuple
import zipfile


ROOT = Path(__file__).resolve().parents[2]

BUILD_TARGET_MODULES: Sequence[str] = (
    ":lingcanvas-gateway-service",
    ":lingcanvas-base-data-service",
    ":lingcanvas-user-service",
    ":lingcanvas-ai-campaign-service",
    ":lingcanvas-ai-order-service",
    ":lingcanvas-ai-pay-service",
    ":lingcanvas-ai-creation-service",
)

EXPECTED_JARS: Sequence[Tuple[str, str, str]] = (
    ("campaign", "service", "lingcanvas-ai/lingcanvas-ai-campaign-service/target/lingcanvas-ai-campaign-service-0.0.1-SNAPSHOT.jar"),
    ("order", "service", "lingcanvas-ai/lingcanvas-ai-order-service/target/lingcanvas-ai-order-service-0.0.1-SNAPSHOT.jar"),
    ("pay", "service", "lingcanvas-ai/lingcanvas-ai-pay-service/target/lingcanvas-ai-pay-service-0.0.1-SNAPSHOT.jar"),
    ("creation", "service", "lingcanvas-ai/lingcanvas-ai-creation-service/target/lingcanvas-ai-creation-service-0.0.1-SNAPSHOT.jar"),
    ("trade", "library", "lingcanvas-ai/lingcanvas-ai-trade/target/lingcanvas-ai-trade-0.0.1-SNAPSHOT.jar"),
    ("outbox", "library", "lingcanvas-ai/lingcanvas-outbox-framework/target/lingcanvas-outbox-framework-0.0.1-SNAPSHOT.jar"),
    ("rocketmq", "library", "lingcanvas-ai/lingcanvas-rocketmq-framework/target/lingcanvas-rocketmq-framework-0.0.1-SNAPSHOT.jar"),
    ("gateway", "service", "lingcanvas-server/lingcanvas-gateway-service/target/lingcanvas-gateway-service-0.0.1-SNAPSHOT.jar"),
    ("base-data", "service", "lingcanvas-server/lingcanvas-base-data-service/target/lingcanvas-base-data-service-0.0.1-SNAPSHOT.jar"),
    ("user", "service", "lingcanvas-server/lingcanvas-user-service/target/lingcanvas-user-service-0.0.1-SNAPSHOT.jar"),
)

EMBEDDED_FRAMEWORK_LIBS: Dict[str, str] = {
    "trade": "lingcanvas-ai-trade-0.0.1-SNAPSHOT.jar",
    "outbox": "lingcanvas-outbox-framework-0.0.1-SNAPSHOT.jar",
    "rocketmq": "lingcanvas-rocketmq-framework-0.0.1-SNAPSHOT.jar",
}

FORBIDDEN_FAULT_PATTERN = re.compile(
    r"(FaultInjection|IsolatedFault|FileBackedMessage|ThirtyOrderFixture)",
    re.IGNORECASE,
)

# Per-variant bytecode invariants: (module_key, required_class_substrings, required_utf8_markers, forbidden_class_or_marker_substrings)
VARIANT_INVARIANTS: Dict[str, Sequence[Tuple[str, Sequence[str], Sequence[str], Sequence[str]]]] = {
    "candidate-b": (
        (
            "campaign",
            ("CampaignConfirmationExceptions.class", "ConfirmationFailureClassifier.class"),
            ("batch-lookup-v2", "ai.campaign.redis.released.mappings.max", "tx.outcome.unknown", "rollback.first.impact"),
            (),
        ),
        (
            "order",
            (),
            ("batch-lookup-v2", "ai.order.paid.to.fulfilled", "PENDING_RECEIPT_VERIFICATION"),
            (),
        ),
        (
            "pay",
            (),
            ("ai.pay.stage",),
            (),
        ),
        (
            "creation",
            ("ReconciliationFacts.class",),
            ("ReconciliationReservations", "PAYMENT_AFTER_CLOSE"),
            (),
        ),
        (
            "trade",
            ("Trade$BatchOrderItem.class", "ReconciliationReservations.class"),
            (),
            (),
        ),
    ),
    "control-b-only": (
        (
            "campaign",
            ("CampaignConfirmationExceptions.class", "ConfirmationFailureClassifier.class"),
            (),
            ("batch-lookup-v2",),
        ),
        (
            "order",
            (),
            (),
            ("batch-lookup-v2",),
        ),
    ),
    "benchmark-a": (
        (
            "campaign",
            (),
            (),
            ("CampaignConfirmationExceptions.class", "ConfirmationFailureClassifier.class", "batch-lookup-v2"),
        ),
        (
            "order",
            (),
            (),
            ("batch-lookup-v2",),
        ),
    ),
}


def build_maven_command(
    *,
    clean: bool = False,
    offline: bool = False,
    threads: Optional[str] = None,
    maven_bin: Optional[str] = None,
) -> List[str]:
    exe = maven_bin or ("mvn.cmd" if os.name == "nt" else "mvn")
    cmd = [exe]
    if offline:
        cmd.append("-o")
    cmd.append("-Pai")
    if threads:
        cmd.extend(["-T", str(threads)])
    cmd.extend(["-pl", ",".join(BUILD_TARGET_MODULES), "-am"])
    if clean:
        cmd.append("clean")
    cmd.extend(["package", "-DskipTests"])
    return cmd


def _file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest().upper()


def _class_digest_map_from_zip(zf: zipfile.ZipFile, *, prefix: str = "") -> Dict[str, str]:
    result: Dict[str, str] = {}
    for info in zf.infolist():
        if info.is_dir():
            continue
        name = info.filename
        if prefix and not name.startswith(prefix):
            continue
        rel = name[len(prefix):] if prefix else name
        if rel.endswith(".class") or rel.endswith(".lua") or rel.endswith(".yml"):
            if rel.startswith("com/lingcanvas/") or rel.endswith(".lua") or rel == "application.yml":
                result[rel] = hashlib.sha256(zf.read(info)).hexdigest()
    return result


def _canonical_map_sha256(digest_map: Dict[str, str]) -> str:
    h = hashlib.sha256()
    for rel in sorted(digest_map):
        h.update(rel.encode("utf-8"))
        h.update(b"=")
        h.update(digest_map[rel].encode("ascii"))
        h.update(b"\n")
    return h.hexdigest().upper()


def _scan_zip_for_fault_leaks(zf: zipfile.ZipFile, label: str) -> List[str]:
    leaks: List[str] = []
    for info in zf.infolist():
        if info.is_dir():
            continue
        if FORBIDDEN_FAULT_PATTERN.search(info.filename):
            leaks.append(f"{label}:{info.filename}")
        if info.filename.startswith("BOOT-INF/lib/") and info.filename.endswith(".jar"):
            raw = zf.read(info)
            with zipfile.ZipFile(io.BytesIO(raw)) as nested:
                for ninfo in nested.infolist():
                    if not ninfo.is_dir() and FORBIDDEN_FAULT_PATTERN.search(ninfo.filename):
                        leaks.append(f"{label}!{info.filename}:{ninfo.filename}")
    return leaks


def _collect_business_entries_and_bytes(zf: zipfile.ZipFile, kind: str) -> Tuple[List[str], bytes]:
    prefix = "BOOT-INF/classes/" if kind == "service" else ""
    names: List[str] = []
    chunks: List[bytes] = []
    for info in zf.infolist():
        if info.is_dir():
            continue
        if prefix and not info.filename.startswith(prefix):
            continue
        rel = info.filename[len(prefix):] if prefix else info.filename
        if rel.endswith(".class") or rel.endswith(".lua"):
            names.append(rel)
            chunks.append(zf.read(info))
    return names, b"\n".join(chunks)


def verify_artifacts(
    worktree_dir: Path,
    *,
    variant: str = "candidate-b",
) -> Dict[str, Any]:
    if variant not in VARIANT_INVARIANTS:
        raise ValueError(f"Unsupported variant '{variant}'; expected one of {sorted(VARIANT_INVARIANTS)}")

    worktree_dir = worktree_dir.resolve()
    violations: List[str] = []
    artifacts: Dict[str, Dict[str, Any]] = {}
    framework_class_maps: Dict[str, Dict[str, str]] = {}

    # Pass 1: verify presence, size, fault-leak scan, and build class digest maps
    for mod_key, kind, rel_path in EXPECTED_JARS:
        jar_path = worktree_dir / rel_path
        if not jar_path.is_file() or jar_path.stat().st_size == 0:
            violations.append(f"MISSING_ARTIFACT:{mod_key}:{rel_path}")
            continue

        with zipfile.ZipFile(jar_path, "r") as zf:
            leaks = _scan_zip_for_fault_leaks(zf, jar_path.name)
            for leak in leaks:
                violations.append(f"FAULT_INJECTION_CLASS_LEAK:{leak}")

            prefix = "BOOT-INF/classes/" if kind == "service" else ""
            class_map = _class_digest_map_from_zip(zf, prefix=prefix)
            if not class_map:
                violations.append(f"EMPTY_BUSINESS_CLASSES:{mod_key}:{jar_path.name}")
            if kind == "library":
                framework_class_maps[mod_key] = class_map

            artifacts[mod_key] = {
                "module": mod_key,
                "kind": kind,
                "rel_path": rel_path,
                "jar_name": jar_path.name,
                "size_bytes": jar_path.stat().st_size,
                "sha256": _file_sha256(jar_path),
                "classes_sha256": _canonical_map_sha256(class_map),
                "business_file_count": len(class_map),
                "fault_leaks": len(leaks),
                "embedded_libs_checked": [],
            }

    # Pass 2: verify embedded framework libs inside Spring Boot service fat JARs match built library JARs
    for mod_key, kind, rel_path in EXPECTED_JARS:
        if kind != "service" or mod_key not in artifacts:
            continue
        jar_path = worktree_dir / rel_path
        with zipfile.ZipFile(jar_path, "r") as zf:
            for lib_key, lib_jar_name in EMBEDDED_FRAMEWORK_LIBS.items():
                embedded_entry = f"BOOT-INF/lib/{lib_jar_name}"
                if embedded_entry not in zf.namelist():
                    continue
                if lib_key not in framework_class_maps:
                    violations.append(f"MISSING_REFERENCE_LIBRARY:{lib_key}_for_{mod_key}")
                    continue
                raw = zf.read(embedded_entry)
                with zipfile.ZipFile(io.BytesIO(raw)) as nested:
                    embedded_map = _class_digest_map_from_zip(nested, prefix="")
                expected_map = framework_class_maps[lib_key]
                diff_keys = sorted(
                    k for k in (set(embedded_map) | set(expected_map))
                    if embedded_map.get(k) != expected_map.get(k)
                )
                artifacts[mod_key]["embedded_libs_checked"].append(
                    {
                        "library": lib_key,
                        "classes_sha256": _canonical_map_sha256(embedded_map),
                        "matches_built_lib": len(diff_keys) == 0,
                        "diff_count": len(diff_keys),
                    }
                )
                if diff_keys:
                    violations.append(
                        f"STALE_EMBEDDED_LIBRARY:{mod_key}!{lib_jar_name} differs in {len(diff_keys)} class(es): {','.join(diff_keys[:5])}"
                    )

    # Pass 3: verify variant-specific bytecode feature markers
    for mod_key, req_classes, req_markers, forbidden_items in VARIANT_INVARIANTS[variant]:
        if mod_key not in artifacts:
            continue
        info = artifacts[mod_key]
        jar_path = worktree_dir / info["rel_path"]
        with zipfile.ZipFile(jar_path, "r") as zf:
            names, raw_bytes = _collect_business_entries_and_bytes(zf, info["kind"])
            for req_cls in req_classes:
                if not any(req_cls in n for n in names):
                    violations.append(f"VARIANT_MISSING_CLASS:{variant}:{mod_key}:{req_cls}")
            for req_m in req_markers:
                if req_m.encode("utf-8") not in raw_bytes:
                    violations.append(f"VARIANT_MISSING_MARKER:{variant}:{mod_key}:{req_m}")
            for forb in forbidden_items:
                if any(forb in n for n in names) or forb.encode("utf-8") in raw_bytes:
                    violations.append(f"VARIANT_FORBIDDEN_FEATURE:{variant}:{mod_key}:{forb}")

    git_head = None
    try:
        git_head = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=worktree_dir, stderr=subprocess.DEVNULL
        ).decode("utf-8").strip()
    except Exception:
        git_head = None

    return {
        "ok": len(violations) == 0,
        "variant": variant,
        "worktree": str(worktree_dir),
        "git_head": git_head,
        "expected_jar_count": len(EXPECTED_JARS),
        "verified_jar_count": len(artifacts),
        "violation_count": len(violations),
        "violations": violations,
        "artifacts": artifacts,
        "checked_at_utc": datetime.now(timezone.utc).isoformat(),
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--worktree", type=Path, default=ROOT, help="Target clean worktree or workspace root")
    parser.add_argument("--variant", choices=sorted(VARIANT_INVARIANTS), default="candidate-b")
    parser.add_argument("--build", action="store_true", help="Run explicit multi-module Maven build before verification")
    parser.add_argument("--clean", action="store_true", help="Include Maven clean goal (used with --build)")
    parser.add_argument("--offline", action="store_true", help="Pass -o to Maven (used with --build)")
    parser.add_argument("--threads", default=None, help="Optional Maven -T thread count (e.g. 3)")
    parser.add_argument("--out", type=Path, help="Optional JSON manifest output path")
    args = parser.parse_args(argv)

    worktree = args.worktree.resolve()
    if args.build:
        cmd = build_maven_command(clean=args.clean, offline=args.offline, threads=args.threads)
        print(f"Running Maven build in {worktree}: {' '.join(cmd)}", file=sys.stderr, flush=True)
        proc = subprocess.run(cmd, cwd=worktree)
        if proc.returncode != 0:
            print(f"Maven build failed with exit code {proc.returncode}", file=sys.stderr)
            return proc.returncode

    report = verify_artifacts(worktree, variant=args.variant)
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out is not None:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0 if report["ok"] else 2


if __name__ == "__main__":
    raise SystemExit(main())
