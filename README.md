# jolt-http

A [Capra][]-style HTTP/1.1 server for **[jolt][]** (Clojure on Chez Scheme). It
layers an incremental HTTP/1.1 parser and a Ring-shaped handler contract over
[jolt-tcp][]'s fiber-aware socket transport.

This is to Capra what jolt-tcp is to teensyp: a native reimplementation of the
adapter over jolt-tcp's owned sockets. It replaces [ring-chez-adapter][], which read
each request into a String, served one request per connection, and always closed.

Supports HTTP/1.1 only: keep-alive, pipelining, chunked request and response
bodies, streaming request bodies, file responses, and async handlers.

Development and pull requests use the permanent [`main`](docs/BRANCHING.md)
integration branch. The branch policy and legacy-ref provenance are documented
for both humans and automation.

[capra]: https://github.com/weavejester/capra
[jolt]: https://github.com/jolt-lang/jolt
[jolt-tcp]: https://github.com/casselc/jolt-tcp
[ring-chez-adapter]: https://github.com/jolt-lang/ring-chez-adapter

## Usage

```clojure
(require '[jolt.http.server :as http])

(defn handler [_request]
  {:status  200
   :headers {"Content-Type" "text/plain; charset=utf-8"}
   :body    "Hello World"})

(def server (http/run-server handler :port 3000))
;; ... later ...
(http/stop-server server)
```

For a small, fixed plaintext or JSON reply sent repeatedly, an opt-in prepared
response snapshots and validates the Ring map once:

```clojure
(def plaintext
  (http/prepare-response
    {:status 200
     :headers {"Content-Type" "text/plain; charset=UTF-8"}
     :body "Hello, World!"}))

(defn handler [_request] plaintext)
```

The prepared value is opaque and meant for a terminal handler. Middleware that
needs to inspect or change the response should use ordinary Ring maps. This
path accepts a fixed String, byte array, or empty body up to 16 KiB; it rejects
streaming, chunked, bodiless statuses, unsafe headers, and mismatched explicit
Content-Length. It snapshots mutable byte arrays and caches complete wire
bytes for the current Date value, with separate keep-alive and close forms.
HEAD requests use the ordinary serializer. The cached bytes remain private
while jolt-tcp writes them. Response validation occurs at preparation time,
so a build-selected response aspect that expects a `sanitize-response` call
per request should use ordinary Ring maps until that aspect contract includes
prepared responses.

Options can be supplied as variadic arguments or as a map. The server also works
with `with-open`.

> **The process will not exit on its own.** jolt-http loads core.async (for
> request body streaming), which starts non-daemon threads. End a `-main` with
> `(System/exit 0)`.

## Handler contract

Ring-shaped. Synchronous by default; pass `:async? true` for 3-arity
`(fn [request respond raise] ...)` handlers.

### Build-selected server instrumentation

The library publishes an inert, provider-neutral aspect manifest at
`META-INF/jolt/aspects/http-server.edn`. Applications may explicitly select a
separate consumer at native-image build time:

```clojure
{:jolt/build
 {:aspects [{:resource "META-INF/jolt/aspects/http-server.edn"
             :provider my.otel.http-server}]}}
```

Its `:http/server` role selects the fixed-arity
`jolt.http.protocol/invoke-handler` entry. The entry owns the normalized Ring
handler and both callbacks for one request, so a `:replace-args-v1` consumer can
wrap `respond` and `raise`. Its companion `:http/server-response` role observes
the result of `sanitize-response`, after jolt-http has replaced invalid status,
header, or framing metadata with the actual safe response. In particular, an
asynchronous handler returning before it invokes either callback does **not**
complete the instrumentation lifecycle. A consumer can keep its request state
open, restore it when a callback runs on another thread, observe the response
jolt-http actually accepted, and finish exactly once after the accepted
callback returns.

The manifest's `0.8.32-port.1` value identifies this aspect contract. It is
not a repository release or commit. The manifest remains inert unless a build
selects a compatible consumer.

