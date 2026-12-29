#!/usr/bin/env bash
set -euo pipefail

contract=$1
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/local" "$work/registry"
tar -xzf "$contract" -C "$work/local"
version=$(node -p "require(process.argv[1]).version" "$work/local/package/package.json")
status=$(curl --silent --show-error --output /dev/null --write-out '%{http_code}' \
    "https://registry.npmjs.org/@openjproxy%2fgrpc-contract/$version")
if [[ "$status" == 200 ]]; then
    npm pack "@openjproxy/grpc-contract@$version" --ignore-scripts --pack-destination "$work/registry"
    remote=$(find "$work/registry" -maxdepth 1 -name '*.tgz' -print)
    test -f "$remote"
    tar -xzf "$remote" -C "$work/registry"
    diff -r "$work/local/package/proto" "$work/registry/package/proto"
    diff "$work/local/package/CONTRACT_HASH.json" "$work/registry/package/CONTRACT_HASH.json"
    echo "Contract $version already exists with identical protocol files."
    echo "exists=true" >> "$GITHUB_OUTPUT"
elif [[ "$status" == 404 ]]; then
    echo "Contract $version does not yet exist."
    echo "exists=false" >> "$GITHUB_OUTPUT"
else
    echo "::error::npm registry returned HTTP $status for the contract." >&2
    exit 1
fi
