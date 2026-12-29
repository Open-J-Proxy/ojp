# Building and distributing the OJP Python client

**Recommendation:** Publish `ojp-client-python-dbapi` on PyPI as one
platform-independent wheel and a source archive. Users can then run
`python -m pip install ojp-client-python-dbapi` and `import ojp`.
GitHub Releases can link to PyPI rather than hosting a second copy.

## What works today

The [DB-API client](../../ojp-client-python-dbapi/README.rst) requires Python
3.10+ and talks directly to OJP over gRPC. The client machine does not need
Java or ODBC. It still needs a reachable OJP server with the database's
JDBC driver installed.

The [package config](../../ojp-client-python-dbapi/pyproject.toml) already
builds a `py3-none-any` wheel with the generated gRPC bindings and `py.typed`.
The wheel installed and imported on Linux with Python 3.12. The
[release workflows](../../ojp-client-python-dbapi/RELEASING.md) can publish
it explicitly after approval. OJP needs only one wheel, but `grpcio` uses native wheels, so
check that the pinned version installs on every platform and Python version
we plan to support.

## Build and check

From a clean checkout, in a Python virtual environment:

```bash
cd ojp-client-python-dbapi
python -m pip install build twine
python -m build
python -m twine check --strict dist/*
```

The README uses reStructuredText and the distribution includes the
[Apache 2.0 license text](../../LICENSE).

## Release plan

1. Supply a release version in the standalone workflow, or use the planned
   OJP version in the combined workflow. The build applies its PEP 440
   equivalent automatically. Follow the
   [release guide](../../ojp-client-python-dbapi/RELEASING.md) to release
   from protected `main`.
2. The release build checks generated bindings, builds once, checks both
   files, and installs and unit-tests each on Linux outside the checkout.
   Additional platform and real-server integration coverage remains valuable.
3. Use a separate TestPyPI release first. To try the TestPyPI wheel,
   install its dependencies from regular PyPI, then install the wheel with
   `--no-deps` using TestPyPI as the only index.
4. Publish to PyPI from an approval-protected GitHub Actions
   environment. Use [Trusted Publishing][publishing] (short-lived credentials,
   no stored API token). Configure it separately on each index, using a pending
   publisher for a new project. If a release needs a fix, publish a new version.

[publishing]: https://packaging.python.org/guides/publishing-package-distribution-releases-using-github-actions-ci-cd-workflows/
