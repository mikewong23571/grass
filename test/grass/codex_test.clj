(ns grass.codex-test
    (:require [clojure.test :refer [deftest is]]
              [codex.app-server]
              [codex.app-server.runtime.message.server-requests :as server-requests]
              [grass.execution.codex :as sut]))

(deftest install-sdk-compat-accepts-current-dynamic-tool-request-shape
         (sut/install-sdk-compat!)
         (is (:ok? (server-requests/validate-params
                    "item/tool/call"
                    {:call-id "call-1"
                     :tool "hello-world"
                     :arguments {:name "Ada"}}))))

(deftest initialize-client-backfills-missing-metadata
         (let [notifications (atom [])]
              (with-redefs [codex.app-server/request! (fn [_ method params]
                                                          (is (= "initialize" method))
                                                          (is (= "grass-test" (get-in params [:client-info :name])))
                                                          {:user-agent "grass-test/0.117.0"})
                            codex.app-server/notify! (fn [_ method]
                                                         (swap! notifications conj method))]
                           (let [client (sut/initialize-client
                                         {:type :codex/client}
                                         {:client-info {:name "grass-test"
                                                        :version "0.2.0"}})]
                                (is (= ["initialized"] @notifications))
                                (is (= {:name "grass-test"
                                        :version "0.117.0"}
                                       (:server-info client)))
                                (is (= {} (:capabilities client)))
                                (is (= "grass-test/0.117.0" (:user-agent client)))))))
