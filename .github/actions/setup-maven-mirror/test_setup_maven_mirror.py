import base64
import contextlib
from http.server import BaseHTTPRequestHandler, HTTPServer
import importlib.util
import io
from pathlib import Path
import re
import tempfile
import threading
import unittest
from unittest import mock
import urllib.error
import xml.etree.ElementTree as ET


DIRECTORY = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location(
    "setup_maven_mirror", DIRECTORY / "setup_maven_mirror.py"
)
mirror = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(mirror)


class MirrorSetupTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(dir=DIRECTORY, prefix=".test-")
        self.addCleanup(directory.cleanup)
        self.home = Path(directory.name)
        self.settings = self.home / ".m2" / "settings.xml"
        self.env_file = self.home / "github-env"
        self.env_file.touch()
        self.env = {
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": "refs/heads/main",
            "GITHUB_ENV": str(self.env_file),
            "MAVEN_MIRROR_USERNAME": "private-user-7c19",
            "MAVEN_MIRROR_TOKEN": "private-token-1ad9",
        }

    def write_settings(self, content):
        self.settings.parent.mkdir(exist_ok=True)
        self.settings.write_text(content, encoding="utf-8")

    def invoke(self, available=True):
        output = io.StringIO()
        with mock.patch.object(mirror, "probe", return_value=available) as probe:
            with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
                mirror.run(self.env, self.home)
        log = output.getvalue()
        for key in ("MAVEN_MIRROR_USERNAME", "MAVEN_MIRROR_TOKEN"):
            if self.env.get(key):
                self.assertNotIn(self.env[key], log)
                if self.settings.exists():
                    self.assertNotIn(self.env[key], self.settings.read_text())
        return log, probe

    def assert_direct_untouched(self, reason):
        original = self.settings.read_bytes() if self.settings.exists() else None
        if reason == "configuration unavailable":
            with mock.patch.object(mirror, "probe") as probe:
                output = io.StringIO()
                with contextlib.redirect_stdout(output):
                    with self.assertRaises(SystemExit) as error:
                        mirror.run(self.env, self.home)
            self.assertEqual(1, error.exception.code)
            self.assertTrue(output.getvalue().startswith("::error::"))
        else:
            log, probe = self.invoke()
            self.assertEqual("Direct Maven Central\n", log)
        probe.assert_not_called()
        self.assertEqual("", self.env_file.read_text())
        self.assertEqual(
            original, self.settings.read_bytes() if self.settings.exists() else None
        )

    def test_should_configure_mirror_and_export_credentials_after_probe(self):
        def verify_before_export(username, token):
            self.assertEqual("", self.env_file.read_text())
            self.assertFalse(self.settings.exists())
            return True

        with mock.patch.object(mirror, "probe", side_effect=verify_before_export):
            with contextlib.redirect_stdout(io.StringIO()):
                mirror.run(self.env, self.home)
        root = ET.parse(self.settings).getroot()
        self.assertEqual("ojp-cache", root.findtext("mirrors/mirror/id"))
        self.assertEqual(mirror.MIRROR_URL, root.findtext("mirrors/mirror/url"))
        self.assertEqual("central", root.findtext("mirrors/mirror/mirrorOf"))
        self.assertEqual(mirror.USER_REFERENCE, root.findtext("servers/server/username"))
        self.assertEqual(mirror.TOKEN_REFERENCE, root.findtext("servers/server/password"))
        self.assertEqual(
            "\nMAVEN_CACHE_USER=" + self.env["MAVEN_MIRROR_USERNAME"]
            + "\nMAVEN_CACHE_TOKEN=" + self.env["MAVEN_MIRROR_TOKEN"] + "\n",
            self.env_file.read_text(),
        )
        self.assertEqual(0o600, self.settings.stat().st_mode & 0o777)

    def test_should_allow_main_and_lts_branches(self):
        for ref in ("refs/heads/main", "refs/heads/lts/1.0", "refs/heads/lts/2/fix"):
            with self.subTest(ref=ref):
                self.env["GITHUB_REF"] = ref
                log, probe = self.invoke()
                self.assertEqual("Private Maven Central mirror\n", log)
                probe.assert_called_once_with(
                    self.env["MAVEN_MIRROR_USERNAME"], self.env["MAVEN_MIRROR_TOKEN"]
                )

    def test_should_reject_untrusted_events_even_on_trusted_refs(self):
        for event in ("pull_request_target", "schedule", "", "release"):
            for ref in ("refs/heads/main", "refs/heads/lts/1.0"):
                with self.subTest(event=event, ref=ref):
                    self.env.update(GITHUB_EVENT_NAME=event, GITHUB_REF=ref)
                    self.assert_direct_untouched("untrusted")

    def test_pull_requests_reuse_only_existing_mirror_artifacts(self):
        self.env.update(GITHUB_EVENT_NAME="pull_request", MAVEN_MIRROR_DISABLED="true")
        artifact_dir = self.home / ".m2/repository/example/library/1.0"
        artifact_dir.mkdir(parents=True)
        tracking = artifact_dir / "_remote.repositories"
        original = (b"# Maven tracking\nlibrary-1.0.pom>ojp-cache=\n"
                    b"library-1.0.jar>ojp-cache=\nother.jar>other-repo=\n"
                    b"absent.jar>ojp-cache=\n")
        tracking.write_bytes(original)
        for name in ("library-1.0.pom", "library-1.0.jar", "other.jar"):
            (artifact_dir / name).touch()
        log, probe = self.invoke()
        probe.assert_not_called()
        self.assertIn("registered 2 mirror artifacts", log)
        self.assertEqual(
            original + b"library-1.0.pom>central=\nlibrary-1.0.jar>central=\n",
            tracking.read_bytes(),
        )
        self.assertFalse(self.settings.exists())
        self.assertEqual("", self.env_file.read_text())
        log, _ = self.invoke()
        self.assertIn("registered 0 mirror artifacts", log)

    def test_pull_request_rejects_existing_central_mirror_before_reusing_cache(self):
        self.env["GITHUB_EVENT_NAME"] = "pull_request"
        self.write_settings(
            "<settings><mirrors><mirror><id>other</id>"
            "<mirrorOf>central</mirrorOf><url>https://example.test</url>"
            "</mirror></mirrors></settings>"
        )
        self.assert_direct_untouched("configuration unavailable")

    def test_pull_request_handles_missing_cache_and_tracking_without_final_newline(self):
        self.env["GITHUB_EVENT_NAME"] = "pull_request"
        log, _ = self.invoke()
        self.assertIn("registered 0 mirror artifacts", log)
        artifact_dir = self.home / ".m2/repository/example/library/1.0"
        artifact_dir.mkdir(parents=True)
        (artifact_dir / "library-1.0.jar").touch()
        tracking = artifact_dir / "_remote.repositories"
        tracking.write_bytes(b"library-1.0.jar>ojp-cache=")
        self.invoke()
        self.assertEqual(
            b"library-1.0.jar>ojp-cache=\nlibrary-1.0.jar>central=\n",
            tracking.read_bytes(),
        )

    def test_trusted_push_does_not_change_cache_tracking(self):
        artifact_dir = self.home / ".m2/repository/example/library/1.0"
        artifact_dir.mkdir(parents=True)
        (artifact_dir / "library-1.0.jar").touch()
        tracking = artifact_dir / "_remote.repositories"
        tracking.write_bytes(b"library-1.0.jar>ojp-cache=\n")
        self.invoke()
        self.assertEqual(b"library-1.0.jar>ojp-cache=\n", tracking.read_bytes())

    def test_should_not_read_credentials_for_untrusted_context(self):
        class ProtectedEnvironment(dict):
            def get(self, key, default=None):
                if key in ("MAVEN_MIRROR_USERNAME", "MAVEN_MIRROR_TOKEN"):
                    raise AssertionError("Untrusted credentials accessed")
                return super().get(key, default)

        env = ProtectedEnvironment(self.env, GITHUB_REF="refs/heads/feature")
        with mock.patch.object(mirror, "probe") as probe:
            with contextlib.redirect_stdout(io.StringIO()):
                mirror.run(env, self.home)
        probe.assert_not_called()

    def test_should_reject_untrusted_or_missing_refs(self):
        for ref in ("", "main", "refs/heads/feature", "refs/heads/lts",
                    "refs/tags/main", "refs/pull/42/merge", "refs/heads/main/evil"):
            with self.subTest(ref=ref):
                self.env["GITHUB_REF"] = ref
                self.assert_direct_untouched("untrusted")

    def test_should_disable_case_insensitively(self):
        for value in ("true", "TRUE", "TrUe"):
            with self.subTest(value=value):
                self.env["MAVEN_MIRROR_DISABLED"] = value
                self.assert_direct_untouched("disabled")

    def test_should_require_both_credentials(self):
        for username, token in (("", ""), ("user", ""), ("", "token")):
            with self.subTest(username=username, token=token):
                self.env.update(MAVEN_MIRROR_USERNAME=username, MAVEN_MIRROR_TOKEN=token)
                self.assert_direct_untouched("missing credentials")

    def test_should_reject_environment_command_injection(self):
        for field in ("MAVEN_MIRROR_USERNAME", "MAVEN_MIRROR_TOKEN"):
            for character in ("\n", "\r", "\0"):
                with self.subTest(field=field, character=repr(character)):
                    original = self.env[field]
                    self.env[field] = "secret" + character + "EVIL=value"
                    self.assert_direct_untouched("invalid credentials")
                    self.env[field] = original
        self.env["MAVEN_MIRROR_USERNAME"] = "user:password"
        self.assert_direct_untouched("invalid credentials")

    def test_should_fall_back_before_build_when_cache_is_unavailable(self):
        self.write_settings("<settings><offline>false</offline></settings>")
        original = self.settings.read_bytes()
        log, probe = self.invoke(available=False)
        self.assertTrue(log.startswith("Fallback to Maven Central\n::warning::"))
        probe.assert_called_once()
        self.assertEqual(original, self.settings.read_bytes())
        self.assertEqual("", self.env_file.read_text())

    def test_should_preserve_setup_java_signing_profiles_and_unrelated_mirrors(self):
        for prefix, declaration in (
                ("", ""), ("", ' xmlns="http://maven.apache.org/SETTINGS/1.2.0"'),
                ("m:", ' xmlns:m="http://maven.apache.org/SETTINGS/1.0.0"')):
            with self.subTest(prefix=prefix, declaration=declaration):
                document = """<settings DECL>
                  <!--signing configuration-->
                  <localRepository>/existing/repository</localRepository>
                  <servers><server><id>central</id><username>${env.SONATYPE_USERNAME}</username>
                  <password>${env.SONATYPE_PASSWORD}</password><privateKey>signing.key</privateKey>
                  <configuration><custom>keep</custom></configuration></server></servers>
                  <mirrors><mirror><id>internal</id><url>https://internal.invalid</url>
                  <mirrorOf>company-releases</mirrorOf></mirror></mirrors>
                  <proxies><proxy><id>proxy</id></proxy></proxies>
                  <profiles><profile><id>signing</id><properties>
                  <gpg.executable>gpg</gpg.executable></properties></profile></profiles>
                  <activeProfiles><activeProfile>signing</activeProfile></activeProfiles>
                  </settings>""".replace(" DECL", declaration)
                if prefix:
                    document = re.sub(r"<(/?)([A-Za-z][\w.]*)",
                                      r"<\1" + prefix + r"\2", document)
                self.write_settings(document)
                log, _ = self.invoke()
                self.assertEqual("Private Maven Central mirror\n", log)
                root = ET.parse(self.settings).getroot()
                ns = root.tag[:-len("settings")]
                self.assertEqual("signing.key", root.findtext(
                    f"{ns}servers/{ns}server/{ns}privateKey"))
                self.assertEqual("${env.SONATYPE_USERNAME}", root.findtext(
                    f"{ns}servers/{ns}server/{ns}username"))
                self.assertEqual("${env.SONATYPE_PASSWORD}", root.findtext(
                    f"{ns}servers/{ns}server/{ns}password"))
                self.assertEqual("keep", root.findtext(
                    f"{ns}servers/{ns}server/{ns}configuration/{ns}custom"))
                self.assertEqual("signing", root.findtext(
                    f"{ns}activeProfiles/{ns}activeProfile"))
                self.assertEqual("gpg", root.findtext(
                    f"{ns}profiles/{ns}profile/{ns}properties/{ns}gpg.executable"))
                self.assertEqual("company-releases", root.findtext(
                    f"{ns}mirrors/{ns}mirror/{ns}mirrorOf"))
                self.assertIn("<!--signing configuration-->", self.settings.read_text())

    def test_should_insert_sections_in_maven_schema_order(self):
        self.write_settings("<settings><offline>false</offline><pluginGroups/>"
                            "<proxies/><profiles/><activeProfiles/></settings>")
        self.invoke()
        self.assertEqual(
            ["offline", "pluginGroups", "servers", "mirrors", "proxies",
             "profiles", "activeProfiles"],
            [element.tag for element in ET.parse(self.settings).getroot()],
        )

    def test_should_be_idempotent(self):
        self.invoke()
        original = self.settings.read_bytes()
        self.invoke()
        self.assertEqual(original, self.settings.read_bytes())
        root = ET.parse(self.settings).getroot()
        self.assertEqual(1, len(root.findall("servers/server")))
        self.assertEqual(1, len(root.findall("mirrors/mirror")))

    def test_should_fail_safe_for_conflicting_mirrors_and_servers(self):
        for body in (
                "<servers><server><id>ojp-cache</id><password>old</password></server></servers>",
                *("<mirrors><mirror><id>other</id><mirrorOf>" + expression
                  + "</mirrorOf></mirror></mirrors>"
                  for expression in ("central", "*", "external:*", "company,central")),
                "<servers/><servers/>", "<mirrors/><mirrors/>"):
            with self.subTest(body=body):
                self.write_settings("<settings>" + body + "</settings>")
                self.assert_direct_untouched("configuration unavailable")

    def test_should_preserve_a_mirror_excluding_central(self):
        self.write_settings("<settings><mirrors><mirror><id>other</id>"
                            "<mirrorOf>*,!central</mirrorOf></mirror></mirrors></settings>")
        log, _ = self.invoke()
        self.assertEqual("Private Maven Central mirror\n", log)

    def test_should_preserve_http_only_mirror_for_unrelated_repositories(self):
        self.write_settings("<settings><mirrors><mirror><id>http-repositories</id>"
                            "<url>https://internal.invalid</url>"
                            "<mirrorOf>external:http:*</mirrorOf></mirror></mirrors></settings>")
        log, _ = self.invoke()
        self.assertEqual("Private Maven Central mirror\n", log)
        root = ET.parse(self.settings).getroot()
        self.assertEqual(2, len(root.findall("mirrors/mirror")))
        self.assertEqual("external:http:*", root.findtext("mirrors/mirror/mirrorOf"))

    def test_should_fail_safe_for_malformed_or_unsupported_settings(self):
        for content in (
                "", "<settings>", "<other/>",
                '<!DOCTYPE settings [<!ENTITY x "value">]><settings>&x;</settings>'):
            with self.subTest(content=content):
                self.write_settings(content)
                original = self.settings.read_bytes()
                if content in ("", "<settings>"):
                    with self.assertRaises(SystemExit) as error:
                        self.invoke()
                    self.assertEqual(1, error.exception.code)
                    self.assertEqual(original, self.settings.read_bytes())
                    self.assertEqual("", self.env_file.read_text())
                else:
                    self.assert_direct_untouched("configuration unavailable")

    def test_should_not_follow_settings_symlinks(self):
        target = self.home / "original.xml"
        target.write_text("<settings/>")
        self.settings.parent.mkdir()
        self.settings.symlink_to(target)
        self.assert_direct_untouched("configuration unavailable")
        self.assertEqual("<settings/>", target.read_text())

    def test_should_not_configure_without_github_environment_file(self):
        del self.env["GITHUB_ENV"]
        self.assert_direct_untouched("configuration unavailable")

    def test_should_restore_original_settings_when_environment_write_fails(self):
        self.write_settings("<settings><profiles/></settings>")
        original = self.settings.read_bytes()
        real_open = Path.open

        def fail_env(path, *args, **kwargs):
            if path == self.env_file and args and args[0] == "a":
                raise OSError("private-token-1ad9")
            return real_open(path, *args, **kwargs)

        with mock.patch.object(Path, "open", fail_env):
            with self.assertRaises(SystemExit) as error:
                self.invoke()
        self.assertEqual(1, error.exception.code)
        self.assertEqual(original, self.settings.read_bytes())
        self.assertEqual([], list(self.settings.parent.glob("settings.xml.*")))

    def test_should_fail_closed_instead_of_claiming_direct_with_existing_cache(self):
        for reason in ("disabled", "untrusted", "missing", "outage", "malformed"):
            for namespace in ("", ' xmlns="http://maven.apache.org/SETTINGS/1.2.0"'):
                with self.subTest(reason=reason, namespace=namespace):
                    self.env.update(
                        GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main",
                        MAVEN_MIRROR_DISABLED="false",
                        MAVEN_MIRROR_USERNAME="private-user-7c19",
                        MAVEN_MIRROR_TOKEN="private-token-1ad9",
                    )
                    self.write_settings("<settings" + namespace + "/>")
                    self.invoke()
                    original = self.settings.read_bytes()
                    self.env_file.write_text("")
                    if reason == "disabled":
                        self.env["MAVEN_MIRROR_DISABLED"] = "true"
                    elif reason == "untrusted":
                        self.env["GITHUB_EVENT_NAME"] = "pull_request_target"
                    elif reason == "missing":
                        self.env["MAVEN_MIRROR_TOKEN"] = ""
                    elif reason == "malformed":
                        self.settings.write_bytes(original.replace(
                            b"</settings>", b"<broken></settings>"
                        ).replace(b"</m:settings>", b"<broken></m:settings>"))
                        original = self.settings.read_bytes()
                    with self.assertRaises(SystemExit) as error:
                        self.invoke(available=False)
                    self.assertEqual(1, error.exception.code)
                    self.assertEqual(original, self.settings.read_bytes())
                    self.assertEqual("", self.env_file.read_text())

    def test_should_fail_closed_for_conflicting_same_id_mirror(self):
        self.write_settings("<settings><mirrors><mirror><id>ojp-cache</id>"
                            "<url>https://other.invalid</url><mirrorOf>central</mirrorOf>"
                            "</mirror></mirrors></settings>")
        with self.assertRaises(SystemExit):
            self.invoke()
        self.assertEqual("", self.env_file.read_text())

    def test_should_reject_existing_cache_auth_or_layout_overrides(self):
        for extra in ("<configuration/>", "<password>override</password>"):
            with self.subTest(extra=extra):
                self.write_settings(
                    "<settings><servers><server><id>ojp-cache</id>"
                    "<username>${env.MAVEN_CACHE_USER}</username>"
                    "<password>${env.MAVEN_CACHE_TOKEN}</password>" + extra
                    + "</server></servers></settings>"
                )
                self.assert_direct_untouched("configuration unavailable")
        self.write_settings(
            "<settings><mirrors><mirror><id>ojp-cache</id>"
            "<url>" + mirror.MIRROR_URL + "</url><mirrorOf>central</mirrorOf>"
            "<mirrorOfLayouts>p2</mirrorOfLayouts></mirror></mirrors></settings>"
        )
        with self.assertRaises(SystemExit):
            self.invoke()
        self.assertEqual("", self.env_file.read_text())

    def test_should_fail_closed_for_existing_other_central_mirror_in_direct_mode(self):
        self.write_settings("<settings><mirrors><mirror><id>corporate</id>"
                            "<mirrorOf>*</mirrorOf></mirror></mirrors></settings>")
        self.env["MAVEN_MIRROR_DISABLED"] = "true"
        with self.assertRaises(SystemExit):
            self.invoke()
        self.assertEqual("", self.env_file.read_text())

    def test_should_reject_utf16_doctype_and_preserve_original(self):
        original = ('<?xml version="1.0" encoding="UTF-16"?>'
                    '<!DOCTYPE settings [<!ENTITY x "expanded">]>'
                    '<settings><localRepository>&x;</localRepository></settings>').encode("utf-16")
        self.settings.parent.mkdir()
        self.settings.write_bytes(original)
        with self.assertRaises(SystemExit):
            self.invoke()
        self.assertEqual(original, self.settings.read_bytes())
        self.assertEqual("", self.env_file.read_text())

    def test_should_allow_workflow_dispatch_and_false_disabled(self):
        self.env.update(GITHUB_EVENT_NAME="workflow_dispatch", MAVEN_MIRROR_DISABLED="false")
        log, _ = self.invoke()
        self.assertEqual("Private Maven Central mirror\n", log)


