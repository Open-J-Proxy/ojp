'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { test } = require('node:test');

test('stages publishable packages with an exact contract dependency', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ojp-node-release-'));
  try {
    const output = path.join(tmp, 'staging');
    const script = path.join(__dirname, 'prepare-release.js');
    const result = spawnSync(process.execPath, [script, output], { encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    const contract = require(path.join(output, 'contract/package.json'));
    const driver = require(path.join(output, 'driver/package.json'));
    assert.equal(contract.name, '@openjproxy/grpc-contract');
    assert.equal(driver.name, '@openjproxy/node-driver');
    assert.equal(driver.version, require('../package.json').version);
    assert.equal(driver.dependencies['@openjproxy/grpc-contract'], contract.version);
    assert.equal(driver.private, undefined);
    assert.equal(contract.private, undefined);
    for (const file of ['contract/LICENSE', 'contract/proto/StatementService.proto',
      'driver/LICENSE', 'driver/dist/index.js', 'driver/proto-includes/google/type/date.proto']) {
      assert.ok(fs.existsSync(path.join(output, file)), file);
    }
    const duplicate = spawnSync(process.execPath, [script, output], { encoding: 'utf8' });
    assert.notEqual(duplicate.status, 0);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('stages an explicit driver version without changing the contract version', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ojp-node-release-'));
  try {
    const output = path.join(tmp, 'staging');
    const script = path.join(__dirname, 'prepare-release.js');
    const result = spawnSync(process.execPath, [script, output, '2.3.4-rc.1'], { encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    const contract = require(path.join(output, 'contract/package.json'));
    const driver = require(path.join(output, 'driver/package.json'));
    assert.equal(driver.version, '2.3.4-rc.1');
    assert.equal(contract.version, require('../../ojp-grpc-contract/package.json').version);
    assert.equal(driver.dependencies['@openjproxy/grpc-contract'], contract.version);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('rejects invalid driver versions before staging', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ojp-node-release-'));
  try {
    const script = path.join(__dirname, 'prepare-release.js');
    for (const version of ['v1.2.3', '1.2', '1.2.3-01', '1.2.3;echo injected']) {
      const output = path.join(tmp, 'staging');
      const result = spawnSync(process.execPath, [script, output, version], { encoding: 'utf8' });
      assert.notEqual(result.status, 0, version);
      assert.match(result.stderr, /Invalid driver version/);
      assert.equal(fs.existsSync(output), false);
    }
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
