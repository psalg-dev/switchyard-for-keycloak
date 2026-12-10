# Switchyard Kubernetes example

<!-- R-K8S-1, R-K8S-2, A-61, D-162 -->

This example is for administrators who run Keycloak on Kubernetes and want to rehearse an upgrade and a rollback on a cluster like theirs, and who want a starting point for their own manifests.
These manifests run the same minimal deployment as the [Compose example](../compose/README.md) on Kubernetes, with TLS everywhere:

- the Keycloak Operator, one for both clusters, at the version of `GREEN`,
- one PostgreSQL server with a database for each cluster, `blue` and `green`,
- `BLUE` and `GREEN` as `Keycloak` custom resources of the Operator, one node each, with the Switchyard extension,
- the Switchyard proxy as a Deployment with one replica and a rolling update, its state file on a shared PersistentVolumeClaim and its certificate from a Secret.

They are plain YAML with Kustomize, so `kubectl` applies them without another tool.
The example uses fixed passwords for the realm `demo`: the user `test` with the password `password`.
Don't reuse the example's settings in production without reading the [operations guide](../../docs/operations.md), which also lists what to check on Kubernetes.

The CI of the repository runs these manifests on a single-node minikube cluster with the Docker driver with the images it builds and the [smoke test](../smoke-test.sh), every night and on each change to the example, so they stay current.
It runs the steps below with [`ci.sh`](ci.sh), which you can run on a minikube cluster of your own.

## Steps

