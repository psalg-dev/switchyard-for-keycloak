#!/usr/bin/env bash
# Lints the workflows and the shell scripts; the CI job lint and dev/ci.sh call it (R-DEV-15).
# Usage: ci-lint.sh
# Needs shellcheck, actionlint and zizmor on the PATH; versions are pinned in .github/tools.env.
set -euo pipefail
cd "$(dirname "$0")/../.."

# actionlint skips ShellCheck silently when it is missing
shellcheck --version
actionlint
zizmor .github/
shellcheck .github/scripts/*.sh dev/*.sh examples/smoke-test.sh examples/compose/setup/setup.sh examples/compose/clone/clone.sh \
  examples/kubernetes/ci.sh switchyard-e2e/src/main/resources/ldap/start.sh

# fixtures of the smoke test's peer and route checks (R-SBX-29)
.github/scripts/test-smoke-routes.sh
