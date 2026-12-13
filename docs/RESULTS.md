# Results — captured chaos run

Environment: JDK 25.0.5.1 (BellSoft), Spring Boot 4.2.0, Netty 4.1.122.Final,
HTTP/3 incubator 0.0.30.Final, grpc-java 1.86.0, 8 vCPU, loopback topology.

Reproduce:

```bash
mvn -DskipTests package
scripts/run-demo.sh
scripts/chaos-demo.sh     # the output below
```

`orders-1` and `orders-2` are two instances of the demo service behind the `orders` cluster
(Gradient2, initial limit 12, min 4, max 128). The `orders-http` route mirrors 10 % of traffic to a
separate `shadow` backend. Both backends expose `/admin/faults` for latency and failure injection.

## Steps 1–5: degradation, shift, collapse, priority shedding

```
=== 1. baseline: 10 sequential requests ==
200 200 200 200 200 200 200 200 200 200
  instance distribution:
    orders-1    orders-1    orders-1    orders-1    orders-1    orders-1
=== 2. orders-1 starts answering in 1200ms (it is slow, not dead) ==
{"delayMillis":1200,"failureRate":0.0,"failureStatus":503}
  global: limit=512 inflight=0
  cluster orders: limit=76 inflight=0 shortRtt=3.11ms longRtt=3.11ms breaker=CLOSED ejected=0/2
    orders-1   inflight=0 ewma=    11.1ms ejected=False probes=0 ejections=0 reqs=15 fails=0
    orders-2   inflight=0 ewma=   185.7ms ejected=False probes=0 ejections=0 reqs=1 fails=0
  route orders-http: attempts=16 sheds=0 retries=0 mirrored=3

=== 3. orders-1 is slow: P2C + adaptive limit shift traffic to orders-2 ==
        40 200
  cluster orders: limit=86 inflight=0 shortRtt=3.71ms longRtt=3.11ms breaker=CLOSED ejected=0/2
    orders-1   inflight=0 ewma=   595.9ms ejected=False probes=0 ejections=0 reqs=18 fails=0
    orders-2   inflight=0 ewma=     7.3ms ejected=False probes=0 ejections=0 reqs=38 fails=0
  route orders-http: attempts=56 sheds=0 retries=0 mirrored=5

=== 4. orders-2 also becomes slow: the adaptive limit collapses and sheds ==
{"delayMillis":1200,"failureRate":0.0,"failureStatus":503}
        64 200
        86 503
  elapsed: 3s
  cluster orders: limit=4 inflight=0 shortRtt=1203.65ms longRtt=3.11ms breaker=CLOSED ejected=0/2
    orders-1   inflight=0 ewma=  1208.5ms ejected=False probes=0 ejections=0 reqs=50 fails=0
    orders-2   inflight=0 ewma=  1206.7ms ejected=False probes=0 ejections=0 reqs=70 fails=0
  route orders-http: attempts=206 sheds=86 retries=0 mirrored=11

=== 5. low-priority traffic is shed first while the cluster is saturated ==
        4 200
       36 503
  cluster orders: limit=4 inflight=0 shortRtt=1204.31ms longRtt=3.11ms breaker=CLOSED ejected=0/2
  route orders-http: attempts=246 sheds=122 retries=0 mirrored=11
```

What this shows:

* **Step 3** — one slow host does not poison the cluster: P2C + EWMA moved traffic to `orders-2`
  (38 vs 18 requests), 40/40 requests succeeded, and the adaptive limit stayed above 80 because the
  cluster still had healthy capacity.
* **Step 4** — once *both* hosts answer in 1200 ms, `shortRtt` (1203 ms) is ~390× the no-load baseline
  (3.11 ms). Gradient2 multiplies by 0.9/0.95 on every completion until the limit hits the floor of
  **4**. With 60-way concurrency, **86 of 150** requests were shed in ~3 s instead of queueing for
  minutes. The `elapsed` number is the point: the proxy fails fast.
