#!/usr/bin/env node
'use strict';

const fs = require('fs');
const path = require('path');

const root = path.resolve(__dirname, '../..');
const output = process.argv[2];
if (!output) throw new Error('Provide a new output directory');
const releaseVersionOverride = process.argv[3];
const driverVersion = releaseVersionOverride || JSON.parse(
  fs.readFileSync(path.join(root, 'ojp-node-driver/package.json'), 'utf8')
).version;
const semver = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-((?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*)(?:\.(?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*))*))?$/;
if (!semver.test(driverVersion)) throw new Error(`Invalid release version: ${driverVersion}`);
const target = path.resolve(output);
fs.mkdirSync(target);

function prepare(directory, destination, files, change) {
  const source = path.join(root, directory);
  const dest = path.join(target, destination);
  fs.mkdirSync(dest);
  for (const file of files) {
    fs.cpSync(path.join(source, file), path.join(dest, file), { recursive: true });
  }
  fs.copyFileSync(path.join(root, 'LICENSE'), path.join(dest, 'LICENSE'));
  const manifest = JSON.parse(fs.readFileSync(path.join(source, 'package.json'), 'utf8'));
  delete manifest.private;
  delete manifest.scripts;
  manifest.license = 'Apache-2.0';
  manifest.repository = { type: 'git', url: 'https://github.com/Open-J-Proxy/ojp.git', directory };
  manifest.publishConfig = { access: 'public' };
  change(manifest);
  fs.writeFileSync(path.join(dest, 'package.json'), `${JSON.stringify(manifest, null, 2)}\n`);
}

const contract = JSON.parse(fs.readFileSync(path.join(root, 'ojp-grpc-contract/package.json'), 'utf8'));
if (!/^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-[0-9A-Za-z.-]+)?$/.test(contract.version)) {
  throw new Error(`Invalid contract version: ${contract.version}`);
}
const contractVersion = releaseVersionOverride || contract.version;

prepare('ojp-grpc-contract', 'contract', ['proto', 'CONTRACT_HASH.json', 'README.md'], (manifest) => {
  manifest.version = contractVersion;
  const hashPath = path.join(target, 'contract/CONTRACT_HASH.json');
  const hash = JSON.parse(fs.readFileSync(hashPath, 'utf8'));
  hash.version = contractVersion;
  fs.writeFileSync(hashPath, `${JSON.stringify(hash, null, 2)}\n`);
});
prepare('ojp-node-driver', 'driver', ['dist', 'proto-includes', 'README.md', 'RELEASING.md'], (manifest) => {
  manifest.version = driverVersion;
  manifest.dependencies['@openjproxy/grpc-contract'] = contractVersion;
  manifest.files.push('RELEASING.md');
  delete manifest.devDependencies;
  delete manifest.overrides;
});
