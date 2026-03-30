(ns grass.runtime.state
    (:require [grass.runtime.lifecycle.contracts :as contracts]))

(def recent-event-limit 200)

(def default-heartbeat-state
     {:status :idle
      :interval-ms nil
      :last-started-at nil
      :last-finished-at nil
      :next-run-at nil
      :failure-count 0
      :last-error nil})

(defn now
      []
      (.toString (java.time.Instant/now)))

(defn- runtime-id
       []
       (str "rt_" (random-uuid)))

(defn create-runtime-state
      ([workspace-dir]
       (create-runtime-state workspace-dir {}))
      ([workspace-dir {:keys [preset preset-registry hook-point-registry notifications policies outbox heartbeat]
                       :or {preset :home
                            preset-registry {}
                            hook-point-registry {}
                            notifications []
                            policies []
                            outbox []
                            heartbeat default-heartbeat-state}}]
       (contracts/assert-runtime-state!
        {:runtime/id (runtime-id)
         :runtime/workspace-dir workspace-dir
         :packages {}
         :tool-registry {}
         :tool-short-name-index {}
         :lens-registry {}
         :hook-point-registry hook-point-registry
         :hook-handler-registry {}
         :event-seq 0
         :events []
         :current-package nil
         :preset preset
         :preset-registry preset-registry
         :notifications notifications
         :policies policies
         :outbox outbox
         :heartbeat (merge default-heartbeat-state heartbeat)})))

(defn runtime-snapshot
      [runtime]
      @(:state runtime))

(defn persist-runtime!
      [runtime]
      (when-let [persist! (:persist! runtime)]
                (persist!)))

(defn update-runtime!
      [runtime f & args]
      (contracts/assert-runtime-handle! runtime)
      (let [updated-state (swap! (:state runtime)
                                 (fn [current-state]
                                     (let [validated-state (contracts/assert-runtime-state! current-state)
                                           next-state (apply f validated-state args)]
                                          (contracts/assert-runtime-state! next-state))))]
           (persist-runtime! runtime)
           updated-state))

(defn event-record
      [event-seq event-type payload]
      {:event/seq event-seq
       :event/ts (now)
       :event/type event-type
       :event/payload payload})

(defn trim-events
      [events]
      (let [events (vec events)]
           (if (> (count events) recent-event-limit)
               (subvec events (- (count events) recent-event-limit))
               events)))

(defn normalize-events-with-sequence
      [events persisted-event-seq]
      (let [{normalized-events :events
             normalized-event-seq :event-seq}
            (reduce (fn [{:keys [events event-seq]} event]
                        (let [assigned-event-seq (or (:event/seq event)
                                                     (inc event-seq))]
                             {:events (conj events (assoc event :event/seq assigned-event-seq))
                              :event-seq (max event-seq assigned-event-seq)}))
                    {:events []
                     :event-seq 0}
                    events)]
           {:events (trim-events normalized-events)
            :event-seq (max normalized-event-seq (or persisted-event-seq 0))}))

