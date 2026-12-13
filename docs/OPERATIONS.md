# Operations runbook

This document is for running `tenedos`. It covers the topology, configuration, tuning, incident
playbooks and alert recipes. For request/response contracts see [API.md](API.md); for internals see
[ARCHITECTURE.md](ARCHITECTURE.md).

## 1. Topology at a glance

| Component | Default endpoint | Notes |
|---|---|---|
| Proxy HTTP ingress | `https://0.0.0.0:24443` | TLS 1.3/1.2, ALPN `h2`/`http/1.1` |
| Proxy HTTP/3 ingress | `udp://0.0.0.0:24443` | QUIC, ALPN `h3`, advertised via `Alt-Svc` |
| Proxy gRPC ingress | `0.0.0.0:24090` | h2c, generic proxy |
| Admin / Actuator | `http://0.0.0.0:24081` | dashboard at `/`, state at `/admin/state` |
| Demo backends | `:24001`, `:24002`, shadow `:24010` | HTTP; gRPC on `:24100`, `:24101` |

## 2. Build, start, stop

```bash
mvn -DskipTests package        # build all three modules
scripts/run-demo.sh            # start demo backends + proxy, waits for admin health
scripts/chaos-demo.sh          # run the failure scenario
scripts/stop-demo.sh           # stop everything (pid file, with pattern fallback)
```

Logs are written to `target/demo-logs/<name>.log`; pids to `target/demo-logs/pids`.
For a production deployment run the jar directly:

```bash
java -jar tenedos-server/target/tenedos-server-0.1.0-SNAPSHOT.jar \
  --server.port=24081 \
  --tenedos.http.port=24443 \
  --tenedos.http3.port=24443 \
  --tenedos.grpc.port=24090
```

Every property can also come from environment variables using Spring relaxed binding, e.g.
`TENEDOS_HTTP_PORT=443`, `TENEDOS_ENGINE_GLOBAL_MAX_CONCURRENCY=1024`.

## 3. Health and readiness

```bash
curl -s localhost:24081/actuator/health | jq
```

* `UP` — at least one cluster has a selectable host.
* `DOWN` — every cluster has zero selectable hosts (all ejected or actively unhealthy).
* `components.proxy.details.<cluster>` — available/total hosts, ejected count, current limit,
  in-flight and breaker state.

Liveness: the process is alive if `/actuator/health` responds. Readiness: use `UP` plus a check that
the data-plane ports are bound (`ss -ltn | grep 24443`, `ss -lun | grep 24443`).

## 4. Configuration reference

All keys live under `tenedos.*` and bind to `ProxyProperties` (records with defaults). Lists are
indexed in YAML (`clusters[0]`, `routes[1]`).

### 4.1 Listeners and TLS

