#!/usr/bin/env bash
# Fixed-duration HTTP/1.1 wait workload. One server process per configuration.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PLUMERIA_ROOT="${PLUMERIA_ROOT:-$ROOT/../plumeria}"
JOLT="${JOLT:-jolt}"
HEY="${HEY:-hey}"
PORT="${PORT:-8087}"
SLEEP_LIST="${SLEEP_LIST:-500}"
DISPATCH_LIST="${DISPATCH_LIST:-executor fiber}"
C_LIST="${C_LIST:-10 100}"
DURATION="${DURATION:-10s}"
POOL_SIZE="${POOL_SIZE:-32}"
WARMUP_MULT="${WARMUP_MULT:-2}"
LOG_DIR="$(mktemp -d "${TMPDIR:-/tmp}/jolt-http-sleep.XXXXXX")"
server_pid=""

cleanup() {
  if [[ -n "$server_pid" ]]; then
    kill "$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
    server_pid=""
  fi
}
trap cleanup EXIT INT TERM

for tool in "$JOLT" "$HEY" curl ss rg; do
  command -v "$tool" >/dev/null || { echo "missing tool: $tool" >&2; exit 2; }
done
if [[ " $DISPATCH_LIST " == *" capra "* || " $DISPATCH_LIST " == *" jetty "* ||
      " $DISPATCH_LIST " == *" undertow "* ]]; then
  command -v clojure >/dev/null || { echo "missing tool: clojure" >&2; exit 2; }
fi
if [[ -n "$(ss -H -lnt "( sport = :$PORT )")" ]]; then
  echo "port $PORT already has a listener" >&2
  exit 2
fi

echo "logs: $LOG_DIR" >&2
printf '%-9s %7s %5s %11s %10s %10s %12s\n' TARGET SLEEP C REQ/S P50-MS P99-MS RESPONSES
for dispatch in $DISPATCH_LIST; do
  case "$dispatch" in
    executor|fiber) ;;
    plumeria)
      [[ -f "$PLUMERIA_ROOT/deps.edn" ]] || {
        echo "PLUMERIA_ROOT is not a Plumeria checkout: $PLUMERIA_ROOT" >&2
        exit 2
      } ;;
    capra) ;;
    jetty|undertow)
      [[ -f "$PLUMERIA_ROOT/benchmark/minimal-ring-$dispatch/deps.edn" ]] || {
        echo "missing Plumeria $dispatch benchmark project: $PLUMERIA_ROOT" >&2
        exit 2
      } ;;
    *) echo "invalid dispatch: $dispatch" >&2; exit 2;;
  esac
  for sleep_ms in $SLEEP_LIST; do
    [[ "$sleep_ms" =~ ^[0-9]+$ ]] || { echo "invalid SLEEP_LIST value: $sleep_ms" >&2; exit 2; }
    log="$LOG_DIR/server-$dispatch-$sleep_ms.log"
    if [[ "$dispatch" == plumeria ]]; then
      (cd "$PLUMERIA_ROOT" && exec env PORT="$PORT" SLEEP_MS="$sleep_ms" \
        POOL_SIZE="$POOL_SIZE" JOLT_PWD="$PLUMERIA_ROOT" JOLT_QUIET=1 \
        "$JOLT" "$ROOT/benchmark/sleep_plumeria.clj") >"$log" 2>&1 &
    elif [[ "$dispatch" == capra ]]; then
      (cd "$ROOT/benchmark/minimal-ring-capra" && exec env PORT="$PORT" \
        SLEEP_MS="$sleep_ms" ADAPTER="$dispatch" \
        clojure -M "$ROOT/benchmark/sleep_jvm.clj") >"$log" 2>&1 &
    elif [[ "$dispatch" == jetty || "$dispatch" == undertow ]]; then
      (cd "$PLUMERIA_ROOT/benchmark/minimal-ring-$dispatch" && \
        exec env PORT="$PORT" SLEEP_MS="$sleep_ms" ADAPTER="$dispatch" \
        clojure -M "$ROOT/benchmark/sleep_jvm.clj") >"$log" 2>&1 &
    else
      (cd "$ROOT" && exec env PORT="$PORT" SLEEP_MS="$sleep_ms" \
        POOL_SIZE="$POOL_SIZE" HANDLER_DISPATCH="$dispatch" \
        JOLT_PWD="$ROOT" JOLT_QUIET=1 "$JOLT" -A:bench -m sleep-server) >"$log" 2>&1 &
    fi
    server_pid=$!
    ready=0
    for _ in $(seq 1 60); do
      if curl -fsS -m 3 "http://127.0.0.1:$PORT/" >/dev/null 2>&1; then ready=1; break; fi
      if ! kill -0 "$server_pid" 2>/dev/null; then break; fi
      sleep 1
    done
    if [[ "$ready" != 1 ]]; then
      echo "server failed: $log" >&2
      cat "$log" >&2
      exit 1
    fi
    for c in $C_LIST; do
      [[ "$c" =~ ^[1-9][0-9]*$ ]] || { echo "invalid C_LIST value: $c" >&2; exit 2; }
      "$HEY" -n "$((c * WARMUP_MULT))" -c "$c" \
        "http://127.0.0.1:$PORT/" >/dev/null
      out="$LOG_DIR/$dispatch-$sleep_ms-c$c.txt"
      "$HEY" -z "$DURATION" -c "$c" \
        "http://127.0.0.1:$PORT/" >"$out"
      rps="$(awk '$1=="Requests/sec:"{print $2}' "$out")"
      p50="$(awk '$1=="50%%"{printf "%.3f",1000*$3}' "$out")"
      p99="$(awk '$1=="99%%"{printf "%.3f",1000*$3}' "$out")"
      # hey omits its 99th percentile row for very short, low-volume runs.
      p99="${p99:--}"
      ok="$(awk '$1=="[200]"{print $2}' "$out")"
      total="$(awk '$1 ~ /^\[[0-9]+\]$/{n+=$2} END{print n+0}' "$out")"
      printf '%-9s %7s %5s %11s %10s %10s %7s/%-4s\n' \
        "$dispatch" "$sleep_ms" "$c" "$rps" "$p50" "$p99" "${ok:-0}" "$total"
      if [[ -z "$rps" || -z "$p50" || "$total" == 0 || "$ok" != "$total" ]] ||
         rg -q '^Error distribution:' "$out"; then
        echo "incomplete or failed cell: $out" >&2
        exit 1
      fi
    done
    cleanup
  done
done
