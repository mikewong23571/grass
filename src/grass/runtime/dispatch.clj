(ns grass.runtime.dispatch
    (:require [grass.runtime.state :as state]))

(defn resolve-tool-target
      [snapshot {:keys [tool-id tool-name]}]
      (cond
       tool-id
       (or (get-in snapshot [:tool-registry tool-id])
           (throw (ex-info (str "Unknown tool: " tool-id)
                           {:kind :grass/unknown-tool
                            :tool-id tool-id})))

       tool-name
       (let [matches (vec (get-in snapshot [:tool-short-name-index tool-name]))]
            (cond
             (empty? matches)
             (throw (ex-info (str "Unknown tool: " tool-name)
                             {:kind :grass/unknown-tool
                              :tool-name tool-name}))

             (= 1 (count matches))
             (get-in snapshot [:tool-registry (first matches)])

             :else
             (throw (ex-info (str "Ambiguous tool name: " tool-name)
                             {:kind :grass/ambiguous-tool-name
                              :tool-name tool-name
                              :matches matches}))))

       :else
       (throw (ex-info "tool-call requires tool-id or tool-name"
                       {:kind :grass/invalid-tool-call}))))

(defn runtime-context
      [runtime session]
      {:runtime runtime
       :session session
       :call-tool (fn [tool-ref arguments]
                      ((requiring-resolve 'grass.runtime/tool-call)
                       runtime
                       {:tool-id (when (and (string? tool-ref) (re-find #"/" tool-ref)) tool-ref)
                        :tool-name (when (and (string? tool-ref) (not (re-find #"/" tool-ref))) tool-ref)
                        :arguments arguments
                        :session session}))
       :package-create #((requiring-resolve 'grass.runtime/package-create!) runtime %)
       :package-test #((requiring-resolve 'grass.runtime/package-test!) runtime %)
       :package-load #((requiring-resolve 'grass.runtime/package-load!) runtime %)
       :package-read #((requiring-resolve 'grass.runtime/package-read) runtime %)
       :package-search #((requiring-resolve 'grass.runtime/package-search) runtime (:query %))
       :switch-preset #((requiring-resolve 'grass.runtime/switch-preset!) runtime %)
       :runtime-inspect #((requiring-resolve 'grass.runtime/runtime-inspect) runtime %)
       :notify #((requiring-resolve 'grass.runtime/notify!) runtime %)
       :enqueue-notification #((requiring-resolve 'grass.runtime/enqueue-notification!) runtime %)
       :mark-notification #((requiring-resolve 'grass.runtime/mark-notification!) runtime %)})

(defn invoke-tool
      [runtime {:keys [arguments session] :as request}]
      (let [snapshot (state/runtime-snapshot runtime)
            tool-entry (resolve-tool-target snapshot request)
            tool-var (:tool/var tool-entry)
            ns-sym (symbol (namespace tool-var))
            local-sym (symbol (name tool-var))
            nspace (find-ns ns-sym)
            resolved (when nspace (ns-resolve nspace local-sym))]
           (when-not resolved
                     (throw (ex-info (str "Unable to resolve tool var " tool-var)
                                     {:kind :grass/unresolved-tool-var
                                      :tool-id (:tool/id tool-entry)
                                      :tool-name (:tool/name tool-entry)
                                      :tool-var tool-var})))
           (let [result ((var-get resolved) (runtime-context runtime session) (or arguments {}))]
                (state/append-event! runtime
                                     :tool-called
                                     {:package (:package/name tool-entry)
                                      :tool-id (:tool/id tool-entry)
                                      :tool-name (:tool/name tool-entry)
                                      :arguments arguments})
                result)))
