#!/usr/bin/env python3
import argparse
import contextlib
import io
import json
import shutil
import tempfile
import unittest
from pathlib import Path

from PIL import Image, ImageDraw

import screen_evidence as se

REPO = Path(__file__).resolve().parents[2]
COMMIT = "0123456789abcdef0123456789abcdef01234567"
FLOW = "quiz-send-play-return"
SECOND = "quiz-setup-tv-unreachable"


class ScreenEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / "repo"
        self.inputs = self.base / "inputs"
        self.out = self.base / "out"
        self.config = json.loads((REPO / se.DEFAULT_CONFIG).read_text())
        for app in se.APPS:
            for kind in ("androidTest", "test"):
                src = REPO / app / "src" / kind
                if src.exists():
                    shutil.copytree(src, self.root / app / "src" / kind)
        self.populate()

    def save_config(self):
        p = self.root / se.DEFAULT_CONFIG
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps(self.config))

    def write_tests(self, app, cases):
        p = self.inputs / app / "test-results" / "TEST.xml"
        p.parent.mkdir(parents=True, exist_ok=True)
        body = ""
        for key, status in cases:
            cls, method = key.split("#")
            inner = "<failure message='assertion failed'/>" if status == "failed" else ""
            body += f'<testcase classname="{cls}" name="{method}">{inner}</testcase>'
        p.write_text("<testsuite>" + body + "</testsuite>")

    def populate(self):
        for app in se.APPS:
            p = self.inputs / app
            p.mkdir(parents=True, exist_ok=True)
            (p / "run.json").write_text(json.dumps({"status": "passed", "commit": COMMIT}))
            cases = []
            for flow, definition in self.config["flows"].items():
                spec = definition["apps"].get(app)
                if not spec:
                    continue
                key = spec["testClass"] + "#" + spec["testMethod"]
                cases.append((key, "passed"))
                directory = p / "evidence" / flow
                directory.mkdir(parents=True, exist_ok=True)
                for step in spec["screenshots"]:
                    stem = f"{flow}__{app}__{step}"
                    image = Image.new("RGB", (100, 160), "white")
                    ImageDraw.Draw(image).rectangle((10, 10, 60, 80), fill="blue")
                    image.save(directory / f"{stem}.png")
                    meta = {
                        "flow": flow, "app": app, "commit": COMMIT, "step": step,
                        "test": key, "source": "device", "testStatus": "passed",
                    }
                    (directory / f"{stem}.json").write_text(json.dumps(meta))
                if definition.get("crossApp"):
                    for kind in ("command", "result"):
                        shutil.copy(REPO / "test-fixtures" / "quiz-flow" / f"{kind}.json",
                                    directory / f"{kind}.json")
            self.write_tests(app, cases)

    def run_report(self):
        self.save_config()
        args = argparse.Namespace(
            root=str(self.root), config=None, inputs=str(self.inputs), out=str(self.out),
            commit=COMMIT, artifact="screen-evidence", summary=None, require_heavy_gates=False,
        )
        with contextlib.redirect_stdout(io.StringIO()):
            code = se.report(args)
        return code, json.loads((self.out / "report.json").read_text())

    def rows(self, data):
        return {(r["flow"], r["app"]): r for r in data["evidence"]}

    def screenshot(self, app= "mobile", step=None, flow=FLOW):
        step = step or self.config["flows"][flow]["apps"][app]["screenshots"][0]
        return self.inputs / app / "evidence" / flow / f"{flow}__{app}__{step}.png"

    def test_selected_flows_produce_only_their_tests_and_screenshots(self):
        self.config["selected"] = [FLOW]
        code, data = self.run_report()
        self.assertEqual(0, code, data)
        self.assertEqual({(FLOW, "mobile"), (FLOW, "tv")}, set(self.rows(data)))
        self.assertEqual(
            ["com.kaushalya.interrupter.evidence.MobileQuizFlowEvidenceTest#parentSendsQuizAndReceivesResultForSameChild"],
            se.selected_tests(self.root, self.config, "mobile"),
        )
        self.assertEqual(
            ["com.kaushalya.interrupter.evidence.TvQuizFlowEvidenceTest#childPlaysQuizWithDpadAndReturnsResult"],
            se.selected_tests(self.root, self.config, "tv"),
        )
        files = list(self.out.rglob("*.png"))
        self.assertEqual(5, len(files))
        for p in files:
            self.assertIn(FLOW, p.name)
            self.assertNotIn(SECOND, str(p))
            self.assertIn(COMMIT[:12], p.name)
        for row in data["evidence"]:
            self.assertEqual("screen-evidence", row["artifact"])

    def test_empty_selection_captures_nothing(self):
        self.config["selected"] = []
        code, data = self.run_report()
        self.assertEqual(0, code)
        self.assertEqual("No flow was selected.", data["message"])
        self.assertEqual([], data["evidence"])
        self.assertEqual([], list(self.out.rglob("*.png")))
        for app in se.APPS:
            self.assertEqual([], se.selected_tests(self.root, self.config, app))

    def test_unknown_flow_is_missing_evidence(self):
        self.config["selected"] = ["does-not-exist"]
        code, data = self.run_report()
        self.assertEqual(1, code)
        for row in data["evidence"]:
            self.assertEqual("missing", row["status"])
            self.assertIn("unknown flow", " ".join(row["reasons"]))
        self.assertEqual([], list(self.out.rglob("*.png")))

    def test_mapping_without_ui_test_is_rejected(self):
        self.config["selected"] = [FLOW]
        spec = self.config["flows"][FLOW]["apps"]["mobile"]
        spec["testClass"] = "com.kaushalya.interrupter.evidence.MobileQuizProtocolTest"
        spec["testMethod"] = "mobileCommandMatchesSharedFixture"
        code, data = self.run_report()
        self.assertEqual(1, code)
        row = self.rows(data)[(FLOW, "mobile")]
        self.assertEqual("missing", row["status"])
        self.assertIn("unit test", " ".join(row["reasons"]))
        self.assertEqual([], row["screenshots"])

        spec["testClass"] = "com.kaushalya.interrupter.evidence.DoesNotExist"
        code, data = self.run_report()
        self.assertEqual(1, code)
        self.assertIn("no matching UI test", " ".join(self.rows(data)[(FLOW, "mobile")]["reasons"]))

    def test_heavy_gate_unable_to_run(self):
        shutil.rmtree(self.inputs / "tv")
        code, data = self.run_report()
        self.assertEqual(1, code)
        row = self.rows(data)[(FLOW, "tv")]
        self.assertEqual("missing", row["status"])
        self.assertIn("heavy gate unable to run", " ".join(row["reasons"]))
        self.assertFalse(data["success"])

    def test_empty_and_blank_screenshots(self):
        self.screenshot().write_bytes(b"")
        Image.new("RGB", (100, 160), "white").save(self.screenshot("tv"))
        code, data = self.run_report()
        self.assertEqual(1, code)
        self.assertIn("screenshot is empty", " ".join(self.rows(data)[(FLOW, "mobile")]["reasons"]))
        self.assertIn("screenshot is blank", " ".join(self.rows(data)[(FLOW, "tv")]["reasons"]))

    def test_mobile_only_does_not_cover_tv(self):
        shutil.rmtree(self.inputs / "tv" / "evidence" / FLOW)
        code, data = self.run_report()
        self.assertEqual(1, code)
        row = self.rows(data)[(FLOW, "tv")]
        self.assertEqual("missing", row["status"])
        self.assertIn("missing screenshot", " ".join(row["reasons"]))
        self.assertEqual([], row["screenshots"])

    def test_wrong_flow_or_preview_screenshot_is_rejected(self):
        png = self.screenshot()
        meta_path = png.with_suffix(".json")
        meta = json.loads(meta_path.read_text())
        meta["flow"] = SECOND
        meta_path.write_text(json.dumps(meta))
        tv = self.screenshot("tv").with_suffix(".json")
        meta = json.loads(tv.read_text())
        meta["source"] = "preview"
        tv.write_text(json.dumps(meta))
        code, data = self.run_report()
        self.assertEqual(1, code)
        for app in se.APPS:
            row = self.rows(data)[(FLOW, app)]
            self.assertEqual("missing", row["status"])
            self.assertIn("wrong screenshot", " ".join(row["reasons"]))

    def test_failed_ui_test_is_kept_only_as_failed_run(self):
        key = se.selected_tests(self.root, self.config, "tv")[0]
        self.write_tests("tv", [(key, "failed")])
        code, data = self.run_report()
        self.assertEqual(1, code)
        row = self.rows(data)[(FLOW, "tv")]
        self.assertEqual("missing", row["status"])
        self.assertEqual([], row["screenshots"])
        self.assertIn("UI test failed", " ".join(row["reasons"]))
        self.assertEqual(2, len(row["failedRunScreenshots"]))
        for p in row["failedRunScreenshots"]:
            self.assertTrue(p.startswith("failed/"))
            self.assertTrue((self.out / p).is_file())

    def test_different_kid_name_is_rejected(self):
        p = self.inputs / "tv" / "evidence" / FLOW / "result.json"
        result = json.loads(p.read_text())
        result["kidName"] = "Test Kid Asha"
        p.write_text(json.dumps(result))
        code, data = self.run_report()
        self.assertEqual(1, code)
        for app in se.APPS:
            row = self.rows(data)[(FLOW, app)]
            self.assertEqual("missing", row["status"])
            self.assertIn("kidName differs", " ".join(row["reasons"]))

    def test_runner_passes_only_selected_flows_and_collects_only_those(self):
        from types import SimpleNamespace
        from unittest import mock

        self.config["selected"] = [SECOND]
        self.save_config()
        calls = []

        def fake_run(cmd, **kwargs):
            calls.append(cmd)
            if cmd[0].endswith("gradlew"):
                output = self.root / "mobile/build/outputs/connected_android_test_additional_output/debug/device/screen-evidence"
                for flow in (FLOW, SECOND):
                    shutil.copytree(self.inputs / "mobile/evidence" / flow, output / flow)
                return SimpleNamespace(returncode=0)
            if cmd[:2] == ["adb", "pull"]:
                return SimpleNamespace(returncode=1)
            return SimpleNamespace(returncode=0)

        args = argparse.Namespace(root=str(self.root), config=None, app="mobile",
                                  commit=COMMIT, out=str(self.base / "run"), previous=None)
        with mock.patch.object(se, "command", return_value=SimpleNamespace(stdout="List of devices attached\nemulator-5554\tdevice\n")), \
             mock.patch.object(se.subprocess, "run", side_effect=fake_run), \
             contextlib.redirect_stdout(io.StringIO()):
            code = se.run_gradle(args)
            self.assertEqual(0, code)
            gradle = [c for c in calls if c[0].endswith("gradlew")]
            self.assertEqual(1, len(gradle))
            self.assertIn(":mobile:connectedDebugAndroidTest", gradle[0])
            self.assertIn("-Pandroid.testInstrumentationRunnerArguments.screenEvidenceFlows=" + SECOND, gradle[0])
            collected = self.base / "run/mobile/evidence"
            self.assertEqual([SECOND], sorted(p.name for p in collected.iterdir()))

            calls.clear()
            self.config["selected"] = []
            self.save_config()
            code = se.run_gradle(args)
            self.assertEqual(0, code)
            gradle = [c for c in calls if c[0].endswith("gradlew")]
            self.assertIn("-Pandroid.testInstrumentationRunnerArguments.screenEvidenceFlows=", gradle[0])
            self.assertFalse((self.base / "run/mobile/evidence").exists())

    def test_runner_reports_no_device(self):
        from types import SimpleNamespace
        from unittest import mock

        self.save_config()
        args = argparse.Namespace(root=str(self.root), config=None, app="tv",
                                  commit=COMMIT, out=str(self.inputs), previous=None)
        with mock.patch.object(se, "command", return_value=SimpleNamespace(stdout="List of devices attached\n")), \
             contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(1, se.run_gradle(args))
        state = json.loads((self.inputs / "tv/run.json").read_text())
        self.assertEqual("unavailable", state["status"])


