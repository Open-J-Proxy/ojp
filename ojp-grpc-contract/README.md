# @openjproxy/grpc-contract

Versioned source of truth for the **OJP gRPC/Protobuf contract** (`.proto` files) used by
Java and non-Java clients, including [`@openjproxy/node-driver`](../ojp-node-driver).

> Status: **MVP under development**. API subject to change until stable v1.0.0 of the
> OJP Node.js ecosystem as a whole.

## Why this package exists

The proto definitions live here once. The Java `ojp-grpc-commons` module generates its
stubs from this directory, while other clients generate or load bindings from the same
files. This avoids copying protocol definitions into language-specific client sources.

The package is versioned with SemVer and pinned by a content hash
(`CONTRACT_HASH.json`). A wire-contract change requires a deliberate version bump, and
the Bash verification script detects edits that have not been recorded. Hash maintenance
does not require npm or any installed package.

## What's included

| File | Description |
|---|---|
| `proto/StatementService.proto` | The statement service contract used by `ojp-server` and all OJP clients. |
| `proto/echo.proto` | The echo/health-check service contract used by OJP clients. |
| `proto/containers.proto` | Shared transport container messages used by OJP clients. |
| `CONTRACT_HASH.json` | `{ version, sha256 }` — the recorded hash of `proto/*.proto` for the current package version. |

## Versioning policy

This package follows SemVer, applied to **wire-contract compatibility**, not just source
code changes:

- **MAJOR** — a breaking change (removed/renamed RPC or message field, changed field type
  or number).
- **MINOR** — an additive, backward-compatible change (new RPC, new optional field).
- **PATCH** — no semantic change to the wire contract (e.g. comments, formatting).

`scripts/verify-hash.sh` fails if `proto/*.proto` no longer matches the hash recorded for
the current `package.json` version — this makes an un-bumped contract change impossible to
merge unnoticed.

## Usage (consumers)

```json
{
  "dependencies": {
    "@openjproxy/grpc-contract": "1.0.0"
  }
}
```

```ts
import * as path from 'path';

const protoPath = require.resolve('@openjproxy/grpc-contract/proto/StatementService.proto');
```

Consumers in this workspace use a `file:` reference
(`"@openjproxy/grpc-contract": "file:../ojp-grpc-contract"`). This resolves to the local
checkout, not a version pin. The Node release workflow stages a manifest with the
exact contract version for npm consumers; see
[`ojp-node-driver/RELEASING.md`](../ojp-node-driver/RELEASING.md).

## Maintainer workflow — updating the contract

Edit the proto files in `proto/` directly. After reviewing a contract change, manually
update the `version` in `package.json` according to the compatibility policy, then record
the new hash and verify it:

```bash
git diff proto/          # review exactly what changed
bash scripts/record-hash.sh
bash scripts/verify-hash.sh
```

Then run `mvn clean install -pl ojp-grpc-commons` to regenerate the Java stubs, regenerate
affected non-Java bindings, and test the clients before publishing/tagging a release.

## Scripts

Run `bash scripts/verify-hash.sh` to check for drift. After bumping the package version and
reviewing a contract change, run `bash scripts/record-hash.sh` to update the recorded hash.

### Windows

Install [Git for Windows](https://git-scm.com/download/win), which includes Git Bash, and
open Git Bash in the contract package directory. Git Bash provides Bash and `sha256sum`;
run `bash scripts/verify-hash.sh` or `bash scripts/record-hash.sh` directly. No npm
installation is needed for either script.
