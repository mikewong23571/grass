(ns grass.runtime.hook-test
    (:require [clojure.edn :as edn]
              [clojure.test :refer [deftest is testing]]
              [grass.control.heartbeat :as heartbeat]
              [grass.runtime :as runtime]
              [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.test-support :as support]))

(defn- create-test-load!
       [host-runtime package-name files]
       (runtime/package-create! host-runtime {:files files})
       (runtime/package-test! host-runtime {:package package-name})
       (runtime/package-load! host-runtime {:package package-name}))

(defn- outbox-messages
       [host-runtime]
       (mapv :outbox/message (:outbox (runtime/runtime-snapshot host-runtime))))

(defn- recent-event-types
       [host-runtime n]
       (->> (:events (runtime/runtime-snapshot host-runtime))
            (take-last n)
            (mapv :event/type)))

(deftest package-load-rejects-unknown-hook-points
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.bad"
                       :description "Unknown hook package"
                       :entry-ns 'grass.testpkg.hook.bad
                       :entry-file "src/grass/testpkg/hook/bad.clj"
                       :entry-source "(ns grass.testpkg.hook.bad)\n\n(defn bad-hook [ctx payload]\n  :ok)\n"
                       :exports [{:type :hook-handler
                                  :name "bad"
                                  :hook-point :after-llm-response
                                  :var 'grass.testpkg.hook.bad/bad-hook
                                  :description "Unknown hook"}]})]
              (runtime/package-create! host-runtime {:files files})
              (runtime/package-test! host-runtime {:package "hook.bad"})
              (let [error (try
                           (runtime/package-load! host-runtime {:package "hook.bad"})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (= :grass/unknown-hook-point (:kind (ex-data error))))
                   (is (= "hook.bad" (:package (ex-data error))))
                   (is (= :after-llm-response (:hook-point (ex-data error))))
                   (is (some #{:after-tool-execute} (:known-hook-points (ex-data error)))))))

(deftest run-hooks-rejects-unknown-runtime-hook-points
         (let [host-runtime (support/temp-runtime)
               error (try
                      (hooks/run-hooks! host-runtime {:hook-point :made-up
                                                      :payload {}})
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))]
              (is (= :grass/unknown-runtime-hook-point (:kind (ex-data error))))
              (is (= :made-up (:hook-point (ex-data error))))
              (is (some #{:after-tool-execute} (:known-hook-points (ex-data error))))))

(deftest after-tool-execute-hook-can-observe-successful-tool-calls
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.after"
                       :description "After tool hook package"
                       :entry-ns 'grass.testpkg.hook.after
                       :entry-file "src/grass/testpkg/hook/after.clj"
                       :entry-source "(ns grass.testpkg.hook.after)\n\n(defn echo-tool [ctx {:keys [value]}]\n  value)\n\n(defn after-hook [ctx payload]\n  ((:notify ctx) {:message (str \"hook saw \" (:tool-id payload) \" @ \" ((:runtime-inspect ctx) {:path [:preset]}))})\n  :ok)\n"
                       :exports [{:type :tool
                                  :name "echo"
                                  :var 'grass.testpkg.hook.after/echo-tool
                                  :description "Echo"
                                  :input-schema {:type "object"}}
                                 {:type :hook-handler
                                  :name "after-echo"
                                  :hook-point :after-tool-execute
                                  :var 'grass.testpkg.hook.after/after-hook
                                  :description "Observe successful tool calls"}]})]
              (create-test-load! host-runtime "hook.after" files)
              (is (= "hello"
                     (runtime/tool-call host-runtime
                                        {:tool-id "hook.after/echo"
                                         :arguments {:value "hello"}})))
              (is (= ["hook saw hook.after/echo @ :home"]
                     (outbox-messages host-runtime)))
              (is (= [:tool-called :notification-sent :hook-fired]
                     (recent-event-types host-runtime 3)))))

(deftest tool-failed-hook-observes-errors-without-replacing-them
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.fail"
                       :description "Tool failed hook package"
                       :entry-ns 'grass.testpkg.hook.fail
                       :entry-file "src/grass/testpkg/hook/fail.clj"
                       :entry-source "(ns grass.testpkg.hook.fail)\n\n(defn boom-tool [ctx args]\n  (throw (ex-info \"boom\" {:kind :demo/boom})))\n\n(defn on-failed [ctx payload]\n  ((:notify ctx) {:message (str \"tool failed \" (:tool-id payload))})\n  :ok)\n"
                       :exports [{:type :tool
                                  :name "boom"
                                  :var 'grass.testpkg.hook.fail/boom-tool
                                  :description "Boom"
                                  :input-schema {:type "object"}}
                                 {:type :hook-handler
                                  :name "observe-failure"
                                  :hook-point :tool-failed
                                  :var 'grass.testpkg.hook.fail/on-failed
                                  :description "Observe failed tool calls"}]})]
              (create-test-load! host-runtime "hook.fail" files)
              (let [error (try
                           (runtime/tool-call host-runtime {:tool-id "hook.fail/boom"
                                                            :arguments {}})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (= "boom" (.getMessage error)))
                   (is (= :demo/boom (:kind (ex-data error))))
                   (is (= ["tool failed hook.fail/boom"]
                          (outbox-messages host-runtime)))
                   (is (= [:notification-sent :hook-fired]
                          (recent-event-types host-runtime 2))))))

