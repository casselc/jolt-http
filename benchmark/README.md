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