class MobileResultReplayTest(unittest.TestCase):
    setUp = ScreenEvidenceTest.setUp
    save_config = ScreenEvidenceTest.save_config
    write_tests = ScreenEvidenceTest.write_tests
    populate = ScreenEvidenceTest.populate
    run_report = ScreenEvidenceTest.run_report
    rows = ScreenEvidenceTest.rows
    screenshot = ScreenEvidenceTest.screenshot

    def replay(self, no_device=False, mobile_fallback=False, gradle_fails=False):
        from types import SimpleNamespace
        from unittest import mock

        self.save_config()
        self.final = self.base / "final"
        self.gradle_calls = []
        self.pushed = None
        root = self.root

        def fake_run(cmd, **kwargs):
            if cmd[:2] == ["adb", "push"]:
                self.pushed = json.loads(Path(cmd[2]).read_text())
            elif cmd[0].endswith("gradlew"):
                self.gradle_calls.append(cmd)
                build = root / "mobile/build/outputs"
                output = build / "connected_android_test_additional_output/debug/device/screen-evidence" / FLOW
                shutil.copytree(self.inputs / "mobile/evidence" / FLOW, output)
                result = self.fixture_result if mobile_fallback else self.pushed
                (output / "result.json").write_text(json.dumps(result))
                # Mark replay screenshots so the test can distinguish them from initial ones.
                image = Image.new("RGB", (100, 160), "white")
                ImageDraw.Draw(image).rectangle((10, 10, 60, 80), fill="green")
                for p in output.glob("*.png"):
                    image.save(p)
                dest = build / "androidTest-results/connected/TEST.xml"
                dest.parent.mkdir(parents=True, exist_ok=True)
                cls, method = se.selected_tests(root, self.config, "mobile", cross_only=True)[0].split("#")
                inner = "<failure message='replay failed'/>" if gradle_fails else ""
                dest.write_text(
                    f'<testsuite><testcase classname="{cls}" name="{method}">{inner}</testcase></testsuite>'
                )
                return SimpleNamespace(returncode=1 if gradle_fails else 0)
            return SimpleNamespace(returncode=1 if cmd[:2] == ["adb", "pull"] else 0)

        devices = "List of devices attached\n" + ("" if no_device else "emulator-5554\tdevice\n")
        args = argparse.Namespace(root=str(root), config=None, previous=str(self.inputs),
                                  out=str(self.final), commit=COMMIT)
        with mock.patch.object(se, "command", return_value=SimpleNamespace(stdout=devices)), \
             mock.patch.object(se.subprocess, "run", side_effect=fake_run), \
             contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return se.replay_mobile(args)

    def prepare_tv_result(self):
        p = self.inputs / "tv/evidence" / FLOW / "result.json"
        self.fixture_result = json.loads(p.read_text())
        result = dict(self.fixture_result)
        result["completedAt"] += 12345
        result["fastAnswerCount"] = 1
        p.write_text(json.dumps(result))
        return result

    def final_report(self):
        original = self.inputs
        combined = self.base / "combined"
        shutil.rmtree(combined, ignore_errors=True)
        shutil.copytree(self.final / "mobile", combined / "mobile")
        shutil.copytree(original / "tv", combined / "tv")
        self.final_original = combined
        self.save_config()
        args = argparse.Namespace(
            root=str(self.root), config=None, inputs=str(combined), out=str(self.out),
            commit=COMMIT, artifact="screen-evidence", summary=None,
            require_heavy_gates=True, require_result_replay=True,
        )
        with contextlib.redirect_stdout(io.StringIO()):
            code = se.report(args)
        return code, json.loads((self.out / "report.json").read_text())

    def assert_mobile_missing(self, data, text):
        row = self.rows(data)[(FLOW, "mobile")]
        self.assertEqual("missing", row["status"], row)
        self.assertEqual([], row["screenshots"])
        self.assertIn(text, " ".join(row["reasons"]))

    def test_mobile_replay_receives_actual_tv_result(self):
        actual = self.prepare_tv_result()
        self.assertEqual(0, self.replay())
        self.assertEqual(1, len(self.gradle_calls))
        cmd = self.gradle_calls[0]
        prefix = "-Pandroid.testInstrumentationRunnerArguments."
        self.assertIn(":mobile:connectedDebugAndroidTest", cmd)
        self.assertIn(prefix + "screenEvidenceFlows=" + FLOW, cmd)
        self.assertIn(
            prefix + "class=com.kaushalya.interrupter.evidence.MobileQuizFlowEvidenceTest#parentSendsQuizAndReceivesResultForSameChild",
            cmd,
        )
        self.assertTrue(any(c.startswith(prefix + "screenEvidenceResult=") for c in cmd))
        self.assertEqual(actual, self.pushed)
        mobile = self.final / "mobile/evidence"
        self.assertEqual(actual, json.loads((mobile / FLOW / "result.json").read_text()))
        with Image.open(self.screenshot()) as before:
            self.assertEqual((0, 0, 255), before.convert("RGB").getpixel((20, 20)))
        replayed = mobile / FLOW / self.screenshot().name
        with Image.open(replayed) as after:
            self.assertEqual((0, 128, 0), after.convert("RGB").getpixel((20, 20)))
        # Other selected flows keep their original evidence.
        self.assertEqual(
            sorted(p.name for p in (self.inputs / "mobile/evidence" / SECOND).iterdir()),
            sorted(p.name for p in (mobile / SECOND).iterdir()),
        )
        code, data = self.final_report()
        self.assertEqual(0, code, data)

    def test_missing_tv_result_fails_without_fixture_fallback(self):
        self.prepare_tv_result()
        (self.inputs / "tv/evidence" / FLOW / "result.json").unlink()
        self.assertEqual(1, self.replay())
        self.assertEqual([], self.gradle_calls)
        self.assertIsNone(self.pushed)
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "TV result is missing")

    def test_invalid_tv_result_fails(self):
        self.prepare_tv_result()
        (self.inputs / "tv/evidence" / FLOW / "result.json").write_text("not json")
        self.assertEqual(1, self.replay())
        self.assertEqual([], self.gradle_calls)
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "TV result is missing or invalid")

    def test_tv_result_for_different_kid_fails(self):
        result = self.prepare_tv_result()
        result["kidName"] = "Test Kid Asha"
        (self.inputs / "tv/evidence" / FLOW / "result.json").write_text(json.dumps(result))
        self.assertEqual(1, self.replay())
        self.assertEqual([], self.gradle_calls)
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "kidName differs")

    def test_replay_rejects_fixture_fallback_even_with_same_kid(self):
        self.prepare_tv_result()
        self.assertEqual(1, self.replay(mobile_fallback=True))
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "not the exact result returned by TV")

    def test_replay_device_or_test_failure_fails_report(self):
        self.prepare_tv_result()
        self.assertEqual(1, self.replay(no_device=True))
        self.assertEqual([], self.gradle_calls)
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "mobile replay unable to run")

        self.assertEqual(1, self.replay(gradle_fails=True))
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "mobile replay with TV result failed")

    def test_report_requires_mobile_replay(self):
        args = argparse.Namespace(
            root=str(self.root), config=None, inputs=str(self.inputs), out=str(self.out),
            commit=COMMIT, artifact="screen-evidence", summary=None,
            require_heavy_gates=True, require_result_replay=True,
        )
        self.save_config()
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(1, se.report(args))
        data = json.loads((self.out / "report.json").read_text())
        self.assert_mobile_missing(data, "mobile was not run again")

    def test_no_cross_app_selection_skips_replay_and_preserves_mobile(self):
        self.prepare_tv_result()
        self.config["selected"] = [SECOND]
        self.assertEqual(0, self.replay())
        self.assertEqual([], self.gradle_calls)
        self.assertTrue((self.final / "mobile/evidence" / SECOND).is_dir())
        output = self.base / "github-output"
        args = argparse.Namespace(root=str(self.root), config=None, github_output=str(output))
        with contextlib.redirect_stdout(io.StringIO()):
            se.needs_replay(args)
            self.config["selected"] = [FLOW]
            self.save_config()
            se.needs_replay(args)
        self.assertEqual(["needed=false", "needed=true"], output.read_text().splitlines())

    def decision(self):
        from unittest import mock
        self.save_config()
        output = self.base / "replay-decision"
        output.write_text("")
        args = argparse.Namespace(root=str(self.root), config=None, github_output=str(output),
                                  previous=str(self.inputs), commit=COMMIT)
        with mock.patch.object(se, "command", side_effect=AssertionError("preflight accessed a device")), \
             mock.patch.object(se.subprocess, "run", side_effect=AssertionError("preflight ran a subprocess")), \
             contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, se.needs_replay(args))
        return output.read_text().strip()

    def replay_with_adb(self, devices=None, error=None, no_device=False):
        from types import SimpleNamespace
        from unittest import mock
        self.save_config()
        self.final = self.base / "final"
        calls = []

        def fake(cmd, **kwargs):
            calls.append(cmd)
            if cmd == ["adb", "devices"]:
                if error:
                    raise error
                return SimpleNamespace(returncode=0, stdout=devices)
            raise AssertionError(f"unexpected subprocess: {cmd}")

        args = argparse.Namespace(root=str(self.root), config=None, previous=str(self.inputs),
                                  out=str(self.final), commit=COMMIT, no_device=no_device)
        with mock.patch.object(se.subprocess, "run", side_effect=fake), \
             contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = se.replay_mobile(args)
        return code, calls

    def test_preflight_starts_emulator_only_for_valid_tv_result(self):
        self.prepare_tv_result()
        self.assertEqual("needed=true", self.decision())
        p = self.inputs / "tv/evidence" / FLOW / "result.json"
        original = p.read_text()
        p.write_text("not json")
        self.assertEqual("needed=false", self.decision())
        p.write_text(original)
        self.write_tests("tv", [])
        self.assertEqual("needed=false", self.decision())

    def test_earlier_gates_without_artifacts_skip_adb_and_fail_report(self):
        shutil.rmtree(self.inputs / "mobile")
        shutil.rmtree(self.inputs / "tv")
        self.assertEqual("needed=false", self.decision())
        code, calls = self.replay_with_adb(no_device=True)
        self.assertEqual(1, code)
        self.assertEqual([], calls)
        state = json.loads((self.final / "mobile/run.json").read_text())
        self.assertEqual("failed", state["resultReplay"][FLOW]["status"])
        self.assertEqual([], list((self.final / "mobile").rglob("result.json")))
        args = argparse.Namespace(
            root=str(self.root), config=None, inputs=str(self.final), out=str(self.out),
            commit=COMMIT, artifact="screen-evidence", summary=None,
            require_heavy_gates=True, require_result_replay=True,
        )
        with contextlib.redirect_stdout(io.StringIO()):
            code = se.report(args)
        data = json.loads((self.out / "report.json").read_text())
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "TV result is missing or invalid")

    def test_missing_tv_result_never_calls_adb_even_if_device_exists(self):
        (self.inputs / "tv/evidence" / FLOW / "result.json").unlink()
        self.assertEqual("needed=false", self.decision())
        code, calls = self.replay_with_adb(devices="List of devices attached\nemulator-5554\tdevice\n")
        self.assertEqual(1, code)
        self.assertEqual([], calls)
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "TV result is missing")

    def test_unavailable_device_only_checks_devices_and_fails(self):
        import subprocess
        self.prepare_tv_result()
        cases = [
            {"devices": "List of devices attached\n"},
            {"devices": "List of devices attached\nemulator-5554\toffline\n"},
            {"devices": "List of devices attached\nemulator-5554\tunauthorized\n"},
            {"error": FileNotFoundError("adb not found")},
            {"error": subprocess.CalledProcessError(1, ["adb", "devices"])},
        ]
        for case in cases:
            with self.subTest(case=case):
                code, calls = self.replay_with_adb(**case)
                self.assertEqual(1, code)
                self.assertEqual([["adb", "devices"]], calls)
                code, data = self.final_report()
                self.assertEqual(1, code)
                self.assert_mobile_missing(data, "mobile replay unable to run")

    def test_no_device_mode_never_calls_adb_with_valid_result(self):
        self.prepare_tv_result()
        code, calls = self.replay_with_adb(
            devices="List of devices attached\nemulator-5554\tdevice\n", no_device=True)
        self.assertEqual(1, code)
        self.assertEqual([], calls)
        code, data = self.final_report()
        self.assertEqual(1, code)
        self.assert_mobile_missing(data, "without a device")

    def test_workflow_uses_pillow_wheels_and_checks_results_before_emulator(self):
        import re
        workflow = (REPO / ".github/workflows/ci.yml").read_text()
        installer = (REPO / ".github/screen-evidence/install_pillow.sh").read_text()
        self.assertEqual(4, workflow.count("bash .github/screen-evidence/install_pillow.sh"))
        self.assertNotIn("pillow==11.1.0", workflow + installer)
        installs = re.findall(r"python3 -m pip install [^\n]+", installer)
        self.assertEqual(2, len(installs))
        for line in installs:
            self.assertIn("--only-binary=:all:", line)
            self.assertIn("pillow==13.0.0", line)
        replay = workflow[workflow.index("\n  heavy-mobile-result:\n"):workflow.index("\n  screen-evidence:\n")]
        self.assertLess(
            replay.index("name: screen-evidence-raw-tv"),
            replay.index("needs-replay --previous build/screen-evidence-input"))
        self.assertLess(
            replay.index("needs-replay --previous build/screen-evidence-input"),
            replay.index("uses: reactivecircus/android-emulator-runner@v2"))
        self.assertIn(
            "screen_evidence.py replay --previous build/screen-evidence-input --out build/screen-evidence-final --no-device",
            replay)

    def test_workflow_replays_mobile_after_tv_before_final_report(self):
        workflow = (REPO / ".github/workflows/ci.yml").read_text()
        start = workflow.index("\n  heavy-mobile-result:\n")
        end = workflow.index("\n  screen-evidence:\n")
        replay = workflow[start:end]
        final = workflow[end:]
        self.assertIn("needs: [heavy-mobile, heavy-tv]", replay)
        self.assertIn("name: screen-evidence-raw-tv", replay)
        self.assertIn("screen_evidence.py replay --previous build/screen-evidence-input", replay)
        self.assertIn("needs: [heavy-mobile, heavy-tv, heavy-mobile-result]", final)
        self.assertIn("name: screen-evidence-final-mobile", final)
        self.assertNotIn("name: screen-evidence-raw-mobile", final)
        self.assertIn("--require-result-replay", final)



if __name__ == "__main__":
    unittest.main()
