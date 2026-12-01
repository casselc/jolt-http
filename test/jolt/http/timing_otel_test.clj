(ns jolt.http.timing-otel-test
  "Optional OTel bridge acceptance tests over real loopback HTTP."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]
            [jolt.http.server :as http]
            [jolt.http.timing.otel :as timing-otel]
            [otel.context :as context]
            [otel.exporter.memory :as memory]
            [otel.propagation :as propagation]
            [otel.resource :as resource]
            [otel.sdk.export :as export]
            [otel.sdk.logs :as sdk-logs]
            [otel.sdk.tracer :as sdk-tracer]
            [otel.trace :as trace]
            [teensyp.ffi-net :as net]))

(def ^:private incoming-trace-id "11111111111111111111111111111111")
(def ^:private incoming-parent-id "2222222222222222")
(def ^:private traceparent
  (str "00-" incoming-trace-id "-" incoming-parent-id "-01"))

(defn- await-record [f]
  (loop [n 0]
    (if-let [v (first (f))]
      v
      (when (< n 100)
        (Thread/sleep 10)
        (recur (inc n))))))

(defn- send-request [port]
  (let [fd (net/connect-loopback port)]
    (try
      (net/client-send-all
       fd (.getBytes (str "GET /secret?token=hidden HTTP/1.1\r\n"
                          "Host: localhost\r\nTraceparent: " traceparent "\r\n"
                          "X-Request-ID: private-client-id\r\n"
                          "Connection: close\r\n\r\n") "UTF-8"))
      (loop [response ""]
        (if-let [chunk (net/client-recv fd 8192)]
          (recur (str response (String. chunk "UTF-8")))
          response))
      (finally (net/close! fd)))))

(defn- setup []
  (let [span-exporter (memory/exporter)
        log-exporter (memory/log-exporter)
        tracer-provider (sdk-tracer/tracer-provider
                         {:resource resource/empty-resource
                          :processors [(export/simple-processor span-exporter)]})
        logger-provider (sdk-logs/logger-provider
                         {:resource resource/empty-resource
                          :processors [(sdk-logs/simple-processor log-exporter)]})]
    {:span-exporter span-exporter :log-exporter log-exporter
     :tracer (sdk-tracer/get-tracer tracer-provider {:name "jolt-http-otel-test"})
     :logger (sdk-logs/get-logger logger-provider {:name timing-otel/scope-name})}))

(deftest selected-slow-log-correlates-with-server-span
  (doseq [async? [false true]]
    (testing (if async? "async Ring callback" "sync Ring handler")
      (let [{:keys [span-exporter log-exporter tracer logger]} (setup)
            slow-events (atom [])
            otel-reporter (timing-otel/reporter logger)
            serve (fn [request respond]
                    ;; This explicit wrapper stands in for the server-span
                    ;; aspect provider until a compatible aspect compiler ships.
                    (let [parent (propagation/extract-context
                                  propagation/trace-context (:headers request))
                          span (trace/start-span tracer "GET /secret"
                                                 {:kind :server :parent parent})]
                      (trace/with-current-span span
                        (is (true? (timing-otel/capture-current! request))))
                      (if async?
                        ;; The response and recorder callback run after the
                        ;; current context has gone away; only copied IDs can
                        ;; preserve exact correlation.
                        (future
                          (try (respond {:status 200 :headers {} :body "ok"})
                               (finally (trace/end! span))))
                        (try (respond {:status 200 :headers {} :body "ok"})
                             (finally (trace/end! span))))))
            handler (if async?
                      (fn [request respond _raise] (serve request respond))
                      (fn [request] (let [answer (atom nil)]
                                      (serve request #(reset! answer %))
                                      @answer)))
            server (http/run-server handler :port 0 :reuse-address? true
                                    :async? async?
                                    :request-timing {:threshold-ms 0
                                                     :sample-every 1
                                                     :reporter (fn [event]
                                                                 (swap! slow-events conj event)
                                                                 (otel-reporter event))})]
        (try
          (let [response (send-request (:port server))]
            (is (str/starts-with? response "HTTP/1.1 200")))
          (let [span (await-record #(memory/spans span-exporter))
                log (await-record #(memory/records log-exporter))]
            (is (some? span))
            (is (some? log))
            (when (and span log)
              (is (= incoming-trace-id (get-in span [:span-context :trace-id])))
              (is (= incoming-parent-id (:parent-span-id span)))
              (is (= (get-in span [:span-context :trace-id]) (:trace-id log)))
              (is (= (get-in span [:span-context :span-id]) (:span-id log)))
              (is (= timing-otel/event-name (:event-name log)))
              (is (= (:completed-at-unix-ns (first @slow-events))
                     (:timestamp-unix-nano log)))
              (is (str/includes? (:body log) "parse_ns="))
              (is (number? (get (:attributes log) "jolt.http.request.total_ns")))
              (is (not (str/includes? (pr-str log) "private-client-id")))
              (is (not (str/includes? (pr-str log) "token=hidden")))))
          (finally (http/stop-server server)))))))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'jolt.http.timing-otel-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