This is a **Ring callback lifecycle**, not a socket-delivery lifecycle. The
success callback means the adapter accepted and processed the response; known
length response bytes may still be queued in jolt-tcp, and a peer can disconnect
before they reach the wire. Instrumentation must not describe this seam as
kernel-write, peer-receive, or transport completion. The manifest is inert
unless an application selects a provider and therefore adds no telemetry
dependency or behavior to jolt-http itself.

The request map carries `:request-method`, `:uri`, `:query-string`, `:headers`
(lower-cased, repeated headers joined with commas), `:scheme`, `:protocol`,
`:server-port`, `:server-name`, `:remote-addr` and `:body`.

### Request bodies

By default `:body` remains a `jolt.http.body/RequestBody`, preserving the
existing streaming API:

```clojure
(require '[jolt.http.body :as body])

(defn handler [request]
  {:status 200
   :headers {}
   :body (str "you sent: " (body/body-string (:body request) "UTF-8"))})
```

- `(body-recv body)` — block for the next chunk as a byte-array, `nil` at end.
- `(body-bytes body)` — block for the whole body as one byte-array.
- `(body-string body charset)` — block for the whole body, decoded.

Current Jolt supports `InputStream` proxies. Pass `:input-stream-body? true` to
`run-server` to expose request `:body` as an `InputStream` for Ring middleware,
or call `(body/as-input-stream (:body request))` inside a handler. Read from one
consumer at a time. Closing the stream early releases its bounded channel;
the adapter still parses the request framing before reusing the connection.

Bodies stream: chunks are handed over as they arrive, and a consumer that falls
behind applies backpressure through TCP flow control rather than buffering
without limit.

### Response bodies

`String`, byte-array, `java.io.File`, `java.io.InputStream`, a seq of strings,
or `nil`. Strings, byte arrays and files are sent with a `Content-Length`;
streams and seqs are chunked unless the handler supplies valid framing.
The adapter closes an `InputStream` response body when copying finishes or
fails.

Extend `jolt.http.body/StreamableBody` (the `ring.core.protocols` analogue) to
support your own type:

```clojure
(extend-protocol body/StreamableBody
  MyType
  (write-body-to-sink [this _response sink]
    (let [bs (.getBytes (render this) "UTF-8")]
      (body/sink-write! sink bs 0 (alength bs))
      ;; Long-lived bodies such as SSE must expose each complete event without
      ;; closing the response. This is a no-op for an unbuffered custom Sink.
      (body/sink-flush! sink))))
```

`write-body-to-sink` is synchronous: it must finish producing the body before
returning and must not retain the sink. The adapter closes the sink exactly once
after the call returns; a custom implementation may close it early because
close is idempotent. `:async?` controls Ring handler completion, not body
production. A future asynchronous producer needs an explicit completion and
cancellation SPI rather than retaining this blocking sink.

Each sink write blocks on jolt-tcp's outcome-bearing completion. A native write
failure therefore throws back through `write-body-to-sink`/`respond` and retires
the connection; it cannot strand the producing handler on a success-only
callback. An async handler may catch that exception in the task which called
`respond`.

Note that protocol dispatch on `java.io.File` does not work on jolt (both
`extend-protocol` and `extend` fall through to `Object`), so files are dispatched
by an explicit `instance?` test internally.

## Options

