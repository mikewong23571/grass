(ns grass.tools
  (:require [clojure.string :as str]))

(declare create-tool! call-tool search-tools)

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
  []
  {:tool-store (atom {})})

(defn- compile-tool-source
  [source]
  (let [form (read-string source)
        compiled (eval form)]
    (when-not (ifn? compiled)
      (throw (ex-info "Tool source must evaluate to a function"
                      {:kind :grass/invalid-tool-source
                       :source source})))
    compiled))

(defn- tool-manifest
  [tool]
  (select-keys tool [:name :description :input-schema :source :kind :created-at]))

(defn- tool-context
  [runtime]
  {:registry (:tool-store runtime)
   :create-tool! #(create-tool! runtime %)
   :call-tool (fn [name arguments]
                (call-tool runtime {:name name :arguments arguments}))
   :search-tools #(search-tools runtime %)})

(defn create-tool!
  [runtime {:keys [name description input-schema source] :as spec}]
  (when (str/blank? (or name ""))
    (throw (ex-info "tool-create requires a non-empty name"
                    {:kind :grass/invalid-tool-spec
                     :spec spec})))
  (when (str/blank? (or description ""))
    (throw (ex-info "tool-create requires a non-empty description"
                    {:kind :grass/invalid-tool-spec
                     :spec spec})))
  (when-not (map? input-schema)
    (throw (ex-info "tool-create requires an input-schema map"
                    {:kind :grass/invalid-tool-spec
                     :spec spec})))
  (when (str/blank? (or source ""))
    (throw (ex-info "tool-create requires source code"
                    {:kind :grass/invalid-tool-spec
                     :spec spec})))
  (let [compiled (compile-tool-source source)
        created-at (.toString (java.time.Instant/now))
        tool {:name name
              :description description
              :input-schema input-schema
              :source source
              :fn compiled
              :kind :user
              :created-at created-at}]
    (when (contains? @(:tool-store runtime) name)
      (throw (ex-info (str "Tool already exists: " name)
                      {:kind :grass/tool-already-exists
                       :name name})))
    (swap! (:tool-store runtime) assoc name tool)
    (assoc (tool-manifest tool) :created true)))

(defn call-tool
  [runtime {:keys [name arguments]}]
  (let [tool (get @(:tool-store runtime) name)]
    (when-not tool
      (throw (ex-info (str "Unknown tool: " name)
                      {:kind :grass/unknown-tool
                       :name name})))
    ((:fn tool) (tool-context runtime) (or arguments {}))))

(defn search-tools
  ([runtime]
   (search-tools runtime nil))
  ([runtime query]
   (let [needle (some-> query str/lower-case)]
     {:tools (->> @(:tool-store runtime)
                  vals
                  (filter (fn [{:keys [name description source]}]
                            (or (nil? needle)
                                (str/includes? (str/lower-case (or name "")) needle)
                                (str/includes? (str/lower-case (or description "")) needle)
                                (str/includes? (str/lower-case (or source "")) needle))))
                  (sort-by :name)
                  (mapv tool-manifest))})))

(defn meta-tool-definitions
  [runtime]
  [{:name "tool-create"
    :description "Create a new host-side tool. Source must evaluate to a Clojure function with signature (fn [ctx args] ...)."
    :input-schema {:type "object"
                   :properties {:name {:type "string"}
                                :description {:type "string"}
                                :input-schema {:type "object"}
                                :source {:type "string"}}
                   :required ["name" "description" "inputSchema" "source"]
                   :additionalProperties false}
    :handler #(create-tool! runtime %)}
   {:name "tool-call"
    :description "Call a previously created host-side tool by name."
    :input-schema {:type "object"
                   :properties {:name {:type "string"}
                                :arguments {:type "object"}}
                   :required ["name"]
                   :additionalProperties false}
    :handler #(call-tool runtime %)}
   {:name "tool-search"
    :description "Search host-side tools by name, description, or source."
    :input-schema {:type "object"
                   :properties {:query {:type "string"}}
                   :additionalProperties false}
    :handler #(search-tools runtime (:query %))}])

(defn exposed-tool-registry
  [runtime]
  (register-tools (meta-tool-definitions runtime)))

(defn dispatch-tool-call
  [registry request]
  (if-let [tool (get-in registry [:tools-by-name (:name request)])]
    (try
      (coerce-tool-response ((:handler tool) (:arguments request)))
      (catch Throwable t
        (failure-response (or (.getMessage t)
                              (str "Dynamic tool " (:name request) " failed")))))
    (failure-response (str "Unknown dynamic tool: " (:name request)))))
