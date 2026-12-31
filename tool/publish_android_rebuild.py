"""Publish a verified build under the existing stable GitHub Release without moving tags."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

from generate_release_metadata import APK_NAME, VARIANTS, check_upgrade


LABELS = {APK_NAME: 'Universal · qingniao-release.apk',
          VARIANTS['armeabi-v7a']: 'ARMv7 · 32-bit', VARIANTS['arm64-v8a']: 'ARMv8 · 64-bit'}
FILES = {*LABELS, 'update.json', 'SHA256SUMS', 'source-commit.txt', 'delivery-tools-commit.txt',
         'flutter-version.json', 'rust-version.txt',
         *(f'signature{s}.txt' for s in ('', '-armv7', '-armv8')),
         *(f'native-pages{s}.json' for s in ('', '-armv7', '-armv8'))}


def gh(*args, data=None):
    return subprocess.check_output(['gh', *args], input=data)


def api(path, changes=None):
    args = ['api', f'repos/{os.environ["GH_REPO"]}/releases/{path}']
    if changes is None:
        return json.loads(gh(*args))
    return json.loads(gh(*args, '--method', 'PATCH', '--input', '-', data=json.dumps(changes).encode()))


def digest(path):
    with path.open('rb') as stream:
        return 'sha256:' + hashlib.file_digest(stream, 'sha256').hexdigest()


def assets(release):
    items = {a['name']: a for a in release['assets']}
    if len(items) != len(release['assets']) or any(a['state'] != 'uploaded' for a in items.values()):
        raise ValueError('Release contains duplicate or incomplete assets')
    return items


def stage_name(name, code):
    return f'staged-{code}-{name}'


def archive_name(name, code):
    return f'archive-{code}-{name}.bak'


def rename(asset, name, label):
    result = api(f'assets/{asset["id"]}', {'name': name, 'label': label or ''})
    if result['name'] != name or result['digest'] != asset['digest']:
        raise ValueError(f'Failed to verify renamed asset {name}')


def activate(items, changes, old_code, new_code):
    # Switch the manifest last. Restore previous names if GitHub rejects a rename.
    undo = []
    try:
        for name in sorted(changes, key=lambda n: (n == 'update.json', n == APK_NAME, n)):
            if name in items:
                old = items[name]
                rename(old, archive_name(name, old_code), f'Archive {old_code} · {name}')
                undo.append(old)
            staged = items[stage_name(name, new_code)]
            rename(staged, name, LABELS.get(name, ''))
            undo.append(staged)
    except Exception:
        for asset in reversed(undo):
            rename(asset, asset['name'], asset['label'])
        raise


def publish(delivery, previous_code, notes):
    if {p.name for p in delivery.iterdir()} != FILES or not notes.strip():
        raise ValueError('Expected the complete reviewed Android delivery and release notes')
    metadata = json.loads((delivery / 'update.json').read_bytes())
    version, code = metadata['versionName'], metadata['versionCode']
    tag = 'v' + version
    latest = api('latest')
    if latest['tag_name'] != tag or latest['draft'] or latest['prerelease'] or latest.get('immutable'):
        raise ValueError('Only a mutable Latest release of the same version may be updated')
    original = assets(latest)
    raw = gh('api', f'repos/{os.environ["GH_REPO"]}/releases/assets/{original["update.json"]["id"]}',
             '-H', 'Accept: application/octet-stream')
    previous = json.loads(raw)
    check_upgrade(previous, version, code)
    if (previous['versionCode'] != previous_code or previous['versionName'] != version
            or original[APK_NAME]['digest'] != 'sha256:' + previous['sha256']):
        raise ValueError('Published version differs from the expected previous build')
    hashes = {name: digest(delivery / name) for name in FILES}
    checksums = ''.join(f'{hashes[name][7:]}  {name}\n' for name in sorted(LABELS))
    if (delivery / 'SHA256SUMS').read_text() != checksums:
        raise ValueError('Inconsistent APK checksums')
    changes = {name for name in FILES if original.get(name, {}).get('digest') != hashes[name]}
    if any(archive_name(name, previous_code) in original for name in changes):
        raise ValueError('A historical asset already exists for this build')
    staged_names = {stage_name(name, code) for name in changes}
    if len(original.keys() | staged_names) > 100:
        raise ValueError('This release has reached the Android updater asset limit')
    with tempfile.TemporaryDirectory(dir=delivery.parent) as tmp:
        pending = []
        for name in sorted(changes):
            staged = Path(tmp) / stage_name(name, code)
            if staged.name not in original:
                os.link(delivery / name, staged)
                pending.append(str(staged))
        if pending:
            gh('release', 'upload', tag, *pending)
    current = api('latest')
    items = assets(current)
    if current['id'] != latest['id'] or items.keys() != original.keys() | staged_names or any(
            items.get(n, {}).get('id') != a['id'] for n, a in original.items()):
        raise ValueError('Published assets changed while staging')
    for name in changes:
        if items[stage_name(name, code)]['digest'] != hashes[name]:
            raise ValueError(f'Staged digest mismatch for {name}')
    activate(items, changes, previous_code, code)
    published = api(str(latest['id']), {'name': f'青鸟短信 {tag}+{metadata["buildNumber"]}', 'body': notes})
    final = assets(published)
    if any(final[n]['digest'] != sha for n, sha in hashes.items()):
        raise ValueError('Final release does not match the reviewed artifact')
    print(f'Published {tag} versionCode {code} with {len(hashes)} verified files')


if __name__ == '__main__':
    publish(Path('delivery'), int(os.environ['PREVIOUS_CODE']), os.environ['RELEASE_NOTES'])
