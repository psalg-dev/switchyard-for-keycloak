#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Fixtures for the peer and route checks of examples/smoke-test.sh (R-SBX-29): they feed the checks canned statuses and route answers,
# and need no running example. The CI job lint and dev/ci.sh call it through ci-lint.sh.
# Usage: test-smoke-routes.sh
set -euo pipefail
cd "$(dirname "$0")/../.."

mkdir -p dev/.generated
export TMPDIR="$PWD/dev/.generated"
fx="$(mktemp -d)"
trap 'rm -rf "$fx"' EXIT
failures=0

# node ATTRIBUTES SILENT: a node report as the status shows it, with a view and a shared database entry that have names of their own
node() {
  printf '{"name":"node-%s","captureState":"RECORDING",%s,"cacheCluster":"c","view":{"id":"v","members":["node-%s"]},"sharedDatabase":[{"name":"c","members":["a","b"]},{"name":"d","members":["e"]}],"receivedAt":"2026-01-01T00:00:00Z","silent":%s}' \
    "$RANDOM" "$1" "$RANDOM" "$2"
}

# nodes CLUSTER: the cluster's node as the state files say, none when its report is absent
nodes() {
  [ "$(cat "$fx/silent_$1")" = absent ] || node "$(cat "$fx/$1")" "$(cat "$fx/silent_$1")"
}

# status_json ROUTE BLUE_NODES GREEN_NODES: the status with the chosen route and each cluster's nodes
status_json() {
  local cluster nodes target
  printf '{"schemaVersion":1,"proxyVersion":"x","mode":"BLUE","route":"%s","capture":"RECORDING","timeline":[],"targets":{' "$1"
  for cluster in BLUE GREEN; do
    [ "$cluster" = BLUE ] && nodes="$2" || nodes="$3"
    target="\"keycloakVersion\":\"26\",\"switchyardVersion\":\"x\",\"ready\":true,\"capture\":{\"reachable\":true},\"nodes\":[$nodes],\"cacheClusters\":[{\"name\":\"c\",\"members\":1}]"
    printf '"%s":{%s}' "$cluster" "$target"
    [ "$cluster" = BLUE ] && printf ','
  done
  printf '},"advice":[]}'
}

reach='"peerConfigured":true,"peerReachable":true'
unreached='"peerConfigured":true,"peerReachable":false'
unchecked='"peerConfigured":true'

# run NAME EXPECTED: runs exercise_direct_route against the state files in $fx; EXPECTED is pass or fail
# state files: blue and green (node attributes after the route), silent_blue and silent_green (true, false or absent), follow (clusters that take the route the proxy is told),
# route_code (the answer to a route request, or "lost" for none), chosen (the route the status shows) and posts (the routes requested)
run() {
  local name="$1" expected="$2" out status=0
  out="$(
    exec 2>&1
    export PUBLIC_URL=x MANAGEMENT_URL=https://proxy:9000 SWITCHYARD_SECRET=s CLIENT_ID=c CLIENT_SECRET=s TEST_USERNAME=u TEST_PASSWORD=p
    export SMOKE_TEST_FUNCTIONS_ONLY=1 TIMEOUT=2 ROUTE_TIMEOUT=2
    # shellcheck source=/dev/null # the script under test
    . examples/smoke-test.sh
    # shellcheck disable=SC2329 # the sourced functions call it
    sleep() { command sleep 1; }
    # shellcheck disable=SC2329 # the sourced functions call it
    manage() {
      local url="" body="" out_file=""
      while [ $# -gt 0 ]; do
        case "$1" in
          -o) out_file="$2"; shift ;;
          --data) body="$2"; shift ;;
          http*) url="$1" ;;
        esac
        shift
      done
      case "$url" in
        */status)
          status_json "$(cat "$fx/chosen")" "$(nodes blue)" "$(nodes green)"
          ;;
        */route)
          route="${body#*\"route\":\"}"
          route="${route%%\"*}"
          echo "$route" >> "$fx/posts"
          [ "$(cat "$fx/route_code")" != lost ] || return 28
          [ -z "$out_file" ] || echo '{"code":"X"}' > "$out_file"
          if [ "$(cat "$fx/route_code")" = 200 ]; then
            echo "$route" > "$fx/chosen"
            local cluster
            # shellcheck disable=SC2013 # the file holds cluster names, one word each
            for cluster in $(cat "$fx/follow"); do
              echo "\"route\":\"$route\",$reach" > "$fx/$cluster"
            done
          fi
          printf '%s' "$(cat "$fx/route_code")"
          ;;
      esac
    }
    exercise_direct_route
  )" || status=$?
  if { [ "$expected" = pass ] && [ "$status" = 0 ]; } || { [ "$expected" = fail ] && [ "$status" != 0 ]; }; then
    echo "ok: $name"
  else
    echo "NOT OK: $name (expected $expected, exit $status)"
    printf '%s\n' "${out//$'\n'/$'\n'    }" | sed 's/^/    /'
    failures=$((failures + 1))
  fi
  RESULT="$out"
}

