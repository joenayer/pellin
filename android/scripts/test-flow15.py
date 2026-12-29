#!/usr/bin/env python3
"""Run native gesture, appearance, processing, meter and dictionary-import checks.

Requires installed preview and test APKs on a disposable emulator. The pause
regression uses its real AudioRecord; UI levels use the production event bus.
Neither establishes physical-phone microphone behavior.
"""
import pathlib
import subprocess
import sys

out = pathlib.Path('flow15-evidence')
out.mkdir(exist_ok=True)
if subprocess.check_output(['adb', 'shell', 'getprop', 'ro.kernel.qemu'], text=True, encoding='utf-8', errors='replace').strip() != '1':
    sys.exit('Use a disposable emulator for these UI and preference checks.')
result = subprocess.run([
    'adb', 'shell', 'am', 'instrument', '-w', '-r', '-e', 'class',
    'com.flowdictation.android.Flow15DeviceTest',
    '-e', 'flow15Screens', 'true',
    'com.flowdictation.android.preview.test/androidx.test.runner.AndroidJUnitRunner',
], text=True, encoding='utf-8', errors='replace', stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=300)
(out / 'instrumentation.txt').write_text(result.stdout, encoding='utf-8')
print(result.stdout)
logs = subprocess.check_output(['adb', 'logcat', '-d', '-t', '3000'], text=True, encoding='utf-8', errors='replace')
(out / 'logcat.txt').write_text(logs, encoding='utf-8')
subprocess.run(['adb', 'pull',
    '/sdcard/Android/data/com.flowdictation.android.preview/files/flow15-ux-review',
    str(out / 'screens')], check=False)
if result.returncode or 'FAILURES!!!' in result.stdout or 'INSTRUMENTATION_FAILED' in result.stdout or 'OK (5 tests)' not in result.stdout:
    sys.exit('Flow 1.5 native checks failed; see instrumentation.txt.')
# The UX suite exercises fresh-install permission controls. Keep the real-mic
# regression in a separate instrumentation process after those assertions, so
# its microphone grant and Activity cannot change the UX suite's prerequisites.
subprocess.run(['adb', 'shell', 'pm', 'grant', 'com.flowdictation.android.preview',
                'android.permission.RECORD_AUDIO'], check=True)
pause = subprocess.run([
    'adb', 'shell', 'am', 'instrument', '-w', '-r', '-e', 'class',
    'com.flowdictation.android.AudioCapturePauseDeviceTest',
    'com.flowdictation.android.preview.test/androidx.test.runner.AndroidJUnitRunner',
], text=True, encoding='utf-8', errors='replace', stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120)
(out / 'pause-instrumentation.txt').write_text(pause.stdout, encoding='utf-8')
print(pause.stdout)
if pause.returncode or 'FAILURES!!!' in pause.stdout or 'INSTRUMENTATION_FAILED' in pause.stdout or 'OK (1 test)' not in pause.stdout:
    sys.exit('Rapid pause/resume regression failed; see pause-instrumentation.txt.')
print('Five native UX checks and the rapid pause/resume regression passed. Physical phone behavior remains unverified.')