| Key | Default | Description |
|---|---|---|
| `tenedos.http.enabled` | `true` | enable the TLS/ALPN H1+H2 listener |
| `tenedos.http.port` | `24443` | TCP port |
| `tenedos.http.max-body-bytes` | `16777216` | request aggregation limit |
| `tenedos.http3.enabled` | `true` | enable QUIC/H3 |
| `tenedos.http3.port` | `24443` | UDP port |
| `tenedos.http3.max-idle-timeout-millis` | `30000` | QUIC idle timeout |
| `tenedos.http3.initial-max-data` | `10485760` | connection flow-control window |
| `tenedos.http3.initial-max-stream-data` | `4194304` | per-stream flow-control window |
| `tenedos.http3.initial-max-streams-bidirectional` | `1024` | concurrent request streams |
| `tenedos.grpc.enabled` | `true` | enable the gRPC frontend |
| `tenedos.grpc.port` | `24090` | h2c port |
| `tenedos.grpc.max-inbound-message-bytes` | `4194304` | gRPC message limit (also the proxy's copy bound) |
| `tenedos.tls.keystore` | `classpath:tls/dev-keystore.p12` | PKCS#12 resource |
| `tenedos.tls.password` | `changeit` | keystore password |
| `tenedos.tls.alias` | `tenedos` | key alias |

### 4.2 Engine

| Key | Default | Description |
|---|---|---|
| `tenedos.engine.global-max-concurrency` | `512` | process-wide admission guard |
| `tenedos.engine.global-low-priority-factor` | `0.5` | low-priority share of the global guard |
| `tenedos.engine.maintenance-interval-millis` | `500` | ejection-expiry sweep period |
| `tenedos.engine.health-check-interval-millis` | `5000` | active health check period (also drives probe recovery) |
| `tenedos.engine.health-check-timeout-millis` | `1000` | per-check timeout |
| `tenedos.upstream.connect-timeout-millis` | `1000` | upstream TCP connect timeout |

### 4.3 Clusters

| Key | Default | Description |
|---|---|---|
| `clusters[].id` | required | cluster name used by routes and admin |
| `clusters[].strategy` | `p2c` | `p2c`, `round_robin`, `random`, `least_response_time` |
| `clusters[].limiter.algorithm` | `gradient2` | `gradient2`, `aimd`, `static` |
| `clusters[].limiter.initial-limit` | `16` | starting limit |
| `clusters[].limiter.min-limit` | `8` | floor |
| `clusters[].limiter.max-limit` | `256` | ceiling |
| `clusters[].limiter.backoff-ratio` | `0.9` | multiplicative decrease on errors |
| `clusters[].limiter.congestion-ratio` | `2.0` | RTT inflation factor that signals congestion |
| `clusters[].limiter.congestion-backoff` | `0.95` | softer decrease on latency inflation |
| `clusters[].limiter.queue-size` | `4` | tolerated queue (additive term) |
| `clusters[].limiter.short-window-millis` | `1000` | short RTT window |
| `clusters[].limiter.long-window-millis` | `10000` | long RTT window (no-load baseline) |
| `clusters[].limiter.aimd-decrease` | `0.9` | AIMD decrease factor |
| `clusters[].circuit.window-size` | `50` | outcome window |
| `clusters[].circuit.minimum-requests` | `20` | minimum volume before tripping |
| `clusters[].circuit.failure-rate-threshold` | `0.5` | trip threshold |
| `clusters[].circuit.open-millis` | `5000` | open duration |
| `clusters[].circuit.half-open-permits` | `3` | concurrent probes |
| `clusters[].circuit.half-open-successes-to-close` | `3` | successes needed to close |
| `clusters[].outlier.consecutive-5xx` | `5` | consecutive 5xx to eject |
| `clusters[].outlier.consecutive-gateway-failures` | `5` | consecutive 502/503/504 to eject |
| `clusters[].outlier.consecutive-local-origin-failures` | `3` | consecutive connect/timeout/protocol failures |
| `clusters[].outlier.base-ejection-millis` | `30000` | first ejection duration |
| `clusters[].outlier.max-ejection-millis` | `300000` | ejection duration ceiling |
| `clusters[].outlier.max-ejection-percent` | `0.5` | never eject more than this share |
| `clusters[].outlier.healthy-panic-threshold` | `0.5` | never drop selectable share below this |
| `clusters[].outlier.successful-probes-to-recover` | `3` | successes needed to restore |
| `clusters[].outlier.max-probe-concurrency` | `1` | concurrent probes per host |
| `clusters[].endpoints[].id` | required | endpoint name |
| `clusters[].endpoints[].uri` | required | base URI (`http://host:port`) |
| `clusters[].endpoints[].weight` | `1.0` | P2C weight |
| `clusters[].endpoints[].health-path` | `/health` | active check path; empty disables active checks |

### 4.4 Routes

| Key | Default | Description |
|---|---|---|
| `routes[].id` | required | route name |
| `routes[].host` | any | exact `Host`/`:authority` match (port ignored) |
| `routes[].path` | `/` | longest prefix match |
| `routes[].cluster` | required | target cluster |
| `routes[].max-concurrency` | `128` | static route budget |
| `routes[].low-priority-factor` | `0.5` | ceiling factor for `low` priority |
| `routes[].high-priority-bonus` | `1.25` | ceiling factor for `high` priority |
| `routes[].timeout-millis` | `5000` | per-attempt upstream timeout |
| `routes[].retry-enabled` | `true` | enable retries |
| `routes[].retry-max-attempts` | `2` | total attempts including the first |
| `routes[].retry-token-ratio` | `0.2` | retry tokens earned per success |
| `routes[].retry-max-tokens` | `10` | token cap |
| `routes[].retry-on` | `CONNECT_FAILURE,TIMEOUT,PROTOCOL_ERROR` | retryable failure classes (may add `HTTP_5XX`) |
| `routes[].mirror-enabled` | `false` | enable shadow traffic |
| `routes[].mirror-percentage` | `0` | sample percentage (0–100) |
| `routes[].mirror-cluster` | route's cluster | shadow target cluster |
| `routes[].mirror-header` | `x-tenedos-mirror` | request header that can force/suppress |

## 5. Tuning guide

### 5.1 Sizing the adaptive limit

1. Run representative healthy traffic and observe `tenedos_cluster_limit` after warm-up
   (`curl -s localhost:24081/admin/state`).
2. Set `initial-limit` near that observed steady-state concurrency.
3. Set `max-limit` to 2–4× the capacity you want to allow during bursts, `min-limit` to roughly a
   quarter of the steady state.
4. Leave `queue-size` at 4 unless the backend benefits from queueing (batch processors); 0 makes the
   limiter purely load-following.

The limiter converges upward by `queue-size` per completion and downward by 5–10 % per congested
completion, so a wrong `initial-limit` is corrected within tens of requests.

### 5.2 Outlier thresholds

* Thresholds are **consecutive**, so low-traffic clusters need lower thresholds or they never eject.
* `base-ejection-millis` should be longer than `health-check-interval-millis × successful-probes-to-recover`
  (default 5 s × 3). Otherwise a host can be re-ejected before the probe sequence completes.
* `max-ejection-percent` below `1 / hostCount` makes ejection impossible; keep it above that and
  below the point where the cluster loses capacity.
* `healthy-panic-threshold` is the last line of defence against ejecting the whole fleet; do not set
  it to 0 unless you want aggressive ejection.

### 5.3 Breaker

* Keep `minimum-requests` high enough that a single failed request cannot trip a low-volume cluster
  (20 is a good default for >10 rps).
* `open-millis` should exceed the client retry horizon; otherwise clients see a second failure wave.
* Half-open permits control the probe blast radius: 1–3 for most services.

### 5.4 Timeouts and retries

* `timeout-millis` should be ≥ 2× the backend p99; it is a per-attempt budget, not a queue budget.
* Retries are only for failures that prove no response was produced. Add `HTTP_5XX` only for
  idempotent routes where the backend is known to be side-effect-free on failure.
* The retry budget (`retry-token-ratio` × successes) is the amplifier limit; lowering it to 0.1 makes
  retries rare, raising it increases tail protection at the cost of load.

### 5.5 Priority

* `low-priority-factor` 0.5 means low-priority traffic can use at most half of the route budget.
* `high-priority-bonus` 1.25 lets interactive traffic borrow 25 % above the limit; keep it modest so
  the cluster is not pushed past its measured capacity.
* Clients opt in with `x-tenedos-priority: low|high|default`.

### 5.6 Mirroring

* Start at 1–5 % and watch `tenedos_mirror_decisions_total{result="dropped"}`.
* Point `mirror-cluster` at a dedicated shadow deployment; it must not share the primary's capacity.
* Mirroring only applies to forwarded attempts; shed requests are not mirrored.
* The queue is bounded (512). Drops are expected under burst and are not an error.

### 5.7 HTTP/3

* For high bandwidth-delay products, raise `initial-max-data` and
  `initial-max-stream-data`; the defaults are conservative for local demos.
* `initial-max-streams-bidirectional` bounds concurrent requests per QUIC connection; 1024 matches
  the HTTP/2 `maxConcurrentStreams` setting.
* Keep the UDP port equal to the TCP port so `Alt-Svc: h3=":port"` is correct.

## 6. Incident playbooks

| Symptom | Likely cause | First checks | Action |
|---|---|---|---|
| `503` with `x-tenedos-shed: cluster_concurrency` | cluster at its adaptive limit | `tenedos_cluster_limit`, backend latency, CPU | expected under overload; scale backends or raise max-limit only if backends are healthy |
| `503` with `circuit_open` | error rate above threshold | `tenedos_attempt_failures_total`, backend logs | fix the backend; the breaker closes after half-open successes |
| `503` with `no_healthy_endpoints` | all hosts ejected/unhealthy | `/admin/state`, health checks | restore hosts with `/admin/clusters/{id}/endpoints/{e}/restore` after fixing, or wait for probes |
| `502` with `x-tenedos-error: connect_failure` | backend unreachable | DNS/port, firewall, `ss` | fix connectivity; retries may already have moved traffic |
| `504` with `x-tenedos-error: timeout` | slow backend | backend p99, thread pools | raise `timeout-millis` or fix the backend; check limit is not too high |
| No H3 listener | native QUIC unavailable or port busy | proxy log (`HTTP/3 disabled`), `ss -lun` | install natives/change port; H1/H2 keep working |
| TLS handshake failures | wrong keystore/alias/password | proxy log, `curl -vk` | fix `tenedos.tls.*`, restart; QUIC requires TLS 1.3 |
| Startup fails with `cannot start ... frontend` | port in use | `ss -ltn`, `ss -lun` | change ports or stop the conflicting process |
| Memory grows with large requests | aggregation of large bodies | `max-body-bytes`, request sizes | lower the limit; clients should use streaming endpoints (roadmap) |
| Admin 404/connection refused | Tomcat port conflict or failed startup | process log | change `server.port`, check startup exception |

### 6.1 Triage sequence

1. `curl -s localhost:24081/actuator/health | jq` — is any cluster usable?
2. `curl -s localhost:24081/admin/state | jq '.clusters[] | {id, limit: .limiter.limit, inflight: .limiter.inFlight, ejected: .ejectedHosts, circuit: .circuit.state}'`
3. Check `tenedos_shed_total` by reason and `tenedos_attempt_failures_total` by kind.
4. Compare backend p99 with `tenedos_cluster_limit`: if the limit collapsed and latency is high, the
   proxy is doing its job — fix capacity.
5. If a host is ejected and the backend is healthy, verify the health endpoint and probe settings
   before forcing a restore.

## 7. Live controls

```bash
# inspect
curl -s localhost:24081/admin/state | jq
curl -s localhost:24081/admin/clusters | jq
curl -s localhost:24081/admin/routes | jq
curl -s localhost:24081/admin/mirror | jq

# force the adaptive limit (it will re-adapt from new samples)
curl -s -X POST 'localhost:24081/admin/clusters/orders/limit?limit=32'

# force the breaker
curl -s -X POST localhost:24081/admin/clusters/orders/breaker/open
curl -s -X POST localhost:24081/admin/clusters/orders/breaker/close

# eject / restore a host
curl -s -X POST localhost:24081/admin/clusters/orders/endpoints/orders-1/eject
curl -s -X POST localhost:24081/admin/clusters/orders/endpoints/orders-1/restore

# change mirror sampling
curl -s -X POST 'localhost:24081/admin/routes/orders-http/mirror?percentage=5'
```

Use forced limits only for incident mitigation; the adaptive loop will overwrite them on the next
samples. Forced breaker close is safe only after the upstream error cause is fixed.

## 8. Metrics and alert recipes

| Metric | Meaning |
|---|---|
| `tenedos_requests_total{route,protocol,status,shed}` | request outcomes |
| `tenedos_request_latency_seconds` | end-to-end attempt latency |
| `tenedos_shed_total{route,reason}` | shed decisions by reason |
| `tenedos_attempt_failures_total{cluster,endpoint,kind}` | transport/app failures |
| `tenedos_endpoint_ejections_total`, `tenedos_endpoint_recoveries_total` | host lifecycle |
| `tenedos_breaker_transitions_total` | breaker state changes |
| `tenedos_cluster_limit`, `tenedos_cluster_inflight`, `tenedos_cluster_ejected`, `tenedos_cluster_breaker`, `tenedos_cluster_failure_rate` | live cluster gauges |
| `tenedos_mirror_decisions_total{result}` | shadow dispatch/drop |
| `tenedos_retries_total`, `tenedos_retry_denied_total` | retry behaviour |

```promql
# shedding is happening (expected during overload)
sum(rate(tenedos_shed_total[5m])) / clamp_min(sum(rate(tenedos_requests_total[5m])), 1) > 0.05

# adaptive limit collapsed relative to its recent max
tenedos_cluster_limit < 0.3 * max_over_time(tenedos_cluster_limit[30m])

# a host has been ejected for a while
sum by (cluster) (tenedos_cluster_ejected) > 0

# circuit open
tenedos_cluster_breaker > 0.5

# p99 attempt latency
histogram_quantile(0.99,
  sum by (le, route) (rate(tenedos_request_latency_seconds_bucket[5m])))

# failures by kind (top)
topk(5, sum by (cluster, kind) (rate(tenedos_attempt_failures_total[10m])))
```

Suggested alerts:

* `SheddingHigh`: shed ratio > 5 % for 10 min.
* `LimitCollapsed`: limit below 30 % of its 30 min max for 5 min.
* `HostEjected`: any cluster reports ejected hosts for 10 min.
* `CircuitOpen`: breaker open > 2 min.
* `LatencyBudgetBurn`: p99 > route timeout × 0.8 for 5 min.
* `MirrorDropSpike`: `result="dropped"` rate > 1/s for 10 min.

## 9. TLS and key rotation

```bash
keytool -genkeypair -alias tenedos -keyalg RSA -keysize 2048 -validity 3650 \
  -storetype PKCS12 -keystore /etc/tenedos/keystore.p12 -storepass "$PASS" \
  -dname 'CN=proxy.example.com, O=example' \
  -ext 'SAN=dns:proxy.example.com,ip:10.0.0.10'
```

Point `tenedos.tls.keystore` at the file (`file:/etc/tenedos/keystore.p12`), set the password from a
secret, and restart. QUIC requires TLS 1.3; RSA 2048 and ECDSA P-256 are both fine. Certificate
reload without restart is on the roadmap (0.2).

## 10. Production readiness checklist

- [ ] Replace the demo keystore and password; never ship `changeit`.
- [ ] Bind the admin port to a private interface or firewall it.
- [ ] Put an authenticating proxy in front of `/admin/**` until 0.2 lands.
- [ ] Set `timeout-millis`, retry policy and limits from measured backend behaviour.
- [ ] Configure `max-body-bytes` for the largest legitimate body.
- [ ] Enable Prometheus scraping and the alerts above.
- [ ] Verify `Alt-Svc` and UDP reachability if HTTP/3 is required.
- [ ] Load test both healthy and degraded scenarios; compare with `docs/RESULTS.md`.
- [ ] Decide whether the instance count requires a shared capacity dashboard (state is per instance).
- [ ] Document the runbook location and on-call escalation in your own operations manual.
