#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Checks the example alert rules and the dashboard's queries against the fixtures in dev/promtool/ with promtool, from the Prometheus image
# of the end-to-end environment, and validates the rules file and the dashboard's JSON (R-MET-28, R-MET-30 to R-MET-32).
# Usage: dev/promtool.sh
set -euo pipefail
cd "$(dirname "$0")/.."

image=$(sed -n 's|.*<prometheus.image>\(.*\)</prometheus.image>.*|\1|p' pom.xml)
engine=${CONTAINER_ENGINE:-docker}

"$engine" run --rm --user "$(id -u)" --security-opt label=disable --entrypoint promtool -v "$PWD:/work:ro" -w /work "$image" check rules examples/metrics/prometheus/switchyard-rules.yaml
"$engine" run --rm --user "$(id -u)" --security-opt label=disable --entrypoint promtool -v "$PWD:/work:ro" -w /work "$image" test rules dev/promtool/outbox.test.yaml
node -e 'JSON.parse(require("fs").readFileSync("examples/metrics/grafana/switchyard.json", "utf8"))'
