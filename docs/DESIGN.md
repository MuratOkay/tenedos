# Design notes

## 1. The problem

A reverse proxy that only knows *up* or *down* is blind to the most common failure mode in a
service mesh: a backend that stays up but gets slow. Requests keep arriving, in-flight work
accumulates, latency climbs, clients time out and retry, and the retry storm takes down the rest of
the fleet. Static concurrency limits cannot fix this because the correct limit depends on the
backend's current service time, not on a number someone picked at deploy time.

`tenedos` closes that loop per cluster:

```
 latency samples ──► adaptive limit ──► admission (shed) ──► host selection ──► attempt
        ▲                                                                         │
        └────────────────────────── outcome + RTT ◄───────────────────────────────┘
```

Three independent feedback loops observe every attempt:

1. **Adaptive concurrency limiter** — bounds in-flight requests from RTT and errors.
2. **Outlier detector** — removes hosts that fail repeatedly (with backoff and safety valves).
3. **Circuit breaker** — stops calling a cluster whose error rate is untenable.

A fourth, non-feedback mechanism — **traffic mirroring** — lets you send a sampled copy of live
traffic to a shadow deployment without touching the primary path.

## 2. Request lifecycle and permit invariants

`AdaptiveEngine.begin(ProxyRequest)` is the only entry point used by all transports. Admission runs
in this exact order, so that a rejection never leaves a permit behind:

| Step | Rejection | Shed reason |
|---|---|---|
| 1. Route match (host + longest path prefix) | 404 | — |
| 2. Cluster circuit breaker `tryAcquire` | 503 / `UNAVAILABLE` | `CIRCUIT_OPEN` |
| 3. Route static budget with priority ceiling | 503 | `ROUTE_CONCURRENCY` / `LOW_PRIORITY_SHED` |
| 4. Global proxy guard | 503 | `GLOBAL_CONCURRENCY` |
| 5. Adaptive cluster limiter | 503 | `CLUSTER_CONCURRENCY` |
| 6. Endpoint selection (outlier-aware P2C) | 503 | `NO_HEALTHY_ENDPOINTS` |

The engine returns an `Attempt`, which owns every acquired permit:

* `complete(status, rtt)` — releases all permits, feeds success/failure signals to limiter, breaker,
  outlier detector, endpoint EWMA and the retry budget.
* `fail(kind, rtt)` — same, for transport-level failures with no response.
* `close()` — releases permits without a judgement (client disconnect).
* `retry(kind)` — creates a **new** attempt that excludes the failed host; the old attempt is already
  finalized.

All three terminal methods are idempotent (`AtomicBoolean`), because callbacks can race with
cancellation. The circuit breaker's `Permit` correlates half-open accounting, so a request admitted
before a trip cannot consume a half-open slot when it completes later.

## 3. Gradient2 adaptive concurrency

Each cluster owns a `Gradient2Limiter`. Two RTT windows are maintained:

* **short window** (1 s) → `shortRtt = min(samples)` — the latency we are causing right now.
* **long window** (10 s) → `rttNoLoad = min(samples)` — the latency when the queue is empty.

On every completed attempt:

```
didDrop        ⇒ limit ← limit × 0.9                     (explicit overload / error)
shortRtt > 2 × rttNoLoad
               ⇒ limit ← limit × 0.95                    (latency inflation, no error yet)
otherwise:
   gradient    = clamp(rttNoLoad / shortRtt, 0.5, 1.0)
   limit ← limit × gradient + queueSize                  (queueSize = 4)
limit ← clamp(limit, minLimit, maxLimit)
```

Why a *minimum*-based baseline works: if the queue is empty, at least some requests see no queueing
regardless of burstiness, so the minimum converges on service time. When in-flight work is too high,
every sample is inflated and `shortRtt ≫ rttNoLoad`, which drives the gradient down. The additive
`queueSize` term is what makes the loop recover: idle clusters grow by 4 per completion until
latency starts to inflate again.

Implementation details that matter:

