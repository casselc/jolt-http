(ns bench.sleep-jvm
  "The same fixed-delay Ring handler on the JVM benchmark adapters.")

(let [adapter (or (System/getenv "ADAPTER") "capra")
      port (Long/parseLong (or (System/getenv "PORT") "18087"))
      delay-ms (Long/parseLong (or (System/getenv "SLEEP_MS") "500"))
      handler (fn [_]
                (when (pos? delay-ms) (Thread/sleep delay-ms))
                {:status 200 :headers {"Content-Type" "text/plain"}
                 :body "ok"})]
  (when (neg? delay-ms)
    (throw (IllegalArgumentException. "SLEEP_MS must be nonnegative")))
  (case adapter
    "capra"
    ((requiring-resolve 'capra.server/run-server)
     handler :port port :host "127.0.0.1" :reuse-address? true)

    "jetty"
    ((requiring-resolve 'ring.adapter.jetty/run-jetty)
     handler {:host "127.0.0.1" :port port :join? false})

    "undertow"
    ((requiring-resolve 'ring.adapter.undertow/run-undertow)
     handler {:host "127.0.0.1" :port port})

    (throw (IllegalArgumentException. (str "unknown ADAPTER: " adapter))))
  (println "JVM sleep benchmark listening on" port "adapter" adapter
           "delay-ms" delay-ms)
  (flush)
  @(promise))
