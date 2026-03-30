(ns grass.runtime.lifecycle.restore
    (:require [grass.runtime.builtin :as builtin]
              [grass.runtime.lifecycle.contracts :as contracts]
              [grass.runtime.lifecycle.observability :as observability]
              [grass.runtime.loader :as loader]
              [grass.runtime.manifest :as manifest]
              [grass.runtime.package-store :as package-store]
              [grass.runtime.state :as state]))

(defn- package-restore-error
       [message data]
       (throw (ex-info message
                       (merge {:kind :grass/package-restore-failed}
                              data))))

(defn- restore-failure-data
       [phase throwable default-message]
       (let [data (ex-data throwable)]
            (observability/merge-throwable-summary
             (merge {:message (or (.getMessage throwable) default-message)
                     :phase phase
                     :kind (or (:kind data)
                               :grass/package-restore-failed)}
                    (dissoc data :kind))
             throwable
             :restore/package)))

(defn- restore-failed-package-state
       [persisted-package failure]
       {:package/name (:package/name persisted-package)
        :package/version (:package/version persisted-package)
        :package/description (:package/description persisted-package)
        :package/manifest (:package/manifest persisted-package)
        :package/files (into {}
                             (map (fn [path]
                                      [path nil]))
                             (:package/file-paths persisted-package))
        :package/declared-namespaces (vec (:package/declared-namespaces persisted-package))
        :package/loaded-namespaces []
        :package/loaded-exports {:tools []
                                 :lenses []
                                 :hook-handlers []}
        :package/status :restore-failed
        :package/restore-failure failure
        :package/last-test (:package/last-test persisted-package)
        :package/created-at (:package/created-at persisted-package)
        :package/updated-at (:package/updated-at persisted-package)})

(defn- restore-blocked-package-state
       [package-state dependency-name dependency-state]
       (assoc package-state
              :package/status :restore-blocked
              :package/loaded-namespaces []
              :package/loaded-exports {:tools []
                                       :lenses []
                                       :hook-handlers []}
              :package/restore-failure {:message "Dependency failed during restore"
                                        :phase :dependency-check
                                        :dependency dependency-name
                                        :dependency-status (:package/status dependency-state)}))

(defn- append-restore-failure-event
       [current-state package-name package-state]
       (state/append-event-to-state
        current-state
        :package-restore-failed
        {:package package-name
         :status (:package/status package-state)
         :failure (:package/restore-failure package-state)}))

(defn- restore-package-record
       [runtime package-name persisted-package]
       (let [version (:package/version persisted-package)]
            (when-not (package-store/package-dir-exists? runtime package-name version)
                      (package-restore-error
                       "Package directory missing during restore"
                       {:package package-name
                        :version version
                        :path (.getAbsolutePath (package-store/package-dir runtime package-name version))}))
            (let [files (package-store/read-package-files runtime package-name version)
                  actual-paths (->> files keys sort vec)
                  expected-paths (->> (:package/file-paths persisted-package) sort vec)
                  manifest-data (manifest/parse-package-manifest files)]
                 (when-not (= expected-paths actual-paths)
                           (package-restore-error
                            "Package file index mismatch during restore"
                            {:package package-name
                             :version version
                             :expected-paths expected-paths
                             :actual-paths actual-paths}))
                 (when-not (= package-name (:name manifest-data))
                           (package-restore-error
                            "Package manifest name mismatch during restore"
                            {:package package-name
                             :version version
                             :manifest-name (:name manifest-data)}))
                 (when-not (= version (:version manifest-data))
                           (package-restore-error
                            "Package manifest version mismatch during restore"
                            {:package package-name
                             :version version
                             :manifest-version (:version manifest-data)}))
                 {:package/name package-name
                  :package/version version
                  :package/description (:description manifest-data)
                  :package/manifest manifest-data
                  :package/files files
                  :package/declared-namespaces (manifest/declared-package-namespaces manifest-data files)
                  :package/loaded-namespaces (vec (:package/loaded-namespaces persisted-package))
                  :package/loaded-exports {:tools []
                                           :lenses []
                                           :hook-handlers []}
                  :package/status (:package/status persisted-package)
                  :package/restore-failure (:package/restore-failure persisted-package)
                  :package/last-test (:package/last-test persisted-package)
                  :package/created-at (:package/created-at persisted-package)
                  :package/updated-at (:package/updated-at persisted-package)})))

