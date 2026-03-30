(ns grass.runtime.persistence-test
    (:require [clojure.edn :as edn]
              [clojure.test :refer [deftest is testing]]
              [grass.control.heartbeat :as heartbeat]
              [grass.runtime :as runtime]
              [grass.runtime.persistence :as persistence]
              [grass.runtime.test-support :as support]))

(defn- write-legacy-layout!
       [workspace-dir snapshot-data]
       (spit (persistence/state-file workspace-dir)
             (pr-str (:state snapshot-data)))
       (spit (persistence/notifications-file workspace-dir)
             (pr-str (:notifications snapshot-data)))
       (spit (persistence/events-file workspace-dir)
             (pr-str (:events snapshot-data))))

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
               snapshot-file (persistence/snapshot-file workspace-dir)
               runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})
               snapshot-b (runtime/runtime-snapshot runtime-b)]
              (testing "core control state is restored"
                       (is (.exists snapshot-file))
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

(deftest create-runtime-rejects-unknown-tags-in-persisted-runtime-files
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-bad-edn-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               _ (runtime/create-runtime {:workspace-dir workspace-dir})
               snapshot-path (persistence/snapshot-file workspace-dir)
               _ (spit snapshot-path "#boom {:x 1}")
               error (try
                      (runtime/create-runtime {:workspace-dir workspace-dir})
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))]
              (is (= :grass/invalid-persisted-edn-tag (:kind (ex-data error))))
              (is (= 'boom (:tag (ex-data error))))
              (is (= (.getAbsolutePath snapshot-path)
                     (:file-path (ex-data error))))))

(deftest create-runtime-rejects-malformed-restored-runtime-state
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-bad-state-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               _ (runtime/create-runtime {:workspace-dir workspace-dir})
               snapshot-path (persistence/snapshot-file workspace-dir)
               persisted-snapshot (edn/read-string (slurp snapshot-path))
               invalid-snapshot (assoc-in persisted-snapshot [:state :heartbeat] "not-a-map")
               _ (spit snapshot-path (pr-str invalid-snapshot))
               error (try
                      (runtime/create-runtime {:workspace-dir workspace-dir})
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))]
              (is (= :grass/invalid-runtime-state (:kind (ex-data error))))
              (is (= [:heartbeat] (:path (ex-data error))))))

(deftest create-runtime-restores-legacy-snapshots-that-omit-heartbeat
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-missing-heartbeat-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               _ (runtime/create-runtime {:workspace-dir workspace-dir})
               snapshot-path (persistence/snapshot-file workspace-dir)
               persisted-snapshot (edn/read-string (slurp snapshot-path))
               legacy-snapshot (update persisted-snapshot :state dissoc :heartbeat)
               _ (spit snapshot-path (pr-str legacy-snapshot))
               runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})
               snapshot-b (runtime/runtime-snapshot runtime-b)]
              (is (= :idle (get-in snapshot-b [:heartbeat :status])))
              (is (= 0 (get-in snapshot-b [:heartbeat :failure-count])))
              (is (= nil (get-in snapshot-b [:heartbeat :next-run-at])))))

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
              (let [snapshot-path (persistence/snapshot-file workspace-dir)
                    persisted-snapshot (edn/read-string (slurp snapshot-path))
                    reordered-snapshot (assoc-in persisted-snapshot
                                                 [:state :packages]
                                                 (array-map
                                                  "pkg.consumer" (get-in persisted-snapshot [:state :packages "pkg.consumer"])
                                                  "pkg.base" (get-in persisted-snapshot [:state :packages "pkg.base"])))]
                   (spit snapshot-path (pr-str reordered-snapshot)))
              (let [runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})]
                   (is (= "base:data"
                          (runtime/tool-call runtime-b
                                             {:tool-id "pkg.consumer/consumer"
                                              :arguments {:value "data"}}))))))

