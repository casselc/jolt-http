(ns file-server
  "Large-file Ring response for copy-path measurements."
  (:require [jolt.http.server :as http]))

(defn -main [& _]
  (let [path (or (System/getenv "BENCH_FILE")
                 (throw (IllegalArgumentException. "Set BENCH_FILE to a readable file")))
        file (java.io.File. path)
        port (Long/parseLong (or (System/getenv "PORT") "8087"))]
    (when-not (.isFile file)
      (throw (IllegalArgumentException. "BENCH_FILE must name a file")))
    (http/run-server
     (fn [_request]
       {:status 200
        :headers {"Content-Type" "application/octet-stream"}
        :body file})
     :port port :reuse-address? true)
    (println "jolt-http file benchmark listening on" port
             "bytes" (.length file))
    (flush)
    @(promise)))
