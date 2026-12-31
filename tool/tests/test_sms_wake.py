import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    'verify_sms_wake', Path(__file__).resolve().parents[1] / 'verify_sms_wake.py')
WAKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WAKE)
Emulator, PACKAGE = WAKE.Emulator, WAKE.PACKAGE


class SmsWakeVerificationTest(unittest.TestCase):
    def test_no_commands_reach_a_physical_serial(self):
        with patch.object(Emulator, 'adb') as adb:
            with self.assertRaises(ValueError):
                Emulator('physical-phone')
            adb.assert_not_called()

    def test_wrong_target_is_rejected_before_killing_or_injecting(self):
        for responses in (['0'], ['1', 'unknown'], ['1', '0', 'com.other.app']):
            with patch.object(Emulator, 'shell', side_effect=responses) as shell:
                with self.assertRaises(ValueError):
                    Emulator('emulator-5554')
                self.assertEqual(len(responses), shell.call_count)

    def test_only_one_complete_unread_row_with_the_right_creator_passes(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE]):
            device = Emulator('emulator-5554')
        valid = f'Row: 0 _id=17, creator={PACKAGE}, read=0, sub_id=37'
        with patch.object(device, 'shell', return_value=valid) as shell:
            self.assertEqual('37', device.inbox('qn-test-1')['sub_id'])
            self.assertIn('--user 0', shell.call_args.args[0])
            self.assertIn('body=\'qn-test-1\'', shell.call_args.args[0])
            with self.assertRaises(ValueError):
                device.inbox("test' OR 1=1")
            shell.assert_called_once()
        for invalid in [valid.replace(PACKAGE, 'com.other.app'), valid.replace('read=0', 'read=1'),
                        valid + '\n' + valid, 'Permission denied']:
            with patch.object(device, 'shell', return_value=invalid):
                with self.assertRaises(RuntimeError):
                    device.inbox('qn-test-1')

    def test_cold_check_refuses_a_stopped_package(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE, '', '',
                                                          'User 0: stopped=true\nUser 1: stopped=false']), \
                patch.object(WAKE.time, 'sleep'):
            with self.assertRaisesRegex(RuntimeError, 'stopped'):
                Emulator('emulator-5554').cold_start()

    def test_an_unrelated_notification_cannot_pass_the_wake_check(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE]):
            device = Emulator('emulator-5554')
        unrelated = f'0|{PACKAGE}|4100|null|10345\n0|{PACKAGE}|42|incoming.other|10345'
        with patch.object(device, 'cold_start'), \
                patch.object(device, 'shell', side_effect=['', 'mWakefulness=Asleep', unrelated]), \
                patch.object(device, 'adb', return_value='OK'), \
                patch.object(device, 'inbox', return_value={'sub_id': '1'}), \
                patch.object(WAKE.time, 'sleep'), \
                patch.object(WAKE.time, 'monotonic', side_effect=[0, 1, 41]):
            with self.assertRaisesRegex(RuntimeError, 'Matching notification missing'):
                device.verify()

    def test_recovery_cannot_grant_a_previously_denied_permission(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE]):
            device = Emulator('emulator-5554')
        users = 'User 0: android.permission.READ_SMS: granted=false\nUser 1: android.permission.READ_SMS: granted=true'
        with patch.object(device, 'shell', return_value=users) as shell:
            with self.assertRaisesRegex(RuntimeError, 'granted=true'):
                with device.without_permission('READ_SMS'):
                    self.fail('Permission was not granted initially')
            shell.assert_called_once_with(f'dumpsys package {PACKAGE}')

    def test_unsupported_recovery_is_refused_before_sending_test_sms(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE, '32']) as shell:
            with self.assertRaisesRegex(ValueError, 'Android 13'):
                Emulator('emulator-5554').run(recovery=True)
            self.assertEqual('getprop ro.build.version.sdk', shell.call_args.args[0])

    def test_chinese_marker_uses_utf8_without_shell_interpolation(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE]):
            device = Emulator('emulator-5554')
        marker = WAKE.UNICODE_PREFIX + '0123456789abcdef'
        with patch.object(device, 'shell', return_value='No result found.') as shell:
            self.assertIsNone(device.inbox(marker))
            self.assertIn(f"CAST(X'{marker.encode().hex()}' AS TEXT)", shell.call_args.args[0])
            with self.assertRaises(ValueError):
                device.inbox(marker + "';")
            shell.assert_called_once()

    def test_recovery_restores_permission_even_on_test_failure(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE]):
            device = Emulator('emulator-5554')
        allowed = 'User 0: android.permission.READ_SMS: granted=true'
        responses = [allowed, '', allowed.replace('true', 'false'), '', allowed]
        with patch.object(device, 'shell', side_effect=responses) as shell:
            with self.assertRaisesRegex(RuntimeError, 'interrupted'):
                with device.without_permission('READ_SMS'):
                    raise RuntimeError('interrupted')
            self.assertEqual(f'pm revoke --user 0 {PACKAGE} android.permission.READ_SMS', shell.call_args_list[1].args[0])
        self.assertEqual(f'pm grant --user 0 {PACKAGE} android.permission.READ_SMS', shell.call_args_list[3].args[0])

    def test_doze_does_not_replace_an_existing_emulator_override(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE]):
            device = Emulator('emulator-5554')
        for responses in [['(UPDATES STOPPED -- use reset to restart)'], ['Battery Service', 'true']]:
            with patch.object(device, 'shell', side_effect=responses) as shell:
                with self.assertRaisesRegex(RuntimeError, 'overrides'):
                    with device.deep_idle():
                        self.fail('AVD had a pre-existing override')
                self.assertEqual(len(responses), shell.call_count)

    def test_doze_requires_deep_idle_and_restores_battery_on_failure(self):
        with patch.object(Emulator, 'shell', side_effect=['1', '0', PACKAGE]):
            device = Emulator('emulator-5554')
        replies = ['', 'Battery Service', 'false', '', '', '', 'mWakefulness=Asleep', 'ACTIVE', '', '']
        with patch.object(device, 'shell', side_effect=replies) as shell, \
                patch.object(device, 'cold_start'), patch.object(device, 'adb') as adb:
            with self.assertRaisesRegex(RuntimeError, 'deep Doze'):
                device.verify_doze()
            adb.assert_not_called()
            self.assertEqual([call.args[0] for call in shell.call_args_list[-3:]], [
                'dumpsys deviceidle get deep', 'dumpsys deviceidle unforce', 'dumpsys battery reset'])


if __name__ == '__main__':
    unittest.main()