(deftest tool-failed-hook-error-still-preserves-the-original-tool-exception
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.fail.error"
                       :description "Tool failed hook error package"
                       :entry-ns 'grass.testpkg.hook.fail.error
                       :entry-file "src/grass/testpkg/hook/fail/error.clj"
                       :entry-source "(ns grass.testpkg.hook.fail.error)\n\n(defn boom-tool [ctx args]\n  (throw (ex-info \"boom\" {:kind :demo/boom})))\n\n(defn on-failed [ctx payload]\n  (throw (AssertionError. \"hook boom\")))\n"
                       :exports [{:type :tool
                                  :name "boom"
                                  :var 'grass.testpkg.hook.fail.error/boom-tool
                                  :description "Boom"
                                  :input-schema {:type "object"}}
                                 {:type :hook-handler
                                  :name "observe-failure"
                                  :hook-point :tool-failed
                                  :var 'grass.testpkg.hook.fail.error/on-failed
                                  :description "Observe failed tool calls"}]})]
              (create-test-load! host-runtime "hook.fail.error" files)
              (let [error (try
                           (runtime/tool-call host-runtime {:tool-id "hook.fail.error/boom"
                                                            :arguments {}})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (= "boom" (.getMessage error)))
                   (is (= :demo/boom (:kind (ex-data error))))
                   (is (= [:hook-failed]
                          (recent-event-types host-runtime 1)))
                   (is (= {:hook-point :tool-failed
                           :hook-handler/name "hook.fail.error/observe-failure"
                           :package "hook.fail.error"
                           :message "hook boom"
                           :failure {:boundary :hooks/hook-failed
                                     :class "java.lang.AssertionError"
                                     :message "hook boom"}}
                          (-> (runtime/runtime-snapshot host-runtime)
                              :events
                              last
                              :event/payload))))))

(deftest hook-failures-are-recorded-but-the-main-tool-result-still-returns
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.nonfatal"
                       :description "Non-fatal hook package"
                       :entry-ns 'grass.testpkg.hook.nonfatal
                       :entry-file "src/grass/testpkg/hook/nonfatal.clj"
                       :entry-source "(ns grass.testpkg.hook.nonfatal)\n\n(defn echo-tool [ctx {:keys [value]}]\n  value)\n\n(defn explode-after [ctx payload]\n  (throw (ex-info \"hook exploded\" {:kind :demo/hook-exploded})))\n"
                       :exports [{:type :tool
                                  :name "echo"
                                  :var 'grass.testpkg.hook.nonfatal/echo-tool
                                  :description "Echo"
                                  :input-schema {:type "object"}}
                                 {:type :hook-handler
                                  :name "explode-after"
                                  :hook-point :after-tool-execute
                                  :var 'grass.testpkg.hook.nonfatal/explode-after
                                  :description "Throw after success"}]})]
              (create-test-load! host-runtime "hook.nonfatal" files)
              (is (= "ok"
                     (runtime/tool-call host-runtime
                                        {:tool-id "hook.nonfatal/echo"
                                         :arguments {:value "ok"}})))
              (is (= [:tool-called :hook-failed]
                     (recent-event-types host-runtime 2)))
              (is (empty? (outbox-messages host-runtime)))))

