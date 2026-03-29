(ns grass.perception.prompt-test
    (:require [clojure.string :as str]
              [clojure.test :refer [deftest is testing]]
              [grass.perception.lens :as lens]
              [grass.perception.prompt :as prompt]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(defn one-arg-test-lens
      [snapshot]
      (str "[one-arg]\n" (:preset snapshot)))

(defn two-arg-test-lens
      [_ snapshot]
      (str "[two-arg]\n" (:preset snapshot)))

(defn buggy-one-arg-test-lens
      [_snapshot]
      ((fn [] :ok) 1))

(deftest prompt-model-renders-home-preset-in-lens-order
         (let [host-runtime (support/temp-runtime {:policies [{:rule "keep responses grounded"}]})
               _ (runtime/enqueue-notification! host-runtime {:content "Inspect the runtime."})
               prompt-model (prompt/assemble-prompt-model host-runtime {:max-fragment-chars 4000
                                                                        :user-message "Inspect the runtime."})
               codex-turn (prompt/prompt-model->codex-turn prompt-model)]
              (is (= :home (:preset prompt-model)))
              (is (= ["notifications" "runtime-health" "recent-activity"]
                     (mapv :name (:lens-fragments prompt-model))))
              (is (str/includes? (:developer-instructions codex-turn) "[policies]"))
              (is (str/includes? (:developer-instructions codex-turn) "keep responses grounded"))))

(deftest prompt-model-applies-a-deterministic-character-budget
         (let [host-runtime (support/temp-runtime)
               _ (runtime/enqueue-notification! host-runtime {:content "This notification is intentionally long to consume the budget."})
               prompt-model (prompt/assemble-prompt-model host-runtime {:max-fragment-chars 10})]
              (is (= [{:name "truncated"
                       :text "[truncated]"}]
                     (:lens-fragments prompt-model)))
              (is (true? (:truncated? prompt-model)))))

(deftest visible-tools-follow-the-current-preset
         (let [host-runtime (support/temp-runtime)
               home-tools (set (map :tool-id (:visible-tools (prompt/assemble-prompt-model host-runtime {}))))]
              (runtime/switch-preset! host-runtime {:preset :coding})
              (let [coding-tools (set (map :tool-id (:visible-tools (prompt/assemble-prompt-model host-runtime {}))))]
                   (testing "home hides package-test"
                            (is (not (contains? home-tools "grass.core/package-test"))))
                   (testing "coding reveals package-test"
                            (is (contains? coding-tools "grass.core/package-test"))
                            (is (contains? coding-tools "grass.core/package-read"))))))

(deftest lens-renderer-supports-explicit-1-and-2-arity-lenses
         (let [snapshot (runtime/runtime-snapshot (support/temp-runtime))
               one-arg [{:lens/name "one-arg"
                         :lens/var 'grass.perception.prompt-test/one-arg-test-lens}]
               two-arg [{:lens/name "two-arg"
                         :lens/var 'grass.perception.prompt-test/two-arg-test-lens}]]
              (is (= [{:name "one-arg"
                       :text "[one-arg]\n:home"}]
                     (lens/render-lens-fragments snapshot one-arg)))
              (is (= [{:name "two-arg"
                       :text "[two-arg]\n:home"}]
                     (lens/render-lens-fragments snapshot two-arg)))))

(deftest lens-renderer-does-not-rewrite-inner-arity-bugs
         (let [snapshot (runtime/runtime-snapshot (support/temp-runtime))
               buggy [{:lens/name "buggy"
                       :lens/var 'grass.perception.prompt-test/buggy-one-arg-test-lens}]
               error (try
                      (lens/render-lens-fragments snapshot buggy)
                      nil
                      (catch clojure.lang.ArityException error
                             error))]
              (is (instance? clojure.lang.ArityException error))
              (is (str/includes? (.getMessage error) "Wrong number of args (1)"))))
