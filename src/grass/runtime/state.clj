(ns grass.runtime.state)

(defn now
      []
      (.toString (java.time.Instant/now)))

(defn- runtime-id
       []
       (str "rt_" (random-uuid)))

(defn create-runtime-state
      [workspace-dir]
      {:runtime/id (runtime-id)
       :runtime/workspace-dir workspace-dir
       :packages {}
       :tool-registry {}
       :tool-short-name-index {}
       :lens-registry {}
       :hook-handler-registry {}
       :events []
       :current-package nil})

(defn runtime-snapshot
      [runtime]
      @(:state runtime))

(defn append-event!
      [runtime event-type payload]
      (swap! (:state runtime)
             update :events conj
             {:event/ts (now)
              :event/type event-type
              :event/payload payload}))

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