(defn events-after-seq
      [snapshot last-event-seq]
      (->> (:events snapshot)
           (filter #(> (:event/seq %) (or last-event-seq 0)))
           vec))

(defn append-event-to-state
      [current-state event-type payload]
      (let [next-event-seq (inc (or (:event-seq current-state) 0))
            event (event-record next-event-seq event-type payload)]
           (-> current-state
               (assoc :event-seq next-event-seq)
               (update :events #(trim-events (conj (vec %) event))))))

(defn append-event!
      [runtime event-type payload]
      (let [updated-state (update-runtime! runtime append-event-to-state event-type payload)]
           (peek (:events updated-state))))

(defn normalize-heartbeat-state
      [heartbeat]
      (merge default-heartbeat-state heartbeat))

(defn update-heartbeat!
      [runtime f & args]
      (let [updated-state (update-runtime! runtime
                                           update
                                           :heartbeat
                                           (fn [heartbeat]
                                               (normalize-heartbeat-state
                                                (apply f (normalize-heartbeat-state heartbeat) args))))]
           (:heartbeat updated-state)))

(defn record-heartbeat-start!
      [runtime {:keys [started-at interval-ms event-payload]}]
      (update-runtime!
       runtime
       (fn [current-state]
           (let [heartbeat-before (normalize-heartbeat-state (:heartbeat current-state))]
                (-> current-state
                    (assoc :heartbeat
                           (normalize-heartbeat-state
                            (cond-> (assoc heartbeat-before :last-started-at started-at)
                                    (contains? #{:idle :stopped} (:status heartbeat-before))
                                    (assoc :status :idle)
                                    (some? interval-ms)
                                    (assoc :interval-ms interval-ms))))
                    (append-event-to-state :heartbeat-start event-payload))))))

(defn record-heartbeat-finished!
      [runtime {:keys [finished-at next-run-at event-payload]}]
      (update-runtime!
       runtime
       (fn [current-state]
           (-> current-state
               (assoc :heartbeat
                      (normalize-heartbeat-state
                       (merge (normalize-heartbeat-state (:heartbeat current-state))
                              {:last-finished-at finished-at
                               :next-run-at next-run-at
                               :failure-count 0
                               :last-error nil})))
               (append-event-to-state :heartbeat-finished event-payload)))))

(defn record-heartbeat-failed!
      [runtime {:keys [finished-at next-run-at last-error event-payload]}]
      (update-runtime!
       runtime
       (fn [current-state]
           (let [heartbeat-before (normalize-heartbeat-state (:heartbeat current-state))]
                (-> current-state
                    (assoc :heartbeat
                           (normalize-heartbeat-state
                            (merge heartbeat-before
                                   {:last-finished-at finished-at
                                    :next-run-at next-run-at
                                    :failure-count (inc (:failure-count heartbeat-before))
                                    :last-error last-error})))
                    (append-event-to-state :heartbeat-failed event-payload))))))

(defn record-heartbeat-loop-start!
      [runtime {:keys [interval-ms max-iterations]}]
      (update-runtime!
       runtime
       (fn [current-state]
           (-> current-state
               (assoc :heartbeat
                      (normalize-heartbeat-state
                       (merge (normalize-heartbeat-state (:heartbeat current-state))
                              {:status :running
                               :interval-ms interval-ms
                               :next-run-at nil
                               :last-error nil})))
               (append-event-to-state :heartbeat-loop-started
                                      {:interval-ms interval-ms
                                       :max-iterations max-iterations})))))

(defn record-heartbeat-loop-stopped!
      [runtime {:keys [status iterations reason failure]}]
      (update-runtime!
       runtime
       (fn [current-state]
           (-> current-state
               (assoc :heartbeat
                      (normalize-heartbeat-state
                       (merge (normalize-heartbeat-state (:heartbeat current-state))
                              {:status status
                               :next-run-at nil})))
               (append-event-to-state :heartbeat-loop-stopped
                                      (cond-> {:iterations iterations
                                               :reason reason}
                                              failure
                                              (assoc :failure failure)))))))

(defn- assert-unique!
       [registry registry-key value kind payload]
       (when (contains? registry registry-key)
             (throw (ex-info (str "Duplicate registry key: " registry-key)
                             (merge {:kind kind
                                     :registry-key registry-key}
                                    payload))))
       (assoc registry registry-key value))

(defn rebuild-derived-registries
      [packages]
      (reduce-kv
       (fn [acc package-name package-state]
           (if (= :loaded (:package/status package-state))
               (let [loaded-exports (:package/loaded-exports package-state)
                     tool-registry (reduce (fn [registry tool-entry]
                                               (assert-unique! registry
                                                               (:tool/id tool-entry)
                                                               tool-entry
                                                               :grass/duplicate-tool-id
                                                               {:package package-name}))
                                           (:tool-registry acc)
                                           (:tools loaded-exports))
                     tool-short-name-index (reduce (fn [index tool-entry]
                                                       (update index (:tool/name tool-entry) (fnil conj []) (:tool/id tool-entry)))
                                                   (:tool-short-name-index acc)
                                                   (:tools loaded-exports))
                     lens-registry (reduce (fn [registry lens-entry]
                                               (assert-unique! registry
                                                               (:lens/name lens-entry)
                                                               lens-entry
                                                               :grass/duplicate-lens-name
                                                               {:package package-name}))
                                           (:lens-registry acc)
                                           (:lenses loaded-exports))
                     hook-handler-registry (reduce (fn [registry hook-entry]
                                                       (update registry (:hook-handler/hook-point hook-entry)
                                                               (fnil conj [])
                                                               hook-entry))
                                                   (:hook-handler-registry acc)
                                                   (:hook-handlers loaded-exports))]
                    (assoc acc
                           :tool-registry tool-registry
                           :tool-short-name-index tool-short-name-index
                           :lens-registry lens-registry
                           :hook-handler-registry hook-handler-registry))
               acc))
       {:tool-registry {}
        :tool-short-name-index {}
        :lens-registry {}
        :hook-handler-registry {}}
       packages))

(defn assoc-derived-registries
      [state]
      (merge state (rebuild-derived-registries (:packages state))))
