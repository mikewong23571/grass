(ns grass.control.heartbeat-test
    (:require [clojure.edn :as edn]
              [clojure.string :as str]
              [clojure.test :refer [deftest is testing]]
              [grass.control.heartbeat :as heartbeat]
              [grass.execution.tool-defs :as tool-defs]
              [grass.perception.prompt :as prompt]
              [grass.runtime :as runtime]
              [grass.runtime.persistence :as persistence]
              [grass.runtime.state :as state]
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
                                   (:final-response result)))
                            (is (string? (get-in result [:runtime-state-after :heartbeat :last-started-at])))
                            (is (string? (get-in result [:runtime-state-after :heartbeat :last-finished-at])))
                            (is (= 0 (get-in result [:runtime-state-after :heartbeat :failure-count]))))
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
                             [:event/payload :tool-call-count])))
              (is (= "2026-03-29T00:00:05Z"
                     (get-in (heartbeat/run-heartbeat!
                              host-runtime
                              {:next-run-at "2026-03-29T00:00:05Z"
                               :run-turn (fn [_] {:final-response "ok"})})
                             [:runtime-state-after :heartbeat :next-run-at])))))

(deftest heartbeat-failure-path-updates-structured-metadata
         (let [host-runtime (support/temp-runtime)
               error (try
                      (heartbeat/run-heartbeat!
                       host-runtime
                       {:run-turn (fn [_]
                                      (throw (ex-info "boom" {:kind :test/boom})))})
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))
               heartbeat-state (get-in (runtime/runtime-snapshot host-runtime) [:heartbeat])
               failed-event (last (:events (runtime/runtime-snapshot host-runtime)))]
              (is (= "boom" (.getMessage error)))
              (is (= 1 (:failure-count heartbeat-state)))
              (is (= "boom" (:last-error heartbeat-state)))
              (is (string? (:last-started-at heartbeat-state)))
              (is (string? (:last-finished-at heartbeat-state)))
              (is (= {:boundary :heartbeat/run
                      :class "clojure.lang.ExceptionInfo"
                      :message "boom"
                      :data {:kind :test/boom}}
                     (get-in failed-event [:event/payload :failure])))
              (is (= [:heartbeat-start :heartbeat-failed]
                     (->> (:events (runtime/runtime-snapshot host-runtime))
                          (take-last 2)
                          (mapv :event/type))))))

(deftest heartbeat-records-failures-that-happen-before-the-turn-runner
         (let [host-runtime (support/temp-runtime)
               error (try
                      (with-redefs [prompt/assemble-prompt-model
                                    (fn [& _]
                                        (throw (ex-info "prompt exploded" {:kind :test/prompt-failure})))]
                                   (heartbeat/run-heartbeat! host-runtime {:run-turn (fn [_] {:final-response "ok"})}))
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))
               heartbeat-state (get-in (runtime/runtime-snapshot host-runtime) [:heartbeat])]
              (is (= "prompt exploded" (.getMessage error)))
              (is (= 1 (:failure-count heartbeat-state)))
              (is (= "prompt exploded" (:last-error heartbeat-state)))
              (is (string? (:last-started-at heartbeat-state)))
              (is (string? (:last-finished-at heartbeat-state)))
              (is (= [:heartbeat-start :heartbeat-failed]
                     (->> (:events (runtime/runtime-snapshot host-runtime))
                          (take-last 2)
                          (mapv :event/type))))))

(deftest heartbeat-failed-hook-does-not-mask-the-original-heartbeat-error
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.heartbeat.fail"
                       :description "Heartbeat failed hook"
                       :entry-ns 'grass.testpkg.hook.heartbeat.fail
                       :entry-file "src/grass/testpkg/hook/heartbeat/fail.clj"
                       :entry-source "(ns grass.testpkg.hook.heartbeat.fail)\n\n(defn explode-on-failed [ctx payload]\n  (throw (AssertionError. \"hook boom\")))\n"
                       :exports [{:type :hook-handler
                                  :name "explode-on-failed"
                                  :hook-point :heartbeat-failed
                                  :var 'grass.testpkg.hook.heartbeat.fail/explode-on-failed
                                  :description "Explode on failure"}]})]
              (runtime/package-create! host-runtime {:files files})
              (runtime/package-test! host-runtime {:package "hook.heartbeat.fail"})
              (runtime/package-load! host-runtime {:package "hook.heartbeat.fail"})
              (let [error (try
                           (heartbeat/run-heartbeat!
                            host-runtime
                            {:run-turn (fn [_]
                                           (throw (ex-info "runner boom" {:kind :demo/runner-boom})))})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))
                    event-types (->> (:events (runtime/runtime-snapshot host-runtime))
                                     (take-last 3)
                                     (mapv :event/type))]
                   (is (= "runner boom" (.getMessage error)))
                   (is (= :demo/runner-boom (:kind (ex-data error))))
                   (is (= [:heartbeat-start :heartbeat-failed :hook-failed]
                          event-types)))))

(deftest heartbeat-events-appended-survive-buffer-truncation-and-legacy-restore
         (let [host-runtime (support/temp-runtime)
               workspace-dir (:workspace-dir host-runtime)
               run-heartbeat (fn [rt]
                                 (heartbeat/run-heartbeat!
                                  rt
                                  {:run-turn (fn [_] {:final-response "ok"})}))]
              (doseq [i (range 200)]
                     (state/append-event! host-runtime :seed {:i i}))
              (let [result (run-heartbeat host-runtime)]
                   (is (= [:heartbeat-start :heartbeat-finished]
                          (mapv :event/type (:events-appended result))))
                   (is (every? some? (map :event/seq (:events-appended result)))))
              (let [snapshot-path (persistence/snapshot-file workspace-dir)
                    persisted-snapshot (edn/read-string (slurp snapshot-path))
                    legacy-snapshot (-> persisted-snapshot
                                        (update :state dissoc :event-seq)
                                        (update :events (fn [events]
                                                            (mapv #(dissoc % :event/seq) events))))]
                   (spit snapshot-path (pr-str legacy-snapshot)))
              (let [restored-runtime (runtime/create-runtime {:workspace-dir workspace-dir})
                    result (run-heartbeat restored-runtime)]
                   (is (= [:heartbeat-start :heartbeat-finished]
                          (mapv :event/type (:events-appended result))))
                   (is (every? some? (map :event/seq (:events-appended result))))
                   (is (> (get-in result [:runtime-state-after :event-seq])
                          200)))))

(deftest transport-tool-names-are-stable-and-unique
         (let [host-runtime (support/temp-runtime)
               preset (get-in (runtime/runtime-snapshot host-runtime) [:preset-registry :coding])
               tool-definitions (tool-defs/visible-tool-definitions host-runtime preset)]
              (is (= (count tool-definitions)
                     (count (distinct (map :name tool-definitions)))))
              (is (= (tool-defs/tool-id->transport-name "grass.core/package-test")
                     (:name (first (filter #(= "grass.core/package-test" (:tool-id %))
                                           tool-definitions)))))))
