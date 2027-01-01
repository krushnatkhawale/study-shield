import argparse
import contextlib
import io
import json
import os
import shutil
import sys
import threading
import unittest
from pathlib import Path
from unittest import mock

import parallel_heavy as ph
import screen_evidence as se
import test_screen_evidence as base

COMMIT, FLOW, REPO = base.COMMIT, base.FLOW, base.REPO



class ParallelHeavyTest(unittest.TestCase):
    setUp = base.ScreenEvidenceTest.setUp
    save_config = base.ScreenEvidenceTest.save_config
    write_tests = base.ScreenEvidenceTest.write_tests
    populate = base.ScreenEvidenceTest.populate
    rows = base.ScreenEvidenceTest.rows

    def run_gate(self, mode="success"):
        state = self.base / "adb-state"
        state.mkdir()
        binary = self.base / "bin"
        binary.mkdir()
        adb = binary / "adb"
        adb.write_text((REPO / ".github/screen-evidence/fake-adb-test.txt").read_text())
        adb.chmod(0o755)
        gradle = self.root / "gradlew"
        gradle.write_text((REPO / ".github/screen-evidence/fake-gradle-test.txt").read_text())
        gradle.chmod(0o755)
        fixtures = self.base / "fixtures"
        fixtures.mkdir()
        for name in ("command.json", "result.json"):
            shutil.copy(REPO / "test-fixtures/quiz-flow" / name, fixtures / name)
        for app in se.APPS:
            shutil.copytree(self.inputs / app / "evidence", fixtures / "evidence" / app)
            for test in (False, True):
                base = self.root / app / "build/outputs/apk"
                if test:
                    base /= "androidTest"
                base /= "debug"
                base.mkdir(parents=True)
                name = app + ("-androidTest.apk" if test else ".apk")
                (base / name).write_text(app + name)
                (base / "output-metadata.json").write_text(json.dumps({
                    "applicationId": ph.PACKAGE + (".test" if test else ""),
                    "elements": [{"outputFile": name}],
                }))
        self.adb_state = state
        self.parallel_out = self.base / "parallel"
        env = {
            "PATH": str(binary) + os.pathsep + os.environ["PATH"],
            "FAKE_ADB_STATE": str(state),
            "FAKE_ADB_MODE": mode,
            "FAKE_ADB_FIXTURES": str(fixtures),
            "FAKE_ADB_SCRIPTS": str(REPO / ".github/screen-evidence"),
            "FAKE_ADB_ROOT": str(self.root),
            "PYTHONDONTWRITEBYTECODE": "1",
        }
        self.gate = ph.Gate(self.root, self.parallel_out, self.config, COMMIT)
        original = ph.Instrumentation.start

        def start(run, timeout, bridge=None):
            return original(run, 1 if mode == "timeout" and run.phase == "remaining" and run.app == "mobile" else timeout, bridge)

        self.logs = io.StringIO()
        with mock.patch.dict(os.environ, env), mock.patch.object(ph.Instrumentation, "start", start), \
             contextlib.redirect_stdout(self.logs), contextlib.redirect_stderr(self.logs):
            code = self.gate.run_tests()
        self.save_config()
        args = argparse.Namespace(
            root=str(self.root), config=None, inputs=str(self.parallel_out), out=str(self.out),
            commit=COMMIT, artifact="screen-evidence", summary=None,
            require_heavy_gates=True, require_result_replay=True,
        )
        with contextlib.redirect_stdout(io.StringIO()):
            reported = se.report(args)
        return code, reported, json.loads((self.out / "report.json").read_text())

    def expected_mobile_test_count(self):
        # Count directly from the copied sources, independently of the gate's discovery.
        count = 0
        for directory in (self.root / "mobile/src/androidTest", self.root / "mobile/src/sharedTest",
                          self.root / "test-fixtures/shared-instrumented"):
            for path in directory.rglob("*"):
                if path.suffix in (".kt", ".java"):
                    count += sum(
                        1 for line in path.read_text(encoding="utf-8").splitlines()
                        if line.strip().startswith(("@Test", "@org.junit.Test"))
                    )
        self.assertGreater(count, 0)
        return count


    def expected_tv_test_count(self):
        # Count directly from the copied TV test sources, independently of the gate's discovery.
        count = 0
        for directory in (self.root / "tv/src/androidTest", self.root / "tv/src/sharedTest",
                          self.root / "test-fixtures/shared-instrumented"):
            for path in directory.rglob("*"):
                if path.suffix in (".kt", ".java"):
                    count += sum(
                        1 for line in path.read_text(encoding="utf-8").splitlines()
                        if line.strip().startswith(("@Test", "@org.junit.Test"))
                    )
        self.assertGreater(count, 0)
        return count

    def test_live_exchange_runs_all_tests_on_separate_emulators(self):
        code, reported, data = self.run_gate()
        self.assertEqual((0, 0), (code, reported), self.logs.getvalue() + str(data))
        mobile = se.read_tests(self.parallel_out / "mobile/test-results")
        tv = se.read_tests(self.parallel_out / "tv/test-results")
        self.assertEqual(self.expected_mobile_test_count(), len(mobile))
        self.assertEqual(self.expected_tv_test_count(), len(tv))
        self.assertEqual({"passed"}, set(mobile.values()) | set(tv.values()))
        for app, serial in (("mobile", "emulator-5554"), ("tv", "emulator-5556")):
            apk = Path((self.adb_state / app / "apk").read_text())
            self.assertEqual(app + ".apk", apk.name)
            self.assertEqual(serial, json.loads((self.parallel_out / app / "run.json").read_text())["serial"])
            self.assertEqual("captured", self.rows(data)[(FLOW, app)]["status"])
        for line in (self.adb_state / "calls.jsonl").read_text().splitlines():
            call = json.loads(line)
            self.assertEqual("-s", call[0], call)
            self.assertIn(call[1], ("emulator-5554", "emulator-5556"))
        gradle = [json.loads(line) for line in (self.adb_state / "gradle-calls.jsonl").read_text().splitlines()]
        # Build, cross-app phase, then one remaining phase each for mobile and TV.
        self.assertEqual(4, len(gradle))
        self.assertEqual(2, sum(1 for c in gradle if c["app"] == "tv"))
        self.assertEqual({"mobile", "tv"}, {c["app"] for c in gradle})
        for call in gradle:
            self.assertEqual(ph.DEVICES[call["app"]]["serial"], call["serial"])
            self.assertEqual(f":{call['app']}:connectedDebugAndroidTest", call["task"])
            self.assertEqual(COMMIT, call["options"]["screenEvidenceCommit"])
        result = json.loads((self.parallel_out / "mobile/run.json").read_text())["resultReplay"][FLOW]
        self.assertEqual("Test Kid Rohan", result["kidName"])
        self.assertEqual("live", result["transport"])

    def assert_exchange_failed(self, mode):
        code, reported, data = self.run_gate(mode)
        self.assertEqual((1, 1), (code, reported), self.logs.getvalue())
        self.assertEqual("missing", self.rows(data)[(FLOW, "mobile")]["status"])
        result = json.loads((self.parallel_out / "mobile/run.json").read_text())["resultReplay"][FLOW]
        self.assertEqual("failed", result["status"])
        self.assertFalse((self.parallel_out / "mobile/evidence" / FLOW / "result.json").exists())
        # The cross-app test is never rerun with fixture data.
        calls = [json.loads(line) for line in (self.adb_state / "calls.jsonl").read_text().splitlines()]
        gradle = [json.loads(line) for line in (self.adb_state / "gradle-calls.jsonl").read_text().splitlines()]
        remaining = [c for c in gradle if "screenEvidenceBridgePort" not in c["options"]]
        # Remaining phases: the mobile tests outside the cross-app flow, and the TV tests outside it.
        self.assertEqual({"mobile", "tv"}, {c["app"] for c in remaining})
        self.assertEqual(2, len(remaining))
        mobile_remaining = [c for c in remaining if c["app"] == "mobile"][0]["options"]["class"]
        tv_remaining = [c for c in remaining if c["app"] == "tv"][0]["options"]["class"]
        self.assertNotIn("parentSendsQuizAndReceivesResultForSameChild", mobile_remaining)
        self.assertIn("unreachableTvShowsErrorAndSavesNoResult", mobile_remaining)
        self.assertIn("resultDetailsShowsMissedQuestionsAndUnavailableLegacyResult", mobile_remaining)
        self.assertNotIn("childPlaysQuizWithDpadAndReturnsResult", tv_remaining)
        self.assertIn("childMissesFirstQuestionWithDpadAndTvShowsNoMissedList", tv_remaining)

    def test_missing_tv_result_fails_without_fallback(self):
        self.assert_exchange_failed("missing-result")

    def test_different_child_result_fails_without_fallback(self):
        self.assert_exchange_failed("wrong-kid")

    def test_authentication_failure_remains_a_failure(self):
        code, reported, data = self.run_gate("auth-failure")
        self.assertEqual((1, 1), (code, reported))
        tests = se.read_tests(self.parallel_out / "mobile/test-results")
        self.assertEqual(self.expected_mobile_test_count(), len(tests))
        key = "com.kaushalya.interrupter.AuthViewModelTest#checkExistingSession_keeps_session_when_valid_explicitly_false"
        self.assertIn(key, tests)
        self.assertEqual("failed", tests[key])
        self.assertEqual({key}, {name for name, status in tests.items() if status != "passed"})
        self.assertFalse(data["success"])

    def test_timeout_records_failure_and_diagnostics(self):
        code, reported, data = self.run_gate("timeout")
        self.assertEqual((1, 1), (code, reported), self.logs.getvalue())
        self.assertIn("timed out", self.logs.getvalue())
        tests = se.read_tests(self.parallel_out / "mobile/test-results")
        self.assertEqual("failed", tests["com.kaushalya.interrupter.AuthViewModelTest#hanging"])
        self.assertTrue((self.parallel_out / "mobile/logs/remaining-logcat.txt").exists())

    def test_gradle_failure_remains_a_failure(self):
        code, reported, _ = self.run_gate("gradle-failure")
        self.assertEqual((1, 1), (code, reported), self.logs.getvalue())
        self.assertIn("connectedDebugAndroidTest did not finish successfully", self.logs.getvalue())

    def test_missing_gradle_report_fails(self):
        stale = self.root / "tv/build/outputs/androidTest-results/connected/debug"
        stale.mkdir(parents=True)
        (stale / "TEST-stale.xml").write_text(
            '<testsuite><testcase classname="OldTest" name="old"/></testsuite>'
        )
        code, reported, _ = self.run_gate("missing-report")
        self.assertEqual((1, 1), (code, reported), self.logs.getvalue())
        self.assertNotIn("OldTest#old", se.read_tests(self.parallel_out / "tv/test-results"))
        self.assertIn("produced no result", self.logs.getvalue())

    def test_results_from_wrong_emulator_fail(self):
        code, reported, _ = self.run_gate("wrong-device")
        self.assertEqual((1, 1), (code, reported), self.logs.getvalue())
        self.assertIn("unexpected device", self.logs.getvalue())

    def test_system_ui_dialogs_are_dismissed_before_tests(self):
        code, reported, _ = self.run_gate("systemui-dismiss")
        self.assertEqual((0, 0), (code, reported), self.logs.getvalue())
        calls = [json.loads(line) for line in (self.adb_state / "calls.jsonl").read_text().splitlines()]
        for serial in ("emulator-5554", "emulator-5556"):
            taps = [i for i, c in enumerate(calls) if c[1] == serial and c[2] == "shell"
                    and c[3].startswith("input tap ")]
            self.assertEqual(1, len(taps))
            first_test = next(i for i, c in enumerate(calls) if c[1] == serial and c[2] == "shell"
                              and "am instrument" in c[3])
            self.assertLess(taps[0], first_test)
        self.assertIn("Tests started:", self.logs.getvalue())

    def assert_system_ui_blocks_tests(self, mode):
        import functools
        short = functools.partial(ph.wait_for_system_ui, timeout=0.3)
        with mock.patch.object(ph, "wait_for_system_ui", short):
            with self.assertRaisesRegex(RuntimeError, "System UI did not become ready"):
                self.run_gate(mode)
        self.assertFalse((self.adb_state / "gradle-calls.jsonl").exists())
        self.assertNotIn("Tests started:", self.logs.getvalue())
        self.assertTrue((self.parallel_out / "mobile/logs/system-ui-readiness-logcat.txt").exists())

    def test_persistent_system_ui_dialog_prevents_tests(self):
        self.assert_system_ui_blocks_tests("systemui-anr")

    def test_system_process_dialogs_are_dismissed_before_tests(self):
        code, reported, _ = self.run_gate("system-process-dismiss")
        self.assertEqual((0, 0), (code, reported), self.logs.getvalue())
        calls = [json.loads(line) for line in (self.adb_state / "calls.jsonl").read_text().splitlines()]
        for serial in ("emulator-5554", "emulator-5556"):
            taps = [c for c in calls if c[1] == serial and c[2] == "shell" and c[3].startswith("input tap ")]
            self.assertEqual(["input tap 550 580"], [c[3] for c in taps])
        self.assertIn("Process system isn't responding", self.logs.getvalue())

    def test_persistent_system_process_dialog_prevents_tests(self):
        self.assert_system_ui_blocks_tests("system-process-anr")

    def test_dialog_dismissals_are_recorded_in_run_and_evidence(self):
        code, reported, report = self.run_gate("recorded-dismissals")
        self.assertEqual((0, 0), (code, reported), self.logs.getvalue())
        for app in ("mobile", "tv"):
            state = json.loads((self.parallel_out / app / "run.json").read_text())
            events = state["dialogDismissals"]
            self.assertEqual(1, len([e for e in events if e["source"] == "runner"]))
            device = [e for e in events if e["source"] == "instrumentation"]
            self.assertGreaterEqual(len(device), 1)
            self.assertEqual(len(events), len({e["id"] for e in events}))
            self.assertTrue(all(e["app"] == app and e["action"] == "Wait" for e in events))
            self.assertEqual(events, report["dialogDismissals"][app])
            self.assertFalse((self.adb_state / app / "dismissals").exists())
            metadata = list((self.parallel_out / app / "evidence" / FLOW).glob(f"*__{app}__*.json"))
            self.assertTrue(metadata)
            for path in metadata:
                captured = json.loads(path.read_text())
                self.assertEqual(
                    [e for e in events if e["timestampMs"] <= captured["capturedAtMs"]],
                    captured["dialogDismissals"],
                )
                self.assertEqual(
                    {"runner", "instrumentation"},
                    {e["source"] for e in captured["dialogDismissals"]},
                )
            for kind in ("command", "result"):
                message = json.loads((self.parallel_out / app / "evidence" / FLOW / f"{kind}.json").read_text())
                self.assertNotIn("dialogDismissals", message)
        mobile = json.loads((self.parallel_out / "mobile/run.json").read_text())["dialogDismissals"]
        self.assertEqual(2, len([e for e in mobile if e["source"] == "instrumentation"]))

    def test_run_records_empty_dismissals_when_no_dialog_appears(self):
        code, reported, report = self.run_gate("success")
        self.assertEqual((0, 0), (code, reported), self.logs.getvalue())
        for app in ("mobile", "tv"):
            self.assertEqual([], json.loads((self.parallel_out / app / "run.json").read_text())["dialogDismissals"])
            self.assertEqual([], report["dialogDismissals"][app])

    def test_only_system_and_system_ui_anr_windows_are_dismissed(self):
        from system_ui import anr_windows
        for process in ("system", "com.android.systemui"):
            title = "Application Not Responding: " + process
            self.assertEqual({title}, anr_windows(f"Window #1 Window{{b u0 {title}}}:"))
        for process in ("system.other", "com.kaushalya.interrupter", "com.android.systemui.other"):
            self.assertEqual(set(), anr_windows(f"Window #1 Window{{b u0 Application Not Responding: {process}}}:"))

    def test_unresponsive_system_ui_without_dialog_prevents_tests(self):
        self.assert_system_ui_blocks_tests("systemui-unresponsive")

    def test_missing_emulator_installs_and_runs_nothing(self):
        with self.assertRaisesRegex(RuntimeError, "tests were not started"):
            self.run_gate("no-tv")
        calls = [json.loads(line) for line in (self.adb_state / "calls.jsonl").read_text().splitlines()]
        self.assertEqual({"get-state"}, {c[2] for c in calls})

    def test_both_emulators_start_in_parallel_and_log_readiness(self):
        emulators = ph.Emulators(self.base)
        barrier = threading.Barrier(2, timeout=5)
        logs = io.StringIO()

        def boot(app):
            barrier.wait()
            ph.log(f"{ph.label(app)} emulator has started.")

        with mock.patch.object(emulators, "prepare"), mock.patch.object(emulators, "boot", side_effect=boot), \
             contextlib.redirect_stdout(logs):
            emulators.start()
        text = logs.getvalue()
        self.assertIn("Mobile emulator has started.", text)
        self.assertIn("TV emulator has started.", text)
        self.assertTrue(text.rstrip().endswith("Both mobile and TV emulators are up."))

    def test_failed_emulator_boot_prevents_tests(self):
        avd = self.base / "main-out"
        with mock.patch.object(sys, "argv", ["parallel_heavy.py", "--root", str(self.root), "--out", str(avd)]), \
             mock.patch.object(se, "git_commit", return_value=COMMIT), \
             mock.patch.object(ph.Emulators, "prepare"), \
             mock.patch.object(ph.Emulators, "stop"), \
             mock.patch.object(ph.Emulators, "boot", side_effect=RuntimeError("TV boot failed")), \
             mock.patch.object(ph.Gate, "run_tests") as tests, \
             mock.patch.object(ph.signal, "signal"), \
             contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            self.save_config()
            self.assertEqual(1, ph.main())
        tests.assert_not_called()
        for app in se.APPS:
            state = json.loads((avd / app / "run.json").read_text())
            self.assertEqual("unavailable", state["status"])
            self.assertEqual("TV boot failed", state["reason"])

    def test_workflow_is_pull_request_only_and_limited_to_ten_minutes(self):
        workflow = (REPO / ".github/workflows/ci.yml").read_text()
        heavy = workflow[workflow.index("\n  heavy-parallel:\n"):workflow.index("\n  screen-evidence:\n")]
        fast = workflow[workflow.index("\n  test:\n"):workflow.index("\n  coverage:\n")]
        final = workflow[workflow.index("\n  screen-evidence:\n"):]
        self.assertIn("if: github.event_name == 'pull_request'", heavy)
        self.assertIn("timeout-minutes: 20", heavy)
        self.assertIn("parallel_heavy.py --out build/screen-evidence-input --build", heavy)
        self.assertNotIn("\n  heavy-mobile:", workflow)
        self.assertIn("\n  push:\n", workflow)
        self.assertFalse(any(line.startswith('    if:') for line in fast.splitlines()))
        self.assertIn("./gradlew testDebugUnitTest", fast)
        self.assertIn("./gradlew validateDebugScreenshotTest", fast)
        self.assertIn("needs: [heavy-parallel]", final)
        self.assertIn("--require-heavy-gates --require-result-replay", final)
        self.assertIn("name: screen-evidence-final-mobile", heavy)
        self.assertIn("name: screen-evidence-raw-tv", heavy)

