(ns micro
  "HTTP-layer cost for a keep-alive plaintext request, without kernel I/O."
  (:require [bench-server :as bench]
            [jolt.http.protocol :as protocol]
            [teensyp.buffer :as buf]
            [teensyp.server :as tcp]))

(defrecord NullSocket [lock flags sink])
(extend-type NullSocket
  tcp/Socket
  (try-write [_ _] false)
  (queue-control [_ _ callback] (when callback (callback)))
  (queue-write [this buffer callback]
    (vreset! (:sink this) buffer)
    (when callback (callback)))
  (socket-info [_] {:local-address nil :remote-address nil :fd -1})
  (socket-lock [this] (:lock this)))

(def ^bytes request
  (.getBytes (str "GET /plaintext HTTP/1.1\r\nHost: 127.0.0.1:8084\r\n"
                  "User-Agent: hey/0.0.1\r\nContent-Type: text/html\r\n"
                  "Accept-Encoding: gzip\r\n\r\n") "US-ASCII"))

(defn- sync-handler [handler]
  (fn [request respond raise] (respond (handler request) false)))

(defn- run [n]
  (let [sock (->NullSocket (java.util.concurrent.locks.ReentrantLock.) (volatile! 0) (volatile! nil))
        h (protocol/tcp-handler
           (sync-handler bench/app)
           {:error-logger prn :error-handler (fn [_ r _] (r {:status 500}))
            :port 8084 :read-buffer-size 8192 :max-header-bytes 65536
            :max-header-count 100 :response-buffer-size 32768
            :stream-queue-size 8 :handler-dispatch :executor})
        t (System/nanoTime)]
    (loop [i 0 state (h sock)]
      (when (< i n)
        (recur (inc i) (h state sock (buf/wrap request)))))
    (quot (- (System/nanoTime) t) n)))

(defn -main [& [samples]]
  (let [n (Long/parseLong (or samples "100000"))]
    (run 10000)
    (dotimes [_ 5]
      (println (run n) "ns/request"))
    (System/exit 0)))
