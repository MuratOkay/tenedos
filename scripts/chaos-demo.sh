#!/usr/bin/env bash
# Demonstrates the gap this proxy closes: a backend that slows down (not dies) under burst
# traffic. Run after scripts/run-demo.sh.
set -uo pipefail

PROXY="${PROXY:-https://localhost:24443}"
ADMIN="${ADMIN:-http://127.0.0.1:24081}"
ORDERS1="${ORDERS1:-http://127.0.0.1:24001}"
ORDERS2="${ORDERS2:-http://127.0.0.1:24002}"
SHADOW="${SHADOW:-http://127.0.0.1:24010}"

c() { curl -sk --max-time 30 "$@"; }
code() { c -o /dev/null -w '%{http_code}' "$@"; }

state() {
  c "$ADMIN/admin/state" > /tmp/tenedos-state.json
  python3 - <<'PY'
import json
s = json.load(open('/tmp/tenedos-state.json'))
print(f"  global: limit={s['globalLimiter']['limit']} inflight={s['globalLimiter']['inFlight']}")
for c in s["clusters"]:
    if c["id"] not in ("orders",):
        continue
    lim = c["limiter"]
    print(f"  cluster {c['id']}: limit={lim['limit']} inflight={lim['inFlight']} "
          f"shortRtt={lim['shortRttMillis']}ms longRtt={lim['longRttMillis']}ms "
          f"breaker={c['circuit']['state']} ejected={c['ejectedHosts']}/{len(c['endpoints'])}")
    for e in c["endpoints"]:
        o = e["outlier"]
        print(f"    {e['id']:10s} inflight={e['inFlight']} ewma={e['ewmaRttMillis']:8.1f}ms "
              f"ejected={str(o['ejected']):5s} probes={o['probeInFlight']} "
              f"ejections={o['ejectionCount']} reqs={e['requests']} fails={e['failures']}")
for r in s["routes"]:
    print(f"  route {r['id']}: attempts={r['attempts']} sheds={r['sheds']} "
          f"retries={r['retries']} mirrored={r['mirrored']}")
PY
}

burst() {
  local n="$1" concurrency="$2" priority="${3:-}"
  local tmp; tmp="$(mktemp)"
  local args=()
  if [[ -n "$priority" ]]; then
    args=(-H "x-tenedos-priority: $priority")
  fi
  for i in $(seq 1 "$n"); do
    (
      printf '%s\n' "$(code "${args[@]}" "$PROXY/api/orders/$i")" >> "$tmp"
    ) &
    while (( $(jobs -rp | wc -l) >= concurrency )); do
      wait -n 2>/dev/null || true
    done
  done
  wait
  sort "$tmp" | uniq -c | sed 's/^/  /'
  rm -f "$tmp"
}

echo "=== 1. baseline: 10 sequential requests =="
for i in $(seq 1 10); do printf '%s ' "$(code "$PROXY/api/orders/$i")"; done
echo
echo "  instance distribution:"
for i in $(seq 1 6); do
  c "$PROXY/api/orders/$i" | sed -E 's/.*"instance":"([^"]+)".*/    \1/'
done

echo
echo "=== 2. orders-1 starts answering in 1200ms (it is slow, not dead) ==="
c -X POST "$ORDERS1/admin/faults?delayMs=1200" ; echo
state

echo
echo "=== 3. orders-1 is slow: P2C + adaptive limit shift traffic to orders-2 ==="
burst 40 20
state

echo
echo "=== 4. orders-2 also becomes slow: the adaptive limit collapses and sheds ==="
c -X POST "$ORDERS2/admin/faults?delayMs=1200" ; echo
START=$(date +%s)
burst 150 60
END=$(date +%s)
echo "  elapsed: $((END - START))s"
state

echo
echo "=== 5. low-priority traffic is shed first while the cluster is saturated ==="
burst 40 40 low
state

echo
echo "=== 6. heal both backends: limit climbs again ==="
c -X DELETE "$ORDERS1/admin/faults" > /dev/null
c -X DELETE "$ORDERS2/admin/faults" > /dev/null
sleep 3
burst 30 10
state

echo
echo "=== 7. hard failures on orders-1 (failureRate=1.0) -> outlier ejection ==="
c -X POST "$ORDERS1/admin/faults?delayMs=0&failureRate=1.0" ; echo
burst 100 20
state

echo
echo "=== 8. heal orders-1; active health checks drive probe-based recovery ==="
c -X DELETE "$ORDERS1/admin/faults" ; echo
sleep 16
for i in $(seq 1 8); do printf '%s ' "$(code "$PROXY/api/orders/$i")"; done
echo
state

echo
echo "=== 9. mirrored traffic seen by the shadow backend ==="
c "$SHADOW/shadow/stats"; echo
echo
echo "Dashboard: $ADMIN/   (HTTP/3 is exercised by Http3TransportIntegrationTest)"