class ProbeTest(unittest.TestCase):
    def test_should_use_https_basic_auth_timeout_and_reject_redirects(self):
        response = mock.MagicMock()
        response.__enter__.return_value.status = 200
        opener = mock.Mock()
        opener.open.return_value = response
        with mock.patch.object(mirror.urllib.request, "build_opener", return_value=opener) as build:
            self.assertTrue(mirror.probe("user", "token"))
        request = opener.open.call_args.args[0]
        self.assertEqual(mirror.PROBE_URL, request.full_url)
        self.assertTrue(request.full_url.startswith("https://"))
        self.assertEqual("Basic " + base64.b64encode(b"user:token").decode(),
                         request.get_header("Authorization"))
        self.assertEqual({"timeout": 10}, opener.open.call_args.kwargs)
        self.assertTrue(any(isinstance(handler, mirror.NoRedirect)
                            for handler in build.call_args.args))
        self.assertTrue(any(isinstance(handler, mirror.urllib.request.HTTPSHandler)
                            for handler in build.call_args.args))

    def test_should_fail_without_logging_exception_details(self):
        opener = mock.Mock()
        output = io.StringIO()
        for error in (TimeoutError("secret-token"), OSError("secret-token"),
                      urllib.error.URLError("secret-token")):
            with self.subTest(error=type(error).__name__):
                opener.open.side_effect = error
                with mock.patch.object(mirror.urllib.request, "build_opener", return_value=opener):
                    with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
                        self.assertFalse(mirror.probe("user", "secret-token"))
        self.assertEqual("", output.getvalue())

    def test_should_handle_real_http_statuses_without_following_redirects(self):
        requests = []
        status = 200

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                requests.append((self.path, self.headers.get("Authorization")))
                self.send_response(status)
                if status in (301, 302, 307, 308):
                    self.send_header("Location", "/credential-leak")
                self.end_headers()

            def log_message(self, *args):
                pass

        server = HTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            for status in (200, 204, 301, 302, 307, 308, 401, 403, 404, 429, 500, 503):
                with self.subTest(status=status):
                    requests.clear()
                    url = f"http://127.0.0.1:{server.server_port}/immutable.pom"
                    with mock.patch.object(mirror, "PROBE_URL", url):
                        self.assertEqual(status == 200, mirror.probe("user", "token"))
                    self.assertEqual([("/immutable.pom", "Basic dXNlcjp0b2tlbg==")], requests)
        finally:
            server.shutdown()
            thread.join()
            server.server_close()


class ReleaseWorkflowTest(unittest.TestCase):
    def test_should_use_central_directly_for_release(self):
        release = (DIRECTORY.parents[2] / ".github" / "workflows" / "release.yml").read_text()
        self.assertNotIn("./.github/actions/setup-maven-mirror", release)
        self.assertIn("server-id: central", release)
        self.assertIn("./mvnw --batch-mode deploy", release)


if __name__ == "__main__":
    unittest.main()
