
"""Check emulator System UI readiness and dismiss its ANR dialog."""
from __future__ import annotations

import re
import subprocess
import time
import xml.etree.ElementTree as ET

ANR_WINDOW = "Application Not Responding: com.android.systemui"
SYSTEM_ANR_WINDOW = "Application Not Responding: system"


def anr_windows(windows: str) -> set[str]:
    # "system" is the Android system server, separate from System UI.
    return set(re.findall(
        r"Application Not Responding: (?:com\.android\.systemui|system)(?=$|[}\s,:])",
        windows,
    ))


DUMP_PATH = "/data/local/tmp/study-shield-systemui.xml"


def wait_bounds(xml: str) -> tuple[int, int] | None:
    start = xml.find("<hierarchy")
    end = xml.rfind("</hierarchy>")
    if start < 0 or end < start:
        return None
    try:
        root = ET.fromstring(xml[start:end + len("</hierarchy>")])
    except ET.ParseError:
        return None
    nodes = list(root.iter("node"))
    candidates = [n for n in nodes if n.get("resource-id") == "android:id/aerr_wait"]
    if not candidates:
        candidates = [n for n in nodes if n.get("text", "").strip().lower() == "wait"]
    for node in candidates:
        values = []
        digits = ""
        for char in node.get("bounds", "") + ",":
            if char.isdigit():
                digits += char
            elif digits:
                values.append(int(digits))
                digits = ""
        if len(values) == 4:
            x1, y1, x2, y2 = values
            if x2 > x1 and y2 > y1:
                return ((x1 + x2) // 2, (y1 + y2) // 2)
    return None


def valid_windows(text: str) -> bool:
    return bool(text.strip()) and not any(
        marker in text.lower() for marker in ("timeout", "can't find service", "permission denial", "error:")
    )


def wait_for_system_ui(app, shell, log, deadline=None, timeout=45.0, on_dismiss=None):
    end = time.monotonic() + timeout
    if deadline is not None:
        end = min(end, deadline)
    reason = "no readiness check completed"

    def run(*args, check=True):
        remaining = end - time.monotonic()
        if remaining <= 0:
            raise subprocess.TimeoutExpired(list(args), 0)
        return shell(app, *args, check=check, timeout=min(10.0, remaining))

    while time.monotonic() < end:
        try:
            windows = run("dumpsys", "-t", "5", "window", "windows").stdout
            dialogs = anr_windows(windows)
            if dialogs:
                reason = ("Process system isn't responding dialog is showing"
                          if SYSTEM_ANR_WINDOW in dialogs else "System UI isn't responding dialog is showing")
                log(f"[{app}] {reason}; selecting Wait to dismiss it.")
                run("rm", "-f", DUMP_PATH)
                try:
                    run("uiautomator", "dump", DUMP_PATH, check=False)
                    xml = run("cat", DUMP_PATH, check=False).stdout
                    point = wait_bounds(xml)
                    if point is not None:
                        # Recheck that the same dialog still owns the screen before tapping.
                        current = run("dumpsys", "-t", "5", "window", "windows").stdout
                        if anr_windows(current) == dialogs:
                            run("input", "tap", str(point[0]), str(point[1]))
                            if on_dismiss is not None:
                                on_dismiss(sorted(dialogs))
                finally:
                    # Cleanup should not mask the readiness result.
                    try:
                        shell(app, "rm", "-f", DUMP_PATH, check=False, timeout=3)
                    except (subprocess.SubprocessError, OSError):
                        pass
            elif not valid_windows(windows):
                reason = "window manager did not return a window list"
            else:
                pid = run("pidof", "com.android.systemui", check=False)
                if pid.returncode != 0 or not pid.stdout.split() or not all(v.isdigit() for v in pid.stdout.split()):
                    reason = "System UI process is not running"
                else:
                    probe = run(
                        "dumpsys", "-t", "5", "activity", "service",
                        "com.android.systemui/.SystemUIService", "BootCompleteCacheImpl",
                        check=False,
                    )
                    out = probe.stdout + probe.stderr
                    if (probe.returncode == 0 and "com.android.systemui/" in out
                            and "Dump took " in out and "TIMEOUT" not in out.upper()):
                        current = run("dumpsys", "-t", "5", "window", "windows").stdout
                        if not anr_windows(current) and valid_windows(current):
                            run("cmd", "statusbar", "collapse", check=False)
                            log(f"[{app}] System UI is responsive.")
                            return
                        reason = "System UI dialog appeared during the readiness check"
                    else:
                        reason = "System UI did not complete its responsiveness check"
        except (subprocess.TimeoutExpired, subprocess.CalledProcessError) as e:
            reason = f"System UI readiness command failed: {e}"
        remaining = end - time.monotonic()
        if remaining > 0:
            time.sleep(min(1.0, remaining))
    raise RuntimeError(f"{app} System UI did not become ready: {reason}")
