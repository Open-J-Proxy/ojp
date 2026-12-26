import os
from pathlib import Path
import subprocess
import sys
import tarfile
from tempfile import TemporaryDirectory
import unittest
import xml.etree.ElementTree as ET


SCRIPTS = Path(__file__).resolve().parent
PACK = SCRIPTS / "package-jdbc-build.py"
RESTORE = SCRIPTS / "restore-jdbc-build.sh"


class JdbcBuildBundleTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.producer = self.root / "producer"
        self.consumer = self.root / "consumer"
        self.runner = self.root / "runner"
        self.repo = self.producer / "maven" / "repository"
        self.bundle = self.runner / "ojp-jdbc-build" / "ojp-jdbc-build.tar.gz"
        self.bundle.parent.mkdir(parents=True)
        self.target = self.producer / "ojp-jdbc-driver/target"
        self.plugin = "org/apache/maven/plugins/maven-surefire-plugin/3.2.5/maven-surefire-plugin-3.2.5"
        self.provider = "org/apache/maven/surefire/surefire-junit-platform/3.2.5/surefire-junit-platform-3.2.5.jar"
        for name in (f"{self.plugin}.pom", f"{self.plugin}.jar", self.provider,
                     "org/openjproxy/ojp-parent/version/ojp-parent-version.pom"):
            self.write(self.repo / name, "artifact")
        self.write(self.repo / self.plugin.rsplit("/", 1)[0] / "_remote.repositories",
                   "maven-surefire-plugin-3.2.5.jar>ojp-cache=\n")
        self.write(self.repo / f"{self.plugin}.pom.lastUpdated", "rate limit")
        self.write(self.target / "classes/Driver.class", "driver")
        self.write(self.target / "test-classes/DriverConnectUrlTest.class", "test")
        self.write(self.target / "surefire-reports/TEST-stale.xml", "stale result")
        self.write(self.target.parent / "pom.xml",
                   """<project xmlns="http://maven.apache.org/POM/4.0.0"><build><plugins><plugin>
                   <artifactId>maven-surefire-plugin</artifactId><version>3.2.5</version>
                   </plugin></plugins></build></project>""")
        self.settings = self.repo.parent / "settings.xml"
        self.consumer.mkdir()
        subprocess.run(["git", "init", "-q"], cwd=self.consumer, check=True)
        subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.org",
                        "commit", "--allow-empty", "-qm", "consumer checkout"],
                       cwd=self.consumer, check=True)
        self.sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.consumer,
                                           text=True).strip()
        (self.consumer / "ojp-jdbc-driver").mkdir()

    def write(self, path, content):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def package(self, sha=None):
        return subprocess.run(
            [sys.executable, str(PACK), str(self.repo), str(self.settings), str(self.bundle), sha or self.sha],
            cwd=self.producer, capture_output=True, text=True,
        )

    def restore(self):
        return subprocess.run(
            ["bash", str(RESTORE)], cwd=self.consumer, capture_output=True, text=True,
            env={**os.environ, "RUNNER_TEMP": str(self.runner), "GITHUB_WORKSPACE": str(self.consumer),
                 "GITHUB_ENV": str(self.runner / "env")},
        )

    def test_handoff_restores_surefire_into_a_private_offline_repository(self):
        result = self.package()
        self.assertEqual(result.returncode, 0, result.stderr)
        result = self.restore()
        self.assertEqual(result.returncode, 0, result.stderr)
        restored = self.bundle.parent
        self.assertTrue((restored / "repository" / self.provider).is_file())
        self.assertTrue((restored / "repository" / f"{self.plugin}.pom").is_file())
        self.assertFalse((restored / "repository" / f"{self.plugin}.pom.lastUpdated").exists())
        self.assertTrue((self.consumer / "ojp-jdbc-driver/target/test-classes/DriverConnectUrlTest.class").is_file())
        self.assertFalse((self.consumer / "ojp-jdbc-driver/target/surefire-reports").exists())
        self.assertIn("MAVEN_ARGS=--offline", (self.runner / "env").read_text())
        self.assertIn(f"-Dmaven.repo.local={restored / 'repository'}", (self.runner / "env").read_text())

    def test_trusted_mirror_transfer_keeps_repository_id_only(self):
        self.write(self.settings, """<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
            <servers><server><id>ojp-cache</id><password>secret-value</password></server></servers>
            <mirrors><mirror><id>ojp-cache</id><mirrorOf>central</mirrorOf>
            <url>https://mirror.example.test/</url></mirror></mirrors></settings>""")
        result = self.package()
        self.assertEqual(result.returncode, 0, result.stderr)
        with tarfile.open(self.bundle) as archive:
            settings = archive.extractfile("offline-settings.xml").read()
            self.assertNotIn(b"secret-value", settings)
            self.assertNotIn(b"mirror.example.test", settings)
            root = ET.fromstring(settings)
            self.assertEqual(root.findtext("{*}mirrors/{*}mirror/{*}id"), "ojp-cache")
            self.assertEqual(root.findtext("{*}offline"), "true")
            self.assertNotIn("settings.xml", archive.getnames())

    def test_missing_surefire_pom_prevents_publication(self):
        (self.repo / f"{self.plugin}.pom").unlink()
        result = self.package()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing Surefire 3.2.5 pom", result.stderr)
        self.assertFalse(self.bundle.exists())

    def test_wrong_commit_prevents_restore(self):
        result = self.package(sha="different-commit")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(self.restore().returncode, 0)
        self.assertFalse((self.runner / "env").exists())


if __name__ == "__main__":
    unittest.main()
