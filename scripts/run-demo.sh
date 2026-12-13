#!/usr/bin/env bash
# Starts the demo topology: two order backends, a shadow backend and the proxy.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOGS="$ROOT/target/demo-logs"
PROXY_JAR="$ROOT/tenedos-server/target/tenedos-server-0.1.0-SNAPSHOT.jar"
DEMO_JAR="$ROOT/tenedos-demo/target/tenedos-demo-0.1.0-SNAPSHOT.jar"

if [[ ! -f "$PROXY_JAR" || ! -f "$DEMO_JAR" ]]; then
  echo "building jars..."
  (cd "$ROOT" && mvn -q -DskipTests package)
fi

mkdir -p "$LOGS"
: > "$LOGS/pids"

start() {
  local name="$1"; shift
  nohup java "$@" > "$LOGS/$name.log" 2>&1 &
  echo "$!" >> "$LOGS/pids"
  echo "started $name (pid $!)"
}

start orders-1 -jar "$DEMO_JAR" --server.port=24001 --demo.instance=orders-1 --demo.grpc-port=24100
start orders-2 -jar "$DEMO_JAR" --server.port=24002 --demo.instance=orders-2 --demo.grpc-port=24101
start shadow    -jar "$DEMO_JAR" --server.port=24010 --demo.instance=shadow   --demo.grpc-enabled=false
sleep 2
start proxy     -jar "$PROXY_JAR"

echo -n "waiting for the proxy admin API"
for _ in $(seq 1 60); do
  if curl -sf http://127.0.0.1:24081/actuator/health > /dev/null; then
    echo " ready"
    break
  fi
  echo -n "."
  sleep 1
done

cat <<'EOF'

--------------------------------------------------------------
  HTTP/1.1 + HTTP/2 : https://localhost:24443  (self-signed)
  HTTP/3 (QUIC)     : https://localhost:24443 over UDP (h3)
  gRPC (h2c)        : localhost:9090
  Admin API         : http://localhost:24081/admin/state
  Dashboard         : http://localhost:24081/
  Prometheus        : http://localhost:24081/actuator/prometheus
  Backends          : orders-1 :24001, orders-2 :24002, shadow :24010
  Backend faults    : POST http://127.0.0.1:24001/admin/faults?delayMs=1200
--------------------------------------------------------------
Stop with scripts/stop-demo.sh
EOF
