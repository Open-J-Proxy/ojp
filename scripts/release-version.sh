#!/usr/bin/env bash
set -euo pipefail

branch=$1
current=$2
override=$3
release=${override:-${current%-SNAPSHOT}}

if [[ ! "$release" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)(-[A-Za-z][A-Za-z0-9]*)?$ ]]; then
  echo "Invalid release version: $release" >&2
  exit 1
fi
major=${BASH_REMATCH[1]}
minor=${BASH_REMATCH[2]}
patch=${BASH_REMATCH[3]}
prerelease=false
[[ -n "${BASH_REMATCH[4]}" ]] && prerelease=true

lts=false
if [[ "$branch" =~ ^lts/([0-9]+)\.([0-9]+)$ ]]; then
  lts=true
  if [[ "$major" != "${BASH_REMATCH[1]}" || "$minor" != "${BASH_REMATCH[2]}" ]]; then
    echo "Branch $branch only allows ${BASH_REMATCH[1]}.${BASH_REMATCH[2]}.x releases" >&2
    exit 1
  fi
fi

next=$current
if [[ -z "$override" ]]; then
  if [[ "$branch" == main && $((10#$patch)) -eq 0 ]]; then
    next="${major}.$((10#$minor + 1)).0-SNAPSHOT"
  else
    next="${major}.${minor}.$((10#$patch + 1))-SNAPSHOT"
  fi
fi
printf '%s|%s|%s|%s\n' "$release" "$next" "$prerelease" "$lts"