| Key                     | Description                                          | Default     |
|-------------------------|------------------------------------------------------|-------------|
| `:async?`               | Whether to use 3-arity asynchronous Ring handlers    | false       |
| `:control-queue-size`   | The max number of queued control events              | 32          |
| `:error-handler`        | An async Ring handler called on uncaught exceptions  | 500 response|
| `:error-logger`         | A function that takes an exception and logs it       | prints       |
| `:input-stream-body?`   | Expose request bodies as `InputStream` values         | false       |
| `:executor`             | Borrowed executor for handler calls                  | fixed pool  |
| `:handler-dispatch`     | `:executor` or opt-in dedicated `:fiber` pool        | `:executor` |
| `:pool-size`            | Handler executor workers or fiber carriers           | 32          |
| `:port`                 | The port number to listen on                         | 80          |
| `:read-buffer-size`     | Read buffer size; bounds one request/header line     | 8K          |
| `:request-timing`       | Opt-in sampled slow-request phase recorder           | disabled    |
| `:max-header-bytes`     | Maximum aggregate header-section bytes incl. CRLF    | 64K         |
| `:max-header-count`     | Maximum number of request header fields              | 100         |
| `:recv-buffer-size`     | The receive buffer size (i.e. the SO_RCVBUF option)  |             |
| `:remote-addr`          | Optional override for the actual peer address        | peer address|
| `:response-buffer-size` | The size of the buffer used for the response         | 32K         |
| `:reuse-address?`       | The SO_REUSEADDR socket option                       | false       |
| `:server-name`          | Optional override for the actual local address       | local address|
| `:shutdown-executor?`   | Adopt and stop a supplied executor                    | false       |
| `:stream-queue-size`    | Request body chunks buffered before backpressure     | 8           |
| `:write-buffer-size`    | The write buffer size in bytes                       | 128K        |
| `:write-queue-size`     | The maximum number of writes that can be queued      | 64          |

### Slow-request phase timing

To collect sampled slow-request exemplars while investigating tail latency:

```clojure
(http/run-server handler
  :port 3000
  :write-diagnostics? true
  :request-timing {:threshold-ms 10
                   :sample-every 100
                   :queue-size 256
                   :reporter (fn [event] (prn event))})
```

The option is disabled by default. Each selected request records nanosecond
durations for `:parse` (first byte to validated headers), `:dispatch` (through
actual handler entry), `:handler` (through first accepted response),
`:serialize-and-queue` (through the final response buffer enqueue), and
`:write-callback` (through an ordered jolt-tcp completion callback). The event
also carries an ID scoped to this server, method, URI, status, optional
`X-Request-ID` as `:client-request-id`, and total duration. `:write-callback`
includes TCP callback executor scheduling; it does
not prove that the peer received the bytes. A failed write or closed socket may
leave an exemplar unfinished. Malformed requests rejected before Ring dispatch
are outside this recorder's scope.

With `:write-diagnostics? true`, `:write-diagnostics` in each exemplar splits
the final interval into ordered-marker waits, write count and bytes, queued
write wait, native `Socket` write duration, and callback scheduling. The TCP
markers bracket only this response's writes; if a segment is already active on
the socket, or TCP diagnostics are disabled, `:write-diagnostics` is nil and
the recorder uses its older zero-byte write barrier. These are server-side
durations, not client receipt times.

The recorder samples every Nth request (`:sample-every`, default 100), reports
only samples at or above `:threshold-ms` (default 10), and sends events to one
daemon reporter through a fixed `:queue-size` (default 256). Full queues drop
events without blocking requests; `jolt.http.timing/stats` on the returned
server's `:timing-recorder` reports `:seen`, `:selected`, `:offered`,
`:reported`, and `:dropped`. Use `:sample-every 1` to observe *every* request
that crosses the threshold, including a p99 exemplar; this adds ordered TCP
markers (or one zero-byte write barrier when TCP diagnostics are off) per
response and should be measured on the target workload. The recorder and its
worker stop with `http/stop-server`.

#### Optional OTel correlation

The `:otel` alias adds an optional reporter backed by `casselc/otel`; the core
HTTP dependency does not load OTel. Initialize the OTel SDK in your application
and pass one logger from the stable `io.github.casselc/jolt-http.timing` scope:

