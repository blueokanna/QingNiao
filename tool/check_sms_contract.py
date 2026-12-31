"""Validate Android SMS role discovery, delivery and notification resources."""
import struct
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = '{http://schemas.android.com/apk/res/android}'
ROOT = Path(__file__).resolve().parent.parent
MAIN = ROOT / 'android/app/src/main'
manifest = ET.parse(MAIN / 'AndroidManifest.xml').getroot()
app = manifest.find('application')
assert app is not None
assert app.get(ANDROID + 'label') == '@string/app_name'
assert app.get(ANDROID + 'hardwareAccelerated') == 'true'
assert app.get(ANDROID + 'largeHeap') != 'true'
metadata = {node.get(ANDROID + 'name'): node for node in app.findall('meta-data')}
assert metadata['io.flutter.embedding.android.EnableImpeller'].get(ANDROID + 'value') == 'true'
assert metadata['com.google.firebase.messaging.default_notification_icon'].get(
    ANDROID + 'resource') == '@drawable/ic_stat_message'
assert metadata['com.google.firebase.messaging.default_notification_color'].get(
    ANDROID + 'resource') == '@color/launcher_background'
# Android uses only the alpha mask. The portable SVG must have the same cutouts.
icon = ET.parse(MAIN / 'res/drawable/ic_stat_message.xml').getroot()
svg = ET.parse(ROOT / 'assets/branding/qingniao_notification.svg').getroot()
assert svg.get('viewBox').split() == ['0', '0', icon.get(ANDROID + 'viewportWidth'),
                                    icon.get(ANDROID + 'viewportHeight')]
mask, = icon.findall('path')
path, = svg.findall('{http://www.w3.org/2000/svg}path')
assert mask.get(ANDROID + 'pathData') == path.get('d')
assert mask.get(ANDROID + 'fillType') == 'evenOdd' and path.get('fill-rule') == 'evenodd'
assert mask.get(ANDROID + 'fillColor') == '#FFFFFFFF' and path.get('fill') == 'currentColor'
assert all(icon.get(ANDROID + dimension) == '24dp' for dimension in ('width', 'height'))
# Check the exported PNG's IHDR without adding an image library to Android CI.
with (ROOT / 'assets/branding/qingniao_notification_512.png').open('rb') as image:
    header = image.read(26)
assert header[:16] == b'\x89PNG\r\n\x1a\n\0\0\0\rIHDR'
assert struct.unpack('>IIBB', header[16:]) == (512, 512, 8, 6), 'Expected 512 px RGBA notification mask'

# The OS splash and the pre-Flutter window must share the same surface in both themes.
main = app.find(f"activity[@{ANDROID}name='.MainActivity']")
assert main is not None and main.get(ANDROID + 'theme') == '@style/LaunchTheme'
normal = main.find(f"meta-data[@{ANDROID}name='io.flutter.embedding.android.NormalTheme']")
assert normal is not None and normal.get(ANDROID + 'resource') == '@style/NormalTheme'
themes = ET.parse(MAIN / 'res/values/styles.xml')
launch = themes.find("style[@name='LaunchTheme']")
assert launch is not None and launch.get('parent') == 'NormalTheme'
assert themes.find("style[@name='NormalTheme']").get('parent') == 'WindowTheme'
surface = themes.findtext("style[@name='NormalTheme']/item[@name='android:windowBackground']")
assert surface == launch.findtext("item[@name='android:windowSplashScreenBackground']") == '@color/launch_surface'
assert launch.findtext("item[@name='android:windowSplashScreenAnimatedIcon']") == '@drawable/launch_flight'
flight = ET.parse(MAIN / 'res/drawable/launch_flight.xml').getroot()
assert flight.get(ANDROID + 'drawable') == '@drawable/launch_bird'
bird = ET.parse(MAIN / 'res/drawable/launch_bird.xml')
assert {node.get(ANDROID + 'fillColor') for node in bird.iter('path')} == {
    '@color/launch_bird', '@color/launch_wing'}
wing, = flight.findall('target')
assert wing.get(ANDROID + 'name') in {group.get(ANDROID + 'name') for group in bird.iter('group')}
assert wing.get(ANDROID + 'animation') == '@animator/launch_wing'
duration = ET.parse(MAIN / 'res/animator/launch_wing.xml').getroot().get(ANDROID + 'duration')
assert duration == launch.findtext("item[@name='android:windowSplashScreenAnimationDuration']")
assert 0 < int(duration) <= 1000
for variant, light in [('values', 'true'), ('values-night', 'false')]:
    window = ET.parse(MAIN / 'res' / variant / 'styles.xml').find("style[@name='WindowTheme']")
    for bar in ('Status', 'Navigation'):
        assert window.findtext(f"item[@name='android:windowLight{bar}Bar']") == light, (variant, bar)
    palette = ET.parse(MAIN / 'res' / variant / 'colors.xml')
    colors = [palette.findtext(f"color[@name='{name}']")
              for name in ('launch_surface', 'launch_bird', 'launch_wing')]
    assert all(colors) and len(set(colors)) == 3, (variant, colors)

permissions = {node.get(ANDROID + 'name') for node in manifest.findall('uses-permission')}
assert {'android.permission.READ_SMS', 'android.permission.RECEIVE_SMS', 'android.permission.SEND_SMS',
        'android.permission.RECEIVE_MMS', 'android.permission.RECEIVE_WAP_PUSH',
        'android.permission.RECEIVE_BOOT_COMPLETED',
        'android.permission.POST_NOTIFICATIONS'} <= permissions
assert {'android.provider.Telephony.SMS_DELIVER', 'android.intent.action.MANAGE_DEFAULT_APP'} <= {
    action.get(ANDROID + 'name') for action in manifest.findall('queries/intent/action')
}
assert all(activity.get(ANDROID + 'hardwareAccelerated') != 'false' for activity in app.findall('activity'))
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
    if schemes:
        matching = [node for node in matching if any(
            category.get(ANDROID + 'name') == 'android.intent.category.DEFAULT'
            for category in node.findall('category'))]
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
for name in ('.ReplyReceiver', '.MarkReadReceiver', '.CopyOtpReceiver', '.IncomingSmsRetryReceiver'):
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

print('Default SMS role, delivery components, notification icon and launch themes passed.')
