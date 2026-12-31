"""Exercise the read-only device checks with synthetic Android shell responses."""
from pathlib import Path
import shutil
import subprocess
import unittest


POWERSHELL = shutil.which('pwsh') or shutil.which('powershell.exe')
TOOL = Path(__file__).resolve().parents[1] / 'verify-device.ps1'

# Shadow adb for this PowerShell process. Reject unexpected calls, especially
# commands that launch the app and change the very state being diagnosed.
FIXTURE = r'''
function adb {
    $global:LASTEXITCODE = 0
    if ("$args" -eq 'devices') { return "fixture`tdevice" }
    if ($args[0] -ne '-s' -or $args[1] -ne 'fixture' -or $args[2] -ne 'shell') { exit 11 }
    $query = $args[3..($args.Length - 1)] -join ' '
    switch -Exact ($query) {
        'getprop ro.product.model' { return 'test' }
        'getprop ro.build.version.sdk' { return '35' }
        'getprop ro.build.version.release' { return '15' }
        'am get-current-user' { return '10' }
        'pm path --user 10 com.blue.qingniao' { return 'package:/data/app/base.apk' }
        'cmd role get-role-holders --user 10 android.app.role.SMS' { return 'com.blue.qingniao' }
        'dumpsys package com.blue.qingniao' {
            'android.permission.POST_PROMOTED_NOTIFICATIONS'
            'User 0: stopped=true'
            'User 10: stopped=' + $stopped
            foreach ($name in 'READ_SMS','SEND_SMS','RECEIVE_SMS','RECEIVE_MMS','RECEIVE_WAP_PUSH','POST_NOTIFICATIONS') {
                "android.permission.${name}: granted=true"
            }
            'User 11: stopped=false'
            return
        }
        'pidof com.blue.qingniao' { $global:LASTEXITCODE = 1; return }
        'am get-standby-bucket --user 10 com.blue.qingniao' { return $bucket }
        'settings get global airplane_mode_on' { return '0' }
        'dumpsys telephony.registry' { return 'mServiceState={mVoiceRegState=0(IN_SERVICE)}' }
        'cmd notification list' { return '0|com.blue.qingniao|1|unrelated|1234' }
    }
    if ($query -like 'cmd package query-* --components --user 10 * -p com.blue.qingniao*') {
        if ($missing -and $query -like '*action.SENDTO* -d mmsto:') { return 'No activities found' }
        return 'com.blue.qingniao/.Component'
    }
    Write-Output "Unexpected command $query"
    exit 12
}
'''


@unittest.skipUnless(POWERSHELL, 'PowerShell unavailable')
class DeviceVerificationTest(unittest.TestCase):
    def run_fixture(self, *, stopped=False, missing=False, bucket=10):
        variables = (f"$stopped='{str(stopped).lower()}'\n$missing=${str(missing).lower()}\n"
                     f"$bucket='{bucket}'\n")
        return subprocess.run(
            [POWERSHELL, '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command',
             variables + FIXTURE + '& ./verify-device.ps1 -Serial fixture\nexit $LASTEXITCODE'],
            cwd=TOOL.parent, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=20)

    def test_only_the_active_user_counts_and_no_process_is_acceptable(self):
        result = self.run_fixture()
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn('no app process is running', result.stdout)
        self.assertIn('no active Qingniao notifications', result.stdout)
        self.assertEqual(result.stdout.count('PASS  registered'), 12)
        self.assertIn('WARN=0 FAIL=0', result.stdout)

    def test_missing_handler_and_stopped_state_are_separate_from_standby(self):
        result = self.run_fixture(stopped=True, missing=True, bucket=50)
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('no enabled handler for android.intent.action.SENDTO', result.stdout)
        self.assertIn('Android reports stopped=true', result.stdout)
        self.assertIn('standby bucket NEVER', result.stdout)
        self.assertIn('WARN=1 FAIL=2', result.stdout)
