(ns grass.runtime
    (:require [clojure.edn :as edn]
              [clojure.java.io :as io]
              [clojure.string :as str]
              [clojure.test :as t]))

(declare package-create! package-load! package-test! package-read package-search tool-call)

(defn- now []
       (.toString (java.time.Instant/now)))

(defn- runtime-id []
       (str "rt_" (random-uuid)))

(defn create-runtime
      ([] (create-runtime {}))
      ([{:keys [workspace-dir]
         :or {workspace-dir ".grass-runtime"}}]
       (let [workspace-dir (.getAbsolutePath (io/file workspace-dir))]
            {:workspace-dir workspace-dir
             :state (atom {:runtime/id (runtime-id)
                           :runtime/workspace-dir workspace-dir
                           :packages {}
                           :tool-index {}
                           :events []})})))

(defn runtime-snapshot
      [runtime]
      @(:state runtime))

(defn- append-event!
       [runtime type payload]
       (swap! (:state runtime)
              update :events conj
              {:event/ts (now)
               :event/type type
               :event/payload payload}))

(defn- package-dir
       [runtime package-name version]
       (io/file (:workspace-dir runtime) "packages" package-name version))

(defn- ensure-parent-dir!
       [file]
       (let [parent (.getParentFile file)]
            (when parent
                  (.mkdirs parent))))

(defn- write-package-files!
       [runtime package-name version files]
       (doseq [[path content] files]
              (let [target (io/file (package-dir runtime package-name version) path)]
                   (ensure-parent-dir! target)
                   (spit target content))))

(defn- package-file
       [runtime package-name version relative-path]
       (io/file (package-dir runtime package-name version) relative-path))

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

(defn- normalize-package-files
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

(defn- require-sequential
       [manifest path]
       (let [value (get-in manifest path)]
            (when-not (sequential? value)
                      (throw (ex-info (str "Manifest missing required sequence at " path)
                                      {:kind :grass/invalid-package-manifest
                                       :path path
                                       :manifest manifest})))
            (vec value)))

(defn- validate-export
       [export manifest]
       (when-not (and (map? export)
                      (string? (:tool-name export))
                      (symbol? (:var export))
                      (string? (:description export))
                      (map? (:input-schema export)))
                 (throw (ex-info "Invalid package export"
                                 {:kind :grass/invalid-package-manifest
                                  :manifest manifest
                                  :export export})))
       export)

(defn- parse-package-manifest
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
                  :entry {:ns (get-in manifest [:entry :ns])
                          :files (require-sequential manifest [:entry :files])}
                  :tests {:namespaces (vec (get-in manifest [:tests :namespaces] []))
                          :files (vec (get-in manifest [:tests :files] []))}
                  :exports (mapv #(validate-export % manifest) (get manifest :exports []))
                  :dependencies (vec (get manifest :dependencies []))
                  :raw manifest})))

(defn- package-record
       [manifest files]
       {:package/name (:name manifest)
        :package/version (:version manifest)
        :package/description (:description manifest)
        :package/manifest (:raw manifest)
        :package/files files
        :package/status :created
        :package/loaded-namespaces []
        :package/exports {}
        :package/last-test nil
        :package/created-at (now)
        :package/updated-at (now)})

(defn- package-manifest-data
       [runtime package-name]
       (let [pkg (get-in (runtime-snapshot runtime) [:packages package-name])]
            (when-not pkg
                      (throw (ex-info (str "Unknown package: " package-name)
                                      {:kind :grass/unknown-package
                                       :package package-name})))
            (parse-package-manifest (:package/files pkg))))

(defn package-create!
      [runtime {:keys [files]}]
      (when-not (map? files)
                (throw (ex-info "package-create requires a files map"
                                {:kind :grass/invalid-package-spec})))
      (let [files (normalize-package-files files)
            manifest (parse-package-manifest files)
            package-name (:name manifest)
            version (:version manifest)
            record (package-record manifest files)]
           (write-package-files! runtime package-name version files)
           (swap! (:state runtime)
                  assoc-in [:packages package-name] record)
           (append-event! runtime :package-created {:package package-name
                                                    :version version})
           {:package package-name
            :version version
            :description (:description manifest)
            :created true
            :files (sort (keys files))}))