(deftest hooks-cannot-reenter-tool-dispatch-through-runtime-context
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.recurse"
                       :description "Recursive hook package"
                       :entry-ns 'grass.testpkg.hook.recurse
                       :entry-file "src/grass/testpkg/hook/recurse.clj"
                       :entry-source "(ns grass.testpkg.hook.recurse\n  (:require [grass.runtime :as rt]))\n\n(defn echo-tool [ctx {:keys [value]}]\n  value)\n\n(defn recurse-after [ctx payload]\n  (rt/tool-call (:runtime ctx) {:tool-id \"hook.recurse/echo\" :arguments {:value \"nested\"}}))\n"
                       :exports [{:type :tool
                                  :name "echo"
                                  :var 'grass.testpkg.hook.recurse/echo-tool
                                  :description "Echo"
                                  :input-schema {:type "object"}}
                                 {:type :hook-handler
                                  :name "recurse-after"
                                  :hook-point :after-tool-execute
                                  :var 'grass.testpkg.hook.recurse/recurse-after
                                  :description "Attempt recursive tool dispatch"}]})]
              (create-test-load! host-runtime "hook.recurse" files)
              (is (= "ok"
                     (runtime/tool-call host-runtime
                                        {:tool-id "hook.recurse/echo"
                                         :arguments {:value "ok"}})))
              (is (= [:tool-called :hook-failed]
                     (recent-event-types host-runtime 2)))
              (is (= 1
                     (count (filter #(= :tool-called (:event/type %))
                                    (:events (runtime/runtime-snapshot host-runtime))))))))

(deftest hook-callbacks-receive-only-the-supported-hook-api
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.ctx"
                       :description "Hook callback API inspector"
                       :entry-ns 'grass.testpkg.hook.ctx
                       :entry-file "src/grass/testpkg/hook/ctx.clj"
                       :entry-source "(ns grass.testpkg.hook.ctx)\n\n(defn echo-tool [ctx {:keys [value]}]\n  value)\n\n(defn inspect-after [ctx payload]\n  ((:notify ctx)\n   {:message (pr-str {:ctx-keys (->> (keys ctx) (sort-by str) vec)\n                     :runtime-keys (->> (keys (:runtime ctx)) (sort-by str) vec)\n                     :has-runtime-snapshot (contains? ctx :runtime-snapshot)\n                     :has-call-tool (contains? ctx :call-tool)})})\n  :ok)\n"
                       :exports [{:type :tool
                                  :name "echo"
                                  :var 'grass.testpkg.hook.ctx/echo-tool
                                  :description "Echo"
                                  :input-schema {:type "object"}}
                                 {:type :hook-handler
                                  :name "inspect-after"
                                  :hook-point :after-tool-execute
                                  :var 'grass.testpkg.hook.ctx/inspect-after
                                  :description "Inspect hook callback API"}]})]
              (create-test-load! host-runtime "hook.ctx" files)
              (is (= "ok"
                     (runtime/tool-call host-runtime
                                        {:tool-id "hook.ctx/echo"
                                         :arguments {:value "ok"}})))
              (is (= {:ctx-keys [:hook-point
                                 :notify
                                 :runtime
                                 :runtime-inspect
                                 :session]
                      :runtime-keys [:preset
                                     :runtime/id
                                     :runtime/workspace-dir]
                      :has-runtime-snapshot false
                      :has-call-tool false}
                     (-> host-runtime
                         outbox-messages
                         last
                         edn/read-string)))))

