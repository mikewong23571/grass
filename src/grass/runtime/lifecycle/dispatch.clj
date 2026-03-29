(ns grass.runtime.lifecycle.dispatch
    (:require [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.state :as state]))

(defn- unresolved-tool-var-error
       [tool-entry tool-var]
       (ex-info (str "Unable to resolve tool var " tool-var)
                {:kind :grass/unresolved-tool-var
                 :package (:package/name tool-entry)
                 :tool-id (:tool/id tool-entry)
                 :tool-name (:tool/name tool-entry)
                 :tool-var tool-var
                 :cause-message nil}))

(defn- resolve-tool-var!
       [tool-entry tool-var]
       (try
        (let [resolved (requiring-resolve tool-var)]
             (when-not resolved
                       (throw (unresolved-tool-var-error tool-entry tool-var)))
             resolved)
        (catch clojure.lang.ExceptionInfo e
               (if (= :grass/unresolved-tool-var (:kind (ex-data e)))
                   (throw e)
                   (throw (ex-info (str "Error while resolving tool var " tool-var)
                                   {:kind :grass/tool-resolve-failed
                                    :package (:package/name tool-entry)
                                    :tool-id (:tool/id tool-entry)
                                    :tool-name (:tool/name tool-entry)
                                    :tool-var tool-var
                                    :cause-message (or (.getMessage e)
                                                       "tool resolution failed")}
                                   e))))
        (catch Throwable t
               (throw (ex-info (str "Error while resolving tool var " tool-var)
                               {:kind :grass/tool-resolve-failed
                                :package (:package/name tool-entry)
                                :tool-id (:tool/id tool-entry)
                                :tool-name (:tool/name tool-entry)
                                :tool-var tool-var
                                :cause-message (or (.getMessage t)
                                                   "tool resolution failed")}
                               t)))))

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
            normalized-arguments (or arguments {})
            base-payload {:package (:package/name tool-entry)
                          :tool-id (:tool/id tool-entry)
                          :tool-name (:tool/name tool-entry)
                          :arguments normalized-arguments
                          :session session}
            resolved (resolve-tool-var! tool-entry tool-var)]
           (hooks/run-hooks! runtime
                             {:hook-point :before-tool-execute
                              :session session
                              :payload base-payload})
           (try
            (let [result ((var-get resolved) (runtime-context runtime session) normalized-arguments)]
                 (state/append-event! runtime
                                      :tool-called
                                      base-payload)
                 (hooks/run-hooks! runtime
                                   {:hook-point :after-tool-execute
                                    :session session
                                    :payload (assoc base-payload :result result)})
                 result)
            (catch Throwable t
                   (try
                    (hooks/run-hooks! runtime
                                      {:hook-point :tool-failed
                                       :session session
                                       :payload (assoc base-payload
                                                       :error t
                                                       :error-message (or (.getMessage t)
                                                                          "tool failed"))})
                    (catch Throwable _
                           nil))
                   (throw t)))))
