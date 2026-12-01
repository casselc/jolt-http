(ns bench-server
  "Bare handler matching plumeria/benchmark's Undertow, Jetty, and Plumeria
  references. No middleware is installed."
  (:require [jolt.http.server :as http]))

(def ^:const plaintext-body "Hello, World!")
(def ^:const json-body "{\"message\":\"Hello, World!\"}")

(defn app [{:keys [request-method uri]}]
  (case [request-method uri]
    [:get "/plaintext"] {:status 200
                         :headers {"Content-Type" "text/plain"}
                         :body plaintext-body}
    [:get "/json"] {:status 200
                    :headers {"Content-Type" "application/json"}
                    :body json-body}
    {:status 404
     :headers {"Content-Type" "text/plain"}
     :body "not found"}))

(defn prepared-app []
  (let [plaintext (http/prepare-response
                   {:status 200 :headers {"Content-Type" "text/plain"}
                    :body plaintext-body})
        json (http/prepare-response
              {:status 200 :headers {"Content-Type" "application/json"}
               :body json-body})]
    (fn [{:keys [request-method uri]}]
      (case [request-method uri]
        [:get "/plaintext"] plaintext
        [:get "/json"] json
        {:status 404 :headers {"Content-Type" "text/plain"}
         :body "not found"}))))

(defn -main [& _]
  (let [port (Long/parseLong (or (System/getenv "PORT") "8084"))
        pool-size (Long/parseLong (or (System/getenv "POOL_SIZE") "32"))
        handler (if (= "1" (System/getenv "PREPARED_RESPONSE"))
                  (prepared-app)
                  app)]
    (http/run-server handler :port port :reuse-address? true
                     :pool-size pool-size
                     :handler-dispatch
                     (keyword (or (System/getenv "HANDLER_DISPATCH") "executor")))
    (println "jolt-http listening on 127.0.0.1:" port)
    @(promise)))
