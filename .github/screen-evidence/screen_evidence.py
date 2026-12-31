#!/usr/bin/env python3
"""Select Android UI tests and report labeled device screenshot evidence."""
from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

APPS = ("mobile", "tv")
SAFE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]*$")
DEFAULT_CONFIG = ".github/screen-evidence/flows.json"


def load(path: Path) -> dict:
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data.get("selected"), list) or not isinstance(data.get("flows"), dict):
        raise ValueError("flows file must contain a 'selected' list and a 'flows' object")
    for name, flow in data["flows"].items():
        if not isinstance(name, str) or not SAFE.fullmatch(name):
            raise ValueError(f"invalid flow name: {name!r}")
        apps = flow.get("apps")
        if not isinstance(apps, dict) or not apps:
            raise ValueError(f"{name}: no apps defined")
        for app, spec in apps.items():
            if app not in APPS:
                raise ValueError(f"{name}: unknown app {app!r}")
            for key in ("testClass", "testMethod"):
                if not isinstance(spec.get(key), str) or not SAFE.fullmatch(spec[key]):
                    raise ValueError(f"{name}/{app}: invalid {key}")
            shots = spec.get("screenshots")
            if not isinstance(shots, list) or not shots or any(
                not isinstance(s, str) or not SAFE.fullmatch(s) for s in shots
            ):
                raise ValueError(f"{name}/{app}: missing or invalid screenshots")
    if any(not isinstance(name, str) for name in data["selected"]):
        raise ValueError("selected flow names must be strings")
    data["selected"] = list(dict.fromkeys(data["selected"]))
    return data


def test_kind(root: Path, app: str, spec: dict):
    for source, kind in ((f"{app}/src/androidTest", "ui"), (f"{app}/src/test", "unit")):
        for p in sorted((root / source).rglob("*.kt")):
            text = p.read_text(encoding="utf-8")
            pkg = re.search(r"^\s*package\s+([\w.]+)", text, re.M)
            simple = spec["testClass"].split(".")[-1]
            full = (pkg.group(1) + "." if pkg else "") + simple
            if full != spec["testClass"]:
                continue
            if not re.search(r"\bclass\s+" + re.escape(simple) + r"\b", text):
                continue
            method = r"@Test\s+(?:@\w+(?:\([^)]*\))?\s+)*fun\s+" + re.escape(spec["testMethod"]) + r"\s*\("
            if re.search(method, text):
                return kind
    return None


def selected_tests(root: Path, data: dict, app: str, cross_only: bool = False) -> list[str]:
    tests = []
    for flow in data["selected"]:
        definition = data["flows"].get(flow)
        if not definition or (cross_only and not definition.get("crossApp")):
            continue
        spec = definition["apps"].get(app)
        if spec and test_kind(root, app, spec) == "ui":
            key = spec["testClass"] + "#" + spec["testMethod"]
            if key not in tests:
                tests.append(key)
    return tests


def read_tests(directory: Path) -> dict:
    results = {}
    if not directory.exists():
        return results
    for p in sorted(directory.rglob("*.xml")):
        try:
            root = ET.parse(p).getroot()
        except (ET.ParseError, OSError):
            continue
        for case in root.iter("testcase"):
            key = f"{case.get('classname', '')}#{case.get('name', '')}"
            status = "passed"
            if case.find("failure") is not None or case.find("error") is not None:
                status = "failed"
            elif case.find("skipped") is not None:
                status = "skipped"
            old = results.get(key)
            if "failed" in (old, status):
                results[key] = "failed"
            elif "skipped" in (old, status):
                results[key] = "skipped"
            else:
                results[key] = status
    return results


def inspect_png(path: Path):
    if not path.is_file() or path.stat().st_size == 0:
        return "screenshot is empty"
    try:
        from PIL import Image
    except ImportError:
        return "cannot read screenshot: Pillow is not installed"
    try:
        with Image.open(path) as im:
            if im.format != "PNG":
                return "screenshot is not a PNG"
            im.load()
            if im.width < 2 or im.height < 2:
                return "screenshot is empty"
            rgb = im.convert("RGB")
            if all(lo == hi for lo, hi in rgb.getextrema()):
                return "screenshot is blank"
    except Exception as e:
        return f"screenshot is unreadable ({type(e).__name__})"
    return None


