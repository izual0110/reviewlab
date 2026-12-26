(ns reviewer
  (:gen-class)
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
                      [java.nio.charset StandardCharsets]
                      [java.security MessageDigest]
                      [java.util HexFormat]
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

(defn- findings [unused {:keys [filename patch]}]
  (for [[line text] (added-lines patch)
        :let [spacing (replacement text)
              ;; Only rename a single simple argument at the exact column reported by clj-kondo.
              [_ prefix arg rest] (re-matches #"([ \t]*\(defn-?\s+[\w!?-]+\s+\[)([a-zA-Z][\w!?-]*)(\].*)" text)
              rename (and arg (not (str/includes? text "```"))
                          (contains? unused [filename line (inc (count prefix))]))]
        :when (or spacing rename)]
    (cond-> {:path filename :line line :before text :after (or spacing (str prefix "_" arg rest))}
      rename (assoc :rule "unused-binding"))))

(defn- inline-comment [{:keys [path line after rule]}]
  {:path path :line line :side "RIGHT"
   :body (str (if (= "unused-binding" rule)
                "Mark the unused argument with an underscore."
                "Add a space after the comment marker.")
              "\n\n```suggestion\n" after "\n```")})

(defn suggestions [file]
  (map inline-comment (findings #{} file)))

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

(defn- request [token path]
  (-> (HttpRequest/newBuilder (URI/create (str "https://api.github.com" path)))
      (.timeout (Duration/ofSeconds 30))
      (.header "Accept" "application/vnd.github+json")
      (.header "Authorization" (str "Bearer " token))))

(defn- get-json [token path]
  (let [[status body] (send-request (.build (request token path)))]
    (when-not (= 200 status)
      (fail (str "GitHub HTTP " status)))
    (json/read-str body :key-fn keyword)))

(defn repositories [token]
  (when-not (str/blank? token)
    (loop [page 1, repos []]
      (let [rows (get-json token (str "/user/repos?sort=full_name&per_page=100&page=" page))
            names (into repos (map :full_name) rows)]
        (if (= 100 (count rows)) (recur (inc page) names) names)))))

(defn parse-pr [url]
  (let [[_ owner repo number]
        (when (string? url)
          (re-matches #"https://github\.com/([A-Za-z0-9-]+)/([A-Za-z0-9_.-]+)/pull/([1-9][0-9]*)/?" url))]
    (when (or (nil? owner) (#{"." ".."} repo))
      (fail "Expected one GitHub pull request URL."))
    {:repo (str owner "/" repo) :number number :path (str "/repos/" owner "/" repo "/pulls/" number)}))

(defn fetch-pr [args token]
  (let [{:keys [repo path]} (parse-pr (when (= 1 (count args)) (first args)))]
    (when (str/blank? token)
      (fail "GITHUB_TOKEN is required."))
    (let [{:keys [state head base changed_files]} (get-json token path)]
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
        {:head (:sha head) :base (:sha base) :files files :path path :repo repo}))))

(defn- existing-comments [token path head]
  (loop [page 1, seen #{}]
    (let [rows (get-json token (str path "/comments?per_page=100&page=" page))
          matches (into seen (for [{:keys [original_commit_id original_line path side body]} rows
                                   :when (= head original_commit_id)]
                               {:path path :line original_line :side side :body body}))]
      (if (= 100 (count rows)) (recur (inc page) matches) matches))))

(defn analyze [token {:keys [path head base files checks]} limit]
  (let [unused (set (for [check checks :when (= "lint" (:name check))
                          {:keys [rule path line column]} (:findings check)
                          :when (= "unused-binding" rule)]
                      [path line column]))
        eligible (filter #(and (not= "removed" (:status %))
                               (re-find #"\.clj[sc]?$" (:filename %))) files)
        missing (count (filter #(str/blank? (:patch %)) eligible))
        all (mapcat #(findings unused %) (remove #(str/blank? (:patch %)) eligible))
        unique (distinct all)
        selected (take limit unique)
        seen (when (seq selected) (existing-comments token path head))
        pending (filterv #(not (contains? seen (inline-comment %))) selected)
        ;; Bind confirmation to the exact PR revision and displayed changes.
        data (.getBytes (json/write-str [path head base pending]) StandardCharsets/UTF_8)]
    {:suggestions pending
     :preview (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") data))
     :duplicate (+ (- (count all) (count unique)) (- (count selected) (count pending)))
     :skipped (+ missing (- (count unique) (count selected)))}))

(defn publish! [token {:keys [path head base]} {:keys [suggestions preview]} confirmation]
  (when-not (and (seq suggestions) (= preview confirmation))
    (fail "Suggestions changed. Analyze the pull request again."))
  (let [current (get-json token path)]
    (when-not (and (= "open" (:state current)) (= head (get-in current [:head :sha]))
                   (= base (get-in current [:base :sha])))
      (fail "Pull request changed. Analyze it again.")))
  (let [payload (review head (map inline-comment suggestions))
        post (-> (request token (str path "/reviews"))
                 (.header "Content-Type" "application/json")
                 (.POST (HttpRequest$BodyPublishers/ofString (json/write-str payload)))
                 (.build))
        [status] (try (send-request post)
                      (catch Exception _
                        (throw (ex-info "Publication outcome unknown." {::unknown true}))))]
    (when-not (= 200 status) (fail (str "GitHub HTTP " status)))
    (count suggestions)))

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
