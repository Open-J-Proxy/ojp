#!/usr/bin/env python3
"""Validate local image variants; requires a JDK, Docker and the built server JAR."""

import gzip
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile

from importlib.machinery import SourceFileLoader


ROOT = Path(__file__).resolve().parent.parent
sys.dont_write_bytecode = True
smoke = SourceFileLoader("smoke", str(ROOT / "scripts/test-server-image.py")).load_module()


def run(*args, check=True):
    return subprocess.run(args, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=check)


def image_run(image, *args):
    return subprocess.run(
        ["docker", "run", "--rm", "--entrypoint", args[0], image, *args[1:]],
        text=True, stdout=subprocess.PIPE, check=True,
    ).stdout


def modules(image):
    return set(image_run(image, "java", "--list-modules").splitlines())


def export_sizes(image):
    container = run("docker", "create", image).stdout.strip()
    try:
        process = subprocess.Popen(["docker", "export", container], stdout=subprocess.PIPE)
        total = 0
        with tempfile.TemporaryFile() as output:
            with gzip.GzipFile(fileobj=output, mode="wb") as compressed:
                while chunk := process.stdout.read(1024 * 1024):
                    total += len(chunk)
                    compressed.write(chunk)
            size = output.tell()
        if process.wait() != 0:
            raise RuntimeError(f"docker export failed for {image}")
        return total, size
    finally:
        run("docker", "rm", container)


def main(slim, full, jdk, artifact):
    expected = modules(jdk)
    inventories = {image: modules(image) for image in (slim, full)}
    if inventories[full] != expected:
        raise AssertionError(f"Full JDK module mismatch: missing={expected - inventories[full]}, "
                             f"extra={inventories[full] - expected}")
    if any(module.startswith("jdk.jshell@") for module in inventories[slim]):
        raise AssertionError("Slim includes jdk.jshell; choose a different test module")
    jar_hash = hashlib.sha256(Path(artifact).read_bytes()).hexdigest()
    for image in (slim, full):
        startup_log = smoke.check_image(image)
        for driver in ("org.h2.Driver", "org.postgresql.Driver", "com.mysql.cj.jdbc.Driver",
                       "org.mariadb.jdbc.Driver"):
            if f"Registered JDBC driver: {driver}" not in startup_log:
                raise AssertionError(f"{image}: {driver} was not discovered in ojp-libs")
        actual = image_run(image, "sha256sum", "/opt/ojp/ojp-server.jar").split()[0]
        if actual != jar_hash:
            raise AssertionError(f"{image}: server artifact differs from build")
        extra_jars = image_run(
            image, "find", "/opt/ojp", "-type", "f", "-name", "*.jar",
            "!", "-path", "/opt/ojp/ojp-libs/*", "!", "-path", "/opt/ojp/ojp-server.jar",
        ).strip()
        if extra_jars:
            raise AssertionError(f"{image}: unexpected JARs outside the driver directory:\n{extra_jars}")
        runtime = image_run(image, "du", "-sk", "/opt/java").split()[0]
        size = json.loads(run("docker", "image", "inspect", image).stdout)[0]["Size"]
        unpacked, compressed = export_sizes(image)
        print(f"{image}: docker inspect bytes={size}, rootfs tar bytes={unpacked}, "
              f"gzip rootfs tar bytes={compressed}, "
              f"runtime KiB={runtime}, modules={len(inventories[image])}", flush=True)
        print("\n".join(sorted(inventories[image])), flush=True)

    with tempfile.TemporaryDirectory() as tmp:
        classes = Path(tmp) / "classes"
        libs = Path(tmp) / "libs"
        classes.mkdir()
        libs.mkdir()
        sources = ROOT / "scripts/image-variant-test"
        run("javac", "--add-modules", "jdk.jshell", "-cp", artifact, "-d", str(classes),
            str(sources / "ModuleProvider.java"), str(sources / "ProviderProbe.java"))
        service = classes / "META-INF/services/org.openjproxy.datasource.ConnectionPoolProvider"
        service.parent.mkdir(parents=True)
        service.write_text("imagevarianttest.ModuleProvider\n")
        run("jar", "cf", str(libs / "provider.jar"), "-C", str(classes),
            "imagevarianttest/ModuleProvider.class", "-C", str(classes), "META-INF")
        probe = Path(tmp) / "probe.jar"
        run("jar", "cf", str(probe), "-C", str(classes), "imagevarianttest/ProviderProbe.class")
        for image in (slim, full):
            result = run("docker", "run", "--rm", "--entrypoint", "java",
                         "-v", f"{libs}:/test-libs:ro", "-v", f"{probe}:/probe.jar:ro",
                         image, "-cp", "/opt/ojp/ojp-server.jar:/probe.jar",
                         "imagevarianttest.ProviderProbe", check=False)
            if image == full:
                if result.returncode or "External module provider executed" not in result.stdout:
                    raise AssertionError(f"Full provider test failed:\n{result.stdout}")
            elif (result.returncode == 0 or "jdk/jshell/JShell" not in result.stdout
                  or "try the Full image" not in result.stdout):
                raise AssertionError(f"Slim did not report the missing module:\n{result.stdout}")
            print(f"PASS: external provider on {image}", flush=True)


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit("Usage: test-image-variants.py <slim> <full> <jdk-base-image> <server-jar>")
    main(*sys.argv[1:])
