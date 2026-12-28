import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, call

from beta_assets import finish, prepare


class BetaAssetsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.apk = Path(directory.name)
        self.old = []
        self.new = []
        for i, variant in enumerate(('release', 'releaseA', 'universal_release', 'universal_releaseA')):
            name = f'legado_app_3.26122823_{variant}_vc38664.apk'
            content = variant.encode()
            (self.apk / name).write_bytes(content)
            asset = dict(id=i + 5, name=name, state='uploaded', size=len(content),
                         content_type='application/vnd.android.package-archive',
                         digest='sha256:' + hashlib.sha256(content).hexdigest())
            self.new.append(asset)
            self.old.append(dict(asset, id=i + 1, name=name.replace('38664', '38663')))
        self.beta = dict(id=42, tag_name='beta', prerelease=True, draft=False,
                         body='<!-- legado-version-code:38663 -->', assets=self.old)
        self.args = (self.apk, '3.26122823', 38664)
        self.gh = Mock()

    def test_first_publish_and_partial_retry_only_request_missing_apks(self):
        empty = dict(assets=[], body='')
        self.assertEqual(4, len(prepare(self.gh, empty, *self.args)))
        self.assertEqual(4, len(prepare(self.gh, self.beta, *self.args)))
        partial = dict(self.beta, assets=self.old + self.new[:1])
        pending = prepare(self.gh, partial, *self.args)
        self.assertEqual({a['name'] for a in self.new[1:]}, {p.name for p in pending})
        with self.assertRaises(ValueError):
            finish(self.gh, self.beta, partial, *self.args)
        self.gh.assert_not_called()

    def test_bad_upload_or_different_same_name_package_preserves_everything(self):
        for change in (dict(size=0), dict(digest=None), dict(digest='sha256:123'),
                       dict(state='starter'), dict(content_type='application/octet-stream')):
            bad = dict(self.new[-1], **change)
            release = dict(self.beta, assets=self.old + self.new[:-1] + [bad])
            with self.subTest(change=change):
                with self.assertRaises(ValueError):
                    prepare(self.gh, release, *self.args)
                with self.assertRaises(ValueError):
                    finish(self.gh, self.beta, release, *self.args)
        self.gh.assert_not_called()

    def test_only_empty_starter_for_expected_name_can_be_removed_before_upload(self):
        stub = dict(self.new[0], state='starter', size=0, digest=None)
        release = dict(self.beta, assets=self.old + [stub, dict(stub, id=20, name='other.apk')])
        self.assertEqual(4, len(prepare(self.gh, release, *self.args)))
        self.gh.assert_called_once_with('api', '--method', 'DELETE', 'repos/{owner}/{repo}/releases/assets/5')

    def test_rejects_downgrade_and_wrong_release(self):
        for change in (dict(id=24), dict(tag_name='other'), dict(prerelease=False), dict(draft=True),
                       dict(body='<!-- legado-version-code:38665 -->'),
                       dict(assets=self.new + [dict(self.new[0], id=15, name='legado_app_3.26122823_release_vc38665.apk')])):
            release = dict(self.beta, assets=self.new)
            release.update(change)
            with self.subTest(change=change), self.assertRaises(ValueError):
                finish(self.gh, self.beta, release, *self.args)
        self.gh.assert_not_called()

    def test_missing_local_package_stops_before_any_change(self):
        (self.apk / self.new[-1]['name']).unlink()
        with self.assertRaises(ValueError):
            prepare(self.gh, self.beta, *self.args)
        self.gh.assert_not_called()

    def test_notes_failure_keeps_old_apks(self):
        self.gh.side_effect = RuntimeError('notes failed')
        with self.assertRaises(RuntimeError):
            finish(self.gh, self.beta, dict(self.beta, assets=self.old + self.new), *self.args)
        self.assertEqual(1, self.gh.call_count)
        self.assertEqual(('release', 'edit', 'beta'), self.gh.call_args.args[:3])

    def test_ready_retry_updates_notes_then_deletes_only_previous_managed_apks(self):
        extra = [dict(self.old[0], id=20, name='other_vc1.apk')]
        before = dict(self.beta, assets=self.old + extra)
        replaced = dict(self.old[2], id=30)
        after = dict(before, assets=self.old[:2] + [replaced] + self.new + extra)
        self.assertEqual([], prepare(self.gh, after, *self.args))
        finish(self.gh, before, after, *self.args)
        self.assertEqual([
            call('release', 'edit', 'beta', '--title', 'legado_app_3.26122823',
                 '--notes-file', 'release-notes.md'),
            call('api', '--method', 'DELETE', 'repos/{owner}/{repo}/releases/assets/1'),
            call('api', '--method', 'DELETE', 'repos/{owner}/{repo}/releases/assets/2'),
        ], self.gh.call_args_list)


if __name__ == '__main__':
    unittest.main()
