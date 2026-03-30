(ns grass.runtime
    (:require [clojure.java.io :as io]
              [clojure.string :as str]
              [grass.control.notification :as notification]
              [grass.control.preset :as preset-control]
              [grass.runtime.builtin :as builtin]
              [grass.runtime.lifecycle.contracts :as contracts]
              [grass.runtime.lifecycle.dispatch :as dispatch]
              [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.loader :as loader]
              [grass.runtime.manifest :as manifest]
              [grass.runtime.package-store :as package-store]
              [grass.runtime.persistence :as persistence]
              [grass.runtime.state :as state]
              [grass.runtime.test-runner :as test-runner]))

(declare package-create! package-load! package-test! package-read package-search tool-call
         switch-preset! enqueue-notification! mark-notification! notify! runtime-inspect)

(defn- package-record
       [manifest-data files previous-package-state]
       {:package/name (:name manifest-data)
        :package/version (:version manifest-data)
        :package/description (:description manifest-data)
        :package/manifest manifest-data
        :package/files files
        :package/declared-namespaces (manifest/declared-package-namespaces manifest-data files)
        :package/loaded-namespaces (vec (:package/loaded-namespaces previous-package-state))
        :package/loaded-exports {:tools []
                                 :lenses []
                                 :hook-handlers []}
        :package/restore-failure nil
        :package/status :created
        :package/last-test nil
        :package/created-at (state/now)
        :package/updated-at (state/now)})

(defn- require-package-state
       [runtime package-name]
       (let [package-state (get-in (state/runtime-snapshot runtime) [:packages package-name])]
            (when-not package-state
                      (throw (ex-info (str "Unknown package: " package-name)
                                      {:kind :grass/unknown-package
                                       :package package-name})))
            package-state))

(defn- package-export-summary
       [package-state]
       (manifest/export-summary (:package/name package-state)
                                (:package/manifest package-state)))

(defn- maybe-assoc-restore-failure
       [response package-state]
       (cond-> response
               (:package/restore-failure package-state)
               (assoc :restore-failure (:package/restore-failure package-state))))

(defn- require-loaded-package-dependencies!
       [snapshot package-name manifest-data]
       (let [missing (->> (:dependencies manifest-data)
                          (keep (fn [dependency]
                                    (let [dependency-state (get-in snapshot [:packages dependency])]
                                         (when (not= :loaded (:package/status dependency-state))
                                               {:package dependency
                                                :status (:package/status dependency-state)}))))
                          vec)]
            (when (seq missing)
                  (throw (ex-info (str "Package dependencies must be loaded before package-load: " package-name)
                                  {:kind :grass/package-dependencies-not-loaded
                                   :package package-name
                                   :missing missing})))))

(defn- namespace-owner-index
       [snapshot]
       (reduce-kv
        (fn [acc package-name package-state]
            (reduce (fn [index ns-sym]
                        (assoc index ns-sym package-name))
                    acc
                    (:package/declared-namespaces package-state)))
        {}
        (:packages snapshot)))

