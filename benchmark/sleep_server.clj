(ns sleep-server
  "A fixed-delay Ring handler for measuring parked waits and handler admission."
  (:require [jolt.http.server :as http]))

(defn- env-long [name default]
  (Long/parseLong (or (System/getenv name) (str default))))

(defn -main [& _]
  (let [port (env-long "PORT" 8087)
        delay-ms (env-long "SLEEP_MS" 500)
        pool-size (env-long "POOL_SIZE" 32)
        dispatch (keyword (or (System/getenv "HANDLER_DISPATCH") "executor"))]
    (when (neg? delay-ms)
      (throw (IllegalArgumentException. "SLEEP_MS must be nonnegative")))
    (http/run-server
     (fn [_]
       (when (pos? delay-ms) (Thread/sleep delay-ms))
       {:status 200 :headers {"Content-Type" "text/plain"} :body "ok"})
     :port (int port) :reuse-address? true
     :handler-dispatch dispatch :pool-size (int pool-size))
    (println "sleep benchmark listening on" port "delay-ms" delay-ms
             "dispatch" dispatch "pool-size" pool-size)
    (flush)
    @(promise)))
