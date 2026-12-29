(ns jobs
  (:require [ai :as ai]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [config :as config]
            [reviewer :as reviewer]
            [reports :as reports]
            [runner :as runner])
  (:import [java.nio.charset StandardCharsets]
           [java.nio ByteBuffer]
           [java.util Base64]
           [java.util.concurrent Executors ExecutorService TimeUnit]
           [org.rocksdb RocksDB WriteBatch WriteOptions]))

(defn- bytes-of [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- index-entry [job]
  {:summary (select-keys job [:id :url :repo :created :updated :status :stage])
   :expires-at (reports/next-expiry job)})

(defn- order-key [{:keys [created id]}] [(or created 0) id])

(defn- add-entry [index {:keys [summary] :as entry}]
  (let [id (:id summary)]
    (cond-> (assoc-in index [:entries id] entry)
      (not (contains? (:entries index) id)) (update :order conj (order-key summary)))))

(defn- save! [{:keys [^RocksDB db index]} job]
  ;; Polling uses :updated as a version, even for writes in the same millisecond.
  (let [id (:id job)
        previous (get-in @index [:entries id :summary])
        updated (assoc job :updated (max (System/currentTimeMillis) (inc (or (:updated previous) 0))))
        entry (index-entry updated)]
    (with-open [opts (doto (WriteOptions.) (.setSync true))
                batch (WriteBatch.)]
      (.put batch (bytes-of (str "job/" id)) (bytes-of (pr-str updated)))
      (.put batch (bytes-of (str "summary/" id)) (bytes-of (pr-str entry)))
      (.write db opts batch))
    (when (or (not= (:stage previous) (:stage job)) (not= (:status previous) (:status job)))
      (log/logf (if (:error job) :error :info) "job=%s status=%s stage=%s"
                (:id job) (:status job) (or (:stage job) "-")))
    (swap! index add-entry entry)
    updated))

(defn lookup [{:keys [^RocksDB db index]} id]
  (when (contains? (:entries @index) id)
    (when-let [data (.get db (bytes-of (str "job/" id)))]
      (edn/read-string (String. ^bytes data StandardCharsets/UTF_8)))))

(defn history [{:keys [index]}]
  (let [{:keys [entries order]} @index]
    (map (fn [[_ id]] (:summary (entries id))) (rseq order))))

(defn history-page [{:keys [index]} {:keys [start known]}]
  (let [{:keys [entries order]} @index
        limit 50
        cursor (some-> (entries start) :summary order-key)]
    (when-not (and (or (nil? start) cursor)
                   (or (nil? known)
                       (and (vector? known) (<= (count known) limit)
                            (every? #(and (vector? %) (= 2 (count %)) (string? (first %))
                                          (or (nil? (second %)) (nat-int? (second %)))) known))))
      (throw (ex-info "Invalid history page." {::reviewer/reason "Invalid history page."})))
    (let [rows (if cursor (rsubseq order <= cursor) (rseq order))
          page (take limit rows)
          positions (zipmap known (range))
          newer (when cursor (take (inc limit) (subseq order > cursor)))]
      {:total (count order) :size (count page)
       :older (second (nth rows limit nil))
       :newer (when (> (count newer) limit) (second (nth newer (dec limit))))
       :changes (keep-indexed (fn [i [_ id]]
                                (let [job (:summary (entries id))
                                      old (positions [id (:updated job)])]
                                  (when (not= i old) [i (or old job)])))
                              page)})))

(defn report [{:keys [db defaults] :as queue} id name]
  (locking db
    (when-let [job (lookup queue id)]
      (reports/load-output (io/file (:workdir defaults) id) job name))))

