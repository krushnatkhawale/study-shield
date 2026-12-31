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


if __name__ == "__main__":
    unittest.main()
