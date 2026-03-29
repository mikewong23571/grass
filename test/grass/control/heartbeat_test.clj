(ns grass.control.heartbeat-test
    (:require [clojure.string :as str]
              [clojure.test :refer [deftest is testing]]
              [grass.control.heartbeat :as heartbeat]
              [grass.execution.tool-defs :as tool-defs]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(deftest manual-heartbeat-uses-assembled-prompt-and-preset-scoped-tools
         (let [host-runtime (support/temp-runtime)]
              (runtime/enqueue-notification! host-runtime {:content "Inspect the runtime and choose the next action."})
              (runtime/switch-preset! host-runtime {:preset :coding})
              (let [result (heartbeat/run-heartbeat!
                            host-runtime
                            {:user-message "Inspect the runtime and choose the next action."
                             :run-turn
                             (fn [{:keys [developer-instructions dynamic-tools on-server-request user-message prompt-model]}]
                                 (is (str/includes? developer-instructions "[notifications]"))
                                 (is (str/includes? developer-instructions "Inspect the runtime and choose the next action."))
                                 (is (= "Inspect the runtime and choose the next action." user-message))
                                 (is (contains? (set (map :name dynamic-tools))
                                                (tool-defs/tool-id->transport-name "grass.core/package-test")))
                                 (let [runtime-inspect-name (->> (:visible-tools prompt-model)
                                                                 (filter #(= "grass.core/runtime-inspect" (:tool-id %)))
                                                                 first
                                                                 :name)
                                       switch-preset-name (->> (:visible-tools prompt-model)
                                                               (filter #(= "grass.core/switch-preset" (:tool-id %)))
                                                               first
                                                               :name)]
                                      (on-server-request
                                       {:id "rpc-1"
                                        :method "item/tool/call"
                                        :params {:call-id "call-1"
                                                 :tool runtime-inspect-name
                                                 :arguments {:path [:preset]}}})
                                      (on-server-request
                                       {:id "rpc-2"
                                        :method "item/tool/call"
                                        :params {:call-id "call-2"
                                                 :tool switch-preset-name
                                                 :arguments {:preset "planning"}}})
                                      {:final-response "Reviewed runtime and switched to planning."}))})]
                   (testing "heartbeat returns the prompt model and tool trace"
                            (is (= :coding (:preset result)))
                            (is (= ["grass.core/runtime-inspect" "grass.core/switch-preset"]
                                   (mapv :tool-id (:tool-calls result))))
                            (is (= "Reviewed runtime and switched to planning."
                                   (:final-response result))))
                   (testing "tool calls and heartbeat lifecycle are recorded as events"
                            (is (= [:heartbeat-start :tool-called :preset-switched :tool-called :heartbeat-finished]
                                   (mapv :event/type (:events-appended result)))))
                   (testing "switch-preset affects the next heartbeat, not the current tool list"
                            (is (= :planning (:preset (:runtime-state-after result))))
                            (is (= :coding (-> result :prompt-model :preset)))))))

(deftest fake-run-turn-tool-calls-are-recorded-as-events
         (let [host-runtime (support/temp-runtime)
               result (heartbeat/run-heartbeat!
                       host-runtime
                       {:run-turn (fn [_]
                                      {:tool-calls [{:tool-id "grass.core/runtime-inspect"
                                                     :arguments {:path [:preset]}}]
                                       :final-response "ok"})})]
              (is (= ["grass.core/runtime-inspect"]
                     (mapv :tool-id (:tool-calls result))))
              (is (= [:heartbeat-start :tool-called :heartbeat-finished]
                     (mapv :event/type (:events-appended result))))
              (is (= 1
                     (get-in (last (:events-appended result))
                             [:event/payload :tool-call-count])))))

(deftest transport-tool-names-are-stable-and-unique
         (let [host-runtime (support/temp-runtime)
               preset (get-in (runtime/runtime-snapshot host-runtime) [:preset-registry :coding])
               tool-definitions (tool-defs/visible-tool-definitions host-runtime preset)]
              (is (= (count tool-definitions)
                     (count (distinct (map :name tool-definitions)))))
              (is (= (tool-defs/tool-id->transport-name "grass.core/package-test")
                     (:name (first (filter #(= "grass.core/package-test" (:tool-id %))
                                           tool-definitions)))))))
