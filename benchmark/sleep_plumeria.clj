(ns sleep-plumeria
  "Run with JOLT_PWD pointing at a Plumeria checkout."
  (:require [jolt.fibers :as fib]
            [plumeria.core :as http]))

(let [port (Long/parseLong (or (System/getenv "PORT") "8087"))
      delay-ms (Long/parseLong (or (System/getenv "SLEEP_MS") "500"))
      carriers (Long/parseLong (or (System/getenv "POOL_SIZE") "32"))]
  (when (neg? delay-ms)
    (throw (IllegalArgumentException. "SLEEP_MS must be nonnegative")))
  (fib/set-carrier-count! carriers)
  (let [server (http/run-server
                (fn [_]
                  (when (pos? delay-ms) (Thread/sleep delay-ms))
                  {:status 200 :headers {"Content-Type" "text/plain"}
                   :body "ok"})
                {:port (int port)})]
    (println "Plumeria sleep benchmark listening on" (:port server)
             "delay-ms" delay-ms "carriers" carriers)
    (flush)
    @(promise)))
