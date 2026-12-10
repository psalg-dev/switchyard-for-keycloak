#!/usr/bin/env bash
# Runs the Compose example from the unpacked ZIP, with the proxy image built here and tagged as the published one (R-CMP-4);
# the CI job compose and dev/ci.sh call it (R-DEV-15).
# Usage: ci-compose.sh [collect FILE | down]
# Needs Docker with Compose, podman-compose, lychee and the Java of the build. The ZIP is unpacked into dev/.generated/ci/compose, which is git-ignored.
# A run starts by tearing down the containers and volumes of an earlier run of the same directory and removing it,
# so a rerun starts from an empty database. "down" does that alone, "collect" writes the example's logs into FILE.
set -euo pipefail
cd "$(dirname "$0")/../.."

work=dev/.generated/ci/compose
down() {
  local example
  for example in "$work"/dist/*/examples/compose; do
    if [ -d "$example" ]; then
      (cd "$example" && docker compose --profile '*' down -v --remove-orphans) || true
    fi
  done
}

case "${1:-}" in
  collect)
    file="$(realpath -m "${2:?Usage: $0 collect FILE}")"
    example="$(echo "$PWD/$work"/dist/*/examples/compose)"
    (cd "$example" && docker compose --profile '*' logs --no-color > "$file" 2>&1) || true
    exit 0
    ;;
  down)
    down
    rm -rf "$work"
    exit 0
    ;;
  "") ;;
  *)
    echo "Usage: $0 [collect FILE | down]" >&2
    exit 2
    ;;
esac

down
rm -rf "$work"

./mvnw -B package -DskipTests -pl switchyard-dist -am
version=$(./mvnw -B -q help:evaluate -Dexpression=project.version -DforceStdout)
docker build -q -t "quay.io/ahus1/switchyard:$version" switchyard-proxy/target/image
mkdir -p "$work/dist"
unzip -q "switchyard-dist/target/release/switchyard-$version.zip" -d "$work/dist"
example="$PWD/$work/dist/switchyard-$version/examples/compose"

# R-DOC-59: the ZIP has no wrapper and no sources, so it holds no checkout-only part
if grep -rniE 'checkout-only|^#+ developer mode' "$work/dist" --include='*.md'; then
  echo "the ZIP's READMEs hold a checkout-only part" >&2
  exit 1
fi

lychee --no-progress "$work/dist/**/*.md"

cd "$example"
docker compose --profile setup run --rm setup
# podman-compose reads neither COMPOSE_FILE from .env nor the tag !reset, so the ZIP has one file that it reads as Docker Compose does
podman-compose --profile green --profile clone --profile setup config > .generated/podman-compose.yaml
if ! grep -q "image: quay.io/ahus1/switchyard:$version" .generated/podman-compose.yaml || grep -q "switchyard-proxy/target" .generated/podman-compose.yaml; then
  echo "podman-compose does not read the published proxy image from the ZIP's compose.yaml, see $example/.generated/podman-compose.yaml" >&2
  exit 1
fi
# --build, because an image of an earlier run with the same tag would otherwise stay
docker compose up -d --build

# shellcheck source=/dev/null
. .generated/sandbox.env
ready() {
  for _ in $(seq 120); do
    if curl -sSf --cacert "$SANDBOX_CACERT" -H @<(printf 'Authorization: Bearer %s\n' "$SWITCHYARD_SECRET") \
      "$MANAGEMENT_URL/q/switchyard/status" | tr -d '\n ' | grep -q "\"$1\":{[^}]*\"ready\":true"; then
      return 0
    fi
    sleep 5
  done
  echo "$1 did not become ready" >&2
  return 1
}
ready BLUE
# one node per cluster, which records once the capture state is stored
bin/wake.sh
docker compose --profile clone run --rm clone
docker compose --profile green up -d --build kc-green
ready GREEN

../smoke-test.sh
