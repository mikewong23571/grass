(ns grass.grass
    (:gen-class)
    (:require [clojure.string :as str]
              [codex.app-server :as codex]
              [grass.codex :as grass-codex]
              [grass.runtime :as runtime]
              [grass.tools :as tools]))

(def default-model "gpt-5.4")

(def register-tools tools/register-tools)

(defn- demo-package-files
       []
       (let [package-name "demo.adder"
             entry-ns 'grass.demo.adder
             test-ns 'grass.demo.adder-test
             entry-file "src/grass/demo/adder.clj"
             test-file "test/grass/demo/adder_test.clj"]
            {"package.edn"
             (pr-str {:name package-name
                      :version "0.1.0"
                      :description "Adder demo package"
                      :entry {:ns entry-ns
                              :files [entry-file]}
                      :tests {:namespaces [test-ns]
                              :files [test-file]}
                      :exports [{:type :tool
                                 :name "adder"
                                 :var 'grass.demo.adder/adder-tool
                                 :description "Add two integers"
                                 :input-schema {:type "object"
                                                :properties {:a {:type "number"}
                                                             :b {:type "number"}}
                                                :required ["a" "b"]
                                                :additionalProperties false}}]})
             entry-file
             (str "(ns grass.demo.adder)\n\n"
                  "(defn adder-tool [ctx {:keys [a b]}]\n"
                  "  (+ a b))\n")
             test-file
             (str "(ns grass.demo.adder-test\n"
                  "  (:require [clojure.test :refer [deftest is]]\n"
                  "            [grass.demo.adder :as sut]))\n\n"
                  "(deftest adder-works\n"
                  "  (is (= 3 (sut/adder-tool nil {:a 1 :b 2}))))\n")}))

(defn- demo-prompt
       [lhs rhs]
       (str
        "Execute this exact sequence with no commentary and no extra planning. "
        "1. Call package-create with files exactly equal to "
        (pr-str (demo-package-files))
        ". "
        "2. Call package-test for package "
        (pr-str "demo.adder")
        ". "
        "3. Call package-load for package "
        (pr-str "demo.adder")
        ". "
        "4. Call tool-call using tool-id "
        (pr-str "demo.adder/adder")
        " and arguments "
        (pr-str {:a lhs :b rhs})
        ". "
        "After those four tool calls, reply with exactly the numeric result and nothing else."))

(defn- on-server-request
       [registry tool-calls request]
       (if (= "item/tool/call" (:method request))
           (let [normalized (tools/normalize-dynamic-tool-request request)
                 response (tools/dispatch-tool-call registry normalized)]
                (swap! tool-calls conj (assoc normalized :response response))
                response)
           {}))

(defn run-demo
      "Start a Codex app-server session, register package meta-tools, then have
   Codex create, test, load, and invoke a package export."
      ([]
       (run-demo {}))
      ([{:keys [lhs rhs model client-info]
         :or {lhs 1
              rhs 2
              model default-model}}]
       (let [host-runtime (tools/create-runtime)
             registry (tools/exposed-tool-registry host-runtime)
             tool-calls (atom [])]
            (grass-codex/install-sdk-compat!)
            (codex/with-client [raw-client {:on-server-request #(on-server-request registry tool-calls %)}]
                               (let [client (grass-codex/initialize-client
                                             raw-client
                                             {:client-info (merge grass-codex/default-client-info client-info)})
                                     thread (codex/thread-start
                                             client
                                             {:model model
                                              :developer-instructions "Immediately execute the requested tool sequence. Do not ask clarifying questions. Do not explain your plan. Prefer tool calls over prose."
                                              :dynamic-tools (:tool-definitions registry)})
                                     prompt (demo-prompt lhs rhs)
                                     result (codex/run-turn thread prompt {:effort "low"})]
                                    (when-not (some #(= "package-create" (:name %)) @tool-calls)
                                              (throw (ex-info "Codex did not invoke package-create"
                                                              {:kind :grass/tool-not-invoked
                                                               :prompt prompt
                                                               :result result})))
                                    (when-not (some #(= "package-test" (:name %)) @tool-calls)
                                              (throw (ex-info "Codex did not invoke package-test"
                                                              {:kind :grass/tool-not-invoked
                                                               :prompt prompt
                                                               :result result})))
                                    (when-not (some #(= "package-load" (:name %)) @tool-calls)
                                              (throw (ex-info "Codex did not invoke package-load"
                                                              {:kind :grass/tool-not-invoked
                                                               :prompt prompt
                                                               :result result})))
                                    (when-not (some #(= "tool-call" (:name %)) @tool-calls)
                                              (throw (ex-info "Codex did not invoke tool-call"
                                                              {:kind :grass/tool-not-invoked
                                                               :prompt prompt
                                                               :result result})))
                                    {:prompt prompt
                                     :tool-calls @tool-calls
                                     :runtime-state (runtime/runtime-snapshot host-runtime)
                                     :final-response (:final-response result)
                                     :result result})))))

(defn- parse-cli-args
       [args]
       (loop [remaining args
              opts {:lhs 1
                    :rhs 2
                    :model default-model}]
             (if-let [arg (first remaining)]
                     (cond
                      (= "--lhs" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :lhs (Long/parseLong value)))
                              (throw (ex-info "Missing value for --lhs" {:kind :grass/invalid-cli-args})))

                      (= "--rhs" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :rhs (Long/parseLong value)))
                              (throw (ex-info "Missing value for --rhs" {:kind :grass/invalid-cli-args})))

                      (= "--model" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :model value))
                              (throw (ex-info "Missing value for --model" {:kind :grass/invalid-cli-args})))

                      (str/starts-with? arg "--")
                      (throw (ex-info (str "Unknown flag: " arg) {:kind :grass/invalid-cli-args}))

                      :else
                      (recur (next remaining) (assoc opts :lhs (Long/parseLong arg))))
                     opts)))

(defn -main
      [& args]
      (try
       (let [{:keys [lhs rhs model]} (parse-cli-args args)
             {:keys [tool-calls final-response runtime-state]} (run-demo {:lhs lhs :rhs rhs :model model})]
            (doseq [call tool-calls]
                   (println (str "Tool " (:name call) " " (pr-str (:arguments call)) " -> "
                                 (get-in call [:response :content-items 0 :text]))))
            (println (str "Loaded packages: "
                          (pr-str (sort (keys (:packages runtime-state))))))
            (println (str "Exported tools: "
                          (pr-str (sort (keys (:tool-registry runtime-state))))))
            (println final-response))
       (catch Throwable t
              (binding [*out* *err*]
                       (println (or (.getMessage t) "demo failed")))
              (System/exit 1))))
