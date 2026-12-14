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
[existing release workflow](../../.github/workflows/release.yml) does not
publish it. OJP needs only one wheel, but `grpcio` uses native wheels, so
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

**Before publishing:** Fix the Markdown-style table in `README.rst`.
It makes the metadata check fail for both files. Also include the repository's
[Apache 2.0 license text](../../LICENSE) in both files; the current build
declares the license in metadata but does not include the text.

## Release plan

1. Keep the Python version in `pyproject.toml`, separate from Maven. Release
   from a matching protected tag, for example `python-v0.1.0`.
2. In GitHub Actions, check the generated bindings with
   `ojp-generate-proto --check` using the `dev` extra. Build once, check both
   files, and install the wheel in clean environments on supported Linux,
   macOS, and Windows targets. Run a query through a real OJP server with H2
   using the installed wheel.
3. Upload the checked files to TestPyPI first. To try the TestPyPI wheel,
   install its dependencies from regular PyPI, then install the wheel with
   `--no-deps` using TestPyPI as the only index.
4. Publish the same files to PyPI from an approval-protected GitHub Actions
   environment. Use [Trusted Publishing][publishing] (short-lived credentials,
   no stored API token). Configure it separately on each index, using a pending
   publisher for a new project. If a release needs a fix, publish a new version.

[publishing]: https://packaging.python.org/guides/publishing-package-distribution-releases-using-github-actions-ci-cd-workflows/
