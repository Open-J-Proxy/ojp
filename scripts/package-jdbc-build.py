#!/usr/bin/env python3
"""Package JDBC classes and the Maven inputs needed to run Surefire offline."""

import argparse
from pathlib import Path
import tarfile
import tempfile
import xml.etree.ElementTree as ET


TARGET = Path("ojp-jdbc-driver/target")


def offline_settings(source):
    settings = ET.Element("settings", xmlns="http://maven.apache.org/SETTINGS/1.2.0")
    ET.SubElement(settings, "offline").text = "true"
    if source.is_file():
        root = ET.parse(source).getroot()
        for mirror in root.findall("{*}mirrors/{*}mirror"):
            if mirror.findtext("{*}mirrorOf") == "central":
                # Maven Resolver tracks downloaded files by repository ID.
                # Carry the ID across without copying credentials or settings.
                mirror_id = mirror.findtext("{*}id")
                if mirror_id != "ojp-cache":
                    raise ValueError(f"Unexpected Maven Central mirror ID: {mirror_id}")
                entry = ET.SubElement(ET.SubElement(settings, "mirrors"), "mirror")
                ET.SubElement(entry, "id").text = mirror_id
                ET.SubElement(entry, "url").text = "file:///nonexistent-offline-maven-mirror"
                ET.SubElement(entry, "mirrorOf").text = "central"
                break
    return settings


def repository_entry(entry):
    name = Path(entry.name).name
    # Preserve dependency metadata and provenance, and omit Maven's transfer
    # failures, locks, partial files and native code-generation executables.
    if entry.isdir() or (entry.isfile() and (
        name == "_remote.repositories" or Path(name).suffix in {".jar", ".pom", ".xml"}
    )):
        return entry
    return None


def package(repository, settings, archive, sha):
    if not (repository / "org/openjproxy").is_dir():
        raise ValueError("Missing installed OJP reactor artifacts")
    for directory in (TARGET / "classes", TARGET / "test-classes"):
        if not directory.is_dir():
            raise ValueError(f"Missing compiled JDBC classes in {directory}")

    pom = ET.parse(Path("ojp-jdbc-driver/pom.xml")).getroot()
    plugin = next(plugin for plugin in pom.findall("{*}build/{*}plugins/{*}plugin")
                  if plugin.findtext("{*}artifactId") == "maven-surefire-plugin")
    version = plugin.findtext("{*}version")
    surefire = repository / "org/apache/maven/plugins/maven-surefire-plugin" / version
    for extension in ("pom", "jar"):
        if not (surefire / f"maven-surefire-plugin-{version}.{extension}").is_file():
            raise ValueError(f"Missing Surefire {version} {extension} in producer repository")

    with tempfile.TemporaryDirectory() as directory:
        metadata = Path(directory)
        ET.ElementTree(offline_settings(settings)).write(metadata / "offline-settings.xml", encoding="utf-8")
        (metadata / "commit").write_text(f"{sha}\n")
        with tarfile.open(archive, "w:gz", compresslevel=3) as bundle:
            bundle.add(repository, arcname="repository", filter=repository_entry)
            bundle.add(metadata / "offline-settings.xml", arcname="offline-settings.xml")
            bundle.add(metadata / "commit", arcname="commit")
            for directory in (TARGET / "classes", TARGET / "test-classes"):
                bundle.add(directory, arcname=directory.as_posix())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", type=Path)
    parser.add_argument("settings", type=Path)
    parser.add_argument("archive", type=Path)
    parser.add_argument("sha")
    args = parser.parse_args()
    package(args.repository, args.settings, args.archive, args.sha)
