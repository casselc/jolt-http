(ns ^:no-doc jolt.http.body
  "Response body writing, and the buffer/stream plumbing it needs.

  This namespace keeps two compatibility seams from the original Capra port:

  - `ring.core.protocols/StreamableResponseBody` becomes the [[StreamableBody]]
    protocol defined here (there is no Ring on jolt).
  - [[Sink]] provides outcome-bearing socket writes to streaming bodies. It
    remains useful even though current jolt can proxy `java.io.OutputStream`.

  Two ways of writing a body coexist, exactly as in Capra:

  - **Writer functions** — `(f buffer) -> done?` — fill the response buffer and
    are driven asynchronously by [[run-writer]] through the socket's write
    callback. Nothing blocks. Used for the known-length bodies (byte-array,
    String, File) that make up the hot path.
  - **Sinks** — blocking, for arbitrary bodies whose length isn't known up front.
    A sink write parks the calling worker thread until the socket drains it."
  (:require [clojure.core.async :as a]
            [clojure.string :as str]
            [teensyp.buffer :as buf]
            [teensyp.concurrent :refer [with-lock]]
            [teensyp.server :as tcp]))

(def ^:const SPACE 0x20)
(def ^:const COLON 0x3A)
(def ^:const CR 0x0D)
(def ^:const LF 0x0A)

(defn ascii-bytes ^bytes [s]
  (.getBytes ^String s "US-ASCII"))

(def crlf (ascii-bytes "\r\n"))
(def ^:private end-chunk (ascii-bytes "\r\n0\r\n\r\n"))
(def empty-chunk (ascii-bytes "0\r\n\r\n"))

;; --- buffer helpers --------------------------------------------------------
;; teensyp.buffer has no (wrap arr off len) or scoped limit, which Capra gets
;; from ByteBuffer; both are small and defined here.

(defn wrap-range
  "Wrap `len` bytes of `bs` starting at `off` as a readable Buffer."
  [^bytes bs off len]
  (doto (buf/wrap bs)
    (buf/set-position! off)
    (buf/set-limit! (+ (long off) (long len)))))

(defn put!
  "Write a whole byte-array into `b` at its position."
  [b ^bytes bs]
  (buf/put-bytes! b bs 0 (alength bs)))

(defn put-byte! [b n]
  ;; Response status lines and headers use this for every colon and space.
  ;; Write directly into the Buffer instead of allocating a one-byte array.
  (let [pos (buf/position b)]
    (aset ^bytes (:arr b) (int pos) (byte n))
    (buf/set-position! b (inc pos))))

(defn write-ascii [b s]
  ;; Header names, framing and dates are ASCII on the normal path. Avoid an
  ;; intermediate byte-array for each fragment, but keep US-ASCII's replacement
  ;; behavior for a non-ASCII value supplied by a handler.
  (let [^String s (str s)
        n (.length s)
        ^bytes arr (:arr b)
        pos (buf/position b)]
    (loop [i 0]
      (if (< i n)
        (let [c (int (.charAt s i))]
          (if (< c 128)
            (do (aset arr (int (+ pos i)) (byte c))
                (recur (inc i)))
            (put! b (ascii-bytes s))))
        (buf/set-position! b (+ pos n))))))

(defn write-crlf [b]
  (put! b crlf))

(defn- limit-buffer
  "Run `(f buffer)` with the buffer's limit temporarily narrowed, then restore."
  [f b new-limit]
  (let [lim (buf/limit b)]
    (buf/set-limit! b new-limit)
    (try (f b) (finally (buf/set-limit! b lim)))))

;; --- header helpers --------------------------------------------------------

(def ^:const max-content-length
  "Largest Content-Length the parser's signed 64-bit remaining-byte counter can
  represent."
  9223372036854775807)

(def ^:private max-content-length-text "9223372036854775807")

(defn- ascii-decimal-digit? [c]
  (let [n (int c)]
    (and (<= 0x30 n) (<= n 0x39))))

(defn parse-content-length
  "Parse one canonical decimal Content-Length, or return nil.

  Range is checked from the decimal text before parsing. This keeps the function
  total without constructing an arbitrary-precision integer for an attacker-
  supplied field, and guarantees the later signed-long body counter conversion
  cannot overflow. Leading zeroes remain valid HTTP decimal syntax."
  [value]
  (when (and (string? value)
             (pos? (count value))
             (every? ascii-decimal-digit? value))
    (let [n     (count value)
          start (loop [i 0]
                  (if (and (< i n) (= \0 (nth value i)))
                    (recur (inc i))
                    i))]
      (if (= start n)
        0
        (let [digits (subs value start)
              width  (count digits)]
          (when (or (< width (count max-content-length-text))
                    (and (= width (count max-content-length-text))
                         (not (pos? (compare digits max-content-length-text)))))
            (long (parse-long digits))))))))

