(ns jolt.http.server-test
  "Framework-less acceptance tests driven over real loopback TCP.

  The scenarios are ported from Capra's `capra.server-test`, which is the
  acceptance spec for the adapter. Raw sockets are used rather than an HTTP
  client so that malformed requests, pipelining and half-written requests can be
  driven exactly.

  `-main` exits non-zero if anything fails, so `jolt -M:test` gates CI. The
  explicit `System/exit` is required: core.async keeps non-daemon threads alive
  and the process would otherwise hang on return."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test]
            [jolt.http.body :as body]
            [jolt.http.date :as date]
            [jolt.http.http-model :as model]
            [jolt.http.protocol :as protocol]
            [jolt.http.server :as http]
            [jolt.http.timing :as timing]
            [teensyp.ffi-net :as net]
            [teensyp.server :as tcp]
            ;; Loaded for their side effects on the run: the deftests below are
            ;; discovered by clojure.test/run-tests, the loopback properties by
            ;; run-properties!.
            [jolt.http.body-property-test]
            [jolt.http.protocol-property-test :as protocol-properties]
            [jolt.http.server-property-test]))

(def ^:private failures (atom 0))
(def ^:private checks (atom 0))
(def ^:private abort-suite? (atom false))
(def ^:private active-context (atom nil))

;; Progress is written to a file as well as printed: jolt block-buffers stdout
;; when it is piped or redirected, so on a hang the file is the durable record
;; of the active property, seed, and runner phase.
(def ^:private progress-file "/tmp/jolt-http-test-progress.log")

(defn- check [label expected actual]
  (swap! checks inc)
  (if (= expected actual)
    (println "ok  " label)
    (do (swap! failures inc)
        (println "FAIL" label
                 "\n   expected:" (pr-str expected)
                 "\n   actual:  " (pr-str actual)))))

(defn- check-pred [label pred actual]
  (swap! checks inc)
  (if (pred actual)
    (println "ok  " label)
    (do (swap! failures inc)
        (println "FAIL" label "\n   got:" (pr-str actual)))))

(defn- positive-env-ms [name default-ms]
  (if-let [raw (System/getenv name)]
    (let [n (parse-long raw)]
      (when-not (and n (pos? n))
        (throw (ex-info (str name " must be a positive integer")
                        {:name name :value raw})))
      n)
    default-ms))

(def ^:private protocol-property-timeout-ms
  (positive-env-ms "JOLT_HTTP_PROTOCOL_PROPERTY_TIMEOUT_MS" 60000))

(defn- fresh-property-seed [property]
  (bit-and 9223372036854775807
           (bit-xor (System/nanoTime)
                    (bit-xor (System/currentTimeMillis)
                             (bit-xor (hash property)
                                      (rand-int 2147483647))))))

(defn- context-text [context]
  (when context
    (str " [property=" (:property context)
         " seed=" (:seed context)
         " phase=" (:phase context) "]")))

(defn- record-context! [context]
  (reset! active-context context)
  (spit progress-file (str "ACTIVE " (pr-str context) "\n") :append true))

(defn- await-bounded
  "Run f asynchronously and return a data verdict rather than reporting it.

  Returning the future lets the timeout control release and join its deliberate
  blocker. Production exits the suite immediately after a timeout because Jolt
  does not expose cooperative future cancellation."
  [f timeout-ms]
  (let [done (future
               (try {:status :ok :value (f)}
                    (catch :default e {:status :threw :error e})))
        result (deref done timeout-ms ::timeout)]
    (if (= ::timeout result)
      {:status :timeout :future done}
      result)))

(defn- apply-timeout-policy! [abort-on-timeout?]
  (when abort-on-timeout?
    (reset! abort-suite? true)))

(defn- validate-fault-selectors! [available forced-hang forced-throw]
  (when (and forced-hang forced-throw)
    (throw (ex-info "hang and throw fault selectors are mutually exclusive"
                    {:hang forced-hang :throw forced-throw})))
  (doseq [[env-name selected]
          [["JOLT_HTTP_FAULT_HANG_PROPERTY" forced-hang]
           ["JOLT_HTTP_FAULT_THROW_PROPERTY" forced-throw]]]
    (when (and selected (not (contains? available selected)))
      (throw (ex-info (str env-name " did not select a property")
                      {:value selected :available (sort available)})))))

(defn- run-bounded! [label f timeout-ms abort-on-timeout?]
  (let [{:keys [status error]} (await-bounded f timeout-ms)]
    (case status
      :ok true
      :threw
      (let [message (str "FAIL " label " threw: " (ex-message error)
                         (context-text @active-context))]
        (swap! failures inc)
        (println message)
        (spit progress-file (str message "\n") :append true)
        false)
      :timeout
      (let [message (str "FAIL " label " timed out after " timeout-ms " ms"
                         (context-text @active-context))]
        (swap! failures inc)
        (apply-timeout-policy! abort-on-timeout?)
        (println message)
        (spit progress-file (str message "\n") :append true)
        false))))

