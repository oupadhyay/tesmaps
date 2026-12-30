#!/usr/bin/env python3
"""Unified frozen performance benchmark runner for tesmaps across Android/JVM, Rust QUIC, and Web."""

import argparse
import html
import json
import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAVA21 = "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"


def run_cmd(cmd: list[str], cwd: Path, env: dict[str, str] | None = None) -> tuple[int, str]:
    merged = os.environ.copy()
    if env:
        merged.update(env)
    proc = subprocess.run(
        cmd,
        cwd=str(cwd),
        env=merged,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    return proc.returncode, proc.stdout


def extract_bench_json(output: str) -> dict[str, dict]:
    results = {}
    for line in output.splitlines():
        idx = line.find("BENCH_JSON:")
        if idx >= 0:
            raw = line[idx + len("BENCH_JSON:") :].strip()
            try:
                obj = json.loads(raw)
                suite = obj.get("suite")
                if suite:
                    results[suite] = obj
            except json.JSONDecodeError:
                pass
    return results


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", choices=["all", "android", "rust", "web"], default="all")
    ap.add_argument("--out", type=Path, default=None)
    ap.add_argument("--compare", type=Path, default=None)
    args = ap.parse_args()

    all_results: dict[str, dict] = {}
    failures: list[str] = []

    if args.only in ("all", "web"):
        print("[bench] running web benchmarks...", flush=True)
        rc, out = run_cmd(
            ["pnpm", "exec", "vitest", "run", "src/perf/bench.test.ts"],
            cwd=ROOT / "web",
            env={"TESMAPS_BENCH": "1"},
        )
        all_results.update(extract_bench_json(out))
        if rc != 0:
            failures.append(f"web exited {rc}\n{out[-1500:]}")

    if args.only in ("all", "rust"):
        print("[bench] running rust QUIC benchmarks (release)...", flush=True)
        rc, out = run_cmd(
            ["cargo", "test", "--release", "-p", "tesmaps-wt", "--test", "perf_bench", "--", "--nocapture"],
            cwd=ROOT / "native" / "tesmaps-wt",
            env={"TESMAPS_BENCH": "1"},
        )
        all_results.update(extract_bench_json(out))
        if rc != 0:
            failures.append(f"rust exited {rc}\n{out[-1500:]}")

    if args.only in ("all", "android"):
        print("[bench] running Android/JVM benchmarks...", flush=True)
        env = {"TESMAPS_BENCH": "1"}
        if Path(JAVA21).exists():
            env["JAVA_HOME"] = JAVA21
        rc, out = run_cmd(
            [
                "./gradlew",
                ":core-aap:test",
                ":core-protocol:test",
                ":core-telemetry:testDebugUnitTest",
                ":app:testDebugUnitTest",
                "--tests",
                "*PerfBenchmark",
                "--rerun-tasks",
                "--no-daemon",
            ],
            cwd=ROOT,
            env=env,
        )
        all_results.update(extract_bench_json(out))
        for xml in ROOT.glob("android/**/build/test-results/**/TEST-*PerfBenchmark.xml"):
            all_results.update(extract_bench_json(html.unescape(xml.read_text(errors="replace"))))
        if rc != 0:
            failures.append(f"android exited {rc}\n{out[-2000:]}")

    print("\n=== BENCHMARK RESULTS ===")
    for suite in sorted(all_results):
        print(f"  {suite}: {json.dumps(all_results[suite])}")

    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(all_results, indent=2) + "\n")
        print(f"\nSaved to {args.out}")

    if args.compare and args.compare.exists():
        base = json.loads(args.compare.read_text())
        print("\n=== COMPARISON VS BASELINE ===")
        for suite in sorted(all_results):
            if suite not in base:
                continue
            print(f"\n[{suite}]")
            for k, v in all_results[suite].items():
                if k == "suite" or not isinstance(v, (int, float)):
                    continue
                bv = base[suite].get(k)
                if isinstance(bv, (int, float)) and bv != 0:
                    ratio = bv / v if v != 0 else float("inf")
                    print(f"  {k}: {bv} -> {v} ({ratio:.2f}x lower / {v/bv:.2f}x ratio)")

    if failures:
        print("\nFAILURES:", file=sys.stderr)
        for f in failures:
            print(f, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
