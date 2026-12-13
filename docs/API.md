# API reference

## 1. Entry points

| Surface | Scheme / protocol | Default |
|---|---|---|
| HTTP proxy | `https` — HTTP/1.1 or HTTP/2 (ALPN) | `:24443` |
| HTTP/3 proxy | `https` over QUIC (ALPN `h3`) | `:24443/udp` |
| gRPC proxy | `http` (h2c) | `:24090` |
| Admin / Actuator | `http` | `:24081` |

The proxy is transparent for status codes, headers (except hop-by-hop) and bodies. It adds routing
and decision metadata but does not transform payloads.

## 2. Request headers understood by the proxy

| Header | Values | Meaning |
|---|---|---|
| `x-tenedos-priority` | `low`, `default`, `high` | admission priority (default `default`) |
| `x-tenedos-mirror` | `true/false`, `1/0`, `on/off`, `force`, `none` | force or suppress mirroring for this request |
| `x-request-id` | any string | correlation id; generated (UUID) when absent and echoed in the response |
| `Host` / `:authority` | host[:port] | used for route host matching (port ignored) |

Headers added upstream:

| Header | Value |
|---|---|
| `x-forwarded-proto` | `https` |
| `x-forwarded-host` | original `Host` |
| `x-forwarded-for` | client IP appended to any existing value |
| `x-request-id` | correlation id |
| `x-tenedos-attempt` | attempt number (1-based) |
| `x-tenedos-shadow: true` | only on mirrored requests |

Hop-by-hop headers (`connection`, `keep-alive`, `proxy-*`, `te`, `trailer`, `transfer-encoding`,
`upgrade`, `host`, `content-length`, `expect`) are never forwarded. Internal `x-tenedos-*` request
headers are stripped from the upstream request except the shadow marker added by the mirror path.

## 3. Response headers added by the proxy

| Header | When | Meaning |
|---|---|---|
| `x-tenedos-endpoint` | forwarded response | endpoint that served the request |
| `x-tenedos-attempt` | forwarded response | attempt number (retries increment it) |
| `x-request-id` | always | correlation id |
| `x-tenedos-shed` | shed response | reason in lower case (see below) |
| `x-tenedos-error` | upstream transport failure | failure kind (`connect_failure`, `timeout`, `protocol_error`) |
| `retry-after: 1` | shed response | suggested retry delay in seconds |
| `alt-svc: h3=":24443"; ma=86400` | HTTP response when H3 is enabled | advertises HTTP/3 |
| `x-tenedos-route` | shed response | matched route id |

## 4. HTTP status semantics

| Status | Condition | Body |
|---|---|---|
| original | forwarded response | upstream body, streamed |
| `404` | no route matches host + path | `no route for <path>` (text) |
| `502` | connect failure / protocol error from upstream | `{"error":"upstream_unavailable"}` |
| `504` | upstream timeout or route deadline exceeded | `{"error":"upstream_unavailable"}` |
| `503` | shed by admission | `{"error":"load_shed","reason":"...","message":"..."}` |

### 4.1 Shed reasons

| `reason` | HTTP | gRPC | Meaning |
|---|---|---|---|
| `route_concurrency` | 503 | `RESOURCE_EXHAUSTED` | route's static budget is full |
| `cluster_concurrency` | 503 | `RESOURCE_EXHAUSTED` | adaptive cluster limit reached |
| `global_concurrency` | 503 | `RESOURCE_EXHAUSTED` | process-wide guard reached |
| `low_priority_shed` | 503 | `RESOURCE_EXHAUSTED` | low-priority ceiling reached |
| `circuit_open` | 503 | `UNAVAILABLE` | breaker open |
| `no_healthy_endpoints` | 503 | `UNAVAILABLE` | every endpoint ejected/unavailable |
| `no_cluster` | 500 | `INTERNAL` | route references a missing cluster (config bug) |

Example shed response:

```http
HTTP/1.1 503 Service Unavailable
content-type: application/json; charset=utf-8
retry-after: 1
x-tenedos-shed: cluster_concurrency
x-tenedos-route: orders-http
content-length: 104

{"error":"load_shed","reason":"cluster_concurrency","message":"adaptive cluster limit reached"}
```

