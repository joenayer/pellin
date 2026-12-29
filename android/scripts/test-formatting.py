#!/usr/bin/env python3
"""Run the 2.3 formatting device checks on the CI emulator.

Real dictation through the debug WAV seam into a multi-line and a single-line
fixture field, then screenshots of the Formatting and App styles pages in light
and dark, two colour schemes and 200% font. Needs the Parakeet fixture staged
under the app's files/flow-parakeet (run-native-ci-suites.py stage_model).
"""
import pathlib
import subprocess
import sys

out = pathlib.Path("formatting-evidence")
out.mkdir(exist_ok=True)
package = "com.flowdictation.android.preview"
# The floating microphone needs the overlay permission on a fresh install, as in test-auto-input.py.
subprocess.run(["adb", "shell", "appops", "set", package, "SYSTEM_ALERT_WINDOW", "allow"], check=True)
# The service checks the microphone permission before the debug WAV seam replaces the microphone.
subprocess.run(["adb", "shell", "pm", "grant", package, "android.permission.RECORD_AUDIO"], check=True)
subprocess.run(["adb", "shell", "pm", "grant", package, "android.permission.POST_NOTIFICATIONS"], check=False)
args = [
    "adb", "shell", "am", "instrument", "-w", "-r", "-e", "class",
    "com.flowdictation.android.FormattingDeviceTest,com.flowdictation.android.FormattingScreensDeviceTest",
    "com.flowdictation.android.preview.test/androidx.test.runner.AndroidJUnitRunner",
]
result = subprocess.run(args, text=True, encoding="utf-8", errors="replace",
                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=1500)
(out / "instrumentation.txt").write_text(result.stdout, encoding="utf-8")
print(result.stdout)
logs = subprocess.check_output(["adb", "logcat", "-d"], text=True, encoding="utf-8", errors="replace")
(out / "logcat.txt").write_text(logs, encoding="utf-8")
external = subprocess.check_output(
    ["adb", "shell", "run-as", package, "sh", "-c", "echo $EXTERNAL_STORAGE"],
    text=True, encoding="utf-8", errors="replace").strip() or "/sdcard"
for folder in ("formatting-tests", "formatting-screens"):
    subprocess.run(["adb", "pull", f"{external}/Android/data/{package}/files/{folder}", str(out / folder)], check=False)
if result.returncode or "FAILURES!!!" in result.stdout or "INSTRUMENTATION_FAILED" in result.stdout or "OK (3 tests)" not in result.stdout:
    sys.exit("Formatting device checks failed; see instrumentation.txt.")
