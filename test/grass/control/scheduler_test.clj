(ns grass.control.scheduler-test
    (:require [clojure.test :refer [deftest is testing]]
              [grass.control.scheduler :as scheduler]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(defn- wait-until
       [pred]
       (loop [remaining 50]
             (cond
              (pred) true
              (zero? remaining) false
              :else
              (do
               (Thread/sleep 20)
               (recur (dec remaining))))))

(defn- scheduler-threads
       [thread-name-prefix]
       (->> (keys (Thread/getAllStackTraces))
            (filter (fn [^Thread thread]
                        (.startsWith (.getName thread) thread-name-prefix)))
            vec))

(deftest sync-heartbeat-loop-runs-multiple-iterations-and-updates-heartbeat-metadata
         (let [host-runtime (support/temp-runtime)
               runs (atom 0)
               result (scheduler/run-heartbeat-loop!
                       host-runtime
                       {:interval-ms 5
                        :max-iterations 2
                        :sleep-fn (fn [_ _] false)
                        :run-turn (fn [_]
                                      (swap! runs inc)
                                      {:final-response "ok"})})
               heartbeat-state (get-in (runtime/runtime-snapshot host-runtime) [:heartbeat])]
              (is (= 2 @runs))
              (is (= 2 (:iterations result)))
              (is (= 2 (count (:results result))))
              (is (= :idle (:status heartbeat-state)))
              (is (= nil (:next-run-at heartbeat-state)))
              (is (= 0 (:failure-count heartbeat-state)))
              (is (= 2 (count (filter #(= :heartbeat-start (:event/type %))
                                      (:events (runtime/runtime-snapshot host-runtime))))))
              (is (= [:heartbeat-loop-started :heartbeat-loop-stopped]
                     (->> (:events (runtime/runtime-snapshot host-runtime))
                          (filter #(contains? #{:heartbeat-loop-started :heartbeat-loop-stopped}
                                              (:event/type %)))
                          (mapv :event/type))))))

(deftest async-heartbeat-loop-starts-stops-and-does-not-leak-a-second-runner
         (let [host-runtime (support/temp-runtime)
               runs (atom 0)
               started (scheduler/start-heartbeat-loop!
                        host-runtime
                        {:interval-ms 100
                         :sleep-fn (fn [_ stop-signal]
                                       (not= ::timeout (deref stop-signal 100 ::timeout)))
                         :run-turn (fn [_]
                                       (swap! runs inc)
                                       {:final-response "ok"})})]
              (testing "loop starts once"
                       (is (:started started))
                       (is (true? (wait-until #(pos? @runs))))
                       (is (scheduler/heartbeat-loop-running? host-runtime))
                       (is (= false (:started (scheduler/start-heartbeat-loop! host-runtime {:interval-ms 100})))))
              (testing "stop is idempotent and eventually clears the live runner"
                       (is (:stopped (scheduler/stop-heartbeat-loop! host-runtime)))
                       (is (:stopped (scheduler/stop-heartbeat-loop! host-runtime)))
                       (is (true? (wait-until #(not (scheduler/heartbeat-loop-running? host-runtime)))))
                       (is (= :stopped (get-in (runtime/runtime-snapshot host-runtime) [:heartbeat :status]))))))

(deftest async-heartbeat-loop-uses-daemon-scheduler-threads-and-cleans-them-up
         (let [host-runtime (support/temp-runtime)
               started (scheduler/start-heartbeat-loop!
                        host-runtime
                        {:interval-ms 100
                         :run-turn (fn [_] {:final-response "ok"})})
               thread-name-prefix (:thread-name-prefix @(:scheduler host-runtime))]
              (is (:started started))
              (is (true? (wait-until #(seq (scheduler-threads thread-name-prefix)))))
              (is (every? #(.isDaemon ^Thread %)
                          (scheduler-threads thread-name-prefix)))
              (scheduler/stop-heartbeat-loop! host-runtime)
              (is (true? (wait-until #(empty? (scheduler-threads thread-name-prefix)))))
              (is (nil? @(:scheduler host-runtime)))))

(deftest async-heartbeat-loop-respects-custom-sleep-fn-between-iterations
         (let [host-runtime (support/temp-runtime)
               runs (atom 0)
               sleeps (atom 0)
               started (scheduler/start-heartbeat-loop!
                        host-runtime
                        {:interval-ms 100000
                         :max-iterations 2
                         :sleep-fn (fn [_ _]
                                       (swap! sleeps inc)
                                       false)
                         :run-turn (fn [_]
                                       (swap! runs inc)
                                       {:final-response "ok"})})]
              (is (:started started))
              (is (true? (wait-until #(= 2 @runs))))
              (is (= 1 @sleeps))
              (is (true? (wait-until #(not (scheduler/heartbeat-loop-running? host-runtime)))))
              (is (= :idle (get-in (runtime/runtime-snapshot host-runtime) [:heartbeat :status])))))

(deftest sync-heartbeat-loop-failures-record-a-structured-failure-summary
         (let [host-runtime (support/temp-runtime)
               error (try
                      (scheduler/run-heartbeat-loop!
                       host-runtime
                       {:interval-ms 5
                        :max-iterations 2
                        :sleep-fn (fn [_ _] false)
                        :run-turn (fn [_]
                                      (throw (ex-info "loop boom" {:kind :test/loop-boom})))})
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))
               stopped-event (last (:events (runtime/runtime-snapshot host-runtime)))]
              (is (= "loop boom" (.getMessage error)))
              (is (= :heartbeat-loop-stopped (:event/type stopped-event)))
              (is (= {:iterations 0
                      :reason :failed
                      :failure {:boundary :scheduler/run
                                :class "clojure.lang.ExceptionInfo"
                                :message "loop boom"
                                :data {:kind :test/loop-boom}}}
                     (:event/payload stopped-event)))))

(deftest async-heartbeat-loop-failures-record-a-structured-failure-summary
         (let [host-runtime (support/temp-runtime)
               started (scheduler/start-heartbeat-loop!
                        host-runtime
                        {:interval-ms 100000
                         :run-turn (fn [_]
                                       (throw (ex-info "async loop boom" {:kind :test/async-loop-boom})))})]
              (is (:started started))
              (is (true? (wait-until #(not (scheduler/heartbeat-loop-running? host-runtime)))))
              (is (nil? @(:scheduler host-runtime)))
              (is (= {:iterations 0
                      :reason :failed
                      :failure {:boundary :scheduler/run
                                :class "clojure.lang.ExceptionInfo"
                                :message "async loop boom"
                                :data {:kind :test/async-loop-boom}}}
                     (-> (runtime/runtime-snapshot host-runtime)
                         :events
                         last
                         :event/payload)))))