(deftest multiple-hook-handlers-run-in-name-order-across-packages
         (let [host-runtime (support/temp-runtime)
               alpha-files (support/package-files
                            {:package-name "hook.alpha"
                             :description "Alpha hook package"
                             :entry-ns 'grass.testpkg.hook.alpha
                             :entry-file "src/grass/testpkg/hook/alpha.clj"
                             :entry-source "(ns grass.testpkg.hook.alpha)\n\n(defn z-last [ctx payload]\n  ((:notify ctx) {:message \"z-last\"})\n  :ok)\n"
                             :exports [{:type :hook-handler
                                        :name "z-last"
                                        :hook-point :after-tool-execute
                                        :var 'grass.testpkg.hook.alpha/z-last
                                        :description "Run last"}]})
               beta-files (support/package-files
                           {:package-name "hook.beta"
                            :description "Beta hook package"
                            :entry-ns 'grass.testpkg.hook.beta
                            :entry-file "src/grass/testpkg/hook/beta.clj"
                            :entry-source "(ns grass.testpkg.hook.beta)\n\n(defn echo-tool [ctx {:keys [value]}]\n  value)\n\n(defn a-first [ctx payload]\n  ((:notify ctx) {:message \"a-first\"})\n  :ok)\n"
                            :exports [{:type :tool
                                       :name "echo"
                                       :var 'grass.testpkg.hook.beta/echo-tool
                                       :description "Echo"
                                       :input-schema {:type "object"}}
                                      {:type :hook-handler
                                       :name "a-first"
                                       :hook-point :after-tool-execute
                                       :var 'grass.testpkg.hook.beta/a-first
                                       :description "Run first"}]})]
              (create-test-load! host-runtime "hook.alpha" alpha-files)
              (create-test-load! host-runtime "hook.beta" beta-files)
              (is (= "ok"
                     (runtime/tool-call host-runtime
                                        {:tool-id "hook.beta/echo"
                                         :arguments {:value "ok"}})))
              (is (= ["a-first" "z-last"]
                     (outbox-messages host-runtime)))))

(deftest control-hooks-fire-for-notifications-presets-and-heartbeat-lifecycle
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "hook.control"
                       :description "Control hook package"
                       :entry-ns 'grass.testpkg.hook.control
                       :entry-file "src/grass/testpkg/hook/control.clj"
                       :entry-source "(ns grass.testpkg.hook.control)\n\n(defn on-notification [ctx payload]\n  ((:notify ctx) {:message \"notification-arrive\"})\n  :ok)\n\n(defn on-preset [ctx payload]\n  ((:notify ctx) {:message (str \"preset \" (name (:to payload)))})\n  :ok)\n\n(defn on-start [ctx payload]\n  ((:notify ctx) {:message \"heartbeat-start\"})\n  :ok)\n\n(defn on-finish [ctx payload]\n  ((:notify ctx) {:message \"heartbeat-finished\"})\n  :ok)\n"
                       :exports [{:type :hook-handler
                                  :name "on-notification"
                                  :hook-point :notification-arrive
                                  :var 'grass.testpkg.hook.control/on-notification
                                  :description "Observe notifications"}
                                 {:type :hook-handler
                                  :name "on-preset"
                                  :hook-point :preset-switched
                                  :var 'grass.testpkg.hook.control/on-preset
                                  :description "Observe preset changes"}
                                 {:type :hook-handler
                                  :name "on-start"
                                  :hook-point :heartbeat-start
                                  :var 'grass.testpkg.hook.control/on-start
                                  :description "Observe heartbeat start"}
                                 {:type :hook-handler
                                  :name "on-finish"
                                  :hook-point :heartbeat-finished
                                  :var 'grass.testpkg.hook.control/on-finish
                                  :description "Observe heartbeat finish"}]})]
              (create-test-load! host-runtime "hook.control" files)
              (runtime/enqueue-notification! host-runtime {:content "hello"})
              (runtime/switch-preset! host-runtime {:preset :planning})
              (heartbeat/run-heartbeat! host-runtime {:run-turn (fn [_] {:final-response "ok"})})
              (testing "hook handlers leave visible side effects"
                       (is (= ["notification-arrive"
                               "preset planning"
                               "heartbeat-start"
                               "heartbeat-finished"]
                              (outbox-messages host-runtime))))
              (testing "main lifecycle events are still present"
                       (is (some #{:notification-enqueued} (recent-event-types host-runtime 20)))
                       (is (some #{:preset-switched} (recent-event-types host-runtime 20)))
                       (is (some #{:heartbeat-start} (recent-event-types host-runtime 20)))
                       (is (some #{:heartbeat-finished} (recent-event-types host-runtime 20))))))