All resources live in the namespace `switchyard`.
The public host name is the proxy's Service name inside the cluster, `proxy.switchyard.svc.cluster.local`, so the certificates and both clusters' `--hostname` name it; to serve users outside the cluster, replace it everywhere (see [The host name](#the-host-name)).

1. Build the images, and make them available to your cluster.
   From the unpacked distribution ZIP, which holds the extension's JAR, each Keycloak image takes its version from the argument, and the proxy's image is the published one:

   ```shell
   docker build -f examples/compose/keycloak/Dockerfile --build-arg KEYCLOAK_VERSION=26.6.4 --build-arg CLUSTER=blue -t switchyard-example/keycloak-blue:26.6.4 .
   docker build -f examples/compose/keycloak/Dockerfile --build-arg KEYCLOAK_VERSION=26.8.2 --build-arg CLUSTER=green -t switchyard-example/keycloak-green:26.8.2 .
   ```

   On minikube, run `minikube image load` for these two images; on another cluster, push them to a registry it reads, and change `spec.image` in [`keycloak-blue.yaml`](keycloak-blue.yaml) and [`keycloak-green.yaml`](keycloak-green.yaml).
   <!-- checkout-only:start -->
   In a checkout, build the extension and the proxy first, as in the [Compose example's developer mode](../compose/README.md#developer-mode), and use `switchyard-proxy/target/image` for the proxy's image.
   <!-- checkout-only:end -->
   The release's ZIP sets the proxy image's tag in [`kustomization.yaml`](kustomization.yaml) to its own release, which is the published image `quay.io/ahus1/switchyard`.

2. Create the namespace, the certificates and the secrets; from here on, run the commands in `examples/kubernetes`.
   The Compose example's `setup` image creates the certificate authority, the certificates and the generated secrets in a directory; you create the Secrets from it:

   ```shell
   kubectl create namespace switchyard
   docker build -t switchyard-example/setup ../compose/setup
   mkdir -p .generated
   docker run --rm -e SWITCHYARD_HOST=proxy.switchyard.svc.cluster.local -v "$PWD/.generated:/generated:Z" switchyard-example/setup
   ```

   Then create the Secrets, which the manifests name; [`ci.sh`](ci.sh) shows each command:

   | Secret | Keys | Used by |
   |---|---|---|
   | `postgres` | `username`, `password` | PostgreSQL, both clusters and the clone job |
   | `switchyard-keycloak` | `secret`, `encryption-key`, `client-secret` | both clusters, and the smoke test |
   | `switchyard-proxy` | `secret` | the proxy, and the smoke test; the proxy never gets the encryption key |
   | `kc-blue-tls`, `kc-green-tls` | `tls.crt`, `tls.key` | the clusters' HTTPS port, valid for `kc-blue` and `kc-green` |
   | `ca` | `ca.pem` | both clusters' trust store, so the extension trusts the proxy |
   | `proxy-tls` | `proxy.pem`, `proxy-key.pem`, `truststore.p12` | the proxy's certificate, and its JVM-wide trust store with the authority |

3. Apply the Operator, then PostgreSQL, `BLUE` and the proxy.
   The Operator's definitions are too large for a client-side apply, so apply them server-side, and wait until the cluster knows them:

   ```shell
   kubectl apply --server-side -k operator
   kubectl wait --for=condition=Established crd/keycloaks.k8s.keycloak.org crd/keycloakrealmimports.k8s.keycloak.org crd/keycloakoidcclients.k8s.keycloak.org crd/keycloaksamlclients.k8s.keycloak.org --timeout=60s
   kubectl apply -k .
   kubectl -n switchyard wait --for=condition=Ready keycloak/kc-blue --timeout=600s
   ```

   The Operator's manifests come from the release `26.8.2` of [keycloak-k8s-resources](https://github.com/keycloak/keycloak-k8s-resources), so the cluster that applies them needs access to GitHub.

4. Wake Switchyard.
   The management port stays inside the cluster; reach it with a port forward, which the certificate allows as `localhost`:

   ```shell
   kubectl -n switchyard port-forward service/proxy 9000:9000 &
   secret=$(kubectl -n switchyard get secret switchyard-proxy -o jsonpath='{.data.secret}' | base64 -d)
   curl -sS --cacert .generated/certs/ca.pem -H "Authorization: Bearer $secret" \
     -H 'Content-Type: application/json' -d '{"state":"RECORDING"}' https://localhost:9000/q/switchyard/capture
   ```

   Each cluster here has one node, which records as soon as it stores the state.
   With several nodes, wait one capture refresh interval, 60 seconds by default, so that every node records.

5. Clone the database, and start `GREEN`:

   ```shell
   kubectl -n switchyard apply -f clone-job.yaml
   kubectl -n switchyard wait --for=condition=Complete job/clone --timeout=300s
   kubectl -n switchyard apply -f keycloak-green.yaml
   kubectl -n switchyard wait --for=condition=Ready keycloak/kc-green --timeout=600s
   ```

6. Run the smoke test as a Job, with the in-cluster names:

   ```shell
   kubectl -n switchyard create configmap smoke-test --from-file=../smoke-test.sh
   kubectl -n switchyard apply -f smoke-test-job.yaml
   kubectl -n switchyard logs -f job/smoke-test
   ```

   The Job needs what steps 1 to 5 create: Switchyard awake, and `BLUE` and `GREEN` running and ready, with `GREEN` on a clone of `BLUE`.
   It switches to `GREEN` and back, waits until the nodes of both clusters report that they reach the other cluster over TLS, chooses the direct route and returns to the proxy route, verifying that the nodes of both clusters report each one, and leaves the proxy in mode `BLUE` with the route `proxy`.
   It refuses to start while the route is `direct`.

The [Compose example's walkthrough](../compose/README.md#walkthrough-an-upgrade-and-a-rollback) shows an upgrade and a rollback by hand; the requests are the same, through the port forward of step 4.
Remove everything with `kubectl delete namespace switchyard`; the Operator's definitions stay in the cluster until you delete the four definitions in the group `k8s.keycloak.org`.

## What the manifests set

| File | Content |
|---|---|
| [`operator/kustomization.yaml`](operator/kustomization.yaml) | The namespace and the Operator's release manifests at the version of `GREEN`. |
| [`kustomization.yaml`](kustomization.yaml) | The namespace, the files below that step 3 applies, and the proxy's image tag. |
| [`postgres.yaml`](postgres.yaml) | PostgreSQL as a single-replica StatefulSet with the databases `blue` and `green`, and its Service `postgres`. |
| [`keycloak-blue.yaml`](keycloak-blue.yaml) | The `Keycloak` resource `kc-blue`, the Service `kc-blue`, and the realm `demo` as a `KeycloakRealmImport`. |
| [`keycloak-green.yaml`](keycloak-green.yaml) | The `Keycloak` resource `kc-green` and the Service `kc-green`; apply it after the clone. |
| [`clone-job.yaml`](clone-job.yaml) | The Job that dumps `blue` into `green`, and removes the discovery rows and the certificate, as the operations guide describes. |
| [`proxy.yaml`](proxy.yaml) | The proxy as a Deployment with one replica and a rolling update, the PersistentVolumeClaim for its state file, and its Service `proxy`. |
| [`smoke-test-job.yaml`](smoke-test-job.yaml) | The Job that runs the smoke test. |
| [`ci.sh`](ci.sh) | The steps above for minikube, which the CI job runs. |

The options are the Compose example's, set the Operator's way; its [guide](../compose/README.md#what-the-example-sets) explains each, and the [reference](../../docs/reference.md) lists them all.

- The `Keycloak` resources set `spec.hostname.hostname` to the public URL, `spec.proxy.headers` to `forwarded`, and `spec.http.tlsSecret` to the cluster's certificate, with `spec.ingress` disabled, because the proxy is the only entry.
  `spec.truststores` adds the authority, and `spec.startOptimized` starts the image that `kc.sh build` prepared.
- The extension's options are `additionalOptions`, with the secret and the encryption key read from a Secret.
  The same shared secret and the same encryption key go on both clusters, and the proxy gets the secret only.
- The extension's `peer-url` is `https://kc-green:8443` on `BLUE` and `https://kc-blue:8443` on `GREEN`: the Services `kc-blue` and `kc-green` in the shared namespace, whose certificates name them, and the `ca` Secret in `spec.truststores` lets each cluster trust the other's.
  The setting makes the direct route available but does not choose it; the proxy route stays in use until you choose `direct`, for example with `curl` and a `POST` of `{"route":"direct"}` to `/q/switchyard/route` on the management port (the port-forward of step 3 reaches it), and `{"route":"proxy"}` returns.
  Neither cluster waits for the other: `BLUE` starts first, its peer check fails and the proxy refuses `direct` with `ROUTE_NOT_READY` until `GREEN` is ready and its nodes have reported.
  With clusters in separate namespaces, use the Service names that resolve there, an endpoint that reaches the other cluster's ready nodes, and a certificate that names it.
- The Services `kc-blue` and `kc-green` give the proxy the names in the clusters' certificates; the Operator's own Services are named `kc-blue-service` and `kc-green-service`.
- Each custom resource has its own discovery Service, `kc-blue-discovery` and `kc-green-discovery`, which keeps the cache clusters apart; the clone's cleanup is defence in depth.
- The proxy keeps its state file on the PersistentVolumeClaim `proxy-state`, so a restarted pod routes to the right cluster.
  The claim is `ReadWriteMany`, because both pods of a rolling update mount it; your storage class has to offer that access mode.
- The Deployment replaces the proxy with a rolling update: the new pod starts and turns ready before the old one stops, which turns not ready, waits for the Service to drop it and lets its requests finish, so the proxy serves throughout.
  Two proxies run for a moment, so change the Deployment only while Switchyard sleeps, when the proxy holds no queue; while Switchyard records, the proxy runs as a single instance.
  The probes use the proxy's health endpoints on the management port, which need no secret.

### One Operator for both versions

The example keeps it small: the Operator of the version of `GREEN` also manages `BLUE` on an older Keycloak version, because each `Keycloak` resource names its image.
The CI job checks that this works for the example's two versions, but the Keycloak Operator does not support it: [its guide](https://www.keycloak.org/operator/installation#_installing_multiple_operators) says that one Operator version supports one matching Keycloak version, and recommends several Operators to run different versions in parallel.
The example keeps one Operator as long as the CI job passes, and moves to an Operator per version once a pair of versions fails.

In production:

- Run each cluster in its own namespace with an Operator of its own version, each watching only its namespace.
- Install `GREEN`'s Operator after `BLUE`'s.
  Both share the definitions of the custom resources, which belong to the whole Kubernetes cluster, and the definitions installed last are in use; newer ones accept the resources of older versions, while an older Operator fails on fields that only newer definitions have, so keep the versions close and don't use new fields on `BLUE`.

### The host name

The public host name appears in four places, which must match: the proxy's certificate, `spec.hostname.hostname` of both clusters, `PUBLIC_URL` and `MANAGEMENT_URL` of the smoke test, and the URL that users open.
To serve users outside the cluster, pick the name users resolve, run the setup with `SWITCHYARD_HOST` set to it, change the other three, and expose the Service `proxy` with a `LoadBalancer` or a TCP passthrough of your Ingress controller, because the proxy terminates TLS itself.

<!-- checkout-only:start -->
## Developer mode

`ci.sh` is the developer mode too.
In a checkout, run `examples/kubernetes/ci.sh`: it builds the extension and the proxy, starts the minikube profile `switchyard` with the Docker driver unless it runs, and deletes the namespace `switchyard` of an earlier run first.
It runs `kubectl` in that profile's context only and leaves your current context as it is; set `MINIKUBE_PROFILE=<name>` to use another profile.
It builds the three images, loads them into the cluster, and runs steps 2 to 6.
`ci.sh collect <directory>` writes the logs and the events of the namespace into the directory.
<!-- checkout-only:end -->
