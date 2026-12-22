import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch

import requests

with patch("os.environ", {"ylogin": "test", "phpdisk_info": "test"}):
    import lzy_web


def response(status=200, zt=1):
    result = Mock(status_code=status)
    result.json.return_value = {"zt": zt, "info": "private"}
    if status >= 400:
        result.raise_for_status.side_effect = requests.HTTPError("private")
    return result


class UploadTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.file = Path(folder.name) / "test.apk"
        self.file.write_bytes(b"apk")
        self.now = 0
        self.clock = self.enterContext(patch.object(lzy_web, "time"))
        self.clock.monotonic.side_effect = lambda: self.now
        self.clock.sleep.side_effect = self.advance
        self.log = self.enterContext(patch.object(lzy_web, "log"))
        self.get = self.enterContext(patch.object(requests, "get"))
        self.get.return_value = Mock(status_code=200, headers={}, text="")
        self.post = self.enterContext(patch.object(requests, "post"))

    def advance(self, seconds):
        self.now += seconds

    def test_slow_upload_can_retry_with_remaining_budget_and_fresh_stream(self):
        streams = []

        def send(url, *, files, timeout, **kwargs):
            stream = files["upload_file"][1]
            streams.append(stream)
            self.assertEqual(stream.read(), b"apk")
            self.assertEqual(timeout, lzy_web.UPLOAD_BUDGET_SECONDS - self.now)
            if len(streams) == 1:
                self.advance(60)
                return response(503)
            self.assertGreater(timeout, 18 * 60)
            self.advance(18 * 60)
            return response()

        self.post.side_effect = send
        self.assertTrue(lzy_web.upload_file(self.file, "folder"))
        self.assertEqual(len(streams), 2)
        self.assertTrue(all(stream.closed for stream in streams))
        self.assertNotIn("private", str(self.log.call_args_list))

    def test_slow_files_have_independent_budgets(self):
        self.file.with_name("other.apk").write_bytes(b"other")

        def send(url, *, timeout, **kwargs):
            self.assertEqual(timeout, lzy_web.UPLOAD_BUDGET_SECONDS)
            self.advance(18 * 60)
            return response()

        self.post.side_effect = send
        self.assertEqual(lzy_web.main([self.file.parent, "folder"]), 0)
        self.assertEqual(self.post.call_count, 2)
        self.clock.sleep.assert_not_called()

    def test_exhausted_budget_stops_without_further_retries(self):
        def timeout(url, **kwargs):
            self.advance(lzy_web.UPLOAD_BUDGET_SECONDS)
            raise requests.Timeout("private")

        self.post.side_effect = timeout
        self.assertEqual(lzy_web.main([self.file, "folder"]), 1)
        self.post.assert_called_once()
        self.clock.sleep.assert_not_called()
        self.assertIn("Timeout", str(self.log.call_args_list))
        self.assertNotIn("private", str(self.log.call_args_list))

    def test_unconfirmed_upload_exhausts_retries_and_fails(self):
        self.post.side_effect = [response(429), ValueError("private"), response(zt=0)]
        self.assertEqual(lzy_web.main([self.file, "folder"]), 1)
        self.assertEqual(self.post.call_count, 3)
        self.assertEqual(self.clock.sleep.call_args_list, [call(2), call(4)])
        self.assertNotIn("private", str(self.log.call_args_list))

    def test_forbidden_file_is_not_retried_or_hidden_by_next_success(self):
        self.file.with_name("other.apk").write_bytes(b"other")
        self.post.side_effect = [response(403), response()]
        self.assertEqual(lzy_web.main([self.file.parent, "folder"]), 1)
        self.assertEqual(self.post.call_count, 2)
        self.clock.sleep.assert_not_called()
        self.assertIn("403", str(self.log.call_args_list))

    def test_login_timeout_does_not_upload(self):
        self.get.side_effect = requests.Timeout("private")
        self.assertEqual(lzy_web.main([self.file, "folder"]), 1)
        self.get.assert_called_once()
        self.post.assert_not_called()
        self.assertNotIn("private", str(self.log.call_args_list))


if __name__ == "__main__":
    unittest.main()