(defn expire! [{:keys [db defaults index] :as queue} now]
  (doseq [[id {:keys [expires-at]}] (:entries @index)
          :when (and expires-at (<= expires-at now) (parse-uuid id))]
    (try
      (locking db
        ;; Publication may have started since the index snapshot.
        (when-not (#{"queued" "running" "publishing"} (get-in @index [:entries id :summary :status]))
          (let [job (lookup queue id)
                updated (reports/expire! (io/file (:workdir defaults) id) job now)]
            (when (not= job updated) (save! queue updated)))))
      (catch Exception e
        (log/errorf "job=%s cleanup failed: %s" id (.getName (class e)))))))

(defn- fetch-error [reason]
  (throw (ex-info reason {::reviewer/reason reason})))

(defn- git-reason [text]
  ;; Git stderr can contain credentials, URLs and untrusted remote output.
  (cond
    (re-find #"(?i)authentication failed|could not read username|repository not found|error: 40[134]" text)
    "Check repository access and GitHub token Contents: read permission."
    (re-find #"(?i)couldn't find remote ref" text) "Git ref not found."
    (re-find #"(?i)could not resolve host|failed to connect|connection timed out" text) "Cannot reach GitHub."
    (re-find #"(?i)certificate|SSL connect error" text) "TLS connection failed."
    (re-find #"(?i)no space left on device" text) "Disk full."
    (re-find #"(?i)permission denied" text) "Permission denied."
    (re-find #"(?i)object format|hash algorithm|object-format" text) "Git object format mismatch or unsupported Git version."
    :else "Git command failed."))

(defn- git! [dir token args]
  (let [builder (doto (ProcessBuilder. (into ["git" "-c" "core.hooksPath=/dev/null"] args))
                  (.directory dir))
        env (.environment builder)]
    (.clear env)
    (.putAll env {"PATH" "/usr/bin:/bin" "GIT_CONFIG_NOSYSTEM" "1" "GIT_CONFIG_GLOBAL" "/dev/null"
                  "GIT_ALLOW_PROTOCOL" "https" "GIT_TERMINAL_PROMPT" "0"})
    (when token
      ;; Only the fetch process gets credentials. Never store them in the remote URL or .git/config.
      (.putAll env {"GIT_CONFIG_COUNT" "1" "GIT_CONFIG_KEY_0" "http.https://github.com/.extraHeader"
                    "GIT_CONFIG_VALUE_0" (str "Authorization: Basic "
                                              (.encodeToString (Base64/getEncoder) (bytes-of (str "x-access-token:" token))))}))
    (let [step (str "git " (if token "fetch" (first args)))

          p (try (.start builder)
                 (catch java.io.IOException _ (fetch-error (str step ": cannot start Git. Check PATH and workdir."))))
          grep? (= "grep" (first args))
          output (when grep?
                   (future
                     (with-open [in (.getInputStream p)]
                       (let [data (.readNBytes in 8388609)]
                         (.transferTo in (java.io.OutputStream/nullOutputStream))
                         data))))
          error (future
                  (with-open [in (.getErrorStream p)]
                    (let [prefix (.readNBytes in 8192)]
                      (.transferTo in (java.io.OutputStream/nullOutputStream))
                      (String. prefix StandardCharsets/UTF_8))))]
      (try
        (.close (.getOutputStream p))
        (when-not (.waitFor p 120 TimeUnit/SECONDS)
          (fetch-error (str step ": timed out after 120 s.")))
        (when-not (or (zero? (.exitValue p)) (and grep? (= 1 (.exitValue p))))
          (fetch-error (str step " (exit " (.exitValue p) "): " (git-reason (deref error 1000 "")))))
        (if grep?
          (let [^bytes data @output]
            (when (> (alength data) 8388608) (fetch-error "Repository matches exceed 8 MiB."))
            (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap data))))
          (str/trim (slurp (.getInputStream p))))
        (finally
          (when (.isAlive p)
            (with-open [children (.descendants p)]
              (doseq [child (iterator-seq (.iterator children))] (.destroyForcibly child)))
            (.destroyForcibly p)))))))

(defn fetch-source! [dir token {:keys [repo number head repository branch]}]
  (when-not (and (string? head) (re-matches #"[0-9a-f]{40}|[0-9a-f]{64}" head))
    (fetch-error "Invalid PR head: expected a full SHA-1 or SHA-256 commit ID."))
  (when-not (.mkdir dir)
    (fetch-error "Cannot create source directory in workdir."))
  (git! dir nil ["init" "--bare" "--quiet" "--template=" (if (= 64 (count head)) "--object-format=sha256" "--object-format=sha1")])
  (git! dir token ["-c" "http.followRedirects=false" "fetch" "--quiet" "--no-tags" "--depth=1"
                   (str "https://github.com/" repo ".git")
                   (if repository (str "refs/heads/" branch) (str "refs/pull/" number "/head"))])
  (when-not (= head (git! dir nil ["rev-parse" "FETCH_HEAD"]))
    (throw (ex-info "Changed revision." {::reviewer/reason "Revision changed. Queue a new review."}))))

(defn- repository-lines [source head]
  ;; NUL separates the path and line number, including for paths containing newlines.
  (let [text (git! source nil ["grep" "-I" "-n" "-z" "--no-textconv" "-E"
                               "^[[:blank:]]*(;;[A-Za-z]|\\(defn-?[[:blank:]])"
                               head "--" "*.clj" "*.cljs" "*.cljc"])]
    (for [[_ path line code] (re-seq #"\G[^:]+:([^\x00]+)\x00([0-9]+)\x00([^\n]*)\n" text)]
      [path (parse-long line) (str/replace-first code #"\r$" "")])))

(defn- checks! [defaults token job record!]
  (let [dir (io/file (:workdir defaults) (:id job))
        source (io/file dir "source")
        settings (:settings job)
        spec (assoc (:execution settings) :profiles (:profiles defaults) :head (:head job) :job-id (:id job))]
    (when-not (and (.mkdir dir) (.mkdir (io/file dir "reports")))
      (fetch-error "Cannot create job or reports directory in workdir."))
    (record! :managed true)
    (try
      (fetch-source! source token job)
      (loop [checks [], [kind & more] [:tests :lint :sast :dast]]
        (if kind
          (let [label (name kind)
                result (if (get-in settings [:analysis kind :enabled])
                         (do (record! :checks checks :stage (str "Running " label))
                             (reports/store! dir (runner/check! source label spec)))
                         {:name label :status "disabled"})]
            (log/logf (if (#{"passed" "disabled"} (:status result)) :info :warn)
                      "job=%s check=%s status=%s duration-ms=%s"
                      (:id job) label (:status result) (or (:duration result) "-"))
            (recur (conj checks result) more))
          (record! :checks checks)))
      (when (:repository job) (repository-lines source (:head job)))
      (finally
        (reports/remove-tree! source)
        (record! :source-expired true)))))

(defn- process! [{:keys [db defaults token] :as queue} job]
  (let [progress (atom job)
        record! (fn [& kvs] (reset! progress (save! queue (apply assoc @progress kvs))))]
    (try
      (record! :status "running" :stage (if (:repository job) "Loading repository" "Loading pull request"))
      (let [pr (if (:repository job) (reviewer/fetch-repo (:repo job) token) (reviewer/fetch-pr (:url job) token))
            settings (select-keys (config/for-repo db defaults (:repo pr))
                                  [:analysis :execution :retention :review])
            fetch? (or (:repository job) (some :enabled (vals (:analysis settings))))
            limit (get-in settings [:review :max-suggestions])]
        (record! :head (:head pr) :base (:base pr) :branch (:branch pr) :settings settings :checks []
                 :stage (cond (:repository job) "Fetching repository" fetch? "Fetching PR" :else "Preparing suggestions")
                 :files (when-not (:repository job)
                          (mapv #(select-keys % [:filename :status :additions :deletions]) (:files pr))))
        (let [lines (when fetch? (checks! defaults token @progress record!))
              ai? (and (not (:repository job)) (ai/enabled? (:repo pr)))
              _ (when ai?
                  (record! :stage "AI review")
                  (record! :ai (ai/review! token pr (:execution settings))))
              _ (when (or fetch? ai?) (record! :stage "Preparing suggestions"))
              analysis (if (:repository job)
                         (reviewer/analyze-repo @progress lines limit)
                         (reviewer/analyze token (assoc pr :checks (:checks @progress)) limit))]
          (save! queue (merge @progress analysis {:status "ready" :stage nil :finished (System/currentTimeMillis)}))))
      (catch Exception e
        (log/errorf "job=%s stage=%s analysis failed: %s" (:id job) (:stage @progress) (.getName (class e)))
        (record! :status "failed" :finished (System/currentTimeMillis)
                 :error (or (::reviewer/reason (ex-data e)) (str (:stage @progress) " failed.")))))))

(defn- submit! [{:keys [^ExecutorService worker] :as queue} job]
  (.execute worker ^Runnable #(process! queue job))
  job)

(defn enqueue! [{:keys [token worker] :as queue} url]
  (let [target (reviewer/parse-target url)]
    (when (str/blank? token)
      (throw (ex-info "Missing token." {::reviewer/reason "GITHUB_TOKEN is required."})))
    (locking worker
      (submit! queue (save! queue (assoc (select-keys target [:repo :number :repository]) :url url
                                        :id (str (random-uuid)) :status "queued" :created (System/currentTimeMillis)))))))

(defn start [^RocksDB db defaults token]
  (let [index (atom {:entries {} :order (sorted-set)})]
    (with-open [it (.newIterator db)]
      (.seek it (bytes-of "job/"))
      (while (and (.isValid it) (str/starts-with? (String. (.key it) StandardCharsets/UTF_8) "job/"))
        (let [id (subs (String. (.key it) StandardCharsets/UTF_8) 4)
              key (bytes-of (str "summary/" id))
              entry (if-let [data (.get db key)]
                      (edn/read-string (String. ^bytes data StandardCharsets/UTF_8))
                      ;; Backfill old databases incrementally; interrupted upgrades can resume.
                      (let [entry (index-entry (edn/read-string (String. (.value it) StandardCharsets/UTF_8)))]
                        (.put db key (bytes-of (pr-str entry)))
                        entry))]
          (swap! index add-entry entry))
        (.next it))
      (.status it))
    (let [worker (Executors/newSingleThreadScheduledExecutor)
          queue {:db db :index index :defaults defaults :token token :worker worker
                 :publication-lock (Object.)}]
      (doseq [{:keys [id status]} (reverse (history queue))]
        (case status
          ("queued" "running" "waiting")
          (let [job (lookup queue id)]
            (if (and (= "queued" status) (not (:head job)) (not (get-in job [:settings :local]))
                     (not (contains? job :run-local)))
              (submit! queue job)
              (do
                (when (and (= "running" status) (:managed job) (parse-uuid id))
                  (apply runner/cleanup! (map #(str "reviewlab-" id "-" %) ["tests" "lint" "sast" "dast"])))
                (save! queue (assoc job :status "failed" :finished (System/currentTimeMillis)
                                    :stage nil :error "Analysis interrupted. Queue a new review.")))))
          "publishing" (save! queue (assoc (lookup queue id) :status "unknown"))
          nil))
      (.scheduleWithFixedDelay worker ^Runnable #(expire! queue (System/currentTimeMillis)) 0 1 TimeUnit/HOURS)
      queue)))

(defn- begin-publication! [{:keys [db] :as queue} {:keys [id preview approved action] :or {action "comment"}}]
  (locking db
    (let [job (assoc (lookup queue id) :approved approved)]
      (when-not (and (= "ready" (:status job)) (string? preview) (= preview (:preview job)))
        (throw (ex-info "Invalid approval." {::reviewer/reason "This review is not ready or the preview changed."})))
      (when-not (= action (if (:repository job) "create-pr" "comment"))
        (throw (ex-info "Invalid action." {::reviewer/reason "Confirm the correct publication action."})))
      (when-not (and (vector? approved) (seq approved)
                     (every? #(and (nat-int? %) (< % (count (:suggestions job)))) approved)
                     (apply < approved))
        (throw (ex-info "Invalid selection." {::reviewer/reason "Select suggestions from the current preview."})))
      (log/infof "job=%s repo=%s publishing %d suggestions" id (:repo job) (count approved))
      (save! queue (assoc job :status "publishing")))))

(defn approve! [{:keys [db token publication-lock] :as queue} {:keys [preview approved] :as approval}]
  (locking publication-lock
    (let [job (begin-publication! queue approval)
          result (try
                   (if (:repository job)
                     (assoc job :status "published" :published (count approved)
                            :pull-url (reviewer/create-pr! token job))
                     (let [pr (reviewer/fetch-pr (:url job) token)
                           analysis (reviewer/analyze token (assoc pr :checks (:checks job))
                                                      (get-in job [:settings :review :max-suggestions] 5))]
                       (assoc job :status "published" :published (reviewer/publish! token pr analysis preview approved))))
                   (catch Exception e
                     (if (::reviewer/unknown (ex-data e))
                       (assoc job :status "unknown")
                       (assoc job :status "failed" :error (or (::reviewer/reason (ex-data e)) "Cannot publish review.")))))]
      (locking db (save! queue result)))))
