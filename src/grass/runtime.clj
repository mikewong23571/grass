(ns grass.runtime
    (:require [clojure.java.io :as io]
              [clojure.string :as str]
              [grass.runtime.dispatch :as dispatch]
              [grass.runtime.loader :as loader]
              [grass.runtime.manifest :as manifest]
              [grass.runtime.package-store :as package-store]
              [grass.runtime.state :as state]
              [grass.runtime.test-runner :as test-runner]))

(declare package-create! package-load! package-test! package-read package-search tool-call)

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

(defn create-runtime
      ([] (create-runtime {}))
      ([{:keys [workspace-dir]
         :or {workspace-dir ".grass-runtime"}}]
       (let [workspace-dir (.getAbsolutePath (io/file workspace-dir))]
            {:workspace-dir workspace-dir
             :state (atom (state/create-runtime-state workspace-dir))})))

(defn runtime-snapshot
      [runtime]
      (state/runtime-snapshot runtime))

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
                 {:keys [loaded-namespaces]} (loader/load-package-entry! runtime package manifest-data package-state)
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
           {:package (:package/name package-state)
            :version (:package/version package-state)
            :description (:package/description package-state)
            :status (:package/status package-state)
            :exports (package-export-summary package-state)
            :last-test (:package/last-test package-state)
            :files (sort (keys (:package/files package-state)))}))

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
                                      {:package (:package/name package-state)
                                       :version (:package/version package-state)
                                       :description (:package/description package-state)
                                       :status (:package/status package-state)
                                       :exports (package-export-summary package-state)})))})))

(defn package-list
      [runtime]
      (package-search runtime nil))

(defn tool-call
      [runtime request]
      (dispatch/invoke-tool runtime request))