(defn- test-watchdog-controls []
  (let [gate (promise)
        completed (await-bounded (fn [] :done) 1000)
        threw (await-bounded
               (fn [] (throw (ex-info "control failure" {}))) 1000)
        timed-out (await-bounded (fn [] (deref gate)) 100)
        fixture-state @clojure.test/once-fixtures
        fixture-rejected?
        (try
          (swap! clojure.test/once-fixtures
                 assoc 'jolt.http.protocol-property-test [(fn [f] (f))])
          (try
            (protocol-properties/assert-unfixtured-runner!)
            false
            (catch :default _ true))
          (finally
            (reset! clojure.test/once-fixtures fixture-state)))
        dual-fault-rejected?
        (try
          (validate-fault-selectors! #{"control"} "control" "control")
          false
          (catch :default _ true))]
    (deliver gate :released)
    ;; Join the deliberately blocked worker after releasing it so the positive
    ;; suite never leaves a hidden future behind.
    (deref (:future timed-out) 1000 ::join-timeout)
    (check "watchdog allows a completed action" :ok (:status completed))
    (check "watchdog preserves a thrown action" :threw (:status threw))
    (check "watchdog detects a deliberately blocked action"
           :timeout (:status timed-out))
    (check "watchdog timeout context is non-vacuous"
           " [property=control/hang seed=4242 phase=:hegel-run]"
           (context-text {:property 'control/hang
                          :seed 4242
                          :phase :hegel-run}))
    (reset! abort-suite? false)
    (apply-timeout-policy! false)
    (check "ordinary scenario timeout preserves suite continuation"
           false @abort-suite?)
    (apply-timeout-policy! true)
    (check "protocol timeout aborts before another property starts"
           true @abort-suite?)
    (check "per-var runner rejects unhandled namespace fixtures"
           true fixture-rejected?)
    (check "hang and throw fault selectors are mutually exclusive"
           true dual-fault-rejected?)
    (reset! abort-suite? false)))

(defn- utf8 ^bytes [s] (.getBytes ^String s "UTF-8"))
(defn- ->str [^bytes b] (when b (String. b "UTF-8")))

(defn- recv-until-eof
  "Read until the peer closes; return the accumulated String.

  A server that rejects an oversized message can close while unread request
  bytes remain, which POSIX reports to the client as ECONNRESET rather than a
  clean EOF. The response bytes received before that terminal signal remain
  valid and must still be checked."
  [fd]
  (loop [acc ""]
    (let [b (try
              (net/client-recv fd 8192)
              (catch :default e
                (if (= :connection-reset (:jolt.net/kind (ex-data e)))
                  ::connection-reset
                  (throw e))))]
      (if (= ::connection-reset b)
        acc
        (if b
          (recur (str acc (->str b)))
          acc)))))

(defn- recv-for
  "Read for a bounded number of attempts, stopping once `done?` is satisfied.
  Used where the server keeps the connection open (keep-alive), so there is no
  EOF to wait for."
  [fd done?]
  (loop [acc "" tries 0]
    (if (or (done? acc) (>= tries 40))
      acc
      (let [b (net/client-recv fd 8192)]
        (if b
          (recur (str acc (->str b)) (inc tries))
          acc)))))

(defn- complete-response?
  "True once `s` holds a full response: headers plus either the declared
  Content-Length of body or a terminating chunk."
  [s]
  (when-let [i (str/index-of s "\r\n\r\n")]
    (let [head (subs s 0 i)
          rest (subs s (+ i 4))]
      (if-let [m (re-find #"(?i)content-length:\s*(\d+)" head)]
        (>= (alength (utf8 rest)) (parse-long (m 1)))
        (str/ends-with? s "0\r\n\r\n")))))

(defn- with-server [handler-or-opts f]
  (let [opts (if (map? handler-or-opts) handler-or-opts {:handler handler-or-opts})
        srv  (apply http/run-server (:handler opts)
                    (apply concat (merge {:port 0 :reuse-address? true}
                                         (dissoc opts :handler))))
        p    (:port srv)]
    ;; jolt-tcp does not return until listener registration is live, and stop
    ;; does not return until cleanup is complete. No readiness/cleanup sleeps.
    (try (f p) (finally (http/stop-server srv)))))

(defn- request
  "Send a raw request string, read until EOF (or a complete response), return it."
  ([p raw] (request p raw false))
  ([p raw keep-alive?]
   (let [fd (net/connect-loopback p)]
     (try
       (net/client-send-all fd (utf8 raw))
       (if keep-alive?
         (recv-for fd complete-response?)
         (recv-until-eof fd))
       (finally (net/close! fd))))))

(defn- get-request [path & {:keys [host] :or {host "localhost"}}]
  (str "GET " path " HTTP/1.1\r\nHost: " host "\r\nConnection: close\r\n\r\n"))

(declare status-of)

(defn- test-request-timing
  []
  (let [events (atom [])
        handler (fn [request]
                  ;; Diagnostics must not change the public Ring request keys.
                  (check "timing does not add Ring keys"
                         nil (:jolt.http.timing/trace request))
                  (check "valid timing span correlation" true
                         (timing/correlate!
                          request {:trace-id "11111111111111111111111111111111"
                                   :span-id "2222222222222222"
                                   :trace-flags 1}))
                  (check "invalid timing span cannot replace correlation" nil
                         (timing/correlate!
                          request {:trace-id "00000000000000000000000000000000"
                                   :span-id "2222222222222222"
                                   :trace-flags 1}))
                  (check "uppercase trace ID rejected" nil
                         (timing/correlate!
                          request {:trace-id "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
                                   :span-id "2222222222222222"
                                   :trace-flags 1}))
                  (check "oversized trace ID rejected" nil
                         (timing/correlate!
                          request {:trace-id (apply str (repeat 10000 "a"))
                                   :span-id "2222222222222222"
                                   :trace-flags 1}))
                  (check "zero span ID rejected" nil
                         (timing/correlate!
                          request {:trace-id "11111111111111111111111111111111"
                                   :span-id "0000000000000000"
                                   :trace-flags 1}))
                  (check "out-of-range trace flags rejected" nil
                         (timing/correlate!
                          request {:trace-id "11111111111111111111111111111111"
                                   :span-id "2222222222222222"
                                   :trace-flags 256}))
                  {:status 200 :headers {"Content-Type" "text/plain"}
                   :body "ok"})
        srv (http/run-server handler :port 0 :reuse-address? true
                             :write-diagnostics? true
                             :request-timing {:threshold-ms 0
                                              :sample-every 1
                                              :queue-size 2
                                              :reporter #(swap! events conj %)})
        recorder (:timing-recorder srv)]
    (try
      (check "timed response succeeds" 200
             (status-of (request (:port srv)
                                 "GET /timed HTTP/1.1\r\nHost: localhost\r\nX-Request-ID: probe-1\r\nConnection: close\r\n\r\n")))
      (loop [tries 0]
        (when (and (empty? @events) (< tries 100))
          (Thread/sleep 10)
          (recur (inc tries))))
      (let [event (first @events)
            phases (:phases-ns event)]
        (check "timed event stays EDN-safe" event
               (edn/read-string (pr-str event)))
        (check-pred "timed event records completion wall time" pos?
                    (:completed-at-unix-ns event))
        (check "timed request method" :get (:method event))
        (check "timed request URI" "/timed" (:uri event))
        (check "timed caller request ID" "probe-1"
               (:client-request-id event))
        (check "timed event carries validated server span IDs"
               {:trace-id "11111111111111111111111111111111"
                :span-id "2222222222222222" :trace-flags 1}
               (:trace-context event))
        (check "timed response status" 200 (:status event))
        (check "timed write callback" :written (:write-outcome event))
        (let [write (:write-diagnostics event)]
          (check "timed TCP write status" :written (:status write))
          (check "timed TCP write count" 1 (:write-count write))
          (check-pred "timed TCP wrote response bytes" pos? (:bytes write))
          (check-pred "timed native write duration nonnegative" #(<= 0 %)
                      (:native-write-ns write)))
        (check-pred "timed request total positive" pos? (:total-ns event))
        (check-pred "timed phases complete and nonnegative"
                    #(and (every? some? (vals %))
                          (every? (fn [n] (<= 0 n)) (vals %)))
                    phases)
        (check "timed phases partition total"
               (:total-ns event) (reduce + (vals phases)))
        (check "timed request selected" 1 (:selected (timing/stats recorder)))
        (check "timed request reported" 1 (:reported (timing/stats recorder))))
      (finally
        (http/stop-server srv)
        (check "timing worker stopped" true (.isTerminated (:worker recorder))))))
  (let [event (promise)
        srv (http/run-server (fn [_] {:status 200 :headers {} :body "ok"})
                             :port 0 :reuse-address? true
                             :request-timing {:threshold-ms 0 :sample-every 1
                                              :reporter #(deliver event %)})]
    (try
      (check "timing fallback response" 200
             (status-of (request (:port srv) (get-request "/fallback"))))
      (check "timing fallback without TCP diagnostics" nil
             (:write-diagnostics (deref event 2000 nil)))
      (finally (http/stop-server srv))))
  (let [recorder (timing/start! {:sample-every 2 :threshold-ms 1000000000
                                 :queue-size 1 :reporter (fn [_] nil)})]
    (try
      (check "first request unsampled" nil (timing/maybe-start! recorder))
      (check-pred "second request sampled" some? (timing/maybe-start! recorder))
      (check "third request unsampled" nil (timing/maybe-start! recorder))
      (check "sample accounting" [3 1]
             ((juxt :seen :selected) (timing/stats recorder)))
      (finally (timing/stop! recorder))))
  (let [entered (promise)
        release (promise)
        srv (http/run-server (fn [_] {:status 200 :headers {} :body "ok"})
                             :port 0 :reuse-address? true
                             :request-timing
                             {:threshold-ms 0 :sample-every 1 :queue-size 1
                              :reporter (fn [_]
                                          (deliver entered true)
                                          (deref release 3000 nil))})
        recorder (:timing-recorder srv)]
    (try
      (check "slow reporter first response" 200
             (status-of (request (:port srv) (get-request "/first"))))
      (check "slow reporter started" true (deref entered 2000 false))
      (doseq [n (range 4)]
        (check (str "slow reporter response " n) 200
               (status-of (request (:port srv) (get-request (str "/" n))))))
      (loop [tries 0]
        (when (and (zero? (:dropped (timing/stats recorder))) (< tries 100))
          (Thread/sleep 10)
          (recur (inc tries))))
      (check-pred "slow reporter drops on bounded queue" pos?
                  (:dropped (timing/stats recorder)))
      (check-pred "report queue capacity stays one" #(<= % 1)
                  (.size (:queue recorder)))
      (finally
        (deliver release true)
        (http/stop-server srv)))))

(defn- status-of [resp]
  (when-let [line (first (str/split-lines (or resp "")))]
    (when-let [m (re-find #"HTTP/1\.1 (\d+)" line)]
      (parse-long (m 1)))))

(defn- body-of [resp]
  (when-let [i (str/index-of (or resp "") "\r\n\r\n")]
    (subs resp (+ i 4))))

(defn- header-of [resp name]
  (when-let [i (str/index-of (or resp "") "\r\n\r\n")]
    (let [head (subs resp 0 i)
          re   (re-pattern (str "(?i)^" name ":\\s*(.*)$"))]
      (some #(when-let [m (re-find re %)] (str/trim (m 1)))
            (str/split-lines head)))))

;; --- handlers --------------------------------------------------------------

(defn- hello-handler [_req]
  {:status 200 :headers {"Content-Type" "text/plain"} :body "Hello World"})

(defn- echo-handler [req]
  {:status 200
   :headers {"Content-Type" "text/plain"}
   :body (str "echo:" (body/body-string (:body req) "UTF-8"))})

(defn- request-info-handler [req]
  {:status 200
   :headers {"Content-Type" "text/plain"}
   :body (pr-str (select-keys req [:request-method :uri :query-string :scheme
                                   :protocol :server-port :server-name
                                   :remote-addr]))})

(defrecord GuardedOffsetBody [data off len])

(extend-type GuardedOffsetBody
  body/StreamableBody
  (write-body-to-sink [this _response sink]
    (body/sink-write! sink (:data this) (:off this) (:len this))))

(defrecord SelfClosingBody [data])

(extend-type SelfClosingBody
  body/StreamableBody
  (write-body-to-sink [this _response sink]
    (let [data (:data this)]
      (body/sink-write! sink data 0 (alength data))
      ;; Custom implementations written against the original SPI may close
      ;; explicitly. The adapter also owns finalization, and the Sink chain is
      ;; deliberately idempotent so this still emits one terminator.
      (body/sink-close! sink))))

(defrecord FlushBeforeCloseBody [flushed release])

(extend-type FlushBeforeCloseBody
  body/StreamableBody
  (write-body-to-sink [this _response sink]
    (let [event (utf8 "event: ready\n\n")]
      (body/sink-write! sink event 0 (alength event))
      (body/sink-flush! sink)
      (deliver (:flushed this) true)
      @(:release this))))

;; --- scenarios -------------------------------------------------------------

(defn- test-basic []
  (with-server hello-handler
    (fn [p]
      (let [resp (request p (get-request "/"))]
        (check "basic status"        200 (status-of resp))
        (check "basic body"          "Hello World" (body-of resp))
        (check "basic content-type"  "text/plain" (header-of resp "Content-Type"))
        (check "basic content-length" "11" (header-of resp "Content-Length"))
        (check "basic server header" "jolt-http" (header-of resp "Server"))
        (check-pred "date header present" some? (header-of resp "Date"))))))

(defn- test-request-map []
  (with-server request-info-handler
    (fn [p]
      (let [resp (request p (get-request "/some/path?a=1&b=2"))
            m    (read-string (body-of resp))]
        (check "method"       :get (:request-method m))
        (check "uri"          "/some/path" (:uri m))
        (check "query-string" "a=1&b=2" (:query-string m))
        (check "scheme"       :http (:scheme m))
        (check "protocol"     "HTTP/1.1" (:protocol m))
        (check-pred "port 0 returns an actual bound port" pos? p)
        (check "server-port comes from the actual local endpoint"
               p (:server-port m))
        (check "server-name comes from the actual local endpoint"
               "127.0.0.1" (:server-name m))
        (check "remote-addr comes from the actual peer endpoint"
               "127.0.0.1" (:remote-addr m)))
      (let [resp (request p (get-request "/no-query"))
            m    (read-string (body-of resp))]
        (check "nil query-string" nil (:query-string m)))))
  (with-server {:handler request-info-handler
                :server-name "public.example"
                :remote-addr "forwarded-client"}
    (fn [p]
      (let [m (read-string (body-of (request p (get-request "/override"))))]
        (check "explicit server-name overrides the local endpoint"
               "public.example" (:server-name m))
        (check "explicit remote-addr overrides the peer endpoint"
               "forwarded-client" (:remote-addr m))))))

(defn- test-methods []
  (with-server request-info-handler
    (fn [p]
      ;; HEAD is checked separately: it must not return a body, so there is
      ;; nothing to read the method back out of.
      (doseq [[verb kw] [["GET" :get] ["POST" :post] ["PUT" :put]
                         ["DELETE" :delete] ["OPTIONS" :options]
                         ["PATCH" :patch]]]
        (let [raw  (str verb " /x HTTP/1.1\r\nHost: localhost\r\n"
                        "Connection: close\r\n\r\n")
              resp (request p raw)]
          (check (str "method " verb) kw (:request-method (read-string (body-of resp)))))))))

(defn- test-headers []
  (with-server (fn [req] {:status 200 :headers {} :body (pr-str (:headers req))})
    (fn [p]
      (let [raw  (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                      "X-Upper-Case: Value\r\n"
                      "X-Multi: one\r\nX-Multi: two\r\n"
                      "X-Spaced:    padded   \r\n"
                      "Connection: close\r\n\r\n")
            hs   (read-string (body-of (request p raw)))]
        (check "header lower-cased"  "Value" (hs "x-upper-case"))
        (check "repeated headers joined" "one,two" (hs "x-multi"))
        (check "header value trimmed" "padded" (hs "x-spaced"))))))

(defn- test-response-headers []
  (with-server (fn [_] {:status 201
                        :headers {"X-Single" "a" "X-Vector" ["v1" "v2"]}
                        :body "x"})
    (fn [p]
      (let [resp (request p (get-request "/"))]
        (check "custom status" 201 (status-of resp))
        (check "single header" "a" (header-of resp "X-Single"))
        (check-pred "vector header sent twice"
                    #(= 2 (count (filter (fn [l] (str/starts-with? (str/lower-case l) "x-vector:"))
                                         (str/split-lines %))))
                    resp)))))

(defn- test-response-header-cache-contract []
  (let [shared {"X-Shared" "fixed" "Content-Type" "text/plain"}]
    (with-server (fn [request]
                   {:status (case (:uri request)
                              "/created" 201
                              "/invalid-status" "200"
                              200)
                    :headers shared :body (:uri request)})
      (fn [p]
        (doseq [path ["/one" "/two" "/created"]]
          (let [resp (request p (get-request path))]
            (check (str "shared immutable headers stay current: " path)
                   "fixed" (header-of resp "X-Shared"))
            (check (str "shared headers do not cache body: " path)
                   path (body-of resp))
            (check (str "shared headers do not cache status: " path)
                   (if (= path "/created") 201 200) (status-of resp))))
        (check "invalid status fails closed after shared-header cache hits" 500
               (status-of (request p (get-request "/invalid-status")))))))
  (let [framing {"Content-Length" "3"}]
    (with-server (fn [request]
                   {:status 200 :headers framing
                    :body (if (= "/one" (:uri request)) "one" "two")})
      (fn [p]
        (check "reused explicit framing keeps first body" "one"
               (body-of (request p (get-request "/one"))))
        (check "reused explicit framing keeps second body" "two"
               (body-of (request p (get-request "/two")))))))
  (let [invalid {"X-Unsafe" "ok\r\nX-Injected: yes"}]
    (with-server {:handler (fn [_] {:status 200 :headers invalid :body "ok"})
                  :error-logger (fn [_])}
      (fn [p]
        (dotimes [_ 2]
          (let [resp (request p (get-request "/"))]
            (check "reused unsafe headers still fail closed" 500 (status-of resp))
            (check "reused unsafe headers cannot inject a field" nil
                   (header-of resp "X-Injected")))))))
  (let [headers (java.util.HashMap.)]
    (.put headers "X-Dynamic" "first")
    (with-server {:handler (fn [_] {:status 200 :headers headers :body "ok"})
                  :error-logger (fn [_])}
      (fn [p]
        (check "mutable map initial value" "first"
               (header-of (request p (get-request "/")) "X-Dynamic"))
        (.put headers "X-Dynamic" "second")
        (check "mutable map changed value" "second"
               (header-of (request p (get-request "/")) "X-Dynamic"))
        (.put headers "X-Dynamic" "bad\r\nX-Injected: yes")
        (let [resp (request p (get-request "/"))]
          (check "mutable map changed to invalid still fails closed"
                 500 (status-of resp))
          (check "mutable map invalid value cannot inject" nil
                 (header-of resp "X-Injected"))))))
  (let [value (StringBuilder. "first")
        headers {"X-Dynamic" value}]
    (with-server (fn [_] {:status 200 :headers headers :body "ok"})
      (fn [p]
        (check "persistent map with mutable value starts current" "first"
               (header-of (request p (get-request "/")) "X-Dynamic"))
        (.setLength value 0)
        (.append value "second")
        (check "persistent map with mutable value is not cached" "second"
               (header-of (request p (get-request "/")) "X-Dynamic")))))
  (let [headers {"X-Label" "café" "X-Repeated" ["one" "two"]}]
    (with-server (fn [_] {:status 200 :headers headers :body "ok"})
      (fn [p]
        (dotimes [_ 2]
          (let [resp (request p (get-request "/"))]
            (check "cached non-ASCII header uses ASCII replacement" "caf?"
                   (header-of resp "X-Label"))
            (check "cached vector header emits twice" 2
                   (count (re-seq #"(?i)X-Repeated:" resp))))))))
  (let [headers {"X-Large" (apply str (repeat 5000 "a"))}]
    (with-server (fn [_] {:status 200 :headers headers :body "ok"})
      (fn [p]
        (check "oversize cache candidate still uses normal header writer"
               5000
               (count (header-of (request p (get-request "/")) "X-Large"))))))
  ;; A response aspect can replace the sanitized header map while the request
  ;; is active. The wire cache must key that actual map, never the handler's
  ;; source map alone.
  (let [original (var-get #'protocol/sanitize-response)
        replace? (atom false)
        advice (fn [response]
                 (let [[safe problems] (original response)]
                   [(if @replace?
                      (assoc safe :headers {"X-Aspect" "replaced"})
                      safe)
                    problems]))]
    (with-redefs-fn {#'protocol/sanitize-response advice}
      (fn []
        (with-server (fn [_] {:status 200 :headers {"X-Original" "present"}
                              :body "ok"})
          (fn [p]
            (check "aspect sees original headers first" "present"
                   (header-of (request p (get-request "/")) "X-Original"))
            (reset! replace? true)
            (let [resp (request p (get-request "/"))]
              (check "aspect replacement reaches wire" "replaced"
                     (header-of resp "X-Aspect"))
              (check "aspect replacement does not retain cached old field" nil
                     (header-of resp "X-Original")))))))))

(defn- test-response-metadata-fails-closed []
  (with-server
    {:error-logger (fn [_])
     :handler
     (fn [req]
       (case (:uri req)
         "/both" {:status 200
                  :headers {"Content-Length" "5"
                            "Transfer-Encoding" "chunked"}
                  :body "HELLO"}
         "/same-cl" {:status 200
                     :headers {"Content-Length" "5"
                               "content-length" "5"}
                     :body "HELLO"}
         "/empty-cl" {:status 200
                      :headers {"Content-Length" []}
                      :body "HELLO"}
         "/empty-te" {:status 200
                      :headers {"Transfer-Encoding" []}
                      :body "HELLO"}
         "/different-cl" {:status 200
                          :headers {"Content-Length" "5"
                                    "content-length" "6"}
                          :body "HELLO"}
         "/huge-cl" {:status 200
                     :headers {"Content-Length" "9223372036854775808"}
                     :body "x"}
         "/bad-te" {:status 200
                    :headers {"Transfer-Encoding" "gzip"}
                    :body "x"}
         "/bad-status-text" {:status (str "200" (char 13) (char 10)
                                          "X-Injected: yes")
                             :headers {}
                             :body "x"}
         "/bad-status-low" {:status 99 :headers {} :body "x"}
         "/bad-status-high" {:status 1000 :headers {} :body "x"}
         "/bad-status-fraction" {:status 200.5 :headers {} :body "x"}
         "/bad-status-false" {:status false :headers {} :body "x"}
         "/bad-status-nil" {:status nil :headers {} :body "x"}
         {:status 404 :headers {} :body "nf"}))}
    (fn [p]
      (let [resp   (request p (get-request "/both"))
            parsed (model/read-response (model/->octets resp))]
        (check "response Transfer-Encoding wins over Content-Length"
               nil (header-of resp "Content-Length"))
        (check "response Transfer-Encoding is canonical chunked"
               "chunked" (header-of resp "Transfer-Encoding"))
        (check "canonicalized response framing parses cleanly"
               nil (:error parsed))
        (check "canonicalized response keeps the body"
               "HELLO" (model/body-str parsed)))
      (let [resp (request p (get-request "/same-cl"))]
        (check "identical response Content-Length values collapse"
               "5" (header-of resp "Content-Length"))
        (check "collapsed response Content-Length is emitted once"
               1 (count (re-seq #"(?i)content-length:" resp))))
      (doseq [path ["/empty-cl" "/empty-te"]]
        (let [resp (request p (get-request path))]
          (check (str path " derives a length after an empty vector field")
                 "5" (header-of resp "Content-Length"))
          (check (str path " keeps the response body")
                 "HELLO" (body-of resp))))
      (doseq [[path label]
              [["/different-cl" "conflicting response Content-Length"]
               ["/huge-cl" "unrepresentable response Content-Length"]
               ["/bad-te" "unsupported response Transfer-Encoding"]
               ["/bad-status-text" "text response status"]
               ["/bad-status-low" "response status below 100"]
               ["/bad-status-high" "response status above 999"]
               ["/bad-status-fraction" "fractional response status"]
               ["/bad-status-false" "false response status"]
               ["/bad-status-nil" "nil response status"]]]
        (let [resp (request p (get-request path))]
          (check (str label " -> 500") 500 (status-of resp))
          (check (str label " emits one status line")
                 1 (count (re-seq #"HTTP/1\.1 " resp)))
          (check (str label " cannot inject a header")
                 nil (header-of resp "X-Injected")))))))

(defn- test-body-types []
  (with-server (fn [req]
                 (case (:uri req)
                   "/string" {:status 200 :headers {} :body "a string"}
                   "/bytes"  {:status 200 :headers {} :body (utf8 "raw bytes")}
                   "/nil"    {:status 204 :headers {} :body nil}
                   "/seq"    {:status 200 :headers {} :body ["chunk1" "chunk2"]}
                   "/stream" {:status 200 :headers {}
                               :body (java.io.ByteArrayInputStream.
                                      (utf8 "streamed bytes"))}
                   {:status 404 :headers {} :body "nf"}))
    (fn [p]
      (check "string body" "a string"  (body-of (request p (get-request "/string"))))
      (check "bytes body"  "raw bytes" (body-of (request p (get-request "/bytes"))))
      (let [resp (request p (get-request "/nil"))]
        (check "nil body status" 204 (status-of resp))
        (check "nil body empty"  "" (body-of resp))
        ;; RFC 9112 6.2: a 204 must not carry Content-Length at all — not even
        ;; "0". This previously asserted "0", encoding the violation.
        (check "204 sends no Content-Length" nil (header-of resp "Content-Length"))
        (check "204 sends no Transfer-Encoding" nil (header-of resp "Transfer-Encoding")))
      (let [resp (request p (get-request "/seq"))]
        (check "seq body chunked" "chunked" (header-of resp "Transfer-Encoding"))
        (check-pred "seq body content"
                    #(str/includes? % "chunk1") (body-of resp)))
      (let [resp   (request p (get-request "/stream"))
            parsed (model/read-response (model/->octets resp))]
        (check "InputStream body uses chunked framing"
               "chunked" (header-of resp "Transfer-Encoding"))
        (check "InputStream response parses cleanly" nil (:error parsed))
        (check "InputStream body content" "streamed bytes" (model/body-str parsed)))
      (check "404 status" 404 (status-of (request p (get-request "/missing")))))))

(defn- test-guarded-offset-streamable-body []
  (let [prefix  "prefix-guard:"
        payload "only-this-nonzero-offset-range-may-reach-the-wire"
        suffix  ":suffix-guard"
        data    (utf8 (str prefix payload suffix))
        body    (->GuardedOffsetBody data
                                     (alength (utf8 prefix))
                                     (alength (utf8 payload)))]
    (with-server (fn [_] {:status 200 :headers {} :body body})
      (fn [p]
        (let [resp   (request p (get-request "/"))
              parsed (model/read-response (model/->octets resp))]
          (check "offset StreamableBody uses chunked framing"
                 "chunked" (header-of resp "Transfer-Encoding"))
          (check "offset StreamableBody response parses cleanly"
                 nil (:error parsed))
          (check "StreamableBody/coalescing/chunked preserve only the guarded range"
                 payload (model/body-str parsed)))))))

(defn- test-file-body []
  (let [f (java.io.File. "test/jolt/http/test_file.txt")]
    (with-server (fn [_] {:status 200 :headers {"Content-Type" "text/plain"} :body f})
      (fn [p]
        (let [resp (request p (get-request "/"))]
          (check "file status" 200 (status-of resp))
          (check "file uses content-length (not chunked)"
                 (str (.length f)) (header-of resp "Content-Length"))
          (check "file not chunked" nil (header-of resp "Transfer-Encoding"))
          (check "file body" (slurp f) (body-of resp)))))))

(defn- test-request-body []
  (with-server echo-handler
    (fn [p]
      (let [raw  (str "POST /x HTTP/1.1\r\nHost: localhost\r\n"
                      "Content-Length: 11\r\nConnection: close\r\n\r\nhello world")]
        (check "content-length body" "echo:hello world" (body-of (request p raw))))
      (let [raw (str "POST /x HTTP/1.1\r\nHost: localhost\r\n"
                     "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                     "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n")]
        (check "chunked body" "echo:hello world" (body-of (request p raw))))
      (let [raw (str "POST /x HTTP/1.1\r\nHost: localhost\r\n"
                     "Content-Length: 0\r\nConnection: close\r\n\r\n")]
        (check "empty body" "echo:" (body-of (request p raw)))))))

(defn- test-fiber-handler-dispatch []
  (with-server {:handler-dispatch :fiber :pool-size 4 :handler echo-handler}
    (fn [p]
      (let [fixed (str "POST /x HTTP/1.1\r\nHost: localhost\r\n"
                       "Content-Length: 11\r\nConnection: close\r\n\r\nhello world")
            chunked (str "POST /x HTTP/1.1\r\nHost: localhost\r\n"
                         "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                         "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n")]
        (check "fiber handler fixed-length body"
               "echo:hello world" (body-of (request p fixed)))
        (check "fiber handler chunked body"
               "echo:hello world" (body-of (request p chunked))))))
  (with-server {:handler-dispatch :fiber :pool-size 4 :async? true
                :handler (fn [_req respond _raise]
                           (future (respond {:status 200 :headers {} :body "async fiber"})))}
    (fn [p]
      (check "fiber handler async response" "async fiber"
             (body-of (request p (get-request "/")))))))

(defn- test-input-stream-request-body []
  (with-server {:input-stream-body? true
                :stream-queue-size 1
                :handler (fn [req]
                           (let [in (:body req)]
                             {:status 200 :headers {}
                              :body (str (instance? java.io.InputStream in)
                                         ":" (slurp in))}))}
    (fn [p]
      (let [raw (str "POST /x HTTP/1.1\r\nHost: localhost\r\n"
                     "Content-Length: 11\r\nConnection: close\r\n\r\nhello world")]
        (check "opt-in InputStream request body"
               "true:hello world" (body-of (request p raw))))
      (check "opt-in empty InputStream request body"
             "true:" (body-of (request p (get-request "/")))))))

(defn- test-large-request-body []
  (with-server (fn [req] {:status 200 :headers {}
                          :body (str (alength (body/body-bytes (:body req))))})
    (fn [p]
      (let [payload (str/join (repeat 5000 "0123456789"))   ; 50_000 bytes
            raw     (str "POST /x HTTP/1.1\r\nHost: localhost\r\n"
                         "Content-Length: " (count payload) "\r\n"
                         "Connection: close\r\n\r\n" payload)]
        (check "50KB body fully read (backpressure)"
               "50000" (body-of (request p raw)))))))

(defn- test-large-response-body []
  (let [payload (str/join (repeat 20000 "0123456789"))]     ; 200_000 bytes
    (with-server (fn [req]
                   {:status 200
                    :headers {}
                    :body (if (= "/seq" (:uri req))
                            (vec (map #(apply str %)
                                      (partition-all 997 payload)))
                            payload)})
      (fn [p]
        (let [resp (request p (get-request "/"))]
          (check "200KB response length"
                 (str (count payload)) (header-of resp "Content-Length"))
          (check "200KB response body intact" payload (body-of resp)))
        (let [resp (request p (get-request "/seq"))]
          (check "200KB sequential response is chunked"
                 "chunked" (header-of resp "Transfer-Encoding"))
          (let [{:keys [responses error trailing]}
                (model/read-responses (model/->octets resp))]
            (check "200KB sequential response parses cleanly"
                   [nil []] [error trailing])
            (check "200KB sequential response body intact"
                   payload (model/body-str (first responses)))))))))

(defn- test-keep-alive []
  (with-server hello-handler
    (fn [p]
      (let [fd (net/connect-loopback p)]
        (try
          (net/client-send-all fd (utf8 "GET /a HTTP/1.1\r\nHost: localhost\r\n\r\n"))
          (let [r1 (recv-for fd complete-response?)]
            (check "keep-alive first"  200 (status-of r1))
            (check "keep-alive no close header" nil (header-of r1 "Connection")))
          (net/client-send-all fd (utf8 "GET /b HTTP/1.1\r\nHost: localhost\r\n\r\n"))
          (let [r2 (recv-for fd complete-response?)]
            (check "keep-alive second on same conn" 200 (status-of r2)))
          (finally (net/close! fd)))))))

(defn- test-pipelining []
  (with-server hello-handler
    (fn [p]
      (let [fd (net/connect-loopback p)]
        (try
          ;; both requests sent before reading any response
          (net/client-send-all
           fd (utf8 (str "GET /a HTTP/1.1\r\nHost: localhost\r\n\r\n"
                         "GET /b HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")))
          (let [resp (recv-until-eof fd)
                n    (count (re-seq #"HTTP/1\.1 200" resp))]
            (check "pipelined: two responses" 2 n))
          (finally (net/close! fd))))))
  ;; A small synchronous response completes inside the parser's current read
  ;; invocation. Re-queueing resume-reads for every such response is unnecessary
  ;; and used to overflow the bounded control queue on request 33, closing an
  ;; otherwise valid pipeline and then leaving cleanup to read a spent transient.
  (let [n 64
        errors (atom [])]
    (with-server {:handler hello-handler
                  :control-queue-size 32
                  :write-queue-size 128
                  :error-logger (fn [e] (swap! errors conj e))}
      (fn [p]
        (let [fd (net/connect-loopback p)
              raw (apply str
                         (for [i (range n)]
                           (str "GET /" i " HTTP/1.1\r\nHost: localhost\r\n"
                                (when (= i (dec n)) "Connection: close\r\n")
                                "\r\n")))]
          (try
            (net/client-send-all fd (utf8 raw))
            (let [resp (recv-until-eof fd)]
              (check "pipelined: 64 synchronous responses do not overflow controls"
                     n (count (re-seq #"HTTP/1\.1 200" resp)))
              (check "pipelined: control queue stays within capacity"
                     [] (mapv #(-> % ex-data :err) @errors)))
            (finally (net/close! fd))))))))

(defn- test-connection-close []
  (with-server hello-handler
    (fn [p]
      (let [resp (request p (get-request "/"))]
        (check "close requested -> close header" "close" (header-of resp "Connection"))))))

(defn- test-split-request []
  (with-server hello-handler
    (fn [p]
      (let [fd (net/connect-loopback p)]
        (try
          ;; a request split mid-header across two writes must still parse
          (net/client-send-all fd (utf8 "GET / HTTP/1.1\r\nHo"))
          (Thread/sleep 120)
          (net/client-send-all fd (utf8 "st: localhost\r\nConnection: close\r\n\r\n"))
          (check "split request parsed" 200 (status-of (recv-until-eof fd)))
          (finally (net/close! fd))))
      (let [fd (net/connect-loopback p)]
        (try
          ;; The header terminator can arrive as two separate TCP reads. The
          ;; two-byte fast path must leave a lone CR pending until LF arrives.
          (net/client-send-all fd (utf8 (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                         "Connection: close\r\n\r")))
          (Thread/sleep 120)
          (net/client-send-all fd (utf8 "\n"))
          (check "split header terminator parsed" 200
                 (status-of (recv-until-eof fd)))
          (finally (net/close! fd)))))))

(defn- test-errors []
  (with-server hello-handler
    (fn [p]
      (check "bad start line -> 400" 400
             (status-of (request p "NOTAREQUEST\r\n\r\n")))
      (check "missing host -> 400" 400
             (status-of (request p "GET / HTTP/1.1\r\n\r\n")))
      (check "bad http version -> 505" 505
             (status-of (request p "GET / HTTP/1.0\r\nHost: localhost\r\n\r\n")))
      (check "bad header line -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "nocolon\r\n\r\n"))))
      ;; RFC 9112 6.3 — when the final coding is not chunked the body length
      ;; cannot be determined, so this is a 400 (unframeable), not a 501
      ;; (merely unsupported).
      (check "transfer-encoding not ending in chunked -> 400" 400
             (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Transfer-Encoding: gzip\r\n\r\n")))))))

;; --- RFC conformance / request-smuggling hardening -------------------------

(defn- test-head-has-no-body []
  (with-server hello-handler
    (fn [p]
      (let [resp (request p (str "HEAD / HTTP/1.1\r\nHost: localhost\r\n"
                                 "Connection: close\r\n\r\n"))]
        ;; RFC 9110 9.3.2: same headers as the equivalent GET, but no content.
        (check "HEAD status" 200 (status-of resp))
        (check "HEAD keeps Content-Length" "11" (header-of resp "Content-Length"))
        (check "HEAD sends no body" "" (body-of resp))))))

(defn- test-head-keep-alive
  "A body on a HEAD response desynchronises the connection: the client reads
  those bytes as the start of the next response."
  []
  (with-server hello-handler
    (fn [p]
      (let [fd (net/connect-loopback p)]
        (try
          (net/client-send-all fd (utf8 "HEAD /a HTTP/1.1\r\nHost: localhost\r\n\r\n"))
          ;; A HEAD response is complete at the end of the header block: it
          ;; carries the Content-Length a GET would, but no body to wait for.
          (let [r1 (recv-for fd #(str/includes? % "\r\n\r\n"))]
            (check "HEAD keep-alive: no body" "" (body-of r1)))
          (net/client-send-all fd (utf8 "GET /b HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"))
          (let [r2 (recv-until-eof fd)]
            (check "GET after HEAD stays in sync" "Hello World" (body-of r2)))
          (finally (net/close! fd)))))))

(defn- test-request-smuggling-hardening []
  (with-server echo-handler
    (fn [p]
      ;; RFC 9112 6.3 — ambiguous framing must be rejected, not guessed at.
      (check "Content-Length + Transfer-Encoding -> 400" 400
             (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Content-Length: 6\r\n"
                                        "Transfer-Encoding: chunked\r\n"
                                        "Connection: close\r\n\r\n0\r\n\r\n"))))
      (check "conflicting duplicate Content-Length -> 400" 400
             (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Content-Length: 5\r\nContent-Length: 6\r\n"
                                        "Connection: close\r\n\r\nhello"))))
      (check "identical duplicate Content-Length is accepted" "echo:hello"
             (body-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                      "Content-Length: 5\r\nContent-Length: 5\r\n"
                                      "Connection: close\r\n\r\nhello"))))
      (check "non-numeric Content-Length -> 400" 400
             (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Content-Length: abc\r\n"
                                        "Connection: close\r\n\r\n"))))
      ;; RFC 9112 5.1 — whitespace between field name and colon must be rejected.
      (check "whitespace before colon -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Foo : bar\r\nConnection: close\r\n\r\n")))))))

(defn- test-chunked-trailers-and-extensions []
  (with-server echo-handler
    (fn [p]
      (check "chunk extensions are ignored" "echo:hello"
             (body-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                      "Transfer-Encoding: chunked\r\n"
                                      "Connection: close\r\n\r\n"
                                      "5;ext=1\r\nhello\r\n0\r\n\r\n"))))
      (check "trailer section is consumed" "echo:hello"
             (body-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                      "Transfer-Encoding: chunked\r\n"
                                      "Connection: close\r\n\r\n"
                                      "5\r\nhello\r\n0\r\nX-Trailer: v\r\n\r\n"))))))
  ;; The real hazard: unconsumed trailer bytes are read as the next request.
  (with-server echo-handler
    (fn [p]
      (let [fd (net/connect-loopback p)]
        (try
          (net/client-send-all
           fd (utf8 (str "POST /a HTTP/1.1\r\nHost: localhost\r\n"
                         "Transfer-Encoding: chunked\r\n\r\n"
                         "5\r\nhello\r\n0\r\nX-Trailer: v\r\n\r\n"
                         "POST /b HTTP/1.1\r\nHost: localhost\r\n"
                         "Content-Length: 5\r\nConnection: close\r\n\r\nworld")))
          (let [resp (recv-until-eof fd)]
            (check "trailers do not corrupt the next request" 2
                   (count (re-seq #"HTTP/1\.1 200" resp))))
          (finally (net/close! fd)))))))

;; Rules ported from cispa/http-conformance (MIT), the test suite from "Who's
;; Breaking the Rules? Studying Conformance to the HTTP Specifications and its
;; Security Impact" (ACM AsiaCCS 2024). Only the rules that an adapter is
;; responsible for are included; the rest of their 106 govern things a Ring
;; application emits (cookies, CSP, CORS, caching), not the server.
(defn- test-conformance-message-syntax []
  (with-server hello-handler
    (fn [p]
      ;; RFC 9112 2.2 — ignore empty line(s) before the request-line.
      (check "leading CRLF is ignored" 200
             (status-of (request p (str "\r\nGET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Connection: close\r\n\r\n"))))
      ;; RFC 9112 5.2 — obs-fold must be rejected by a non-proxy.
      (check "obs-fold / leading whitespace header -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\n Host: localhost\r\n"
                                        "Connection: close\r\n\r\n"))))
      ;; RFC 9112 2.2 — a bare CR is not a line terminator.
      (check "bare CR in header value -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "X-Bad: a" (char 13) "b\r\n"
                                        "Connection: close\r\n\r\n"))))
      ;; RFC 9110 5.6.2 — a field name is a token.
      (check "space inside field name -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "X Bad: v\r\nConnection: close\r\n\r\n"))))
      (check "control char in field name -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "X" (char 1) "Bad: v\r\nConnection: close\r\n\r\n"))))
      (check "all RFC token punctuation remains valid" 200
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "X!#$%&'*+-.^_`|~: v\r\nConnection: close\r\n\r\n"))))
      (check "HTAB inside a field value remains valid" 200
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "X-Value: a" (char 9) "b\r\n"
                                        "Connection: close\r\n\r\n"))))
      (check "DEL in a field value -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "X-Value: a" (char 127) "b\r\n"
                                        "Connection: close\r\n\r\n"))))
      ;; RFC 9112 3.2 — exactly one Host.
      (check "duplicate Host -> 400" 400
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n"
                                        "Connection: close\r\n\r\n")))))))

(defn- test-conformance-no-content-statuses []
  (with-server (fn [req]
                 (case (:uri req)
                   ;; a handler that wrongly supplies framing headers on a 204
                   "/204" {:status 204
                           :headers {"Content-Length" "5" "Transfer-Encoding" "chunked"}
                           :body nil}
                   "/304" {:status 304 :headers {} :body nil}
                   {:status 200 :headers {} :body "x"}))
    (fn [p]
      (let [resp (request p (get-request "/204"))]
        ;; RFC 9112 6.2 — never on a 1xx or 204, even if the handler asked.
        (check "204 strips Content-Length" nil (header-of resp "Content-Length"))
        (check "204 strips Transfer-Encoding" nil (header-of resp "Transfer-Encoding"))
        (check "204 has no body" "" (body-of resp)))
      (let [resp (request p (get-request "/304"))]
        (check "304 status" 304 (status-of resp))
        (check "304 has no body" "" (body-of resp))))))

(defn- test-response-header-injection
  "HTTP response splitting (CWE-113). A handler that puts unescaped input into
  a header value must not be able to forge headers or a second response."
  []
  (let [logged (atom [])]
    (with-server {:error-logger (fn [e] (swap! logged conj e))
                  :handler
                  (fn [req]
                    (case (:uri req)
                      "/crlf" {:status 200
                               :headers {"X-Evil" (str "a" (char 13) (char 10)
                                                       "X-Injected: yes")}
                               :body "i"}
                      "/lf"   {:status 200
                               :headers {"X-Evil" (str "a" (char 10) "X-Injected: yes")}
                               :body "i"}
                      "/cr"   {:status 200
                               :headers {"X-Evil" (str "a" (char 13) "b")}
                               :body "i"}
                      "/nul"  {:status 200
                               :headers {"X-Evil" (str "a" (char 0) "b")}
                               :body "i"}
                      "/name" {:status 200 :headers {"X Bad" "v"} :body "i"}
                      {:status 200 :headers {} :body "x"}))}
      (fn [p]
        (doseq [[path label] [["/crlf" "CRLF"] ["/lf" "LF"]
                              ["/cr" "CR"] ["/nul" "NUL"]]]
          (let [resp (request p (get-request path))]
            (check (str label " in header value -> 500") 500 (status-of resp))
            (check (str label " header is not injected") nil
                   (header-of resp "X-Injected"))))
        (check "non-token response field name -> 500" 500
               (status-of (request p (get-request "/name"))))
        (check "unsafe response header was logged" true (pos? (count @logged)))))))

;; Adversarial cases covering the parsing-discrepancy classes catalogued by the
;; HTTP Garden project (arXiv:2405.17737), which found 100+ such bugs across
;; widely deployed servers. HTTP Garden itself is GPLv3, so nothing is copied
;; from it: these are the bug *classes* it documents, with payloads written here
;; from the RFC grammar. Each class below has produced a real CVE somewhere.
(defn- test-smuggling-chunk-size
  "Classes 1/22/25/32: chunk-size parsed by a permissive numeric routine.
  `parseLong` accepts a leading '+', `strtoll` accepts '0x' and '-', so a
  front-end and a back-end can disagree about where a chunk ends."
  []
  (with-server echo-handler
    (fn [p]
      (doseq [[label size] [["'+5'" "+5"] ["'-5'" "-5"] ["'0x5'" "0x5"]
                            ["' 5' (leading OWS)" " 5"] ["empty" ""]
                            ["'5_'" "5_"] ["'5 '" "5 "]]]
        (check (str "chunk-size " label " -> 400") 400
               (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                          "Transfer-Encoding: chunked\r\n\r\n"
                                          size "\r\nhello\r\n0\r\n\r\n")))))
      ;; and the well-formed forms still work, including uppercase hex
      (check "chunk-size 'A' (hex) accepted" "echo:aaaaaaaaaa"
             (body-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                      "Transfer-Encoding: chunked\r\n"
                                      "Connection: close\r\n\r\n"
                                      "A\r\naaaaaaaaaa\r\n0\r\n\r\n")))))))

(defn- test-smuggling-content-length
  "Classes 10/16/26/29/32: Content-Length parsed permissively. A negative value
  has been used to drive servers into an infinite busy loop."
  []
  (with-server echo-handler
    (fn [p]
      (doseq [[label v] [["'+5'" "+5"] ["'-5'" "-5"] ["empty" ""]
                         ["'5abc'" "5abc"] ["'0x5'" "0x5"] ["'5_'" "5_"]]]
        (check (str "Content-Length " label " -> 400") 400
               (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                          "Content-Length: " v "\r\n"
                                          "Connection: close\r\n\r\nhello"))))))))

(defn- test-smuggling-transfer-encoding
  "Classes 11/21/44: multiple or unusual transfer codings. Anything that is not
  exactly `chunked` must be refused rather than guessed at."
  []
  (with-server echo-handler
    (fn [p]
      ;; Two distinct outcomes, per RFC 9112 6.1/6.3:
      ;;   final coding is not chunked -> 400, the body cannot be framed at all
      ;;   final coding is chunked but other codings apply -> 501, unsupported
      (doseq [[label v expected] [["duplicated chunked" "chunked, chunked" 501]
                                  ["',chunked'"         ",chunked"         501]
                                  ["'gzip, chunked'"    "gzip, chunked"    501]
                                  ["unknown coding"     "bogus"            400]
                                  ["'chunked, gzip'"    "chunked, gzip"    400]]]
        (check (str "Transfer-Encoding " label " -> " expected) expected
               (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                          "Transfer-Encoding: " v "\r\n\r\n"
                                          "0\r\n\r\n"))))))))

(defn- test-smuggling-request-line
  "Classes 5/6/15/24/40: method and version taken as their longest valid prefix,
  or not validated at all."
  []
  (with-server hello-handler
    (fn [p]
      (doseq [[label m] [["'GE(T'" "GE(T"] ["'GET\\x0b'" (str "GET" (char 11))]
                         ["empty" ""] ["'GET,POST'" "GET,POST"]
                         ["'GET\\x00'" (str "GET" (char 0))]]]
        (check (str "method " label " rejected") true
               (contains? #{400 501} (status-of
                                      (request p (str m " / HTTP/1.1\r\nHost: localhost\r\n"
                                                      "Connection: close\r\n\r\n"))))))
      (doseq [v ["HTTP/1.10" "HTTP/9.9" "HTTP/1.1x" "HTTP/01.1" "http/1.1"]]
        (check (str "version " v " -> 505") 505
               (status-of (request p (str "GET / " v "\r\nHost: localhost\r\n"
                                          "Connection: close\r\n\r\n"))))))))

(defn- test-smuggling-pipelining
  "Classes 45/48: a pipelined request must not be swallowed as the body of a
  preceding Content-Length: 0 request, and a bad request after a good one must
  not lose the good one's response."
  []
  (with-server hello-handler
    (fn [p]
      (let [resp (request p (str "POST /a HTTP/1.1\r\nHost: localhost\r\n"
                                 "Content-Length: 0\r\n\r\n"
                                 "GET /b HTTP/1.1\r\nHost: localhost\r\n"
                                 "Connection: close\r\n\r\n"))]
        (check "CL:0 does not swallow the pipelined request" 2
               (count (re-seq #"HTTP/1\.1 200" resp))))
      (let [resp (request p (str "GET /a HTTP/1.1\r\nHost: localhost\r\n\r\n"
                                 "BADREQUEST\r\n\r\n"))]
        (check "good request answered before the bad one" true
               (str/includes? resp "200"))
        (check "bad pipelined request gets an error" true
               (str/includes? resp "400"))))))

;; --- parser vectors --------------------------------------------------------
;; Table-driven request-parsing checks in the style of Go's
;; net/http/readrequest_test.go and the h11 test-suite: a raw byte stream in,
;; the parsed request fields out. Written here rather than copied.
(def ^:private parse-vectors
  [{:label "simple GET"
    :raw   "GET /path HTTP/1.1\r\nHost: h\r\n\r\n"
    :want  {:request-method :get :uri "/path" :query-string nil}}
   {:label "query string"
    :raw   "GET /p?a=1&b=2 HTTP/1.1\r\nHost: h\r\n\r\n"
    :want  {:request-method :get :uri "/p" :query-string "a=1&b=2"}}
   {:label "empty query string"
    :raw   "GET /p? HTTP/1.1\r\nHost: h\r\n\r\n"
    :want  {:request-method :get :uri "/p" :query-string ""}}
   {:label "root"
    :raw   "GET / HTTP/1.1\r\nHost: h\r\n\r\n"
    :want  {:uri "/"}}
   {:label "encoded path is not decoded"
    :raw   "GET /a%2Fb%20c HTTP/1.1\r\nHost: h\r\n\r\n"
    :want  {:uri "/a%2Fb%20c"}}
   {:label "asterisk-form target"
    :raw   "OPTIONS * HTTP/1.1\r\nHost: h\r\n\r\n"
    :want  {:request-method :options :uri "*"}}
   {:label "lowercase method is distinct"
    :raw   "get / HTTP/1.1\r\nHost: h\r\n\r\n"
    :want  {:request-method :get}}
   {:label "header name case folded"
    :raw   "GET / HTTP/1.1\r\nHost: h\r\nX-MiXeD: v\r\n\r\n"
    :want  {:headers {"x-mixed" "v"}}}
   {:label "header value OWS trimmed"
    :raw   "GET / HTTP/1.1\r\nHost: h\r\nX-A:   v \r\n\r\n"
    :want  {:headers {"x-a" "v"}}}
   {:label "repeated headers comma-joined"
    :raw   "GET / HTTP/1.1\r\nHost: h\r\nX-A: 1\r\nX-A: 2\r\n\r\n"
    :want  {:headers {"x-a" "1,2"}}}
   {:label "empty header value"
    :raw   "GET / HTTP/1.1\r\nHost: h\r\nX-A:\r\n\r\n"
    :want  {:headers {"x-a" ""}}}
   {:label "colon inside header value"
    :raw   "GET / HTTP/1.1\r\nHost: h\r\nX-A: a:b\r\n\r\n"
    :want  {:headers {"x-a" "a:b"}}}
   {:label "tab as OWS in value"
    :raw   "GET / HTTP/1.1\r\nHost: h\r\nX-A:\tv\r\n\r\n"
    :want  {:headers {"x-a" "v"}}}])

(defn- test-parser-vectors []
  (with-server (fn [req]
                 {:status 200 :headers {}
                  :body (pr-str (select-keys req [:request-method :uri
                                                  :query-string :headers]))})
    (fn [p]
      (doseq [{:keys [label raw want]} parse-vectors]
        (let [resp (request p (str/replace raw "\r\n\r\n"
                                           "\r\nConnection: close\r\n\r\n"))
              got  (some-> (body-of resp) read-string)]
          (if (nil? got)
            (check (str "parse: " label) want :no-response)
            ;; compare only the keys the vector pins down; headers are compared
            ;; as a subset so a vector need not list Host/Connection.
            (check (str "parse: " label)
                   want
                   (reduce-kv (fn [m k v]
                                (assoc m k (if (= k :headers)
                                             (select-keys (:headers got) (keys v))
                                             (get got k))))
                              {} want))))))))

;; Found by h1spec (MIT), an HTTP/1.1 conformance checker in the spirit of
;; h2spec, pointed at a running server.
(defn- half-close-request
  "Send a request, shut down the write side, and read until the server closes —
  the pattern many HTTP clients use. The server must still answer."
  [p raw]
  (let [fd (net/connect-loopback p)]
    (try
      (net/client-send-all fd (utf8 raw))
      (net/shutdown-write! fd)
      (recv-until-eof fd)
      (finally (net/close! fd)))))

(defn- test-half-close []
  (with-server (fn [req]
                 (if (= :post (:request-method req))
                   {:status 200 :headers {}
                    :body (str "posted:" (body/body-string (:body req) "UTF-8"))}
                   {:status 200 :headers {} :body "Hello World"}))
    (fn [p]
      ;; Closing on EOF would discard the response to the request just sent.
      (check "half-close GET answered" "Hello World"
             (body-of (half-close-request p "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n")))
      ;; The streaming path is the harder case: the handler runs on another
      ;; thread, so at EOF the reactor sees no work in flight.
      (check "half-close POST answered" "posted:hello"
             (body-of (half-close-request
                       p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                              "Content-Length: 5\r\n\r\nhello"))))
      (check "half-close chunked answered" "posted:hello"
             (body-of (half-close-request
                       p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                              "Transfer-Encoding: chunked\r\n\r\n"
                              "5\r\nhello\r\n0\r\n\r\n"))))
      (check "half-close error answered" 400
             (status-of (half-close-request p "GET / HTTP/1.1\r\n\r\n"))))))

(defn- test-incomplete-request-eof-is-terminal []
  (with-server echo-handler
    (fn [p]
      (doseq [[label raw]
              [["partial request line"
                "GET / HTT"]
               ["partial header field"
                "GET / HTTP/1.1\r\nHost: h\r\nX-Part"]
               ["missing end of header section"
                "GET / HTTP/1.1\r\nHost: h\r\n"]
               ["short fixed-length body"
                (str "POST / HTTP/1.1\r\nHost: h\r\n"
                     "Content-Length: 5\r\nConnection: close\r\n\r\nabc")]
               ["partial chunk-size line"
                (str "POST / HTTP/1.1\r\nHost: h\r\n"
                     "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n5")]
               ["short chunk data"
                (str "POST / HTTP/1.1\r\nHost: h\r\n"
                     "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                     "5\r\nabc")]
               ["partial chunk data terminator"
                (str "POST / HTTP/1.1\r\nHost: h\r\n"
                     "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                     "5\r\nhello\r")]
               ["partial trailer section"
                (str "POST / HTTP/1.1\r\nHost: h\r\n"
                     "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                     "0\r\nX-Trailer: v\r\n")]]]
        (let [resp (half-close-request p raw)]
          (check (str label " at EOF -> 400") 400 (status-of resp))
          (check (str label " gets exactly one terminal response")
                 1 (count (re-seq #"HTTP/1\.1 " resp))))))))

(defn- test-expect-continue []
  (with-server (fn [req] {:status 200 :headers {}
                          :body (str "got:" (body/body-string (:body req) "UTF-8"))})
    (fn [p]
      (let [fd (net/connect-loopback p)]
        (try
          ;; RFC 9110 10.1.1 — the client waits for permission before sending
          ;; the body; without the interim response it stalls until its own
          ;; timeout (curl does this for bodies over 1KB).
          (net/client-send-all
           fd (utf8 (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                         "Content-Length: 5\r\nExpect: 100-continue\r\n\r\n")))
          (let [interim (recv-for fd #(str/includes? % "\r\n\r\n"))]
            (check "Expect: 100-continue gets interim 100" 100 (status-of interim)))
          (net/client-send-all fd (utf8 "hello"))
          (let [final (recv-for fd complete-response?)]
            (check "body accepted after 100" "got:hello" (body-of final)))
          (finally (net/close! fd))))
      ;; RFC 9110 10.1.1 — an expectation we do not understand is a 417.
      (check "unknown expectation -> 417" 417
             (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Content-Length: 0\r\n"
                                        "Expect: something-else\r\n"
                                        "Connection: close\r\n\r\n")))))))

(defn- test-invalid-host-value []
  (with-server hello-handler
    (fn [p]
      ;; RFC 9112 3.2 — a Host that is not a valid host[:port] is a 400.
      (doseq [[label h] [["space in host" "bad host"]
                         ["tab in host" (str "bad" (char 9) "host")]]]
        (check (str label " -> 400") 400
               (status-of (request p (str "GET / HTTP/1.1\r\nHost: " h "\r\n"
                                          "Connection: close\r\n\r\n")))))
      (check "host with port still accepted" 200
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: example.com:8080\r\n"
                                        "Connection: close\r\n\r\n"))))
      (check "IPv6 literal host accepted" 200
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: [::1]:80\r\n"
                                        "Connection: close\r\n\r\n")))))))

(defn- test-chunk-terminator []
  (with-server echo-handler
    (fn [p]
      ;; chunk-data must be followed by CRLF; skipping two bytes unchecked
      ;; silently accepts a mis-sized chunk, which is how a desync gets through.
      (check "chunk data not followed by CRLF -> 400" 400
             (status-of (request p (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                                        "Transfer-Encoding: chunked\r\n\r\n"
                                        "5\r\nhello0\r\n\r\n")))))))

(defn- test-oversized []
  (let [buf-size 1024
        uri-fixed (count "GET / HTTP/1.1\r\n")
        header-fixed (count "X-Big: \r\n")]
    (with-server {:handler hello-handler :read-buffer-size buf-size}
    (fn [p]
      (check "request line at read-buffer capacity is accepted" 200
             (status-of
              (request p (str "GET /" (str/join (repeat (- buf-size uri-fixed) "x"))
                              " HTTP/1.1\r\nHost: localhost\r\n"
                              "Connection: close\r\n\r\n"))))
      (check "request line one byte over read-buffer capacity -> 414" 414
             (status-of
              (request p (str "GET /" (str/join (repeat (inc (- buf-size uri-fixed)) "x"))
                              " HTTP/1.1\r\nHost: localhost\r\n\r\n"))))
      (check "header line at read-buffer capacity is accepted" 200
             (status-of
              (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\nX-Big: "
                              (str/join (repeat (- buf-size header-fixed) "y"))
                              "\r\nConnection: close\r\n\r\n"))))
      (check "header line one byte over read-buffer capacity -> 431" 431
             (status-of
              (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\nX-Big: "
                              (str/join (repeat (inc (- buf-size header-fixed)) "y"))
                              "\r\n\r\n"))))
      (check "long uri -> 414" 414
             (status-of (request p (str "GET /" (str/join (repeat 2000 "x"))
                                        " HTTP/1.1\r\nHost: localhost\r\n\r\n"))))
      (check "long header -> 431" 431
             (status-of (request p (str "GET / HTTP/1.1\r\nHost: localhost\r\n"
                                        "X-Big: " (str/join (repeat 2000 "y"))
                                        "\r\n\r\n"))))))))

(defn- test-aggregate-header-limits []
  ;; The section-byte limit counts every field's CRLF and the final blank CRLF.
  ;; "Host: h\r\nX: 12345\r\n\r\n" is therefore exactly 21 octets.
  (with-server {:handler hello-handler :max-header-bytes 21 :max-header-count 10}
    (fn [p]
      (check "aggregate header bytes accept the exact boundary"
             200
             (status-of
              (request p "GET / HTTP/1.1\r\nHost: h\r\nX: 12345\r\n\r\n" true)))))
  (with-server {:handler hello-handler :max-header-bytes 20 :max-header-count 10}
    (fn [p]
      (check "aggregate header bytes reject boundary plus one"
             431
             (status-of
              (request p "GET / HTTP/1.1\r\nHost: h\r\nX: 12345\r\n\r\n" true)))))
  (with-server {:handler hello-handler :max-header-bytes 1024 :max-header-count 2}
    (fn [p]
      (check "aggregate header count accepts the exact boundary"
             200
             (status-of
              (request p "GET / HTTP/1.1\r\nHost: h\r\nX: v\r\n\r\n" true)))
      (check "aggregate header count rejects boundary plus one"
             431
             (status-of
              (request p
                       "GET / HTTP/1.1\r\nHost: h\r\nX: v\r\nY: v\r\n\r\n"
                       true))))))

(defn- test-content-length-overflow []
  (let [invoked (atom 0)]
    (with-server
      (fn [_]
        (swap! invoked inc)
        {:status 200 :headers {} :body "unexpected"})
      (fn [p]
        (let [resp (request p
                            (str "POST / HTTP/1.1\r\nHost: h\r\n"
                                 "Content-Length: 9223372036854775808\r\n"
                                 "Connection: close\r\n\r\n"))]
          (check "Content-Length above signed long -> 400" 400 (status-of resp))
          (check "overflowing Content-Length never reaches the handler"
                 0 @invoked))))))

(defn- test-exception-handling []
  (with-server {:handler (fn [_] (throw (ex-info "boom" {})))
                :error-logger (fn [_])}
    (fn [p]
      (let [resp (request p (get-request "/"))]
        (check "handler exception -> 500" 500 (status-of resp))
        (check "500 body" "Internal Server Error" (body-of resp))))))

(defn- test-close-after-spent-parser-state []
  (let [logged  (atom [])
        cause   (ex-info "original parser failure" {:err ::original})
        state   (transient {::protocol/chan :unreachable})
        handler (protocol/tcp-handler
                 (fn [_] nil)
                 {:error-logger #(swap! logged conj %)})
        _       (persistent! state)]
    (check "close cleanup tolerates parser state spent by the original failure"
           :ok
           (try (handler state cause) :ok (catch :default _ :threw)))
    (check "close cleanup preserves the original error"
           ["original parser failure"]
           (mapv ex-message @logged))))

(defn- test-peer-disconnect-is-not-logged []
  (let [logged  (atom [])
        handler (protocol/tcp-handler
                 (fn [_] nil)
                 {:error-logger #(swap! logged conj %)})]
    (handler {} (ex-info "peer reset" {:jolt.net/kind :connection-reset}))
    (handler {} (ex-info "socket retired" {:err :teensyp.server/socket-closed}
                              (ex-info "peer reset"
                                       {:jolt.net/kind :connection-reset})))
    (check "peer disconnect is normal response cancellation" [] @logged)
    (handler {} (ex-info "application failure" {:err ::application-failure}))
    (check "non-peer failures still reach the error logger"
           ["application failure"]
           (mapv ex-message @logged))))

(defn- test-custom-error-handler []
  (with-server {:handler (fn [_] (throw (ex-info "boom" {})))
                :error-logger (fn [_])
                :error-handler (fn [_req respond _ex]
                                 (respond {:status 503 :headers {} :body "custom"}))}
    (fn [p]
      (let [resp (request p (get-request "/"))]
        (check "custom error status" 503 (status-of resp))
        (check "custom error body" "custom" (body-of resp))))))

(defn- test-async-handler []
  (with-server {:async? true
                :handler (fn [_req respond _raise]
                           (future (Thread/sleep 60)
                                   (respond {:status 200 :headers {} :body "async!"})))}
    (fn [p]
      (let [resp (request p (get-request "/"))]
        (check "async status" 200 (status-of resp))
        (check "async body" "async!" (body-of resp))))))

(defn- test-async-streamable-bodies-finalize []
  (let [custom-open (->GuardedOffsetBody
                     (utf8 "prefix-custom-open-suffix")
                     (alength (utf8 "prefix-"))
                     (alength (utf8 "custom-open")))]
  (with-server
    {:async? true
     :handler
     (fn [req respond _raise]
       (future
         (respond
          {:status 200
           :headers {}
           :body (case (:uri req)
                   "/seq" ["abc" "def"]
                   "/custom-open" custom-open
                   "/custom-close" (->SelfClosingBody (utf8 "custom-close"))
                   ["missing"])})))}
    (fn [p]
      (doseq [[path expected] [["/seq" "abcdef"]
                               ["/custom-open" "custom-open"]
                               ["/custom-close" "custom-close"]]]
        (let [wire   (request p (get-request path))
              {:keys [responses error trailing]}
              (model/read-responses (model/->octets wire))
              parsed (first responses)]
          (check (str "async " path " response is fully terminated")
                 [nil [] 1] [error trailing (count responses)])
          (check (str "async " path " response body is intact")
                 expected (model/body-str parsed))
          (check (str "async " path " emits exactly one status line")
                 1 (count (re-seq #"HTTP/1\.1 " wire)))))))))

(defn- test-flushable-stream-emits-before-close []
  (let [flushed (promise)
        release (promise)
        stream (->FlushBeforeCloseBody flushed release)]
    (with-server (fn [_] {:status 200
                          :headers {"Content-Type" "text/event-stream"}
                          :body stream})
      (fn [p]
        (let [fd (net/connect-loopback p)]
          (try
            (net/client-send-all fd (utf8 (get-request "/events")))
            (check "live body reaches its explicit flush boundary"
                   true (deref flushed 2000 false))
            (let [received (future (some-> (net/client-recv fd 8192) ->str))
                  prefix (deref received 2000 :timeout)]
              (check "flushed live event arrives before response close"
                     true
                     (and (string? prefix)
                          (str/includes? prefix "event: ready\n\n"))))
            (finally
              (deliver release true)
              (net/close! fd))))))))

(defn- test-async-raise []
  (with-server {:async? true
                :error-logger (fn [_])
                :handler (fn [_req _respond raise]
                           (future (Thread/sleep 40) (raise (ex-info "async boom" {}))))}
    (fn [p]
      (check "async raise -> 500" 500 (status-of (request p (get-request "/")))))))

(defn- test-async-synchronous-throw []
  (let [logged (atom [])]
    (with-server {:async? true
                  :error-logger #(swap! logged conj %)
                  :handler (fn [_request _respond _raise]
                             (throw (ex-info "async handler threw" {})))}
      (fn [p]
        (check "bodyless async handler throw -> 500"
               500
               (status-of (request p (get-request "/throw"))))
        (check "streaming-request async handler throw -> 500"
               500
               (status-of
                (request p
                         (str "POST /throw HTTP/1.1\r\n"
                              "Host: localhost\r\n"
                              "Content-Length: 3\r\n"
                              "Connection: close\r\n\r\nabc"))))
        (check "both synchronous async-handler failures remain observable"
               ["async handler threw" "async handler threw"]
               (mapv ex-message @logged))))))

(defn- test-concurrency
  "The pool-size deadlock guard: many simultaneous connections, each with a
  handler slow enough that they overlap."
  []
  (with-server {:handler (fn [_] (Thread/sleep 120)
                           {:status 200 :headers {} :body "concurrent"})}
    (fn [p]
      (let [n       24
            results (atom [])
            fs      (doall
                     (for [_ (range n)]
                       (future
                         (try
                           (let [r (request p (get-request "/"))]
                             (swap! results conj (status-of r)))
                           (catch :default e
                             (swap! results conj (str "ERR " (ex-message e))))))))]
        (doseq [f fs] (deref f))
        (check (str n " concurrent requests all 200")
               (repeat n 200) (seq @results))))))

(defn- test-pool-size-concurrent-sequential-responses []
  ;; Every handler in the bounded pool reaches the generic sequential-body path
  ;; together. Each then blocks on socket write completion; only TCP's separate
  ;; callback executor can release them.
  (let [pool-size 3
        started   (atom 0)
        release   (promise)
        part      (apply str (repeat 997 "x"))
        parts     (vec (repeat 201 part))
        payload   (apply str parts)
        handler   (fn [_]
                    (when (= pool-size (swap! started inc))
                      (deliver release true))
                    (deref release 3000 :timeout)
                    {:status 200 :headers {} :body parts})]
    (with-server {:handler handler :pool-size pool-size}
      (fn [p]
        (let [calls   (mapv (fn [_]
                              (future (request p (get-request "/seq"))))
                            (range pool-size))
              results (mapv #(deref % 15000 :timeout) calls)]
          (check "exactly pool-size sequential handlers overlap"
                 pool-size @started)
          (check "pool-size sequential responses all complete"
                 false (boolean (some #(= :timeout %) results)))
          (check "pool-size 200KB sequential responses stay byte-exact"
                 (vec (repeat pool-size payload))
                 (mapv (fn [resp]
                         (when (string? resp)
                           (model/body-str
                            (model/read-response (model/->octets resp)))))
                       results)))))))

(defn- test-executor-ownership-and-idempotent-stop []
  (let [srv   (http/run-server hello-handler :port 0 :reuse-address? true)
        owned (get-in srv [:srv :executor])]
    (try
      (check "HTTP-created executor starts live" false (.isShutdown owned))
      (check "first stop succeeds" nil (http/stop-server srv))
      (check "HTTP-created executor is adopted and shut down"
             true (.isShutdown owned))
      (check "stop is idempotent after complete cleanup"
             nil (http/stop-server srv))
      (finally
        (when @(:running? srv) (http/stop-server srv))
        (when-not (.isShutdown owned) (.shutdown owned)))))
  (let [borrowed (java.util.concurrent.Executors/newFixedThreadPool 2)
        srv      (http/run-server hello-handler :port 0 :reuse-address? true
                                  :executor borrowed)]
    (try
      (http/stop-server srv)
      (check "supplied executor remains borrowed by default"
             false (.isShutdown borrowed))
      (finally
        (when @(:running? srv) (http/stop-server srv))
        (.shutdown borrowed))))
  (let [adopted (java.util.concurrent.Executors/newFixedThreadPool 2)
        srv     (http/run-server hello-handler :port 0 :reuse-address? true
                                 :executor adopted :shutdown-executor? true)]
    (try
      (http/stop-server srv)
      (check "supplied executor can be explicitly adopted"
             true (.isShutdown adopted))
      (finally
        (when @(:running? srv) (http/stop-server srv))
        (when-not (.isShutdown adopted) (.shutdown adopted))))))

(defn- test-stop-unblocks-incomplete-streaming-body []
  (let [first-chunk (promise)
        finished    (promise)
        handler     (fn [req _respond _raise]
                      (let [request-body (:body req)
                            first        (body/body-recv request-body)]
                        (deliver first-chunk (->str first))
                        ;; This second receive is deliberately blocked until
                        ;; TCP invokes the connection close arity and HTTP closes
                        ;; the request-body channel.
                        (deliver finished
                                 (nil? (body/body-recv request-body)))))
        srv         (http/run-server handler :async? true :port 0
                                     :reuse-address? true
                                     :stop-timeout-ms 3000)
        client      (net/connect-loopback (:port srv))]
    (try
      (net/client-send-all
       client
       (utf8 (str "POST / HTTP/1.1\r\nHost: localhost\r\n"
                  "Content-Length: 100\r\n\r\nabc")))
      (check "streaming handler receives the available prefix"
             "abc" (deref first-chunk 2000 :timeout))
      (let [stopping (future (http/stop-server srv))]
        (check "stop completes with an incomplete streaming request"
               nil (deref stopping 5000 :timeout))
        (check "stop closes the request-body channel and unblocks its handler"
               true (deref finished 1000 false)))
      (finally
        (net/close! client)
        (when @(:running? srv) (http/stop-server srv))))))

(defn- test-peer-reset-unblocks-streaming-response []
  ;; Inject a failed outcome at the TCP completion boundary after the request
  ;; is sent. The transport's own tests cover socket write failures; this pins
  ;; the HTTP sink and async callback path without timing a kernel RST.
  (let [native-completion tcp/write-completion
        fail?        (atom false)
        started      (promise)
        release      (promise)
        observed     (promise)
        reset-ex     (ex-info "synthetic peer reset"
                              {:jolt.net/kind :connection-reset})
        chunk        (byte-array 65536)
        handler      (fn [_req respond _raise]
                       (deliver started true)
                       @release
                       (try
                         (respond {:status 200 :headers {} :body [chunk chunk]})
                         (deliver observed :returned)
                         (catch :default e
                           (deliver observed e))))]
    (with-redefs
      [tcp/write-completion
       (fn [socket buffer]
         (if @fail?
           (let [completion (promise)]
             (deliver completion {:status :failed :exception reset-ex})
             completion)
           (native-completion socket buffer)))]
      (let [srv    (http/run-server handler :async? true :port 0
                                    :reuse-address? true
                                    :error-logger (fn [_])
                                    :stop-timeout-ms 3000)
            client (net/connect-loopback (:port srv))]
        (try
          (net/client-send-all client (utf8 (get-request "/reset")))
          (check "peer-reset handler reached its deterministic gate"
                 true (deref started 2000 false))
          (reset! fail? true)
          (deliver release true)
          (let [outcome (deref observed 3000 :timeout)]
            (check "peer reset unblocks the async response task"
                   false (= :timeout outcome))
            (check-pred
             "peer reset is surfaced directly or as the closed-socket cause"
             (fn [[kind cause-kind]]
               (or (= :connection-reset kind)
                   (and (= :teensyp.server/socket-closed kind)
                        (= :connection-reset cause-kind))))
             (when (and (not= :timeout outcome)
                        (not= :returned outcome))
               [(or (:jolt.net/kind (ex-data outcome))
                    (:err (ex-data outcome)))
                (some-> outcome ex-cause ex-data :jolt.net/kind)])))
          (check "server quiesces after a response write failure"
                 nil (http/stop-server srv))
          (finally
            (net/close! client)
            (when @(:running? srv) (http/stop-server srv))))))))

(defn- test-date-header-format []
  (with-server hello-handler
    (fn [p]
      (let [d (header-of (request p (get-request "/")) "Date")]
        (check-pred "date is RFC-1123"
                    #(re-matches #"[A-Z][a-z]{2}, \d{2} [A-Z][a-z]{2} \d{4} \d{2}:\d{2}:\d{2} GMT" %)
                    d)))))

;; --- unit-ish checks -------------------------------------------------------

(defn- test-date-formatting []
  (check "epoch"        "Thu, 01 Jan 1970 00:00:00 GMT" (date/format-millis 0))
  (check "rfc example"  "Sun, 06 Nov 1994 08:49:37 GMT" (date/format-millis 784111777000))
  (check "leap 2000"    "Tue, 29 Feb 2000 00:00:00 GMT" (date/format-millis 951782400000))
  ;; 2024-02-29 was a Thursday; the century/leap terms of the civil-date
  ;; conversion are what get this wrong when mis-signed.
  (check "leap 2024"    "Thu, 29 Feb 2024 00:00:00 GMT" (date/format-millis 1709164800000))
  (check "pre-1970"     "Wed, 31 Dec 1969 23:59:59 GMT" (date/format-millis -1000))
  (check "non-leap 1900" "Thu, 01 Mar 1900 00:00:00 GMT" (date/format-millis -2203891200000)))

(defn- test-charset-parsing []
  (check "charset token"  "utf-8"
         (body/content-charset {"content-type" "text/html; charset=utf-8"}))
  (check "charset quoted" "utf-8"
         (body/content-charset {"content-type" "text/html; charset=\"utf-8\""}))
  (check "charset absent" nil
         (body/content-charset {"content-type" "text/html"}))
  (check "charset without parameter separator is ignored" nil
         (body/content-charset {"content-type" "text/html charset=utf-8"})))

;; --- generative layers -----------------------------------------------------

(defn- run-clojure-test-ns [ns-sym]
  (let [s (clojure.test/run-tests ns-sym)]
    (swap! failures + (+ (:fail s 0) (:error s 0)))
    (swap! checks + (:pass s 0))))

(defn- test-pure-properties []
  (run-clojure-test-ns 'jolt.http.body-property-test))

(defn- test-protocol-properties []
  (let [vars (protocol-properties/test-vars-in-source-order)
        before {:pass (clojure.test/n-pass)
                :fail (clojure.test/n-fail)
                :error (clojure.test/n-error)}
        started (atom 0)
        forced-hang (System/getenv "JOLT_HTTP_FAULT_HANG_PROPERTY")
        forced-throw (System/getenv "JOLT_HTTP_FAULT_THROW_PROPERTY")
        available (set (map #(str (:name (meta %))) vars))]
    (protocol-properties/assert-unfixtured-runner!)
    (validate-fault-selectors! available forced-hang forced-throw)
    (doseq [v vars :while (not @abort-suite?)]
      (let [property (:name (meta v))
            seed (fresh-property-seed property)
            context {:property property :seed seed :phase :hegel-run}]
        (swap! started inc)
        (record-context! context)
        (run-bounded!
         (str "protocol property " property)
         (fn []
           ;; Fault injection is opt-in and occurs only after the replay seed
           ;; and active var are durable, so the negative control exercises the
           ;; same watchdog/report path as a real stuck property.
           (when (= forced-hang (str property))
             (deref (promise)))
           (when (= forced-throw (str property))
             (throw (ex-info "injected protocol property failure"
                             {:property property :seed seed})))
           (protocol-properties/run-test-var-with-seed! v seed))
         protocol-property-timeout-ms
         true)))
    (let [after {:pass (clojure.test/n-pass)
                 :fail (clojure.test/n-fail)
                 :error (clojure.test/n-error)}
          passed (- (:pass after) (:pass before))
          failed (- (:fail after) (:fail before))
          errored (- (:error after) (:error before))]
      (println)
      (println (str "Ran " @started " protocol properties. "
                    passed " assertions passed, "
                    failed " failures, " errored " errors."))
      (swap! failures + failed errored)
      (swap! checks + passed))
    (reset! active-context nil)))

(defn- test-loopback-properties []
  (let [before (jolt.http.server-property-test/failure-count)]
    (jolt.http.server-property-test/run-properties!)
    (swap! failures + (- (jolt.http.server-property-test/failure-count) before))))

(defn- test-inert-aspect-manifest []
  (let [resource (io/resource "META-INF/jolt/aspects/http-server.edn")
        manifest (some-> resource slurp edn/read-string)
        [handler-aspect response-aspect] (:aspects manifest)]
    (check-pred "server aspect manifest is on the ordinary classpath" some? resource)
    (check "server aspect manifest schema" 1 (:schema manifest))
    (check "server aspect manifest library"
           {:id 'casselc/jolt-http
            :version "0.8.32-port.1"}
           (:library manifest))
    (check "server aspect selects the normalized Ring lifecycle owner"
           {:entry 'jolt.http.protocol/invoke-handler :arity 8}
           (:match handler-aspect))
    (check "server aspect is inert and provider-neutral"
           {:id :http/server-ring-handler
            :advice-role :http/server
            :expect {:matches 1}}
           (select-keys handler-aspect [:id :advice-role :expect]))
    (check "server response aspect observes the sanitized response"
           {:id :http/server-sanitized-response
            :match {:entry 'jolt.http.protocol/sanitize-response :arity 1}
            :advice-role :http/server-response
            :expect {:matches 1}}
           response-aspect)))

;; --- runner ----------------------------------------------------------------

(def ^:private scenarios
  [["watchdog controls"    test-watchdog-controls]
   ["inert aspect manifest" test-inert-aspect-manifest]
   ["date formatting"      test-date-formatting]
   ["charset parsing"      test-charset-parsing]
   ["basic response"       test-basic]
   ["request timing"       test-request-timing]
   ["request map"          test-request-map]
   ["request methods"      test-methods]
   ["request headers"      test-headers]
   ["response headers"     test-response-headers]
   ["response header cache contract" test-response-header-cache-contract]
   ["response metadata"    test-response-metadata-fails-closed]
   ["body types"           test-body-types]
   ["offset streamable body" test-guarded-offset-streamable-body]
   ["file body"            test-file-body]
   ["request body"         test-request-body]
   ["fiber handler dispatch" test-fiber-handler-dispatch]
   ["InputStream request body" test-input-stream-request-body]
   ["large request body"   test-large-request-body]
   ["large response body"  test-large-response-body]
   ["keep-alive"           test-keep-alive]
   ["pipelining"           test-pipelining]
   ["connection close"     test-connection-close]
   ["split request"        test-split-request]
   ["protocol errors"      test-errors]
   ["HEAD no body"         test-head-has-no-body]
   ["HEAD keep-alive"      test-head-keep-alive]
   ["smuggling hardening"  test-request-smuggling-hardening]
   ["chunk trailers"       test-chunked-trailers-and-extensions]
   ["message syntax"       test-conformance-message-syntax]
   ["no-content statuses"  test-conformance-no-content-statuses]
   ["header injection"     test-response-header-injection]
   ["parser vectors"       test-parser-vectors]
   ["half-close"           test-half-close]
   ["incomplete request EOF" test-incomplete-request-eof-is-terminal]
   ["expect 100-continue"  test-expect-continue]
   ["invalid host value"   test-invalid-host-value]
   ["chunk terminator"     test-chunk-terminator]
   ["smuggling: chunk-size"        test-smuggling-chunk-size]
   ["smuggling: content-length"    test-smuggling-content-length]
   ["smuggling: transfer-encoding" test-smuggling-transfer-encoding]
   ["smuggling: request-line"      test-smuggling-request-line]
   ["smuggling: pipelining"        test-smuggling-pipelining]
   ["oversized request"    test-oversized]
   ["aggregate header limits" test-aggregate-header-limits]
   ["Content-Length overflow" test-content-length-overflow]
   ["exception handling"   test-exception-handling]
   ["exception cleanup"    test-close-after-spent-parser-state]
   ["peer disconnect logging" test-peer-disconnect-is-not-logged]
   ["custom error handler" test-custom-error-handler]
   ["async handler"        test-async-handler]
   ["async streamable bodies" test-async-streamable-bodies-finalize]
   ["flushable stream"     test-flushable-stream-emits-before-close]
   ["async raise"          test-async-raise]
   ["async synchronous throw" test-async-synchronous-throw]
   ["date header format"   test-date-header-format]
   ["concurrency"          test-concurrency]
   ["pool-size sequential responses"
    test-pool-size-concurrent-sequential-responses]
   ["executor ownership"   test-executor-ownership-and-idempotent-stop]
   ["stop streaming body"  test-stop-unblocks-incomplete-streaming-body]
   ["peer reset response"  test-peer-reset-unblocks-streaming-response]

   ;; Generative layers (jolt-hegel). The pure and in-process properties run
   ;; under clojure.test via hegel.clojure-test/with; the loopback properties
   ;; use hegel.core/run-test! directly and count their own failures. Both fold
   ;; into the same total, so `jolt -M:test` stays the single gate.
   ;;
   ;; They get a longer watchdog than the acceptance scenarios: each runs
   ;; hundreds of generated cases, and on a shrink it replays the property again
   ;; from scratch.
   ["pure properties"      test-pure-properties      180000]
   ["protocol properties"  test-protocol-properties  300000 true]
   ["loopback properties"  test-loopback-properties  600000]])

(defn -main [& args]
  (let [only (set args)]
    (reset! abort-suite? false)
    (reset! active-context nil)
    (spit progress-file "start\n")
    (doseq [[label f timeout-ms abort-on-timeout?] scenarios]
      (when (and (not @abort-suite?)
                 (or (empty? only) (contains? only label)))
        (println (str "\n== " label " =="))
        (spit progress-file (str "BEGIN " label "\n") :append true)
        ;; Watchdog. The loopback client does a blocking recv with no socket
        ;; timeout, so a response that never arrives would hang the run forever
        ;; instead of failing it. Bound each scenario and report a timeout as a
        ;; failure so CI stays informative.
        (run-bounded! label f (or timeout-ms 60000)
                      (boolean abort-on-timeout?))
        (spit progress-file (str "END   " label "\n") :append true))))
  (println (str "\n" @checks " checks, " @failures " failures"))
  (flush)
  ;; core.async holds non-daemon threads; the process will not exit on its own.
  (System/exit (if (pos? @failures) 1 0)))
