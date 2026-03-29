(ns grass.runtime.builtin
    (:require [grass.core :as core]
              [grass.runtime.manifest :as manifest]
              [grass.runtime.state :as state]))

(def reserved-package-names
     #{"grass.core"})

(defn reserved-package-name?
      [package-name]
      (contains? reserved-package-names package-name))

(defn- builtin-manifest
       []
       (let [raw-exports (vec (concat core/lens-exports core/tool-exports))]
            {:name "grass.core"
             :version "0.1.0"
             :description "Grass core runtime capabilities"
             :entry {:ns 'grass.core
                     :files []}
             :tests {:namespaces []
                     :files []}
             :exports (mapv manifest/normalize-export raw-exports)
             :dependencies []
             :raw {:name "grass.core"
                   :version "0.1.0"
                   :description "Grass core runtime capabilities"
                   :entry {:ns 'grass.core
                           :files []}
                   :tests {:namespaces []
                           :files []}
                   :exports raw-exports}}))

(defn- tool-entry
       [package-name export]
       {:export/type :tool
        :package/name package-name
        :tool/id (manifest/tool-id package-name (:name export))
        :tool/name (:name export)
        :tool/description (:description export)
        :tool/input-schema (:input-schema export)
        :tool/var (:var export)})

(defn- lens-entry
       [package-name export]
       {:export/type :lens
        :package/name package-name
        :lens/name (:name export)
        :lens/description (:description export)
        :lens/var (:var export)})

(defn- builtin-loaded-exports
       [manifest-data]
       (reduce (fn [acc export]
                   (case (:type export)
                         :tool (update acc :tools conj (tool-entry (:name manifest-data) export))
                         :lens (update acc :lenses conj (lens-entry (:name manifest-data) export))
                         acc))
               {:tools []
                :lenses []
                :hook-handlers []}
               (:exports manifest-data)))

(defn builtin-package-records
      []
      (let [manifest-data (builtin-manifest)
            now (state/now)
            package-record {:package/name "grass.core"
                            :package/version "0.1.0"
                            :package/description "Grass core runtime capabilities"
                            :package/manifest manifest-data
                            :package/files {}
                            :package/declared-namespaces ['grass.core]
                            :package/loaded-namespaces ['grass.core]
                            :package/loaded-exports (builtin-loaded-exports manifest-data)
                            :package/status :loaded
                            :package/last-test nil
                            :package/created-at now
                            :package/updated-at now}]
           {"grass.core" package-record}))

(defn bootstrap-builtins
      [runtime-state]
      (-> runtime-state
          (update :packages merge (builtin-package-records))
          state/assoc-derived-registries))
