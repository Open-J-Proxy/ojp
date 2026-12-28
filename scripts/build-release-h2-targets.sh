#!/usr/bin/env bash
set -euo pipefail

./mvnw --batch-mode -pl ojp-server -am package -DskipTests -Dgpg.skip=true --no-transfer-progress
bash ojp-server/download-drivers.sh ./ojp-server/ojp-libs

mapfile -t jars < <(find ojp-server/target -maxdepth 1 -name 'ojp-server-*.jar' \
  ! -name '*-sources.jar' ! -name '*-javadoc.jar' -print)
if [[ ${#jars[@]} -ne 1 ]]; then
  echo "::error::Expected exactly one executable server JAR, found ${#jars[@]}."
  exit 1
fi

docker build --target slim -t ojp-release-gate:standard ojp-server/
docker tag ojp-release-gate:standard ojp-release-gate:slim
docker build --target full -t ojp-release-gate:full ojp-server/
echo "server-jar=${jars[0]}" >> "$GITHUB_OUTPUT"
