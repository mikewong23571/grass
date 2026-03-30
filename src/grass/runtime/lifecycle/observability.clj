(ns grass.runtime.lifecycle.observability
    (:require [clojure.edn :as edn]))

(defn- serializable-ex-data
       [throwable]
       (when-let [data (ex-data throwable)]
                 (try
                  (edn/read-string (pr-str data))
                  (catch Throwable _
                         {:unprintable-ex-data (str data)}))))

(defn throwable-summary
      [throwable boundary]
      (cond-> {:boundary boundary
               :class (.getName (class throwable))
               :message (or (.getMessage throwable)
                            (str (class throwable)))}
              (some? (ex-data throwable))
              (assoc :data (serializable-ex-data throwable))))

(defn merge-throwable-summary
      [payload throwable boundary]
      (merge payload (throwable-summary throwable boundary)))