def label_image(src: Path, dst: Path, lines: list[str], failed: bool) -> None:
    from PIL import Image, ImageDraw, ImageFont
    with Image.open(src) as im:
        body = im.convert("RGB")
    try:
        font = ImageFont.load_default(size=20)
    except TypeError:
        font = ImageFont.load_default()
    line_h = 28
    out = Image.new(
        "RGB",
        (max(body.width, 950), body.height + line_h * len(lines) + 16),
        (140, 20, 20) if failed else (20, 20, 20),
    )
    draw = ImageDraw.Draw(out)
    for i, line in enumerate(lines):
        draw.text((12, 8 + i * line_h), line, fill=(255, 255, 255), font=font)
    out.paste(body, (0, line_h * len(lines) + 16))
    dst.parent.mkdir(parents=True, exist_ok=True)
    out.save(dst, format="PNG")


def normalize_command(command: dict) -> dict:
    c = dict(command)
    for key in ("sentAt", "mobileIp", "resultCallbackPort"):
        c.pop(key, None)
    # The mobile quiz loader shuffles the options.
    if isinstance(c.get("options"), list):
        c["options"] = sorted(c["options"])
    if isinstance(c.get("questions"), list):
        questions = []
        for question in c["questions"]:
            q = {k: v for k, v in question.items() if k != "id" and v is not None}
            if isinstance(q.get("options"), list):
                q["options"] = sorted(q["options"])
            questions.append(q)
        c["questions"] = questions
    return {k: v for k, v in c.items() if v is not None}


def normalize_result(result: dict) -> dict:
    # Completion time differs between separate device runs.
    return {k: v for k, v in result.items() if k not in ("completedAt", "fastAnswerCount")}


def entry(flow, app, reasons, screenshots=None, failed=None, artifact=None):
    return {
        "flow": flow,
        "app": app,
        "status": "missing" if reasons else "captured",
        "reasons": reasons,
        "artifact": artifact if not reasons else None,
        "screenshots": [] if reasons else (screenshots or []),
        "failedRunScreenshots": failed or [],
    }