# setup BLUE_ATTRIBUTES GREEN_ATTRIBUTES FOLLOW ROUTE_CODE
setup() {
  rm -f "$fx/posts"
  echo "\"route\":\"proxy\",$1" > "$fx/blue"
  echo "\"route\":\"proxy\",$2" > "$fx/green"
  echo "false" > "$fx/silent_blue"
  echo "false" > "$fx/silent_green"
  echo "$3" > "$fx/follow"
  echo "$4" > "$fx/route_code"
  echo proxy > "$fx/chosen"
}

# expect_posts NAME ROUTES: the routes that were requested, in order
expect_posts() {
  local actual
  actual=""
  [ ! -f "$fx/posts" ] || actual="$(tr '\n' ' ' < "$fx/posts")"
  if [ "$actual" = "$2" ]; then
    echo "ok: $1 requested '$2'"
  else
    echo "NOT OK: $1 requested '$actual', expected '$2'"
    failures=$((failures + 1))
  fi
}

# expect_text NAME TEXT: the last run's output mentions TEXT
expect_text() {
  if printf '%s' "$RESULT" | grep -qF -- "$2"; then
    echo "ok: $1 mentions '$2'"
  else
    echo "NOT OK: $1 does not mention '$2'"
    failures=$((failures + 1))
  fi
}

RESULT=""

setup "$reach" "$reach" "blue green" 200
run "both clusters reach each other, take direct and return to proxy" pass
expect_posts "a pass" "direct proxy "

# a cluster without any node report
setup "$reach" "$reach" "blue green" 200
echo absent > "$fx/silent_green"
run "an absent report of GREEN" fail
expect_text "an absent report" "from GREEN after"
expect_posts "an absent report" ""

# a silent node that last reported its peer reachable
setup "$reach" "$reach" "blue green" 200
echo true > "$fx/silent_green"
run "a silent node of GREEN" fail
expect_text "a silent node" "from GREEN after"
expect_posts "a silent node" ""

# an unreachable peer, and one not checked yet
setup "$reach" "$unreached" "blue green" 200
run "an unreachable peer of GREEN" fail
expect_posts "an unreachable peer" ""
setup "$unchecked" "$reach" "blue green" 200
run "an unchecked peer of BLUE" fail
expect_posts "an unchecked peer" ""

# the other cluster's report does not stand in: only BLUE reports direct, GREEN keeps proxy
setup "$reach" "$reach" "blue" 200
run "GREEN does not report direct" fail
expect_text "a wrong-cluster report" "from GREEN after"
expect_posts "a wrong-cluster report" "direct proxy "

# only GREEN reports direct
setup "$reach" "$reach" "green" 200
run "BLUE does not report direct" fail
expect_text "a wrong-cluster report" "from BLUE after"
expect_posts "a wrong-cluster report" "direct proxy "

# a refused route change leaves the proxy route in place and asks nothing more
setup "$reach" "$reach" "blue green" 409
run "the direct route is refused" fail
expect_text "a refusal" "409"
expect_posts "a refusal" "direct "

# a failed route change that may have been accepted is undone, once
setup "$reach" "$reach" "blue green" 503
run "the direct route answers 503" fail
expect_posts "a 503" "direct proxy "
setup "$reach" "$reach" "blue green" lost
run "the answer to the direct route is lost" fail
expect_posts "a lost answer" "direct proxy "

if [ "$failures" -gt 0 ]; then
  echo "$failures fixture check(s) failed" >&2
  exit 1
fi
echo "All fixtures of the smoke test's route checks pass"
