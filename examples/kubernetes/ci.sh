#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Deploys the Kubernetes example on a minikube cluster with the images of the
# current build, runs the smoke test as a Job (R-K8S-2), and replaces the sleeping proxy with a rolling update while requests
# keep coming (R-K8S-3); the CI job and a developer run the same script.
# Usage: ci.sh [collect DIRECTORY]
# Builds the modules it needs. Needs the Java of the build, Docker or Podman, kubectl, python3 and minikube on the PATH.
# It starts the minikube profile named by MINIKUBE_PROFILE (default switchyard) unless it runs, so a developer's cluster is reused,
# and runs kubectl in that profile's context only, whatever the current context, which it leaves as it is.
# "collect" writes the cluster's logs and events.
# It deletes the namespace of an earlier run first, so each run starts from new images and an empty database.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
ns=switchyard
host="proxy.$ns.svc.cluster.local"
generated="$here/.generated"
profile="${MINIKUBE_PROFILE:-switchyard}"
kubectl() { command kubectl --context "$profile" "$@"; }
kc() { kubectl -n "$ns" "$@"; }

if [ "${1:-}" = collect ]; then
  dir="${2:?Usage: $0 collect DIRECTORY}"
  mkdir -p "$dir"
  kc get all,keycloaks,keycloakrealmimports,pvc -o wide > "$dir/resources.txt" 2>&1 || true
  kc get events --sort-by=.lastTimestamp > "$dir/events.txt" 2>&1 || true
  kc describe pods > "$dir/describe-pods.txt" 2>&1 || true
  for pod in $(kc get pods -o name 2>/dev/null); do
    kc logs --all-containers --prefix "$pod" > "$dir/${pod#pod/}.log" 2>&1 || true
  done
  exit 0
fi

# the images' names and versions come from the manifests, so there is one place to change them
image_of() { sed -n 's/^  image: //p' "$here/keycloak-$1.yaml"; }
proxy_tag="$(sed -n 's/^ *newTag: //p' "$here/kustomization.yaml")"
proxy_image="quay.io/ahus1/switchyard:$proxy_tag"

if ! minikube -p "$profile" status >/dev/null 2>&1; then
  echo "Starting minikube …"
  minikube -p "$profile" start --driver=docker --memory=no-limit --cpus=no-limit --wait=all --keep-context
fi

echo "Building the modules …"
(cd "$repo" && ./mvnw -B package -DskipTests -pl switchyard-spi,switchyard-proxy -am)

echo "Deleting the namespace $ns of an earlier run …"
kubectl delete namespace "$ns" --ignore-not-found --wait=true

echo "Building the images …"
docker build -q -t "$proxy_image" "$repo/switchyard-proxy/target/image"
for cluster in blue green; do
  image="$(image_of "$cluster")"
  docker build -q -f "$repo/examples/compose/keycloak/Dockerfile" -t "$image" \
    --build-arg "KEYCLOAK_VERSION=${image##*:}" --build-arg "CLUSTER=$cluster" --build-arg "SWITCHYARD_VERSION=$proxy_tag" "$repo"
