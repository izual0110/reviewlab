(ns review-contract
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]))

(defn added-lines [patch]
  (loop [[row & rows] (str/split-lines patch), line 0, remaining 0, result []]
    (if-not row
      result
      (let [[_ start size] (re-find #"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@" row)]
        (cond
          start (recur rows (parse-long start) (parse-long (or size "1")) result)
          (zero? remaining) (recur rows line 0 result)
          (str/starts-with? row "+") (recur rows (inc line) (dec remaining) (conj result [line (subs row 1)]))
          (str/starts-with? row " ") (recur rows (inc line) (dec remaining) result)
          :else (recur rows line remaining result))))))

(defn encode [value]
  (.getBytes (json/write-str value :escape-unicode false :escape-slash false) StandardCharsets/UTF_8))

(defn decode [text]
  ;; data.json keeps only the last value of duplicate keys. Reject ambiguous input.
  (let [fields (volatile! 0)
        value (json/read-str text :key-fn #(do (vswap! fields inc) (keyword %))
                             :extra-data-fn (constantly nil))]
    (when (= @fields (reduce + (map count (filter map? (tree-seq coll? seq value)))))
      value)))

(defn report [files text]
  (let [invalid {:status "invalid report"}]
    (try
      (let [{:keys [findings] :as result} (decode text)
            allowed (set (for [{:keys [path patch]} files, [line] (added-lines patch)] [path line]))]
        (if (and (= #{:findings} (set (keys result))) (vector? findings) (<= (count findings) 50)
                 (every? (fn [{:keys [path line message] :as item}]
                           (and (= #{:path :line :message} (set (keys item)))
                                (pos-int? line) (allowed [path line])
                                (string? message) (not (str/blank? message))
                                (<= (.codePointCount ^String message 0 (count message)) 2000)))
                         findings))
          {:status "passed" :findings findings}
          invalid))
      (catch Exception _ invalid))))
