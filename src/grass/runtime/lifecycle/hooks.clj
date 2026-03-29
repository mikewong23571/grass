(ns grass.runtime.lifecycle.hooks
    (:require [grass.runtime.state :as state]))

(defn default-hook-points
      []
      {:notification-arrive {:hook-point/id :notification-arrive
                             :hook-point/description "Runs after a new notification is enqueued."}
       :preset-switched {:hook-point/id :preset-switched
                         :hook-point/description "Runs after the runtime preset changes."}
       :heartbeat-start {:hook-point/id :heartbeat-start
                         :hook-point/description "Runs after heartbeat start is recorded."}
       :heartbeat-finished {:hook-point/id :heartbeat-finished
                            :hook-point/description "Runs after a heartbeat completes successfully."}
       :heartbeat-failed {:hook-point/id :heartbeat-failed
                          :hook-point/description "Runs after a heartbeat fails."}
       :before-tool-execute {:hook-point/id :before-tool-execute
                             :hook-point/description "Runs before a tool handler executes."}
       :after-tool-execute {:hook-point/id :after-tool-execute
                            :hook-point/description "Runs after a tool handler succeeds."}
       :tool-failed {:hook-point/id :tool-failed
                     :hook-point/description "Runs after a tool handler throws."}})

(defn known-hook-points
      [snapshot]
      (->> (:hook-point-registry snapshot)
           keys
           sort
           vec))

(defn hook-point-known?
      [snapshot hook-point]
      (contains? (:hook-point-registry snapshot) hook-point))

(defn validate-hook-point!
      [snapshot package-name hook-point]
      (when-not (hook-point-known? snapshot hook-point)
                (throw (ex-info (str "Unknown hook point: " hook-point)
                                {:kind :grass/unknown-hook-point
                                 :package package-name
                                 :hook-point hook-point
                                 :known-hook-points (known-hook-points snapshot)}))))

(defn- validate-runtime-hook-point!
       [snapshot hook-point]
       (when-not (hook-point-known? snapshot hook-point)
                 (throw (ex-info (str "Unknown runtime hook point: " hook-point)
                                 {:kind :grass/unknown-runtime-hook-point
                                  :hook-point hook-point
                                  :known-hook-points (known-hook-points snapshot)}))))

(defn hook-handlers-for
      [snapshot hook-point]
      (->> (get (:hook-handler-registry snapshot) hook-point [])
           (sort-by (juxt :hook-handler/export-name :hook-handler/name))
           vec))

(defn- runtime-view
       [runtime]
       (let [snapshot (state/runtime-snapshot runtime)]
            {:runtime/id (:runtime/id snapshot)
             :runtime/workspace-dir (:runtime/workspace-dir snapshot)
             :preset (:preset snapshot)}))

(defn hook-context
      [runtime session hook-point]
      {:runtime (runtime-view runtime)
       :session session
       :hook-point hook-point
       :runtime-inspect #((requiring-resolve 'grass.runtime/runtime-inspect) runtime (or % {}))
       :runtime-snapshot #(state/runtime-snapshot runtime)
       :notify #((requiring-resolve 'grass.runtime/notify!) runtime %)})

(defn- fired-event-payload
       [hook-point handler payload]
       {:hook-point hook-point
        :hook-handler/name (:hook-handler/name handler)
        :package (:package/name handler)
        :summary {:payload-keys (->> (keys payload)
                                     (mapv identity)
                                     (sort-by str)
                                     vec)}})

(defn- failed-event-payload
       [hook-point handler throwable]
       {:hook-point hook-point
        :hook-handler/name (:hook-handler/name handler)
        :package (:package/name handler)
        :message (or (.getMessage throwable)
                     (str (class throwable)))})

(defn record-hook-failure!
      [runtime hook-point handler throwable]
      (state/append-event! runtime
                           :hook-failed
                           (failed-event-payload hook-point handler throwable)))

(defn run-hooks!
      [runtime {:keys [hook-point session payload]}]
      (let [snapshot (state/runtime-snapshot runtime)
            _ (validate-runtime-hook-point! snapshot hook-point)
            handlers (hook-handlers-for snapshot hook-point)
            context (hook-context runtime session hook-point)]
           (reduce (fn [acc handler]
                       (try
                        ((var-get (requiring-resolve (:hook-handler/var handler))) context payload)
                        (state/append-event! runtime
                                             :hook-fired
                                             (fired-event-payload hook-point handler payload))
                        (update acc :invoked conj (:hook-handler/name handler))
                        (catch Throwable t
                               (record-hook-failure! runtime hook-point handler t)
                               (if (instance? Exception t)
                                   (update acc
                                           :failures
                                           conj
                                           {:hook-handler/name (:hook-handler/name handler)
                                            :message (or (.getMessage t)
                                                         (str (class t)))})
                                   (throw t)))))
                   {:hook-point hook-point
                    :invoked []
                    :failures []}
                   handlers)))