(deftest create-runtime-restores-from-legacy-three-file-layout
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-legacy-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               runtime-a (runtime/create-runtime {:workspace-dir workspace-dir})
               _ (runtime/enqueue-notification! runtime-a {:content "legacy"})
               _ (runtime/package-create! runtime-a {:files (support/adder-package-files)})
               _ (runtime/package-test! runtime-a {:package "math.adder"})
               _ (runtime/package-load! runtime-a {:package "math.adder"})
               snapshot-data (edn/read-string (slurp (persistence/snapshot-file workspace-dir)))
               _ (write-legacy-layout! workspace-dir snapshot-data)
               _ (.delete (persistence/snapshot-file workspace-dir))
               runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})]
              (is (= "legacy"
                     (-> (runtime/unread-notifications runtime-b) first :notification/content)))
              (is (= 7
                     (runtime/tool-call runtime-b
                                        {:tool-id "math.adder/adder"
                                         :arguments {:a 3 :b 4}})))))

(deftest restore-degrades-broken-packages-and-keeps-good-packages-usable
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-hook-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               good-files (support/adder-package-files)
               hook-files (support/package-files
                           {:package-name "restore.hook"
                            :description "Restore hook package"
                            :entry-ns 'grass.testpkg.restore.hook
                            :entry-file "src/grass/testpkg/restore/hook.clj"
                            :entry-source "(ns grass.testpkg.restore.hook)\n\n(defn ok-hook [ctx payload]\n  :ok)\n"
                            :exports [{:type :hook-handler
                                       :name "ok"
                                       :hook-point :heartbeat-start
                                       :var 'grass.testpkg.restore.hook/ok-hook
                                       :description "Observe heartbeat start"}]})
               runtime-a (runtime/create-runtime {:workspace-dir workspace-dir})]
              (runtime/package-create! runtime-a {:files good-files})
              (runtime/package-test! runtime-a {:package "math.adder"})
              (runtime/package-load! runtime-a {:package "math.adder"})
              (runtime/package-create! runtime-a {:files hook-files})
              (runtime/package-test! runtime-a {:package "restore.hook"})
              (runtime/package-load! runtime-a {:package "restore.hook"})
              (let [package-edn (java.io.File. workspace-dir "packages/restore.hook/0.1.0/package.edn")
                    manifest-data (edn/read-string (slurp package-edn))
                    invalid-manifest (-> manifest-data
                                         (assoc-in [:exports 0 :hook-point] :after-llm-response))]
                   (spit package-edn (pr-str invalid-manifest)))
              (let [runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})
                    snapshot-b (runtime/runtime-snapshot runtime-b)
                    broken-package (runtime/package-read runtime-b {:package "restore.hook"})
                    inspect-summary (runtime/runtime-inspect runtime-b {})]
                   (is (= 7
                          (runtime/tool-call runtime-b
                                             {:tool-id "math.adder/adder"
                                              :arguments {:a 3 :b 4}})))
                   (is (= :restore-failed (:status broken-package)))
                   (is (= :reload (get-in broken-package [:restore-failure :phase])))
                   (is (= :grass/unknown-hook-point
                          (get-in broken-package [:restore-failure :kind])))
                   (is (= :after-llm-response
                          (get-in broken-package [:restore-failure :hook-point])))
                   (is (= :restore/package
                          (get-in broken-package [:restore-failure :boundary])))
                   (is (= "clojure.lang.ExceptionInfo"
                          (get-in broken-package [:restore-failure :class])))
                   (is (= {:package "restore.hook"
                           :status :restore-failed
                           :version "0.1.0"
                           :restore-failure {:message "Unknown hook point: :after-llm-response"
                                             :boundary :restore/package
                                             :class "clojure.lang.ExceptionInfo"
                                             :data {:kind :grass/unknown-hook-point
                                                    :package "restore.hook"
                                                    :hook-point :after-llm-response
                                                    :known-hook-points [:after-tool-execute
                                                                        :before-tool-execute
                                                                        :heartbeat-failed
                                                                        :heartbeat-finished
                                                                        :heartbeat-start
                                                                        :notification-arrive
                                                                        :preset-switched
                                                                        :tool-failed]}
                                             :phase :reload
                                             :kind :grass/unknown-hook-point
                                             :package "restore.hook"
                                             :hook-point :after-llm-response
                                             :known-hook-points [:after-tool-execute
                                                                 :before-tool-execute
                                                                 :heartbeat-failed
                                                                 :heartbeat-finished
                                                                 :heartbeat-start
                                                                 :notification-arrive
                                                                 :preset-switched
                                                                 :tool-failed]}}
                          (some #(when (= "restore.hook" (:package %)) %)
                                (:packages inspect-summary))))
                   (is (not (contains? (:hook-handler-registry snapshot-b) :after-llm-response)))
                   (is (= :package-restore-failed
                          (:event/type (last (:events snapshot-b)))))
                   (is (= :restore/package
                          (get-in (last (:events snapshot-b))
                                  [:event/payload :failure :boundary]))))))

