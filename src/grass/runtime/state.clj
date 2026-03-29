(ns grass.runtime.state)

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
       {:runtime/id (runtime-id)
        :runtime/workspace-dir workspace-dir
        :packages {}
        :tool-registry {}
        :tool-short-name-index {}
        :lens-registry {}
        :hook-point-registry hook-point-registry
        :hook-handler-registry {}
        :events []
        :current-package nil
        :preset preset
        :preset-registry preset-registry
        :notifications notifications
        :policies policies
        :outbox outbox
        :heartbeat (merge default-heartbeat-state heartbeat)}))

(defn runtime-snapshot
      [runtime]
      @(:state runtime))

(defn persist-runtime!
      [runtime]
      (when-let [persist! (:persist! runtime)]
                (persist!)))

(defn event-record
      [event-type payload]
      {:event/ts (now)
       :event/type event-type
       :event/payload payload})

(defn append-event!
      [runtime event-type payload]
      (let [event (event-record event-type payload)]
           (swap! (:state runtime)
                  update :events
                  (fn [events]
                      (let [updated (conj (vec events) event)]
                           (if (> (count updated) recent-event-limit)
                               (subvec updated (- (count updated) recent-event-limit))
                               updated))))
           (persist-runtime! runtime)
           event))

(defn normalize-heartbeat-state
      [heartbeat]
      (merge default-heartbeat-state heartbeat))

(defn update-heartbeat!
      [runtime f & args]
      (let [updated-state (swap! (:state runtime)
                                 update
                                 :heartbeat
                                 (fn [heartbeat]
                                     (normalize-heartbeat-state
                                      (apply f (normalize-heartbeat-state heartbeat) args))))]
           (persist-runtime! runtime)
           (:heartbeat updated-state)))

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