(defn- restore-user-packages
       [runtime persisted-packages]
       (reduce-kv (fn [{:keys [packages]} package-name persisted-package]
                      (try
                       {:packages (assoc packages
                                         package-name
                                         (restore-package-record runtime package-name persisted-package))}
                       (catch Throwable t
                              (let [failed-package (restore-failed-package-state
                                                    persisted-package
                                                    (restore-failure-data :package-record
                                                                          t
                                                                          "Package restore record failed"))]
                                   {:packages (assoc packages package-name failed-package)}))))
                  {:packages {}}
                  persisted-packages))

(defn- loaded-package-dependencies
       [packages]
       (let [loaded-package-names (->> packages
                                       (filter (fn [[package-name package-state]]
                                                   (and (= :loaded (:package/status package-state))
                                                        (not (builtin/reserved-package-name? package-name)))))
                                       (map first)
                                       set)]
            (into {}
                  (map (fn [[package-name package-state]]
                           [package-name
                            (->> (get-in package-state [:package/manifest :dependencies])
                                 (filter loaded-package-names)
                                 vec)]))
                  (filter (fn [[package-name package-state]]
                              (and (= :loaded (:package/status package-state))
                                   (not (builtin/reserved-package-name? package-name))))
                          packages))))

(defn- topologically-loaded-packages
       [packages]
       (let [dependencies-by-package (loaded-package-dependencies packages)
             reverse-dependencies (reduce-kv (fn [acc package-name dependencies]
                                                 (reduce (fn [reverse-index dependency]
                                                             (update reverse-index dependency (fnil conj []) package-name))
                                                         acc
                                                         dependencies))
                                             {}
                                             dependencies-by-package)
             indegree (reduce-kv (fn [acc package-name dependencies]
                                     (assoc acc package-name (count dependencies)))
                                 {}
                                 dependencies-by-package)
             queue (into clojure.lang.PersistentQueue/EMPTY
                         (sort (for [[package-name degree] indegree
                                     :when (zero? degree)]
                                    package-name)))]
            (loop [queue queue
                   indegree indegree
                   ordered []]
                  (if-let [package-name (peek queue)]
                          (let [queue' (pop queue)
                                dependents (sort (get reverse-dependencies package-name []))
                                {indegree' :indegree
                                 queue'' :queue} (reduce (fn [{:keys [indegree queue]} dependent]
                                                             (let [next-degree (dec (get indegree dependent))]
                                                                  (if (zero? next-degree)
                                                                      {:indegree (assoc indegree dependent next-degree)
                                                                       :queue (conj queue dependent)}
                                                                      {:indegree (assoc indegree dependent next-degree)
                                                                       :queue queue})))
                                                         {:indegree indegree
                                                          :queue queue'}
                                                         dependents)]
                               (recur queue'' indegree' (conj ordered package-name)))
                          {:ordered ordered
                           :cyclic (->> indegree
                                        (keep (fn [[package-name degree]]
                                                  (when (pos? degree)
                                                        package-name)))
                                        sort
                                        vec)}))))

(defn- reload-loaded-packages
       [runtime current-state packages]
       (let [{loaded-order :ordered
              cyclic-packages :cyclic} (topologically-loaded-packages packages)
             cyclic-package-set (set cyclic-packages)
             package-order (vec (concat loaded-order cyclic-packages))
             dependencies-by-package (loaded-package-dependencies packages)]
            (reduce
             (fn [{:keys [packages state]} package-name]
                 (let [package-state (get packages package-name)
                       dependency-states (->> (get-in package-state [:package/manifest :dependencies])
                                              (keep (fn [dependency]
                                                        (when-let [dependency-state (get packages dependency)]
                                                                  [dependency dependency-state]))))
                       failed-dependency (first (filter (fn [[_ dependency-state]]
                                                            (contains? #{:restore-failed :restore-blocked}
                                                                       (:package/status dependency-state)))
                                                        dependency-states))]
                      (cond
                       (contains? cyclic-package-set package-name)
                       (let [failed-package (assoc package-state
                                                   :package/status :restore-failed
                                                   :package/loaded-namespaces []
                                                   :package/loaded-exports {:tools []
                                                                            :lenses []
                                                                            :hook-handlers []}
                                                   :package/restore-failure {:message "Loaded package dependency cycle during restore"
                                                                             :phase :dependency-order
                                                                             :dependencies (get dependencies-by-package package-name)
                                                                             :kind :grass/package-restore-cycle})]
                            {:packages (assoc packages package-name failed-package)
                             :state (append-restore-failure-event state package-name failed-package)})

                       failed-dependency
                       (let [[dependency-name dependency-state] failed-dependency
                             blocked-package (restore-blocked-package-state package-state
                                                                            dependency-name
                                                                            dependency-state)]
                            {:packages (assoc packages package-name blocked-package)
                             :state (append-restore-failure-event state package-name blocked-package)})

                       :else
                       (try
                        (let [manifest-data (:package/manifest package-state)
                              {:keys [loaded-namespaces]} (loader/load-package-entry!
                                                           runtime
                                                           package-name
                                                           manifest-data
                                                           package-state)
                              exports (loader/resolve-package-exports runtime package-name manifest-data)
                              restored-package (assoc package-state
                                                      :package/loaded-namespaces loaded-namespaces
                                                      :package/loaded-exports exports
                                                      :package/restore-failure nil)]
                             {:packages (assoc packages package-name restored-package)
                              :state state})
                        (catch Throwable t
                               (let [failed-package (assoc package-state
                                                           :package/status :restore-failed
                                                           :package/loaded-namespaces []
                                                           :package/loaded-exports {:tools []
                                                                                    :lenses []
                                                                                    :hook-handlers []}
                                                           :package/restore-failure (restore-failure-data :reload
                                                                                                          t
                                                                                                          "Package reload failed during restore"))]
                                    {:packages (assoc packages package-name failed-package)
                                     :state (append-restore-failure-event state package-name failed-package)}))))))
             {:packages packages
              :state current-state}
             package-order)))

(defn- normalize-restored-heartbeat
       [heartbeat]
       (let [heartbeat (or heartbeat state/default-heartbeat-state)]
            (when-not (map? heartbeat)
                      (throw (ex-info "Invalid restored heartbeat state"
                                      {:kind :grass/invalid-runtime-state
                                       :path [:heartbeat]
                                       :expected "map"
                                       :value heartbeat})))
            (let [normalized (state/normalize-heartbeat-state heartbeat)]
                 (if (= :running (:status normalized))
                     (assoc normalized
                            :status :stopped
                            :next-run-at nil)
                     normalized))))

(defn restore-runtime-state
      [runtime blank-state persisted-data]
      (let [{persisted-state :state
             persisted-notifications :notifications
             persisted-events :events} persisted-data
            {normalized-events :events
             restored-event-seq :event-seq} (state/normalize-events-with-sequence persisted-events
                                                                                  (:event-seq persisted-state))
            {restored-user-packages :packages} (restore-user-packages runtime (:packages persisted-state))
            base-restored-state (-> blank-state
                                    (assoc :runtime/id (:runtime/id persisted-state))
                                    (assoc :current-package (:current-package persisted-state))
                                    (assoc :preset (:preset persisted-state))
                                    (assoc :preset-registry (:preset-registry persisted-state))
                                    (assoc :event-seq restored-event-seq)
                                    (assoc :policies (vec (:policies persisted-state)))
                                    (assoc :outbox (vec (:outbox persisted-state)))
                                    (assoc :notifications (vec persisted-notifications))
                                    (assoc :events normalized-events)
                                    (assoc :heartbeat (normalize-restored-heartbeat (:heartbeat persisted-state)))
                                    (assoc :packages (merge (:packages blank-state) restored-user-packages)))
            state-with-record-failures (reduce (fn [current-state [package-name package-state]]
                                                   (if (= :restore-failed (:package/status package-state))
                                                       (append-restore-failure-event current-state package-name package-state)
                                                       current-state))
                                               base-restored-state
                                               restored-user-packages)
            {reloaded-packages :packages
             state-after-reload-events :state} (reload-loaded-packages runtime
                                                                       state-with-record-failures
                                                                       (:packages state-with-record-failures))]
           (-> state-after-reload-events
               (assoc :packages reloaded-packages)
               state/assoc-derived-registries
               contracts/assert-runtime-state!)))
