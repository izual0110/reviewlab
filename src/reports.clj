(ns reports
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files FileVisitOption LinkOption StandardOpenOption OpenOption]))

(defn- finding [kind row]
  (let [[path line column rule message severity]
        (case kind
          "lint" ((juxt :filename :row :col :type :message :level) row)
          "sast" [(:path row) (get-in row [:start :line]) (get-in row [:start :col])
                  (:check_id row) (get-in row [:extra :message]) (get-in row [:extra :severity])])]
    (when (and (every? string? [path rule message severity]) (pos-int? line))
      (cond-> {:path (str/replace-first path #"^(?:/tmp/input/|\./)" "")
               :line line :rule rule :message message :severity (str/lower-case severity)}
        (pos-int? column) (assoc :column column)))))

(defn- parse-findings [kind text]
  (try
    (let [data (json/read-str (str/trim-newline text) :key-fn keyword :extra-data-fn json/on-extra-throw)
          rows (get data (if (= kind "lint") :findings :results))]
      (when (vector? rows) (into [] (keep #(finding kind %)) rows)))
    (catch Exception _ nil)
    (catch StackOverflowError _ nil)))

(defn store! [dir {:keys [name output status] :as check}]
  (let [scanner? (and (#{"lint" "sast"} name) (#{"passed" "failed"} status))
        findings (when (and scanner? (not (:truncated check))) (parse-findings name output))
        result (cond-> (dissoc check :output :stderr)
                 findings (assoc :findings findings)
                 (and scanner? (nil? findings)) (assoc :status "invalid report"))]
    (if (and (empty? output) (empty? (:stderr check)))
      result
      (let [file (io/file dir "reports" (str name ".json"))]
        (Files/writeString (.toPath file) (json/write-str check)
                           (into-array OpenOption [StandardOpenOption/CREATE_NEW]))
        (assoc result :report true)))))

(defn- directory? [file]
  (Files/isDirectory (.toPath file) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))

(defn load-output [dir job name]
  (when (and (#{"tests" "lint" "sast" "dast"} name)
             (not (:reports-expired job))
             (some #(and (:report %) (= name (:name %))) (:checks job))
             (directory? dir) (directory? (io/file dir "reports")))
    (let [file (.toPath (io/file dir "reports" (str name ".json")))]
      (when (Files/isRegularFile file (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
        (let [{:strs [output stderr]} (json/read-str (Files/readString file))]
          (if (seq stderr) (str output "\n[stderr]\n" stderr) output))))))

(defn remove-tree! [file]
  (let [path (.toPath file)]
    (when (Files/exists path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
      (with-open [paths (Files/walk path (make-array FileVisitOption 0))]
        (doseq [entry (reverse (iterator-seq (.iterator paths)))]
          (Files/deleteIfExists entry))))))

(defn- deadlines [job]
  (when (and (:managed job) (:finished job))
    (for [[folder setting flag] [["source" :source-days :source-expired] ["reports" :report-days :reports-expired]]
          :let [days (get-in job [:settings :retention setting] (when (= setting :source-days) 0))]
          :when (and days (not (flag job)))]
      [(+ (:finished job) (* 86400000 days)) folder flag])))

(defn next-expiry [job]
  (when-let [times (seq (map first (deadlines job)))]
    (apply min times)))

(defn expire! [dir job now]
  (reduce (fn [result [deadline folder flag]]
            (if (and (<= deadline now) (directory? dir))
              (do (remove-tree! (io/file dir folder))
                  (assoc result flag true))
              result))
          job (deadlines job)))
