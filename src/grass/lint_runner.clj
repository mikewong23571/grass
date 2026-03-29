(ns grass.lint-runner
    (:require [clojure.java.io :as io]
              [clojure.string :as str]))

(def ^:private kondo-command ["clojure" "-M:lint-kondo"])

(def ^:private max-ns-lines 400)
(def ^:private max-directory-entries 8)

(def ^:private ns-line-targets ["src" "test"])
(def ^:private directory-targets ["src" "test" "doc"])

(def ^:private clojure-file-pattern #"\.(clj|cljc)$")
(def ^:private ns-form-pattern #"(?m)^\s*\(ns\b")
(def ^:private issue-pattern #"^(.*?):(\d+):(\d+): (error|warning|info): (.*)$")

(defn- parse-issue-line
       [line]
       (when-let [[_ path row col level message] (re-matches issue-pattern line)]
                 {:path path
                  :row (parse-long row)
                  :col (parse-long col)
                  :level level
                  :message message
                  :raw line}))

(defn- advice-for-message
       [message]
       (cond
        (str/starts-with? message "Unresolved symbol:")
        "Check whether the symbol should be locally bound, required from another namespace, or renamed to match the existing definition."

        (str/starts-with? message "Unresolved namespace")
        "Add the missing namespace to the ns form, or fix the namespace/alias spelling so the reference points at a real require."

        (str/includes? message "is referred but never used")
        "Remove the unused refer entry, or stop referring the symbol and call it through the namespace alias instead."

        (str/includes? message "unused require")
        "Drop the unused require from the ns form, or use the alias so the dependency is justified."

        (str/includes? message "unused binding")
        "Delete the unused binding, or rename it to start with _ if it is intentionally ignored."

        (str/includes? message "consistent alias")
        "Rename the alias in the ns form to the project-standard alias, or update .clj-kondo/config.edn if the standard itself should change."

        :else
        "Read the reported file and line, then make the smallest code change that removes the lint without weakening the design."))

(defn- clojure-file?
       [file]
       (and (.isFile ^java.io.File file)
            (re-find clojure-file-pattern (.getName ^java.io.File file))))

(defn- ns-file?
       [file]
       (when (clojure-file? file)
             (re-find ns-form-pattern (slurp file))))

(defn- file-line-count
       [file]
       (with-open [reader (io/reader file)]
                  (count (line-seq reader))))

(defn- ns-files
       []
       (->> ns-line-targets
            (map io/file)
            (filter #(.exists ^java.io.File %))
            (mapcat file-seq)
            (filter ns-file?)
            (sort-by #(.getPath ^java.io.File %))))

(defn- overlong-files
       []
       (->> (ns-files)
            (map (fn [file]
                     {:path (.getPath ^java.io.File file)
                      :line-count (file-line-count file)}))
            (filter #(> (:line-count %) max-ns-lines))
            vec))

(defn- hidden-name?
       [file]
       (.startsWith (.getName ^java.io.File file) "."))

(defn- visible-children
       [dir]
       (->> (or (.listFiles ^java.io.File dir) (into-array java.io.File []))
            (remove hidden-name?)
            (sort-by #(.getPath ^java.io.File %))))

(defn- directories-to-check
       []
       (loop [pending (->> directory-targets (map io/file) (filter #(.exists ^java.io.File %)) vec)
              result []]
             (if-let [dir (first pending)]
                     (let [child-dirs (->> (visible-children dir)
                                           (filter #(.isDirectory ^java.io.File %))
                                           vec)]
                          (recur (into (vec (rest pending)) child-dirs)
                                 (conj result dir)))
                     result)))

(defn- crowded-directories
       []
       (->> (directories-to-check)
            (map (fn [dir]
                     {:path (.getPath ^java.io.File dir)
                      :entry-count (count (visible-children dir))}))
            (filter #(> (:entry-count %) max-directory-entries))
            vec))

(defn- print-issue!
       [issue]
       (binding [*out* *err*]
                (println (:raw issue))
                (println (str "  Suggested fix: " (advice-for-message (:message issue))))))

(defn- print-overlong-file-errors!
       [files]
       (doseq [{:keys [path line-count]} files]
              (binding [*out* *err*]
                       (println
                        (format
                         (str "lint:file-length %s has %d lines; max is %d. "
                              "Intent: one namespace file should stay readable in one pass. "
                              "Suggested fix: extract one coherent helper or move one responsibility into a new namespace instead of splitting mechanically.")
                         path
                         line-count
                         max-ns-lines)))))

(defn- print-crowded-directory-errors!
       [dirs]
       (doseq [{:keys [path entry-count]} dirs]
              (binding [*out* *err*]
                       (println
                        (format
                         (str "lint:directory-size %s has %d direct entries; max is %d. "
                              "Intent: a project directory should stay scannable at a glance. "
                              "Suggested fix: move one related cluster into a clearly named subdirectory instead of adding more flat siblings.")
                         path
                         entry-count
                         max-directory-entries)))))

(defn- run-kondo!
       []
       (let [process (.start (doto (ProcessBuilder. ^java.util.List kondo-command)
                                   (.directory (io/file "."))
                                   (.redirectErrorStream true)))
             output (slurp (.getInputStream process))
             exit-code (.waitFor process)]
            {:exit-code exit-code
             :output output}))

(defn -main
      [& _]
      (let [{:keys [exit-code output]} (run-kondo!)
            lines (remove str/blank? (str/split-lines output))
            issues (keep parse-issue-line lines)
            non-issue-lines (remove parse-issue-line lines)
            overlong (overlong-files)
            crowded (crowded-directories)]
           (doseq [line non-issue-lines]
                  (println line))
           (doseq [issue issues]
                  (print-issue! issue))
           (when (seq overlong)
                 (print-overlong-file-errors! overlong))
           (when (seq crowded)
                 (print-crowded-directory-errors! crowded))
           (when (or (not (zero? exit-code))
                     (seq overlong)
                     (seq crowded))
                 (System/exit 1))
           (println (str "lint:file-length ok (" (count (ns-files)) " namespace files checked)"))
           (println (str "lint:directory-size ok (" (count (directories-to-check)) " directories checked)"))))