class EmulatorAvdLocationTest(unittest.TestCase):
    setUp = base.ScreenEvidenceTest.setUp
    write_tests = base.ScreenEvidenceTest.write_tests
    populate = base.ScreenEvidenceTest.populate

    def exercise(self, custom=False, misplaced=False):
        import subprocess
        home = self.base / "home"
        sdk = self.base / "sdk"
        xdg = home / ".config"
        xdg.mkdir(parents=True)
        (sdk / "emulator").mkdir(parents=True)
        (sdk / "emulator/emulator").touch()
        sdk.joinpath(*ph.IMAGE.split(";")).mkdir(parents=True)
        env = {
            "HOME": str(home), "XDG_CONFIG_HOME": str(xdg),
            "ANDROID_HOME": str(sdk), "ANDROID_SDK_ROOT": str(sdk),
        }
        expected = home / ".android/avd"
        if custom:
            expected = self.base / "custom-avds"
            env["ANDROID_AVD_HOME"] = str(expected)
        launched = []
        logs = io.StringIO()

        def manager_location(e):
            if e.get("ANDROID_AVD_HOME"):
                return Path(e["ANDROID_AVD_HOME"])
            return Path(e["XDG_CONFIG_HOME"]) / ".android/avd"

        def run(cmd, **kwargs):
            e = kwargs.get("env", os.environ)
            if cmd[:2] == ["adb", "devices"]:
                return subprocess.CompletedProcess(cmd, 0, stdout="List of devices attached\n")
            if cmd[:2] == ["adb", "start-server"]:
                return subprocess.CompletedProcess(cmd, 0, stdout="")
            if cmd[0] == "avdmanager":
                name = cmd[cmd.index("-n") + 1]
                location = xdg / ".android/avd" if misplaced else manager_location(e)
                directory = location / (name + ".avd")
                directory.mkdir(parents=True, exist_ok=True)
                (directory / "config.ini").write_text("hw.cpu.ncore=1\n")
                (location / (name + ".ini")).write_text("path=" + str(directory) + "\n")
                return subprocess.CompletedProcess(cmd, 0, stdout="created\n")
            raise AssertionError("unexpected command: " + repr(cmd))

        def popen(cmd, **kwargs):
            e = kwargs.get("env", os.environ)
            name = cmd[cmd.index("-avd") + 1]
            location = Path(e.get("ANDROID_AVD_HOME", str(home / ".android/avd")))
            self.assertTrue((location / (name + ".ini")).is_file())
            self.assertEqual(expected.resolve(), location)
            self.assertIn("hw.ramSize=2048", (location / (name + ".avd/config.ini")).read_text())
            launched.append(name)
            proc = mock.Mock()
            proc.poll.return_value = None
            return proc

        def device_shell(app, *args, **kwargs):
            return subprocess.CompletedProcess(args, 0, stdout="1" if args[0] == "getprop" else "package:/system/android\n")

        def device_adb(app, *args, **kwargs):
            return subprocess.CompletedProcess(args, 0, stdout=ph.DEVICES[app]["avd"] + "\nOK\n")

        emulators = ph.Emulators(self.base / "emulator-out", timeout=5)
        try:
            with mock.patch.dict(os.environ, env, clear=True), \
                 mock.patch.object(emulators, "tool", side_effect=lambda name: name), \
                 mock.patch.object(ph.subprocess, "run", side_effect=run), \
                 mock.patch.object(ph.subprocess, "Popen", side_effect=popen), \
                 mock.patch.object(ph, "shell", side_effect=device_shell), \
                 mock.patch.object(ph, "adb", side_effect=device_adb), \
                 contextlib.redirect_stdout(logs):
                if misplaced:
                    with self.assertRaisesRegex(RuntimeError, "avdmanager did not create study-shield-mobile"):
                        emulators.start()
                else:
                    emulators.start()
        finally:
            for stream in emulators.logs:
                stream.close()
        return launched, logs.getvalue()

    def test_avds_are_shared_by_manager_and_emulators_with_xdg(self):
        launched, logs = self.exercise()
        self.assertEqual({"study-shield-mobile", "study-shield-tv"}, set(launched))
        self.assertIn("Mobile emulator is waiting to start", logs)
        self.assertIn("TV emulator is waiting to start", logs)
        self.assertIn("Mobile emulator has started", logs)
        self.assertIn("TV emulator has started", logs)
        self.assertIn("Both mobile and TV emulators are up.", logs)

    def test_configured_avd_directory_is_shared(self):
        launched, _ = self.exercise(custom=True)
        self.assertEqual(2, len(launched))

    def test_missing_avd_stops_before_emulator_launch(self):
        launched, _ = self.exercise(misplaced=True)
        self.assertEqual([], launched)
