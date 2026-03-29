(ns grass.runtime.test-runner
    (:require [clojure.java.io :as io]
              [clojure.string :as str]
              [clojure.test :as t]
              [grass.runtime.manifest :as manifest]
              [grass.runtime.package-store :as package-store]))

(defn- file-namespace
       [file]
       (when (.exists file)
             (when-let [[_ ns-name] (re-find #"\(ns\s+([^\s\)]+)" (slurp file))]
                       (symbol ns-name))))

(defn declared-namespaces-for-files
      [runtime package-name version file-paths]
      (->> file-paths
           (map #(package-store/package-file runtime package-name version %))
           (map file-namespace)
           (filter some?)
           distinct
           vec))

(defn package-namespaces-to-reset
      [package-state current-declared-namespaces]
      (->> (concat (:package/loaded-namespaces package-state)
                   current-declared-namespaces)
           (filter some?)
           distinct
           vec))

(defn reset-package-namespaces!
      [ns-symbols]
      (doseq [ns-sym ns-symbols]
             (when (find-ns ns-sym)
                   (remove-ns ns-sym))))

(defn- load-package-files!
       [runtime package-name version file-paths]
       (doseq [path file-paths]
              (load-file (.getAbsolutePath
                          (package-store/package-file runtime package-name version path)))))

(defn- failure-detail
       [report]
       (cond-> {:type (:type report)}
               (:message report) (assoc :message (:message report))
               (contains? report :expected) (assoc :expected (pr-str (:expected report)))
               (contains? report :actual) (assoc :actual (pr-str (:actual report)))))

(defn run-package-tests!
      [runtime package-name manifest package-state]
      (let [version (:version manifest)
            entry-files (get-in manifest [:entry :files])
            test-files (get-in manifest [:tests :files])
            file-namespaces (declared-namespaces-for-files runtime package-name version (concat entry-files test-files))
            test-file-namespaces (declared-namespaces-for-files runtime package-name version test-files)
            current-declared-namespaces (->> (concat (manifest/declared-package-namespaces manifest)
                                                     file-namespaces)
                                             distinct
                                             vec)
            test-namespaces (->> (concat (get-in manifest [:tests :namespaces])
                                         test-file-namespaces)
                                 (filter some?)
                                 distinct
                                 vec)
            output (atom "")
            failures (atom [])
            namespaces-to-reset (package-namespaces-to-reset package-state current-declared-namespaces)
            original-report t/report
            summary (do
                     (reset-package-namespaces! namespaces-to-reset)
                     (load-package-files! runtime package-name version entry-files)
                     (load-package-files! runtime package-name version test-files)
                     (if (seq test-namespaces)
                         (let [writer (java.io.StringWriter.)]
                              (binding [*out* writer
                                       t/*test-out* writer
                                       t/*report-counters* (ref t/*initial-report-counters*)]
                                       (with-redefs [t/report (fn [report]
                                                                 (when (#{:fail :error} (:type report))
                                                                       (swap! failures conj (failure-detail report)))
                                                                 (original-report report))]
                                                    (let [result (apply t/run-tests test-namespaces)]
                                                         (reset! output (str writer))
                                                         result))))
                         {:test 0 :pass 0 :fail 0 :error 0}))
            summary (select-keys summary [:test :pass :fail :error])
            passed (zero? (+ (:fail summary 0) (:error summary 0)))]
           {:passed passed
            :summary summary
            :output @output
            :failures @failures
            :loaded-namespaces current-declared-namespaces}))
