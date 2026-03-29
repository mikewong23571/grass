(ns grass.grass-test
    (:require [clojure.test :refer [deftest is]]
              [grass.grass :as grass]))

(deftest summarize-demo-response-text-truncates-long-cli-output
         (let [summary (#'grass/summarize-demo-response-text
                        (apply str (repeat 700 "a")))]
              (is (.contains summary "[truncated "))
              (is (< (count summary) 560))))

(deftest summarize-tool-call-for-cli-collapses-whitespace
         (let [line (#'grass/summarize-tool-call-for-cli
                     {:tool-id "grass.core/runtime-inspect"
                      :arguments {}
                      :response {:content-items [{:text "line one\n\nline   two"}]}})]
              (is (= "Tool grass.core/runtime-inspect {} -> line one line two"
                     line))))
