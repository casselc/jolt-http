# Plumeria comparison

This benchmark adds jolt-http and Capra on the JVM to the bare `/plaintext` and `/json` comparison
in [Plumeria's benchmark](https://github.com/jlt-commons/plumeria/tree/main/benchmark).
The handler in `bench_server.clj` has the same route dispatch, status, content
types, and fixed bodies as the Capra, Undertow and Jetty references. It adds no
middleware. It does not cover Plumeria-only TLS, gzip, static-file, or large
transfer cells.

From this repository, with a Plumeria checkout and `jolt`, `clojure`, `hey`,
`cmp`, `curl`, `timeout`, and `ss` on `PATH`:

```sh
PLUMERIA_ROOT=../plumeria benchmark/run.sh
```

The five servers are launched and measured in one run using HTTP/1.1. The
ApacheBench client in Plumeria's original runner sends HTTP/1.0, which
jolt-http explicitly rejects with 505, so its numbers **cannot be compared
directly** with this `hey` matrix. The baseline here used Plumeria commit
`94ce10709644ffa89bff85019d66455d8e8abfd9`. This runner preserves Plumeria's
`N=20000`, `C_LIST="10 100"`, 2,000 request warmup per server, and plain versus
keep-alive `/plaintext` cells. `plain` disables connection reuse; `ka` uses
HTTP/1.1 persistent connections. `MODES=ka` runs only the persistent-connection
cells, useful for repeat measurements without connection-close traffic. Set
`JSON=1` to add plain `/json` cells. Set
`SERVERS="jolt-http"` to run only this server, or
`N=2000 C_LIST=10 SETTLE=0` for a short smoke run. Ports are 8080
(Undertow), 8081 (Plumeria), 8082 (Jetty), 8084 (jolt-http), and 8086
(Capra); each can be
overridden by its corresponding `*_PORT` variable. `JOLT` and `HEY` select the
executables. `HEY_TIMEOUT=90s` caps each measured cell. The runner refuses
occupied ports and stops only processes it started.

`WARMUP_N=2000` controls the warmup requests per server. The default follows
Plumeria's benchmark; use a larger value such as `WARMUP_N=20000` when
comparing JVM servers after JIT warmup. Apply the same value to every server
and repeat the matrix to check run-to-run variation.

For jolt-http only, `HANDLER_DISPATCH=fiber` selects the opt-in dedicated
handler fiber pool; `POOL_SIZE=32` sets its carrier count (or the default
handler executor size). Keep the mode and pool size fixed across comparisons.
On this host the fiber mode helped the 10-connection cell but reduced
throughput at 100 connections, so it is not the benchmark default.

Capra is the separate `benchmark/minimal-ring-capra` Clojure CLI project,
pinned to `dev.weavejester/capra` 0.1.4. Run it alone with
`SERVERS=capra benchmark/run.sh`. It requires a JVM with virtual threads
(Java 21 or newer).

The runner first checks the exact status, content type, and body of both
endpoints on every server. Each timed cell requires exactly `N` HTTP 200
responses; incomplete requests, other statuses, or client errors make the run
fail. The table reports `hey` requests/second and p50/p99/max latency in
milliseconds. Rows from one run are comparable with each other; they are
affected by machine load, Jolt runtime configuration, client limits, and JVM
startup or warmup. Run repeated matrices on an otherwise idle host before
drawing performance conclusions.

## HTTP layer in isolation

`micro.clj` repeatedly parses and answers a `hey`-shaped keep-alive
`/plaintext` request against a socket that discards writes. It includes the
HTTP parser, handler and serializer, while excluding TCP, the kernel, and
network scheduling:

```sh
jolt -A:bench -m micro 100000
```

It warms up once, then prints five nanoseconds-per-request samples. Compare
variants in separate processes and report the median. This is useful for
finding small HTTP-layer changes that loopback throughput noise can hide.

## Large-file response

To measure the file body path separately from the tiny `/plaintext` response,
start the file handler with an existing file and check its bytes before load:

```sh
python3 -c 'from pathlib import Path; Path("/tmp/jolt-file-1m.bin").write_bytes(bytes(range(256)) * 4096)'
BENCH_FILE=/tmp/jolt-file-1m.bin PORT=8087 jolt -A:bench -m file-server
```

In another terminal, compare `sha256sum /tmp/jolt-file-1m.bin` with
`curl -fsS http://127.0.0.1:8087/file | sha256sum`, then run
`hey -n 1000 -c 10 http://127.0.0.1:8087/file` (and `-c 100`). The handler
returns the same ordinary Ring `java.io.File` response on every request.
Compare variants in alternating fresh server processes; this workload moves
1 GiB per 1,024 requests and is sensitive to page-cache and host load.

## Slow-request exemplars and CPU stacks

For a diagnostic run of the same bare handler, start the opt-in timing server
on a spare port:

```sh
PORT=8087 TIMING_SAMPLE_EVERY=1 TIMING_THRESHOLD_MS=10 \
  TCP_WRITE_DIAGNOSTICS=1 \
  TIMING_LOG=/tmp/jolt-http-timing.edn \
  PROFILE_FOLDED=/tmp/jolt-http-cpu.folded \
  jolt -A:bench -m timing-server
```

In another terminal, use the same HTTP/1.1 client settings as the comparison,
for example `hey -n 20000 -c 100 http://127.0.0.1:8087/plaintext`. Stop the
server normally to print recorder counts, including dropped exemplars, and to
write the optional folded CPU stack file. Each line of `TIMING_LOG` is one EDN
event written by the dedicated reporter worker; a full fixed-size queue drops
an event without blocking the request. `TIMING_SAMPLE_EVERY=1` is needed to
observe every p99 request, but its ordered write markers have a measurable cost.
Run a no-timing baseline before interpreting rates.

`TCP_WRITE_DIAGNOSTICS=1` enables jolt-tcp's opt-in per-response write timing.
An exemplar then carries `:write-diagnostics` with queue wait, native write,
and callback scheduling durations. When omitted, the older zero-byte barrier
still records the aggregate write-callback interval. A marker can be unavailable
if another response segment overlaps on the same socket; that exemplar falls
back to the barrier.

`PROFILE_FOLDED` is optional. Its stacks are aggregate CPU samples from Jolt's
profiler, not stacks associated with any exemplar or blocked fiber. `hey -o csv`
records individual client latencies but does not assign distinct request IDs,
so its rows cannot be joined to server events under concurrent keep-alive
traffic. A client sending a unique `X-Request-ID` per request can join against
an event's `:client-request-id` field.

## Parked-wait workload

`sleep.sh` runs a separate Ring handler that sleeps inside each request, then
returns a two-byte HTTP response. It compares the default fixed handler
executor, opt-in fiber dispatch, Plumeria, Capra/JVM, Jetty/JVM, and
Undertow/JVM at the same concurrency and delay. Jolt's
`Thread/sleep` parks a fiber without holding its carrier; on the fixed executor
it occupies one handler thread. This workload tests admission and scheduling
under waiting work, not plaintext CPU throughput.

```sh
JOLT=/path/to/jolt HEY=/path/to/hey \
  DISPATCH_LIST="executor fiber plumeria capra jetty undertow" \
  SLEEP_LIST=500 C_LIST="10 100" DURATION=15s \
  benchmark/sleep.sh
```

The defaults use a 500 ms sleep, concurrency 10 and 100, both dispatch modes,
and a 10-second measurement per cell. Each server configuration starts in a
fresh process, gets two warmup requests per client worker, and uses HTTP/1.1
keep-alive for the timed interval. The script writes the full `hey` output and
server log under a temporary directory printed at startup. Use a longer
`DURATION` for stable p99 estimates; `hey` omits its p99 row when a short run
has too few responses. At 500 ms, the rough capacity ceiling is
`min(concurrency, runnable handler capacity) / 0.5` requests per second.
Repeat configurations in alternating order when comparing small differences.
`plumeria`, `jetty`, and `undertow` use the local Plumeria checkout at
`PLUMERIA_ROOT` (by default `../plumeria`); JVM targets also need `clojure`.
`capra` uses this repository's JVM benchmark project. `POOL_SIZE` sets the
jolt-http handler pool or carrier count and Plumeria's carrier count; the JVM
adapters use their own defaults. Every target runs the same status, content
type, two-byte body, and `Thread/sleep` delay. Their HTTP framing may differ.

One local Jolt 0.8.32 / Java 21 run at 500 ms, with 32 jolt-http handlers or
carriers, 15-second measurements, and every response successful:

| Target | 10 clients, requests/s | 100 clients, requests/s | 100 clients, p50 | 100 clients, p99 |
| --- | ---: | ---: | ---: | ---: |
| jolt-http executor | 19.9 | 62.2 | 1502 ms | 2003 ms |
| jolt-http fibers | 19.9 | 198.6 | 502 ms | 523 ms |
| Plumeria | 19.9 | 199.2 | 501 ms | 508 ms |
| Capra/JVM | 19.9 | 199.3 | 501 ms | 511 ms |
| Jetty/JVM | 19.9 | 90.9 | 1009 ms | 2002 ms |
| Undertow/JVM | 19.9 | 62.1 | 1503 ms | 2006 ms |

A reversed-order 10-second run reproduced the 100-client split: 198–199
requests/s for jolt-http fibers, Plumeria and Capra; about 90 for Jetty; and
about 61 for jolt-http's fixed executor and Undertow. At 10 clients all six
targets were near the 20 requests/s delay ceiling. These results measure
admission under parked work; they do not predict tiny plaintext throughput.
