#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
gradle_cmd="${GRADLE_CMD:-gradle}"
"$gradle_cmd" :litehandler:assembleRelease "$@"
"$gradle_cmd" :sample:assembleDebug :sample:assembleRelease "$@"
