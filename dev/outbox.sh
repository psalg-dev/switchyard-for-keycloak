#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Lists, requeues or removes the outbox entries of BLUE or GREEN in the sandbox's realm through Keycloak's admin API (R-SBX-28, R-APL-33),
# printing the requests it sends; requeue and remove take entry IDs, or without IDs every dead letter.
# OUTBOX_REALM names another realm than the sandbox's REALM.
set -euo pipefail
usage() {
  echo "Usage: $0 BLUE|GREEN list|requeue|remove [id...]" >&2
  exit 2
}
[ $# -ge 2 ] || usage
cluster="$1" command="$2"
shift 2
case "$cluster" in BLUE | GREEN) ;; *) usage ;; esac
case "$command" in
  list) [ $# -eq 0 ] || usage ;;
  requeue | remove) ;;
  *) usage ;;
esac
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
admin_url_var="${cluster}_ADMIN_URL"
admin_url="${!admin_url_var:-}"
if [ -z "$admin_url" ]; then
  echo "The environment file names no $admin_url_var; this script needs the sandbox's admin consoles." >&2
  exit 1
fi
base="${admin_url%/}"
base="${base%/admin}"
realm="${OUTBOX_REALM:-$REALM}"
cacert=()
shown_cacert=""
if [ -n "${SANDBOX_CACERT:-}" ]; then
  cacert=(--cacert "$SANDBOX_CACERT")
  # shellcheck disable=SC2016 # shown, not expanded
  shown_cacert=' --cacert "$SANDBOX_CACERT"'
fi

# shellcheck disable=SC2016 # the password is shown, not expanded
printf '%s\n' "TOKEN=\$(curl -sS --fail-with-body$shown_cacert -d grant_type=password -d client_id=admin-cli -d username=$ADMIN_USERNAME --data-urlencode \"password=\$ADMIN_PASSWORD\" \"$base/realms/master/protocol/openid-connect/token\" | sed -E 's/.*\"access_token\":\"([^\"]+)\".*/\\1/')" >&2
# the process substitution keeps the password out of the process list
token_response="$(curl -sS --fail-with-body "${cacert[@]}" -d grant_type=password -d client_id=admin-cli -d "username=$ADMIN_USERNAME" \
  --data-urlencode "password@"<(printf '%s' "$ADMIN_PASSWORD") "$base/realms/master/protocol/openid-connect/token")"
TOKEN="$(printf '%s' "$token_response" | sed -E 's/.*"access_token":"([^"]+)".*/\1/')"

url="$base/admin/realms/$realm/switchyard/outbox"
query=""
if [ "$command" != list ]; then
  if [ $# -eq 0 ]; then
    query="?all=true"
  else
    for id in "$@"; do
      query+="${query:+&}id=$id"
    done
    query="?$query"
  fi
fi
case "$command" in
  list) method=GET ;;
  requeue) method=POST url+="/requeue" ;;
  remove) method=DELETE ;;
esac
line="curl -sS --fail-with-body$shown_cacert"
[ "$method" = GET ] || line+=" -X $method"
# shellcheck disable=SC2016 # the token is shown, not expanded
line+=' -H "Authorization: Bearer $TOKEN"'
echo "$line \"$url$query\"" >&2
status=0
args=(curl -sS --fail-with-body "${cacert[@]}")
[ "$method" = GET ] || args+=(-X "$method")
"${args[@]}" -H @<(printf 'Authorization: Bearer %s\n' "$TOKEN") "$url$query" || status=$?
echo
exit "$status"
