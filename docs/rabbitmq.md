# RabbitMQ on Kubernetes

How EMS runs its message broker in a cluster. It covers the operators, one broker cluster per
environment, a login per service, quorum queues, network privacy and monitoring. It also covers
what to do when the broker fails, and how to replay parked messages safely. The application
overlays are covered in [deployment.md](deployment.md), and PostgreSQL in [postgres.md](postgres.md).

| Path | What it holds |
| --- | --- |
| `deploy/platform/rabbitmq/operator/` | Pinned operator versions and checksums (`versions.env`), `install.sh`, and the topology operator's CA trust patch |
| `deploy/platform/rabbitmq/cluster/base/` | Broker cluster, TLS, disruption budget, topology (vhost, logins, permissions, policies) and network policies |
| `deploy/platform/rabbitmq/cluster/overlays/<env>/` | Per-environment node count, sizes, scheduling, vhost name, certificate names and quota |
| `deploy/platform/rabbitmq/tools/provision.sh` | Broker logins and CA trust per environment |
| `deploy/platform/rabbitmq/tools/replay-parked.sh`, `BrokerTool.java` | Inspect and replay parked messages, with an audit log |
| `deploy/platform/rabbitmq/monitoring/` | ServiceMonitors and alert rules (for the Prometheus Operator) |
| `deploy/platform/rabbitmq/validate.py` | Structural checks of the overlays against the application overlays |
| `deploy/platform/rabbitmq/verify/` | Disposable kind run of everything on this page (`verify.sh`) |
| `deploy/k8s/overlays/components/rabbitmq/` | Application side: AMQPS with the broker CA, a login per service, egress only to the broker |

## Operators

