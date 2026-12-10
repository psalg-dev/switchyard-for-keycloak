#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Chooses the route of replication through the proxy of the running sandbox (R-SBX-28, R-PRX-110), printing the request it sends.
# direct is accepted only when both clusters are ready and every node reaches the other cluster; the proxy answers 409 with the nodes that do not.
set -euo pipefail
if [ $# -ne 1 ] || { [ "$1" != direct ] && [ "$1" != proxy ]; }; then
  echo "Usage: $0 direct|proxy" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
request POST "$MANAGEMENT_URL/q/switchyard/route" "{\"route\":\"$1\"}" || status=$?
echo
exit "$status"