```clojure
(require '[jolt.http.server :as http]
         '[jolt.http.timing.otel :as slow-otel]
         '[otel.propagation :as propagation]
         '[otel.sdk :as sdk]
         '[otel.trace :as trace])

;; Configure OTLP export with sdk/init! in application startup first.
(def tracer (sdk/tracer "my-service.http"))
(def slow-logger (sdk/logger slow-otel/scope-name))

(defn traced-handler [request]
  (let [parent (propagation/extract-context
                propagation/trace-context (:headers request))]
    (trace/with-span [_ tracer "HTTP request" {:kind :server :parent parent}]
      (slow-otel/capture-current! request)
      (my-ring-handler request))))

(def server
  (http/run-server traced-handler
    :port 3000
    :request-timing {:threshold-ms 20 :sample-every 100
                     :reporter (slow-otel/reporter slow-logger)}))

;; At application shutdown: (http/stop-server server), then (sdk/shutdown!).
```

Run with the `:otel` alias (for example, `jolt -A:otel -m my-service.main`).
`capture-current!` belongs inside the current server span and works in
middleware or a handler. It copies only a validated W3C trace ID, span ID, and
trace flags into the selected request's internal timing trace. The bounded
reporter worker later reconstructs a non-recording span context and emits one
OTel warning log with those exact IDs and the request's completion wall time,
even if the worker runs later. Oscope can show the log in the trace
viewer; its body has the numeric phase breakdown, and its attributes contain
numeric milestones and status. The log omits raw URI, query, request headers,
and `X-Request-ID`. Application code owns SDK initialization, export, and
shutdown. For async Ring handlers, call `capture-current!` while the server
span is current, before handing work to another thread. The existing HTTP
aspect provider could call this hook inside its server-span wrapper once its
manifest and aspect compiler are updated for this HTTP release.

The optional bridge test runs with
`jolt -A:otel:test -m jolt.http.timing-otel-test`. It uses memory exporters and
real loopback requests to check synchronous and asynchronous correlation.

Apache `hey -o csv` supplies individual client latency rows, but hey does not
send a unique ID for each request (`-H` repeats one static value). Under
concurrent keep-alive traffic a CSV row cannot be matched reliably to one
server event by its timestamp alone. Compare distributions or time windows;
use a client that sends a distinct `X-Request-ID` per request when exact
cross-side correlation is required. Jolt's `jolt.profile/sample!` remains a
global CPU sample, so its stacks cannot be assigned to these per-request IDs
and blocked fiber time is absent from CPU samples.

## Conformance and hardening

The adapter validates message syntax strictly rather than guessing, because
nearly every "lenient" HTTP parse is a request-smuggling primitive: it lets a
front-end and a back-end disagree about where one request ends and the next
begins. The following are rejected with a 400 (or 501 where noted):

- `Content-Length` together with `Transfer-Encoding` (RFC 9112 6.3).
- Repeated `Content-Length` with differing values; a non-numeric, signed,
  hex-prefixed, empty, or signed-64-bit-overflowing `Content-Length`.
- A `chunk-size` that is not `1*HEXDIG` — no `+`, `-`, `0x`, `_` or surrounding
  whitespace, and not empty.
- Any `Transfer-Encoding` other than exactly `chunked` (501), including
  `chunked, chunked` and `,chunked`.
- Whitespace between a field name and its colon (RFC 9112 5.1).
- Obsolete line folding, i.e. a header line starting with whitespace (5.2).
- A bare CR anywhere in the request line or a header line (2.2).
- A line terminated by a bare LF rather than CRLF, anywhere in the message.
  RFC 9112 2.2 *permits* a recipient to accept a lone LF in the request line and
  header fields, and 7.1 permits nothing of the sort in chunked framing. Both
  are rejected here: jolt-http is an origin server that will usually sit behind
  a front end, and a front end that requires CRLF while the origin does not
  frames a different message out of the same bytes — the same reasoning that
  makes a bare CR a 400.
- A field name that is not a token, and a control character in a field value.
- A request method that is not a token (RFC 9110 9.1).
- More than one `Host` field, or none (RFC 9112 3.2).
- Any HTTP version other than `HTTP/1.1` (505).
- A header section over `:max-header-bytes` or `:max-header-count` (431). The
  exact configured boundary is accepted; the next byte or field is rejected.