* **Step 5** — with the limit at 4, low-priority traffic is capped at `floor(4 × 0.5) = 2`, so
  **36 of 40** low-priority requests were shed while the cluster stayed saturated.

## Steps 6–9: recovery, ejection, mirroring

```
=== 6. heal both backends: limit climbs again ==
        30 200
  cluster orders: limit=49 inflight=0 shortRtt=3.33ms longRtt=3.11ms breaker=CLOSED ejected=0/2
    orders-1   inflight=0 ewma=   260.8ms ejected=False probes=0 ejections=0 reqs=59 fails=0
  route orders-http: attempts=276 sheds=122 retries=0 mirrored=14

=== 7. hard failures on orders-1 (failureRate=1.0) -> outlier ejection ==
{"delayMillis":0,"failureRate":1.0,"failureStatus":503}
        97 200
         3 503
  cluster orders: limit=44 inflight=0 shortRtt=3.48ms longRtt=3.27ms breaker=CLOSED ejected=1/2
    orders-1   inflight=0 ewma=   260.8ms ejected=True  probes=0 ejections=1 reqs=62 fails=3
    orders-2   inflight=0 ewma=     7.3ms ejected=False probes=0 ejections=0 reqs=192 fails=0
  route orders-http: attempts=376 sheds=122 retries=0 mirrored=21

=== 8. heal orders-1; active health checks drive probe-based recovery ==
{"delayMillis":0,"failureRate":0.0,"failureStatus":503}
200 200 200 200 200 200 200 200
  cluster orders: limit=41 inflight=0 shortRtt=2.86ms longRtt=2.86ms breaker=CLOSED ejected=0/2
    orders-1   inflight=0 ewma=   260.8ms ejected=False probes=0 ejections=1 reqs=62 fails=3
    orders-2   inflight=0 ewma=     4.1ms ejected=False probes=0 ejections=0 reqs=200 fails=0
  route orders-http: attempts=384 sheds=122 retries=0 mirrored=21

=== 9. mirrored traffic seen by the shadow backend ==
{"shadowRequests":21,"instance":"shadow","totalRequests":27}
```

What this shows:

* **Step 6** — after healing, the limit climbs from 4 to **49** within 30 requests (additive
  `queueSize` growth), all requests succeed, and `shortRtt` is back to ~3 ms.
* **Step 7** — `orders-1` starts failing 100 % of its API calls. Three consecutive 5xx (demo
  threshold) trigger **ejection**; only 3 failed requests reached clients before the host was removed,
  the remaining 97/100 succeeded on `orders-2`. `ejected=1/2` respects `maxEjectionPercent` and the
  panic threshold still leaves a selectable host.
* **Step 8** — after the 5 s base ejection expires, the host enters probing; the **active health
  checks** count as successful probes, so three checks later it is fully restored
  (`ejected=false`), without requiring user traffic to be gambled on it.
* **Step 9** — 21 of 27 requests seen by the shadow backend carry `x-tenedos-shadow`; these are the
  mirrored copies of the ~262 forwarded requests (122 of 384 attempts were shed, mirroring only
  applies to forwarded traffic). Shadow traffic never influenced any of the results above.

## Transport smoke checks

```
HTTP/1.1 200 OK
x-tenedos-endpoint: orders-2
x-tenedos-attempt: 1
alt-svc: h3=":24443"; ma=86400
h2: 2 200
```

HTTP/3 is exercised by `Http3TransportIntegrationTest` (a real Netty QUIC client): 200 with body from
the stub backend, `x-tenedos-endpoint` metadata, and 404 routing — all over UDP, through the same
`HttpProxyHandler` used by H1/H2.

The integration suites also prove: `503` + `x-tenedos-shed` + `Retry-After` on saturation, retry host
exclusion (`no_healthy_endpoints` after excluding the only failing host), forced circuit-open shedding,
and `RESOURCE_EXHAUSTED` for gRPC.
