(ns grass.runtime.loader
    (:require [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.manifest :as manifest]
              [grass.runtime.package-store :as package-store]
              [grass.runtime.state :as state]
              [grass.runtime.test-runner :as test-runner]))

(defn load-package-entry!
      [runtime package-name manifest package-state]
      (let [version (:version manifest)
            current-declared-namespaces (->> (concat (manifest/declared-package-namespaces manifest)
                                                     (test-runner/declared-namespaces-for-files
                                                      runtime
                                                      package-name
                                                      version
                                                      (concat (get-in manifest [:entry :files])
                                                              (get-in manifest [:tests :files]))))
                                             (filter some?)
                                             distinct
                                             vec)
            namespaces-to-reset (test-runner/package-namespaces-to-reset package-state current-declared-namespaces)]
           (test-runner/reset-package-namespaces! namespaces-to-reset)
           (doseq [path (get-in manifest [:entry :files])]
                  (load-file (.getAbsolutePath
                              (package-store/package-file runtime package-name version path))))
           {:loaded-namespaces current-declared-namespaces}))

(defn- resolve-var!
       [var-sym export]
       (let [resolved (try
                       (requiring-resolve var-sym)
                       (catch Throwable _
                              nil))]
            (when-not resolved
                      (throw (ex-info (str "Unable to resolve export var " var-sym)
                                      {:kind :grass/unresolved-export
                                       :export export})))
            resolved))

(defn- resolve-tool-export
       [package-name export]
       (let [resolved (resolve-var! (:var export) export)
             value (var-get resolved)]
            (when-not (ifn? value)
                      (throw (ex-info (str "Export var is not callable: " (:var export))
                                      {:kind :grass/invalid-export
                                       :export export})))
            {:export/type :tool
             :package/name package-name
             :tool/id (manifest/tool-id package-name (:name export))
             :tool/name (:name export)
             :tool/description (:description export)
             :tool/input-schema (:input-schema export)
             :tool/var (:var export)}))

(defn- resolve-lens-export
       [package-name export]
       (resolve-var! (:var export) export)
       {:export/type :lens
        :package/name package-name
        :lens/name (:name export)
        :lens/description (:description export)
        :lens/var (:var export)})

(defn- resolve-hook-handler-export
       [snapshot package-name export]
       (hooks/validate-hook-point! snapshot package-name (:hook-point export))
       (resolve-var! (:var export) export)
       {:export/type :hook-handler
        :package/name package-name
        :hook-handler/export-name (:name export)
        :hook-handler/name (manifest/tool-id package-name (:name export))
        :hook-handler/hook-point (:hook-point export)
        :hook-handler/description (:description export)
        :hook-handler/var (:var export)})

(defn resolve-package-exports
      [runtime package-name manifest]
      (let [snapshot (state/runtime-snapshot runtime)]
           (reduce (fn [acc export]
                       (case (:type export)
                             :tool (update acc :tools conj (resolve-tool-export package-name export))
                             :lens (update acc :lenses conj (resolve-lens-export package-name export))
                             :hook-handler (update acc :hook-handlers conj (resolve-hook-handler-export snapshot package-name export))))
                   {:tools []
                    :lenses []
                    :hook-handlers []}
                   (:exports manifest))))