| Component | Version | Why |
| --- | --- | --- |
| [RabbitMQ Cluster Operator](https://github.com/rabbitmq/cluster-operator) | v2.23.3 | Runs the broker clusters: a StatefulSet with one volume per node, peer discovery, TLS, rolling upgrades that wait for quorum queues to stay available. |
| [Messaging Topology Operator](https://github.com/rabbitmq/messaging-topology-operator) | v1.20.6 | Declares vhosts, users, permissions and policies from custom resources, through each broker's management API. |
| [cert-manager](https://cert-manager.io) | v1.22.0 | Already installed for PostgreSQL (`deploy/platform/postgres/operator/versions.env`). Issues the topology operator's webhook certificate and each environment's broker CA and server certificate. |
| RabbitMQ image | `rabbitmq:4.3.9-management`, pinned by digest | The 4.3 series is the one Cluster Operator 2.23 defaults to and is tested with. Local development uses `rabbitmq:4-management`, the same major version. |

```bash
deploy/platform/rabbitmq/operator/install.sh
```

The script downloads both operator manifests and refuses either if its sha256 differs from
`versions.env`. It installs cert-manager first if it is missing, then applies the manifests
server-side, adds the CA trust patch and waits for each operator. Re-running it is safe:
server-side apply converges and never deletes a CRD, a broker or a volume.

Neither operator adds a Java dependency. The services keep the AMQP client they already ship
(`amqp-client` 5.27.1 through Spring Boot 4.0.8), which supports RabbitMQ 4.x and quorum queues.

To upgrade, change one component at a time. Read its release notes, update its URL and checksum
in `versions.env`, run `verify/verify.sh`, then re-run `install.sh`. A new Cluster Operator
version rolls every broker cluster, one node at a time. To choose when that happens, pause
reconciliation first:

```bash
kubectl -n ems-<env>-rabbitmq label rabbitmqcluster ems-rabbitmq rabbitmq.com/pauseReconciliation=true
```

Then remove the label when the environment can take the rolling restart. To upgrade RabbitMQ
itself, change the image tag and digest in `cluster/base/rabbitmqcluster.yaml`. Stay within a
minor series the operator supports, and read the RabbitMQ upgrade notes for feature flags.

## Clusters and availability

Each environment gets its own cluster, `ems-rabbitmq`, in its own namespace,
`ems-<env>-rabbitmq`. Messaging state, volumes, quota and network rules never sit beside an
application rollout, and one environment's broker failing never touches another's.

| Environment | Nodes | Memory per node | Volume per node | Scheduling |
| --- | --- | --- | --- | --- |
| development | 1 | 1 Gi | 10 Gi | — |
| staging | 3 | 2 Gi | 20 Gi | Spread across hosts where possible |
| production | 3 | 4 Gi | 50 Gi | Different hosts required, different zones preferred |

- **Memory.** The request equals the limit. RabbitMQ sizes its memory high watermark from the
  limit, and a node that is overcommitted and then evicted takes its queue replicas with it.
- **Volumes.** Each node has its own PersistentVolumeClaim. Set `storageClassName` to the
  platform's replicated, expandable class (marked in each overlay). The operator never deletes a
  claim; deleting the RabbitmqCluster leaves the volumes.
- **Disruptions.** A PodDisruptionBudget (`maxUnavailable: 1`) means drains and upgrades take one
  node at a time. The operator's pre-stop hook also waits until no quorum queue would lose its
  majority before letting a node stop.
- **Partitions.** `cluster_partition_handling = pause_minority`. A node cut off from the
  majority stops serving rather than accepting writes that would later conflict.
- **Disk.** `disk_free_limit.absolute = 1GB`. A node close to a full volume blocks publishers
  instead of crashing. The services' outboxes hold events meanwhile.
- **Security.** The namespace enforces the `restricted` Pod Security Standard. The cluster's
  `override` adds the seccomp profile and dropped capabilities that the operator's defaults lack.

### Queue type and what it guarantees

The vhost's default queue type is **quorum**. `QueueFactory` declares queues without
`x-queue-type`, so every service queue (`<svc>.q`, `<svc>.retry`, `<svc>.parked`) is created as a
replicated quorum queue. No service code changed. Quorum queues support everything
`QueueFactory` uses: durability, dead-letter exchange and routing key, and per-queue message TTL.

With three nodes, each quorum queue has a replica on every node and a leader on one.

- **Confirmed means safe.** A message the broker has confirmed to the publisher has been written
  to a majority of replicas. The outbox only marks an event sent after that confirm.
- **One node down.** The queue elects a new leader among the other two, and publishing and
  consuming carry on. The returning node catches up from the leader.
- **Two nodes down.** The queue stops accepting work until a majority is back. Nothing confirmed
  is lost. Services keep events in their outboxes and retry.
- **Development (one node).** Messages are durable on the node's volume but not replicated, and
  messaging pauses while the node restarts.

Two policies are managed by the topology operator:

| Policy | Applies to | Setting | Why |
| --- | --- | --- | --- |
| `ems-work` | `<svc>.q`, `<svc>.retry` | `dead-letter-strategy: at-least-once` (with `overflow: reject-publish`) | The retry loop moves messages by dead-lettering. The quorum default is at-most-once, which can drop a message moved during a leader change. |
| `ems-parked` | `<svc>.parked` | `delivery-limit: -1` | Quorum queues drop a message after 20 redeliveries by default. Inspecting a parked message redelivers it, so inspection must never count toward a limit. |

### Moving existing classic queues to quorum

A queue's type and arguments cannot change after it is declared. Declaring a classic queue
again as quorum fails with `PRECONDITION_FAILED`, and deleting it loses its messages. So EMS
never converts a queue in place. A new environment starts on the operator-run broker, with a
new, empty `ems-<env>` vhost. A broker that already holds classic queues moves like this:

1. Deploy the new broker and its topology. Point a test service at it and check its queues are
   quorum: `rabbitmqctl list_queues -p ems-<env> name type`.
2. Roll each service over to the new broker (the overlay change in this page). Each service
   declares its quorum queues on the new vhost on startup. New events flow there, and unsent
   outbox rows follow on their own.
3. Drain whatever is left in the old queues into the new ones. For each service, move every
   message from the old `<svc>.q` to `ems.events` on the new vhost with routing key
   `<svc>.retry`, which only that service's queue is bound to. Publish with confirms and
   acknowledge each old message only after its copy is confirmed. A shovel does this
   (`ack-mode: on-confirm`, `src-delete-after: queue-length`), and so does the `drain` command
   in `verify/Probe.java`. Move the old `.parked` queues the same way into the new `.parked`
   queues, then replay them as described below.
4. When every old queue is empty, retire the old broker.

A message delivered twice during the overlap is harmless: consumers deduplicate on the event
id (`processed_event`, `@IdempotentConsumer`).

## Ownership: operator or application

Each broker object has exactly one owner, so the operators and the services never reconcile the
same thing.

| Object | Owner | Declared in |
| --- | --- | --- |
| Vhost `ems-<env>` (quorum default, `deletionPolicy: retain`) | Topology operator | `cluster/base/topology.yaml` |
| Logins (one per service, plus `ems-replay`) and their permissions | Topology operator | `cluster/base/topology.yaml` |
| Policies `ems-work`, `ems-parked` | Topology operator | `cluster/base/topology.yaml` |
| Exchanges `ems.events`, `ems.dlx` | Every service (identical declaration) | `ems-common` `RabbitTopologyConfig` |
| Queues and bindings `<svc>.q/.retry/.parked` | The service that consumes them | `ems-common` `QueueFactory` |

There are no `Queue`, `Exchange` or `Binding` custom resources, and `validate.py` refuses them.
Queues carry arguments the code decides, such as TTL and dead-letter routing. Having a second
declarer would mean two sources of truth for arguments that can never change.

Deleting a Vhost resource never deletes the vhost and its messages (`deletionPolicy: retain`).
Deleting a User or Permission resource removes that login or grant from the broker.

## Logins and permissions

Every service logs in as itself: `identity`, `employee`, …, `notification`. The base Deployments
used one shared `ems-rabbitmq` login; `components/rabbitmq` replaces that reference with
`<svc>-rabbitmq`. Each login has no management tags and these permissions on its environment's
vhost, and nothing on any other vhost:

| Right | Pattern (identity shown) | Covers |
| --- | --- | --- |
| configure, write, read | `^(ems\.events\|ems\.dlx\|identity\.(q\|retry\|parked))$` | Declaring the shared exchanges and its own three queues, binding them, publishing events and parking failures, consuming its own queue |

`notification` also owns its per-feature queues: `notification.{leave,timesheet,claim,recruitment,engagement,inbox}.*`.
`validate.py` checks every login against every queue name the services declare. No login may
configure, write or read another service's queue.

Two limits remain, and both are inherent to a shared topic exchange owned by the applications:

- Any service may bind its own queue to any routing key on `ems.events`. Notification binds `#`
  for its audit log. Which events a service may receive is reviewed in code, not enforced by the
  broker.
- Configure on `ems.events` and `ems.dlx` also allows deleting them. A service never does, and
  every service redeclares both on startup, so a deleted exchange returns with the next restart.

`ems-replay` exists only in the broker namespace and is used only by `replay-parked.sh`. It can
read `*.parked`, publish to `ems.events`, and declare nothing.

### Provisioning

```bash
deploy/platform/rabbitmq/tools/provision.sh credentials staging   # before applying the overlay
deploy/platform/rabbitmq/tools/provision.sh trust staging         # once the CA exists
```

- **credentials** generates a random password per login. It writes it to
  `ems-rabbitmq-user-<svc>` in the broker namespace, which the User resource imports (labelled
  `rabbitmq.com/topology-operator=true`, without which the operator refuses it), and to
  `<svc>-rabbitmq` in the application namespace, which the pods read. Existing Secrets are never
  changed. No password is printed or passed on a command line.
- **trust** copies the public CA certificate, never the key, to two places. It writes ConfigMap
  `ems-rabbitmq-ca` in the application namespace, which services use to verify the broker. It
  also writes `ems-rabbitmq-ca-<env>` in `rabbitmq-system`, which the topology operator uses to
  verify the management API. If that CA changed, the script restarts the topology operator,
  because Go reads its trust store once.

A platform with a secret manager can create the same Secrets itself instead.

**Rotation.** Write the new password to both Secrets. The topology operator updates the login
when its Secret changes. Then restart the service's pods. During the gap, the old connections
stay open, and new ones use the new password once the pod restarts.

### Order of first deployment

1. `deploy/platform/rabbitmq/operator/install.sh` (once per Kubernetes cluster).
2. Create the application namespace (`kubectl apply -f deploy/k8s/overlays/<env>/namespace.yaml`)
   and the broker namespace (`kubectl apply -f deploy/platform/rabbitmq/cluster/overlays/<env>/namespace.yaml`).
3. `tools/provision.sh credentials <env>`.
4. `kubectl apply -k deploy/platform/rabbitmq/cluster/overlays/<env>`, then wait:
   `kubectl -n ems-<env>-rabbitmq wait --for=condition=AllReplicasReady rabbitmqcluster/ems-rabbitmq`.
5. `tools/provision.sh trust <env>`, then wait for the topology:
   `kubectl -n ems-<env>-rabbitmq wait --for=condition=Ready vhosts,users,permissions,policies --all`.
   Until trust has run, the topology resources report an x509 error and retry on their own.
6. Apply the application overlay. Each service declares its queues as it starts.

## Network

The services connect with AMQPS on 5671 to `ems-rabbitmq.ems-<env>-rabbitmq.svc`. They verify
the certificate against the environment CA and check the host name. With no CA mounted, a
service fails at startup; it never connects unverified.

| Port | Who may connect |
| --- | --- |
| 5671 AMQPS | That environment's domain services, and broker tools in the broker namespace |
| 15671/15672 management API | The operators in `rabbitmq-system` only. Never applications, never ingress. |
| 15691 Prometheus metrics over TLS | Namespaces labelled `ems.io/monitoring=true` |
| 4369, 25672, 35672–35682 | Between the broker's own nodes |
| 5672 plain AMQP, 15692 plain metrics | Nobody outside the broker's own pods (with TLS on, the operator's Service does not expose 15692 at all) |

The broker namespace starts from a default-deny policy for both directions. On the application
side, `egress-rabbitmq` lets domain services reach only their own environment's broker pods, on
5671 only. The broker's Service is `ClusterIP`, and the namespace quota forbids LoadBalancer and
NodePort Services.

The topology operator talks HTTPS to the management API, because the brokers have TLS enabled.
`operator/topology-operator-trust.yaml` adds each environment's CA to its trust store via
`SSL_CERT_DIR`. Plain HTTP (`CONNECT_USING_PLAIN_HTTP`) is not used.

## Monitoring

`deploy/platform/rabbitmq/monitoring` holds ServiceMonitors and a PrometheusRule for the
Prometheus Operator. Apply it where that stack runs. Prometheus must sit in a namespace labelled
`ems.io/monitoring=true`.

- **Brokers.** Scraped over HTTPS on 15691 (`prometheus-tls`), verified against each
  environment's CA (`ems-rabbitmq-ca-<env>` in `rabbitmq-system`), with one ServiceMonitor per
  environment. `/metrics` gives node and cluster totals, alarms and unroutable returns.
  `/metrics/detailed` gives per-queue depth and consumers for the EMS vhost.
- **Cluster Operator.** controller-runtime metrics on 8080.
- **Topology Operator.** controller-runtime metrics on 8443, authenticated. Prometheus needs the
  `messaging-topology-metrics-reader` ClusterRole.

| Alert | Fires when | Severity |
| --- | --- | --- |
| `EmsRabbitmqNodeMissing` | Fewer broker nodes ready than configured, for 5 minutes (from kube-state-metrics) | page |
| `EmsRabbitmqResourceAlarm` | A node's memory or disk alarm is blocking publishers | page |
| `EmsRabbitmqParkedMessages` | A `.parked` queue is not empty, for 15 minutes; stays firing until it is | ticket |
| `EmsRabbitmqWorkQueueBacklog` | More than 1000 messages waiting on a `.q`, for 15 minutes | ticket |
| `EmsRabbitmqNoConsumers` | A `.q` has no consumer, for 10 minutes | ticket |
| `EmsRabbitmqUnroutable` | Mandatory publishes are being returned | ticket |
| `EmsRabbitmqOperatorDown` | An operator has no available replica, for 10 minutes | ticket |
| `EmsRabbitmqReconcileErrors` | An operator keeps failing to reconcile, for 30 minutes | ticket |

These watch the broker. The application-side delivery alerts in
`observability/prometheus/alerts.yml` still apply: outbox backlog, exhausted events and
`EmsMessagesParked` on `ems_messaging_parked_total`.

## Runbooks

In every case below, events are not lost while the broker is unavailable. Each service writes
its events to its own outbox table in the same transaction as the business change. The outbox
poller keeps retrying until the broker confirms.

### Node loss

`EmsRabbitmqNodeMissing`. One node of three is down.

1. `kubectl -n ems-<env>-rabbitmq get pods,pvc` and `kubectl describe pod` for the missing node.
   The StatefulSet recreates it on the same volume. Look for scheduling problems (anti-affinity,
   quota, a lost zone) or a volume that cannot attach.
2. Quorum queues keep running on the other two. Check:
   `kubectl -n ems-<env>-rabbitmq exec ems-rabbitmq-server-0 -c rabbitmq -- rabbitmq-queues check_if_node_is_quorum_critical`
   on the remaining nodes. If it reports critical queues, a second failure would stop them. Do
   not drain or restart another node until the first is back.
3. When the node returns it rejoins the cluster and its replicas catch up. Confirm with
   `rabbitmqctl cluster_status` (all nodes running) and
   `rabbitmq-queues quorum_status <queue> -p ems-<env>` (every member present).

If a node's volume is permanently lost, delete its claim and pod so the StatefulSet recreates
both. Membership reconciliation (`quorum_queue.continuous_membership_reconciliation`) restores
each queue's replica count on the new node. The other two replicas hold the data.

### Whole-broker outage or restart

If all nodes are down, or two of three are:

1. The services stay up. Requests that publish events still succeed: the events wait in the
   outboxes (`EmsOutboxBacklogAging`). Consumers reconnect automatically when the broker is back.
2. Bring the nodes back. They must find each other: start them together. The StatefulSet starts
   pods in parallel, and RabbitMQ waits for its peers.
3. Do not delete volumes to "reset" a broker. That loses every unconsumed message and parked
   message.
4. After recovery: check `cluster_status`, then the outbox backlog drains on its own. Watch
   `EmsRabbitmqWorkQueueBacklog` while the consumers catch up.

For a planned restart of every node (configuration change, upgrade), let the operator roll it.
It restarts one node at a time and waits for quorum queues to keep their majority.

### Resource alarm

`EmsRabbitmqResourceAlarm`. A node has hit its memory watermark or disk limit and is blocking
publishers. Find the growing queue (`EmsRabbitmqWorkQueueBacklog`, or `rabbitmqctl list_queues -p
ems-<env> name messages`). Usually its consumer is down or failing. Fix the consumer and the
alarm clears as the queue drains. If the volume itself is too small, expand the PVC: the storage
class must allow expansion. Never purge a service queue to clear an alarm.

### Operators

`EmsRabbitmqOperatorDown` or `EmsRabbitmqReconcileErrors`. Running brokers are unaffected. Only
changes stop being applied: scaling, upgrades, logins, permissions, policies. Read the operator
log (`kubectl -n rabbitmq-system logs deploy/<operator>`) and `kubectl describe` the resources
that are not Ready. A common cause after creating a new environment is an untrusted CA. Run
`tools/provision.sh trust <env>`.

## Replay

A message lands in `<svc>.parked` when its consumer has failed all three attempts. That is the
in-process retry, then `RepublishMessageRecoverer` adds the `x-exception-*` headers.
`EmsMessagesParked` and `EmsRabbitmqParkedMessages` report it. Replay only after the cause is
fixed. A message replayed too early fails its retries and is parked again, and nothing is lost.

```bash
# See what is parked; changes nothing.
deploy/platform/rabbitmq/tools/replay-parked.sh staging inspect notification.parked

# Rehearse, then replay chosen events (by event id) or everything.
deploy/platform/rabbitmq/tools/replay-parked.sh staging replay notification.parked <event-id> --reason "SMTP restored, INC-123" --dry-run
deploy/platform/rabbitmq/tools/replay-parked.sh staging replay notification.parked <event-id> --reason "SMTP restored, INC-123"
deploy/platform/rabbitmq/tools/replay-parked.sh staging replay notification.parked --all --reason "..." --max 500
```

**How it runs.** The script compiles `BrokerTool.java` against the AMQP client the services
ship. It runs it as a one-off pod in `ems-<env>-rabbitmq`, as the restricted `ems-replay` login
over verified AMQPS. The pod uses the environment's own notification-service image, which
provides the Java runtime and client library. Set `IMAGE=` if the broker namespace cannot pull
it. The script needs `kubectl`, a JDK 21 and the `amqp-client` jar (or Maven to fetch it).

**What a replay does.** For each chosen message:

1. Republish it unchanged (body, properties, original headers) to `ems.events`, with routing key
   `<svc>.retry`. That is the key the service's own retry loop uses, and only that service's
   `<svc>.q` is bound to it. No other subscriber sees the event a second time.
2. Wait for the broker's publisher confirm. Only then acknowledge the parked copy. If the confirm
   does not come, or the publish is unroutable, the parked copy stays where it is.
3. Add headers `x-ems-replay-id`, `x-ems-replayed-at`, `x-ems-replayed-by`,
   `x-ems-replay-reason` and `x-ems-replay-count`, so the message carries its own history.

**Inspecting** fetches messages without acknowledging them and returns them, and the
`ems-parked` policy makes that free.

**Audit.** Every inspected, would-replay and replayed message produces one JSON record. Each
record has the time, environment, operator (the Kubernetes identity running the script), queue,
event id, type, message id, correlation id, original routing key, failure message, replay id and
reason. The records go to stdout and are appended to `$AUDIT_LOG` (default
`./rabbitmq-replay-audit.jsonl`). Keep that file with the incident.

**Why it cannot double-apply.** The worst case is a crash after the broker confirmed the
republished copy but before the parked copy was acknowledged. Replaying the same event twice
ends the same way. Either way the consumer receives the same event twice. Every EMS consumer is
`@IdempotentConsumer`: it records the event id in `processed_event` in the same transaction as
its effect. The second delivery finds the record and does nothing. Effects outside the database
follow the same claim. For example, an email is sent only by the delivery whose transaction
claims the event.

## Verification

`deploy/platform/rabbitmq/verify/verify.sh` runs all of this in a disposable kind cluster
(`ems-rabbitmq`, with its own kubeconfig). It uses the committed operator manifests, overlays,
scripts and the real `identity-service` and `notification-service` images. Test-only layers
shrink the brokers to 512 Mi nodes with 1 Gi volumes. They also replace PostgreSQL, Redis and
SMTP with throwaway stand-ins, because those are not under test here. The broker, its TLS,
logins, policies and network rules are exactly as committed.

```bash
deploy/platform/rabbitmq/verify/verify.sh        # KEEP=1 leaves the cluster running
```

Last run: **81 passed, 0 failed** (kind v0.31.0, Kubernetes v1.35.0, one node).

| Area | What was shown |
| --- | --- |
| Static | All three overlays pass `validate.py`. The validator rejects a login widened to another service's queue. Alert rules pass `promtool`. Both Java tools compile against `amqp-client` 5.27.1. |
| Operators | Installed from checksum-verified manifests. A tampered manifest does not match its pin. `install.sh` re-runs cleanly. |
| Dry run | Development, staging and production overlays are each accepted by the API server and the topology webhooks (40 objects each). |
| Provisioning | 11 logins per environment, with nothing printed but names. A second run changes nothing. Staging and development passwords differ. The replay login exists only in the broker namespace. |
| Brokers | Staging (3 nodes) and development (1 node) became ready in 72 s, under default-deny NetworkPolicy and restricted Pod Security. Staging has one bound volume per node, and its PDB allows one disruption. |
| CA trust | Before `provision.sh trust`, the topology operator refused the broker certificate (x509 unknown authority). After it, the Vhost, 11 Users, 11 Permissions and 2 Policies were Ready in each environment. |
| Network | A staging service reaches AMQPS 5671 only. 5672, 15671, 15672 and 15691 are blocked. Staging and development services cannot reach each other's broker. A monitoring namespace gets metrics over verified HTTPS on 15691, but not 5671 or 15672. An unrelated namespace reaches nothing. |
| Logins | Identity is refused declaring `notification.q`, consuming it, and publishing to `amq.topic`. The replay login is refused declaring anything and publishing to `ems.dlx`. |
| Isolation | A staging login is refused on vhost `ems-development` (530 NOT_ALLOWED). A staging password is refused by the development broker (403). A development login is refused on `ems-staging`. The staging CA does not validate the development broker. |
| Services | identity-service and notification-service started on the broker with their own logins over TLS, and declared `identity`/`notification` `.q/.retry/.parked` as durable quorum queues, with their DLX/TTL arguments and the two policies. A restarted service redeclared them without `PRECONDITION_FAILED`. Register → identity outbox → `notification.q` → mail delivered. |
| Parked replay | With SMTP down, a `user.registered` event failed all retries and parked. Inspecting three times consumed nothing. `--dry-run` changed nothing. Replaying before the fix parked it again. Replaying after the fix delivered exactly one mail and emptied the queue. The same message replayed a second time sent no second mail (`processed_event` rows 2 → 2). An unknown event id exits 3 and changes nothing. The audit log has 15 records, 3 replays, each with environment and operator. |
| Node failure | 300 confirmed persistent events were queued. The `notification.q` leader node was force-killed. A new leader was elected in 2.0 s with all 300 messages. 100 more were published and confirmed 7.3 s after the kill. The node was back on its volume in 50.8 s. The cluster was 3/3 with 400 messages and 3 members online. identity-service stayed Available, the 400 events were consumed, and end-to-end delivery worked afterwards. |
| Cutover | 50 messages in a classic `notification.q` on another vhost were drained (confirm, then ack) into the service's quorum queue and consumed. |
| Metrics | Every broker and operator metric the alert rules use was scraped from the running brokers and the Cluster Operator, including per-queue series for the parked queues. |

The harness found and fixed three issues during development. The topology operator only imports
login Secrets labelled `rabbitmq.com/topology-operator=true` (`provision.sh` now adds it). With
TLS on, the broker Service exposes only the TLS metrics port 15691 (monitoring now scrapes it
over verified HTTPS). A replay sent a few seconds before the restored SMTP Service was routable
simply parked again: that is the designed behaviour, and the harness now waits for SMTP.

### Not exercised locally

- The real storage class: volume expansion, and attach behaviour after a node is lost.
- Multi-host and multi-zone scheduling. kind has one node, so the three brokers share it, and
  production's required anti-affinity was dry-run only.
- Production sizes, and a broker under real load.
- The Prometheus Operator. Its CRDs are not installed in kind. The rules pass `promtool`, and
  every broker and operator metric they use was scraped from the running brokers.
  `kube_statefulset_*` and `kube_deployment_*` come from kube-state-metrics, which was not
  running.
- Upgrading the operators or RabbitMQ across versions.
- A cutover from a real existing broker. The drain was exercised between two vhosts of one
  broker.