(defn- load-entry-files!
       [runtime package-name manifest]
       (doseq [path (get-in manifest [:entry :files])]
              (load-file (.getAbsolutePath
                          (package-file runtime package-name (:version manifest) path)))))

(defn- load-test-files!
       [runtime package-name manifest]
       (doseq [path (get-in manifest [:tests :files])]
              (load-file (.getAbsolutePath
                          (package-file runtime package-name (:version manifest) path)))))

(defn- resolve-export
       [export]
       (let [var-sym (:var export)
             ns-sym (symbol (namespace var-sym))
             local-sym (symbol (name var-sym))
             nspace (find-ns ns-sym)
             resolved (when nspace (ns-resolve nspace local-sym))]
            (when-not resolved
                      (throw (ex-info (str "Unable to resolve export var " var-sym)
                                      {:kind :grass/unresolved-export
                                       :export export})))
            (let [value (var-get resolved)]
                 (when-not (ifn? value)
                           (throw (ex-info (str "Export var is not callable: " var-sym)
                                           {:kind :grass/invalid-export
                                            :export export})))
                 {:tool/name (:tool-name export)
                  :tool/description (:description export)
                  :tool/input-schema (:input-schema export)
                  :tool/var var-sym})))

(defn- tool-index-for-packages
       [packages]
       (reduce-kv
        (fn [acc package-name pkg]
            (reduce-kv
             (fn [inner tool-name export]
                 (when (contains? inner tool-name)
                       (throw (ex-info (str "Duplicate exported tool name: " tool-name)
                                       {:kind :grass/duplicate-exported-tool
                                        :tool-name tool-name
                                        :package package-name})))
                 (assoc inner tool-name {:package/name package-name
                                         :tool/name tool-name
                                         :tool/var (:tool/var export)}))
             acc
             (:package/exports pkg)))
        {}
        packages))

(defn package-load!
      [runtime {:keys [package]}]
      (let [package-state (get-in (runtime-snapshot runtime) [:packages package])]
           (when-not package-state
                     (throw (ex-info (str "Unknown package: " package)
                                     {:kind :grass/unknown-package
                                      :package package})))
           (when-not (= :tested (:package/status package-state))
                     (throw (ex-info (str "Package must pass package-test before package-load: " package)
                                     {:kind :grass/package-not-tested
                                      :package package
                                      :status (:package/status package-state)})))
           (let [manifest (package-manifest-data runtime package)
                 exports (do
                          (load-entry-files! runtime package manifest)
                          (into {}
                                (map (fn [export]
                                         [(:tool-name export) (resolve-export export)]))
                                (:exports manifest)))]
                (swap! (:state runtime)
                       (fn [state]
                           (let [state (-> state
                                           (assoc-in [:packages package :package/status] :loaded)
                                           (assoc-in [:packages package :package/loaded-namespaces]
                                                     [(:ns (:entry manifest))])
                                           (assoc-in [:packages package :package/exports] exports)
                                           (assoc-in [:packages package :package/updated-at] (now)))]
                                (assoc state :tool-index (tool-index-for-packages (:packages state))))))
                (append-event! runtime :package-loaded {:package package
                                                        :exports (sort (keys exports))})
                {:package package
                 :loaded true
                 :exports (sort (keys exports))})))

(defn- test-namespaces
       [manifest]
       (vec (filter some? (get-in manifest [:tests :namespaces]))))

