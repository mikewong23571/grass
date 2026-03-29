(ns grass.perception.prompt
    (:require [clojure.string :as str]
              [grass.control.preset :as preset]
              [grass.execution.tool-defs :as tool-defs]
              [grass.perception.context-budget :as context-budget]
              [grass.perception.lens :as lens]
              [grass.runtime :as runtime]))

(defn- format-policies
       [policies]
       (str "[policies]\n"
            (if (seq policies)
                (str/join "\n" (map #(str "- " (pr-str %)) policies))
                "- none")))

(defn- format-visible-tools
       [visible-tools]
       (str "[visible-tools]\n"
            (if (seq visible-tools)
                (str/join "\n"
                          (map (fn [tool]
                                   (str "- " (or (:tool-id tool) (:name tool))
                                        " (transport " (:name tool) "): "
                                        (:description tool)))
                               visible-tools))
                "- none")))

(defn assemble-prompt-model
      [runtime {:keys [max-fragment-chars user-message]
                :or {max-fragment-chars 12000
                     user-message "Run one manual heartbeat."}}]
      (let [snapshot (runtime/runtime-snapshot runtime)
            preset (preset/resolve-preset snapshot (:preset snapshot))
            lens-entries (lens/resolve-lens-entries snapshot preset)
            rendered-fragments (lens/render-lens-fragments snapshot lens-entries)
            budgeted (context-budget/apply-budget rendered-fragments {:max-chars max-fragment-chars})
            visible-tool-definitions (tool-defs/visible-tool-definitions runtime preset)]
           {:preset (:id preset)
            :preset-description (:description preset)
            :lens-fragments (:fragments budgeted)
            :truncated? (:truncated? budgeted)
            :visible-tools (mapv #(select-keys % [:name :tool-id :description :input-schema])
                                 visible-tool-definitions)
            :dynamic-tool-definitions visible-tool-definitions
            :policies (vec (:policies snapshot))
            :agent-directive (str "You are operating inside preset " (:id preset)
                                  ". Decide the next action based on the rendered runtime context.")
            :user-message user-message}))

(defn prompt-model->codex-turn
      [prompt-model]
      {:developer-instructions
       (str/join
        "\n\n"
        (concat
         [(:agent-directive prompt-model)]
         (map :text (:lens-fragments prompt-model))
         [(format-visible-tools (:visible-tools prompt-model))
          (format-policies (:policies prompt-model))]))
       :user-message (:user-message prompt-model)
       :dynamic-tools (mapv #(select-keys % [:name :description :input-schema])
                            (:visible-tools prompt-model))})