* The limit is stored as a fractional accumulator (`double`) but exposed as `int`; the rounding never
  accumulates drift because the accumulator, not the rounded value, is fed forward.
* Windows are time-based ring buffers (`SlidingTimeWindow`) with eviction on insertion and on read.
  If the long window expires (idle period), the baseline is reset to the short-window minimum instead
  of comparing against a stale low-water mark.
* `tryAcquire(ceiling)` exists for priority shaping: the ceiling can exceed the current limit (within
  `maxLimit`), which is how high-priority traffic borrows capacity.

`AimdLimiter` (`limit += 1/limit` per success, `limit × 0.9` per error) and `StaticLimiter` share the
same base class, so they are interchangeable in configuration and in tests.

### Why one limiter per cluster, not per host

The limit answers "how much concurrent work can this service absorb?", which is a cluster property.
Host-level unfairness is handled earlier, by latency-aware host selection, and host-level failure by
outlier ejection. Shrinking a cluster limit because *one* host is slow would penalise the healthy
capacity that can still serve traffic — the opposite of what the proxy is for.

## 4. Outlier detection

The detector keeps three independent consecutive-failure counters per host:

| Failure | Counter | Typical trigger |
|---|---|---|
| any 5xx | `consecutive5xx` | application errors |
| 502/503/504 | `consecutiveGateway` | gateway failures |
| connect error / timeout / protocol error | `consecutiveLocal` | host is unreachable or hanging |

A success resets **all** counters (including a probe success). When a threshold is crossed, ejection
is attempted:

```
duration = min(baseEjection × ejectionCount, maxEjection)
ejectedUntil = now + duration
```

Two guards run before the ejection is applied:

* `maxEjectionPercent` — never eject more than this share of the cluster.
* `healthyPanicThreshold` — never let the selectable share fall below this threshold.

If either guard refuses, the host stays in rotation and keeps failing; the cap is a deliberate
availability trade-off (one bad host is better than an empty cluster).

When the ejection expires, the host enters a **probing** state: at most `maxProbeConcurrency` (default
1) requests may be in flight, and `successfulProbesToRecover` (default 3) successes restore it fully
(ejection backoff counter reset). Failures during probing re-eject immediately with a doubled
duration.

Because a host with a stale, high EWMA is unlikely to be selected by P2C, **active health checks act
as the probe**: every successful `/health` call on a probing host counts as a recovery success, and a
failed health check re-ejects. This is why recovery is observable in the demo even under
latency-aware load balancing.

`HTTP_429` and 4xx never count towards ejection: rate limiting is an overload signal for the limiter,
and client errors say nothing about host health.

## 5. Circuit breaker

The breaker is per cluster and count-window based:

```
CLOSED   : record outcomes; trip when window is full and failureRate ≥ threshold
OPEN     : reject everything for openDuration
HALF_OPEN: allow at most halfOpenPermits concurrent probes;
           a failure re-opens, halfOpenSuccessesToClose successes close the circuit
```

Every acquisition returns a `Permit` that remembers whether it was issued by `HALF_OPEN`. Completions
of requests admitted before a trip are ignored (`state != CLOSED`), so late results cannot corrupt
half-open accounting — a subtle bug that naive implementations usually have.

The breaker counts 5xx and 429 as failures; connect failures are recorded through `Attempt.fail`, and
4xx are successes (the service is alive).

## 6. Load balancing

`P2C` (default) samples two selectable endpoints and compares:

```
score = (inFlight + 1) / weight
```

On a tie, **unknown latency is preferred** (exploration), then the lower EWMA RTT wins. The
exploration rule matters: without it, a host that never receives traffic can never be measured, and a
recovered host with a stale slow EWMA would be starved forever. (The chaos run surfaced exactly this
bug; the fix is covered by `powerOfTwoChoicesShouldExploreEndpointsWithUnknownLatency`.)

Selection skips hosts that the outlier detector considers unavailable. If *no* host is selectable, the
cluster is in panic mode: the health flag is ignored (an ejected host is known-bad, an unprobed one is
merely unknown), and the request either succeeds or sheds with `NO_HEALTHY_ENDPOINTS`.

