#!/usr/bin/env python3
"""Run one Maven reliability experiment and write evidence for the GitHub Actions report."""

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import platform
import re
import shlex
import shutil
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zipfile


JDBC = "ojp-jdbc-driver"
SERVER = "ojp-server"
STARTER = "spring-boot-starter-ojp"
JAVA_MATRIX = (11, 17, 21, 25)
SCOPES = ("reactor-25", "starter-17", *(f"jdbc-{java}" for java in JAVA_MATRIX))
SMOKE_TEST = "DriverConnectUrlTest"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def pom_value(pom, name, default=None):
    value = pom.findtext(f"m:{name}", namespaces=NS)
    return value if value is not None else default


def module_pom(module):
    return ET.parse(Path(module) / "pom.xml").getroot()


def check_checkout():
    require(subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
            == os.environ["GITHUB_SHA"], "Checkout commit does not match the workflow SHA")
    require(not subprocess.check_output([
        "git", "status", "--porcelain", "--untracked-files=all", "--ignored=matching",
    ]), "Checkout contains modified, untracked or ignored inputs")


def has_ojp_artifacts(repository):
    org = repository / "org"
    return any(org.glob("openjproxy*"))


def file_class_versions(files):
    versions = Counter()
    for path in files:
        with path.open("rb") as stream:
            magic, _, major = struct.unpack(">IHH", stream.read(8))
        require(magic == 0xCAFEBABE, f"Invalid class file {path}")
        versions[major] += 1
    return dict(sorted(versions.items()))


def jar_entries(path):
    with zipfile.ZipFile(path) as jar:
        names = sorted(entry.filename for entry in jar.infolist() if not entry.is_dir())
    require(bool(names) and len(names) == len(set(names)), f"Empty JAR or duplicate entries in {path}")
    return names


def inventory(scope):
    parent = module_pom(".")
    default_version = pom_value(parent, "version")
    if scope == "reactor-25":
        modules = [element.text for element in parent.findall("m:modules/m:module", NS)]
    else:
        modules = ["ojp-grpc-commons", "ojp-testcontainers", JDBC]
        if scope == "starter-17":
            modules.append(STARTER)
    result = {}
    expected_java = {SERVER: 25, STARTER: 17}
    for module in modules:
        pom = module_pom(module)
        target = Path(module) / "target"
        artifact = pom_value(pom, "artifactId")
        version = pom_value(pom, "version", default_version)
        classes = file_class_versions((target / "classes").rglob("*.class"))
        major = expected_java.get(module, 11) + 44
        require(set(classes) == {major}, f"{module}: expected class major {major}, found {classes}")
        jars = {
            path.name: jar_entries(path) for path in sorted(target.glob(f"{artifact}-{version}*.jar"))
        }
        primary = f"{artifact}-{version}.jar"
        require(primary in jars, f"Missing primary package {primary}")
        result[module] = {"class_versions": classes, "jars": jars}
    grpc_classes = Path("ojp-grpc-commons/target/classes/com/openjproxy/grpc")
    require((grpc_classes / "StatementServiceGrpc.class").is_file(), "Missing generated gRPC stub")
    jdbc_primary = result[JDBC]["jars"][f"{JDBC}-{pom_value(module_pom(JDBC), 'version', default_version)}.jar"]
    require("META-INF/services/java.sql.Driver" in jdbc_primary, "Missing packaged JDBC service provider")
    return result


def classify_maven(log):
    # Maven's top-level diagnostic is more informative than incidental warnings.
    if re.search(r"Could not (resolve|transfer|find artifact)|Non-resolvable|PluginResolutionException|"
                 r"UnknownHostException|Could not download|wget:|curl:", log, re.I):
        return "dependency-or-network"
    if re.search(r"COMPILATION ERROR|Compilation failure|invalid target release|"
                 r"UnsupportedClassVersionError|release version .* not supported", log, re.I):
        return "compilation-or-toolchain"
    if re.search(r"maven-surefire-plugin:.*:test|There are test failures", log, re.I):
        return "test-execution"
    if re.search(r"maven-(shade|jar|source|javadoc|install)-plugin:", log, re.I):
        return "packaging-or-install"
    return "maven-lifecycle"


