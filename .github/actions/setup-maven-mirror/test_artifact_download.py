import contextlib
import hashlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error


ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location(
    "artifact_download", ROOT / "scripts" / "download-maven-artifact.py"
)
artifact = importlib.util.module_from_spec(spec)
spec.loader.exec_module(artifact)
mirror_spec = importlib.util.spec_from_file_location(
    "mirror_setup", Path(__file__).with_name("setup_maven_mirror.py")
)
mirror_setup = importlib.util.module_from_spec(mirror_spec)
mirror_spec.loader.exec_module(mirror_setup)
PATH = "org/example/example/1/example-1.jar"
CONTENT = b"example artifact"
CHECKSUM = hashlib.sha1(CONTENT).hexdigest().encode()


class Response:
    def __init__(self, content):
        self.content = content

    def __enter__(self):
        return self

    def __exit__(self, *args):
        pass

    def read(self):
        return self.content


class ArtifactDownloadTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.destination = Path(self.directory.name) / "driver.jar"

    def run_download(self, environ):
        requests = []

        def open_request(request, timeout):
            requests.append(request)
            self.assertEqual(60, timeout)
            return Response(CHECKSUM if request.full_url.endswith(".sha1") else CONTENT)

        opener = mock.Mock()
        opener.open.side_effect = open_request
        with mock.patch.object(artifact.urllib.request, "build_opener", return_value=opener):
            artifact.download(PATH, self.destination, environ)
        self.assertEqual(CONTENT, self.destination.read_bytes())
        return requests

    def test_direct_mode_never_uses_credentials(self):
        requests = self.run_download({
            "MAVEN_CACHE_ACTIVE": "false",
            "MAVEN_CACHE_USER": "user",
            "MAVEN_CACHE_TOKEN": "secret",
        })
        for request in requests:
            self.assertTrue(request.full_url.startswith(artifact.CENTRAL + "/"))
            self.assertFalse(request.has_header("Authorization"))

    def test_active_mirror_uses_authentication(self):
        requests = self.run_download({
            "MAVEN_CACHE_ACTIVE": "true",
            "MAVEN_CACHE_USER": "user",
            "MAVEN_CACHE_TOKEN": "secret",
        })
        for request in requests:
            self.assertTrue(request.full_url.startswith(artifact.MIRROR + "/"))
            self.assertEqual("Basic dXNlcjpzZWNyZXQ=", request.get_header("Authorization"))

    def test_rejects_missing_mirror_credentials(self):
        with mock.patch.object(artifact.urllib.request, "build_opener") as opener:
            with self.assertRaises(ValueError):
                artifact.download(PATH, self.destination, {"MAVEN_CACHE_ACTIVE": "true"})
        opener.assert_not_called()

    def test_checksum_failure_preserves_existing_file(self):
        self.destination.write_bytes(b"old")
        opener = mock.Mock()
        opener.open.side_effect = [Response(CHECKSUM), Response(b"corrupt")]
        with mock.patch.object(artifact.urllib.request, "build_opener", return_value=opener):
            with self.assertRaises(ValueError):
                artifact.download(PATH, self.destination, {})
        self.assertEqual(b"old", self.destination.read_bytes())

    def test_valid_cached_file_is_verified(self):
        self.destination.write_bytes(CONTENT)
        opener = mock.Mock()
        opener.open.return_value = Response(CHECKSUM)
        with mock.patch.object(artifact.urllib.request, "build_opener", return_value=opener):
            artifact.download(PATH, self.destination, {})
        self.assertEqual(1, opener.open.call_count)

    def test_download_permissions_respect_umask(self):
        original = artifact.os.umask(0o027)
        try:
            self.run_download({})
            self.assertEqual(0o640, self.destination.stat().st_mode & 0o777)
        finally:
            artifact.os.umask(original)

    def test_rate_limit_retries_are_bounded(self):
        opener = mock.Mock()
        opener.open.side_effect = urllib.error.HTTPError("url", 429, "limited", {}, None)
        with mock.patch.object(artifact.urllib.request, "build_opener", return_value=opener):
            with mock.patch.object(artifact.time, "sleep") as sleep:
                with self.assertRaises(urllib.error.HTTPError):
                    artifact.download(PATH, self.destination, {})
        self.assertEqual(3, opener.open.call_count)
        self.assertEqual([mock.call(1), mock.call(2)], sleep.call_args_list)

    def test_errors_do_not_log_exception_details(self):
        output = io.StringIO()
        with mock.patch.object(artifact, "download", side_effect=ValueError("private secret")):
            with mock.patch.object(artifact.sys, "argv", ["download", PATH, "target"]):
                with contextlib.redirect_stderr(output):
                    self.assertEqual(1, artifact.main())
        self.assertNotIn("private secret", output.getvalue())

    def test_redirect_is_not_followed(self):
        handler = artifact.NoRedirect()
        self.assertIsNone(handler.redirect_request(None, None, 302, "", {}, "https://example.com"))

    def test_invalid_paths_are_rejected(self):
        for path in ("../artifact.jar", "a/../artifact.jar", "a/artifact.jar?secret=1"):
            with self.subTest(path=path):
                with self.assertRaises(ValueError):
                    artifact.download(path, self.destination, {})

    def test_setup_controls_artifact_downloads(self):
        cases = (
            ("internal PR", "pull_request", "refs/heads/main", "user", "token", "", True, False),
            ("external PR", "pull_request", "refs/pull/42/merge", "", "", "", True, False),
            ("main", "push", "refs/heads/main", "user", "token", "", True, True),
            ("missing credentials", "push", "refs/heads/main", "", "", "", True, False),
            ("mirror down", "push", "refs/heads/main", "user", "token", "", False, False),
            ("disabled", "push", "refs/heads/main", "user", "token", "true", True, False),
            ("untrusted branch", "push", "refs/heads/feature", "user", "token", "", True, False),
        )
        for name, event, ref, user, token, disabled, available, use_mirror in cases:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as home:
                env_file = Path(home) / "env"
                env_file.touch()
                env = {
                    "GITHUB_EVENT_NAME": event,
                    "GITHUB_REF": ref,
                    "GITHUB_ENV": str(env_file),
                    "MAVEN_MIRROR_USERNAME": user,
                    "MAVEN_MIRROR_TOKEN": token,
                    "MAVEN_MIRROR_DISABLED": disabled,
                }
                with mock.patch.object(mirror_setup, "probe", return_value=available) as probe:
                    with contextlib.redirect_stdout(io.StringIO()):
                        mirror_setup.run(env, home)
                if event == "pull_request":
                    probe.assert_not_called()
                exported = dict(line.split("=", 1) for line in env_file.read_text().splitlines() if line)
                self.destination.unlink(missing_ok=True)
                requests = self.run_download(exported)
                expected = artifact.MIRROR if use_mirror else artifact.CENTRAL
                self.assertTrue(all(request.full_url.startswith(expected + "/") for request in requests))
                self.assertTrue(all(request.has_header("Authorization") == use_mirror for request in requests))


if __name__ == "__main__":
    unittest.main()