Alternative strategies: `round_robin`, `random`, `least_response_time` (`ewma × (inFlight+1)`).

## 7. Priority, deadlines and retries

Admission ceilings are derived from the route budget and the request priority
(`x-tenedos-priority: low|default|high`):

| Priority | Ceiling | Effect |
|---|---|---|
| `low` | `floor(limit × lowPriorityFactor)` (0.5) | shed first when the route is busy |
| `default` | `limit` | normal |
| `high` | `ceil(limit × highPriorityBonus)` (1.25) | may borrow spare capacity |

The global guard applies the low-priority factor too, so background traffic cannot crowd out
interactive traffic proxy-wide.

**Timeouts** are per route (`timeout-millis`). The gRPC frontend also parses the `grpc-timeout` header
and uses the smaller of the two as the upstream deadline; the deadline is propagated to the upstream
call rather than forwarded as a header. HTTP `503` responses carry `Retry-After: 1` and
`x-tenedos-shed: <reason>`; gRPC sheds map to `RESOURCE_EXHAUSTED` (capacity reasons) or `UNAVAILABLE`
(no healthy host / open circuit).

**Retries** are deliberately conservative:

* only idempotent requests (`GET/HEAD/PUT/DELETE/OPTIONS/TRACE`),
* only failure classes that prove the attempt produced no response (`CONNECT_FAILURE`, `TIMEOUT`,
  `PROTOCOL_ERROR`) plus opt-in retryable statuses such as `HTTP_5XX`,
* the failed host is excluded from the retry,
* every retry costs a token from a `RetryBudget` (start 3 tokens, +`tokenRatio` per success, cap
  `maxTokens`), so a broken upstream cannot amplify itself.

If the retry cannot find another host, the transport receives a shed attempt and renders the normal
shed response instead of dereferencing a null endpoint.

## 8. Live traffic mirroring

Mirroring is sampled per route (`mirror-percentage`, or forced/suppressed with
`x-tenedos-mirror: true|false`). The mirror decision is made on the first attempt only. Properties:

* the target is a separate cluster (`mirror-cluster`), selected with the same outlier-aware LB but
  **without** booking in-flight slots or consuming permits;
* dispatch goes through a bounded queue (512) on dedicated threads; when full, the mirror is dropped
  and counted — shadow traffic never backpressures the primary request;
* the mirrored request carries `x-tenedos-shadow: true` and its response is discarded;
* primary response, latency and shed decisions are completely independent of mirroring.

## 9. Transports

### HTTP/1.1 + HTTP/2 (TCP, TLS/ALPN)

```
Socket ─ SslHandler ─ ApplicationProtocolNegotiationHandler
   ├─ h2      ─ Http2FrameCodec ─ Http2MultiplexHandler
   │              └─ per stream: Http2StreamFrameToHttpObjectCodec → HttpObjectAggregator → HttpProxyHandler
   └─ http/1.1 ─ HttpServerCodec → HttpObjectAggregator → HttpProxyHandler
```

One handler implementation serves both protocols because the H2 adapter produces the same
`HttpObject` events as the HTTP/1 codec. `HttpProxyHandler` is stateful, so a new instance is created
per stream/connection.

### HTTP/3 (UDP, QUIC)

```
Datagram ─ QuicServerCodecBuilder ─ Http3ServerConnectionHandler
              └─ per request stream: Http3FrameToHttpObjectCodec → HttpObjectAggregator → HttpProxyHandler
```

The incubator's `Http3FrameToHttpObjectCodec` is the adapter that makes H3 reuse the exact same proxy
handler. Two implementation notes that cost debugging time:

* the **server** connection handler already installs the H3 frame codec and validators on each
  request stream; adding an `Http3RequestStreamInitializer` there installs a *second* codec and
  produces a `ClassCastException` inside `Http3FrameCodec`. The server must use a plain
  `ChannelInitializer` and only add the adapter/aggregator/handler.
