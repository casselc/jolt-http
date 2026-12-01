(ns jolt.http.timing.otel
  "Optional OTel log bridge for sampled slow HTTP requests. The recorder calls
  `reporter` on its bounded worker, after the response write callback."
  (:require [jolt.http.timing :as timing]
            [otel.context :as context]
            [otel.logs :as logs]
            [otel.trace :as trace]))

(def scope-name "io.github.casselc/jolt-http.timing")
(def event-name "jolt.http.slow_request")

(defn capture-current!
  "Call inside a server span in a Ring handler or middleware. The timing
  recorder keeps only the span's validated W3C identity, so its later worker
  can correlate a log even after this span has ended."
  [request]
  (timing/correlate! request (trace/current-span-context)))

(defn- add-number [attrs k n]
  (if (number? n) (assoc attrs k n) attrs))

(defn- event-attributes [event]
  (let [phases (:phases-ns event)
        write (:write-diagnostics event)
        method (some-> (:method event) name)
        outcome (some-> (:write-outcome event) name)]
    (-> {"jolt.http.request.id" (:id event)
         "jolt.http.request.total_ns" (:total-ns event)
         "http.response.status_code" (:status event)}
        (cond-> method (assoc "http.request.method" (subs method 0 (min 32 (count method))))
                outcome (assoc "jolt.http.write.outcome" outcome))
        (add-number "jolt.http.phase.parse_ns" (:parse phases))
        (add-number "jolt.http.phase.dispatch_ns" (:dispatch phases))
        (add-number "jolt.http.phase.handler_ns" (:handler phases))
        (add-number "jolt.http.phase.serialize_and_queue_ns"
                    (:serialize-and-queue phases))
        (add-number "jolt.http.phase.write_callback_ns" (:write-callback phases))
        (add-number "jolt.http.tcp.write_count" (:write-count write))
        (add-number "jolt.http.tcp.bytes" (:bytes write))
        (add-number "jolt.http.tcp.first_write_queue_wait_ns"
                    (:first-write-queue-wait-ns write))
        (add-number "jolt.http.tcp.native_write_ns" (:native-write-ns write))
        (add-number "jolt.http.tcp.callback_schedule_ns"
                    (:callback-schedule-ns write)))))

(defn- event-body [event]
  ;; Oscope displays log bodies in its trace viewer. Every value here is a
  ;; bounded numeric milestone supplied by the recorder, never request data.
  (let [phases (:phases-ns event)]
    (str "Slow HTTP request total_ns=" (:total-ns event)
         " parse_ns=" (:parse phases)
         " dispatch_ns=" (:dispatch phases)
         " handler_ns=" (:handler phases)
         " serialize_and_queue_ns=" (:serialize-and-queue phases)
         " write_callback_ns=" (:write-callback phases))))

(defn reporter
  "Return a `:request-timing` reporter backed by an app-owned OTel logger.
  The app initializes and shuts down its SDK. No URI, query, request headers,
  or body values are copied into OTel attributes."
  [logger]
  (when-not (satisfies? logs/Logger logger)
    (throw (IllegalArgumentException. "Expected an OTel Logger")))
  (fn [event]
    (when (logs/log-enabled? logger :warn)
      (let [ids (:trace-context event)
            sc (when ids (trace/span-context ids))
            record {:event-name event-name
                    :body (event-body event)
                    :severity :warn
                    :timestamp (:completed-at-unix-ns event)
                    :attributes (event-attributes event)}]
        ;; A dedicated raw reporter thread starts at root, but an explicit
        ;; root also prevents accidental correlation when a caller reuses the
        ;; function inside an unrelated span.
        (context/with-context context/root
          (if (trace/valid? sc)
            (trace/with-current-span (trace/non-recording-span sc)
              (logs/emit! logger record))
            (logs/emit! logger record)))))))