- EOF in a partial request line, header section, fixed-length body, chunk, or
  trailer produces one 400 and closes. EOF while idle closes silently.

On the response side:

- A `HEAD` response carries the header block a `GET` would, and no body.
- `1xx` and `204` never carry `Content-Length` or `Transfer-Encoding`, even if
  the handler supplies them; `304` carries them but no body.
- A response header whose name is not a token, or whose value contains CR, LF
  or NUL, is refused and turned into a 500 rather than emitted. This prevents
  HTTP response splitting (CWE-113) when a handler puts unescaped input into a
  header.
- A non-three-digit integer status, unrepresentable `Content-Length`, or
  transfer encoding other than exactly `chunked` is likewise replaced with a
  safe 500 before any response byte is written. Repeated identical content
  lengths collapse to one canonical field; valid chunked transfer encoding
  wins over and removes content length.
- A leading empty line before a request line is ignored (RFC 9112 2.2).
- Chunk extensions are ignored and the trailer section is consumed, so neither
  can be misread as the start of the next request.
- `Expect: 100-continue` gets an interim `100 Continue` once the headers are
  known to be acceptable; any other expectation is a 417 (RFC 9110 10.1.1).
- A client that half-closes its write side after sending — send request,
  `shutdown(SHUT_WR)`, read reply — still gets its response, and the connection
  is then released rather than held open for a request that cannot arrive.

The one deliberate deviation is that an HTTP/1.0 request is answered with 505
rather than 400, including when it carries `Transfer-Encoding: chunked`. Like
Capra, this adapter supports HTTP/1.1 only, so the version is the more accurate
complaint. [h1spec][] reports this as its single failure; everything else in its
suite passes (32/33 in `--strict` mode).

The test suite covers these directly. The rule set was drawn from
[cispa/http-conformance][] (MIT), the suite from *Who's Breaking the Rules?*
(ACM AsiaCCS 2024), and from the parsing-discrepancy classes catalogued by the
[HTTP Garden][] project, which found 100+ such bugs in widely deployed servers.
HTTP Garden is GPLv3 and nothing is copied from it — the tests here cover the
bug *classes* it documents, with payloads written from the RFC grammar.

Conformance is also checked with [h1spec][], which runs against a live server:

```
jolt run dev/h1spec-server.clj &      # or any server you like
h1spec --strict 127.0.0.1:8080
```

[cispa/http-conformance]: https://github.com/cispa/http-conformance
[HTTP Garden]: https://arxiv.org/abs/2405.17737
[h1spec]: https://github.com/dropseed/h1spec
[jolt-hegel]: https://github.com/chucklehead-dev/jolt-hegel

### Generative conformance testing

The rules above are pinned by fixed payloads *and* explored generatively, so
coverage comes from classes of input rather than from a list of remembered
examples. Three layers, all folded into `jolt -M:test`:

- **Pure properties** (`jolt.http.body-property-test`) — the RFC-1123 date
  arithmetic against an independently written civil-date algorithm, and the
  writer/sink layer driven at generated buffer capacities down to one byte.
- **Protocol properties** (`jolt.http.protocol-property-test`) — the state
  machine driven in-process through a `teensyp.server/Socket` fake, so hundreds
  of generated message streams run in the time a handful of loopback cases take.
  Framing invariance under every write split, aggregate header boundaries,
  Content-Length and chunked agreement, response metadata fail-closed behavior,
  every truncated EOF prefix, HEAD equalling GET, pipelining, response
  splitting, and a mutation fuzz asserting every answer is well formed and
  terminal. A stateful model generates whole request sequences on one
  connection.
- **Loopback properties** (`jolt.http.server-property-test`) — what the fake
  cannot reach: the reactor's send loop, write-credit accounting, backpressure
  on a real sender, and a genuine half-close.