(deftest restore-blocks-dependents-of-failed-packages
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-persistence-blocked-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               base-files (support/package-files
                           {:package-name "pkg.base"
                            :description "Base package"
                            :entry-ns 'grass.testpkg.restore.base
                            :entry-file "src/grass/testpkg/restore/base.clj"
                            :entry-source "(ns grass.testpkg.restore.base)\n\n(defn base-tool [ctx {:keys [value]}]\n  (str \"base:\" value))\n"
                            :exports [{:type :tool
                                       :name "base"
                                       :var 'grass.testpkg.restore.base/base-tool
                                       :description "Base tool"
                                       :input-schema {:type "object"}}]})
               consumer-files (support/package-files
                               {:package-name "pkg.consumer"
                                :description "Consumer package"
                                :entry-ns 'grass.testpkg.restore.consumer
                                :entry-file "src/grass/testpkg/restore/consumer.clj"
                                :entry-source "(ns grass.testpkg.restore.consumer\n  (:require [grass.testpkg.restore.base :as base]))\n\n(defn consumer-tool [ctx {:keys [value]}]\n  (base/base-tool ctx {:value value}))\n"
                                :dependencies ["pkg.base"]
                                :exports [{:type :tool
                                           :name "consumer"
                                           :var 'grass.testpkg.restore.consumer/consumer-tool
                                           :description "Consumer tool"
                                           :input-schema {:type "object"}}]})
               runtime-a (runtime/create-runtime {:workspace-dir workspace-dir})]
              (runtime/package-create! runtime-a {:files base-files})
              (runtime/package-test! runtime-a {:package "pkg.base"})
              (runtime/package-load! runtime-a {:package "pkg.base"})
              (runtime/package-create! runtime-a {:files consumer-files})
              (runtime/package-test! runtime-a {:package "pkg.consumer"})
              (runtime/package-load! runtime-a {:package "pkg.consumer"})
              (let [package-edn (java.io.File. workspace-dir "packages/pkg.base/0.1.0/package.edn")
                    manifest-data (edn/read-string (slurp package-edn))
                    broken-manifest (assoc-in manifest-data
                                              [:exports 0 :var]
                                              'grass.testpkg.restore.base/missing-tool)]
                   (spit package-edn (pr-str broken-manifest)))
              (let [runtime-b (runtime/create-runtime {:workspace-dir workspace-dir})
                    base-package (runtime/package-read runtime-b {:package "pkg.base"})
                    consumer-package (runtime/package-read runtime-b {:package "pkg.consumer"})
                    snapshot-b (runtime/runtime-snapshot runtime-b)]
                   (is (= :restore-failed (:status base-package)))
                   (is (= :reload (get-in base-package [:restore-failure :phase])))
                   (is (= :restore-blocked (:status consumer-package)))
                   (is (= "pkg.base" (get-in consumer-package [:restore-failure :dependency])))
                   (is (= :dependency-check (get-in consumer-package [:restore-failure :phase])))
                   (is (not (contains? (:tool-registry snapshot-b) "pkg.base/base")))
                   (is (not (contains? (:tool-registry snapshot-b) "pkg.consumer/consumer"))))))