## 5. gRPC semantics

* The proxy is schema-less: any `/package.Service/Method` is forwarded, unary or streaming.
* Request metadata is forwarded (binary `-bin` keys included). `grpc-timeout` is converted to an
  upstream deadline using `min(grpc-timeout, route timeout)`; it is not forwarded as a header.
* Upstream `Status` and trailers are passed through unchanged.
* Shedding closes the call with `RESOURCE_EXHAUSTED` or `UNAVAILABLE` and the reason in the status
  description.
* `x-tenedos-priority` and `x-request-id` are read from initial metadata.

Status mapping used for feedback (not visible to the client):

| Upstream status | Classified as |
|---|---|
| `OK` | success |
| `UNAVAILABLE` | connect failure |
| `DEADLINE_EXCEEDED` | timeout |
| `RESOURCE_EXHAUSTED` | overload (breaker failure, no ejection) |
| `CANCELLED` | aborted, no judgement |
| `INVALID_ARGUMENT`, `NOT_FOUND`, `ALREADY_EXISTS`, `PERMISSION_DENIED`, `UNAUTHENTICATED`, `FAILED_PRECONDITION`, `OUT_OF_RANGE`, `UNIMPLEMENTED` | client error (no ejection) |
| anything else | server error (5xx semantics) |

## 6. Admin REST API

All endpoints are under `/admin` on the control port. Responses are JSON. Unknown ids return `404`
or `400` with `{"error":"..."}`.

| Method | Path | Description |
|---|---|---|
| `GET` | `/admin/state` | full `EngineSnapshot` (see §8) |
| `GET` | `/admin/routes` | route snapshots only |
| `GET` | `/admin/clusters` | cluster snapshots only |
| `GET` | `/admin/mirror` | mirror configuration plus sent/dropped counters |
| `POST` | `/admin/routes/{routeId}/mirror?percentage=N` | change sampling (0–100, live) |
| `POST` | `/admin/clusters/{clusterId}/limit?limit=N` | force the adaptive limit |
| `POST` | `/admin/clusters/{clusterId}/breaker/open\|close` | force breaker state |
| `POST` | `/admin/clusters/{clusterId}/endpoints/{endpointId}/eject\|restore` | force/clear ejection |

Examples:

```bash
curl -s localhost:24081/admin/state | jq
curl -s -X POST 'localhost:24081/admin/routes/orders-http/mirror?percentage=25'
curl -s -X POST 'localhost:24081/admin/clusters/orders/limit?limit=16'
curl -s -X POST localhost:24081/admin/clusters/orders/breaker/open
curl -s -X POST localhost:24081/admin/clusters/orders/endpoints/orders-1/eject
```

Actuator endpoints (same port):

* `/actuator/health` — overall + per-cluster details
* `/actuator/prometheus` — metrics
* `/actuator/metrics` — Micrometer browser

## 7. Metrics catalog

Micrometer names use dots; Prometheus exposes them with underscores. Counters end in `_total`.

