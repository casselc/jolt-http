(ns ^:no-doc jolt.http.timing
  "Opt-in, bounded slow-request timing. The default HTTP path does not create a
  recorder or call nanoTime. Observations are handed to one daemon reporter
  through a nonblocking bounded queue."
  (:require [teensyp.buffer :as buf]
            [teensyp.server :as tcp]
            [jolt.host :as host])
  (:import (java.util.concurrent ArrayBlockingQueue Executors ThreadFactory TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

(defrecord Recorder [queue worker running? sample-every threshold-ns reporter
                     seen selected offered reported dropped next-id])
(defrecord Trace [recorder id started-ns parse-ns handler-ns response-ns queued-ns
                  queued? write-marker correlation])

(def ^:private trace-id-pattern #"[0-9a-f]{32}")
(def ^:private span-id-pattern #"[0-9a-f]{16}")

(defn correlate!
  "Associate a selected request with the current server span's identity.
  `span-context` is a map with W3C :trace-id, :span-id and :trace-flags. Invalid
  or absent IDs are ignored. No OTel namespace is loaded by this core API."
  [request {:keys [trace-id span-id trace-flags]}]
  (when-let [trace (-> request meta ::trace)]
    (when (and (string? trace-id)
               (= 32 (count trace-id))
               (re-matches trace-id-pattern trace-id)
               (not= trace-id "00000000000000000000000000000000")
               (string? span-id)
               (= 16 (count span-id))
               (re-matches span-id-pattern span-id)
               (not= span-id "0000000000000000")
               (integer? trace-flags)
               (<= 0 trace-flags 255))
      (vreset! (:correlation trace)
               {:trace-id trace-id :span-id span-id
                :trace-flags trace-flags})
      true)))

(defn- positive-int [label n]
  (when-not (and (integer? n) (<= 1 n 2147483647))
    (throw (IllegalArgumentException. (str label " must be a positive integer"))))
  (int n))

(defn start!
  "Create a recorder from {:threshold-ms n :sample-every n :queue-size n
  :reporter (fn [event])}. Only requests selected by :sample-every get clocks
  or a write barrier. The reporter runs on a dedicated daemon thread."
  [{:keys [threshold-ms sample-every queue-size reporter]
    :or {threshold-ms 10 sample-every 100 queue-size 256}}]
  (let [sample-every (positive-int ":sample-every" sample-every)
        queue-size (positive-int ":queue-size" queue-size)
        _ (when-not (and (number? threshold-ms) (<= 0 threshold-ms 1000000000))
            (throw (IllegalArgumentException.
                    ":threshold-ms must be between 0 and 1000000000")))
        reporter (or reporter (fn [event]
                                (binding [*out* *err*] (prn event))))
        _ (when-not (fn? reporter)
            (throw (IllegalArgumentException. ":reporter must be a function")))
        queue (ArrayBlockingQueue. queue-size)
        running? (atom true)
        worker (Executors/newSingleThreadExecutor
                (reify ThreadFactory
                  (newThread [_ task]
                    (doto (Thread. task "jolt-http-timing")
                      (.setDaemon true)))))
        rec (->Recorder queue worker running? sample-every
                        (long (* 1000000 threshold-ms)) reporter
                        (AtomicLong.) (AtomicLong.) (AtomicLong.)
                        (AtomicLong.) (AtomicLong.) (AtomicLong.))]
    (.execute worker
              (fn []
                (loop []
                  (when (or @running? (not (.isEmpty queue)))
                    (when-let [event (.poll queue 50 TimeUnit/MILLISECONDS)]
                      (try
                        (reporter event)
                        (.incrementAndGet ^AtomicLong (:reported rec))
                        (catch :default e
                          (binding [*out* *err*]
                            (prn {:jolt.http/timing-reporter-error e})))))
                    (recur)))))
    rec))

(defn stop! [rec]
  (when (compare-and-set! (:running? rec) true false)
    (.shutdown (:worker rec))
    (when-not (.awaitTermination (:worker rec) 1000 TimeUnit/MILLISECONDS)
      (.shutdownNow (:worker rec))))
  nil)

(defn stats [rec]
  {:seen (.get ^AtomicLong (:seen rec))
   :selected (.get ^AtomicLong (:selected rec))
   :offered (.get ^AtomicLong (:offered rec))
   :reported (.get ^AtomicLong (:reported rec))
   :dropped (.get ^AtomicLong (:dropped rec))})

(defn maybe-start! [rec]
  (let [n (.incrementAndGet ^AtomicLong (:seen rec))]
    (when (zero? (mod n (:sample-every rec)))
      (.incrementAndGet ^AtomicLong (:selected rec))
      (->Trace rec (.incrementAndGet ^AtomicLong (:next-id rec))
               (System/nanoTime) (volatile! 0) (volatile! 0)
               (volatile! 0) (volatile! 0) (atom false) (volatile! nil)
               (volatile! nil)))))

(defn mark-parse! [trace]
  (vreset! (:parse-ns trace) (System/nanoTime)))

(defn mark-handler! [trace]
  (vreset! (:handler-ns trace) (System/nanoTime)))

(defn mark-response! [trace socket]
  (vreset! (:response-ns trace) (System/nanoTime))
  ;; The marker is ordered before response serialization enqueues its first
  ;; buffer. TCP returns nil when diagnostics are disabled or another segment
  ;; owns the socket. Diagnostics must never turn a valid response into a 500.
  (vreset! (:write-marker trace)
           (try (tcp/begin-write-diagnostic! socket)
                (catch :default _ nil))))

(defn- duration [end start]
  (when (and (pos? (long end)) (pos? (long start)) (>= end start))
    (- end start)))

(defn- complete! [trace method uri client-request-id status outcome diagnostic]
  (let [rec (:recorder trace)
        now (System/nanoTime)
        total (- now (:started-ns trace))]
    (when (>= total (:threshold-ns rec))
      (let [parse @(:parse-ns trace)
            handler @(:handler-ns trace)
            response @(:response-ns trace)
            queued @(:queued-ns trace)
            event {:id (:id trace)
                   :method method :uri uri :status status
                   :client-request-id client-request-id
                   :write-outcome outcome
                   :write-diagnostics diagnostic
                   :trace-context @(:correlation trace)
                   :completed-at-unix-ns (host/wall-nanos)
                   :total-ns total
                   :phases-ns {:parse (duration parse (:started-ns trace))
                               :dispatch (duration handler parse)
                               :handler (duration response handler)
                               :serialize-and-queue (duration queued response)
                               :write-callback (duration now queued)}}]
        (if (.offer (:queue rec) event)
          (.incrementAndGet ^AtomicLong (:offered rec))
          (.incrementAndGet ^AtomicLong (:dropped rec)))))))

(defn queued!
  "End the sampled TCP write segment after the final response buffer. With TCP
  diagnostics disabled or unavailable, queue a zero-byte ordered barrier as a
  fallback. Both callbacks include scheduling time and never delay the Ring
  response."
  [trace socket request status]
  (when (compare-and-set! (:queued? trace) false true)
    (vreset! (:queued-ns trace) (System/nanoTime))
    (let [method (:request-method request)
          uri (:uri request)
          client-request-id (get-in request [:headers "x-request-id"])]
      (try
        (if-let [marker @(:write-marker trace)]
          (tcp/end-write-diagnostic!
           socket marker
           (fn [result]
             (complete! trace method uri client-request-id status
                        (:status result) result)))
          (tcp/write socket (buf/wrap (byte-array 0))
                     #(complete! trace method uri client-request-id status
                                 :written nil)))
        (catch :default _
          (complete! trace method uri client-request-id status
                     :barrier-rejected nil)))))
  nil)
