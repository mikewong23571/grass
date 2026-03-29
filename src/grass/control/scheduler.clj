(ns grass.control.scheduler
    (:require [grass.control.heartbeat :as heartbeat]
              [grass.runtime :as runtime]
              [grass.runtime.state :as state]))

(defn- next-run-at
       [interval-ms]
       (.toString (.plusMillis (java.time.Instant/now) interval-ms)))

(defn- default-sleep-fn
       [interval-ms stop-signal]
       (when (pos? interval-ms)
             (not= ::timeout (deref stop-signal interval-ms ::timeout))))

(defn- finish-loop!
       [runtime status iterations reason]
       (state/update-heartbeat!
        runtime
        merge
        {:status status
         :next-run-at nil})
       (state/append-event! runtime
                            :heartbeat-loop-stopped
                            {:iterations iterations
                             :reason reason})
       {:iterations iterations
        :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))
        :reason reason})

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
      (state/update-heartbeat!
       runtime
       merge
       {:status :running
        :interval-ms interval-ms
        :next-run-at nil
        :last-error nil})
      (state/append-event! runtime
                           :heartbeat-loop-started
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
                   (finish-loop! runtime :stopped @iterations* :failed)
                   (throw t)))))

(defn heartbeat-loop-running?
      [runtime]
      (let [entry @(:scheduler runtime)]
           (boolean (and entry
                         (not (future-done? (:future entry)))))))

(defn start-heartbeat-loop!
      [runtime opts]
      (let [scheduler-atom (:scheduler runtime)]
           (locking scheduler-atom
                    (if (heartbeat-loop-running? runtime)
                        {:started false
                         :reason :already-running
                         :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))}
                        (let [stop-signal (promise)
                              loop-id (str "loop_" (random-uuid))
                              task (future
                                    (try
                                     (run-heartbeat-loop! runtime (assoc opts :stop-signal stop-signal))
                                     (finally
                                      (swap! scheduler-atom
                                             (fn [current]
                                                 (if (= loop-id (:id current))
                                                     nil
                                                     current))))))]
                             (reset! scheduler-atom
                                     {:id loop-id
                                      :future task
                                      :stop-signal stop-signal})
                             {:started true
                              :interval-ms (:interval-ms opts 30000)
                              :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))})))))

(defn stop-heartbeat-loop!
      [runtime]
      (if-let [entry @(:scheduler runtime)]
              (do
               (deliver (:stop-signal entry) true)
               {:stopped true
                :running (heartbeat-loop-running? runtime)
                :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))})
              {:stopped true
               :running false
               :heartbeat (:heartbeat (runtime/runtime-snapshot runtime))}))