* the **client** `Http3.newRequestStream` is the API that expects an `Http3RequestStreamInitializer`
  because it does *not* pre-install codecs. The test client reflects this asymmetry.

The QUIC natives are loaded from the `netty-incubator-codec-native-quic` classifier jars. If the
transport cannot load, the proxy logs an error and keeps serving H1/H2/gRPC instead of failing the
whole process.

### gRPC (h2c)

gRPC cannot be proxied by the HTTP handler (streaming + trailers), so it has its own frontend:

```
NettyServerBuilder ─ fallbackHandlerRegistry(ProxyHandlerRegistry)
    └─ any /service/method ─ GrpcProxyCallHandler ─ ClientCall on a pooled NettyChannel
```

* `HandlerRegistry.lookupMethod` is a catch-all: it builds a BIDI streaming `MethodDescriptor` with
  raw `InputStream` marshallers, so no protobuf schema or generated stubs are required.
* Requests and responses are bridged message-by-message with flow control: downstream `request(1)`
  is only re-issued when the upstream call is ready; upstream `request(1)` is re-issued after each
  response message.
* Each message is copied into a `ByteArrayInputStream` before forwarding, because gRPC only
  guarantees that a message stream is valid for the duration of the callback. Message size is bounded
  by `max-inbound-message-bytes` (4 MiB by default).
* Metadata is forwarded (binary keys included), `grpc-timeout` is converted into a `Deadline`, and
  upstream `Status`/trailers are passed through unchanged.
* Attempt outcomes map onto the shared failure taxonomy: `UNAVAILABLE` → connect failure,
  `DEADLINE_EXCEEDED` → timeout, `RESOURCE_EXHAUSTED` → breaker failure without ejection,
  other errors → 5xx. Cancellation releases permits without blaming the host.

### Upstream

The HTTP upstream is `java.net.http.HttpClient` with a virtual-thread executor, HTTP/1.1,
`connectTimeout`, per-request timeout and streamed response bodies. Hop-by-hop headers are stripped
in both directions; `x-forwarded-*`, `x-request-id` and `x-tenedos-attempt` are added.

Response bodies are pumped on virtual threads: each chunk is written to Netty and the pump waits for
the write future, which gives correct backpressure without ever blocking an event loop.

## 10. Threading model

| Work | Executor |
|---|---|
| H1/H2/H3 I/O, admission, response head | Netty event loops (never blocked) |
| Response body relay | virtual threads (one per active response), waiting on Netty write futures |
| Active health checks | virtual threads, parallel, bounded by the check timeout |
| Shadow traffic | dedicated bounded pool + queue, drop-on-overflow |
| gRPC forwarding | grpc-java executors (shaded Netty) |
| Admin/metrics | Tomcat (servlet) |

## 11. Failure modes and behaviour

| Failure | Detection | Reaction |
|---|---|---|
| Backend slow (no errors) | RTT gradient | limit shrinks; excess requests shed with 503 |
| One slow backend in a healthy cluster | P2C + EWMA | traffic shifts to faster hosts; cluster limit stays high |
| Backend returns 5xx | consecutive counters | host ejected with exponential backoff |
| Backend unreachable | connect failure | outlier ejection + retry on another host (budget-gated) |
| Whole cluster failing | breaker failure rate | circuit opens; requests fail fast without touching it |
| Proxy overloaded | global/route limits | priority-aware shedding, low priority first |
| Slow client | Netty write future | body pump waits; no unbounded memory growth |
| Shadow target down | fire-and-forget send | mirror dropped/counted; primary unaffected |
| Client disconnects mid-response | channel inactive | pumps stop, permits released via `close()` |
| Bad config | startup validation | fail fast (unknown cluster, invalid bounds, empty endpoints) |

## 12. Future work

* per-host adaptive limiters in addition to the cluster limiter (for heterogeneous fleets),
* streaming request bodies (would require an HTTP/2-capable upstream client),
* dynamic route/cluster reload,
* `x-request-id`-correlated retry budgets and hedged requests,
* an HTTP/3 load generator in the repo for reproducible benchmark numbers.
