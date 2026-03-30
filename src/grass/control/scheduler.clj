(ns grass.control.scheduler
    (:require [grass.control.heartbeat :as heartbeat]
              [grass.runtime :as runtime]
              [grass.runtime.lifecycle.observability :as observability]
              [grass.runtime.state :as state])
    (:import (java.util.concurrent RejectedExecutionException ScheduledFuture ScheduledThreadPoolExecutor ThreadFactory TimeUnit)))

(defn- next-run-at
       [interval-ms]
       (.toString (.plusMillis (java.time.Instant/now) interval-ms)))

(defn- default-sleep-fn
       [interval-ms stop-signal]
       (when (pos? interval-ms)
             (not= ::timeout (deref stop-signal interval-ms ::timeout))))

(defn- finish-loop!
       ([runtime status iterations reason]
        (finish-loop! runtime status iterations reason nil))
       ([runtime status iterations reason throwable]
        (let [failure (when throwable
                            (observability/throwable-summary throwable :scheduler/run))]
             (state/record-heartbeat-loop-stopped!
              runtime
              (cond-> {:status status
                       :iterations iterations
                       :reason reason}
                      failure
                      (assoc :failure failure)))
             (cond-> {:iterations iterations
                      :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))
                      :reason reason}
                     failure
                     (assoc :failure failure)))))

