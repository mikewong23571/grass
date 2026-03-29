(ns grass.execution.codex
    (:require [clojure.string :as str]
              [codex.app-server :as codex]
              [codex.app-server.runtime.message.server-requests :as server-requests]))

(def default-client-info
     {:name "grass"
      :title "Grass"
      :version "0.1.0"})

(defn- split-user-agent
       [user-agent]
       (let [raw (str/trim (or user-agent ""))]
            (cond
             (str/blank? raw) [nil nil]
             (str/includes? raw "/") (let [[name version] (str/split raw #"/" 2)]
                                          [(not-empty name) (not-empty version)])
             :else (let [[name version] (str/split raw #"\s+" 2)]
                        [(not-empty name) (not-empty version)]))))

(defn- normalize-initialize-response
       [response requested-client-info]
       (let [user-agent (or (:user-agent response)
                            (str (:name requested-client-info) "/" (:version requested-client-info)))
             [parsed-name parsed-version] (split-user-agent user-agent)
             server-info (:server-info response)]
            (assoc response
                   :user-agent user-agent
                   :server-info {:name (or (:name server-info) parsed-name (:name requested-client-info))
                                 :version (or (:version server-info)
                                              parsed-version
                                              (:version requested-client-info))}
                   :capabilities (or (:capabilities response) {}))))

(defonce ^:private sdk-compat-installed?
         (delay
          (let [original @#'server-requests/validate-params]
               (alter-var-root
                #'server-requests/validate-params
                (fn [_]
                    (fn [method params]
                        (let [result (original method params)]
                             (if (and (= method "item/tool/call")
                                      (not (:ok? result))
                                      (map? params)
                                      (string? (:call-id params))
                                      (string? (:tool params))
                                      (contains? params :arguments))
                                 {:ok? true :params params}
                                 result))))))
          true))

(defn install-sdk-compat!
      []
      (force sdk-compat-installed?))

(defn initialize-client
      "Compatibility wrapper around the current codex-sdk initialize flow.
   The checked-in SDK lags the installed app-server on a few response fields,
   so we normalize the minimal metadata we need and still use the SDK transport."
      ([client]
       (initialize-client client {}))
      ([client params]
       (install-sdk-compat!)
       (let [requested-client-info (merge default-client-info (:client-info params))
             payload (merge {:client-info requested-client-info
                             :capabilities {:experimental-api true}}
                            params)
             metadata (normalize-initialize-response
                       (codex/request! client "initialize" payload)
                       requested-client-info)]
            (codex/notify! client "initialized")
            (assoc client
                   :metadata metadata
                   :server-info (:server-info metadata)
                   :capabilities (:capabilities metadata)
                   :user-agent (:user-agent metadata)))))
