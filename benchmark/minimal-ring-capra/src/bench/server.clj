(ns bench.server
  "Bare Capra/JVM reference for the shared HTTP/1.1 benchmark matrix."
  (:require [capra.server :as capra]))

(defn app [{:keys [request-method uri]}]
  (case [request-method uri]
    [:get "/plaintext"] {:status 200
                         :headers {"Content-Type" "text/plain"}
                         :body "Hello, World!"}
    [:get "/json"] {:status 200
                    :headers {"Content-Type" "application/json"}
                    :body "{\"message\":\"Hello, World!\"}"}
    {:status 404 :headers {"Content-Type" "text/plain"} :body "not found"}))

(defn -main [& _]
  (let [port (Long/parseLong (or (System/getenv "PORT") "8086"))]
    (capra/run-server app :port port :host "127.0.0.1" :reuse-address? true)
    (println "capra listening on 127.0.0.1:" port)
    @(promise)))
