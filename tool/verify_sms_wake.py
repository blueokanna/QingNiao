"""Exercise the actual modem -> Android -> Qingniao path on a disposable AVD."""

import argparse
from contextlib import contextmanager
import hashlib
import re
import secrets
import subprocess
import time


PACKAGE = 'com.blue.qingniao'
UNICODE_PREFIX = '青鸟熄屏测试-'


class Emulator:
    def __init__(self, serial):
        if not re.fullmatch(r'emulator-\d+', serial):
            raise ValueError('An explicit Android emulator serial is required')
        self.serial = serial
        if self.shell('getprop ro.kernel.qemu') != '1':
            raise ValueError('Refusing to test on a physical device')
        self.user = self.shell('am get-current-user')
        if not re.fullmatch('[0-9]+', self.user):
            raise ValueError('Cannot determine the active Android user')
        if self.shell(f'cmd role get-role-holders --user {self.user} android.app.role.SMS') != PACKAGE:
            raise ValueError('Set Qingniao as the default SMS app on this AVD first')

    def adb(self, *args, allow_empty=False):
        result = subprocess.run(['adb', '-s', self.serial, *args], capture_output=True,
                                text=True, encoding='utf-8', errors='replace', timeout=20)
        if result.returncode and not (allow_empty and result.returncode == 1
                                      and not result.stderr and not result.stdout):
            raise RuntimeError(f'adb {args[0]} failed on {self.serial} ({result.returncode})')
        return result.stdout.strip()

    def shell(self, command, **options):
        return self.adb('shell', command, **options)

    def cold_start(self):
        deadline = time.monotonic() + 35
        while time.monotonic() < deadline:
            self.shell(f'am kill --user {self.user} {PACKAGE}')
            time.sleep(0.5)
            if not self.shell(f'pidof {PACKAGE}', allow_empty=True):
                break
        else:
            raise RuntimeError('Qingniao is still running, cannot verify a cold start')
        package = self.shell(f'dumpsys package {PACKAGE}')
        if not re.search(rf'User {self.user}: [^\n]*\bstopped=false\b', package):
            raise RuntimeError('Android has stopped the app. Launch it once to clear that state')

    def inbox(self, body):
        # Only generated markers reach the remote shell. Never dump the inbox.
        if re.fullmatch('[a-z0-9-]+', body):
            value = f"'{body}'"
        elif re.fullmatch(UNICODE_PREFIX + '[a-f0-9]{16}', body):
            value = f"CAST(X'{body.encode().hex()}' AS TEXT)"
        else:
            raise ValueError('Invalid test marker')
        output = self.shell(f'content query --user {self.user} --uri content://sms/inbox '
                            f'--projection _id:creator:read:sub_id --where "body={value}"')
        if output.startswith('No result'):
            return None
        rows = output.splitlines()
        if len(rows) != 1 or not rows[0].startswith('Row: '):
            raise RuntimeError('Expected one inbox row. Check duplicate delivery and shell SMS access')
        row = dict(re.findall(r'(\w+)=([^, ]+)', rows[0]))
        if (row.get('creator') != PACKAGE or row.get('read') != '0' or
                not row.get('_id', '').isdigit() or not re.fullmatch(r'-?\d+', row.get('sub_id', ''))):
            raise RuntimeError('Expected an unread SMS written by Qingniao')
        return row

    def notified(self, row, sender):
        tag = hashlib.sha256(f"{row['sub_id']}:{sender}".encode()).hexdigest()
        keys = self.shell('cmd notification list').splitlines()
        return any(k.startswith(f'{self.user}|{PACKAGE}|') and f'|incoming.{tag}|' in k for k in keys)

    @contextmanager
    def without_permission(self, permission):
        if permission is None:
            yield
            return
        if permission not in ('READ_SMS', 'POST_NOTIFICATIONS'):
            raise ValueError('Unexpected permission')

        def check(granted):
            dump = self.shell(f'dumpsys package {PACKAGE}')
            user = re.search(rf'(?ms)^\s*User {self.user}:.*?(?=^\s*User \d+:|\Z)', dump)
            if not user or f'android.permission.{permission}: granted={granted}' not in user[0]:
                raise RuntimeError(f'Expected {permission} granted={granted} on this AVD')

        check('true')
        args = f'--user {self.user} {PACKAGE} android.permission.{permission}'
        try:
            self.shell(f'pm revoke {args}')
            check('false')
            yield
        finally:
            self.shell(f'pm grant {args}')
            check('true')

    @contextmanager
    def deep_idle(self):
        # A reset would discard any existing battery or idle simulation.
        if ('UPDATES STOPPED' in self.shell('dumpsys battery') or
                self.shell('dumpsys deviceidle get force') != 'false'):
            raise RuntimeError('Use an AVD without battery or forced idle overrides')
        try:
            self.shell('dumpsys battery unplug')
            try:
                self.shell('dumpsys deviceidle force-idle')
                yield
            finally:
                self.shell('dumpsys deviceidle unforce')
        finally:
            self.shell('dumpsys battery reset')

    def verify(self, multipart=False, chinese=False, deny=None, doze=False):
        sender = ('+86135' + str(10000000 + secrets.randbelow(90000000)) if chinese
                  else '1555' + str(1000000 + secrets.randbelow(9000000)))
        body = (UNICODE_PREFIX if chinese else 'qn-') + secrets.token_hex(8)
        if multipart:
            body += '-segment' * 45
        self.shell('input keyevent KEYCODE_SLEEP')
        self.cold_start()
        if not re.search(r'mWakefulness=(Asleep|Dozing)', self.shell('dumpsys power')):
            raise RuntimeError('The display did not go to sleep')
        if doze:
            if self.shell('dumpsys deviceidle get deep') != 'IDLE':
                raise RuntimeError('AVD did not enter deep Doze')
            print('Verified deep idle before delivery with no app process')
        with self.without_permission(deny):
            escaped = body.encode('unicode_escape').decode('ascii')
            if 'OK' not in self.adb('emu', 'sms', 'send', sender, escaped):
                raise RuntimeError('Emulated modem rejected the SMS')
            if deny:
                time.sleep(4)
                row = self.inbox(body)
                if deny == 'POST_NOTIFICATIONS':
                    if not row or self.notified(row, sender):
                        raise RuntimeError('Expected one unread SMS without an alert')
                    print('PASS notification permission off, one unread row, no alert')
                    return
                if row or not self.shell(f'pidof {PACKAGE}', allow_empty=True):
                    raise RuntimeError('Could not establish a pending delivery with READ_SMS revoked')
                self.cold_start()
        start = time.monotonic()
        row = None
        while time.monotonic() - start < (100 if deny else 40):
            row = self.inbox(body)
            if row and self.notified(row, sender):
                break
            time.sleep(0.4)
        else:
            raise RuntimeError('Matching notification missing' if row else 'No complete inbox row')
        # Let the follow-up SMS_RECEIVED finish before checking for duplicates.
        time.sleep(2)
        if self.inbox(body) != row:
            raise RuntimeError('Inbox changed after initial delivery')
        if PACKAGE in self.shell('dumpsys activity activities | grep -E "topResumedActivity|mResumedActivity"',
                                 allow_empty=True):
            raise RuntimeError('Receiving a message unexpectedly opened the UI')
        scenario = 'automatic recovery after process death' if deny else f'{len(body)} characters'
        print(f'PASS {scenario}, one unread row, matching notification, UI closed')

    def verify_doze(self):
        self.shell('input keyevent KEYCODE_SLEEP')
        with self.deep_idle():
            self.verify(chinese=True, doze=True)

    def run(self, recovery=False, doze=False):
        if recovery:
            sdk = self.shell('getprop ro.build.version.sdk')
            if not sdk.isdigit() or int(sdk) < 33:
                raise ValueError('--recovery requires an Android 13 or newer AVD')
        was_awake = 'mWakefulness=Awake' in self.shell('dumpsys power')
        self.shell('input keyevent KEYCODE_HOME')
        try:
            self.verify()
            self.verify(multipart=True)
            self.verify(chinese=True)
            if recovery:
                self.verify(deny='POST_NOTIFICATIONS')
                self.verify(deny='READ_SMS')
            if doze:
                self.verify_doze()
        finally:
            if was_awake:
                self.shell('input keyevent KEYCODE_WAKEUP')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial', help='e.g. emulator-5554')
    parser.add_argument('--recovery', action='store_true',
                        help='Temporarily revoke and restore notification and SMS read permissions (API 33+)')
    parser.add_argument('--doze', action='store_true',
                        help='Also verify one cold SMS delivery in forced deep idle on an unplugged AVD')
    args = parser.parse_args()
    Emulator(args.serial).run(args.recovery, args.doze)
