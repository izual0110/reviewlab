(ns reviewer
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import [java.net URI URLEncoder]
           [java.nio ByteBuffer]
           [java.util Base64 HexFormat]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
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

(defn- unused-bindings [checks]
  (set (for [check checks :when (= "lint" (:name check))
             {:keys [rule path line column]} (:findings check)
             :when (= "unused-binding" rule)]
         [path line column])))

(defn- findings [unused lines]
  (for [[filename line text] lines
        :let [spacing (replacement text)
              ;; Only rename a single simple argument at the exact column reported by clj-kondo.
              [_ prefix arg rest] (re-matches #"([ \t]*\(defn-?\s+[\w!?-]+\s+\[)([a-zA-Z][\w!?-]*)(\].*)" text)
              rename (and arg (not (str/includes? text "```"))
                          (contains? unused [filename line (inc (count prefix))]))]
        :when (or spacing rename)]
    (cond-> {:path filename :line line :before text :after (or spacing (str prefix "_" arg rest))}
      rename (assoc :rule "unused-binding"))))

(defn- file-findings [unused {:keys [filename patch]}]
  (findings unused (map (fn [[line text]] [filename line text]) (added-lines patch))))

(defn- inline-comment [{:keys [path line after rule]}]
  {:path path :line line :side "RIGHT"
   :body (str (if (= "unused-binding" rule)
                "Mark the unused argument with an underscore."
                "Add a space after the comment marker.")
              "\n\n```suggestion\n" after "\n```")})

(defn suggestions [file]
  (map inline-comment (file-findings #{} file)))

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
    [(.statusCode response) (.body response) (.map (.headers response))]))

(defn- fail [reason]
  (throw (ex-info reason {::reason reason})))

(defn- request [token path]
  (-> (HttpRequest/newBuilder (URI/create (str "https://api.github.com" path)))
      (.timeout (Duration/ofSeconds 30))
      (.header "Accept" "application/vnd.github+json")
      (.header "Authorization" (str "Bearer " token))))

(defn- forbidden-hint [publish? body headers]
  ;; Match known errors only. GitHub messages and SSO URLs can contain private data.
  (let [message (try (get (json/read-str body) "message") (catch Exception _ nil))]
    (cond
      (or (= "0" (first (get headers "x-ratelimit-remaining"))) (get headers "retry-after")
          (and (string? message) (re-find #"(?i)rate limit" message)))
      "GitHub rate limit reached. Wait before trying again."
      (some-> (get headers "x-github-sso") first (str/starts-with? "required"))
      "Authorize the token for the organization's SSO."
      (= message "Resource not accessible by personal access token")
      (str "GitHub denied access to this personal access token. Check repository selection and "
           (if publish? "Pull requests: Read and write." "read permissions."))
      (= message "Resource not accessible by integration")
      "Check the GitHub App installation, repository access and Pull requests permissions."
      publish? "Check token access to the base repository and Pull requests: Read and write."
      :else "Check repository access and token permissions.")))

(defn- check-response [^HttpRequest req [status body headers]]
  (when-not (= 200 status)
    (let [publish? (= "POST" (.method req))
          reason (str "GitHub HTTP " status
                      (when (= 403 status)
                        (str (if publish? " publishing review. " " reading data. ")
                             (forbidden-hint publish? body headers))))]
      (log/warnf "%s %s: %s request-id=%s rate-remaining=%s"
                 (.method req) (.getPath (.uri req)) reason
                 (or (first (get headers "x-github-request-id")) "-")
                 (or (first (get headers "x-ratelimit-remaining")) "-"))
      (fail reason)))
  body)

(defn- get-json [token path]
  (let [req (.build (request token path))]
    (json/read-str (check-response req (send-request req)) :key-fn keyword)))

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
      (fail "Expected a GitHub repository or pull request URL."))
    {:repo (str owner "/" repo) :number number :path (str "/repos/" owner "/" repo "/pulls/" number)}))

(defn parse-target [url]
  (if-let [[_ owner repo] (and (string? url)
                               (re-matches #"https://github\.com/([A-Za-z0-9-]+)/([A-Za-z0-9_.-]+)/?" url))]
    (do (when (#{"." ".."} repo) (fail "Invalid repository URL."))
        {:repo (str owner "/" repo) :repository true})
    (parse-pr url)))

(defn fetch-repo [repo token]
  (when (str/blank? token) (fail "GITHUB_TOKEN is required."))
  (let [path (str "/repos/" repo)
        branch (:default_branch (get-json token path))]
    (when (str/blank? branch) (fail "Repository has no default branch."))
    (let [ref (URLEncoder/encode ^String branch StandardCharsets/UTF_8)
          commit (get-json token (str path "/commits/" ref))
          tree (get-in commit [:commit :tree :sha])]
      (when-not (every? #(and (string? %) (re-matches #"[0-9a-f]{40}|[0-9a-f]{64}" %)) [(:sha commit) tree])
        (fail "Invalid repository revision."))
      {:repo repo :path path :branch branch :head (:sha commit) :tree tree})))

(defn eligible? [{:keys [filename status]}]
  (and (not= "removed" status) (re-find #"\.clj[sc]?$" filename)))

(defn fetch-pr [url token]
  (let [{:keys [repo path]} (parse-pr url)]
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
            files (into [] (comp (mapcat #(get-json token (str path "/files?per_page=100&page=" %)))
                                 (map #(select-keys % (cond-> [:filename :status :additions :deletions]
                                                        (eligible? %) (conj :patch)))))
                        (range 1 (inc pages)))]
        (when-not (= changed_files (count files))
          (fail "File count changed. Run again."))
        {:head (:sha head) :base (:sha base) :files files :path path :repo repo}))))

(defn- existing-comments [token path head selected]
  (let [candidates (into {} (map (juxt inline-comment identity)) selected)]
    (loop [page 1, seen #{}]
      (let [rows (get-json token (str path "/comments?per_page=100&page=" page))
            matches (into seen (keep (fn [{:keys [original_commit_id original_line path side body]}]
                                       (when (= head original_commit_id)
                                         (get candidates {:path path :line original_line :side side :body body})))
                                     rows))]
        (if (= 100 (count rows)) (recur (inc page) matches) matches)))))

(defn- preview-id [fields]
  (let [data (.getBytes (json/write-str fields) StandardCharsets/UTF_8)]
    (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") data))))

(defn analyze-repo [{:keys [repo branch head checks]} lines limit]
  (let [all (findings (unused-bindings checks) lines)
        selected (vec (take limit all))]
    {:suggestions selected :skipped (- (count all) (count selected))
     :preview (preview-id [repo branch head selected])}))

(defn analyze [token {:keys [path head base files checks]} limit]
  (let [unused (unused-bindings checks)
        eligible (filter eligible? files)
        missing (count (filter #(str/blank? (:patch %)) eligible))
        all (mapcat #(file-findings unused %) (remove #(str/blank? (:patch %)) eligible))
        unique (distinct all)
        selected (take limit unique)
        seen (if (seq selected) (existing-comments token path head selected) #{})
        pending (filterv (complement seen) selected)]
    {:suggestions pending
     :preview (preview-id [path head base pending])
     :duplicate (+ (- (count all) (count unique)) (- (count selected) (count pending)))
     :skipped (+ missing (- (count unique) (count selected)))}))

(defn- create! [token path payload]
  (let [req (-> (request token path)
                (.header "Content-Type" "application/json")
                (.POST (HttpRequest$BodyPublishers/ofString (json/write-str payload)))
                (.build))
        [status body] (try (send-request req) (catch Exception _ nil))]
    (cond
      (= 201 status) (try (json/read-str body :key-fn keyword) (catch Exception _ nil))
      (= 403 status) (fail "GitHub denied the write. Check Contents and Pull requests: Read and write.")
      (and status (<= 400 status 499)) (fail (str "GitHub HTTP " status " creating pull request."))
      :else (throw (ex-info "Publication outcome unknown." {::unknown true})))))

(defn- fixed-file [token root {:keys [path mode sha size]} fixes]
  (when-not (and (#{"100644" "100755"} mode) (nat-int? size) (<= size 1048576))
    (fail "Expected a regular source file of at most 1 MiB."))
  (let [blob (get-json token (str root "/git/blobs/" sha))]
    (when-not (and (= sha (:sha blob)) (= "base64" (:encoding blob))) (fail "Invalid GitHub blob."))
    (let [data (.decode (Base64/getDecoder) (str/replace (:content blob) #"[\r\n]" ""))
          text (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap data)))
          lines (str/split text #"\n" -1)]
      (when-not (= size (alength data)) (fail "Incomplete source file."))
      {:path path :mode mode :type "blob"
       :content (str/join "\n"
                          (reduce (fn [rows {:keys [line before after]}]
                                    (let [i (dec line) original (get rows i)]
                                      (cond
                                        (= original before) (assoc rows i after)
                                        (= original (str before "\r")) (assoc rows i (str after "\r"))
                                        :else (fail "Source changed. Queue a new review."))))
                                  lines fixes))})))

(defn- checked-repo [token {:keys [repo branch head]}]
  (let [current (fetch-repo repo token)]
    (when-not (and (= head (:head current)) (= branch (:branch current)))
      (fail "Default branch changed. Queue a new review."))
    current))

(defn- create-tree! [token {:keys [path tree]} selected]
  (let [listing (get-json token (str path "/git/trees/" tree "?recursive=1"))
        groups (group-by :path selected)
        files (filter #(contains? groups (:path %)) (:tree listing))]
    (when (or (:truncated listing) (not= (set (keys groups)) (set (map :path files))))
      (fail "Incomplete repository tree. Cannot create a pull request."))
    (when (> (reduce + (map #(or (:size %) 0) files)) 8388608)
      (fail "Selected source files exceed 8 MiB."))
    (let [changes (mapv #(fixed-file token path % (groups (:path %))) files)
          sha (:sha (create! token (str path "/git/trees") {:base_tree tree :tree changes}))]
      (when (or (str/blank? sha) (= tree sha)) (fail "No new tree created."))
      sha)))

(defn create-pr! [token {:keys [repo branch head suggestions approved preview id] :as job}]
  (when-not (and (seq approved) (= preview (preview-id [repo branch head suggestions])))
    (fail "Suggestions changed. Queue a new review."))
  (let [{:keys [path] :as current} (checked-repo token job)
        topic (str "reviewlab/" id)
        ref (str "refs/heads/" topic)
        title "Apply selected Reviewlab fixes"
        tree (create-tree! token current (mapv suggestions approved))
        commit (:sha (create! token (str path "/git/commits") {:message title :tree tree :parents [head]}))]
    (when (str/blank? commit) (fail "No commit created."))
    (checked-repo token job)
    (let [created (create! token (str path "/git/refs") {:ref ref :sha commit})]
      (when-not (and (= ref (:ref created)) (= commit (get-in created [:object :sha])))
        (throw (ex-info "Branch creation outcome unknown." {::unknown true}))))
    (let [pr (try (create! token (str path "/pulls")
                           {:title title :base branch :head topic :body (str "Reviewed fixes: " (count approved) ".")})
                  (catch clojure.lang.ExceptionInfo e
                    (if (::unknown (ex-data e)) (throw e)
                        (fail (str (::reason (ex-data e)) " Branch created: " topic ".")))))]
      (when-not (pos-int? (:number pr)) (throw (ex-info "PR outcome unknown." {::unknown true})))
      (str "https://github.com/" repo "/pull/" (:number pr)))))

(defn verify-pr! [token {:keys [path head base]}]
  (let [current (get-json token path)]
    (when-not (and (= "open" (:state current)) (= head (get-in current [:head :sha]))
                   (= base (get-in current [:base :sha])))
      (fail "Pull request changed. Analyze it again."))))

(defn publish! [token {:keys [path head] :as pr} {:keys [suggestions preview]} confirmation approved]
  (when-not (and (seq suggestions) (seq approved) (= preview confirmation))
    (fail "Suggestions changed. Analyze the pull request again."))
  (verify-pr! token pr)
  (let [payload (review head (map inline-comment (mapv suggestions approved)))
        post (-> (request token (str path "/reviews"))
                 (.header "Content-Type" "application/json")
                 (.POST (HttpRequest$BodyPublishers/ofString (json/write-str payload)))
                 (.build))
        response (try (send-request post)
                      (catch Exception _
                        (throw (ex-info "Publication outcome unknown." {::unknown true}))))]
    (check-response post response)
    (count approved)))

;; Intentional review sample: missing space, unused argument and debug print.
(comment
  (defn review-example [value]
    (println "DEBUG" "review sample")))
