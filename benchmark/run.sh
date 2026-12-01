#!/usr/bin/env bash
# HTTP/1.1 matrix with identical bare handlers and hey workload.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PLUMERIA_ROOT="${PLUMERIA_ROOT:-$ROOT/../plumeria}"
JOLT="${JOLT:-jolt}"
HEY="${HEY:-hey}"
SERVERS="${SERVERS:-undertow jetty capra plumeria jolt-http}"
UNDERTOW_PORT="${UNDERTOW_PORT:-8080}"
PLUMERIA_PORT="${PLUMERIA_PORT:-8081}"
JETTY_PORT="${JETTY_PORT:-8082}"
CAPRA_PORT="${CAPRA_PORT:-8086}"
JOLT_HTTP_PORT="${JOLT_HTTP_PORT:-8084}"
C_LIST="${C_LIST:-10 100}"
MODES="${MODES:-plain ka}"
N="${N:-20000}"
WARMUP_N="${WARMUP_N:-2000}"
HEY_TIMEOUT="${HEY_TIMEOUT:-90s}"
SETTLE="${SETTLE:-1}"
SETTLE_TW="${SETTLE_TW:-500}"
SETTLE_MAX="${SETTLE_MAX:-90}"

for name in $SERVERS; do
  case "$name" in
    undertow|jetty|capra|plumeria|jolt-http) ;;
    *) echo "unknown server: $name" >&2; exit 2;;
  esac
done
for mode in $MODES; do
  case "$mode" in
    plain|ka) ;;
    *) echo "unknown mode: $mode" >&2; exit 2;;
  esac
done
for tool in cmp curl ss timeout; do
  command -v "$tool" >/dev/null || { echo "missing $tool" >&2; exit 2; }
done
command -v "$HEY" >/dev/null || { echo "missing HEY=$HEY" >&2; exit 2; }
if [[ " $SERVERS " == *" undertow "* || " $SERVERS " == *" jetty "* || " $SERVERS " == *" capra "* ]]; then
  command -v clojure >/dev/null || { echo "missing clojure" >&2; exit 2; }
fi
if [[ " $SERVERS " == *" plumeria "* || " $SERVERS " == *" jolt-http "* ]]; then
  command -v "$JOLT" >/dev/null || { echo "missing JOLT=$JOLT" >&2; exit 2; }
fi
if [[ " $SERVERS " == *" undertow "* || " $SERVERS " == *" jetty "* || " $SERVERS " == *" plumeria "* ]]; then
  [[ -f "$PLUMERIA_ROOT/benchmark/run.sh" ]] || {
    echo "PLUMERIA_ROOT is not a Plumeria checkout: $PLUMERIA_ROOT" >&2; exit 2;
  }
fi

port_for() {
  case "$1" in
    undertow) echo "$UNDERTOW_PORT";;
    jetty) echo "$JETTY_PORT";;
    capra) echo "$CAPRA_PORT";;
    plumeria) echo "$PLUMERIA_PORT";;
    jolt-http) echo "$JOLT_HTTP_PORT";;
  esac
}
for name in $SERVERS; do
  port="$(port_for "$name")"
  if [[ -n "$(ss -H -lnt "( sport = :$port )")" ]]; then
    echo "port $port ($name) already has a listener; refusing to run" >&2
    exit 2
  fi
done

LOG_DIR="$(mktemp -d "${TMPDIR:-/tmp}/jolt-http-bench.XXXXXX")"
declare -a started_pids=() ports=()
cleanup() {
  local pid
  for pid in "${started_pids[@]}"; do kill "$pid" 2>/dev/null || true; done
  for pid in "${started_pids[@]}"; do wait "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT INT TERM

start_server() {
  local name="$1" port log pid
  port="$(port_for "$name")"
  log="$LOG_DIR/$name.log"
  case "$name" in
    undertow) (cd "$PLUMERIA_ROOT/benchmark/minimal-ring-undertow" && exec env PORT="$port" clojure -M:run) >"$log" 2>&1 & ;;
    jetty) (cd "$PLUMERIA_ROOT/benchmark/minimal-ring-jetty" && exec env PORT="$port" clojure -M:run) >"$log" 2>&1 & ;;
    capra) (cd "$ROOT/benchmark/minimal-ring-capra" && exec env PORT="$port" clojure -M:run) >"$log" 2>&1 & ;;
    plumeria) (cd "$PLUMERIA_ROOT" && exec env PORT="$port" JOLT_PWD="$PLUMERIA_ROOT" JOLT_QUIET=1 "$JOLT" -m bench-server) >"$log" 2>&1 & ;;
    jolt-http) (cd "$ROOT" && exec env PORT="$port" JOLT_PWD="$ROOT" JOLT_QUIET=1 "$JOLT" -M:bench) >"$log" 2>&1 & ;;
  esac
  pid="$!"
  started_pids+=("$pid")
  ports+=("$port")
  for _ in $(seq 1 60); do
    if curl -fsS -m 1 "http://127.0.0.1:$port/plaintext" >/dev/null 2>&1; then
      echo "$name up on :$port (log: $log)" >&2
      return 0
    fi
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 1
  done
  echo "$name failed to start; log follows:" >&2
  cat "$log" >&2
  exit 1
}
for name in $SERVERS; do start_server "$name"; done

