"""Configure an optional authenticated Maven Central mirror, before Maven runs."""

import base64
import io
import os
from pathlib import Path
import re
import ssl
import urllib.request
import uuid
import xml.etree.ElementTree as ET


MIRROR_ID = "ojp-cache"
MIRROR_URL = "https://maven-cache.openjproxy.org/central"
PROBE_URL = MIRROR_URL + "/org/apache/maven/maven/3.9.9/maven-3.9.9.pom"
PROBE_TIMEOUT = 10
USER_REFERENCE = "${env.MAVEN_CACHE_USER}"
TOKEN_REFERENCE = "${env.MAVEN_CACHE_TOKEN}"
SETTINGS_ORDER = (
    "localRepository", "interactiveMode", "usePluginRegistry", "offline",
    "pluginGroups", "servers", "mirrors", "proxies", "profiles", "activeProfiles",
)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class SettingsTreeBuilder(ET.TreeBuilder):
    def doctype(self, name, pubid, system):
        raise ValueError("Unsupported XML declaration")


def parse_settings(original):
    parser = ET.XMLParser(target=SettingsTreeBuilder(
        insert_comments=True, insert_pis=True
    ))
    root = ET.fromstring(original, parser=parser)
    if root.tag not in (
            "settings", "{http://maven.apache.org/SETTINGS/1.0.0}settings",
            "{http://maven.apache.org/SETTINGS/1.1.0}settings",
            "{http://maven.apache.org/SETTINGS/1.2.0}settings"):
        raise ValueError("Not Maven settings")
    return root


def probe(username, token):
    """Do not follow redirects or place credentials in subprocess arguments."""
    authorization = base64.b64encode(
        (username + ":" + token).encode("utf-8")
    ).decode("ascii")
    request = urllib.request.Request(
        PROBE_URL, headers={"Authorization": "Basic " + authorization}
    )
    opener = urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        NoRedirect(),
        urllib.request.HTTPSHandler(context=ssl.create_default_context()),
    )
    try:
        with opener.open(request, timeout=PROBE_TIMEOUT) as response:
            return response.status == 200
    except Exception:
        # Exception messages and response bodies may contain credentials.
        return False


def matches_central(expression):
    entries = [entry.strip() for entry in expression.split(",")]
    if "central" in entries:
        return True
    if "!central" in entries:
        return False
    return any(entry in ("*", "external:*") for entry in entries)


def settings_content(original):
    if original is None:
        root = ET.Element("settings")
    else:
        root = parse_settings(original)
        for _, (prefix, namespace) in ET.iterparse(
                io.BytesIO(original), events=("start-ns",)):
            ET.register_namespace(prefix, namespace)
    namespace = root.tag[:-len("settings")]

    def tag(name):
        return namespace + name

    def section(name):
        existing = root.findall(tag(name))
        if len(existing) > 1:
            raise ValueError("Duplicate settings section")
        if existing:
            return existing[0]
        element = ET.Element(tag(name))
        for index, child in enumerate(root):
            if (isinstance(child.tag, str) and child.tag.startswith(namespace)
                    and child.tag[len(namespace):] in SETTINGS_ORDER
                    and SETTINGS_ORDER.index(child.tag[len(namespace):])
                    > SETTINGS_ORDER.index(name)):
                root.insert(index, element)
                return element
        root.append(element)
        return element

    def text(element, name):
        return (element.findtext(tag(name)) or "").strip()

    servers = section("servers")
    matching_servers = [
        server for server in servers.findall(tag("server"))
        if text(server, "id") == MIRROR_ID
    ]
    if len(matching_servers) > 1:
        raise ValueError("Duplicate mirror server")
    if matching_servers:
        server = matching_servers[0]
        if (text(server, "username") != USER_REFERENCE
                or text(server, "password") != TOKEN_REFERENCE
                or sorted(child.tag for child in server if isinstance(child.tag, str))
                != sorted(tag(name) for name in ("id", "username", "password"))):
            raise ValueError("Conflicting mirror server")
    else:
        server = ET.SubElement(servers, tag("server"))
        for name, value in (
                ("id", MIRROR_ID), ("username", USER_REFERENCE),
                ("password", TOKEN_REFERENCE)):
            ET.SubElement(server, tag(name)).text = value

    mirrors = section("mirrors")
    matching_mirrors = []
    for mirror in mirrors.findall(tag("mirror")):
        if text(mirror, "id") == MIRROR_ID:
            matching_mirrors.append(mirror)
            if (text(mirror, "url") != MIRROR_URL
                    or text(mirror, "mirrorOf") != "central"
                    or text(mirror, "mirrorOfLayouts") not in ("", "default", "*")
                    or any(len(mirror.findall(tag(name))) != 1
                           for name in ("id", "url", "mirrorOf"))
                    or text(mirror, "blocked").lower() == "true"):
                raise ValueError("Conflicting mirror")
        elif matches_central(text(mirror, "mirrorOf")):
            raise ValueError("Central already has a mirror")
    if len(matching_mirrors) > 1:
        raise ValueError("Duplicate mirror")
    if not matching_mirrors:
        mirror = ET.SubElement(mirrors, tag("mirror"))
        for name, value in (
                ("id", MIRROR_ID), ("url", MIRROR_URL), ("mirrorOf", "central")):
            ET.SubElement(mirror, tag(name)).text = value
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def reuse_mirror_artifacts(home):
    repository = Path(home) / ".m2" / "repository"
    count = 0
    for tracking in repository.rglob("_remote.repositories"):
        if tracking.is_symlink() or not tracking.is_file():
            continue
        content = tracking.read_bytes()
        lines = content.splitlines()
        existing = set(lines)
        additions = []
        for line in lines:
            match = re.fullmatch(rb"([^\\\s:=#!/>]+)>ojp-cache=", line)
            if not match:
                continue
            filename = os.fsdecode(match.group(1))
            artifact = tracking.parent / filename
            central = match.group(1) + b">central="
            if artifact.is_file() and not artifact.is_symlink() and central not in existing:
                additions.append(central)
                existing.add(central)
        if additions:
            with tracking.open("ab") as stream:
                if content and not content.endswith((b"\n", b"\r")):
                    stream.write(b"\n")
                stream.write(b"\n".join(additions) + b"\n")
            count += len(additions)
    print(f"PR Maven cache: registered {count} mirror artifacts for Central")


