(ns grass.runtime.core-test
    (:require [clojure.test :refer [deftest is testing]]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(deftest create-runtime-bootstraps-grass-core-package
         (let [host-runtime (support/temp-runtime)
               snapshot (runtime/runtime-snapshot host-runtime)
               package-state (get-in snapshot [:packages "grass.core"])]
              (testing "grass.core is loaded as a builtin package"
                       (is (= :loaded (:package/status package-state)))
                       (is (= "grass.core" (:package/name package-state))))
              (testing "grass.core exports control lenses and tools through normal registries"
                       (is (contains? (:tool-registry snapshot) "grass.core/runtime-inspect"))
                       (is (contains? (:tool-registry snapshot) "grass.core/switch-preset"))
                       (is (contains? (:tool-registry snapshot) "grass.core/notification-mark"))
                       (is (contains? (:lens-registry snapshot) "notifications"))
                       (is (contains? (:lens-registry snapshot) "runtime-overview")))
              (testing "package-read sees grass.core like any other package"
                       (let [package-read (runtime/package-read host-runtime {:package "grass.core"})]
                            (is (= "grass.core" (:package package-read)))
                            (is (= :loaded (:status package-read)))
                            (is (some #(= {:tool-id "grass.core/runtime-inspect"
                                           :name "runtime-inspect"
                                           :description "Inspect a compact runtime summary or a nested path inside the runtime snapshot."}
                                          %)
                                      (get-in package-read [:exports :tools])))
                            (is (some #(= {:tool-id "grass.core/notification-mark"
                                           :name "notification-mark"
                                           :description "Mark a notification as read, handled, or dismissed."}
                                          %)
                                      (get-in package-read [:exports :tools])))))))
