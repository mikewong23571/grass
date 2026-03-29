(ns grass.control.heartbeat
    (:require [codex.app-server :as codex]
              [grass.execution.codex :as grass-codex]
              [grass.execution.tool-defs :as tool-defs]
              [grass.perception.prompt :as prompt]
              [grass.runtime :as runtime]
              [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.state :as state]))

(def default-model "gpt-5.4")

(defn- call-identity
       [call]
       [(:tool-id call) (:name call) (:arguments call)])

(defn- registry-tool-entry
       [runtime registry call]
       (or (when-let [tool-id (:tool-id call)]
                     (get-in (runtime/runtime-snapshot runtime) [:tool-registry tool-id]))
           (when-let [transport-name (:name call)]
                     (when-let [tool-definition (get-in registry [:tools-by-name transport-name])]
                               (get-in (runtime/runtime-snapshot runtime)
                                       [:tool-registry (:tool-id tool-definition)])))))

(defn- append-synthetic-tool-events!
       [runtime registry observed-calls final-tool-calls]
       (let [observed (set (map call-identity observed-calls))]
            (doseq [call final-tool-calls
                    :when (not (contains? observed (call-identity call)))]
                   (let [tool-entry (registry-tool-entry runtime registry call)]
                        (state/append-event! runtime
                                             :tool-called
                                             {:package (:package/name tool-entry)
                                              :tool-id (or (:tool-id call) (:tool/id tool-entry))
                                              :tool-name (or (:tool-name call)
                                                             (:tool/name tool-entry))
                                              :arguments (:arguments call)})))))

(defn- run-codex-turn!
       [{:keys [model client-info developer-instructions user-message dynamic-tools on-server-request]
         :or {model default-model}}]
       (grass-codex/install-sdk-compat!)
       (codex/with-client [raw-client {:on-server-request on-server-request}]
                          (let [client (grass-codex/initialize-client
                                        raw-client
                                        {:client-info (merge grass-codex/default-client-info client-info)})
                                thread (codex/thread-start
                                        client
                                        {:model model
                                         :developer-instructions developer-instructions
                                         :dynamic-tools dynamic-tools})
                                result (codex/run-turn thread user-message {:effort "low"})]
                               {:result result
                                :final-response (:final-response result)})))

(defn run-heartbeat!
      [runtime {:keys [model client-info user-message max-fragment-chars run-turn interval-ms next-run-at]
                :or {model default-model
                     user-message "Run one manual heartbeat."
                     max-fragment-chars 12000}}]
      (let [start-index (count (:events (runtime/runtime-snapshot runtime)))
            heartbeat-before (:heartbeat (runtime/runtime-snapshot runtime))
            started-at (state/now)
            runner (or run-turn run-codex-turn!)
            prompt-model* (atom nil)]
           (try
            (state/update-heartbeat!
             runtime
             merge
             (cond-> {:last-started-at started-at}
                     (contains? #{:idle :stopped} (:status heartbeat-before))
                     (assoc :status :idle)
                     (some? interval-ms)
                     (assoc :interval-ms interval-ms)))
            (state/append-event! runtime
                                 :heartbeat-start
                                 {:preset (:preset (runtime/runtime-snapshot runtime))
                                  :user-message user-message})
            (hooks/run-hooks! runtime
                              {:hook-point :heartbeat-start
                               :payload {:preset (:preset (runtime/runtime-snapshot runtime))
                                         :user-message user-message
                                         :interval-ms interval-ms}})
            (let [prompt-model (prompt/assemble-prompt-model runtime {:max-fragment-chars max-fragment-chars
                                                                      :user-message user-message})
                  _ (reset! prompt-model* prompt-model)
                  preset (get-in (runtime/runtime-snapshot runtime) [:preset-registry (:preset prompt-model)])
                  registry (tool-defs/visible-tool-registry runtime preset)
                  tool-calls (atom [])
                  on-server-request #(tool-defs/on-server-request registry tool-calls %)
                  turn-input (merge (prompt/prompt-model->codex-turn prompt-model)
                                    {:model model
                                     :client-info client-info
                                     :on-server-request on-server-request
                                     :prompt-model prompt-model})
                  run-result (runner turn-input)
                  final-tool-calls (vec (or (:tool-calls run-result) @tool-calls))
                  final-response (or (:final-response run-result)
                                     (get-in run-result [:result :final-response]))
                  finished-at (state/now)]
                 (state/update-heartbeat!
                  runtime
                  merge
                  {:last-finished-at finished-at
                   :next-run-at next-run-at
                   :failure-count 0
                   :last-error nil})
                 (append-synthetic-tool-events! runtime registry @tool-calls final-tool-calls)
                 (state/append-event! runtime
                                      :heartbeat-finished
                                      {:preset (:preset prompt-model)
                                       :tool-call-count (count final-tool-calls)})
                 (hooks/run-hooks! runtime
                                   {:hook-point :heartbeat-finished
                                    :payload {:preset (:preset prompt-model)
                                              :tool-call-count (count final-tool-calls)
                                              :final-response final-response}})
                 (let [runtime-state-after (runtime/runtime-snapshot runtime)
                       events-appended (subvec (vec (:events runtime-state-after)) start-index)]
                      {:preset (:preset prompt-model)
                       :prompt-model (dissoc prompt-model :dynamic-tool-definitions)
                       :tool-calls final-tool-calls
                       :final-response final-response
                       :events-appended events-appended
                       :runtime-state-after runtime-state-after
                       :result (:result run-result)}))
            (catch Throwable t
                   (let [finished-at (state/now)
                         message (or (.getMessage t) "heartbeat failed")
                         failure-count (inc (get-in (runtime/runtime-snapshot runtime)
                                                    [:heartbeat :failure-count]
                                                    0))]
                        (state/update-heartbeat!
                         runtime
                         merge
                         {:last-finished-at finished-at
                          :next-run-at next-run-at
                          :failure-count failure-count
                          :last-error message})
                        (state/append-event! runtime
                                             :heartbeat-failed
                                             {:preset (or (:preset @prompt-model*)
                                                          (:preset (runtime/runtime-snapshot runtime)))
                                              :message message})
                        (try
                         (hooks/run-hooks! runtime
                                           {:hook-point :heartbeat-failed
                                            :payload {:preset (or (:preset @prompt-model*)
                                                                  (:preset (runtime/runtime-snapshot runtime)))
                                                      :message message
                                                      :error t}})
                         (catch Throwable _
                                nil))
                        (throw t))))))
