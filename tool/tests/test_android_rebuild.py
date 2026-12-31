"""Exercise a same-version release against an in-memory GitHub asset list."""

import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import publish_android_rebuild as rebuild


class AndroidRebuildTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.delivery = Path(tmp.name) / 'delivery'
        self.delivery.mkdir()
        for name in rebuild.FILES:
            (self.delivery / name).write_text(name)
        metadata = {'versionName': '0.1.4', 'versionCode': 4012, 'buildNumber': 1}
        (self.delivery / 'update.json').write_text(json.dumps(metadata))
        (self.delivery / 'SHA256SUMS').write_text(''.join(
            f'{rebuild.digest(self.delivery / name)[7:]}  {name}\n' for name in sorted(rebuild.LABELS)))
        self.previous = {'versionName': '0.1.4', 'versionCode': 4011, 'sha256': 'a' * 64}
        self.items = {i: {'id': i, 'name': name, 'label': '', 'state': 'uploaded', 'digest': 'sha256:' + 'a' * 64}
                      for i, name in enumerate((rebuild.APK_NAME, 'update.json'), 1)}
        self.changes = []
        self.fail = None
        self.tamper = False
        for patch in (mock.patch.dict(os.environ, {'GH_REPO': 'owner/test'}),
                      mock.patch.object(rebuild, 'gh', side_effect=self.gh),
                      mock.patch.object(rebuild, 'api', side_effect=self.api)):
            patch.start()
            self.addCleanup(patch.stop)

    def api(self, path, changes=None):
        if path in ('latest', '42'):
            return {'id': 42, 'tag_name': 'v0.1.4', 'draft': False, 'prerelease': False,
                    'assets': [item.copy() for item in self.items.values()]}
        asset = self.items[int(path.split('/')[-1])]
        if self.fail == changes['name']:
            self.fail = None
            raise RuntimeError('Rejected rename')
        self.assertNotIn(changes['name'], {a['name'] for a in self.items.values()})
        self.changes.append(changes['name'])
        asset.update(changes)
        return asset.copy()

    def gh(self, *args):
        if args[0] == 'api':
            return json.dumps(self.previous).encode()
        self.assertEqual(args[:3], ('release', 'upload', 'v0.1.4'))
        for path in map(Path, args[3:]):
            index = len(self.items) + 1
            self.items[index] = {'id': index, 'name': path.name, 'label': '', 'state': 'uploaded',
                                 'digest': 'tampered' if self.tamper else rebuild.digest(path)}

    def test_preserves_original_assets_and_switches_manifest_last(self):
        rebuild.publish(self.delivery, 4011, 'New builds')
        self.assertEqual(self.changes[-1], 'update.json')
        self.assertEqual(self.items[1]['name'], 'archive-4011-qingniao-release.apk.bak')
        self.assertEqual(self.items[2]['name'], 'archive-4011-update.json.bak')
        items = rebuild.assets(self.api('latest'))
        self.assertEqual({name for name in items if name.endswith('.apk')}, set(rebuild.LABELS))
        for name in rebuild.FILES:
            self.assertEqual(items[name]['digest'], rebuild.digest(self.delivery / name))

    def test_changed_release_or_non_increasing_version_is_rejected_before_staging(self):
        for previous in (4010, 4012, 4013):
            self.previous['versionCode'] = previous
            with self.subTest(previous=previous), self.assertRaises(ValueError):
                rebuild.publish(self.delivery, 4011, 'New builds')
        self.assertEqual(len(self.items), 2)

    def test_wrong_staged_digest_does_not_touch_the_current_build(self):
        self.tamper = True
        with self.assertRaisesRegex(ValueError, 'Staged digest mismatch'):
            rebuild.publish(self.delivery, 4011, 'New builds')
        self.assertFalse(self.changes)

    def test_restore_and_retry_after_failed_manifest_rename(self):
        self.fail = 'update.json'
        with self.assertRaisesRegex(RuntimeError, 'Rejected rename'):
            rebuild.publish(self.delivery, 4011, 'New builds')
        self.assertEqual(self.items[1]['name'], rebuild.APK_NAME)
        self.assertEqual(self.items[2]['name'], 'update.json')
        rebuild.publish(self.delivery, 4011, 'New builds')
        self.assertEqual(self.changes[-1], 'update.json')
