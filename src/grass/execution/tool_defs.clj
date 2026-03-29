(ns grass.execution.tool-defs
    (:require [clojure.string :as str]
              [grass.execution.tools :as tools]
              [grass.runtime :as runtime]))

(defn tool-id->transport-name
      [tool-id]
      (str "tool_"
           (apply str (map #(format "%02x" (int %)) tool-id))))

(defn- require-core-tool-id!
       [preset tool-id]
       (when-not (str/starts-with? tool-id "grass.core/")
                 (throw (ex-info (str "Heartbeat presets only expose grass.core tools: " tool-id)
                                 {:kind :grass/invalid-heartbeat-tool
                                  :preset (:id preset)
                                  :tool-id tool-id}))))

(defn visible-tool-definitions
      [runtime preset]
      (let [snapshot (runtime/runtime-snapshot runtime)]
           (mapv (fn [tool-id]
                     (require-core-tool-id! preset tool-id)
                     (let [tool-entry (or (get-in snapshot [:tool-registry tool-id])
                                          (throw (ex-info (str "Unknown tool in preset: " tool-id)
                                                          {:kind :grass/unknown-tool
                                                           :preset (:id preset)
                                                           :tool-id tool-id})))]
                          {:name (tool-id->transport-name (:tool/id tool-entry))
                           :tool-id (:tool/id tool-entry)
                           :description (:tool/description tool-entry)
                           :input-schema (:tool/input-schema tool-entry)
                           :handler #(runtime/tool-call runtime {:tool-id tool-id
                                                                 :arguments %})}))
                 (:tools preset))))

(defn visible-tool-registry
      [runtime preset]
      (tools/register-tools (visible-tool-definitions runtime preset)))

(defn on-server-request
      [registry tool-calls request]
      (if (= "item/tool/call" (:method request))
          (let [normalized (tools/normalize-dynamic-tool-request request)
                tool-definition (get-in registry [:tools-by-name (:name normalized)])
                response (tools/dispatch-tool-call registry normalized)]
               (swap! tool-calls conj (assoc normalized
                                             :tool-id (:tool-id tool-definition)
                                             :response response))
               response)
          {}))
