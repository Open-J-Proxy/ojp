#!/usr/bin/env python3
"""Download a Maven Central artifact through the configured CI mirror."""

import base64
import hashlib
import os
from pathlib import Path
import re
import sys
import tempfile
import time
import urllib.error
import urllib.request


CENTRAL = "https://repo.maven.apache.org/maven2"
MIRROR = "https://maven-cache.openjproxy.org/central"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def download(path, destination, environ=os.environ):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+", path):
        raise ValueError("Invalid Maven artifact path")
    if any(part in (".", "..") for part in path.split("/")):
        raise ValueError("Invalid Maven artifact path")

    mirror = environ.get("MAVEN_CACHE_ACTIVE") == "true"
    headers = {}
    if mirror:
        username = environ.get("MAVEN_CACHE_USER", "")
        token = environ.get("MAVEN_CACHE_TOKEN", "")
        if not username or not token or ":" in username or any(
                c in username + token for c in "\r\n\0"):
            raise ValueError("Maven mirror credentials are unavailable")
        credential = base64.b64encode((username + ":" + token).encode()).decode()
        headers["Authorization"] = "Basic " + credential
    base = MIRROR if mirror else CENTRAL
    opener = urllib.request.build_opener(NoRedirect())

    def get(suffix):
        request = urllib.request.Request(base + "/" + path + suffix, headers=headers)
        for attempt in range(3):
            try:
                with opener.open(request, timeout=60) as response:
                    return response.read()
            except urllib.error.HTTPError as error:
                if error.code not in (429, 500, 502, 503, 504) or attempt == 2:
                    raise
            except urllib.error.URLError:
                if attempt == 2:
                    raise
            time.sleep(2 ** attempt)

    checksum = get(".sha1").decode("ascii").strip().split()[0].lower()
    if not re.fullmatch(r"[0-9a-f]{40}", checksum):
        raise ValueError("Invalid artifact checksum")
    destination = Path(destination)
    if destination.is_file() and hashlib.sha1(destination.read_bytes()).hexdigest() == checksum:
        return
    content = get("")
    if hashlib.sha1(content).hexdigest() != checksum:
        raise ValueError("Artifact checksum mismatch")

    destination.parent.mkdir(parents=True, exist_ok=True)
    pending = None
    try:
        with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as file:
            pending = Path(file.name)
            file.write(content)
        mask = os.umask(0)
        os.umask(mask)
        pending.chmod(0o666 & ~mask)
        pending.replace(destination)
    finally:
        if pending is not None:
            pending.unlink(missing_ok=True)


def main():
    if len(sys.argv) != 3:
        print("Usage: download-maven-artifact.py <repository-path> <destination>", file=sys.stderr)
        return 2
    try:
        download(sys.argv[1], sys.argv[2])
    except Exception:
        # Do not print server responses or exception text, which may contain secrets.
        print("Maven artifact download or checksum verification failed.", file=sys.stderr)
        return 1
    print("Downloaded and verified " + sys.argv[2])
    return 0


if __name__ == "__main__":
    sys.exit(main())
