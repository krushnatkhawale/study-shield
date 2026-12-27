#!/usr/bin/env python3
"""Collect JaCoCo line coverage and compare a pull request with its base branch.

Metric: JaCoCo LINE coverage, covered / (covered + missed), per module.

Usage:
  coverage_report.py collect --root DIR --out coverage.json [--tests-outcome NAME]
  coverage_report.py compare --head head.json --base base.json [--base-ref SHA]
                             --summary coverage.md [--comment-out comment.md]

compare writes the markdown summary, writes the pull request comment body, and
exits 1 when line coverage decreased in any gated module or when a module that
should be measured has no report on the pull request.
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

MARKER = "<!-- studyshield-coverage -->"

# Modules whose production code is measured. Paths are relative to the repo root.
MODULES = {
    "study-shield": [
        {
            "name": "mobile",
            "report": "mobile/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml",
            "tests": ["mobile/src/test"],
            "results": ["mobile/build/test-results/testDebugUnitTest/*.xml"],
        },
        {
            "name": "tv",
            "report": "tv/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml",
            "tests": ["tv/src/test"],
            "results": ["tv/build/test-results/testDebugUnitTest/*.xml"],
        },
    ],
    "study-shield-backend": [
        {
            "name": "ss-modulith",
            "report": "ss-modulith/build/reports/jacoco/test/jacocoTestReport.xml",
            "tests": ["ss-modulith/src/test"],
            "results": ["ss-modulith/build/test-results/test/*.xml"],
        },
    ],
    "study-shield-backend-admin": [
        {
            "name": "app",
            "report": "app/build/reports/jacoco/test/jacocoTestReport.xml",
            "tests": ["app/src/test"],
            "results": ["app/build/test-results/test/*.xml"],
        },
    ],
}

NOTES = {
    "study-shield-backend": (
        "ss-regression-suite is not measured. It has no production code; it drives the "
        "running backend over HTTP, so its JaCoCo data would only describe the test code."
    ),
}


def detect_repo(root: Path) -> str:
    if (root / "mobile").is_dir() and (root / "tv").is_dir():
        return "study-shield"
    if (root / "ss-modulith").is_dir():
        return "study-shield-backend"
    if (root / "app").is_dir():
        return "study-shield-backend-admin"
    raise SystemExit(f"Cannot tell which StudyShield repo {root} is")


def has_tests(root: Path, dirs: list[str]) -> bool:
    for d in dirs:
        base = root / d
        if base.is_dir():
            for p in base.rglob("*"):
                if p.suffix in (".kt", ".java", ".groovy"):
                    return True
    return False


def line_counter(report: Path):
    tree = ET.parse(report).getroot()
    for c in tree.findall("counter"):
        if c.get("type") == "LINE":
            return int(c.get("missed")), int(c.get("covered"))
    return None


def test_summary(root: Path, patterns: list[str]) -> dict:
    total = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0, "files": 0}
    for pattern in patterns:
        for f in glob.glob(str(root / pattern)):
            try:
                suite = ET.parse(f).getroot()
            except ET.ParseError:
                continue
            suites = [suite] if suite.tag == "testsuite" else suite.findall("testsuite")
            for s in suites:
                total["files"] += 1
                for k in ("tests", "failures", "errors", "skipped"):
                    total[k] += int(float(s.get(k, 0)))
    return total


def collect(args) -> int:
    root = Path(args.root).resolve()
    repo = detect_repo(root)
    modules = []
    for m in MODULES[repo]:
        entry = {"name": m["name"], "tests": test_summary(root, m["results"])}
        report = root / m["report"]
        if not has_tests(root, m["tests"]):
            entry["status"] = "no-tests"
        elif report.is_file():
            counter = line_counter(report)
            if counter is None:
                entry["status"] = "no-report"
            else:
                entry["status"] = "measured"
                entry["missed"], entry["covered"] = counter
        else:
            entry["status"] = "no-report"
        modules.append(entry)
    data = {
        "repo": repo,
        "commit": os.environ.get("COVERAGE_COMMIT", ""),
        "tests_outcome": args.tests_outcome or "",
        "modules": modules,
    }
    Path(args.out).write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(data, indent=2))
    return 0


def pct(covered: int, missed: int) -> float:
    total = covered + missed
    return 100.0 * covered / total if total else 0.0


def fmt(m: dict | None) -> str:
    if m is None:
        return "not measured"
    if m["status"] == "no-tests":
        return "no tests"
    if m["status"] != "measured":
        return "no report"
    return f"{pct(m['covered'], m['missed']):.2f}% ({m['covered']}/{m['covered'] + m['missed']} lines)"


def tests_line(m: dict | None) -> str:
    if not m:
        return ""
    t = m.get("tests") or {}
    if not t.get("files"):
        return "no test results"
    failed = t["failures"] + t["errors"]
    return f"{t['tests']} run, {failed} failed, {t['skipped']} skipped"


def compare(args) -> int:
    head = json.loads(Path(args.head).read_text(encoding="utf-8"))
    base = None
    if args.base and Path(args.base).is_file():
        base = json.loads(Path(args.base).read_text(encoding="utf-8"))
    base_modules = {m["name"]: m for m in (base or {}).get("modules", [])}

    rows = []
    failed = False
    for h in head["modules"]:
        b = base_modules.get(h["name"])
        change = ""
        if h["status"] == "no-tests":
            result = "Not gated: module has no tests"
        elif h["status"] != "measured":
            result = "Fail: no coverage report for this pull request"
            failed = True
        elif b is None or b["status"] != "measured":
            result = "Pass: no baseline on the base branch yet"
        else:
            hp = pct(h["covered"], h["missed"])
            bp = pct(b["covered"], b["missed"])
            diff = hp - bp
            change = f"{diff:+.2f} pp"
            # Exact comparison of ratios, no rounding.
            if h["covered"] * (b["covered"] + b["missed"]) < b["covered"] * (h["covered"] + h["missed"]):
                result = "Fail: coverage decreased"
                failed = True
            else:
                result = "Pass"
        rows.append((h["name"], fmt(h), fmt(b) if base is not None else "base not measured", change, result, tests_line(h), tests_line(b)))

    base_label = "Base" + (f" ({args.base_ref[:7]})" if args.base_ref else "")
    lines = [
        MARKER,
        "## Coverage",
        "",
        "Metric: JaCoCo **line coverage**. The check fails if line coverage on this pull request is lower than on the base branch.",
        "",
        f"| Module | This pull request | {base_label} | Change | Result | Tests (pull request) | Tests (base) |",
        "|---|---|---|---|---|---|---|",
    ]
    for r in rows:
        lines.append("| " + " | ".join(r) + " |")
    lines.append("")
    if head.get("tests_outcome"):
        lines.append(f"Test step on this pull request: {head['tests_outcome']}.")
    if base is None:
        lines.append("The base branch coverage could not be measured, so no comparison was made.")
    note = NOTES.get(head["repo"])
    if note:
        lines.append("")
        lines.append(note)
    if any(h["status"] == "no-tests" for h in head["modules"]):
        lines.append("")
        lines.append("A module with no tests has no baseline. It joins the gate once it has tests.")
    lines.append("")
    verdict = "**Coverage check: failed.**" if failed else "**Coverage check: passed.**"
    lines.append(verdict)
    lines.append("")
    body = "\n".join(lines)
    Path(args.summary).write_text(body, encoding="utf-8")
    if args.comment_out:
        Path(args.comment_out).write_text(body, encoding="utf-8")
    print(body)
    return 1 if failed else 0


def main() -> int:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("collect")
    c.add_argument("--root", default=".")
    c.add_argument("--out", required=True)
    c.add_argument("--tests-outcome", default="")
    k = sub.add_parser("compare")
    k.add_argument("--head", required=True)
    k.add_argument("--base", default="")
    k.add_argument("--base-ref", default="")
    k.add_argument("--summary", required=True)
    k.add_argument("--comment-out", default="")
    args = parser.parse_args()
    return collect(args) if args.cmd == "collect" else compare(args)


if __name__ == "__main__":
    sys.exit(main())
