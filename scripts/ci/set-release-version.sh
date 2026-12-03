#!/usr/bin/env bash
# Materialize a validated tag version in the current CI checkout.
set -euo pipefail

if [[ $# != 2 || ! $1 =~ ^[a-z][a-z0-9-]*$ || ! $2 =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]; then
  echo "Usage: $0 <module> <major.minor.patch>" >&2
  exit 2
fi

./mvnw -B -ntp -N -f "modules/$1/pom.xml" \
  org.codehaus.mojo:versions-maven-plugin:2.25.3:set -DnewVersion="$2" \
  -DprocessFromLocalAggregationRoot=false -DgenerateBackupPoms=false \
  -DupdateBuildOutputTimestampPolicy=never

exec python3 scripts/ci/check_release_pom.py "$1" "$2"