class Experiment:
    def __init__(self, name):
        self.evidence = Path(os.environ["RUNNER_TEMP"]) / "evidence"
        self.evidence.mkdir(exist_ok=True)
        consuming = name.startswith("consume-")
        self.maven_command = "mvn" if consuming else "./mvnw"
        if consuming:
            self.repository = Path(os.environ["JDBC_MAVEN_REPOSITORY"])
            settings = Path(os.environ["JDBC_MAVEN_SETTINGS"])
        else:
            self.repository = self.evidence.parent / "maven" / "repository"
            self.repository.mkdir(parents=True, exist_ok=True)
            settings = self.repository.parent / "settings.xml"
            settings.write_text("<settings xmlns='http://maven.apache.org/SETTINGS/1.2.0'/>\n")
        self.settings = settings
        self.env = dict(os.environ, MAVEN_USER_HOME=str(self.repository.parent), MAVEN_SKIP_RC="true",
                        MAVEN_OPTS="-Dfile.encoding=UTF-8 -Duser.timezone=UTC",
                        MAVEN_ARGS=shlex.join([
                            "--batch-mode", "--no-transfer-progress", "--errors", "--strict-checksums",
                            "-s", str(settings), "-gs", str(settings),
                            f"-Dmaven.repo.local={self.repository}", "-Dgpg.skip=true",
                        ] + (["--offline"] if name.startswith(("warm-", "consume-")) else [])))
        self.result = {
            "experiment": name, "sha": os.environ["GITHUB_SHA"], "run_id": os.environ["GITHUB_RUN_ID"],
            "run_attempt": os.environ["GITHUB_RUN_ATTEMPT"], "first_attempt_success": False,
            "environment": {**{key: os.getenv(key) for key in (
                "ImageOS", "ImageVersion", "RUNNER_OS", "RUNNER_ARCH", "JAVA_HOME", "TZ", "LANG",
            )}, "kernel": platform.release(), "maven_options": self.env["MAVEN_ARGS"]},
            "failure_category": "interrupted-before-completion", "phases": [],
        }
        self.category = "setup-or-isolation"
        self.start = time.monotonic()
        self.write_result()

    def write_result(self):
        self.result["elapsed_seconds"] = round(time.monotonic() - self.start, 2)
        pending = self.evidence / "result.json.tmp"
        pending.write_text(json.dumps(self.result, indent=2) + "\n")
        pending.replace(self.evidence / "result.json")

    def command(self, phase, args, *, maven=False, limit=120, category=None):
        self.category = category or ("maven-lifecycle" if maven else "setup-or-isolation")
        log_path = self.evidence / f"{phase}.log"
        started = time.monotonic()
        remaining = 900 - (started - self.start)
        if remaining <= 0:
            self.category = "timeout"
            raise ValueError("Experiment exhausted its 15-minute command budget")
        command = ["timeout", "--kill-after=10s", f"{min(limit, remaining):.2f}s", *args]
        with log_path.open("w") as log:
            print(shlex.join(args), file=log, flush=True)
            status = subprocess.run(command, env=self.env, stdout=log,
                                    stderr=subprocess.STDOUT).returncode
        self.result["phases"].append({
            "phase": phase, "command": args, "exit_code": status,
            "elapsed_seconds": round(time.monotonic() - started, 2), "log": log_path.name,
        })
        if status:
            log = log_path.read_text(errors="replace")
            self.category = ("timeout" if status in {124, 137}
                             else classify_maven(log) if maven and category is None else self.category)
            print(log[-8000:], file=sys.stderr)
            raise ValueError(f"{phase} exited with {status}; see {log_path.name}")
        self.write_result()

    def maven(self, phase, *args, limit=120, category=None):
        self.command(phase, [self.maven_command, *args], maven=True, limit=limit, category=category)

    def toolchains(self):
        self.command("java", ["java", "-version"])
        self.maven("maven", "--version")
        for tool in ("java", "maven"):
            output = (self.evidence / f"{tool}.log").read_text()
            output = re.sub(r"\x1b\[[0-9;]*m", "", output)
            prefix = "openjdk version " if tool == "java" else "Apache Maven "
            self.result["environment"][tool] = next(
                line for line in output.splitlines() if line.startswith(prefix)
            )
        if self.result["experiment"] != "seed":
            jdk = self.result["experiment"].rsplit("-", 1)[-1]
            require(re.search(rf'"{jdk}(?:[.+"-])', self.result["environment"]["java"]), f"Expected JDK {jdk}")

    def provision(self):
        drivers = self.evidence.parent / "drivers"
        self.command("open-source-drivers", ["bash", "ojp-server/download-drivers.sh", str(drivers)],
                     limit=150, category="driver-provisioning")
        proprietary = self.evidence.parent / "proprietary"
        cockroach = self.evidence.parent / "cockroach"
        profile_drivers = self.evidence.parent / "driver-profile"
        for database in ("db2", "oracle", "sqlserver", "cockroachdb"):
            destination = cockroach if database == "cockroachdb" else proprietary
            self.maven(f"driver-{database}", "-f", "scripts/odbc-jdbc-drivers/pom.xml",
                       f"-Dodbc.database={database}", f"-Dodbc.drivers.directory={destination}",
                       "process-resources", limit=90, category="driver-provisioning")
        self.maven("odbc-driver-profile", "-Podbc-driver-versioning", "-pl", "scripts/odbc-jdbc-drivers",
                   "-Dodbc.database=h2", f"-Dodbc.drivers.directory={profile_drivers}",
                   "process-resources", category="driver-provisioning")
        self.maven("odbc-integration-profile", "-Podbc-integration-tests", "-pl", "ojp-odbc-integration",
                   "pre-integration-test", category="driver-provisioning")
        self.category = "driver-provisioning"
        provisioned = {}
        for directory, prefixes in (
            (drivers, ("h2-", "postgresql-", "mysql-connector-j-", "mariadb-java-client-")),
            (proprietary, ("mssql-jdbc-", "db2.jar", "oracle.jar")),
            (cockroach, ("postgresql-",)),
            (profile_drivers, ("h2-",)),
            (Path("ojp-odbc-integration/target/ojp-libs/all"),
             ("h2.jar", "postgresql.jar", "mysql-connector-j.jar", "mariadb-java-client.jar",
              "mssql-jdbc.jar", "jcc.jar", "ojdbc11.jar")),
        ):
            jars = sorted(directory.glob("*.jar"))
            require(len(jars) == len(prefixes) and all(
                any(jar.name.startswith(prefix) for jar in jars) for prefix in prefixes
            ), f"Unexpected driver set in {directory}: {jars}")
            for jar in jars:
                with zipfile.ZipFile(jar) as archive:
                    require(bool(archive.read("META-INF/services/java.sql.Driver").strip()),
                            f"{jar.name} has no JDBC provider")
            provisioned[directory.name] = [jar.name for jar in jars]
        return provisioned

    def build(self, scenario, scope):
        check_checkout()
        require(not has_ojp_artifacts(self.repository), "Repository contains pre-existing OJP artifacts")
        jars_before = sum(1 for _ in self.repository.rglob("*.jar"))
        self.result["dependency_jars_before"] = jars_before
        if scenario == "warm":
            require(jars_before > 0, "Warm seed unavailable or empty")
        else:
            require(not any(self.repository.iterdir()), "Cold repository was not empty")
        self.toolchains()
        if scenario == "seed":
            self.maven("seed-reactor", "clean", "install", "-DskipTests", limit=540)
            self.provision()
            # Surefire resolves its JUnit provider on first execution, even
            # after an install with test execution disabled.
            self.maven("seed-surefire-provider", "surefire:test", "-pl", JDBC, f"-Dtest={SMOKE_TEST}",
                       "-Dsurefire.failIfNoSpecifiedTests=true")
            for path in (self.repository / "org").glob("openjproxy*"):
                shutil.rmtree(path)
            require(not has_ojp_artifacts(self.repository), "Seed still contains OJP artifacts")
            return
        if scope.startswith("jdbc-"):
            self.maven("jdbc-reactor", "clean", "install", "-pl", JDBC, "-am", "-DskipTests", limit=420)
        else:
            modules = ["-pl", STARTER, "-am"] if scope == "starter-17" else []
            self.maven("reactor", "clean", "package", *modules, "-DskipTests", limit=540)
            require(not has_ojp_artifacts(self.repository), "Package installed OJP reactor artifacts")
        self.category = "packaging-contract"
        manifest = inventory(scope)
        if scope == "reactor-25":
            manifest["provisioned_drivers"] = self.provision()
            version = pom_value(module_pom(SERVER), "version", pom_value(module_pom("."), "version"))
            self.command("server-launch", [
                "python3", "scripts/test-server-artifact.py", f"{SERVER}/target/{SERVER}-{version}.jar",
            ], limit=65, category="packaging-contract")
        if scope.startswith("jdbc-"):
            reports = Path(JDBC) / "target" / "surefire-reports"
            try:
                self.maven("prepare-surefire-runtime", "surefire:test", "-pl", JDBC,
                           f"-Dtest={SMOKE_TEST}", "-Dsurefire.failIfNoSpecifiedTests=true")
                self.command("producer-test-execution", [
                    "python3", "scripts/check-surefire-execution.py", str(reports), SMOKE_TEST,
                ], category="test-execution")
            finally:
                if reports.is_dir():
                    shutil.copytree(reports, self.evidence / "producer-surefire-reports")
            if scenario == "cold":
                self.command("shared-archive", [
                    "python3", "scripts/package-jdbc-build.py", str(self.repository), str(self.settings),
                    str(self.evidence.parent / "ojp-jdbc-build.tar.gz"), os.environ["GITHUB_SHA"],
                ], category="artifact-production")
        (self.evidence / "inventory.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")

    def consume(self):
        self.category = "artifact-consumption"
        target = Path(JDBC) / "target"
        require((target / "classes").is_dir() and (target / "test-classes").is_dir(),
                "Shared build did not restore classes")
        require(has_ojp_artifacts(self.repository), "Shared build did not restore reactor artifacts")
        reports = target / "surefire-reports"
        require(not reports.exists(), "Producer supplied historical test reports")
        self.toolchains()
        # The direct goal is the same mechanism as Main CI. Maven has no other
        # OJP inputs here, and the consumer never runs a compile lifecycle.
        try:
            self.maven("shared-test", "surefire:test", "-pl", JDBC, f"-Dtest={SMOKE_TEST}",
                       "-Dsurefire.failIfNoSpecifiedTests=true", limit=300)
            self.command("shared-test-execution", [
                "python3", "scripts/check-surefire-execution.py", str(reports), SMOKE_TEST,
            ], category="test-execution")
        finally:
            if reports.is_dir():
                shutil.copytree(reports, self.evidence / "surefire-reports")


