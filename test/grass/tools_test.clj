(ns grass.tools-test
    (:require [clojure.edn :as edn]
              [clojure.test :refer [deftest is testing]]
              [grass.runtime :as runtime]
              [grass.tools :as sut]))

(deftest register-tools-rejects-duplicate-names
         (let [tool {:name "package-create"
                     :description "demo"
                     :input-schema {:type "object"}
                     :handler identity}]
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"Dynamic tool names must be unique"
                   (sut/register-tools [tool tool])))))

(deftest meta-tool-registry-builds-wire-friendly-definitions
         (let [registry (sut/exposed-tool-registry (sut/create-runtime {:workspace-dir (.toString (java.nio.file.Files/createTempDirectory "grass-tools-test" (make-array java.nio.file.attribute.FileAttribute 0)))}))]
              (is (= ["package-create" "package-load" "package-search" "package-test" "tool-call" "tool-create"]
                     (sort (map :name (:tool-definitions registry)))))
              (is (contains? (:tools-by-name registry) "package-create"))))

(deftest normalize-dynamic-tool-request-supports-current-wire-shape
         (is (= {:request-id "rpc-1"
                 :tool-call-id "call-1"
                 :name "package-create"
                 :arguments {:files {"package.edn" "{}"}}
                 :thread-id "thread-1"
                 :turn-id "turn-1"}
                (sut/normalize-dynamic-tool-request
                 {:id "rpc-1"
                  :method "item/tool/call"
                  :params {:call-id "call-1"
                           :tool "package-create"
                           :arguments {:files {"package.edn" "{}"}}
                           :thread-id "thread-1"
                           :turn-id "turn-1"}}))))

(deftest dispatch-tool-call-normalizes-meta-tool-arguments
         (let [host-runtime (sut/create-runtime {:workspace-dir (.toString (java.nio.file.Files/createTempDirectory "grass-normalize-test" (make-array java.nio.file.attribute.FileAttribute 0)))})
               registry (sut/exposed-tool-registry host-runtime)
               create-response (sut/dispatch-tool-call
                                registry
                                {:name "tool-create"
                                 :arguments {:name "adder"
                                             :description "Adds two numbers"
                                             :inputSchema {:type "object"}
                                             :source "(fn [ctx {:keys [a b]}] (+ a b))"}})]
              (is (= true (:success create-response)))
              (runtime/package-test! host-runtime {:package "tool.adder"})
              (runtime/package-load! host-runtime {:package "tool.adder"})
              (is (= "9"
                     (get-in (sut/dispatch-tool-call
                              registry
                              {:name "tool-call"
                               :arguments {:toolName "adder"
                                           :arguments {:a 4 :b 5}}})
                             [:content-items 0 :text])))))

(deftest dispatch-tool-call-wraps-package-create-and-errors
         (let [host-runtime (sut/create-runtime {:workspace-dir (.toString (java.nio.file.Files/createTempDirectory "grass-dispatch-test" (make-array java.nio.file.attribute.FileAttribute 0)))})
               registry (sut/exposed-tool-registry host-runtime)
               response (sut/dispatch-tool-call
                         registry
                         {:name "tool-create"
                          :arguments {:name "adder"
                                      :description "Adds two numbers"
                                      :input-schema {:type "object"}
                                      :source "(fn [ctx {:keys [a b]}] (+ a b))"}})
               payload (edn/read-string (get-in response [:content-items 0 :text]))]
              (testing "tool-create sugar returns a package-create result"
                       (is (= true (:success response)))
                       (is (= "tool.adder" (:package payload)))
                       (is (= true (:created payload))))
              (testing "unknown meta tool"
                       (is (= {:success false
                               :content-items [{:type "inputText"
                                                :text "Unknown dynamic tool: missing"}]}
                              (sut/dispatch-tool-call registry {:name "missing"
                                                                :arguments {}}))))
              (testing "created package can be loaded through runtime"
                       (is (= {:package "tool.adder"
                               :passed true
                               :summary {:test 1 :pass 1 :fail 0 :error 0}
                               :output ""}
                              (runtime/package-test! host-runtime {:package "tool.adder"})))
                       (is (= {:package "tool.adder"
                               :loaded true
                               :exports ["adder"]}
                              (runtime/package-load! host-runtime {:package "tool.adder"}))))))