(defn content-length [{:strs [content-length]}]
  (parse-content-length content-length))

(defn chunked-transfer? [{:strs [transfer-encoding]}]
  (and transfer-encoding
       (= "chunked" (str/lower-case transfer-encoding))))

(defn chunked-response? [{:strs [transfer-encoding content-length]}]
  (or (and transfer-encoding (= "chunked" (str/lower-case transfer-encoding)))
      (and (nil? transfer-encoding) (nil? content-length))))

(def ^:private re-charset
  #"(?x);(?:.*\s)?(?i:charset)=(?:
      ([!\#$%&'*\-+.0-9A-Z\^_`a-z\|~]+)|  # token
      \"((?:\\\"|[^\"])*)\"               # quoted
    )\s*(?:;|$)")

(defn content-charset [{:strs [content-type]}]
  ;; The grammar requires a parameter separator. Most fixed responses have a
  ;; bare media type, so skip the regex entirely in that common case. Preserve
  ;; the old behavior for non-String values passed directly to this helper.
  (when (and content-type
             (or (not (string? content-type))
                 (not= -1 (.indexOf ^String content-type 59))))
    (when-some [m (re-find re-charset content-type)]
      (or (m 1) (m 2)))))

;; --- writer functions ------------------------------------------------------
;; A writer adds to a buffer and returns true when there is nothing more to
;; write. They let the different known-length body types share one code path.

(defn queue-write!
  "Queue the filled region of `buffer` to the socket, as a **copy**.

  The copy is essential, not an optimisation. `buffer` is the connection's
  shared response buffer, and jolt-tcp's `write` only ever queues: unlike JVM
  teensyp there is no `try-write` fast path that drains it synchronously (all
  socket I/O happens on the reactor thread). Handing the shared buffer over
  directly means the next response on the same connection — the very next
  pipelined request, or the next keep-alive request — clears and rewrites those
  bytes while the reactor is still sending them, which corrupts the in-flight
  response, desynchronises jolt-tcp's write-credit accounting, and wedges the
  reactor.

  jolt-tcp now borrows the exact queued Buffer range through jolt.net until its
  callback fires. The snapshot is therefore the explicit ownership handoff: it
  is the one copy that lets the connection response buffer be reused safely."
  ([socket buffer] (queue-write! socket buffer nil))
  ([socket buffer callback]
   (buf/flip buffer)
   (let [snapshot (buf/wrap (buf/get-bytes! buffer (buf/remaining buffer)))]
     (if callback
       (tcp/write socket snapshot callback)
       (tcp/write socket snapshot)))))

(defn run-writer
  "Drive `writerf` to completion, flushing the buffer to the socket whenever it
  fills and resuming from the write callback. Calls `callback` when done."
  [writerf socket buffer callback]
  (if (writerf buffer)
    (do (queue-write! socket buffer)
        (callback))
    (queue-write! socket buffer
                  #(run-writer writerf socket (buf/clear buffer) callback))))

(defn- copy-buffer [src dest]
  (buf/copy src dest)
  (not (buf/has-remaining? src)))

(defn bytes-writer [^bytes bs off len]
  (let [read-buf (wrap-range bs off len)]
    (fn [write-buf] (copy-buffer read-buf write-buf))))

(defn file-writer
  "A writer that pulls successive chunks out of a FileInputStream into the
  existing teensyp.buffer abstraction. The connection owns the write buffer
  until queue-write! snapshots it, so the file may read directly into its
  backing array rather than allocating and copying a temporary chunk."
  [in]
  (fn [write-buf]
    (let [rem (buf/remaining write-buf)]
      (if (zero? rem)
        false
        (let [pos (buf/position write-buf)
              n   (.read ^java.io.FileInputStream in
                         ^bytes (:arr write-buf) (int pos) (int rem))]
          (if (neg? n)
            (do (.close ^java.io.FileInputStream in) true)
            (do (buf/set-position! write-buf (+ pos n)) false)))))))

(defn limit-writer
  "Wrap a writer so it emits at most `len` bytes."
  [writerf len]
  (let [bytes-left (volatile! (long len))]
    (fn [write-buf]
      (let [^long len @bytes-left]
        (or (not (pos? len))
            (let [pos   (buf/position write-buf)
                  done? (if (< len (buf/remaining write-buf))
                          (limit-buffer writerf write-buf (+ pos len))
                          (writerf write-buf))]
              (or done?
                  (let [len (- len (- (buf/position write-buf) pos))]
                    (vreset! bytes-left len)
                    (not (pos? len))))))))))

(defn chunk-writer
  "Wrap a known-length writer as a single HTTP chunk plus the terminating
  zero-length chunk."
  [writerf len]
  (if (zero? (long len))
    (let [last-chunk (buf/wrap empty-chunk)]
      (fn [write-buf]
        (copy-buffer last-chunk write-buf)))
    (let [header (buf/wrap (ascii-bytes (format "%X\r\n" len)))
          end    (buf/wrap end-chunk)
          index  (volatile! 0)]
      (fn [write-buf]
        (let [idx (long @index)]
          (when (case idx
                  0 (copy-buffer header write-buf)
                  1 (writerf write-buf)
                  2 (copy-buffer end write-buf))
            (vreset! index (inc idx))
            (>= idx 2)))))))

;; --- sinks -----------------------------------------------------------------

(defprotocol Sink
  "The OutputStream replacement: a byte destination that blocks until written."
  (sink-write! [sink bs off len])
  (sink-close! [sink]))

(defprotocol FlushableSink
  "Optional additive capability for a streaming body that must make buffered
  bytes visible before the response body closes. Calling `sink-flush!` on a
  plain Sink is a no-op, so bodies remain compatible with recording and custom
  sinks that do not buffer."
  (sink-flush! [sink]))

(extend-protocol FlushableSink
  Object
  (sink-flush! [_] nil)

  nil
  (sink-flush! [_] nil))

(defn socket-sink
  "A blocking Sink over a teensyp Socket. Each write queues to the socket and
  parks the calling thread on a failure-aware completion until the bytes are
  flushed or the connection retires.

  This consumes a handler-pool thread for the duration of the body. jolt-tcp
  deliberately runs the write callback which unparks it on a separate callback
  executor, avoiding handler-pool self-starvation; see the `:pool-size` note in
  jolt.http.server."
  ([socket] (socket-sink socket nil))
  ([socket on-close]
   (let [lock     (java.util.concurrent.locks.ReentrantLock.)
         closed   (volatile! false)
         on-close (or on-close (fn [sock] (tcp/close sock)))]
     (reify Sink
       (sink-write! [_ bs off len]
         (with-lock lock
           (when @closed
             (throw (ex-info "Sink closed" {:err ::sink-closed})))
           (when (pos? (long len))
             (let [{:keys [status exception] :as outcome}
                   @(tcp/write-completion socket (wrap-range bs off len))]
               (case status
                 :written nil
                 :failed  (throw exception)
                 (throw
                  (ex-info "Unknown socket write completion"
                           {:err ::invalid-write-completion
                            :outcome outcome})))))))
       (sink-close! [_]
         (with-lock lock
           (when-not @closed
             (vreset! closed true)
             (on-close socket))))))))

(defn coalescing-sink
  "Buffer small writes into chunks of at most `capacity` before forwarding them.

  Generic sequential response bodies commonly produce hundreds of sub-kilobyte
  elements. A socket Sink waits for one reactor completion per forwarded write,
  so forwarding every element turns a 200KB response into hundreds of scheduler
  round trips. This wrapper preserves byte order and blocking completion while
  bounding those round trips by the number of filled coalescing buffers."
  [sink capacity]
  (let [capacity (max 1 (long capacity))
        storage  (byte-array capacity)
        used     (volatile! 0)
        closed   (volatile! false)
        lock     (java.util.concurrent.locks.ReentrantLock.)]
    (letfn [(flush-buffer! []
              (let [n (long @used)]
                (when (pos? n)
                  ;; The downstream socket Sink blocks until the write drains,
                  ;; so storage is no longer borrowed when this call returns.
                  (sink-write! sink storage 0 n)
                  (vreset! used 0))))
            (append! [bs off len]
              (loop [src-off (long off)
                     left    (long len)]
                (when (pos? left)
                  (let [free (- capacity (long @used))
                        n    (min free left)
                        dst  (long @used)]
                    (System/arraycopy bs src-off storage dst n)
                    (vswap! used + n)
                    (when (= capacity (long @used))
                      (flush-buffer!))
                    (recur (+ src-off n) (- left n))))))]
      (reify Sink
        (sink-write! [_ bs off len]
          (with-lock lock
            (when @closed
              (throw (ex-info "Sink closed" {:err ::sink-closed})))
            (when (pos? (long len))
              (append! bs off len))))
        (sink-close! [_]
          (with-lock lock
            (when-not @closed
              (vreset! closed true)
              (flush-buffer!)
              (sink-close! sink))))

        FlushableSink
        (sink-flush! [_]
          (with-lock lock
            (when @closed
              (throw (ex-info "Sink closed" {:err ::sink-closed})))
            (flush-buffer!)
            ;; Preserve a downstream flush boundary if another buffering sink
            ;; is introduced below this one.
            (sink-flush! sink)))))))

(defn chunked-sink
  "Wrap a Sink so each write becomes an HTTP chunk, and close emits the
  terminating zero-length chunk."
  [sink]
  (let [lock   (java.util.concurrent.locks.ReentrantLock.)
        closed (volatile! false)]
    (reify Sink
      (sink-write! [_ bs off len]
        (when (pos? (long len))
          (let [header (ascii-bytes (format "%X\r\n" len))
                hlen   (alength header)
                wire   (byte-array (+ hlen (long len) (alength crlf)))]
            ;; One framed write means one socket/reactor handoff. The outer
            ;; coalescing Sink bounds this allocation to the response buffer
            ;; size for the generic sequential-body path.
            (System/arraycopy header 0 wire 0 hlen)
            (System/arraycopy bs off wire hlen len)
            (System/arraycopy crlf 0 wire (+ hlen (long len)) (alength crlf))
            (with-lock lock
              (sink-write! sink wire 0 (alength wire))))))
      (sink-close! [_]
        (with-lock lock
          (when-not @closed
            (vreset! closed true)
            (sink-write! sink empty-chunk 0 (alength empty-chunk))
            (sink-close! sink)))))))

(defn limited-sink
  "Wrap a Sink so it emits at most `limit` bytes; if the body turns out to be
  shorter than the declared Content-Length the socket is closed on completion,
  since the response can no longer be framed correctly."
  [sink limit socket]
  (let [left (volatile! (long (or limit 0)))]
    (reify Sink
      (sink-write! [_ bs off len]
        (let [n (min (long len) (long @left))]
          (when (pos? n)
            (vswap! left - n)
            (sink-write! sink bs off n))))
      (sink-close! [_]
        (sink-close! sink)
        (when (pos? (long @left))
          (tcp/close socket))))))

;; --- request bodies --------------------------------------------------------

(defprotocol RequestBody
  "The request `:body` compatibility API. Use `as-input-stream` when middleware
  needs Ring's InputStream interface on current Jolt."
  (body-recv [body]
    "Block for the next chunk of the request body as a byte-array; nil at the
    end of the body.")
  (body-bytes [body]
    "Block until the whole request body is read; return it as one byte-array.")
  (body-string [body charset]
    "Block until the whole request body is read; decode it as a String."))

(defn- concat-chunks ^bytes [chunks]
  (let [total (reduce + 0 (map alength chunks))
        out   (byte-array total)]
    (loop [cs chunks off 0]
      (if-let [^bytes c (first cs)]
        (do (System/arraycopy c 0 out off (alength c))
            (recur (rest cs) (+ off (alength c))))
        out))))

(defrecord ChanRequestBody [ch]
  RequestBody
  (body-recv [_] (a/<!! ch))
  (body-bytes [this]
    (loop [acc []]
      (if-let [c (body-recv this)]
        (recur (conj acc c))
        (concat-chunks acc))))
  (body-string [this charset]
    (String. (body-bytes this) ^String (or charset "UTF-8"))))

(defn as-input-stream
  "Present a RequestBody as a java.io.InputStream. One consumer must own the
  returned stream. Closing it closes the backing channel when the body is
  channel-backed, so a producer cannot remain parked on a full channel after
  a handler stops reading. The adapter still parses the rest of the request
  framing before it can reuse the connection."
  [body]
  (let [state (volatile! {:chunk nil :offset 0 :closed? false})
        read! (fn [^bytes out off len]
                (when (nil? out)
                  (throw (NullPointerException.)))
                (let [size (alength out)]
                  (when (or (neg? (long off)) (neg? (long len))
                            (> (+ (long off) (long len)) size))
                    (throw (IndexOutOfBoundsException.))))
                (if (zero? (long len))
                  0
                  (loop []
                    (let [{:keys [^bytes chunk offset closed?]} @state]
                      (cond
                        closed? -1
                        (and chunk (< offset (alength chunk)))
                        (let [n (min (long len) (- (alength chunk) (long offset)))]
                          (System/arraycopy chunk offset out off n)
                          (vreset! state {:chunk chunk :offset (+ offset n) :closed? false})
                          n)
                        :else
                        (if-let [next-chunk (body-recv body)]
                          (do (vreset! state {:chunk next-chunk :offset 0 :closed? false})
                              (recur))
                          (do (vreset! state {:chunk nil :offset 0 :closed? true})
                              -1)))))))]
    (proxy [java.io.InputStream] []
      (read
        ([] (let [one (byte-array 1)
                  n   (read! one 0 1)]
              (if (neg? n) -1 (bit-and 0xFF (aget one 0)))))
        ([out] (if (nil? out)
                 (throw (NullPointerException.))
                 (read! out 0 (alength ^bytes out))))
        ([out off len] (read! out off len)))
      (available []
        (let [{:keys [^bytes chunk offset closed?]} @state]
          (if (or closed? (nil? chunk)) 0
              (- (alength chunk) (long offset)))))
      (close []
        (vreset! state {:chunk nil :offset 0 :closed? true})
        (when (instance? ChanRequestBody body)
          (a/close! (:ch body)))))))

(defn request-body
  "Create a RequestBody plus the channel the parser feeds it.

  Backpressure falls out of the channel: the parser pushes with a blocking
  `>!!`, suspending its read worker while the channel is full. This stops
  socket reads and lets TCP flow-control the sender."
  [buffer-size]
  (let [ch (a/chan (max 1 (long buffer-size)))]
    {:ch ch :body (->ChanRequestBody ch)}))

(defn empty-request-body
  "A RequestBody that is immediately at end-of-stream."
  []
  (let [ch (a/chan 1)]
    (a/close! ch)
    (->ChanRequestBody ch)))

;; --- streamable bodies -----------------------------------------------------

(defprotocol StreamableBody
  "The `ring.core.protocols/StreamableResponseBody` analogue: synchronously
  write `body` to a Sink and return only after the final write.

  Sink lifetime belongs to the HTTP adapter. Implementations may close it early
  to signal completion, but need not do so; close is idempotent and the adapter
  closes exactly once observably after this method returns. A body that wants to
  outlive this call needs a future outcome-aware streaming SPI rather than
  retaining this blocking Sink."
  (write-body-to-sink [body response sink]))

(defn- copy-stream-to-sink [in sink]
  (let [tmp (byte-array 8192)]
    (loop []
      (let [n (.read ^java.io.InputStream in tmp 0 (alength tmp))]
        (cond
          (neg? n) nil
          (zero? n) (throw (ex-info "InputStream returned zero for a nonempty read"
                                    {:err ::zero-length-stream-read}))
          :else (do (sink-write! sink tmp 0 n)
                    (recur)))))))

(extend (Class/forName "[B")
  StreamableBody
  {:write-body-to-sink
   (fn [^bytes body _response sink]
     (sink-write! sink body 0 (alength body)))})

(extend-protocol StreamableBody
  String
  (write-body-to-sink [body response sink]
    (let [charset (or (content-charset (:headers response)) "UTF-8")
          bs      (.getBytes ^String body ^String charset)]
      (sink-write! sink bs 0 (alength bs))))

  nil
  (write-body-to-sink [_body _response _sink])

  Object
  (write-body-to-sink [body response sink]
    ;; NOTE: `java.io.File` is handled here by an explicit `instance?` test
    ;; rather than as its own `extend-protocol` arm. On jolt, protocol dispatch
    ;; does not resolve java.io.File — both `extend-protocol java.io.File` and
    ;; `extend java.io.File` silently fall through to Object — so a File arm
    ;; would be dead code. (String, nil and the byte-array class do dispatch.)
    (cond
      (instance? java.io.InputStream body)
      (with-open [in ^java.io.InputStream body]
        (copy-stream-to-sink in sink))

      (instance? java.io.File body)
      (with-open [in (java.io.FileInputStream. ^java.io.File body)]
        (copy-stream-to-sink in sink))

      ;; The Ring fallback: a seqable body is written element by element.
      (seqable? body)
      (let [charset (or (content-charset (:headers response)) "UTF-8")]
        (doseq [x body]
          (when (some? x)
            (let [bs (if (bytes? x) x (.getBytes (str x) ^String charset))]
              (sink-write! sink bs 0 (alength ^bytes bs))))))

      :else
      (throw (ex-info (str "Cannot write body of type " (class body))
                      {:err ::unwritable-body :type (class body)})))))