preflight() {
  local name="$1" port path expected type result status got_type body_file
  port="$(port_for "$name")"
  for path in /plaintext /json; do
    case "$path" in
      /plaintext) expected='Hello, World!'; type='text/plain';;
      /json) expected='{"message":"Hello, World!"}'; type='application/json';;
    esac
    body_file="$LOG_DIR/preflight-$name-${path#/}.body"
    result="$(curl -sS --http1.1 -m 5 -o "$body_file" -w '%{http_code}\n%{content_type}' "http://127.0.0.1:$port$path")"
    status="$(head -n 1 <<<"$result")"
    got_type="$(tail -n 1 <<<"$result")"
    if [[ "$status" != 200 || "$got_type" != "$type" ]] || ! printf '%s' "$expected" | cmp -s - "$body_file"; then
      echo "$name $path preflight failed: status=$status type=$got_type body=$(cat "$body_file")" >&2
      exit 1
    fi
  done
}
for name in $SERVERS; do preflight "$name"; done

time_wait_count() { ss -Htan state time-wait 2>/dev/null | wc -l | tr -d ' '; }
settle() {
  local i tw=0
  [[ "$SETTLE" == 1 ]] || return 0
  for i in $(seq 1 "$SETTLE_MAX"); do
    tw="$(time_wait_count)"
    [[ "$tw" -le "$SETTLE_TW" ]] && return 0
    sleep 1
  done
  echo "TIME_WAIT still $tw after ${SETTLE_MAX}s" >&2
}

failed_cells=0
run_cell() {
  local name="$1" mode="$2" c="$3" path="$4" port out rc=0 rps p50 p99 max ok total
  local -a flags=(-n "$N" -c "$c")
  port="$(port_for "$name")"
  [[ "$mode" == plain ]] && flags+=(-disable-keepalive)
  settle
  out="$(timeout "$HEY_TIMEOUT" "$HEY" "${flags[@]}" "http://127.0.0.1:$port$path" 2>&1)" || rc=$?
  if [[ "$rc" -ne 0 ]]; then
    printf '%-18s %-5s c=%-4s INCOMPLETE (hey exit %s; log: %s/%s.log)\n' "$name" "$mode" "$c" "$rc" "$LOG_DIR" "$name"
    echo "$out" >&2
    failed_cells=$((failed_cells + 1))
    return
  fi
  rps="$(awk '$1=="Requests/sec:"{print $2}' <<<"$out")"
  p50="$(awk '$1=="50%%"{printf "%.3f",1000*$3}' <<<"$out")"
  p99="$(awk '$1=="99%%"{printf "%.3f",1000*$3}' <<<"$out")"
  max="$(awk '$1=="Slowest:"{printf "%.3f",1000*$2}' <<<"$out")"
  ok="$(awk '$1=="[200]"{print $2}' <<<"$out")"
  total="$(awk '$1 ~ /^\[[0-9]+\]$/{n+=$2} END{print n+0}' <<<"$out")"
  printf '%-18s %-5s c=%-4s %10s req/s  p50=%-7sms p99=%-7sms max=%-7sms 200=%s/%s statuses=%s\n' \
    "$name" "$mode" "$c" "$rps" "$p50" "$p99" "$max" "${ok:-0}" "$N" "$total"
  if [[ -z "$rps" || -z "$p50" || -z "$p99" || "$ok" != "$N" || "$total" != "$N" ]]; then
    failed_cells=$((failed_cells + 1))
    echo "$out" >&2
  fi
}

for port in "${ports[@]}"; do
  "$HEY" -n "$WARMUP_N" -c 10 "http://127.0.0.1:$port/plaintext" >/dev/null 2>&1 || true
done
printf '%-18s %-5s %-8s %12s\n' SERVER MODE CONC REQ/S
for c in $C_LIST; do
  for mode in $MODES; do
    for name in $SERVERS; do run_cell "$name" "$mode" "$c" /plaintext; done
  done
done
if [[ -n "${JSON:-}" ]]; then
  echo '--- /json ---'
  for c in $C_LIST; do
    for name in $SERVERS; do run_cell "$name" plain "$c" /json; done
  done
fi
if [[ "$failed_cells" -ne 0 ]]; then
  echo "$failed_cells benchmark cell(s) failed; server logs: $LOG_DIR" >&2
  exit 1
fi
