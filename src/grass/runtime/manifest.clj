(ns grass.runtime.manifest
    (:require [clojure.edn :as edn]
              [clojure.set :as set]
              [clojure.string :as str]))

(defn tool-id
      [package-name tool-name]
      (str package-name "/" tool-name))

(defn- normalize-file-path-key
       [path]
       (cond
        (string? path) path
        (keyword? path) (subs (str path) 1)
        (symbol? path) (str path)
        :else
        (throw (ex-info "Package file path keys must be strings, keywords, or symbols"
                        {:kind :grass/invalid-package-spec
                         :path path}))))

(defn normalize-package-files
      [files]
      (into {}
            (map (fn [[path content]]
                     [(normalize-file-path-key path) content]))
            files))

(defn- require-string
       [manifest path]
       (let [value (get manifest path)]
            (when-not (and (string? value) (not (str/blank? value)))
                      (throw (ex-info (str "Manifest missing required string at " path)
                                      {:kind :grass/invalid-package-manifest
                                       :path path
                                       :manifest manifest})))
            value))

(defn- require-symbol
       [manifest path]
       (let [value (get-in manifest path)]
            (when-not (symbol? value)
                      (throw (ex-info (str "Manifest missing required symbol at " path)
                                      {:kind :grass/invalid-package-manifest
                                       :path path
                                       :manifest manifest})))
            value))

(defn- require-sequential
       [manifest path]
       (let [value (get-in manifest path)]
            (when-not (sequential? value)
                      (throw (ex-info (str "Manifest missing required sequence at " path)
                                      {:kind :grass/invalid-package-manifest
                                       :path path
                                       :manifest manifest})))
            (vec value)))

(defn normalize-export
      [export]
      (let [export (cond-> export
                           (and (nil? (:type export)) (contains? export :tool-name))
                           (-> (assoc :type :tool)
                               (assoc :name (:tool-name export))
                               (dissoc :tool-name)))
            export-type (:type export)
            export-name (or (:name export)
                            (when-let [var-sym (:var export)]
                                      (name var-sym)))
            base-export (assoc export :name export-name)]
           (when-not (map? export)
                     (throw (ex-info "Package export must be a map"
                                     {:kind :grass/invalid-package-manifest
                                      :export export})))
           (when-not (symbol? (:var base-export))
                     (throw (ex-info "Package export missing :var"
                                     {:kind :grass/invalid-package-manifest
                                      :export export})))
           (when-not (and (string? (:description base-export))
                          (not (str/blank? (:description base-export))))
                     (throw (ex-info "Package export missing :description"
                                     {:kind :grass/invalid-package-manifest
                                      :export export})))
           (case export-type
                 :tool
                 (do
                  (when-not (and (string? export-name) (not (str/blank? export-name)))
                            (throw (ex-info "Tool export missing :name"
                                            {:kind :grass/invalid-package-manifest
                                             :export export})))
                  (when-not (map? (:input-schema base-export))
                            (throw (ex-info "Tool export missing :input-schema"
                                            {:kind :grass/invalid-package-manifest
                                             :export export})))
                  (-> base-export
                      (assoc :type :tool)
                      (dissoc :tool-name)))

                 :lens
                 (do
                  (when-not (and (string? export-name) (not (str/blank? export-name)))
                            (throw (ex-info "Lens export missing :name"
                                            {:kind :grass/invalid-package-manifest
                                             :export export})))
                  (assoc base-export :type :lens))

                 :hook-handler
                 (do
                  (when-not (keyword? (:hook-point base-export))
                            (throw (ex-info "Hook handler export missing :hook-point"
                                            {:kind :grass/invalid-package-manifest
                                             :export export})))
                  (assoc base-export :type :hook-handler))

                 (throw (ex-info "Unsupported package export type"
                                 {:kind :grass/invalid-package-manifest
                                  :export export})))))

(defn parse-package-manifest
      [files]
      (let [manifest-source (get files "package.edn")]
           (when-not (string? manifest-source)
                     (throw (ex-info "package-create requires files[\"package.edn\"]"
                                     {:kind :grass/invalid-package-spec
                                      :files (keys files)})))
           (let [manifest (edn/read-string manifest-source)]
                {:name (require-string manifest :name)
                 :version (require-string manifest :version)
                 :description (require-string manifest :description)
                 :entry {:ns (require-symbol manifest [:entry :ns])
                         :files (require-sequential manifest [:entry :files])}
                 :tests {:namespaces (vec (filter some? (get-in manifest [:tests :namespaces] [])))
                         :files (vec (get-in manifest [:tests :files] []))}
                 :exports (mapv normalize-export (get manifest :exports []))
                 :dependencies (vec (get manifest :dependencies []))
                 :raw manifest})))

(defn declared-package-namespaces
      ([manifest]
       (declared-package-namespaces manifest nil))
      ([manifest files]
       (let [path->ns (fn [path]
                          (when-let [content (get files path)]
                                    (when-let [[_ ns-name] (re-find #"\(ns\s+([^\s\)]+)" content)]
                                              (symbol ns-name))))
             file-namespaces (when files
                                   (keep path->ns
                                         (concat (get-in manifest [:entry :files])
                                                 (get-in manifest [:tests :files]))))]
            (->> (concat [(:ns (:entry manifest))]
                         (get-in manifest [:tests :namespaces])
                         file-namespaces)
                 (filter some?)
                 distinct
                 vec))))

(defn export-summary
      [package-name manifest]
      {:tools (->> (:exports manifest)
                   (filter #(= :tool (:type %)))
                   (mapv (fn [export]
                             {:tool-id (tool-id package-name (:name export))
                              :name (:name export)
                              :description (:description export)})))
       :lenses (->> (:exports manifest)
                    (filter #(= :lens (:type %)))
                    (mapv (fn [export]
                              {:name (:name export)
                               :description (:description export)})))
       :hook-handlers (->> (:exports manifest)
                           (filter #(= :hook-handler (:type %)))
                           (mapv (fn [export]
                                     {:hook-point (:hook-point export)
                                      :name (tool-id package-name (:name export))
                                      :description (:description export)})))})

(defn validate-namespace-ownership!
      [snapshot package-name declared-namespaces]
      (let [declared-set (set declared-namespaces)
            conflicts (->> (:packages snapshot)
                           (keep (fn [[other-package other-state]]
                                     (when (not= other-package package-name)
                                           (let [shared (sort (set/intersection declared-set
                                                                                (set (:package/declared-namespaces other-state))))]
                                                (when (seq shared)
                                                      {:package other-package
                                                       :namespaces shared})))))
                           vec)]
           (when (seq conflicts)
                 (throw (ex-info "Package namespaces conflict with an existing package"
                                 {:kind :grass/package-namespace-conflict
                                  :package package-name
                                  :declared-namespaces declared-namespaces
                                  :conflicts conflicts})))))