(defn run-heartbeat-loop!
      [runtime {:keys [interval-ms
                       max-iterations
                       run-turn
                       sleep-fn
                       stop-signal
                       user-message
                       model
                       client-info
                       max-fragment-chars]
                :or {interval-ms 30000
                     sleep-fn default-sleep-fn
                     stop-signal (promise)}}]
      (state/record-heartbeat-loop-start!
       runtime
       {:interval-ms interval-ms
        :max-iterations max-iterations})
      (let [iterations* (atom 0)]
           (try
            (loop [iterations 0
                   results []]
                  (if (realized? stop-signal)
                      (assoc (finish-loop! runtime :stopped iterations :stop-requested)
                             :results results
                             :interval-ms interval-ms)
                      (let [result (heartbeat/run-heartbeat!
                                    runtime
                                    (cond-> {:interval-ms interval-ms}
                                            run-turn (assoc :run-turn run-turn)
                                            user-message (assoc :user-message user-message)
                                            model (assoc :model model)
                                            client-info (assoc :client-info client-info)
                                            max-fragment-chars (assoc :max-fragment-chars max-fragment-chars)))
                            iterations' (inc iterations)
                            _ (reset! iterations* iterations')
                            continue? (and (not (realized? stop-signal))
                                           (or (nil? max-iterations)
                                               (< iterations' max-iterations)))]
                           (if continue?
                               (let [scheduled-at (next-run-at interval-ms)
                                     stop-requested? (sleep-fn interval-ms stop-signal)]
                                    (state/update-heartbeat!
                                     runtime
                                     merge
                                     {:status :running
                                      :interval-ms interval-ms
                                      :next-run-at scheduled-at})
                                    (if stop-requested?
                                        (assoc (finish-loop! runtime :stopped iterations' :stop-requested)
                                               :results (conj results result)
                                               :interval-ms interval-ms)
                                        (recur iterations' (conj results result))))
                               (assoc (finish-loop! runtime :idle iterations' :completed)
                                      :results (conj results result)
                                      :interval-ms interval-ms)))))
            (catch Throwable t
                   (finish-loop! runtime :stopped @iterations* :failed t)
                   (throw t)))))

(defn heartbeat-loop-running?
      [runtime]
      (let [entry @(:scheduler runtime)]
           (boolean (and entry
                         (not @(:closed? entry))))))

(defn- daemon-thread-factory
       [thread-name-prefix]
       (let [counter (atom 0)]
            (reify ThreadFactory
                   (newThread [_ runnable]
                              (doto (Thread. runnable
                                             (str thread-name-prefix "-" (swap! counter inc)))
                                    (.setDaemon true))))))

(defn- create-scheduler-executor
       [thread-name-prefix]
       (doto (ScheduledThreadPoolExecutor. 1 (daemon-thread-factory thread-name-prefix))
             (.setRemoveOnCancelPolicy true)))

(defn- complete-async-loop!
       ([runtime entry status reason]
        (complete-async-loop! runtime entry status reason nil))
       ([runtime entry status reason throwable]
        (when (compare-and-set! (:closed? entry) false true)
              (when-let [scheduled-task ^ScheduledFuture @(:scheduled-task entry)]
                        (.cancel scheduled-task false))
              (.shutdown ^ScheduledThreadPoolExecutor (:executor entry))
              (state/record-heartbeat-loop-stopped!
               runtime
               (cond-> {:status status
                        :iterations @(:iterations entry)
                        :reason reason}
                       throwable
                       (assoc :failure (observability/throwable-summary throwable :scheduler/run))))
              (swap! (:scheduler runtime)
                     (fn [current]
                         (if (= (:id current) (:id entry))
                             nil
                             current))))))

(defn- schedule-next-run!
       [runtime entry delay-ms runnable]
       (when-not @(:closed? entry)
                 (try
                  (let [scheduled-task (.schedule ^ScheduledThreadPoolExecutor (:executor entry)
                                                  ^Runnable runnable
                                                  (long delay-ms)
                                                  TimeUnit/MILLISECONDS)]
                       (reset! (:scheduled-task entry) scheduled-task)
                       scheduled-task)
                  (catch RejectedExecutionException e
                         (when-not @(:closed? entry)
                                   (complete-async-loop! runtime entry :stopped :failed e))
                         nil))))

(defn- start-sleep-thread!
       [runtime entry interval-ms sleep-fn]
       (when-not @(:closed? entry)
                 (let [thread (doto (Thread.
                                     (fn []
                                         (reset! (:waiting? entry) true)
                                         (try
                                          (if (sleep-fn interval-ms (:stop-signal entry))
                                              (complete-async-loop! runtime entry :stopped :stop-requested)
                                              (schedule-next-run! runtime entry 0 @(:run-once entry)))
                                          (catch Throwable t
                                                 (complete-async-loop! runtime entry :stopped :failed t))
                                          (finally
                                           (reset! (:waiting? entry) false)
                                           (reset! (:wait-thread entry) nil))))
                                     (str (:thread-name-prefix entry) "-wait"))
                                    (.setDaemon true))]
                      (reset! (:wait-thread entry) thread)
                      (.start thread)
                      thread)))

(defn start-heartbeat-loop!
      [runtime opts]
      (let [scheduler-atom (:scheduler runtime)]
           (locking scheduler-atom
                    (if (heartbeat-loop-running? runtime)
                        {:started false
                         :reason :already-running
                         :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))}
                        (let [interval-ms (:interval-ms opts 30000)
                              stop-signal (promise)
                              loop-id (str "loop_" (random-uuid))
                              thread-name-prefix (str "grass-heartbeat-" loop-id)
                              entry {:id loop-id
                                     :executor (create-scheduler-executor thread-name-prefix)
                                     :scheduled-task (atom nil)
                                     :wait-thread (atom nil)
                                     :stop-signal stop-signal
                                     :iterations (atom 0)
                                     :running? (atom false)
                                     :waiting? (atom false)
                                     :closed? (atom false)
                                     :thread-name-prefix thread-name-prefix
                                     :run-once (atom nil)}
                              custom-sleep-fn (:sleep-fn opts)]
                             (reset! scheduler-atom entry)
                             (state/record-heartbeat-loop-start!
                              runtime
                              {:interval-ms interval-ms
                               :max-iterations (:max-iterations opts)})
                             (reset! (:run-once entry)
                                     (fn []
                                         (when-not @(:closed? entry)
                                                   (reset! (:scheduled-task entry) nil)
                                                   (reset! (:running? entry) true)
                                                   (try
                                                    (if (realized? stop-signal)
                                                        (complete-async-loop! runtime entry :stopped :stop-requested)
                                                        (let [_result (heartbeat/run-heartbeat!
                                                                       runtime
                                                                       (cond-> {:interval-ms interval-ms}
                                                                               (:run-turn opts) (assoc :run-turn (:run-turn opts))
                                                                               (:user-message opts) (assoc :user-message (:user-message opts))
                                                                               (:model opts) (assoc :model (:model opts))
                                                                               (:client-info opts) (assoc :client-info (:client-info opts))
                                                                               (:max-fragment-chars opts) (assoc :max-fragment-chars (:max-fragment-chars opts))))
                                                              iterations' (swap! (:iterations entry) inc)
                                                              continue? (and (not (realized? stop-signal))
                                                                             (or (nil? (:max-iterations opts))
                                                                                 (< iterations' (:max-iterations opts))))]
                                                             (cond
                                                              (realized? stop-signal)
                                                              (complete-async-loop! runtime entry :stopped :stop-requested)

                                                              continue?
                                                              (do
                                                               (state/update-heartbeat!
                                                                runtime
                                                                merge
                                                                {:status :running
                                                                 :interval-ms interval-ms
                                                                 :next-run-at (next-run-at interval-ms)})
                                                               (if custom-sleep-fn
                                                                   (start-sleep-thread! runtime entry interval-ms custom-sleep-fn)
                                                                   (schedule-next-run! runtime entry interval-ms @(:run-once entry))))

                                                              :else
                                                              (complete-async-loop! runtime entry :idle :completed))))
                                                    (catch Throwable t
                                                           (complete-async-loop! runtime entry :stopped :failed t))
                                                    (finally
                                                     (reset! (:running? entry) false)
                                                     (when (and (realized? stop-signal)
                                                                (not @(:closed? entry)))
                                                           (complete-async-loop! runtime entry :stopped :stop-requested)))))))
                             (schedule-next-run! runtime entry 0 @(:run-once entry))
                             {:started true
                              :interval-ms interval-ms
                              :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))})))))

(defn stop-heartbeat-loop!
      [runtime]
      (if-let [entry @(:scheduler runtime)]
              (do
               (deliver (:stop-signal entry) true)
               (when-let [scheduled-task ^ScheduledFuture @(:scheduled-task entry)]
                         (.cancel scheduled-task false))
               (when-let [^Thread wait-thread @(:wait-thread entry)]
                         (.interrupt wait-thread))
               (.shutdown ^ScheduledThreadPoolExecutor (:executor entry))
               (when-not (or @(:running? entry)
                             @(:waiting? entry))
                         (complete-async-loop! runtime entry :stopped :stop-requested))
               {:stopped true
                :running (heartbeat-loop-running? runtime)
                :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))})
              {:stopped true
               :running false
               :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))}))
