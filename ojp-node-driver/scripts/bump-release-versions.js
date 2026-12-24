#!/usr/bin/env node
'use strict';

const fs = require('node:fs');
const path = require('node:path');

const semver = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-((?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*)(?:\.(?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*))*))?$/;

function releaseVersion(committed, override) {
  const version = override || committed.replace(/-SNAPSHOT$/, '');
  if (!semver.test(version)) throw new Error(`Invalid release version: ${version}`);
  return version;
}

function nextVersion(committed, branch) {
  const [major, minor, patch] = releaseVersion(committed).split('-')[0].split('.').map(BigInt);
  return branch === 'main' && patch === 0n
    ? `${major}.${minor + 1n}.0-SNAPSHOT`
    : `${major}.${minor}.${patch + 1n}-SNAPSHOT`;
}

function bumpReleaseVersions(root, branch) {
  if (branch !== 'main' && !branch?.startsWith('lts/')) {
    throw new Error('Expected main or an lts/* branch');
  }
  const files = ['ojp-node-driver/package.json', 'ojp-grpc-contract/package.json',
    'ojp-node-driver/package-lock.json', 'ojp-grpc-contract/CONTRACT_HASH.json'];
  const manifests = files.map(file => JSON.parse(fs.readFileSync(path.join(root, file), 'utf8')));
  const [driver, contract, lock, hash] = manifests;
  driver.version = nextVersion(driver.version, branch);
  contract.version = nextVersion(contract.version, branch);
  lock.version = driver.version;
  lock.packages[''].version = driver.version;
  lock.packages['../ojp-grpc-contract'].version = contract.version;
  hash.version = contract.version;
  files.forEach((file, i) => {
    fs.writeFileSync(path.join(root, file), `${JSON.stringify(manifests[i], null, 2)}\n`);
  });
}

if (require.main === module) {
  bumpReleaseVersions(path.resolve(__dirname, '../..'), process.argv[2]);
}

module.exports = { releaseVersion, bumpReleaseVersions };
