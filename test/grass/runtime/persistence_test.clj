(ns grass.runtime.persistence-test
    (:require [clojure.edn :as edn]
              [clojure.test :refer [deftest is testing]]
              [grass.control.heartbeat :as heartbeat]
              [grass.runtime :as runtime]
              [grass.runtime.persistence :as persistence]
              [grass.runtime.test-support :as support]))

(deftest create-runtime-restores-durable-state-from-an-existing-workspace
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               runtime-a (runtime/create-runtime {:workspace-dir workspace-dir})
               runtime-id (:runtime/id (runtime/runtime-snapshot runtime-a))
               _ (runtime/enqueue-notification! runtime-a {:content "persist me"})
               _ (runtime/switch-preset! runtime-a {:preset :planning})
               _ (runtime/package-create! runtime-a {:files (support/adder-package-files)})
               _ (runtime/package-test! runtime-a {:package "math.adder"})
               _ (runtime/package-load! runtime-a {:package "math.adder"})
               _ (runtime/notify! runtime-a {:message "operator note"})
               _ (dotimes [n 205]
                          (runtime/enqueue-notification! runtime-a {:content (str "noise-" n) :status :read}))
               _ (heartbeat/run-heartbeat!
                  runtime-a
                  {:run-turn (fn [_] {:final-response "restored"})
                   :next-run-at "2026-03-29T00:00:05Z"})
               runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})
               snapshot-b (runtime/runtime-snapshot runtime-b)]
              (testing "core control state is restored"
                       (is (= runtime-id (:runtime/id snapshot-b)))
                       (is (= :planning (:preset snapshot-b)))
                       (is (= 1 (count (runtime/unread-notifications runtime-b))))
                       (is (= "persist me"
                              (-> (runtime/unread-notifications runtime-b) first :notification/content)))
                       (is (= 1 (count (:outbox snapshot-b))))
                       (is (<= (count (:events snapshot-b)) 200)))
              (testing "heartbeat metadata survives restore and running becomes normalized"
                       (is (= :idle (get-in snapshot-b [:heartbeat :status])))
                       (is (string? (get-in snapshot-b [:heartbeat :last-started-at])))
                       (is (string? (get-in snapshot-b [:heartbeat :last-finished-at])))
                       (is (= "2026-03-29T00:00:05Z"
                              (get-in snapshot-b [:heartbeat :next-run-at]))))
              (testing "package metadata, file index, and loaded exports are restored"
                       (is (= :loaded (get-in snapshot-b [:packages "math.adder" :package/status])))
                       (is (= ["package.edn" "src/grass/testpkg/adder.clj" "test/grass/testpkg/adder_test.clj"]
                              (:files (runtime/package-read runtime-b {:package "math.adder"}))))
                       (is (contains? (:tool-registry snapshot-b) "math.adder/adder"))
                       (is (= 7
                              (runtime/tool-call runtime-b
                                                 {:tool-id "math.adder/adder"
                                                  :arguments {:a 3 :b 4}}))))))

(deftest notify-persists-outbox-before-calling-a-failing-sink
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-notify-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               runtime-a (runtime/create-runtime {:workspace-dir workspace-dir
                                                  :notification-sink (fn [_]
                                                                         (throw (ex-info "sink failed" {:kind :test/sink-failed})))})
               error (try
                      (runtime/notify! runtime-a {:message "persist this outbox entry"})
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))
               runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})]
              (is (= "sink failed" (.getMessage error)))
              (is (= 1 (count (:outbox (runtime/runtime-snapshot runtime-b)))))
              (is (= "persist this outbox entry"
                     (get-in (runtime/runtime-snapshot runtime-b) [:outbox 0 :outbox/message])))))

(deftest restore-reloads-loaded-user-packages-after-their-loaded-dependencies
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-order-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               base-files (support/package-files
                           {:package-name "pkg.base"
                            :description "Base package"
                            :entry-ns 'grass.testpkg.dep.base
                            :entry-file "src/grass/testpkg/dep/base.clj"
                            :entry-source "(ns grass.testpkg.dep.base)\n\n(defn base-tool [ctx {:keys [value]}]\n  (str \"base:\" value))\n"
                            :exports [{:type :tool
                                       :name "base"
                                       :var 'grass.testpkg.dep.base/base-tool
                                       :description "Base tool"
                                       :input-schema {:type "object"}}]})
               consumer-files (support/package-files
                               {:package-name "pkg.consumer"
                                :description "Consumer package"
                                :entry-ns 'grass.testpkg.dep.consumer
                                :entry-file "src/grass/testpkg/dep/consumer.clj"
                                :entry-source "(ns grass.testpkg.dep.consumer\n  (:require [grass.testpkg.dep.base :as base]))\n\n(defn consumer-tool [ctx {:keys [value]}]\n  (base/base-tool ctx {:value value}))\n"
                                :dependencies ["pkg.base"]
                                :exports [{:type :tool
                                           :name "consumer"
                                           :var 'grass.testpkg.dep.consumer/consumer-tool
                                           :description "Consumer tool"
                                           :input-schema {:type "object"}}]})
               runtime-a (runtime/create-runtime {:workspace-dir workspace-dir})]
              (runtime/package-create! runtime-a {:files base-files})
              (runtime/package-test! runtime-a {:package "pkg.base"})
              (runtime/package-load! runtime-a {:package "pkg.base"})
              (Thread/sleep 5)
              (runtime/package-create! runtime-a {:files consumer-files})
              (runtime/package-test! runtime-a {:package "pkg.consumer"})
              (runtime/package-load! runtime-a {:package "pkg.consumer"})
              (Thread/sleep 5)
              (runtime/package-test! runtime-a {:package "pkg.base"})
              (runtime/package-load! runtime-a {:package "pkg.base"})
              (let [state-path (persistence/state-file workspace-dir)
                    persisted-state (edn/read-string (slurp state-path))
                    reordered-state (assoc persisted-state
                                           :packages (array-map
                                                      "pkg.consumer" (get-in persisted-state [:packages "pkg.consumer"])
                                                      "pkg.base" (get-in persisted-state [:packages "pkg.base"])))]
                   (spit state-path (pr-str reordered-state)))
              (let [runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})]
                   (is (= "base:data"
                          (runtime/tool-call runtime-b
                                             {:tool-id "pkg.consumer/consumer"
                                              :arguments {:value "data"}}))))))