def run(environ=None, home=None):
    environ = os.environ if environ is None else environ
    settings = Path(home or Path.home()) / ".m2" / "settings.xml"

    def direct(fallback=False):
        # setup-java normally replaces settings first. Retained cache settings
        # must fail closed rather than silently defeat the direct/fallback mode.
        try:
            if settings.exists():
                root = parse_settings(settings.read_bytes())
                for element in root.iter():
                    if not isinstance(element.tag, str):
                        continue
                    if element.tag.rsplit("}", 1)[-1] != "mirror":
                        continue
                    values = {
                        child.tag.rsplit("}", 1)[-1]: (child.text or "").strip()
                        for child in element if isinstance(child.tag, str)
                    }
                    if (values.get("id") == MIRROR_ID
                            or values.get("url") == MIRROR_URL
                            or matches_central(values.get("mirrorOf", ""))):
                        raise ValueError("Cache remains configured")
        except Exception:
            print("::error::Cannot safely use direct Maven Central with existing settings.")
            raise SystemExit(1) from None
        print("Fallback to Maven Central" if fallback else "Direct Maven Central")
        if fallback:
            print("::warning::Maven cache setup unavailable; using Maven Central before the build.")

    if environ.get("GITHUB_EVENT_NAME", "") == "pull_request":
        direct()
        reuse_mirror_artifacts(home or Path.home())
        return
    if environ.get("MAVEN_MIRROR_DISABLED", "").lower() == "true":
        direct()
        return
    event = environ.get("GITHUB_EVENT_NAME", "")
    ref = environ.get("GITHUB_REF", "")
    if (event in ("pull_request", "pull_request_target")
            or event not in ("push", "workflow_dispatch")
            or not (ref == "refs/heads/main"
                    or ref.startswith("refs/heads/lts/"))):
        direct()
        return
    username = environ.get("MAVEN_MIRROR_USERNAME", "")
    token = environ.get("MAVEN_MIRROR_TOKEN", "")
    if not username or not token:
        direct()
        return
    if any(character in username + token for character in "\r\n\0") or ":" in username:
        direct()
        return
    pending = settings.with_name("settings.xml." + uuid.uuid4().hex)
    original = None
    installed = False
    try:
        if settings.is_symlink():
            raise ValueError("Settings must not be a symlink")
        original = settings.read_bytes() if settings.exists() else None
        content = settings_content(original)
        env_path = Path(environ["GITHUB_ENV"])
        if not env_path.is_file():
            raise ValueError("Missing environment file")
        if not probe(username, token):
            direct(fallback=True)
            return
        settings.parent.mkdir(parents=True, exist_ok=True)
        descriptor = os.open(pending, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(content)
        pending.replace(settings)
        installed = True
        with env_path.open("a", encoding="utf-8") as stream:
            stream.write(
                "\nMAVEN_CACHE_USER=" + username
                + "\nMAVEN_CACHE_TOKEN=" + token + "\n"
            )
    except Exception:
        if installed:
            if original is None:
                settings.unlink()
            else:
                settings.write_bytes(original)
        print("::error::Maven mirror configuration failed; existing settings were preserved.")
        raise SystemExit(1) from None
    finally:
        if pending.exists():
            pending.unlink()
    print("Private Maven Central mirror")


if __name__ == "__main__":
    run()
