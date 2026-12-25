(ns reviewer-test
  (:require [clojure.test :refer [deftest is run-tests successful?]]
            [reviewer :as reviewer]))

(deftest comment-spacing
  (is (= ";; TODO: handle empty input"
         (reviewer/replacement ";;TODO: handle empty input")))
  (is (= " \t;; a;;b  " (reviewer/replacement " \t;;a;;b  "))))

(deftest ignored-lines
  (doseq [line ["" ";;" ";; TODO" ";TODO" ";;;TODO" ";;Привет" ";;123"
                "x ;;TODO" ";;TODO ```"]]
    (is (nil? (reviewer/replacement line)) (pr-str line))))

(defn -main []
  (when-not (successful? (run-tests 'reviewer-test))
    (System/exit 1)))
(ns reviewer-test)