def report(args) -> int:
    root = Path(args.root).resolve()
    data = load(Path(args.config) if args.config else root / DEFAULT_CONFIG)
    inputs, out = Path(args.inputs), Path(args.out)
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)
    commit = args.commit
    selected = data["selected"]
    rows, errors = [], []
    gates, tests = {}, {}

    for app in APPS:
        try:
            gates[app] = json.loads((inputs / app / "run.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            gates[app] = {"status": "unavailable", "reason": "heavy gate did not run or produced no result"}
        tests[app] = read_tests(inputs / app / "test-results")

    for flow in selected:
        if flow not in data["flows"]:
            for app in APPS:
                rows.append(entry(flow, app, [f"unknown flow '{flow}'"]))
            continue
        definition = data["flows"][flow]
        for app, spec in definition["apps"].items():
            reasons, images = [], []
            key = spec["testClass"] + "#" + spec["testMethod"]
            kind = test_kind(root, app, spec)
            gate = gates[app]
            status = tests[app].get(key)
            if kind != "ui":
                reasons.append(
                    f"no matching UI test for {key}" if kind is None
                    else f"{key} is a unit test; unit tests are not screen evidence"
                )
            if gate.get("status") == "unavailable":
                reasons.append("heavy gate unable to run: " + str(gate.get("reason", "unavailable")))
            if gate.get("commit") not in (None, commit):
                reasons.append(f"heavy gate ran on a different commit: {gate.get('commit')}")
            if status == "failed":
                reasons.append(f"UI test failed: {key}")
            elif status != "passed":
                reasons.append(f"UI test did not pass ({status or 'not run'}): {key}")

            base = inputs / app / "evidence" / flow
            if kind == "ui" and gate.get("status") != "unavailable":
                for step in spec["screenshots"]:
                    stem = f"{flow}__{app}__{step}"
                    png, metadata = base / f"{stem}.png", base / f"{stem}.json"
                    if not png.exists():
                        reasons.append(f"missing screenshot: {step}")
                        continue
                    try:
                        meta = json.loads(metadata.read_text(encoding="utf-8"))
                        if not isinstance(meta, dict):
                            raise ValueError("metadata is not an object")
                    except (OSError, ValueError):
                        reasons.append(f"missing or invalid metadata: {step}")
                        continue
                    expected = {
                        "flow": flow, "app": app, "commit": commit,
                        "test": key, "step": step, "source": "device",
                    }
                    mismatches = [
                        f"{k} is {meta.get(k)!r}, expected {v!r}"
                        for k, v in expected.items() if meta.get(k) != v
                    ]
                    if mismatches:
                        reasons.append(f"wrong screenshot {step}: " + "; ".join(mismatches))
                        continue
                    problem = inspect_png(png)
                    if problem:
                        reasons.append(f"{step}: {problem}")
                        continue
                    if status == "passed" and meta.get("testStatus") != "passed":
                        reasons.append(f"{step}: screenshot was not marked as a passed test")
                        continue
                    images.append((step, png))
            rows.append(entry(flow, app, reasons, artifact=args.artifact))
            rows[-1]["_images"] = images

        if definition.get("crossApp"):
            cross = check_cross_app(inputs, flow)
            replay = gates["mobile"].get("resultReplay")
            record = replay.get(flow) if isinstance(replay, dict) else None
            if isinstance(record, dict) and record.get("status") == "failed":
                cross["mobile"].append("mobile result replay failed: " + str(record.get("reason", "")))
            elif getattr(args, "require_result_replay", False):
                if not isinstance(record, dict) or record.get("status") != "passed" or record.get("source") != "tv":
                    cross["mobile"].append("mobile was not run again with the result returned by TV")
                else:
                    mobile_result = read_object(inputs / "mobile" / "evidence" / flow / "result.json")
                    tv_result = read_object(inputs / "tv" / "evidence" / flow / "result.json")
                    if mobile_result is None or tv_result is None or mobile_result != tv_result:
                        cross["mobile"].append("mobile replay result is not the exact result returned by TV")
                    elif mobile_result.get("kidName") != record.get("kidName"):
                        cross["mobile"].append("kidName differs from the mobile replay record")
            for row in rows:
                if row["flow"] == flow and cross.get(row["app"]):
                    row["reasons"].extend(cross[row["app"]])
                    row["status"] = "missing"
                    row["artifact"] = None

    for row in rows:
        images = row.pop("_images", [])
        failed = row["status"] != "captured"
        flow, app = row["flow"], row["app"]
        for step, png in images:
            folder = "failed" if failed else "captured"
            rel = Path(folder) / flow / app / f"{flow}__{app}__{step}__{commit[:12]}.png"
            lines = [
                f"Flow: {flow}",
                f"App: {app}",
                f"Commit: {commit}",
                f"Step: {step} | Device screenshot",
            ]
            if failed:
                lines.insert(0, "FAILED RUN - not success evidence")
            label_image(png, out / rel, lines, failed)
            row["failedRunScreenshots" if failed else "screenshots"].append(rel.as_posix())

    if args.require_heavy_gates:
        for app in APPS:
            gate = gates[app]
            if gate.get("status") != "passed":
                errors.append(f"{app}: heavy gate {gate.get('status')}: {gate.get('reason', '')}".rstrip(": "))
    else:
        for app in APPS:
            used = any(app in data["flows"][f]["apps"] for f in selected if f in data["flows"])
            gate = gates[app]
            if used and gate.get("status") != "passed":
                errors.append(f"{app}: heavy gate {gate.get('status')}: {gate.get('reason', '')}".rstrip(": "))

    success = not errors and all(r["status"] == "captured" for r in rows)
    if not selected:
        message = "No flow was selected."
        if not success:
            message += " The heavy gate failed. Not ready for review."
    elif success:
        message = "All selected flows have screen evidence."
    else:
        message = "Screen evidence is missing or the heavy gate failed. Not ready for review."

    result = {
        "success": success, "commit": commit, "selected": selected,
        "message": message, "artifact": args.artifact,
        "evidence": rows, "errors": errors,
        "dialogDismissals": {
            app: gates[app].get("dialogDismissals", []) for app in APPS
        },
    }
    (out / "report.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    lines = ["## Screen evidence", "", message, "", "Commit: " + commit, ""]
    if rows:
        lines += ["| Flow | App | Status | Artifact | Details |", "|---|---|---|---|---|"]
        for r in rows:
            status = "captured" if r["status"] == "captured" else "missing evidence"
            details = "; ".join(r["reasons"]) if r["reasons"] else ", ".join(r["screenshots"])
            cells = [r["flow"], r["app"], status, r["artifact"] or "-", details]
            lines.append("| " + " | ".join(str(c).replace("|", "/").replace("\n", " ") for c in cells) + " |")
        lines.append("")
    lines += ["- " + e for e in errors]
    text = "\n".join(lines) + "\n"
    (out / "report.md").write_text(text, encoding="utf-8")
    print(text, end="")
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as f:
            f.write(text)
    return 0 if success else 1


def check_cross_app(inputs: Path, flow: str) -> dict:
    messages = {}
    problems = {app: [] for app in APPS}
    for app in APPS:
        for kind in ("command", "result"):
            path = inputs / app / "evidence" / flow / f"{kind}.json"
            try:
                value = json.loads(path.read_text(encoding="utf-8"))
                if not isinstance(value, dict):
                    raise ValueError("not an object")
                messages[(app, kind)] = value
            except (OSError, ValueError):
                problems[app].append(f"missing cross-app {kind} data")
    if len(messages) == 4:
        common = []
        if normalize_command(messages[("mobile", "command")]) != normalize_command(messages[("tv", "command")]):
            common.append("mobile and TV commands differ")
        if normalize_result(messages[("mobile", "result")]) != normalize_result(messages[("tv", "result")]):
            common.append("mobile and TV results differ")
        names = [messages[k].get("kidName") for k in (
            ("mobile", "command"), ("tv", "command"), ("mobile", "result"), ("tv", "result")
        )]
        if not names[0] or any(n != names[0] for n in names):
            common.append(f"kidName differs between mobile and TV: {names}")
        for app in APPS:
            problems[app].extend(common)
    return problems


def command(cmd, check=False, **kwargs):
    return subprocess.run(cmd, check=check, text=True, **kwargs)


def git_commit(root: Path) -> str:
    return subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()


def run_gradle(args) -> int:
    root = Path(args.root).resolve()
    data = load(Path(args.config) if args.config else root / DEFAULT_CONFIG)
    app = args.app
    commit = args.commit or git_commit(root)
    out = Path(args.out).resolve() / app
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)

    known = [f for f in data["selected"] if f in data["flows"] and app in data["flows"][f]["apps"]]
    flows = [f for f in known if test_kind(root, app, data["flows"][f]["apps"][app]) == "ui"]
    if not data["selected"]:
        print("No flow was selected. Running instrumented tests without capturing screenshots.")

    device_dir = f"/sdcard/Download/study-shield-evidence/{app}"
    state = {"status": "unavailable", "commit": commit, "reason": ""}

    def save():
        (out / "run.json").write_text(json.dumps(state, indent=2) + "\n", encoding="utf-8")

    try:
        devices = command(["adb", "devices"], check=True, capture_output=True).stdout
        connected = [line for line in devices.splitlines()[1:] if line.strip().endswith("\tdevice")]
        if len(connected) != 1:
            raise RuntimeError(f"expected one connected Android device, found {len(connected)}")
    except (OSError, subprocess.CalledProcessError, RuntimeError) as e:
        state["reason"] = str(e)
        save()
        print(f"{app}: heavy gate unable to run: {e}", file=sys.stderr)
        return 1

    def compile_gradle(selected_flows, capture_flows, transfers):
        cmd = [
            str(root / "gradlew"), f":{app}:connectedDebugAndroidTest",
            f"-Pandroid.testInstrumentationRunnerArguments.screenEvidenceFlows={','.join(capture_flows)}",
            f"-Pandroid.testInstrumentationRunnerArguments.screenEvidenceCommit={commit}",
        ]
        if selected_flows is not None:
            cmd.append(
                "-Pandroid.testInstrumentationRunnerArguments.class=" + ",".join(selected_flows)
            )
        for name, value in transfers.items():
            cmd.append(f"-Pandroid.testInstrumentationRunnerArguments.{name}={value}")
        return subprocess.run(cmd, cwd=root).returncode

    def clear_outputs():
        shutil.rmtree(root / app / "build/outputs/connected_android_test_additional_output", ignore_errors=True)
        shutil.rmtree(root / app / "build/outputs/androidTest-results/connected", ignore_errors=True)
        subprocess.run(["adb", "shell", "rm", "-rf", device_dir], check=True)

    def collect(target: Path):
        target.mkdir(parents=True, exist_ok=True)
        results = root / app / "build/outputs/androidTest-results/connected"
        if results.exists():
            shutil.copytree(results, target / "test-results", dirs_exist_ok=True)

        additional = root / app / "build/outputs/connected_android_test_additional_output"
        candidates = []
        if additional.exists():
            candidates += [p for p in additional.rglob("screen-evidence") if p.is_dir()]

        pulled = target / "device-downloads"
        subprocess.run(["adb", "pull", device_dir, str(pulled)],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if pulled.exists():
            candidates.append(pulled)

        # Only retain evidence belonging to selected flows.
        for base in candidates:
            for flow in flows:
                source = base / flow
                if source.is_dir():
                    dest = target / "evidence" / flow
                    dest.mkdir(parents=True, exist_ok=True)
                    for p in source.iterdir():
                        if p.is_file():
                            shutil.copy2(p, dest / p.name)
        shutil.rmtree(pulled, ignore_errors=True)

    transfers = {}
    try:
        if args.previous:
            previous = Path(args.previous).resolve()
            other = "tv" if app == "mobile" else "mobile"
            kind = "result" if app == "mobile" else "command"
            for flow in data["selected"]:
                definition = data["flows"].get(flow, {})
                if not definition.get("crossApp"):
                    continue
                source = previous / other / "evidence" / flow / f"{kind}.json"
                if source.is_file():
                    dest = f"/data/local/tmp/study-shield-{flow}-{kind}.json"
                    subprocess.run(["adb", "push", str(source), dest], check=True)
                    subprocess.run(["adb", "shell", "chmod", "644", dest], check=True)
                    argument = "screenEvidenceResult" if app == "mobile" else "screenEvidenceCommand"
                    transfers[argument] = dest
                elif app == "mobile":
                    raise OSError(f"{flow}: TV result is missing; mobile was not run with a fallback fixture")
                else:
                    print(f"{app}: {flow}: no transferred {kind} from {other}; using shared fixture")

        clear_outputs()
        # Full connected suite: existing and new instrumented tests. Capture remains selective.
        code = compile_gradle(None, flows, transfers if app == "tv" else {})
        collect(out)
        state.update(status="passed" if code == 0 else "failed",
                     reason="" if code == 0 else f"connectedDebugAndroidTest exited with {code}")

        # Initial mobile run produces the command for TV. This pass lets mobile
        # receive the actual result returned by the TV device test.
        if app == "mobile" and transfers:
            cross_tests = selected_tests(root, data, "mobile", cross_only=True)
            cross_flows = [
                f for f in flows if data["flows"][f].get("crossApp")
            ]
            if cross_tests:
                clear_outputs()
                replay = out / "replay"
                replay_code = compile_gradle(cross_tests, cross_flows, transfers)
                collect(replay)
                if replay_code != 0:
                    state.update(status="failed", reason=f"mobile run with TV result exited with {replay_code}")

                for flow in cross_flows:
                    old = out / "evidence" / flow
                    shutil.rmtree(old, ignore_errors=True)
                    new = replay / "evidence" / flow
                    if new.exists():
                        shutil.copytree(new, old)

                # Replace the first run's result for replayed tests, but retain a first-run failure.
                replay_results = replay / "test-results"
                if replay_results.exists():
                    dest = out / "test-results" / "replay"
                    shutil.copytree(replay_results, dest, dirs_exist_ok=True)
                else:
                    for test in cross_tests:
                        # Missing replay results must not leave the earlier pass as proof.
                        mark_missing_test(out, test)
                shutil.rmtree(replay, ignore_errors=True)
        save()
    except (OSError, subprocess.CalledProcessError) as e:
        state.update(status="failed", reason=str(e))
        save()
        print(f"{app}: {e}", file=sys.stderr)
    finally:
        for path in transfers.values():
            subprocess.run(["adb", "shell", "rm", "-f", path],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return 0 if state["status"] == "passed" else 1


def mark_missing_test(out: Path, test: str) -> None:
    classname, method = test.split("#", 1)
    suite = ET.Element("testsuite")
    case = ET.SubElement(suite, "testcase", classname=classname, name=method)
    error = ET.SubElement(case, "error")
    error.text = "Mobile run with the TV result produced no test result"
    dest = out / "test-results" / "replay"
    dest.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(suite).write(dest / (method + "-missing.xml"), encoding="utf-8")


def cross_flows(data: dict) -> list[str]:
    return [
        f for f in data["selected"]
        if data["flows"].get(f, {}).get("crossApp")
    ]


def read_object(path: Path):
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
        return value if isinstance(value, dict) else None
    except (OSError, ValueError):
        return None


def replay_problem(root: Path, data: dict, previous: Path, flow: str, commit: str):
    """Return why mobile cannot replay this flow, without accessing a device."""
    initial = previous / "mobile"
    tv_base = previous / "tv" / "evidence" / flow
    tv_result = read_object(tv_base / "result.json")
    mobile_command = read_object(initial / "evidence" / flow / "command.json")
    tv_command = read_object(tv_base / "command.json")
    problem = None

    if tv_result is None:
        problem = "TV result is missing or invalid; mobile replay did not use a fallback fixture"
    elif mobile_command is None or tv_command is None:
        problem = "mobile or TV command is missing; cannot verify the TV result"
    else:
        names = {
            "mobile command": mobile_command.get("kidName"),
            "TV command": tv_command.get("kidName"),
            "TV result": tv_result.get("kidName"),
        }
        expected = names["mobile command"]
        if not isinstance(expected, str) or not expected or any(n != expected for n in names.values()):
            problem = f"kidName differs; cannot return TV result to mobile: {names}"

    for app, directory in (("mobile", initial), ("tv", previous / "tv")):
        if problem:
            break
        gate = read_object(directory / "run.json")
        spec = data["flows"][flow]["apps"].get(app)
        if gate is None or not spec:
            problem = f"{app} heavy gate or flow test is missing; cannot replay mobile"
            break
        if gate.get("commit") != commit:
            problem = f"{app} heavy gate ran on a different commit: {gate.get('commit')}"
            break
        if app == "tv":
            key = spec["testClass"] + "#" + spec["testMethod"]
            if read_tests(directory / "test-results").get(key) != "passed":
                problem = f"TV UI test did not pass: {key}"

    spec = data["flows"][flow]["apps"].get("mobile")
    if not problem and (not spec or test_kind(root, "mobile", spec) != "ui"):
        problem = "no matching mobile UI test for replay"
    return problem


def replay_mobile(args) -> int:
    """Run mobile cross-app tests again using only the results returned by TV."""
    root = Path(args.root).resolve()
    data = load(Path(args.config) if args.config else root / DEFAULT_CONFIG)
    commit = args.commit or git_commit(root)
    previous = Path(args.previous).resolve()
    out = Path(args.out).resolve() / "mobile"
    if out == previous / "mobile":
        raise ValueError("replay output must be different from the initial mobile output")
    if out.exists():
        shutil.rmtree(out)
    out.parent.mkdir(parents=True, exist_ok=True)
    initial = previous / "mobile"
    if initial.is_dir():
        shutil.copytree(initial, out)
    else:
        out.mkdir(parents=True)

    flows = cross_flows(data)
    state = read_object(out / "run.json") or {
        "status": "unavailable", "commit": commit,
        "reason": "initial mobile heavy gate did not run or produced no result",
    }
    replay_state = {}
    state["resultReplay"] = replay_state
    errors = []

    def fail(flow, reason):
        errors.append(reason)
        replay_state[flow] = {"status": "failed", "reason": reason}
        print(f"mobile: {flow}: {reason}", file=sys.stderr)

    device_dir = "/sdcard/Download/study-shield-evidence/mobile"
    try:
        for flow in flows:
            flow_base = out / "evidence" / flow
            tv_base = previous / "tv" / "evidence" / flow
            tv_result_path = tv_base / "result.json"
            tv_result = read_object(tv_result_path)
            mobile_command = read_object(flow_base / "command.json")
            problem = replay_problem(root, data, previous, flow, commit)
            spec = data["flows"][flow]["apps"].get("mobile")
            if not problem and getattr(args, "no_device", False):
                problem = "mobile replay ran without a device; cannot return TV result to mobile"

            initial_evidence = flow_base

            if not problem:
                transferred = f"/data/local/tmp/study-shield-{flow}-result.json"
                replay = out / "replay"
                transferred_to_device = False
                shutil.rmtree(replay, ignore_errors=True)
                try:
                    devices = command(["adb", "devices"], check=True, capture_output=True).stdout
                    connected = [
                        line for line in devices.splitlines()[1:]
                        if line.strip().endswith("\tdevice")
                    ]
                    if len(connected) != 1:
                        raise RuntimeError(f"expected one connected Android device, found {len(connected)}")

                    additional = root / "mobile/build/outputs/connected_android_test_additional_output"
                    results = root / "mobile/build/outputs/androidTest-results/connected"
                    shutil.rmtree(additional, ignore_errors=True)
                    shutil.rmtree(results, ignore_errors=True)
                    subprocess.run(["adb", "shell", "rm", "-rf", device_dir], check=True)
                    # A failed push may still write part of the file.
                    transferred_to_device = True
                    subprocess.run(["adb", "push", str(tv_result_path), transferred], check=True)
                    subprocess.run(["adb", "shell", "chmod", "644", transferred], check=True)

                    key = spec["testClass"] + "#" + spec["testMethod"]
                    prefix = "-Pandroid.testInstrumentationRunnerArguments."
                    cmd = [
                        str(root / "gradlew"), ":mobile:connectedDebugAndroidTest",
                        prefix + "screenEvidenceFlows=" + flow,
                        prefix + "screenEvidenceCommit=" + commit,
                        prefix + "class=" + key,
                        prefix + "screenEvidenceResult=" + transferred,
                    ]
                    code = subprocess.run(cmd, cwd=root).returncode
                    replay.mkdir(parents=True, exist_ok=True)
                    if results.exists():
                        shutil.copytree(results, replay / "test-results")
                    candidates = [p for p in additional.rglob("screen-evidence") if p.is_dir()] if additional.exists() else []
                    pulled = replay / "device-downloads"
                    subprocess.run(["adb", "pull", device_dir, str(pulled)],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                    if pulled.exists():
                        candidates.append(pulled)
                    for base in candidates:
                        source = base / flow
                        if source.is_dir():
                            dest = replay / "evidence" / flow
                            dest.mkdir(parents=True, exist_ok=True)
                            for p in source.iterdir():
                                if p.is_file():
                                    shutil.copy2(p, dest / p.name)

                    # Replace initial cross-app evidence with evidence from the replay.
                    shutil.rmtree(initial_evidence, ignore_errors=True)
                    new = replay / "evidence" / flow
                    if new.exists():
                        shutil.copytree(new, initial_evidence)
                    replay_results = replay / "test-results"
                    dest = out / "test-results" / "replay" / flow
                    shutil.rmtree(dest, ignore_errors=True)
                    if replay_results.exists():
                        shutil.copytree(replay_results, dest)

                    replay_status = read_tests(replay_results).get(key)
                    received = read_object(new / "result.json")
                    if code != 0 or replay_status != "passed":
                        problem = f"mobile replay with TV result failed (exit {code}, test {replay_status or 'not run'})"
                        if replay_status is None:
                            mark_missing_test(out, key)
                    elif received is None:
                        problem = "mobile replay did not record the received result"
                    elif received.get("kidName") != tv_result.get("kidName") or received.get("kidName") != mobile_command.get("kidName"):
                        problem = (
                            f"kidName differs after mobile replay: mobile received {received.get('kidName')!r}, "
                            f"TV returned {tv_result.get('kidName')!r}"
                        )
                    elif received != tv_result:
                        problem = "mobile replay result is not the exact result returned by TV"
                    else:
                        replay_state[flow] = {
                            "status": "passed",
                            "kidName": tv_result.get("kidName"),
                            "source": "tv",
                        }
                except (OSError, subprocess.CalledProcessError, RuntimeError) as e:
                    problem = f"mobile replay unable to run: {e}"
                finally:
                    if transferred_to_device:
                        try:
                            subprocess.run(["adb", "shell", "rm", "-f", transferred],
                                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                        except OSError as e:
                            print(f"mobile: {flow}: could not clean up transferred result: {e}", file=sys.stderr)
                    shutil.rmtree(replay, ignore_errors=True)

            if problem:
                fail(flow, problem)

    finally:
        if errors:
            reason = "; ".join(errors)
            if state.get("status") != "passed" and state.get("reason"):
                reason = str(state["reason"]) + "; " + reason
            state["status"] = "failed"
            state["reason"] = reason
        (out / "run.json").write_text(json.dumps(state, indent=2) + "\n", encoding="utf-8")
    return 1 if errors else 0


def select(args) -> int:
    root = Path(args.root).resolve()
    data = load(Path(args.config) if args.config else root / DEFAULT_CONFIG)
    if args.github_output:
        with open(args.github_output, "a", encoding="utf-8") as f:
            for app in APPS:
                tests = selected_tests(root, data, app)
                f.write(f"{app}_tests={','.join(tests)}\n")
    if not data["selected"]:
        print("No flow was selected.")
        return 0
    failed = False
    for flow in data["selected"]:
        if flow not in data["flows"]:
            print(f"{flow}: unknown flow", file=sys.stderr)
            failed = True
    for app in APPS:
        tests = selected_tests(root, data, app)
        print(f"{app}: " + (", ".join(tests) if tests else "no selected UI tests"))
    return 1 if failed else 0


def needs_replay(args) -> int:
    root = Path(args.root).resolve()
    data = load(Path(args.config) if args.config else root / DEFAULT_CONFIG)
    flows = cross_flows(data)
    needed = bool(flows)
    if needed and getattr(args, "previous", None):
        previous = Path(args.previous).resolve()
        commit = args.commit or git_commit(root)
        problems = {f: replay_problem(root, data, previous, f, commit) for f in flows}
        for flow, problem in problems.items():
            if problem:
                print(f"mobile: {flow}: {problem}")
        needed = any(problem is None for problem in problems.values())
    with open(args.github_output, "a", encoding="utf-8") as f:
        f.write("needed=" + ("true" if needed else "false") + "\n")
    if needed:
        print("Mobile result replay is required.")
    elif flows:
        print("No valid TV result is available; recording the failed replay without starting an emulator.")
    else:
        print("No cross-app flow was selected.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".")
    parser.add_argument("--config")
    sub = parser.add_subparsers(dest="action", required=True)

    p = sub.add_parser("select")
    p.add_argument("--github-output")
    p.set_defaults(func=select)

    p = sub.add_parser("run")
    p.add_argument("--app", choices=APPS, required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--commit")
    p.add_argument("--previous")
    p.set_defaults(func=run_gradle)

    p = sub.add_parser("replay")
    p.add_argument("--previous", required=True)
    p.add_argument("--no-device", action="store_true",
                   help="record replay failures without accessing any device")
    p.add_argument("--out", required=True)
    p.add_argument("--commit")
    p.set_defaults(func=replay_mobile)

    p = sub.add_parser("needs-replay")
    p.add_argument("--github-output", required=True)
    p.add_argument("--previous")
    p.add_argument("--commit")
    p.set_defaults(func=needs_replay)

    p = sub.add_parser("report")
    p.add_argument("--inputs", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--commit", required=True)
    p.add_argument("--artifact", default="screen-evidence")
    p.add_argument("--summary")
    p.add_argument("--require-heavy-gates", action="store_true")
    p.add_argument("--require-result-replay", action="store_true")
    p.set_defaults(func=report)

    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
