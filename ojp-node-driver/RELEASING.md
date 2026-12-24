# Releasing the Node client

The `Release Node client` workflow builds public npm packages for
`@openjproxy/grpc-contract` and `@openjproxy/node-driver`. By default, driver and
contract versions come from their respective `package.json` files, independently of Maven.
Standalone runs can override both npm package versions without changing the source files.
The main release's **Release OJP node client to NPM** option passes through an explicitly
provided **Release version** override for both packages; if that input is blank, each
package uses its committed `package.json` version with only a trailing
`-SNAPSHOT` removed. For example, a driver at `1.2.0-SNAPSHOT` and contract
at `1.1.3` publish as `1.2.0` and `1.1.3` respectively. Other prerelease
qualifiers are preserved.

An explicit version is used only in the staged packages. Neither overrides
nor dry runs advance development versions. With a blank version, the standalone
workflow commits the next snapshots only after npm publication succeeds.
The main workflow instead waits for **all** selected releases to succeed before
committing the next versions together. Each package advances separately from
its numeric release version: `main` increments the minor for a zero patch
(`1.2.0` → `1.3.0-SNAPSHOT`) and otherwise increments the patch. `lts/*`
always increments the patch (`1.2.0` → `1.2.1-SNAPSHOT`).

The repository uses a local `file:` dependency during development. The
workflow verifies the contract hash, builds the driver, and stages release
manifests with the exact contract version instead. It packs both packages,
installs them in a clean directory, and tests the installed client with an H2
OJP server before publishing the artifacts. Do not publish directly from the
source directories. A dry run performs all these checks but never publishes.

## One-time registry setup

1. Secure the `@openjproxy` npm organization. Confirm that the `@openjproxy` package
   names are available. An administrator must have publish permission to both
   names.
2. npm configures trusted publishers from an existing package's settings. If
   either package does not exist yet, bootstrap it with a maintainer account
   using npm's interactive authentication and 2FA. Use a distinct prerelease
   such as `0.0.0-bootstrap` and the `bootstrap` dist-tag, not `latest`:

   ```bash
   cd ojp-node-driver
   npm ci && npm run build
   node scripts/prepare-release.js /tmp/ojp-node-bootstrap
   npm pkg set version=0.0.0-bootstrap --prefix /tmp/ojp-node-bootstrap/contract
   node -e "const fs=require('fs'); const p='/tmp/ojp-node-bootstrap/contract/CONTRACT_HASH.json'; const h=JSON.parse(fs.readFileSync(p)); h.version='0.0.0-bootstrap'; fs.writeFileSync(p, JSON.stringify(h, null, 2)+'\n')"
   npm pkg set version=0.0.0-bootstrap \
     'dependencies.@openjproxy/grpc-contract=0.0.0-bootstrap' --prefix /tmp/ojp-node-bootstrap/driver
   npm publish /tmp/ojp-node-bootstrap/contract --access public --tag bootstrap
   npm publish /tmp/ojp-node-bootstrap/driver --access public --tag bootstrap
   ```

   Only bootstrap missing packages; do not overwrite existing versions. Check
   that `/tmp/ojp-node-bootstrap` does not already exist. These bootstrap
   packages are public.
3. In **each** package's npm settings, add GitHub Actions trusted publishers for
   organization `Open-J-Proxy`, repository `ojp`, and workflow filenames
   `release-node.yml` (standalone) and `release.yml` (main release). Set the
   standalone publisher's environment to `release` and the main release
   publisher's environment to `release-publish`, and allow direct `npm publish`.
   npm checks the caller workflow filename for reusable workflows. Configure both entries if
   both release routes are needed; complete a publish within npm's trusted
   publisher validation period.
4. Configure the GitHub `release` environment with required reviewers and
   branch restrictions for `main` and permitted `lts/*` branches. Configure
   `release-publish` with the same branch restrictions but **no required
   reviewers**: the main release has already been approved before calling Node.
   When upgrading an existing setup, change only the `release.yml` npm trusted
   publisher's environment from `release` to `release-publish` for both packages.
   No npm publishing token is needed in GitHub; the workflow uses OIDC and runs only
   for the release owner. Review npm's
   [trusted publishing documentation](https://docs.npmjs.com/trusted-publishers/)
   and restrict token publishing after verifying the setup.
5. For automatic standalone releases, allow `RELEASE_TOKEN` (or the fallback
   `GITHUB_TOKEN`) to push the development commit to the release branch.

## Release

1. Choose an unpublished npm package version. Either update
   `ojp-node-driver/package.json`, enter the version in the standalone workflow, or
   provide the **Release version** override in the main release workflow. The override
   sets the same version on both npm packages. If the contract changed, update its
   version and hash as described in
   [`ojp-grpc-contract/README.md`](../ojp-grpc-contract/README.md), then
   commit the changes and pass CI. npm versions are immutable.
2. Run **Release Node client** from `main` or an `lts/*` branch with **Dry
   run** selected. Alternatively select **Release OJP node client to NPM** and
   **Dry run** in the main release workflow. Standalone runs require `release`
   environment approval before building, including for dry runs. Integrated
   runs reuse the main release's approval and build in `release-publish` without
   another review.
3. Once checks pass, run again without dry run. Standalone runs still require
   approval; integrated runs require only the main release approval.
   The contract is published first, followed by the
   driver after all checks pass.
   If the exact contract version already exists, its protocol files and
   recorded hash must match before it is reused. Prereleases use `next`;
   stable versions use `latest`.

If publication of the driver fails after the contract succeeds, correct the
failure and rerun. The verified contract can be reused. If a driver version
has already been published, bump its version rather than trying to overwrite it.
If npm reports `E404` while publishing the driver, check the driver's own trusted
publisher settings and direct-publish permission; success for the contract does
not confirm that the driver is authorized.
In an integrated release, the Node workflow starts after the main release, so a
Node build or publication failure may occur after Maven and Docker publication.
Correct the failure and use the standalone Node workflow to retry.

If npm succeeded but the branch moved or the push failed, do not republish.
Compare the released commit with the branch tip before reconciling versions.
From the repository root, `node ojp-node-driver/scripts/bump-release-versions.js main`
(or substitute the `lts/*` branch name) updates both manifests, the driver lockfile
and the contract hash version in place. Only run it on the original release
versions; review and commit the changes separately.
