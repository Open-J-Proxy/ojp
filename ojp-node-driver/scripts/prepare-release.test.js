'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { test } = require('node:test');
const { releaseVersion, bumpReleaseVersions } = require('./bump-release-versions');

test('only automatic releases strip a trailing -SNAPSHOT', () => {
  assert.equal(releaseVersion('1.2.0-M2-SNAPSHOT', ''), '1.2.0-M2');
  assert.equal(releaseVersion('1.2.0-SNAPSHOT.1'), '1.2.0-SNAPSHOT.1');
  assert.equal(releaseVersion('1.2.0-SNAPSHOT', '2.0.0-SNAPSHOT'), '2.0.0-SNAPSHOT');
});

test('advances each package independently and keeps development metadata in sync', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'ojp-node-bump-'));
  try {
    const driver = path.join(root, 'ojp-node-driver');
    const contract = path.join(root, 'ojp-grpc-contract');
    fs.mkdirSync(driver);
    fs.mkdirSync(contract);
    const read = file => JSON.parse(fs.readFileSync(file, 'utf8'));
    const driverFile = path.join(driver, 'package.json');
    const contractFile = path.join(contract, 'package.json');
    const lockFile = path.join(driver, 'package-lock.json');
    const hashFile = path.join(contract, 'CONTRACT_HASH.json');
    fs.writeFileSync(driverFile, JSON.stringify({ version: '1.2.0-SNAPSHOT' }));
    fs.writeFileSync(contractFile, JSON.stringify({ version: '2.0.7-rc.1' }));
    fs.copyFileSync(path.join(__dirname, '../package-lock.json'), lockFile);
    fs.copyFileSync(path.join(__dirname, '../../ojp-grpc-contract/CONTRACT_HASH.json'), hashFile);
    const hash = read(hashFile);
    bumpReleaseVersions(root, 'main');
    const lock = read(lockFile);
    assert.equal(read(driverFile).version, '1.3.0-SNAPSHOT');
    assert.equal(read(contractFile).version, '2.0.8-SNAPSHOT');
    assert.equal(lock.version, read(driverFile).version);
    assert.equal(lock.packages[''].version, lock.version);
    assert.equal(lock.packages['../ojp-grpc-contract'].version, read(contractFile).version);
    assert.deepEqual(read(hashFile), { ...hash, version: read(contractFile).version });
    bumpReleaseVersions(root, 'lts/1.3');
    assert.equal(read(driverFile).version, '1.3.1-SNAPSHOT');
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('stages publishable packages with default versions and an exact contract dependency', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ojp-node-release-'));
  try {
    const output = path.join(tmp, 'staging');
    const script = path.join(__dirname, 'prepare-release.js');
    for (const [destination, args] of [[output, []], [path.join(tmp, 'blank'), ['']]]) {
      const result = spawnSync(process.execPath, [script, destination, ...args], { encoding: 'utf8' });
      assert.equal(result.status, 0, result.stderr);
      const contract = require(path.join(destination, 'contract/package.json'));
      const driver = require(path.join(destination, 'driver/package.json'));
      assert.equal(contract.name, '@openjproxy/grpc-contract');
      assert.equal(driver.name, '@openjproxy/node-driver');
      assert.equal(driver.version, require('../package.json').version.replace(/-SNAPSHOT$/, ''));
      assert.equal(contract.version, require('../../ojp-grpc-contract/package.json').version.replace(/-SNAPSHOT$/, ''));
      assert.equal(require(path.join(destination, 'contract/CONTRACT_HASH.json')).version, contract.version);
      assert.equal(driver.dependencies['@openjproxy/grpc-contract'], contract.version);
      assert.equal(driver.private, undefined);
      assert.equal(contract.private, undefined);
      for (const file of ['contract/LICENSE', 'contract/proto/StatementService.proto',
        'driver/LICENSE', 'driver/dist/index.js', 'driver/proto-includes/google/type/date.proto']) {
        assert.ok(fs.existsSync(path.join(destination, file)), file);
      }
    }
    const duplicate = spawnSync(process.execPath, [script, output], { encoding: 'utf8' });
    assert.notEqual(duplicate.status, 0);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('stages an explicit release version for both packages and contract hash', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ojp-node-release-'));
  try {
    const output = path.join(tmp, 'staging');
    const script = path.join(__dirname, 'prepare-release.js');
    const sourceHashPath = path.join(__dirname, '../../ojp-grpc-contract/CONTRACT_HASH.json');
    const sourceHash = fs.readFileSync(sourceHashPath, 'utf8');
    const result = spawnSync(process.execPath, [script, output, '1.2.0-M2'], { encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    const contract = require(path.join(output, 'contract/package.json'));
    const driver = require(path.join(output, 'driver/package.json'));
    assert.equal(driver.version, '1.2.0-M2');
    assert.equal(contract.version, '1.2.0-M2');
    assert.equal(driver.dependencies['@openjproxy/grpc-contract'], contract.version);
    const stagedHash = JSON.parse(fs.readFileSync(path.join(output, 'contract/CONTRACT_HASH.json'), 'utf8'));
    assert.equal(stagedHash.version, contract.version);
    assert.equal(stagedHash.sha256, JSON.parse(sourceHash).sha256);
    assert.equal(fs.readFileSync(sourceHashPath, 'utf8'), sourceHash);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('rejects invalid release versions before staging', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ojp-node-release-'));
  try {
    const script = path.join(__dirname, 'prepare-release.js');
    for (const version of ['v1.2.3', '1.2', '1.2.3-01', '1.2.3;echo injected']) {
      const output = path.join(tmp, 'staging');
      const result = spawnSync(process.execPath, [script, output, version], { encoding: 'utf8' });
      assert.notEqual(result.status, 0, version);
      assert.match(result.stderr, /Invalid release version/);
      assert.equal(fs.existsSync(output), false);
    }
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
