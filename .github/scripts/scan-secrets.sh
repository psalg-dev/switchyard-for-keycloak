#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Fails when Trivy's secret scanner finds a secret in what a release or a nightly publishes, before anything is published.
# files <directory>: the files in the directory, with the ZIPs and JARs unpacked, as they hold the shipped files.
# image <context>: the proxy image built for amd64 from the context and loaded locally, as build-image.sh builds and pushes in one step.
# Usage: scan-secrets.sh files <directory> | image <context>
set -euo pipefail
cd "$(dirname "$0")/../.."

mode=${1:?files or image}
target=${2:?directory or image context}
scan=(trivy --quiet)
common=(--scanners secret --offline-scan --exit-code 1 --skip-version-check --disable-telemetry)

case "$mode" in
  files)
    work=$(mktemp -d dev/.generated/scan.XXXXXX 2>/dev/null || { mkdir -p dev/.generated && mktemp -d dev/.generated/scan.XXXXXX; })
    trap 'rm -rf "$work"' EXIT
    cp -r "$target"/. "$work/"
    while IFS= read -r -d '' archive; do
      unzip -q -o "$archive" -d "$archive.unpacked"
    done < <(find "$work" -type f \( -name '*.zip' -o -name '*.jar' \) -print0)
    "${scan[@]}" fs "${common[@]}" "$work"
    ;;
  image)
    tag=switchyard-scan:local
    mkdir -p "$target/data" "$target/spill" # an artifact drops the empty directories
    docker build --quiet --tag "$tag" "$target" > /dev/null
    "${scan[@]}" image "${common[@]}" "$tag"
    ;;
  *)
    echo "Usage: scan-secrets.sh files <directory> | image <context>" >&2
    exit 2
    ;;
esac
echo "No secrets found in the $mode scan of $target"
