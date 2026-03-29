(ns grass.control.preset-test
    (:require [clojure.test :refer [deftest is testing]]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(deftest runtime-starts-with-default-preset-registry
         (let [snapshot (runtime/runtime-snapshot (support/temp-runtime))
               preset-registry (:preset-registry snapshot)]
              (is (= :home (:preset snapshot)))
              (is (= [:coding :home :planning :research]
                     (sort (keys preset-registry))))
              (is (= [:notifications :runtime-health :recent-activity]
                     (get-in preset-registry [:home :lenses])))
              (is (= [:notifications :package-index :focus-package :test-results]
                     (get-in preset-registry [:coding :lenses])))))

(deftest preset-tool-visibility-differs-between-home-and-coding
         (let [snapshot (runtime/runtime-snapshot (support/temp-runtime))
               home-tools (set (get-in snapshot [:preset-registry :home :tools]))
               coding-tools (set (get-in snapshot [:preset-registry :coding :tools]))]
              (testing "home excludes package maintenance tools"
                       (is (not (contains? home-tools "grass.core/package-test")))
                       (is (not (contains? home-tools "grass.core/package-load"))))
              (testing "coding exposes package maintenance tools"
                       (is (contains? coding-tools "grass.core/package-create"))
                       (is (contains? coding-tools "grass.core/package-test"))
                       (is (contains? coding-tools "grass.core/package-load")))))
