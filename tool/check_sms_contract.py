"""Validate the manifest contract used by Android's default SMS role."""
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = '{http://schemas.android.com/apk/res/android}'
manifest = ET.parse(Path(__file__).resolve().parent.parent / 'android/app/src/main/AndroidManifest.xml').getroot()
app = manifest.find('application')
assert app is not None
assert app.get(ANDROID + 'label') == '@string/app_name'
permissions = {node.get(ANDROID + 'name') for node in manifest.findall('uses-permission')}
assert {'android.permission.RECEIVE_SMS', 'android.permission.RECEIVE_BOOT_COMPLETED',
        'android.permission.POST_NOTIFICATIONS'} <= permissions
assert any(action.get(ANDROID + 'name') == 'android.provider.Telephony.SMS_DELIVER'
           for action in manifest.findall('queries/intent/action'))
requirements = [
    ('activity', '.MainActivity', 'android.intent.action.SENDTO', None, {'sms', 'smsto', 'mms', 'mmsto'}),
    ('service', '.RespondViaMessageService', 'android.intent.action.RESPOND_VIA_MESSAGE',
     'android.permission.SEND_RESPOND_VIA_MESSAGE', {'sms', 'smsto', 'mms', 'mmsto'}),
    ('receiver', '.IncomingSmsReceiver', 'android.provider.Telephony.SMS_DELIVER',
     'android.permission.BROADCAST_SMS', set()),
    ('receiver', '.SmsReceivedReceiver', 'android.provider.Telephony.SMS_RECEIVED',
     'android.permission.BROADCAST_SMS', set()),
    ('receiver', '.IncomingMmsReceiver', 'android.provider.Telephony.WAP_PUSH_DELIVER',
     'android.permission.BROADCAST_WAP_PUSH', set()),
]
for tag, name, action, permission, schemes in requirements:
    component = next(node for node in app.findall(tag) if node.get(ANDROID + 'name') == name)
    assert component.get(ANDROID + 'exported') == 'true', name
    if permission:
        assert component.get(ANDROID + 'permission') == permission, name
    matching = [node for node in component.findall('intent-filter') if any(
        item.get(ANDROID + 'name') == action for item in node.findall('action'))]
    assert matching, action
    declared = {item.get(ANDROID + 'scheme') for node in matching for item in node.findall('data')}
    assert schemes <= declared, (name, declared)
    if name == '.IncomingMmsReceiver':
        assert any(item.get(ANDROID + 'mimeType') == 'application/vnd.wap.mms-message'
                   for node in matching for item in node.findall('data'))

recovery = next(node for node in app.findall('receiver')
                if node.get(ANDROID + 'name') == '.IncomingSmsRecoveryReceiver')
assert recovery.get(ANDROID + 'exported') == 'true'
assert {'android.intent.action.BOOT_COMPLETED', 'android.intent.action.MY_PACKAGE_REPLACED',
        'android.provider.action.DEFAULT_SMS_PACKAGE_CHANGED'} <= {
    node.get(ANDROID + 'name') for node in recovery.findall('intent-filter/action')
}
job = next(node for node in app.findall('service')
           if node.get(ANDROID + 'name') == '.IncomingSmsRecoveryService')
assert job.get(ANDROID + 'permission') == 'android.permission.BIND_JOB_SERVICE'

notification_entry = next(node for node in app.findall('activity-alias')
                          if node.get(ANDROID + 'name') == '.NotificationEntry')
assert notification_entry.get(ANDROID + 'targetActivity') == '.MainActivity'
assert notification_entry.get(ANDROID + 'exported') == 'false'
for name in ('.ReplyReceiver', '.MarkReadReceiver', '.CopyOtpReceiver'):
    receiver = next(node for node in app.findall('receiver') if node.get(ANDROID + 'name') == name)
    assert receiver.get(ANDROID + 'exported') == 'false', name

for name in ('.LauncherBird', '.LauncherLeaf', '.LauncherChat'):
    alias = next(node for node in app.findall('activity-alias') if node.get(ANDROID + 'name') == name)
    assert alias.get(ANDROID + 'targetActivity') == '.MainActivity', name
    assert alias.get(ANDROID + 'exported') == 'true', name
    assert any(
        any(item.get(ANDROID + 'name') == 'android.intent.action.MAIN' for item in node.findall('action'))
        and {'android.intent.category.LAUNCHER', 'android.intent.category.APP_MESSAGING',
             'android.intent.category.DEFAULT'} <= {item.get(ANDROID + 'name') for item in node.findall('category')}
        for node in alias.findall('intent-filter')
    ), name

print('Default SMS role: activity, receivers, service, schemes and messaging launchers passed.')
