(ns grass.tools-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [grass.tools :as sut]))

(deftest register-tools-rejects-duplicate-names
  (let [tool {:name "tool-create"
              :description "demo"
              :input-schema {:type "object"}
              :handler identity}]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Dynamic tool names must be unique"
         (sut/register-tools [tool tool])))))

(deftest meta-tool-registry-builds-wire-friendly-definitions
  (let [registry (sut/exposed-tool-registry (sut/create-runtime))]
    (is (= ["tool-call" "tool-create" "tool-search"]
           (sort (map :name (:tool-definitions registry)))))
    (is (contains? (:tools-by-name registry) "tool-create"))))

(deftest normalize-dynamic-tool-request-supports-current-wire-shape
  (is (= {:request-id "rpc-1"
          :tool-call-id "call-1"
          :name "tool-create"
          :arguments {:name "adder"}
          :thread-id "thread-1"
          :turn-id "turn-1"}
         (sut/normalize-dynamic-tool-request
          {:id "rpc-1"
           :method "item/tool/call"
           :params {:call-id "call-1"
                    :tool "tool-create"
                    :arguments {:name "adder"}
                    :thread-id "thread-1"
                    :turn-id "turn-1"}}))))

(deftest create-call-and-search-close-the-loop
  (let [runtime (sut/create-runtime)
        created (sut/create-tool!
                 runtime
                 {:name "adder"
                  :description "Adds two numbers"
                  :input-schema {:type "object"}
                  :source "(fn [ctx {:keys [a b]}] (+ a b))"})]
    (is (= "adder" (:name created)))
    (is (= 3 (sut/call-tool runtime {:name "adder"
                                     :arguments {:a 1 :b 2}})))
    (is (= ["adder"]
           (mapv :name (:tools (sut/search-tools runtime "add")))))))

(deftest created-tools-can-call-other-created-tools
  (let [runtime (sut/create-runtime)]
    (sut/create-tool!
     runtime
     {:name "adder"
      :description "Adds two numbers"
      :input-schema {:type "object"}
      :source "(fn [ctx {:keys [a b]}] (+ a b))"})
    (sut/create-tool!
     runtime
     {:name "double-add"
      :description "Adds two numbers and doubles the result"
      :input-schema {:type "object"}
      :source "(fn [ctx {:keys [a b]}] (* 2 ((:call-tool ctx) \"adder\" {:a a :b b})))"})
    (is (= 14
           (sut/call-tool runtime {:name "double-add"
                                   :arguments {:a 3 :b 4}})))))

(deftest dispatch-tool-call-wraps-success-and-failure
  (let [runtime (sut/create-runtime)
        registry (sut/exposed-tool-registry runtime)]
    (testing "meta tool create success"
      (let [response (sut/dispatch-tool-call
                      registry
                      {:name "tool-create"
                       :arguments {:name "adder"
                                   :description "Adds two numbers"
                                   :input-schema {:type "object"}
                                   :source "(fn [ctx {:keys [a b]}] (+ a b))"}})
            payload (edn/read-string (get-in response [:content-items 0 :text]))]
        (is (= true (:success response)))
        (is (= {:name "adder"
                :description "Adds two numbers"
                :input-schema {:type "object"}
                :source "(fn [ctx {:keys [a b]}] (+ a b))"
                :kind :user
                :created true}
               (dissoc payload :created-at)))))
    (testing "unknown meta tool"
      (is (= {:success false
              :content-items [{:type "inputText"
                               :text "Unknown dynamic tool: missing"}]}
             (sut/dispatch-tool-call registry {:name "missing"
                                              :arguments {}}))))))