| Micrometer name | Prometheus | Type | Labels |
|---|---|---|---|
| `tenedos.requests.started` | `tenedos_requests_started_total` | counter | `route`, `protocol`, `priority` |
| `tenedos.requests` | `tenedos_requests_total` | counter | `route`, `protocol`, `status`, `shed` |
| `tenedos.request.latency` | `tenedos_request_latency_seconds` | timer | `route`, `protocol`, `status` |
| `tenedos.shed` | `tenedos_shed_total` | counter | `route`, `reason` |
| `tenedos.attempt.failures` | `tenedos_attempt_failures_total` | counter | `cluster`, `endpoint`, `kind` |
| `tenedos.endpoint.ejections` | `tenedos_endpoint_ejections_total` | counter | `cluster`, `endpoint` |
| `tenedos.endpoint.recoveries` | `tenedos_endpoint_recoveries_total` | counter | `cluster`, `endpoint` |
| `tenedos.endpoint.ejection.duration` | `tenedos_endpoint_ejection_duration_seconds` | summary | `cluster`, `endpoint` |
| `tenedos.breaker.transitions` | `tenedos_breaker_transitions_total` | counter | `cluster`, `from`, `to` |
| `tenedos.limiter.changes` | `tenedos_limiter_changes_total` | counter | `limiter`, `algorithm`, `direction` |
| `tenedos.mirror.decisions` | `tenedos_mirror_decisions_total` | counter | `route`, `cluster`, `result` |
| `tenedos.retries` | `tenedos_retries_total` | counter | `route`, `attempt` |
| `tenedos.retry.denied` | `tenedos_retry_denied_total` | counter | `route`, `reason` |
| `tenedos.cluster.limit` | `tenedos_cluster_limit` | gauge | `cluster` |
| `tenedos.cluster.inflight` | `tenedos_cluster_inflight` | gauge | `cluster` |
| `tenedos.cluster.ejected` | `tenedos_cluster_ejected` | gauge | `cluster` |
| `tenedos.cluster.breaker` | `tenedos_cluster_breaker` | gauge | `cluster` (0 closed, 1 open, 2 half-open) |
| `tenedos.cluster.failure_rate` | `tenedos_cluster_failure_rate` | gauge | `cluster` |
| `tenedos.route.inflight` | `tenedos_route_inflight` | gauge | `route` |

## 8. Snapshot schema

`GET /admin/state` returns `EngineSnapshot`:

```json
{
  "timestampMillis": 1797175303033,
  "globalLimiter": { "name": "global", "algorithm": "static", "limit": 512,
                     "inFlight": 0, "shortRttMillis": 0.0, "longRttMillis": 0.0, "samples": 0 },
  "routes": [
    { "id": "orders-http", "cluster": "orders", "match": "*/",
      "maxConcurrency": 256,
      "limiter": { "name": "route:orders-http", "algorithm": "static", "limit": 256,
                   "inFlight": 0, "shortRttMillis": 0.0, "longRttMillis": 0.0, "samples": 0 },
      "attempts": 384, "sheds": 122, "retries": 0, "mirrored": 21 }
  ],
  "clusters": [
    { "id": "orders", "strategy": "p2c",
      "limiter": { "name": "cluster:orders", "algorithm": "gradient2", "limit": 41,
                   "inFlight": 0, "shortRttMillis": 2.86, "longRttMillis": 2.86, "samples": 384 },
      "circuit": { "name": "orders", "state": "CLOSED", "failureRate": 0.0,
                   "requestsInWindow": 20, "trips": 0, "openRemainingMillis": 0 },
      "ejectedHosts": 0,
      "endpoints": [
        { "id": "orders-1", "uri": "http://127.0.0.1:24001", "healthy": true,
          "inFlight": 0, "ewmaRttMillis": 260.8, "requests": 62, "failures": 3,
          "outlier": { "endpointId": "orders-1", "ejected": false, "probing": false,
                       "ejectedUntilNanos": 0, "ejectionCount": 0,
                       "consecutiveFailures": 0, "ejections": 1, "probeInFlight": 0 } }
      ] }
  ]
}
```

| Field | Meaning |
|---|---|
| `route.match` | `host/prefix` (`*` = any host) |
| `route.attempts/sheds/retries/mirrored` | lifetime counters for the route runtime |
| `limiter.shortRttMillis/longRttMillis` | window minima (0 until samples arrive) |
| `circuit.requestsInWindow` | outcomes recorded in the breaker window |
| `endpoint.ewmaRttMillis` | exponentially weighted RTT |
| `outlier.ejectedUntilNanos` | monotonic deadline (informational) |
| `outlier.probing` | host is in probe phase after ejection expiry |

## 9. End-to-end examples

```bash
# HTTP/2 through the proxy
curl -sk --http2 -D - https://localhost:24443/api/orders/42

# low priority request (shed first under pressure)
curl -sk -H 'x-tenedos-priority: low' https://localhost:24443/api/orders/42

# force mirroring for a single request
curl -sk -H 'x-tenedos-mirror: true' https://localhost:24443/api/orders/42

# inspect the shadow backend's counters
curl -s http://localhost:24010/shadow/stats
```
