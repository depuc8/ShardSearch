#!/usr/bin/env bash
# Runs a ShardSearch cluster as local JVM processes: S shards x R replicas + a broker.
#
#   scripts/local-cluster.sh up   [INDEX_ROOT] [REPLICAS]   # INDEX_ROOT holds shard-0..shard-(S-1)
#   scripts/local-cluster.sh down
#   scripts/local-cluster.sh status
#   scripts/local-cluster.sh kill-replica SHARD REPLICA     # SIGKILL one replica (failure drills)
#
# Shard s replica r listens on 7000 + 10*s + r; the broker on $BROKER_PORT (default 8080).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
RUN="${RUN_DIR:-$ROOT/.cluster}"
BROKER_PORT="${BROKER_PORT:-8080}"
SHARD_HEAP="${SHARD_HEAP:-1g}"
BROKER_HEAP="${BROKER_HEAP:-512m}"
SHARD_JAR="$ROOT/shard/target/shardsearch-shard.jar"
BROKER_JAR="$ROOT/broker/target/shardsearch-broker.jar"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

port() { echo $((7000 + 10 * $1 + $2)); }

wait_ready() { # file, seconds
  for _ in $(seq 1 "$2"); do grep -q READY "$1" 2>/dev/null && return 0; sleep 1; done
  echo "timed out waiting for $1"; tail -20 "$1"; return 1
}

up() {
  local index="${1:-$ROOT/data/index}" replicas="${2:-2}"
  [[ -f "$SHARD_JAR" && -f "$BROKER_JAR" ]] || (cd "$ROOT" && ./mvnw -q package -DskipTests)
  mkdir -p "$RUN"
  local shards; shards=$(find "$index" -maxdepth 1 -name 'shard-*' -type d | wc -l)
  [[ "$shards" -gt 0 ]] || { echo "no shard-N directories in $index (run scripts/index-local.sh)"; exit 1; }
  local spec=""
  for ((s = 0; s < shards; s++)); do
    local group=""
    for ((r = 0; r < replicas; r++)); do
      local p; p=$(port $s $r)
      "$JAVA" -Xmx"$SHARD_HEAP" -jar "$SHARD_JAR" --index "$index/shard-$s" --port "$p" \
        --replica-id "shard$s-r$r" ${SHARD_ARGS:-} > "$RUN/shard-$s-$r.log" 2>&1 &
      echo $! > "$RUN/shard-$s-$r.pid"
      group+="${group:+,}localhost:$p"
    done
    spec+="${spec:+;}$group"
  done
  for ((s = 0; s < shards; s++)); do for ((r = 0; r < replicas; r++)); do
    wait_ready "$RUN/shard-$s-$r.log" 120; done; done
  "$JAVA" -Xmx"$BROKER_HEAP" -jar "$BROKER_JAR" --port "$BROKER_PORT" --shards "$spec" ${BROKER_ARGS:-} \
    > "$RUN/broker.log" 2>&1 &
  echo $! > "$RUN/broker.pid"
  wait_ready "$RUN/broker.log" 60
  grep -h READY "$RUN"/*.log
  echo "search UI: http://localhost:$BROKER_PORT/"
}

down() {
  shopt -s nullglob
  for f in "$RUN"/*.pid; do kill "$(cat "$f")" 2>/dev/null || true; rm -f "$f"; done
  echo "stopped"
}

status() {
  shopt -s nullglob
  for f in "$RUN"/*.pid; do
    local name; name=$(basename "$f" .pid)
    if kill -0 "$(cat "$f")" 2>/dev/null; then echo "$name: running"; else echo "$name: dead"; fi
  done
  curl -s "localhost:$BROKER_PORT/api/health" || true; echo
}

kill_replica() {
  local f="$RUN/shard-$1-$2.pid"
  kill -9 "$(cat "$f")" && rm -f "$f" && echo "killed shard $1 replica $2"
}

case "${1:-}" in
  up) shift; up "$@" ;;
  down) down ;;
  status) status ;;
  kill-replica) kill_replica "$2" "$3" ;;
  *) sed -n '2,10p' "$0"; exit 2 ;;
esac
