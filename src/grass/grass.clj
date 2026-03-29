(ns grass.grass
  (:gen-class)
  (:require [clojure.string :as str]
            [codex.app-server :as codex]
            [grass.codex :as grass-codex]
            [grass.tools :as tools]))

(def default-model "gpt-5.4")

(def register-tools tools/register-tools)

(defn- demo-prompt
  [lhs rhs]
  (str
   "You have three tools available: tool-create, tool-call, and tool-search. "
   "First use tool-create to create a tool named adder with source "
   (pr-str "(fn [ctx {:keys [a b]}] (+ a b))")
   " and input-schema "
   (pr-str {:type "object"
            :properties {:a {:type "number"}
                         :b {:type "number"}}
            :required ["a" "b"]
            :additionalProperties false})
   ". "
   "After creation, do not expect adder to appear as a top-level tool. "
   "Invoke it through tool-call with arguments "
   (pr-str {:a lhs :b rhs})
   ". Reply with exactly the numeric result and nothing else."))

(defn- on-server-request
  [registry tool-calls request]
  (if (= "item/tool/call" (:method request))
    (let [normalized (tools/normalize-dynamic-tool-request request)
          response (tools/dispatch-tool-call registry normalized)]
      (swap! tool-calls conj (assoc normalized :response response))
      response)
    {}))

(defn run-demo
  "Start a Codex app-server session, register meta-tools, create a host-side
   tool through tool-create, then invoke it through tool-call."
  ([]
   (run-demo {}))
  ([{:keys [lhs rhs model client-info]
     :or {lhs 1
          rhs 2
          model default-model}}]
   (let [runtime (tools/create-runtime)
         registry (tools/exposed-tool-registry runtime)
         tool-calls (atom [])]
     (grass-codex/install-sdk-compat!)
     (codex/with-client [raw-client {:on-server-request #(on-server-request registry tool-calls %)}]
       (let [client (grass-codex/initialize-client
                     raw-client
                     {:client-info (merge grass-codex/default-client-info client-info)})
             thread (codex/thread-start
                     client
                     {:model model
                      :developer-instructions "tool-create persists host-side tools in the Clojure runtime. Newly created tools must be invoked through tool-call."
                      :dynamic-tools (:tool-definitions registry)})
             prompt (demo-prompt lhs rhs)
             result (codex/run-turn thread prompt)]
         (when-not (some #(= "tool-create" (:name %)) @tool-calls)
           (throw (ex-info "Codex did not invoke tool-create"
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
          :stored-tools (tools/search-tools runtime nil)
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
          {:keys [tool-calls final-response stored-tools]} (run-demo {:lhs lhs :rhs rhs :model model})]
      (doseq [call tool-calls]
        (println (str "Tool " (:name call) " " (pr-str (:arguments call)) " -> "
                      (get-in call [:response :content-items 0 :text]))))
      (println (str "Stored tools: " (pr-str (mapv :name (:tools stored-tools)))))
      (println final-response))
    (catch Throwable t
      (binding [*out* *err*]
        (println (or (.getMessage t) "demo failed")))
      (System/exit 1))))