(defn- cross-package-runtime-dependencies
       [snapshot package-name loaded-namespaces]
       (let [owner-index (namespace-owner-index snapshot)]
            (->> loaded-namespaces
                 (mapcat (fn [ns-sym]
                             (when-let [nspace (find-ns ns-sym)]
                                       (concat
                                        (vals (ns-aliases nspace))
                                        (->> (vals (ns-refers nspace))
                                             (map #(-> % meta :ns))
                                             (filter some?))))))
                 (map ns-name)
                 (keep #(get owner-index %))
                 (remove #(= package-name %))
                 distinct
                 vec)))

(defn- validate-observed-package-dependencies!
       [snapshot package-name manifest-data loaded-namespaces]
       (let [declared (set (:dependencies manifest-data))
             observed (cross-package-runtime-dependencies snapshot package-name loaded-namespaces)
             undeclared (->> observed
                             (remove declared)
                             sort
                             vec)]
            (when (seq undeclared)
                  (throw (ex-info (str "Package uses undeclared runtime dependencies: " package-name)
                                  {:kind :grass/undeclared-package-dependencies
                                   :package package-name
                                   :undeclared undeclared
                                   :declared (vec (:dependencies manifest-data))})))))

(defn create-runtime
      ([] (create-runtime {}))
      ([{:keys [workspace-dir notification-sink preset policies]
         :or {workspace-dir ".grass-runtime"}}]
       (let [workspace-dir (.getAbsolutePath (io/file workspace-dir))
             preset-id (cond
                        (keyword? preset) preset
                        (string? preset) (keyword preset)
                        (nil? preset) (preset-control/default-preset-id)
                        :else preset)
             preset-registry (preset-control/default-presets)
             base-state (builtin/bootstrap-builtins
                         (state/create-runtime-state
                          workspace-dir
                          {:preset preset-id
                           :preset-registry preset-registry
                           :hook-point-registry (hooks/default-hook-points)
                           :notifications []
                           :policies (vec (or policies []))
                           :outbox []}))
             runtime-ref (volatile! nil)
             runtime (assoc {:workspace-dir workspace-dir
                             :notification-sink notification-sink
                             :scheduler (atom nil)
                             :state (atom base-state)}
                            :persist! #(persistence/save-runtime! @runtime-ref))
             persisted (persistence/load-runtime-data workspace-dir)]
            (preset-control/resolve-preset {:preset-registry preset-registry} preset-id)
            (contracts/assert-runtime-state! base-state)
            (vreset! runtime-ref runtime)
            (contracts/assert-runtime-handle! runtime)
            (if persisted
                (do
                 (reset! (:state runtime)
                         (persistence/restore-runtime-state runtime base-state persisted))
                 (persistence/save-runtime! runtime))
                (persistence/save-runtime! runtime))
            (contracts/assert-runtime-handle! runtime)
            runtime)))

(defn runtime-snapshot
      [runtime]
      (state/runtime-snapshot runtime))

(defn save-runtime!
      [runtime]
      (persistence/save-runtime! runtime))

(defn package-create!
      [runtime {:keys [files]}]
      (when-not (map? files)
                (throw (ex-info "package-create requires a files map"
                                {:kind :grass/invalid-package-spec})))
      (let [files (manifest/normalize-package-files files)
            manifest-data (manifest/parse-package-manifest files)
            package-name (:name manifest-data)
            version (:version manifest-data)
            snapshot (state/runtime-snapshot runtime)
            declared-namespaces (manifest/declared-package-namespaces manifest-data files)
            previous-package-state (get-in snapshot [:packages package-name])
            record (package-record manifest-data files previous-package-state)]
           (when (builtin/reserved-package-name? package-name)
                 (throw (ex-info (str "Reserved package name: " package-name)
                                 {:kind :grass/reserved-package-name
                                  :package package-name})))
           (manifest/validate-namespace-ownership! snapshot package-name declared-namespaces)
           (package-store/write-package-files! runtime package-name version files)
           (swap! (:state runtime)
                  (fn [current-state]
                      (-> current-state
                          (assoc-in [:packages package-name] record)
                          (assoc :current-package package-name)
                          state/assoc-derived-registries)))
           (state/append-event! runtime
                                :package-created
                                {:package package-name
                                 :version version})
           {:package package-name
            :version version
            :description (:description manifest-data)
            :created true
            :files (sort (keys files))}))

(defn package-test!
      [runtime {:keys [package]}]
      (let [package-state (require-package-state runtime package)
            manifest-data (:package/manifest package-state)
            result (test-runner/run-package-tests! runtime package manifest-data package-state)
            next-status (if (:passed result) :tested :test-failed)
            last-test {:passed (:passed result)
                       :summary (:summary result)
                       :output (:output result)
                       :failures (:failures result)}]
           (swap! (:state runtime)
                  (fn [current-state]
                      (-> current-state
                          (assoc-in [:packages package :package/last-test] last-test)
                          (assoc-in [:packages package :package/status] next-status)
                          (assoc-in [:packages package :package/restore-failure] nil)
                          (assoc-in [:packages package :package/loaded-namespaces] (:loaded-namespaces result))
                          (assoc-in [:packages package :package/loaded-exports] {:tools []
                                                                                 :lenses []
                                                                                 :hook-handlers []})
                          (assoc-in [:packages package :package/updated-at] (state/now))
                          (assoc :current-package package)
                          state/assoc-derived-registries)))
           (state/append-event! runtime
                                :package-tested
                                {:package package
                                 :summary (:summary result)
                                 :passed (:passed result)})
           {:package package
            :passed (:passed result)
            :summary (:summary result)
            :output (:output result)
            :failures (:failures result)}))

(defn package-load!
      [runtime {:keys [package]}]
      (let [package-state (require-package-state runtime package)]
           (when-not (= :tested (:package/status package-state))
                     (throw (ex-info (str "Package must pass package-test before package-load: " package)
                                     {:kind :grass/package-not-tested
                                      :package package
                                      :status (:package/status package-state)})))
           (let [manifest-data (:package/manifest package-state)
                 snapshot-before-load (state/runtime-snapshot runtime)
                 _ (require-loaded-package-dependencies! snapshot-before-load package manifest-data)
                 {:keys [loaded-namespaces]} (loader/load-package-entry! runtime package manifest-data package-state)
                 snapshot-after-load (state/runtime-snapshot runtime)
                 _ (validate-observed-package-dependencies! snapshot-after-load package manifest-data loaded-namespaces)
                 exports (loader/resolve-package-exports runtime package manifest-data)
                 export-summary {:tools (mapv :tool/id (:tools exports))
                                 :lenses (mapv :lens/name (:lenses exports))
                                 :hook-handlers (mapv (fn [handler]
                                                          {:hook-point (:hook-handler/hook-point handler)
                                                           :name (:hook-handler/name handler)})
                                                      (:hook-handlers exports))}]
                (swap! (:state runtime)
                       (fn [current-state]
                           (-> current-state
                               (assoc-in [:packages package :package/status] :loaded)
                               (assoc-in [:packages package :package/restore-failure] nil)
                               (assoc-in [:packages package :package/loaded-namespaces] loaded-namespaces)
                               (assoc-in [:packages package :package/loaded-exports] exports)
                               (assoc-in [:packages package :package/updated-at] (state/now))
                               (assoc :current-package package)
                               state/assoc-derived-registries)))
                (state/append-event! runtime
                                     :package-loaded
                                     {:package package
                                      :exports export-summary})
                {:package package
                 :loaded true
                 :exports export-summary})))

(defn package-read
      [runtime {:keys [package]}]
      (let [package-state (require-package-state runtime package)]
           (maybe-assoc-restore-failure
            {:package (:package/name package-state)
             :version (:package/version package-state)
             :description (:package/description package-state)
             :status (:package/status package-state)
             :exports (package-export-summary package-state)
             :last-test (:package/last-test package-state)
             :files (sort (keys (:package/files package-state)))}
            package-state)))

(defn package-search
      ([runtime]
       (package-search runtime nil))
      ([runtime query]
       (let [needle (some-> query str/lower-case)]
            {:packages (->> (:packages (state/runtime-snapshot runtime))
                            vals
                            (filter (fn [package-state]
                                        (let [export-summary (package-export-summary package-state)
                                              searchable-values (concat
                                                                 [(:package/name package-state)
                                                                  (:package/description package-state)]
                                                                 (map :tool-id (:tools export-summary))
                                                                 (map :name (:tools export-summary))
                                                                 (map :name (:lenses export-summary))
                                                                 (map :name (:hook-handlers export-summary)))]
                                             (or (nil? needle)
                                                 (some #(str/includes? (str/lower-case (or % "")) needle)
                                                       searchable-values)))))
                            (sort-by :package/name)
                            (mapv (fn [package-state]
                                      (maybe-assoc-restore-failure
                                       {:package (:package/name package-state)
                                        :version (:package/version package-state)
                                        :description (:package/description package-state)
                                        :status (:package/status package-state)
                                        :exports (package-export-summary package-state)}
                                       package-state))))})))

(defn package-list
      [runtime]
      (package-search runtime nil))

(defn switch-preset!
      [runtime {:keys [preset]}]
      (let [preset-id (cond
                       (keyword? preset) preset
                       (string? preset) (keyword preset)
                       :else preset)]
           (preset-control/switch-preset! runtime preset-id)))

(defn enqueue-notification!
      [runtime payload]
      (notification/enqueue-notification! runtime payload))

(defn unread-notifications
      [runtime]
      (notification/unread-notifications (state/runtime-snapshot runtime)))

(defn mark-notification!
      [runtime {:keys [notification status]}]
      (notification/mark-notification! runtime notification status))

(defn notify!
      [runtime payload]
      (notification/emit-outbox! runtime payload))

(defn- runtime-inspect-summary
       [snapshot]
       {:runtime/id (:runtime/id snapshot)
        :preset (:preset snapshot)
        :current-package (:current-package snapshot)
        :packages (->> (:packages snapshot)
                       vals
                       (sort-by :package/name)
                       (mapv (fn [package-state]
                                 (maybe-assoc-restore-failure
                                  {:package (:package/name package-state)
                                   :status (:package/status package-state)
                                   :version (:package/version package-state)}
                                  package-state))))
        :unread-notifications (count (notification/unread-notifications snapshot))
        :hook-point-count (count (:hook-point-registry snapshot))
        :hook-handler-count (reduce + 0 (map count (vals (:hook-handler-registry snapshot))))
        :policies (vec (:policies snapshot))
        :outbox-count (count (:outbox snapshot))
        :recent-events (->> (:events snapshot)
                            (take-last 5)
                            (mapv (fn [event]
                                      {:event/type (:event/type event)
                                       :event/payload (:event/payload event)})))})

(defn runtime-inspect
      [runtime {:keys [path]}]
      (let [snapshot (state/runtime-snapshot runtime)
            top-level-key (fn [segment]
                              (cond
                               (keyword? segment) segment
                               (string? segment) (keyword segment)
                               :else segment))
            normalized-path (cond
                             (nil? path) nil
                             (vector? path) (cond-> (vec path)
                                                    (seq path) (update 0 top-level-key))
                             (sequential? path) (let [pathv (vec path)]
                                                     (cond-> pathv
                                                             (seq pathv) (update 0 top-level-key)))
                             :else [(top-level-key path)])]
           (if normalized-path
               (get-in snapshot normalized-path)
               (runtime-inspect-summary snapshot))))

(defn tool-call
      [runtime request]
      (dispatch/invoke-tool runtime request))
