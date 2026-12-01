(ns timing-server
  "Diagnostic variant of the bare benchmark server. It writes EDN exemplars
  from the recorder worker, never from a request fiber."
  (:require [bench-server :as bench]
            [clojure.java.io :as io]
            [jolt.http.server :as http]
            [jolt.http.timing :as timing]
            [jolt.profile :as prof]))

(defn- env-long [name default]
  (Long/parseLong (or (System/getenv name) (str default))))

(defn -main [& _]
  (let [port (env-long "PORT" 8087)
        path (or (System/getenv "TIMING_LOG") "/tmp/jolt-http-timing.edn")
        folded (System/getenv "PROFILE_FOLDED")
        out (io/writer path)
        server (http/run-server
                bench/app :port (int port) :reuse-address? true
                :write-diagnostics? (= "1" (System/getenv "TCP_WRITE_DIAGNOSTICS"))
                :request-timing
                {:threshold-ms (env-long "TIMING_THRESHOLD_MS" 10)
                 :sample-every (env-long "TIMING_SAMPLE_EVERY" 100)
                 :queue-size (env-long "TIMING_QUEUE_SIZE" 256)
                 :reporter (fn [event]
                             (.write out (str (pr-str event) "\n"))
                             (.flush out))})]
    (when folded (prof/sample! {:interval-ms 1}))
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread.
                       (fn []
                         (try
                           (when folded
                             (prof/stop-sampling!)
                             (prof/write-folded folded))
                           (http/stop-server server)
                           (finally
                             (binding [*out* *err*]
                               (prn {:timing/stats
                                     (timing/stats (:timing-recorder server))}))
                             (.close out))))))
    (println "timed jolt-http listening on 127.0.0.1:" port
             "exemplars:" path)
    (flush)
    @(promise)))
