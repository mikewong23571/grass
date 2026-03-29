(ns grass.runtime.persistence
    (:require [clojure.edn :as edn]
              [clojure.java.io :as io]
              [grass.runtime.loader :as loader]
              [grass.runtime.manifest :as manifest]
              [grass.runtime.package-store :as package-store]
              [grass.runtime.state :as state]))

(defn state-file
      [workspace-dir]
      (io/file workspace-dir "state.edn"))

(defn notifications-file
      [workspace-dir]
      (io/file workspace-dir "notifications.edn"))

(defn events-file
      [workspace-dir]
      (io/file workspace-dir "events.edn"))

(defn- ensure-parent-dir!
       [file]
       (when-let [parent (.getParentFile file)]
                 (.mkdirs parent)))

(defn- write-edn-file!
       [file value]
       (ensure-parent-dir! file)
       (spit file (pr-str value)))

(defn- read-edn-file
       [file default-value]
       (if (.exists file)
           (edn/read-string (slurp file))
           default-value))

(defn load-runtime-data
      [workspace-dir]
      (let [state-path (state-file workspace-dir)]
           (when (.exists state-path)
                 {:state (read-edn-file state-path {})
                  :notifications (read-edn-file (notifications-file workspace-dir) [])
                  :events (read-edn-file (events-file workspace-dir) [])})))

(defn- persistable-package-state
       [package-state]
       (-> package-state
           (select-keys [:package/name
                         :package/version
                         :package/description
                         :package/manifest
                         :package/declared-namespaces
                         :package/loaded-namespaces
                         :package/status
                         :package/last-test
                         :package/created-at
                         :package/updated-at])
           (assoc :package/file-paths (->> (:package/files package-state)
                                           keys
                                           sort
                                           vec))))

(defn- persistable-runtime-state
       [snapshot]
       {:runtime/id (:runtime/id snapshot)
        :runtime/workspace-dir (:runtime/workspace-dir snapshot)
        :current-package (:current-package snapshot)
        :preset (:preset snapshot)
        :preset-registry (:preset-registry snapshot)
        :policies (vec (:policies snapshot))
        :outbox (vec (:outbox snapshot))
        :heartbeat (state/normalize-heartbeat-state (:heartbeat snapshot))
        :packages (into {}
                        (keep (fn [[package-name package-state]]
                                  (when-not (= "grass.core" package-name)
                                            [package-name (persistable-package-state package-state)])))
                        (:packages snapshot))})

(defn save-runtime!
      [runtime]
      (let [snapshot (state/runtime-snapshot runtime)
            workspace-dir (:workspace-dir runtime)
            persisted-state (persistable-runtime-state snapshot)
            notifications (vec (:notifications snapshot))
            events (->> (:events snapshot)
                        (take-last state/recent-event-limit)
                        vec)]
           (write-edn-file! (state-file workspace-dir) persisted-state)
           (write-edn-file! (notifications-file workspace-dir) notifications)
           (write-edn-file! (events-file workspace-dir) events)
           {:saved true
            :workspace-dir workspace-dir
            :packages (count (:packages persisted-state))
            :notifications (count notifications)
            :events (count events)}))

(defn- package-restore-error
       [message data]
       (throw (ex-info message
                       (merge {:kind :grass/package-restore-failed}
                              data))))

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
                  :package/last-test (:package/last-test persisted-package)
                  :package/created-at (:package/created-at persisted-package)
                  :package/updated-at (:package/updated-at persisted-package)})))

(defn- restore-user-packages
       [runtime persisted-packages]
       (reduce-kv (fn [packages package-name persisted-package]
                      (assoc packages
                             package-name
                             (restore-package-record runtime package-name persisted-package)))
                  {}
                  persisted-packages))

(defn- reload-loaded-packages
       [runtime packages]
       (let [loaded-packages (->> packages
                                  (filter (fn [[package-name package-state]]
                                              (and (= :loaded (:package/status package-state))
                                                   (not= "grass.core" package-name))))
                                  (sort-by (fn [[package-name package-state]]
                                               [(:package/updated-at package-state)
                                                (:package/created-at package-state)
                                                package-name]))
                                  vec)
             loaded-package-names (set (map first loaded-packages))
             dependencies-by-package (into {}
                                           (map (fn [[package-name package-state]]
                                                    [package-name
                                                     (->> (get-in package-state [:package/manifest :dependencies])
                                                          (filter loaded-package-names)
                                                          vec)]))
                                           loaded-packages)
             visited (atom {})
             ordered (atom [])]
            (letfn [(visit! [package-name]
                            (case (get @visited package-name)
                                  :done nil
                                  :visiting (package-restore-error
                                             "Loaded package dependency cycle during restore"
                                             {:package package-name
                                              :dependencies (get dependencies-by-package package-name)})
                                  (do
                                   (swap! visited assoc package-name :visiting)
                                   (doseq [dependency (get dependencies-by-package package-name)]
                                          (visit! dependency))
                                   (swap! visited assoc package-name :done)
                                   (swap! ordered conj package-name))))]
                   (doseq [[package-name _] loaded-packages]
                          (visit! package-name)))
            (let [loaded-order (mapv (fn [package-name]
                                         [package-name (get packages package-name)])
                                     @ordered)
                  restore-step (fn [acc [package-name package-state]]
                                   (try
                                    (let [manifest-data (:package/manifest package-state)
                                          {:keys [loaded-namespaces]} (loader/load-package-entry!
                                                                       runtime
                                                                       package-name
                                                                       manifest-data
                                                                       package-state)
                                          exports (loader/resolve-package-exports runtime package-name manifest-data)]
                                         (assoc acc
                                                package-name
                                                (assoc package-state
                                                       :package/loaded-namespaces loaded-namespaces
                                                       :package/loaded-exports exports)))
                                    (catch Throwable t
                                           (let [data (ex-data t)]
                                                (package-restore-error
                                                 "Package reload failed during restore"
                                                 (merge {:package package-name
                                                         :version (:package/version package-state)
                                                         :cause-kind (:kind data)
                                                         :cause-message (or (.getMessage t)
                                                                            "restore reload failed")}
                                                        (dissoc data :kind)))))))]
                 (reduce restore-step packages loaded-order))))

(defn- normalize-restored-heartbeat
       [heartbeat]
       (let [normalized (state/normalize-heartbeat-state heartbeat)]
            (if (= :running (:status normalized))
                (assoc normalized
                       :status :stopped
                       :next-run-at nil)
                normalized)))

(defn restore-runtime-state
      [runtime blank-state persisted-data]
      (let [{persisted-state :state
             persisted-notifications :notifications
             persisted-events :events} persisted-data
            restored-user-packages (restore-user-packages runtime (:packages persisted-state))
            merged-packages (merge (:packages blank-state) restored-user-packages)
            reloaded-packages (reload-loaded-packages runtime merged-packages)]
           (-> blank-state
               (assoc :runtime/id (:runtime/id persisted-state))
               (assoc :current-package (:current-package persisted-state))
               (assoc :preset (:preset persisted-state))
               (assoc :preset-registry (:preset-registry persisted-state))
               (assoc :policies (vec (:policies persisted-state)))
               (assoc :outbox (vec (:outbox persisted-state)))
               (assoc :notifications (vec persisted-notifications))
               (assoc :events (->> persisted-events
                                   (take-last state/recent-event-limit)
                                   vec))
               (assoc :heartbeat (normalize-restored-heartbeat (:heartbeat persisted-state)))
               (assoc :packages reloaded-packages)
               state/assoc-derived-registries)))
