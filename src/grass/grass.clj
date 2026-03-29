(ns grass.grass
    (:gen-class)
    (:require [clojure.string :as str]
              [codex.app-server :as codex]
              [grass.control.heartbeat :as heartbeat]
              [grass.control.notification :as notification]
              [grass.control.scheduler :as scheduler]
              [grass.execution.codex :as grass-codex]
              [grass.execution.tool-defs :as tool-defs]
              [grass.execution.tools :as tools]
              [grass.runtime :as runtime]))

(def default-model "gpt-5.4")

(def ^:private heartbeat-demo-response-char-limit 480)

(def register-tools tools/register-tools)

(defn- collapse-whitespace
       [text]
       (-> text
           (str/replace #"\s+" " ")
           (str/trim)))

(defn- summarize-demo-response-text
       [text]
       (let [normalized (collapse-whitespace (or text ""))]
            (if (> (count normalized) heartbeat-demo-response-char-limit)
                (str (subs normalized 0 heartbeat-demo-response-char-limit)
                     "... [truncated "
                     (- (count normalized) heartbeat-demo-response-char-limit)
                     " chars]")
                normalized)))

(defn- tool-response-text
       [response]
       (get-in response [:content-items 0 :text] ""))

(defn- summarize-tool-call-for-cli
       [call]
       (str "Tool "
            (or (:tool-id call) (:name call))
            " "
            (pr-str (:arguments call))
            " -> "
            (summarize-demo-response-text (tool-response-text (:response call)))))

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
            (codex/with-client [raw-client {:on-server-request #(tool-defs/on-server-request registry tool-calls %)}]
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

(defn run-heartbeat-demo
      ([]
       (run-heartbeat-demo {}))
      ([{:keys [model client-info preset message workspace-dir]
         :or {model default-model
              preset :coding
              message "Inspect the runtime and decide the next action."}}]
       (let [runtime-opts (cond-> {}
                                  workspace-dir (assoc :workspace-dir workspace-dir))
             host-runtime (runtime/create-runtime runtime-opts)
             _ (notification/enqueue-notification!
                host-runtime
                {:type :human-message
                 :source "human"
                 :content message})
             _ (runtime/switch-preset! host-runtime {:preset preset})]
            (heartbeat/run-heartbeat! host-runtime
                                      {:model model
                                       :client-info client-info
                                       :user-message message}))))

(defn run-heartbeat-loop-demo
      [{:keys [model client-info preset message workspace-dir interval-ms iterations]
        :or {model default-model
             preset :coding
             message "Inspect the runtime and decide the next action."
             interval-ms 30000}}]
      (let [runtime-opts (cond-> {}
                                 workspace-dir (assoc :workspace-dir workspace-dir))
            host-runtime (runtime/create-runtime runtime-opts)
            _ (notification/enqueue-notification!
               host-runtime
               {:type :human-message
                :source "human"
                :content message})
            _ (runtime/switch-preset! host-runtime {:preset preset})
            result (scheduler/run-heartbeat-loop!
                    host-runtime
                    {:interval-ms interval-ms
                     :max-iterations iterations
                     :user-message message
                     :model model
                     :client-info client-info})]
           (assoc result
                  :runtime-state (runtime/runtime-snapshot host-runtime)
                  :preset preset
                  :workspace-dir (:workspace-dir host-runtime))))

(defn- parse-cli-args
       [args]
       (loop [remaining args
              opts {:mode :demo
                    :lhs 1
                    :rhs 2
                    :model default-model
                    :preset :coding
                    :message "Inspect the runtime and decide the next action."
                    :workspace-dir nil
                    :interval-ms 30000
                    :iterations nil}]
             (if-let [arg (first remaining)]
                     (cond
                      (= "--mode" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :mode (keyword value)))
                              (throw (ex-info "Missing value for --mode" {:kind :grass/invalid-cli-args})))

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

                      (= "--preset" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :preset (keyword value)))
                              (throw (ex-info "Missing value for --preset" {:kind :grass/invalid-cli-args})))

                      (= "--message" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :message value))
                              (throw (ex-info "Missing value for --message" {:kind :grass/invalid-cli-args})))

                      (= "--workspace-dir" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :workspace-dir value))
                              (throw (ex-info "Missing value for --workspace-dir" {:kind :grass/invalid-cli-args})))

                      (= "--interval-ms" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :interval-ms (Long/parseLong value)))
                              (throw (ex-info "Missing value for --interval-ms" {:kind :grass/invalid-cli-args})))

                      (= "--iterations" arg)
                      (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc opts :iterations (Long/parseLong value)))
                              (throw (ex-info "Missing value for --iterations" {:kind :grass/invalid-cli-args})))

                      (str/starts-with? arg "--")
                      (throw (ex-info (str "Unknown flag: " arg) {:kind :grass/invalid-cli-args}))

                      :else
                      (recur (next remaining)
                             (if (= :demo (:mode opts))
                                 (assoc opts :lhs (Long/parseLong arg))
                                 opts)))
                     opts)))

(defn -main
      [& args]
      (try
       (let [{:keys [mode lhs rhs model preset message workspace-dir interval-ms iterations]} (parse-cli-args args)]
            (case mode
                  :heartbeat
                  (let [{:keys [prompt-model tool-calls final-response]} (run-heartbeat-demo {:model model
                                                                                              :preset preset
                                                                                              :message message
                                                                                              :workspace-dir workspace-dir})]
                       (println (str "Preset: " (:preset prompt-model)))
                       (doseq [fragment (:lens-fragments prompt-model)]
                              (println (:text fragment))
                              (println))
                       (println (str "Visible tools: "
                                     (pr-str (mapv #(or (:tool-id %) (:name %))
                                                   (:visible-tools prompt-model)))))
                       (doseq [call tool-calls]
                              (println (summarize-tool-call-for-cli call)))
                       (println final-response))

                  :heartbeat-loop
                  (let [{:keys [results heartbeat runtime-state preset workspace-dir]}
                        (run-heartbeat-loop-demo {:model model
                                                  :preset preset
                                                  :message message
                                                  :workspace-dir workspace-dir
                                                  :interval-ms interval-ms
                                                  :iterations iterations})]
                       (println (str "Heartbeat loop started preset=" preset
                                     " workspace=" (or workspace-dir (:runtime/workspace-dir runtime-state))
                                     " interval-ms=" interval-ms
                                     " iterations=" (or iterations "unbounded")))
                       (doseq [[idx result] (map-indexed vector results)]
                              (println (str "Heartbeat " (inc idx)
                                            " preset=" (:preset result)
                                            " response=" (summarize-demo-response-text (:final-response result)))))
                       (println (str "Heartbeat loop stopped with metadata "
                                     (pr-str heartbeat))))

                  (let [{:keys [tool-calls final-response runtime-state]} (run-demo {:lhs lhs :rhs rhs :model model})]
                       (doseq [call tool-calls]
                              (println (summarize-tool-call-for-cli call)))
                       (println (str "Loaded packages: "
                                     (pr-str (sort (keys (:packages runtime-state))))))
                       (println (str "Exported tools: "
                                     (pr-str (sort (keys (:tool-registry runtime-state))))))
                       (println final-response))))
       (catch Throwable t
              (binding [*out* *err*]
                       (println (or (.getMessage t) "demo failed")))
              (System/exit 1))))
