(ns grass.runtime.lifecycle.dispatch
    (:require [grass.runtime.lifecycle.api :as api]
              [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.lifecycle.observability :as observability]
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
                   (let [failure (observability/throwable-summary e :dispatch/tool-resolve)]
                        (throw (ex-info (str "Error while resolving tool var " tool-var)
                                        {:kind :grass/tool-resolve-failed
                                         :package (:package/name tool-entry)
                                         :tool-id (:tool/id tool-entry)
                                         :tool-name (:tool/name tool-entry)
                                         :tool-var tool-var
                                         :cause-message (:message failure)
                                         :failure failure}
                                        e)))))
        (catch Throwable t
               (let [failure (observability/throwable-summary t :dispatch/tool-resolve)]
                    (throw (ex-info (str "Error while resolving tool var " tool-var)
                                    {:kind :grass/tool-resolve-failed
                                     :package (:package/name tool-entry)
                                     :tool-id (:tool/id tool-entry)
                                     :tool-name (:tool/name tool-entry)
                                     :tool-var tool-var
                                     :cause-message (:message failure)
                                     :failure failure}
                                    t))))))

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
            (let [result ((var-get resolved) (api/build-tool-api runtime session) normalized-arguments)]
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
