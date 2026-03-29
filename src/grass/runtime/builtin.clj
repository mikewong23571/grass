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

(defn- validate-builtin-export!
       [export]
       (let [var-sym (:var export)]
            (try
             (when-not (= "grass.core" (some-> var-sym namespace))
                       (throw (ex-info (str "Builtin export must resolve within grass.core: " var-sym)
                                       {:kind :grass/invalid-builtin-export
                                        :export export
                                        :export-var var-sym
                                        :reason :foreign-namespace})))
             (let [resolved (requiring-resolve var-sym)
                   value (var-get resolved)]
                  (when-not (ifn? value)
                            (throw (ex-info (str "Builtin export is not callable: " var-sym)
                                            {:kind :grass/invalid-builtin-export
                                             :export export
                                             :export-var var-sym
                                             :reason :not-callable}))))
             (catch clojure.lang.ExceptionInfo e
                    (if (= :grass/invalid-builtin-export (:kind (ex-data e)))
                        (throw e)
                        (throw (ex-info (str "Failed to resolve builtin export " var-sym)
                                        {:kind :grass/invalid-builtin-export
                                         :export export
                                         :export-var var-sym
                                         :reason :resolve-failed
                                         :cause-message (or (.getMessage e)
                                                            "builtin export resolution failed")}
                                        e))))
             (catch Throwable t
                    (throw (ex-info (str "Failed to resolve builtin export " var-sym)
                                    {:kind :grass/invalid-builtin-export
                                     :export export
                                     :export-var var-sym
                                     :reason :resolve-failed
                                     :cause-message (or (.getMessage t)
                                                        "builtin export resolution failed")}
                                    t))))))

(defn- validate-builtin-exports!
       [manifest-data]
       (doseq [export (:exports manifest-data)]
              (validate-builtin-export! export))
       manifest-data)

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
      (let [manifest-data (-> (builtin-manifest)
                              validate-builtin-exports!)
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
