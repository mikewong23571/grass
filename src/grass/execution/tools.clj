(ns grass.execution.tools
    (:require [clojure.string :as str]
              [grass.runtime :as runtime]))

(defn- duplicate-names
       [tool-definitions]
       (->> tool-definitions
            (group-by :name)
            (keep (fn [[name tools]]
                      (when (> (count tools) 1)
                            name)))
            sort
            vec))

(defn- response-text
       [value]
       (cond
        (string? value) value
        (nil? value) ""
        :else (pr-str value)))

(defn success-response
      [value]
      {:success true
       :content-items [{:type "inputText"
                        :text (response-text value)}]})

(defn failure-response
      [message]
      {:success false
       :content-items [{:type "inputText"
                        :text message}]})

(defn- response-map?
       [value]
       (and (map? value)
            (or (contains? value :content-items)
                (contains? value :success))))

(defn- coerce-tool-response
       [value]
       (if (response-map? value)
           (merge {:success true} value)
           (success-response value)))

(defn register-tools
      [tool-definitions]
      (let [duplicates (duplicate-names tool-definitions)]
           (when (seq duplicates)
                 (throw (ex-info "Dynamic tool names must be unique"
                                 {:kind :grass/duplicate-tool-name
                                  :names duplicates})))
           {:tool-definitions (mapv #(select-keys % [:name :description :input-schema :defer-loading])
                                    tool-definitions)
            :tools-by-name (into {} (map (juxt :name identity)) tool-definitions)}))

(defn normalize-dynamic-tool-request
      [request]
      (let [params (:params request)]
           {:request-id (:id request)
            :tool-call-id (or (:tool-call-id params) (:call-id params))
            :name (or (:name params) (:tool params))
            :arguments (or (:arguments params) {})
            :thread-id (:thread-id params)
            :turn-id (:turn-id params)}))

(defn create-runtime
      ([] (runtime/create-runtime))
      ([opts] (runtime/create-runtime opts)))

(defn- arg-value
       [arguments & candidates]
       (some (fn [candidate]
                 (or (get arguments candidate)
                     (when (keyword? candidate)
                           (get arguments (name candidate)))
                     (when (string? candidate)
                           (get arguments (keyword candidate)))))
             candidates))

(defn- normalize-meta-tool-arguments
       [tool-name arguments]
       (case tool-name
             "package-create"
             {:files (or (arg-value arguments :files "files") {})}

             "package-test"
             {:package (arg-value arguments :package "package" :package-name "package-name" :packageName "packageName")}

             "package-load"
             {:package (arg-value arguments :package "package" :package-name "package-name" :packageName "packageName")}

             "package-read"
             {:package (arg-value arguments :package "package" :package-name "package-name" :packageName "packageName")}

             "tool-call"
             {:tool-id (arg-value arguments :tool-id "tool-id" :toolId "toolId")
              :tool-name (arg-value arguments :tool-name "tool-name" :toolName "toolName" :name "name")
              :arguments (or (arg-value arguments :arguments "arguments") {})}

             "package-search"
             {:query (arg-value arguments :query "query")}

             "tool-create"
             {:name (arg-value arguments :name "name")
              :description (arg-value arguments :description "description")
              :input-schema (arg-value arguments :input-schema "input-schema" :inputSchema "inputSchema")
              :source (arg-value arguments :source "source")}

             arguments))

(defn- single-tool-package-files
       [{:keys [name description input-schema source]}]
       (let [package-name (str "tool." name)
             ns-name (symbol (str "grass.runtime.generated." name))
             ns-file (str "src/" (str/replace (str ns-name) "." "/") ".clj")
             test-ns (symbol (str ns-name "-test"))
             test-file (str "test/" (str/replace (str test-ns) "." "/") ".clj")]
            {"package.edn"
             (pr-str {:name package-name
                      :version "0.1.0"
                      :description description
                      :entry {:ns ns-name
                              :files [ns-file]}
                      :tests {:namespaces [test-ns]
                              :files [test-file]}
                      :exports [{:type :tool
                                 :name name
                                 :var (symbol (str ns-name) (str name "-tool"))
                                 :description description
                                 :input-schema input-schema}]})
             ns-file
             (str "(ns " ns-name ")\n\n"
                  "(def " name "-tool\n"
                  "  " source ")\n")
             test-file
             (str "(ns " test-ns "\n"
                  "  (:require [clojure.test :refer [deftest is]]\n"
                  "            [" ns-name " :as sut]))\n\n"
                  "(deftest generated-tool-loads\n"
                  "  (is (ifn? sut/" name "-tool)))\n")}))

(defn tool-create!
      [runtime {:keys [name description input-schema source]}]
      (runtime/package-create! runtime {:files (single-tool-package-files {:name name
                                                                           :description description
                                                                           :input-schema input-schema
                                                                           :source source})}))

(defn meta-tool-definitions
      [runtime]
      [{:name "package-create"
        :description "Create or overwrite a package by writing files into the runtime workspace. files must contain package.edn."
        :input-schema {:type "object"
                       :properties {:files {:type "object"
                                            :additionalProperties {:type "string"}}}
                       :required ["files"]
                       :additionalProperties false}
        :handler #(runtime/package-create! runtime %)}
       {:name "package-test"
        :description "Run tests for a package already stored in the runtime."
        :input-schema {:type "object"
                       :properties {:package {:type "string"}}
                       :required ["package"]
                       :additionalProperties false}
        :handler #(runtime/package-test! runtime %)}
       {:name "package-load"
        :description "Load a package into the current runtime and rebuild the exported tool index."
        :input-schema {:type "object"
                       :properties {:package {:type "string"}}
                       :required ["package"]
                       :additionalProperties false}
        :handler #(runtime/package-load! runtime %)}
       {:name "package-read"
        :description "Read one package, including status, exports, test result, and files."
        :input-schema {:type "object"
                       :properties {:package {:type "string"}}
                       :required ["package"]
                       :additionalProperties false}
        :handler #(runtime/package-read runtime %)}
       {:name "tool-call"
        :description "Call an exported tool from a loaded package."
        :input-schema {:type "object"
                       :properties {:tool-id {:type "string"}
                                    :tool-name {:type "string"}
                                    :arguments {:type "object"}}
                       :anyOf [{:required ["tool-id"]}
                               {:required ["tool-name"]}]
                       :additionalProperties false}
        :handler #(runtime/tool-call runtime %)}
       {:name "package-search"
        :description "Search runtime packages and their exported tools."
        :input-schema {:type "object"
                       :properties {:query {:type "string"}}
                       :additionalProperties false}
        :handler #(runtime/package-search runtime (:query %))}])

(defn exposed-tool-registry
      [runtime]
      (register-tools (meta-tool-definitions runtime)))

(defn dispatch-tool-call
      [registry request]
      (let [tool-name (:name request)
            arguments (normalize-meta-tool-arguments tool-name (:arguments request))]
           (if-let [tool (get-in registry [:tools-by-name tool-name])]
                   (try
                    (coerce-tool-response ((:handler tool) arguments))
                    (catch Throwable t
                           (failure-response (or (.getMessage t)
                                                 (str "Dynamic tool " tool-name " failed")))))
                   (failure-response (str "Unknown dynamic tool: " tool-name)))))
