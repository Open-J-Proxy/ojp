#!/usr/bin/env node
'use strict';

const fs = require('fs');
const path = require('path');
const { releaseVersion } = require('./bump-release-versions');

const root = path.resolve(__dirname, '../..');
const output = process.argv[2];
if (!output) throw new Error('Provide a new output directory');
const releaseVersionOverride = process.argv[3];
const driverVersion = releaseVersion(require('../package.json').version, releaseVersionOverride);
const contractVersion = releaseVersion(require('../../ojp-grpc-contract/package.json').version, releaseVersionOverride);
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
