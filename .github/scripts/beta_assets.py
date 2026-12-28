"""Keep Beta downloadable while the four signed APKs are being uploaded."""

import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

APK_NAME = re.compile(r'legado_app_3\.[0-9]{8}_(?:universal_)?releaseA?_vc([0-9]+)\.apk')
APK_TYPE = 'application/vnd.android.package-archive'


def inspect_assets(release, apk, version, code):
    if release != {'assets': [], 'body': ''} and (
        release['tag_name'] != 'beta' or not release['prerelease'] or release['draft']
    ):
        raise ValueError('Expected the public Beta prerelease')
    marker = re.search(r'legado-version-code:([0-9]+)', release.get('body') or '')
    if marker and int(marker[1]) > code:
        raise ValueError('Beta notes are newer than this build')

    assets = {asset['name']: asset for asset in release['assets']}
    older = set()
    for name, asset in assets.items():
        match = APK_NAME.fullmatch(name)
        if match:
            if int(match[1]) > code:
                raise ValueError(f'Newer Beta APK already exists: {name}')
            if int(match[1]) < code:
                older.add((name, asset['id']))

    missing, empty = [], []
    for variant in ('release', 'releaseA', 'universal_release', 'universal_releaseA'):
        name = f'legado_app_{version}_{variant}_vc{code}.apk'
        path = apk / name
        if not APK_NAME.fullmatch(name) or not path.is_file() or not path.stat().st_size:
            raise ValueError(f'Missing or invalid signed APK: {name}')
        asset = assets.get(name)
        if not asset:
            missing.append(path)
        elif asset['state'] == 'starter' and asset['size'] == 0:
            # GitHub may leave an empty placeholder after a failed upload.
            empty.append(asset['id'])
            missing.append(path)
        elif (asset['state'] != 'uploaded' or asset['content_type'] != APK_TYPE
              or asset['size'] != path.stat().st_size
              or asset.get('digest') != 'sha256:' + hashlib.sha256(path.read_bytes()).hexdigest()):
            raise ValueError(f'Refusing to overwrite mismatched Beta APK: {name}')
    return missing, empty, older


def delete_asset(gh, asset_id):
    if type(asset_id) is not int or asset_id <= 0:
        raise ValueError('Invalid release asset ID')
    gh('api', '--method', 'DELETE', f'repos/{{owner}}/{{repo}}/releases/assets/{asset_id}')


def prepare(gh, before, apk, version, code):
    missing, empty, _ = inspect_assets(before, apk, version, code)
    for asset_id in empty:
        delete_asset(gh, asset_id)
    return missing


def finish(gh, before, after, apk, version, code):
    if not after.get('id') or before.get('id', after['id']) != after['id']:
        raise ValueError('Beta release ID changed during upload')
    missing, _, older = inspect_assets(after, apk, version, code)
    if missing:
        raise ValueError(f'Incomplete Beta upload: {missing}')
    gh('release', 'edit', 'beta', '--title', f'legado_app_{version}', '--notes-file', 'release-notes.md')
    # Only retire previous builds present under the same names and IDs before upload.
    previous = {(asset['name'], asset['id']) for asset in before['assets']}
    for asset_id in sorted(asset_id for _, asset_id in previous & older):
        delete_asset(gh, asset_id)


def github(*args):
    subprocess.run(['gh', *args], check=True)


if __name__ == '__main__':
    snapshot = Path(os.environ['RUNNER_TEMP']) / 'beta-before.json'
    prior = json.loads(snapshot.read_text(encoding='utf-8'))
    build = (Path('apk'), os.environ['VERSION'], int(os.environ['VERSION_CODE']))
    if sys.argv[1:] == ['prepare']:
        paths = prepare(github, prior, *build)
        with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as output:
            print('artifacts=' + ','.join(map(str, paths)), file=output)
    elif sys.argv[1:] == ['finish']:
        finish(github, prior, json.load(sys.stdin), *build)
    else:
        sys.exit('Expected prepare or finish')