Expected values come from an HTTP/1.1 response reader in
`jolt.http.http-model`, written from RFC 9112 rather than derived from the
parser — a property whose oracle is the code under test proves nothing.

All eight loopback properties run in the default gate. The two rapid-churn
properties formerly exposed an fd-reuse race in jolt-tcp; they remain available
through `run-known-flaky-properties!` as a compatibility helper for focused
stress.

The bounded [inline-response control-capacity
proof](docs/proofs/inline-resume-capacity.md) records the source facts, Z3
counterexample query and semantic controls behind the synchronous pipelining
regression. The bounded [response-validation, terminal-EOF, and
sink-finalization proofs](docs/proofs/http-fail-closed.md) record the
fail-closed models, known-bug controls, non-vacuity witnesses, and their
implementation-test boundaries.

## Differences from Capra

- **Request bodies** default to a `RequestBody` protocol value. An opt-in
  `InputStream` view is available (see above). Response bodies use the
  `StreamableBody` protocol in place of `ring.core.protocols`.
- **No Ring dependency** — there is no Ring on jolt, so the protocols are
  defined here.
- **Buffers** retain `teensyp.buffer/Buffer` for the existing API, although
  current Jolt has `java.nio.ByteBuffer`. Charset arguments in this API remain
  name strings such as `"UTF-8"`.
- **The response buffer is per connection.** This keeps ownership explicit
  while connection handler calls are serialized.
- **The `Date` header** is computed and cached locally for the current second,
  keeping HTTP serialization independent of the modeled time API.
- **No `:direct-read-buffer?`** — the current TCP buffer API remains byte-array
  backed.
- **The default executor remains an explicitly bounded pool.** Current Jolt
  supports virtual-thread-per-task executors, but this adapter retains the
  existing handler admission bound and accepts a caller-supplied executor.

  This does not deadlock even though a handler may block waiting for one of its
  own writes: jolt-tcp runs write-completion callbacks on a separate executor,
  so the callback that releases a blocked handler always has a thread. (Sharing
  one pool deadlocks at exactly `pool-size` concurrent streaming responses —
  that is why jolt-tcp grew a `:callback-executor`.)

  An executor created by jolt-http is transferred to jolt-tcp and shut down as
  part of deterministic server cleanup. A supplied `:executor` is borrowed by
  default; pass `:shutdown-executor? true` to transfer its ownership explicitly.

- **Connection metadata is truthful.** `:server-port` comes from the bound local
  endpoint, including the kernel-selected port after `:port 0`;
  `:server-name` and `:remote-addr` default to the actual numeric local and peer
  addresses. Their options remain explicit overrides for proxy deployments.

## Testing

```sh
JOLT_PWD="$PWD" jolt -A:test -e \
  "(require 'hegel.install) (hegel.install/-main) (System/exit 0)"
JOLT_PWD="$PWD" jolt -M:test
```

Runs a framework-less acceptance suite plus three generative layers
([jolt-hegel][]) over real loopback TCP, driving raw
sockets so that malformed requests, split requests and pipelining can be
exercised exactly. Scenarios are ported from Capra's test suite. Each scenario
runs under a 60-second watchdog, because the loopback client uses a blocking
recv with no socket timeout and a lost response would otherwise hang the run
instead of failing it.

Run a subset by naming scenarios:

```sh
JOLT_PWD="$PWD" jolt \
  -M:test "pipelining" "keep-alive"
```

The suite requires Jolt 0.8.32 or newer. `deps.edn` pins the fiber-aware
jolt-tcp commit at `00f2d11d62b36fc4a66d1990b6109e1a24dc1e55`. The
production dependency graph has no jolt-net dependency.

Progress is also written to `/tmp/jolt-http-test-progress.log`; jolt block-buffers
stdout when it is redirected, so on a hang that file is the only record of how
far the run got.

## License

EPL-2.0 OR GPL-2.0-or-later, matching Capra and teensyp.