done
docker build -q -t switchyard-example/setup:latest "$repo/examples/compose/setup"
# minikube keeps an image of the same tag that a pod of an earlier run still uses, so remove it first and check that it is gone;
# the IDs of Docker and minikube are not compared, because Docker's containerd image store names an image by its manifest
loaded() { minikube -p "$profile" image ls --format json | IMAGE="$1" python3 -c 'import json, os, sys
name = os.environ["IMAGE"]
sys.exit(0 if any(name in i["repoTags"] or "docker.io/" + name in i["repoTags"] for i in json.load(sys.stdin)) else 1)'; }
for image in "$proxy_image" "$(image_of blue)" "$(image_of green)"; do
  minikube -p "$profile" image rm "$image" >/dev/null 2>&1 || true
  if loaded "$image"; then
    echo "minikube still holds an earlier $image; delete the namespace $ns, which uses it, and run again" >&2
    exit 1
  fi
  minikube -p "$profile" image load "$image"
  if ! loaded "$image"; then
    echo "minikube did not load $image" >&2
    exit 1
  fi
done

echo "Creating the certificates and the secrets for $host …"
mkdir -p "$generated"
docker run --rm -e "SWITCHYARD_HOST=$host" -v "$generated:/generated:Z" switchyard-example/setup:latest
value() { grep -h "^$1=" "$generated"/*.env | head -n 1 | cut -d= -f2-; }
apply() { kubectl apply -f -; }
kubectl create namespace "$ns" --dry-run=client -o yaml | apply
kc create secret generic postgres --from-literal=username=keycloak --from-literal=password="$(value KC_DB_PASSWORD)" --dry-run=client -o yaml | apply
kc create secret generic switchyard-keycloak --from-literal=secret="$(value SWITCHYARD_SECRET)" \
  --from-literal=encryption-key="$(value KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY)" \
  --from-literal=client-secret="$(value CLIENT_SECRET)" --dry-run=client -o yaml | apply
kc create secret generic switchyard-proxy --from-literal=secret="$(value SWITCHYARD_SECRET)" --dry-run=client -o yaml | apply
kc create secret generic ca --from-file=ca.pem="$generated/certs/ca.pem" --dry-run=client -o yaml | apply
kc create secret generic proxy-tls --from-file="$generated/certs/proxy.pem" --from-file="$generated/certs/proxy-key.pem" \
  --from-file="$generated/certs/truststore.p12" --dry-run=client -o yaml | apply
for cluster in blue green; do
  kc create secret tls "kc-$cluster-tls" --cert="$generated/certs/kc-$cluster.pem" --key="$generated/certs/kc-$cluster-key.pem" --dry-run=client -o yaml | apply
done

echo "Applying the manifests …"
kubectl apply --server-side -k "$here/operator"
kubectl wait --for=condition=Established crd/keycloaks.k8s.keycloak.org crd/keycloakrealmimports.k8s.keycloak.org crd/keycloakoidcclients.k8s.keycloak.org crd/keycloaksamlclients.k8s.keycloak.org --timeout=60s
kubectl apply -k "$here"
kc wait --for=condition=Available deployment/keycloak-operator --timeout=300s
kc wait --for=condition=Available deployment/proxy --timeout=300s
kc rollout status statefulset/postgres --timeout=300s

# the management port stays inside the cluster, so the script reaches it through a port forward; the certificate names localhost
forward=
start_forward() {
  if [ -n "$forward" ]; then
    kill "$forward" 2>/dev/null || true
    # the old forward holds the port until it exits
    wait "$forward" 2>/dev/null || true
  fi
  # kubectl itself, not a function, so that $! is the process that holds the port
  command kubectl --context "$profile" -n "$ns" port-forward service/proxy 9000:9000 > /dev/null &
  forward=$!
  sleep 2
}
start_forward
trap 'kill $forward 2>/dev/null || true' EXIT
secret="$(value SWITCHYARD_SECRET)"
manage() {
  curl -sS --max-time 20 --cacert "$generated/certs/ca.pem" -H @<(printf 'Authorization: Bearer %s\n' "$secret") "$@"
}
ready() {
  for _ in $(seq 240); do
    if manage "https://localhost:9000/q/switchyard/status" 2>/dev/null | tr -d '\n ' | grep -q "\"$1\":{[^}]*\"ready\":true"; then
      return 0
    fi
    sleep 5
  done
  echo "$1 did not become ready" >&2
  return 1
}

kc wait --for=condition=Ready keycloak/kc-blue --timeout=600s
kc wait --for=condition=Done keycloakrealmimport/demo --timeout=300s
ready BLUE

# one node per cluster, which records once the capture state is stored
echo "Waking Switchyard …"
manage --fail-with-body -X POST -H 'Content-Type: application/json' -d '{"state":"RECORDING"}' https://localhost:9000/q/switchyard/capture
echo

echo "Cloning the database and starting GREEN …"
kc delete job clone --ignore-not-found
kc apply -f "$here/clone-job.yaml"
kc wait --for=condition=Complete job/clone --timeout=300s
kc apply -f "$here/keycloak-green.yaml"
kc wait --for=condition=Ready keycloak/kc-green --timeout=600s
ready GREEN

echo "Running the smoke test …"
kc delete job smoke-test --ignore-not-found
kc create configmap smoke-test --from-file="$repo/examples/smoke-test.sh" --dry-run=client -o yaml | apply
kc apply -f "$here/smoke-test-job.yaml"
for _ in $(seq 240); do
  if [ -n "$(kc get job smoke-test -o jsonpath='{.status.succeeded}')" ] || [ -n "$(kc get job smoke-test -o jsonpath='{.status.failed}')" ]; then
    break
  fi
  sleep 5
done
kc logs job/smoke-test
[ "$(kc get job smoke-test -o jsonpath='{.status.succeeded}')" = 1 ]

# two proxies run during a rolling update, so it is safe only while Switchyard sleeps (D-130)
echo "Putting Switchyard to sleep and replacing the proxy with a rolling update …"
manage -X POST -H 'Content-Type: application/json' -d '{"state":"SLEEPING"}' https://localhost:9000/q/switchyard/capture
echo
kc delete job rollout-requests --ignore-not-found
kc apply -f - <<'YAML'
apiVersion: batch/v1
kind: Job
metadata:
  name: rollout-requests
spec:
  backoffLimit: 0
  activeDeadlineSeconds: 300
  template:
    spec:
      restartPolicy: Never
      containers:
        - name: requests
          image: registry.access.redhat.com/ubi9/ubi-minimal
          imagePullPolicy: IfNotPresent
          # a request every 200 ms for 90 seconds, each on a new connection; any failure fails the Job
          command:
            - /bin/bash
            - -c
            - |
              set -u
              failed=0
              for _ in $(seq 450); do
                status=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 10 --cacert /ca/ca.pem \
                  https://proxy.switchyard.svc.cluster.local:8443/realms/demo/.well-known/openid-configuration) || status=error
                if [ "$status" != 200 ]; then
                  echo "request failed: $status"
                  failed=$((failed + 1))
                fi
                sleep 0.2
              done
              echo "$failed failed requests"
              [ "$failed" = 0 ]
          volumeMounts:
            - name: ca
              mountPath: /ca
      volumes:
        - name: ca
          secret:
            secretName: ca
YAML
# the Job creates its pod a moment after the apply, and a wait on a selector without a match fails at once
for _ in $(seq 60); do
  [ -n "$(kc get pod -l job-name=rollout-requests -o name)" ] && break
  sleep 1
done
kc wait --for=condition=Ready pod -l job-name=rollout-requests --timeout=120s
sleep 5
kc rollout restart deployment/proxy
kc rollout status deployment/proxy --timeout=300s
for _ in $(seq 60); do
  if [ -n "$(kc get job rollout-requests -o jsonpath='{.status.succeeded}')" ] || [ -n "$(kc get job rollout-requests -o jsonpath='{.status.failed}')" ]; then
    break
  fi
  sleep 5
done
kc logs job/rollout-requests | tail -n 5
[ "$(kc get job rollout-requests -o jsonpath='{.status.succeeded}')" = 1 ]

# the new pod read the state file that the old one wrote
start_forward
status="$(manage https://localhost:9000/q/switchyard/status | tr -d '\n ')"
if ! grep -q '"mode":"BLUE"' <<< "$status" || ! grep -q '"capture":"SLEEPING"' <<< "$status"; then
  echo "the new proxy did not keep the mode and capture state: $status" >&2
  exit 1
fi
echo "PASS: rolling update of the proxy without a failed request"
