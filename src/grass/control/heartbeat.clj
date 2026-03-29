(ns grass.control.heartbeat
    (:require [clojure.edn :as edn]
              [codex.app-server :as codex]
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

(defn- serializable-ex-data
       [throwable]
       (when-let [data (ex-data throwable)]
                 (try
                  (edn/read-string (pr-str data))
                  (catch Throwable _
                         {:unprintable-ex-data (str data)}))))

(defn- exception-summary
       [throwable]
       (cond-> {:class (.getName (class throwable))
                :message (or (.getMessage throwable) "heartbeat failed")}
               (some? (ex-data throwable))
               (assoc :data (serializable-ex-data throwable))))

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
      (let [snapshot-before (runtime/runtime-snapshot runtime)
            start-event-seq (:event-seq snapshot-before)
            started-at (state/now)
            runner (or run-turn run-codex-turn!)
            prompt-model* (atom nil)
            start-event-payload {:preset (:preset snapshot-before)
                                 :user-message user-message}]
           (try
            (state/record-heartbeat-start!
             runtime
             {:started-at started-at
              :interval-ms interval-ms
              :event-payload start-event-payload})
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
                  finished-at (state/now)
                  finish-event-payload {:preset (:preset prompt-model)
                                        :tool-call-count (count final-tool-calls)}]
                 (append-synthetic-tool-events! runtime registry @tool-calls final-tool-calls)
                 (state/record-heartbeat-finished!
                  runtime
                  {:finished-at finished-at
                   :next-run-at next-run-at
                   :event-payload finish-event-payload})
                 (hooks/run-hooks! runtime
                                   {:hook-point :heartbeat-finished
                                    :payload {:preset (:preset prompt-model)
                                              :tool-call-count (count final-tool-calls)
                                              :final-response final-response}})
                 (let [runtime-state-after (runtime/runtime-snapshot runtime)
                       events-appended (state/events-after-seq runtime-state-after start-event-seq)]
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
                         failure (exception-summary t)
                         failed-preset (or (:preset @prompt-model*)
                                           (:preset (runtime/runtime-snapshot runtime)))]
                        (state/record-heartbeat-failed!
                         runtime
                         {:finished-at finished-at
                          :next-run-at next-run-at
                          :last-error message
                          :event-payload {:preset failed-preset
                                          :message message
                                          :failure failure}})
                        (try
                         (hooks/run-hooks! runtime
                                           {:hook-point :heartbeat-failed
                                            :payload {:preset failed-preset
                                                      :message message
                                                      :failure failure
                                                      :error t}})
                         (catch Throwable _
                                nil))
                        (throw t))))))
