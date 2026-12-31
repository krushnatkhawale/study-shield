#!/usr/bin/env python3
"""Run mobile and TV emulator tests together on two separate emulators."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shlex
import shutil
import signal
import socketserver
import subprocess
import sys
import threading
import time
import traceback
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import screen_evidence as se

DEVICES = {
    "mobile": {"port": 5554, "serial": "emulator-5554", "avd": "study-shield-mobile", "bridge": 18991},
    "tv": {"port": 5556, "serial": "emulator-5556", "avd": "study-shield-tv", "bridge": 18992},
}
IMAGE = "system-images;android-34;google_apis;x86_64"
PACKAGE = "com.kaushalya.interrupter"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
PRINT_LOCK = threading.Lock()
XML_CONTROL = dict.fromkeys(list(range(9)) + [11, 12] + list(range(14, 32)))


def log(message: str) -> None:
    with PRINT_LOCK:
        print(message, flush=True)


def label(app: str) -> str:
    return "Mobile" if app == "mobile" else "TV"


def adb(app: str, *args: str, check: bool = True, timeout: float = 30) -> subprocess.CompletedProcess:
    if app not in DEVICES:
        raise ValueError(f"unknown app: {app}")
    return subprocess.run(
        ["adb", "-s", DEVICES[app]["serial"], *args],
        check=check, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout,
    )


def shell(app: str, *args: str, **kwargs) -> subprocess.CompletedProcess:
    return adb(app, "shell", shlex.join(list(args)), **kwargs)


def stop_process(proc) -> None:
    if proc is None or proc.poll() is not None:
        return
    try:
        os.killpg(proc.pid, signal.SIGTERM)
    except ProcessLookupError:
        return
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(proc.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        proc.wait(timeout=5)


def write_json(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_suffix(path.suffix + ".tmp")
    temp.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")
    temp.replace(path)


class Bridge:
    """One cross-app flow. Each emulator connects through its own adb reverse tunnel."""

    def __init__(self, flow: str, timeout: float = 110):
        self.flow = flow
        self.timeout = timeout
        self.condition = threading.Condition()
        self.values = {}
        self.received = set()
        self.error = None
        self.servers = {}

    def abort(self, reason: str) -> None:
        with self.condition:
            if self.error is None:
                self.error = reason if "no fallback fixture" in reason else reason + "; no fallback fixture was used"
                log(f"{self.flow}: {self.error}")
            self.condition.notify_all()

    def handle(self, app: str, request: dict) -> dict:
        op, kind = request.get("op"), request.get("kind")
        sender = {"command": "mobile", "result": "tv"}.get(kind)
        if sender is None:
            raise ValueError("unknown cross-app message kind")
        receiver = "tv" if sender == "mobile" else "mobile"
        with self.condition:
            if op == "send":
                if app != sender:
                    raise ValueError(f"{app} cannot send {kind}")
                if self.error:
                    raise ValueError(self.error)
                if kind in self.values:
                    raise ValueError(f"duplicate {kind}")
                value = request.get("value")
                parsed = json.loads(value) if isinstance(value, str) else None
                if not isinstance(parsed, dict):
                    raise ValueError(f"{kind} is not a JSON object")
                name = parsed.get("kidName")
                if not isinstance(name, str) or not name:
                    raise ValueError(f"{kind} has no kidName")
                if kind == "result":
                    command = self.values.get("command")
                    if command is None or "command" not in self.received:
                        raise ValueError("TV result arrived before TV received the mobile command")
                    if name != json.loads(command)["kidName"]:
                        raise ValueError("kidName differs between mobile command and TV result")
                self.values[kind] = value
                log(f"{self.flow}: {app} sent {kind} for kidName={name}; forwarding to {receiver}.")
                self.condition.notify_all()
                return {"ok": True}
            if op == "receive":
                if app != receiver:
                    raise ValueError(f"{app} cannot receive {kind}")
                self.condition.wait_for(
                    lambda: kind in self.values or self.error is not None, timeout=self.timeout
                )
                if self.error:
                    raise ValueError(self.error)
                if kind not in self.values:
                    raise ValueError(f"timed out waiting for {kind}; no fallback fixture was used")
                self.received.add(kind)
                return {"ok": True, "value": self.values[kind]}
            raise ValueError("unknown bridge operation")

    def start(self) -> None:
        bridge = self
        for app in DEVICES:
            def make_handler(identity):
                class Handler(socketserver.StreamRequestHandler):
                    def handle(self):
                        self.connection.settimeout(bridge.timeout + 10)
                        try:
                            line = self.rfile.readline(1024 * 1024)
                            request = json.loads(line.decode("utf-8"))
                            response = bridge.handle(identity, request)
                        except Exception as e:
                            reason = str(e) or type(e).__name__
                            bridge.abort(reason)
                            response = {"ok": False, "error": reason}
                        try:
                            self.wfile.write((json.dumps(response) + "\n").encode("utf-8"))
                        except OSError:
                            pass
                return Handler

            class Server(socketserver.ThreadingTCPServer):
                daemon_threads = True
                allow_reuse_address = True

            server = Server(("127.0.0.1", 0), make_handler(app))
            self.servers[app] = server
            threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True).start()

    def connect(self) -> None:
        for app, server in self.servers.items():
            adb(app, "reverse", f"tcp:{DEVICES[app]['bridge']}", f"tcp:{server.server_address[1]}")

    def disconnect(self) -> None:
        for app in DEVICES:
            try:
                adb(app, "reverse", "--remove", f"tcp:{DEVICES[app]['bridge']}", check=False, timeout=5)
            except (OSError, subprocess.SubprocessError):
                pass

    def test_finished(self, app: str) -> None:
        expected = "command" if app == "mobile" else "result"
        with self.condition:
            missing = expected not in self.values
        if missing:
            self.abort(f"{app} test finished without sending {expected}")

    def close(self) -> None:
        for server in self.servers.values():
            server.shutdown()
            server.server_close()
        self.servers.clear()


class InstrumentationParser:
    def __init__(self, app: str, changed):
        self.app = app
        self.changed = changed
        self.bundle = {}
        self.last_key = None
        self.results = []
        self.active = None
        self.expected = 0
        self.finished = False
        self.finish_code = None

    def feed(self, raw: str) -> None:
        line = raw.rstrip("\r\n")
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            self.bundle[key] = value
            self.last_key = key
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            try:
                code = int(line.split(":", 1)[1].strip())
            except ValueError:
                return
            b = self.bundle
            cls, name = b.get("class"), b.get("test")
            try:
                self.expected = max(self.expected, int(b.get("numtests", "0")))
            except ValueError:
                pass
            if cls and name:
                if code == 1:
                    self.active = (cls, name)
                    log(f"[{self.app}] START {cls}#{name}")
                elif code in (0, -1, -2, -3, -4):
                    status = {0: "passed", -1: "failed", -2: "failed", -3: "skipped", -4: "skipped"}[code]
                    detail = b.get("stack", "")
                    self.results.append({"class": cls, "name": name, "status": status, "detail": detail})
                    self.active = None
                    log(f"[{self.app}] {status.upper()} {cls}#{name}")
                    if status == "failed" and detail:
                        log(f"[{self.app}] {detail}")
                    self.changed()
            self.bundle = {}
            self.last_key = None
        elif line.startswith("INSTRUMENTATION_CODE:"):
            self.finished = True
            try:
                self.finish_code = int(line.split(":", 1)[1].strip())
            except ValueError:
                self.finish_code = None
            self.last_key = None
        elif line.startswith(("INSTRUMENTATION_RESULT:", "INSTRUMENTATION_FAILED:")):
            if line.startswith("INSTRUMENTATION_FAILED:"):
                log(f"[{self.app}] {line}")
            self.last_key = None
        elif self.last_key:
            self.bundle[self.last_key] = self.bundle.get(self.last_key, "") + "\n" + line


class Instrumentation:
    def __init__(self, gate, app: str, phase: str, tests: list[str] | None = None,
                 exclude: list[str] | None = None, live: bool = False):
        self.gate = gate
        self.app = app
        self.phase = phase
        self.tests = tests
        self.exclude = exclude or []
        self.live = live
        self.lock = threading.RLock()
        self.parser = InstrumentationParser(app, self.save)
        self.xml = gate.out / app / "test-results" / f"{phase}.xml"
        self.proc = None
        self.thread = None
        self.done = threading.Event()
        self.success = False
        self.errors = []
        self.bridge = None

    def save(self) -> None:
        with self.lock:
            suite = ET.Element("testsuite", name=f"{self.app}-{self.phase}", tests=str(len(self.parser.results)))
            for result in self.parser.results:
                case = ET.SubElement(suite, "testcase", classname=result["class"], name=result["name"])
                if result["status"] in ("failed", "skipped"):
                    tag = "failure" if result["status"] == "failed" else "skipped"
                    ET.SubElement(case, tag).text = result["detail"].translate(XML_CONTROL)
            self.xml.parent.mkdir(parents=True, exist_ok=True)
            ET.ElementTree(suite).write(self.xml, encoding="utf-8")

    def error(self, reason: str, tests=None) -> None:
        with self.lock:
            self.errors.append(reason)
            names = tests or [self.parser.active or ("HeavyGate", f"{self.app}-{self.phase}")]
            for cls, name in names:
                if not any(r["class"] == cls and r["name"] == name and r["status"] == "failed"
                           for r in self.parser.results):
                    self.parser.results.append({"class": cls, "name": name, "status": "failed", "detail": reason})
            self.success = False
            self.save()
            log(f"[{self.app}] {reason}")

    def start(self, timeout: float, bridge: Bridge | None = None):
        self.bridge = bridge
        self.save()
        self.thread = threading.Thread(target=self._run, args=(timeout,), daemon=True)
        self.thread.start()
        return self

    def _run(self, timeout: float) -> None:
        app = self.app
        try:
            args = [
                "am", "instrument", "-w", "-r",
                "-e", "screenEvidenceFlows", ",".join(self.gate.capture_flows(app)),
                "-e", "screenEvidenceCommit", self.gate.commit,
            ]
            if self.tests is not None:
                args += ["-e", "class", ",".join(self.tests)]
            if self.exclude:
                args += ["-e", "notClass", ",".join(self.exclude)]
            if self.live:
                args += ["-e", "screenEvidenceBridgePort", str(DEVICES[app]["bridge"])]
            args.append(RUNNER)
            cmd = ["adb", "-s", DEVICES[app]["serial"], "shell", shlex.join(args)]
            output = self.gate.out / app / "logs" / f"{self.phase}.log"
            output.parent.mkdir(parents=True, exist_ok=True)
            self.proc = subprocess.Popen(
                cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                errors="replace", start_new_session=True,
            )

            def read():
                with output.open("w", encoding="utf-8") as f:
                    for line in self.proc.stdout:
                        f.write(line)
                        f.flush()
                        with self.lock:
                            self.parser.feed(line)

            reader = threading.Thread(target=read, daemon=True)
            reader.start()
            limit = min(timeout, max(1, self.gate.deadline - time.monotonic()))
            try:
                code = self.proc.wait(timeout=limit)
            except subprocess.TimeoutExpired:
                self.error(f"{self.phase} timed out after {int(limit)} seconds")
                self.gate.diagnostics(app, self.phase)
                self.stop()
                self.parser.active = None
                code = -1
            reader.join(timeout=5)
            with self.lock:
                p = self.parser
                if p.active:
                    self.error(f"instrumentation ended before {p.active[0]}#{p.active[1]} finished")
                if code != 0 or not p.finished or p.finish_code != -1:
                    self.error(f"{self.phase} instrumentation did not finish successfully (exit {code}, code {p.finish_code})")
                completed = {r["class"] + "#" + r["name"] for r in p.results}
                missing = [t for t in (self.tests or []) if t not in completed]
                if missing:
                    self.error("required tests produced no result: " + ", ".join(missing),
                               [tuple(t.split("#", 1)) for t in missing])
                if len(p.results) < p.expected:
                    self.error(f"instrumentation completed {len(p.results)} of {p.expected} tests")
                if not p.results:
                    self.error(f"{self.phase} produced no test results")
                self.success = (
                    not self.errors and bool(p.results)
                    and all(r["status"] != "failed" for r in p.results)
                )
        except Exception as e:
            self.error(f"{self.phase} could not run: {e}")
            self.stop()
            self.success = False
        finally:
            if self.bridge:
                self.bridge.test_finished(app)
            self.save()
            self.done.set()

    def stop(self) -> None:
        try:
            shell(self.app, "am", "force-stop", PACKAGE, check=False, timeout=5)
        except (OSError, subprocess.SubprocessError):
            pass
        stop_process(self.proc)

    def wait(self) -> bool:
        while not self.done.wait(timeout=0.5):
            pass
        return self.success


class Emulators:
    def __init__(self, out: Path, timeout: float = 240):
        self.out = out
        self.timeout = timeout
        self.processes = {}
        self.logs = []
        self.lock = threading.Lock()
        self.cancelled = threading.Event()

    def sdk(self) -> Path:
        value = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if not value:
            raise RuntimeError("ANDROID_HOME or ANDROID_SDK_ROOT is not set")
        return Path(value)

    def tool(self, name: str) -> str:
        found = shutil.which(name)
        if found:
            return found
        sdk = self.sdk()
        candidates = [
            sdk / "cmdline-tools" / "latest" / "bin" / name,
            *sorted((sdk / "cmdline-tools").glob(f"*/bin/{name}")),
            sdk / "platform-tools" / name,
            sdk / "emulator" / name,
        ]
        for path in candidates:
            if path.is_file():
                return str(path)
        raise RuntimeError(f"Android SDK tool not found: {name}")

    def prepare(self) -> None:
        for app, d in DEVICES.items():
            log(f"{label(app)} emulator is waiting to start ({d['serial']}).")
        sdk = self.sdk()
        image_dir = sdk.joinpath(*IMAGE.split(";"))
        if not (sdk / "emulator" / "emulator").exists() or not image_dir.exists():
            log("Installing Android emulator and API 34 system image.")
            proc = subprocess.run(
                [self.tool("sdkmanager"), "--install", "emulator", IMAGE, "--channel=0"],
                input="y\n" * 100, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                timeout=240,
            )
            if proc.returncode:
                raise RuntimeError("Android emulator SDK installation failed:\n" + proc.stdout[-4000:])
        subprocess.run(["adb", "start-server"], check=True, timeout=30)
        existing = subprocess.run(["adb", "devices"], check=True, text=True,
                                  stdout=subprocess.PIPE, timeout=30).stdout
        serials = {line.split()[0] for line in existing.splitlines()[1:] if line.strip()}
        occupied = [d["serial"] for d in DEVICES.values() if d["serial"] in serials]
        if occupied:
            raise RuntimeError("emulator serials are already in use: " + ", ".join(occupied))

        avd_home = Path(os.environ.get("ANDROID_AVD_HOME",
                        str(Path(os.environ.get("ANDROID_USER_HOME", str(Path.home() / ".android"))) / "avd")))
        for d in DEVICES.values():
            subprocess.run(
                [self.tool("avdmanager"), "create", "avd", "--force", "-n", d["avd"],
                 "--package", IMAGE, "--device", "pixel_6"],
                input="no\n", text=True, check=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                timeout=60,
            )
            config = avd_home / f"{d['avd']}.avd" / "config.ini"
            if config.exists():
                with config.open("a", encoding="utf-8") as f:
                    f.write("\nhw.ramSize=2048\nhw.cpu.ncore=2\n")

    def boot(self, app: str) -> None:
        d = DEVICES[app]
        directory = self.out / app / "logs"
        directory.mkdir(parents=True, exist_ok=True)
        stream = (directory / "emulator.log").open("w", encoding="utf-8")
        with self.lock:
            self.logs.append(stream)
            if self.cancelled.is_set():
                raise RuntimeError("emulator startup cancelled")
            proc = subprocess.Popen(
                [str(self.sdk() / "emulator" / "emulator"), "-port", str(d["port"]),
                 "-avd", d["avd"], "-no-window", "-gpu", "swiftshader_indirect",
                 "-noaudio", "-no-boot-anim", "-no-snapshot", "-memory", "2048", "-cores", "2"],
                stdout=stream, stderr=subprocess.STDOUT, start_new_session=True,
            )
            self.processes[app] = proc
        deadline = time.monotonic() + self.timeout
        while time.monotonic() < deadline:
            if self.cancelled.is_set():
                raise RuntimeError(f"{label(app)} emulator startup cancelled")
            if proc.poll() is not None:
                raise RuntimeError(f"{label(app)} emulator exited during startup with code {proc.returncode}")
            try:
                boot = shell(app, "getprop", "sys.boot_completed", check=False, timeout=10)
                if boot.returncode == 0 and boot.stdout.strip() == "1":
                    pm = shell(app, "pm", "path", "android", check=False, timeout=10)
                    if pm.returncode == 0 and "package:" in pm.stdout:
                        identity = adb(app, "emu", "avd", "name", timeout=10).stdout.splitlines()
                        if not identity or identity[0].strip() != d["avd"]:
                            raise RuntimeError(f"{d['serial']} is not the {label(app)} emulator")
                        for setting in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
                            shell(app, "settings", "put", "global", setting, "0")
                        if app == "tv":
                            shell(app, "wm", "size", "1920x1080")
                            shell(app, "wm", "density", "240")
                        shell(app, "input", "keyevent", "82")
                        log(f"{label(app)} emulator has started ({d['serial']}, {d['avd']}).")
                        return
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                pass
            self.cancelled.wait(1)
        raise RuntimeError(f"{label(app)} emulator did not start within {int(self.timeout)} seconds")

    def start(self) -> None:
        self.prepare()
        pool = ThreadPoolExecutor(max_workers=2)
        futures = [pool.submit(self.boot, app) for app in DEVICES]
        success = False
        try:
            while not all(f.done() for f in futures):
                for f in futures:
                    if f.done() and f.exception():
                        raise f.exception()
                time.sleep(0.2)
            for f in futures:
                f.result()
            success = True
            log("Both mobile and TV emulators are up.")
        finally:
            if not success:
                self.cancelled.set()
            pool.shutdown(wait=True)

    def stop(self) -> None:
        self.cancelled.set()
        with self.lock:
            processes = dict(self.processes)
        for app, proc in processes.items():
            try:
                if proc.poll() is None:
                    adb(app, "emu", "kill", check=False, timeout=5)
            except (OSError, subprocess.SubprocessError):
                pass
            stop_process(proc)
        for stream in self.logs:
            stream.close()
        self.logs.clear()


def discover_tests(root: Path, app: str) -> list[str]:
    found = []
    directories = [
        root / app / "src" / "androidTest",
        root / app / "src" / "sharedTest",
        root / "test-fixtures" / "shared-instrumented",
    ]
    for directory in directories:
        for path in sorted(list(directory.rglob("*.kt")) + list(directory.rglob("*.java"))):
            text = path.read_text(encoding="utf-8")
            pkg = re.search(r"^\s*package\s+([\w.]+)", text, re.M)
            cls = re.search(r"\bclass\s+(\w+)", text)
            if not cls:
                continue
            full = (pkg.group(1) + "." if pkg else "") + cls.group(1)
            methods = re.findall(
                r"@(?:org\.junit\.)?Test\b\s*(?:@\w+(?:\([^)]*\))?\s*)*(?:public\s+)?(?:fun|void)\s+(\w+)",
                text,
            )
            for method in methods:
                found.append(full + "#" + method)
    return found


class Gate:
    def __init__(self, root: Path, out: Path, data: dict, commit: str, budget: float = 500):
        self.root = root
        self.out = out
        self.data = data
        self.commit = commit
        self.deadline = time.monotonic() + budget
        self.runs = {app: [] for app in DEVICES}
        self.cross_errors = {}
        self.states = {
            app: {"status": "unavailable", "commit": commit, "serial": d["serial"],
                  "reason": "heavy gate did not finish"}
            for app, d in DEVICES.items()
        }
        self.states["mobile"]["resultReplay"] = {
            flow: {"status": "failed",
                   "reason": "live cross-app test did not finish; no fallback fixture was used"}
            for flow in se.cross_flows(data)
        }

    def capture_flows(self, app: str) -> list[str]:
        return [
            f for f in self.data["selected"]
            if f in self.data["flows"] and app in self.data["flows"][f]["apps"]
            and se.test_kind(self.root, app, self.data["flows"][f]["apps"][app]) == "ui"
        ]

    def save(self):
        for app, state in self.states.items():
            write_json(self.out / app / "run.json", state)

    def diagnostics(self, app: str, phase: str):
        try:
            p = adb(app, "logcat", "-d", "-t", "2000", check=False, timeout=10)
            path = self.out / app / "logs" / f"{phase}-logcat.txt"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(p.stdout + p.stderr, encoding="utf-8")
        except (OSError, subprocess.SubprocessError):
            pass

    def apk(self, app: str, test: bool) -> tuple[Path, str]:
        base = self.root / app / "build" / "outputs" / "apk"
        if test:
            base = base / "androidTest"
        base = base / "debug"
        meta = json.loads((base / "output-metadata.json").read_text(encoding="utf-8"))
        package = meta["applicationId"]
        expected = PACKAGE + ".test" if test else PACKAGE
        if package != expected:
            raise RuntimeError(f"unexpected {app} applicationId: {package}; expected {expected}")
        elements = meta["elements"]
        if len(elements) != 1:
            raise RuntimeError(f"expected one {app} APK in {base}")
        path = base / elements[0]["outputFile"]
        if not path.is_file():
            raise RuntimeError(f"missing APK: {path}")
        return path, package

    def install(self, app: str):
        apps = [self.apk(app, False), self.apk(app, True)]
        for _, package in reversed(apps):
            adb(app, "uninstall", package, check=False, timeout=30)
        for path, _ in apps:
            adb(app, "install", "-r", "-t", str(path), timeout=90)
        installed = shell(app, "pm", "path", PACKAGE).stdout.strip()
        if not installed.startswith("package:") or len(installed.splitlines()) != 1:
            raise RuntimeError(f"could not locate installed {app} app")
        checksum = shell(app, "sha256sum", installed[len("package:"):]).stdout.split()
        if not checksum or checksum[0] != hashlib.sha256(apps[0][0].read_bytes()).hexdigest():
            raise RuntimeError(f"installed app on {DEVICES[app]['serial']} does not match {app} APK")
        self.clear_device(app)
        self.states[app].update(status="failed", reason="tests did not finish")
        log(f"[{app}] Installed {app} app and tests on {DEVICES[app]['serial']}.")

    def clear_device(self, app: str):
        shell(app, "rm", "-rf", f"/sdcard/Download/study-shield-evidence/{app}")

    def collect(self, app: str, flows: list[str]):
        target = self.out / app / "pulled"
        shutil.rmtree(target, ignore_errors=True)
        try:
            adb(app, "pull", f"/sdcard/Download/study-shield-evidence/{app}", str(target),
                check=False, timeout=30)
            for flow in flows:
                src = target / flow
                if src.is_dir():
                    dst = self.out / app / "evidence" / flow
                    dst.mkdir(parents=True, exist_ok=True)
                    for p in src.iterdir():
                        if p.is_file():
                            shutil.copy2(p, dst / p.name)
        finally:
            shutil.rmtree(target, ignore_errors=True)

    def cross(self, flow: str):
        definition = self.data["flows"][flow]
        tests = {}
        for app in DEVICES:
            spec = definition["apps"].get(app)
            if not spec or se.test_kind(self.root, app, spec) != "ui":
                reason = f"{flow}: no matching {app} UI test; no fallback fixture was used"
                self.states["mobile"]["resultReplay"][flow] = {"status": "failed", "reason": reason}
                return
            tests[app] = spec["testClass"] + "#" + spec["testMethod"]

        bridge = Bridge(flow)
        runs = {}
        try:
            for app in DEVICES:
                self.clear_device(app)
            bridge.start()
            bridge.connect()
            log(f"Starting live cross-app flow {flow} on mobile and TV emulators.")
            for app in ("tv", "mobile"):
                run = Instrumentation(self, app, f"cross-{flow}", tests=[tests[app]], live=True)
                self.runs[app].append(run)
                runs[app] = run
                run.start(150, bridge)
            for run in runs.values():
                run.wait()
        finally:
            for app in DEVICES:
                self.collect(app, [flow])
            bridge.disconnect()
            bridge.close()

        problem = bridge.error
        if not problem:
            for app in DEVICES:
                if app not in runs or not runs[app].success:
                    problem = f"{app} live cross-app test failed"
                    break
        messages = {
            (app, kind): se.read_object(self.out / app / "evidence" / flow / f"{kind}.json")
            for app in DEVICES for kind in ("command", "result")
        }
        if not problem:
            tv_result = messages[("tv", "result")]
            mobile_result = messages[("mobile", "result")]
            if tv_result is None:
                problem = "TV result is missing or invalid; no fallback fixture was used"
            elif "result" not in bridge.values or tv_result != json.loads(bridge.values["result"]):
                problem = "TV did not return the recorded result through the live bridge"
            elif mobile_result != tv_result:
                problem = "mobile result is not the exact result returned by TV"
            else:
                mc, tc = messages[("mobile", "command")], messages[("tv", "command")]
                if mc is None or tc is None:
                    problem = "mobile or TV command is missing"
                elif se.normalize_command(mc) != se.normalize_command(tc):
                    problem = "mobile and TV commands differ"
                elif mc != json.loads(bridge.values.get("command", "null")):
                    problem = "mobile command differs from the command sent through the live bridge"
                else:
                    names = [m.get("kidName") for m in (mc, tc, tv_result, mobile_result)]
                    if not names[0] or any(n != names[0] for n in names):
                        problem = f"kidName differs: {names}"
        if problem:
            self.states["mobile"]["resultReplay"][flow] = {"status": "failed", "reason": problem}
            log(f"[mobile] {flow}: {problem}")
        else:
            name = messages[("tv", "result")]["kidName"]
            self.states["mobile"]["resultReplay"][flow] = {
                "status": "passed", "kidName": name, "source": "tv", "transport": "live",
            }
            log(f"Live cross-app flow {flow} completed for kidName={name}.")
        self.save()

    def remaining(self, app: str):
        excluded = []
        for flow in se.cross_flows(self.data):
            # Never rerun a cross-app test outside the live bridge with default fixtures.
            spec = self.data["flows"][flow]["apps"].get(app)
            if spec:
                key = spec["testClass"] + "#" + spec["testMethod"]
                if key not in excluded:
                    excluded.append(key)
        remaining = [t for t in discover_tests(self.root, app) if t not in excluded]
        if not remaining:
            log(f"[{app}] No additional instrumented tests.")
            return
        if time.monotonic() >= self.deadline:
            run = Instrumentation(self, app, "remaining", tests=remaining)
            self.runs[app].append(run)
            run.error("heavy gate time limit reached before remaining tests started")
            return
        self.clear_device(app)
        run = Instrumentation(self, app, "remaining", tests=remaining)
        self.runs[app].append(run)
        log(f"[{app}] Starting additional instrumented tests on {DEVICES[app]['serial']}.")
        try:
            run.start(210).wait()
        finally:
            self.collect(app, [f for f in self.capture_flows(app) if f not in se.cross_flows(self.data)])

        completed = se.read_tests(self.out / app / "test-results")
        missing = [t for t in remaining if t not in completed]
        if missing:
            run.error("tests produced no result: " + ", ".join(missing),
                      [tuple(t.split("#", 1)) for t in missing])

    def run_tests(self) -> int:
        if DEVICES["mobile"]["serial"] == DEVICES["tv"]["serial"]:
            raise RuntimeError("mobile and TV must use different emulator serials")
        for app, d in DEVICES.items():
            p = adb(app, "get-state", check=False)
            if p.returncode or p.stdout.strip() != "device":
                raise RuntimeError(f"{app} emulator {d['serial']} is not available; tests were not started")
        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(self.install, DEVICES))
        self.save()

        log("Tests started: mobile on emulator-5554 and TV on emulator-5556.")
        for flow in se.cross_flows(self.data):
            if time.monotonic() >= self.deadline:
                log(f"Heavy gate time limit reached before {flow}.")
                break
            self.cross(flow)

        with ThreadPoolExecutor(max_workers=2) as pool:
            futures = {app: pool.submit(self.remaining, app) for app in DEVICES}
            for app, future in futures.items():
                while not future.done():
                    time.sleep(0.2)
                try:
                    future.result()
                except Exception as e:
                    self.cross_errors[app] = str(e)
                    log(f"[{app}] {e}")

        for app in DEVICES:
            reasons = []
            selected = set(se.selected_tests(self.root, self.data, app))
            for run in self.runs[app]:
                failed = [r["class"] + "#" + r["name"] for r in run.parser.results if r["status"] == "failed"]
                if not run.success:
                    reasons.append(f"{run.phase} failed" + (": " + ", ".join(failed) if failed else ""))
                for r in run.parser.results:
                    key = r["class"] + "#" + r["name"]
                    if r["status"] == "skipped" and key in selected:
                        reasons.append(f"selected test was skipped: {key}")
            if app in self.cross_errors:
                reasons.append(self.cross_errors[app])
            for flow in se.cross_flows(self.data):
                record = self.states["mobile"]["resultReplay"][flow]
                if record["status"] != "passed":
                    reasons.append(f"{flow}: {record['reason']}")
            if not self.runs[app]:
                reasons.append("no instrumented tests ran")
            self.states[app].update(status="failed" if reasons else "passed", reason="; ".join(reasons))
            if reasons:
                self.diagnostics(app, "final")
        self.save()
        return 0 if all(s["status"] == "passed" for s in self.states.values()) else 1


class Build:
    def __init__(self, root: Path):
        self.root = root
        self.proc = None
        self.code = None
        self.thread = threading.Thread(target=self.run, daemon=True)

    def start(self):
        self.thread.start()

    def run(self):
        try:
            self.proc = subprocess.Popen(
                [str(self.root / "gradlew"), ":mobile:assembleDebug", ":mobile:assembleDebugAndroidTest",
                 ":tv:assembleDebug", ":tv:assembleDebugAndroidTest"],
                cwd=self.root, start_new_session=True,
            )
            self.code = self.proc.wait()
        except OSError as e:
            log(f"Build could not start: {e}")
            self.code = 1

    def stop(self):
        stop_process(self.proc)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".")
    parser.add_argument("--config")
    parser.add_argument("--out", default="build/screen-evidence-input")
    parser.add_argument("--build", action="store_true", help="build both apps while the emulators start")
    args = parser.parse_args()
    root = Path(args.root).resolve()
    out = Path(args.out).resolve()
    data = se.load(Path(args.config) if args.config else root / se.DEFAULT_CONFIG)
    shutil.rmtree(out, ignore_errors=True)
    gate = Gate(root, out, data, se.git_commit(root))
    gate.save()
    emulators = Emulators(out)
    build = Build(root) if args.build else None

    def interrupted(signum, frame):
        raise KeyboardInterrupt(f"received signal {signum}")

    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGINT, interrupted)
    try:
        if build:
            log("Building mobile and TV apps and instrumented tests while emulators start.")
            build.start()
        emulators.start()
        if build:
            while build.thread.is_alive():
                if time.monotonic() >= gate.deadline:
                    raise RuntimeError("build did not finish before the heavy gate time limit")
                build.thread.join(timeout=0.5)
            if build.code != 0:
                raise RuntimeError(f"build failed with exit code {build.code}; tests were not started")
        return gate.run_tests()
    except (Exception, KeyboardInterrupt) as e:
        reason = str(e) or type(e).__name__
        log(f"Heavy gate stopped: {reason}")
        if not isinstance(e, KeyboardInterrupt):
            traceback.print_exc()
        for app in DEVICES:
            if gate.states[app]["status"] == "passed":
                gate.states[app]["status"] = "failed"
            gate.states[app]["reason"] = reason
        gate.save()
        return 1
    finally:
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        for runs in gate.runs.values():
            for run in runs:
                if run.thread and run.thread.is_alive():
                    try:
                        run.stop()
                    except Exception:
                        pass
        if build and build.thread.is_alive():
            build.stop()
        emulators.stop()


if __name__ == "__main__":
    sys.exit(main())
