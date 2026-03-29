(ns grass.perception.context-budget)

(defn apply-budget
      [fragments {:keys [max-chars]
                  :or {max-chars Long/MAX_VALUE}}]
      (loop [remaining fragments
             accepted []
             used 0]
            (if-let [fragment (first remaining)]
                    (let [fragment-size (count (:text fragment))]
                         (if (<= (+ used fragment-size) max-chars)
                             (recur (next remaining)
                                    (conj accepted fragment)
                                    (+ used fragment-size))
                             {:fragments (conj accepted {:name "truncated"
                                                         :text "[truncated]"})
                              :truncated? true
                              :used-chars used}))
                    {:fragments accepted
                     :truncated? false
                     :used-chars used})))