def report(directory, summary):
    names = ["seed", *(f"{mode}-{scope}" for mode in ("cold", "warm") for scope in SCOPES),
             *(f"consume-jdbc-{java}" for java in JAVA_MATRIX)]
    passed = os.environ["EXPERIMENT_JOBS"] == "success/success/success"
    results = {}
    lines = ["## Maven reliability report", "",
             f"Commit `{os.environ['GITHUB_SHA']}` · run {os.environ['GITHUB_RUN_ID']} · "
             f"attempt {os.environ['GITHUB_RUN_ATTEMPT']}", "",
             "| Experiment | First-attempt success | Seconds | Category | Runner image |",
             "| --- | --- | ---: | --- | --- |"]
    for name in names:
        path = directory / f"maven-evidence-{name}" / "result.json"
        if not path.is_file():
            lines.append(f"| {name} | unavailable | | checkout, setup, timeout, cancellation or evidence upload | |")
            passed = False
            continue
        result = json.loads(path.read_text())
        results[name] = result
        success = (result["first_attempt_success"] and result["sha"] == os.environ["GITHUB_SHA"]
                   and result["run_id"] == os.environ["GITHUB_RUN_ID"] and result["run_attempt"] == "1"
                   and result["experiment"] == name)
        passed &= success
        image = result["environment"]["ImageVersion"] or "unknown"
        lines.append(f"| {name} | {str(success).lower()} | {result['elapsed_seconds']} | "
                     f"{result['failure_category'] or '—'} | {image} |")
    lines += ["", "### Cold and warm packaging comparisons", ""]
    for scope in SCOPES:
        cold, warm = (
            directory / f"maven-evidence-{mode}-{scope}" / "inventory.json" for mode in ("cold", "warm")
        )
        matches = cold.is_file() and warm.is_file() and json.loads(cold.read_text()) == json.loads(warm.read_text())
        environments = [results.get(f"{mode}-{scope}", {}).get("environment", {}) for mode in ("cold", "warm")]
        same_tools = all(environments[0].get(key) and environments[0][key] == environments[1].get(key)
                         for key in ("java", "maven", "RUNNER_OS", "RUNNER_ARCH"))
        lines.append(f"- {scope} — inventories {'match' if matches else 'differ or are missing'}, "
                     f"toolchains {'match' if same_tools else 'differ or are missing'}")
        passed &= matches and same_tools
    passed &= os.environ["GITHUB_RUN_ATTEMPT"] == "1"
    lines += ["", f"Job outcomes (seed/build/consume) — {os.environ['EXPERIMENT_JOBS']}",
              "", f"**Verdict — {'reproducible under the tested conditions' if passed else 'unverified'}**"]
    summary.write_text("\n".join(lines) + "\n")
    with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a") as output:
        output.write(summary.read_text())
    return 0 if passed else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("seed", "cold", "warm", "consume", "report", "check-consumer"))
    parser.add_argument("scope", nargs="?", choices=SCOPES, default="reactor-25")
    args = parser.parse_args()
    if args.mode == "report":
        return report(Path(os.environ["RUNNER_TEMP"]) / "all-evidence",
                      Path(os.environ["RUNNER_TEMP"]) / "maven-reliability-report.md")
    if args.mode == "check-consumer":
        check_checkout()
        return 0
    name = "seed" if args.mode == "seed" else f"{args.mode}-{args.scope}"
    experiment = Experiment(name)
    try:
        require(os.environ["GITHUB_RUN_ATTEMPT"] == "1", "Only the initial workflow attempt is valid")
        if args.mode == "consume":
            experiment.consume()
        else:
            experiment.build(args.mode, args.scope)
    except Exception as error:
        experiment.result.update(failure_category=experiment.category, error=str(error))
        raise
    else:
        experiment.result.update(first_attempt_success=True, failure_category=None)
    finally:
        experiment.write_result()
    return 0


if __name__ == "__main__":
    sys.exit(main())