(defn package-test!
      [runtime {:keys [package]}]
      (let [manifest (package-manifest-data runtime package)
            _ (load-entry-files! runtime package manifest)
            _ (load-test-files! runtime package manifest)
            namespaces (test-namespaces manifest)
            output (atom "")
            result (if (seq namespaces)
                       (let [summary (binding [*out* (java.io.StringWriter.)]
                                              (let [writer *out*
                                                    result (apply t/run-tests namespaces)]
                                                   (reset! output (str writer))
                                                   result))]
                            summary)
                       {:test 0 :pass 0 :fail 0 :error 0})]
           (swap! (:state runtime)
                  (fn [state]
                      (-> state
                          (assoc-in [:packages package :package/last-test]
                                    {:summary result
                                     :output @output})
                          (assoc-in [:packages package :package/status]
                                    (if (zero? (+ (:fail result 0) (:error result 0)))
                                        :tested
                                        :test-failed))
                          (assoc-in [:packages package :package/updated-at] (now)))))
           (append-event! runtime :package-tested {:package package
                                                   :summary result})
           {:package package
            :passed (zero? (+ (:fail result 0) (:error result 0)))
            :summary (select-keys result [:test :pass :fail :error])
            :output @output}))

(defn package-read
      [runtime {:keys [package]}]
      (let [pkg (get-in (runtime-snapshot runtime) [:packages package])]
           (when-not pkg
                     (throw (ex-info (str "Unknown package: " package)
                                     {:kind :grass/unknown-package
                                      :package package})))
           {:package (:package/name pkg)
            :version (:package/version pkg)
            :description (:package/description pkg)
            :status (:package/status pkg)
            :exports (sort (keys (:package/exports pkg)))
            :last-test (:package/last-test pkg)
            :files (sort (keys (:package/files pkg)))}))

(defn package-search
      ([runtime]
       (package-search runtime nil))
      ([runtime query]
       (let [needle (some-> query str/lower-case)]
            {:packages (->> (get (runtime-snapshot runtime) :packages)
                            vals
                            (filter (fn [pkg]
                                        (or (nil? needle)
                                            (str/includes? (str/lower-case (:package/name pkg)) needle)
                                            (str/includes? (str/lower-case (or (:package/description pkg) "")) needle)
                                            (some #(str/includes? (str/lower-case %) needle)
                                                  (keys (:package/exports pkg))))))
                            (sort-by :package/name)
                            (mapv (fn [pkg]
                                      {:package (:package/name pkg)
                                       :version (:package/version pkg)
                                       :description (:package/description pkg)
                                       :status (:package/status pkg)
                                       :exports (sort (keys (:package/exports pkg)))})))})))

(defn package-list
      [runtime]
      (package-search runtime nil))

(defn- runtime-context
       [runtime session]
       {:runtime runtime
        :session session
        :call-tool (fn [tool-name arguments]
                       (tool-call runtime {:tool-name tool-name
                                           :arguments arguments
                                           :session session}))
        :package-create #(package-create! runtime %)
        :package-test #(package-test! runtime %)
        :package-load #(package-load! runtime %)
        :package-read #(package-read runtime %)
        :package-search #(package-search runtime (:query %))})

(defn tool-call
      [runtime {:keys [tool-name arguments session]}]
      (let [tool-entry (get-in (runtime-snapshot runtime) [:tool-index tool-name])
            package-name (:package/name tool-entry)
            tool-var (:tool/var tool-entry)]
           (when-not package-name
                     (throw (ex-info (str "Unknown tool: " tool-name)
                                     {:kind :grass/unknown-tool
                                      :tool-name tool-name})))
           (let [ns-sym (symbol (namespace tool-var))
                 local-sym (symbol (name tool-var))
                 nspace (find-ns ns-sym)
                 resolved (when nspace (ns-resolve nspace local-sym))]
                (when-not resolved
                          (throw (ex-info (str "Unable to resolve tool var " tool-var)
                                          {:kind :grass/unresolved-tool-var
                                           :tool-name tool-name
                                           :tool-var tool-var})))
                (let [result ((var-get resolved) (runtime-context runtime session) (or arguments {}))]
                     (append-event! runtime :tool-called {:package package-name
                                                          :tool tool-name
                                                          :arguments arguments})
                     result))))
