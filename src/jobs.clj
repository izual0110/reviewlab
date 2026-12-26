(ns jobs
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [config :as config]
            [reviewer :as reviewer]
            [reports :as reports]
            [runner :as runner])
  (:import [java.lang ProcessBuilder$Redirect]
           [java.nio.charset StandardCharsets]
           [java.util Base64]
           [java.util.concurrent Executors ExecutorService TimeUnit]
           [org.rocksdb RocksDB WriteOptions]))

(defn- bytes-of [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- save! [{:keys [^RocksDB db index]} job]
  (let [updated (assoc job :updated (System/currentTimeMillis))]
    (with-open [opts (doto (WriteOptions.) (.setSync true))]
      (.put db opts (bytes-of (str "job/" (:id job))) (bytes-of (pr-str updated))))
    (swap! index assoc (:id job) (select-keys updated [:id :url :repo :created :updated :status :stage]))
    updated))

(defn lookup [{:keys [^RocksDB db index]} id]
  (when (contains? @index id)
    (when-let [data (.get db (bytes-of (str "job/" id)))]
      (edn/read-string (String. ^bytes data StandardCharsets/UTF_8)))))

(defn history [{:keys [index]}]
  (sort-by :created > (vals @index)))

(defn report [{:keys [db defaults] :as queue} id name]
  (locking db
    (when-let [job (lookup queue id)]
      (reports/load-output (io/file (:workdir defaults) id) job name))))

(defn expire! [{:keys [db defaults] :as queue} now]
  (doseq [{:keys [id status]} (history queue)
          :when (and (parse-uuid id) (not (#{"queued" "running" "publishing"} status)))]
    (try
      (locking db
        (let [job (lookup queue id)
              updated (reports/expire! (io/file (:workdir defaults) id) job now)]
          (when (not= job updated) (save! queue updated))))
      (catch Exception _
        (binding [*out* *err*] (println "Cleanup failed for job" id))))))

(defn- git! [dir token args]
  (let [builder (doto (ProcessBuilder. (into ["git" "-c" "core.hooksPath=/dev/null"] args))
                  (.directory dir)
                  (.redirectError ProcessBuilder$Redirect/DISCARD))
        env (.environment builder)]
    (.clear env)
    (.putAll env {"PATH" "/usr/bin:/bin" "GIT_CONFIG_NOSYSTEM" "1" "GIT_CONFIG_GLOBAL" "/dev/null"
                  "GIT_ALLOW_PROTOCOL" "https" "GIT_TERMINAL_PROMPT" "0"})
    (when token
      ;; Only the fetch process gets credentials. Never store them in the remote URL or .git/config.
      (.putAll env {"GIT_CONFIG_COUNT" "1" "GIT_CONFIG_KEY_0" "http.https://github.com/.extraHeader"
                    "GIT_CONFIG_VALUE_0" (str "Authorization: Basic "
                                              (.encodeToString (Base64/getEncoder) (bytes-of (str "x-access-token:" token))))}))
    (let [p (.start builder)]
      (try
        (.close (.getOutputStream p))
        (when-not (and (.waitFor p 120 TimeUnit/SECONDS) (zero? (.exitValue p)))
          (throw (ex-info "Checkout failed." {})))
        (str/trim (slurp (.getInputStream p)))
        (finally
          (when (.isAlive p)
            (with-open [children (.descendants p)]
              (doseq [child (iterator-seq (.iterator children))] (.destroyForcibly child)))
            (.destroyForcibly p)))))))

(defn checkout! [dir token {:keys [repo number head]}]
  (when-not (and (re-matches #"[0-9a-f]{40}" head) (.mkdir dir))
    (throw (ex-info "Cannot create checkout." {})))
  (git! dir nil ["init" "--quiet" "--template="])
  (git! dir token ["-c" "http.followRedirects=false" "fetch" "--quiet" "--no-tags" "--depth=1"
                   (str "https://github.com/" repo ".git") (str "refs/pull/" number "/head")])
  (when-not (= head (git! dir nil ["rev-parse" "FETCH_HEAD"]))
    (throw (ex-info "Changed revision." {::reviewer/reason "PR head changed. Queue a new review."})))
  (git! dir nil ["checkout" "--quiet" "--detach" head]))

(defn- checks! [defaults token job record!]
  (let [dir (io/file (:workdir defaults) (:id job))
        source (io/file dir "source")
        settings (:settings job)
        spec (assoc (:execution settings) :worker (:worker defaults))]
    (record! :stage "Checking out PR")
    (when-not (and (.mkdir dir) (.mkdir (io/file dir "reports")))
      (throw (ex-info "Cannot create job directory." {})))
    (record! :managed true)
    (checkout! source token job)
    (reduce (fn [checks kind]
              (let [label (name kind)
                    result (if (get-in settings [:analysis kind :enabled])
                             (do (record! :stage (str "Running " label))
                                 (reports/store! dir (runner/check! source label spec)))
                             {:name label :status "disabled"})
                    updated (conj checks result)]
                (record! :checks updated)
                updated))
            [] [:tests :lint :sast :dast])))

(defn- process! [{:keys [db defaults token] :as queue} job]
  (let [progress (atom job)
        record! (fn [& kvs] (reset! progress (save! queue (apply assoc @progress kvs))))]
    (try
      (record! :status "running" :stage "Loading pull request")
      (let [pr (reviewer/fetch-pr [(:url job)] token)
            local? (= :local (:worker defaults))
            settings (or (:settings job)
                         (assoc (select-keys (config/for-repo db defaults (:repo pr))
                                             [:analysis :execution :retention :review]) :local local?))
            enabled? (some :enabled (vals (:analysis settings)))]
        (when (and (:head job) (or (not= (:head job) (:head pr)) (not= (:base job) (:base pr))
                                   (not= local? (:local settings))))
          (throw (ex-info "Changed job." {::reviewer/reason "PR or execution mode changed. Queue a new review."})))
        (record! :head (:head pr) :base (:base pr) :settings settings :checks []
                 :files (mapv #(select-keys % [:filename :status :additions :deletions]) (:files pr)))
        (if (and local? enabled? (not (boolean? (:run-local job))))
          (record! :status "waiting" :stage "Waiting for local execution confirmation")
          (do
            (when (and enabled? (not (false? (:run-local job))))
              (checks! defaults token @progress record!))
            (record! :stage "Preparing suggestions")
            (let [analysis (reviewer/analyze token (assoc pr :checks (:checks @progress))
                                             (get-in settings [:review :max-suggestions]))]
              (save! queue (merge @progress analysis {:status "ready" :stage nil :finished (System/currentTimeMillis)}))))))
      (catch Exception e
        (record! :status "failed" :finished (System/currentTimeMillis) :error (or (::reviewer/reason (ex-data e))
                                            (str (:stage @progress) " failed.")))))))

(defn- submit! [{:keys [^ExecutorService worker] :as queue} job]
  (.execute worker ^Runnable #(process! queue job))
  job)

(defn enqueue! [{:keys [token worker] :as queue} url]
  (let [target (reviewer/parse-pr url)]
    (when (str/blank? token)
      (throw (ex-info "Missing token." {::reviewer/reason "GITHUB_TOKEN is required."})))
    (locking worker
      (submit! queue (save! queue (assoc (select-keys target [:repo :number]) :url url
                                        :id (str (random-uuid)) :status "queued" :created (System/currentTimeMillis)))))))

(defn resume! [{:keys [worker] :as queue} id head run]
  (locking worker
    (let [job (lookup queue id)]
      (when-not (and (= "waiting" (:status job)) (string? head) (= head (:head job)) (boolean? run))
        (throw (ex-info "Invalid confirmation." {::reviewer/reason "This revision is not waiting for confirmation."})))
      (submit! queue (save! queue (assoc job :status "queued" :stage nil :run-local run))))))

(defn start [^RocksDB db defaults token]
  (let [index (atom {})]
    (with-open [it (.newIterator db)]
      (.seek it (bytes-of "job/"))
      (while (and (.isValid it) (str/starts-with? (String. (.key it) StandardCharsets/UTF_8) "job/"))
        (let [job (edn/read-string (String. (.value it) StandardCharsets/UTF_8))]
          (swap! index assoc (:id job) (select-keys job [:id :url :repo :created :updated :status :stage])))
        (.next it))
      (.status it))
    (let [worker (Executors/newSingleThreadScheduledExecutor)
          queue {:db db :index index :defaults defaults :token token :worker worker}]
      (doseq [{:keys [id status]} (reverse (history queue))]
        (case status
          "queued" (submit! queue (lookup queue id))
          "running" (save! queue (assoc (lookup queue id) :status "failed" :finished (System/currentTimeMillis)
                                       :error "Analysis interrupted. Queue a new review."))
          "publishing" (save! queue (assoc (lookup queue id) :status "unknown"))
          nil))
      (.scheduleWithFixedDelay worker ^Runnable #(expire! queue (System/currentTimeMillis)) 0 1 TimeUnit/HOURS)
      queue)))

(defn approve! [{:keys [db token] :as queue} id preview]
  (locking db
    (let [job (lookup queue id)]
      (when-not (and (= "ready" (:status job)) (seq (:suggestions job)) (= preview (:preview job)))
        (throw (ex-info "Invalid approval." {::reviewer/reason "This review is not ready or the preview changed."})))
      (save! queue (assoc job :status "publishing"))
      (let [result (try
                     (let [pr (reviewer/fetch-pr [(:url job)] token)
                           analysis (reviewer/analyze token (assoc pr :checks (:checks job))
                                                                                 (get-in job [:settings :review :max-suggestions] 5))]
                       (assoc job :status "published" :published (reviewer/publish! token pr analysis preview)))
                     (catch Exception e
                       (if (::reviewer/unknown (ex-data e))
                         (assoc job :status "unknown")
                         (assoc job :status "failed" :error (or (::reviewer/reason (ex-data e)) "Cannot publish review.")))))]
        (save! queue result)))))
