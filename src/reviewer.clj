(ns reviewer
  (:gen-class)
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse$BodyHandlers]
           [java.time Duration]))

(defn replacement [line]
  (when (and (re-find #"^[ \t]*;;[A-Za-z]" line)
             (not (str/includes? line "```")))
    (str/replace-first line ";;" ";; ")))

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

(defn suggestions [{:keys [filename patch]}]
  (for [[line text] (added-lines patch)
        :let [fix (replacement text)]
        :when fix]
    {:path filename
     :line line
     :side "RIGHT"
     :body (str "Add a space after the comment marker.\n\n```suggestion\n" fix "\n```")}))

(defn review [sha comments]
  (when (seq comments)
    {:commit_id sha
     :event "COMMENT"
     :body "Reviewlab suggestions"
     :comments (vec comments)}))

(def ^:private client
  (delay (-> (HttpClient/newBuilder)
             (.connectTimeout (Duration/ofSeconds 10))
             (.followRedirects HttpClient$Redirect/NEVER)
             (.build))))

(defn send-request [request]
  (let [response (.send ^HttpClient @client request (HttpResponse$BodyHandlers/ofString))]
    [(.statusCode response) (.body response)]))

(defn- fail [reason]
  (throw (ex-info reason {::reason reason})))

(defn- get-json [token path]
  (let [request (-> (HttpRequest/newBuilder (URI/create (str "https://api.github.com" path)))
                    (.timeout (Duration/ofSeconds 30))
                    (.header "Accept" "application/vnd.github+json")
                    (.header "Authorization" (str "Bearer " token))
                    (.build))
        [status body] (send-request request)]
    (when-not (= 200 status)
      (fail (str "GitHub HTTP " status)))
    (json/read-str body :key-fn keyword)))

(defn fetch-pr [args token]
  (let [[_ owner repo number]
        (when (= 1 (count args))
          (re-matches #"https://github\.com/([A-Za-z0-9-]+)/([A-Za-z0-9_.-]+)/pull/([1-9][0-9]*)/?" (first args)))]
    (when (or (nil? owner) (#{"." ".."} repo))
      (fail "Expected one GitHub pull request URL."))
    (when (str/blank? token)
      (fail "GITHUB_TOKEN is required."))
    (let [path (str "/repos/" owner "/" repo "/pulls/" number)
          {:keys [state head base changed_files]} (get-json token path)]
      (when-not (= "open" state)
        (fail "Pull request is not open."))
      (when-not (and (nat-int? changed_files)
                     (not (str/blank? (:sha head)))
                     (not (str/blank? (:sha base))))
        (fail "Invalid pull request metadata."))
      (when (> changed_files 3000)
        (fail "Pull request exceeds 3000 files."))
      (let [pages (quot (+ changed_files 99) 100)
            files (into [] (mapcat #(get-json token (str path "/files?per_page=100&page=" %)))
                        (range 1 (inc pages)))]
        (when-not (= changed_files (count files))
          (fail "File count changed. Run again."))
        {:head (:sha head) :base (:sha base) :files files}))))

(defn run [args token]
  (try
    (let [{:keys [files]} (fetch-pr args token)]
      (println (str "files=" (count files)))
      0)
    (catch Exception e
      (binding [*out* *err*]
        (println "published=0 duplicate=0 skipped=0" (or (::reason (ex-data e)) "GitHub request failed.")))
      1)))

(defn -main [& args]
  (System/exit (run args (System/getenv "GITHUB_TOKEN"))))
