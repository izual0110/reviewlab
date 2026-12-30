(ns jobs-test
  (:require [ai :as ai]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is use-fixtures]]
            [config :as config]
            [clojure.data.json :as json]
            [reports :as reports]
            [review-contract :as contract]
            [jobs :as jobs]
            [reviewer :as reviewer]
            [runner :as runner])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *root* nil)

(use-fixtures :each
  (fn [test]
    (binding [*root* (.toFile (Files/createTempDirectory "reviewlab-queue" (make-array FileAttribute 0)))]
      (try (test)
           (finally (doseq [file (reverse (file-seq *root*))] (io/delete-file file)))))))

(defn- verify-fetch [format]
  (let [git! @#'jobs/git!
        source (io/file *root* (str "source-" format))
        dir (io/file *root* (str "job-" format))
        bundle (str *root* "/" format ".bundle")]
    (.mkdir source)
    (git! source nil ["init" "--quiet" "--template=" (str "--object-format=" format)])
    (spit (io/file source "app.clj") ";;TODO")
    (git! source nil ["add" "app.clj"])
    (git! source nil ["-c" "user.name=test" "-c" "user.email=test@example.org" "commit" "-qm" "test"])
    (let [head (git! source nil ["rev-parse" "HEAD"])
          job {:repo "org/repo" :number "7" :head head}]
      (with-redefs [jobs/git! (fn [target token args]
                                (if token
                                  (do
                                    (is (= ["https://github.com/org/repo.git" "refs/pull/7/head"] (take-last 2 args)))
                                    (git! target nil ["bundle" "unbundle" bundle])
                                    (spit (io/file target "FETCH_HEAD") (str head "\n")))
                                  (git! target nil args)))]
        (git! source nil ["bundle" "create" bundle "HEAD"])
        (jobs/fetch-source! dir "secret" job)
        (is (= [["app.clj" 1 ";;TODO"]] (#'jobs/repository-lines dir head)))
        (is (not (.exists (io/file dir "app.clj"))))
        (is (= "true" (git! dir nil ["rev-parse" "--is-bare-repository"])))
        (is (= head (git! dir nil ["rev-parse" "FETCH_HEAD"])))
        (is (not (.contains (slurp (io/file dir "config")) "secret")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Changed revision"
                              (jobs/fetch-source! (io/file *root* (str "changed-" format)) "secret"
                                              (assoc job :head (apply str (repeat (count head) "a"))))))))))

(deftest pinned-fetch
  (doseq [format ["sha1" "sha256"]] (verify-fetch format)))

(deftest fetch-diagnostics
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid PR head"
                        (jobs/fetch-source! (io/file *root* "invalid") "secret" {:head "abc"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"git rev-parse .exit 128.*Git command failed"
                        (#'jobs/git! *root* nil ["rev-parse" "--verify" "secret"])))
  (is (= "Check repository access and GitHub token Contents: read permission."
         (#'jobs/git-reason "remote: Authentication failed. Authorization: Basic secret"))))

(deftest report-lifetime
  (let [defaults (assoc (config/load-config) :workdir (str *root* "/work") :storage {:path (str *root* "/db")})
        id (str (random-uuid))
        dir (io/file (:workdir defaults) id)
        source (io/file dir "source")
        outside (io/file *root* "keep.txt")
        day 86400000
        now (System/currentTimeMillis)
        output (json/write-str {:results [{:path "./a.clj" :start {:line 2 :col 3}
                                           :check_id "reviewlab.debug-print"
                                           :extra {:message "Debug print" :severity "WARNING"}}]})]
    (.mkdirs source)
    (.mkdir (io/file dir "reports"))
    (spit outside "keep")
    (Files/createSymbolicLink (.toPath (io/file source "link")) (.toPath outside) (make-array FileAttribute 0))
    (with-open [db (config/open-db defaults)]
      (let [queue (jobs/start db defaults "secret")
            check (reports/store! dir {:name "sast" :status "failed" :output output :stderr "warning"})]
        (with-open [_worker (:worker queue)]
          (is (= [{:path "a.clj" :line 2 :column 3 :rule "reviewlab.debug-print"
                   :message "Debug print" :severity "warning"}] (:findings check)))
          (is (= "invalid report" (:status (reports/store! dir {:name "lint" :status "passed" :output "{"}))))
          (#'jobs/save! queue {:id id :created now :status "ready" :managed true :finished now
                              :settings {:retention {:source-days 1 :report-days 30}} :checks [check]})
          (is (not (contains? (first (jobs/history queue)) :expires-at)))
          (let [ahead (+ now day)]
            (swap! (:index queue) assoc-in [:entries id :summary :updated] ahead)
            (is (< ahead (:updated (#'jobs/save! queue (jobs/lookup queue id))))))
          (with-redefs [jobs/lookup (fn [& _] (is false "Read before expiry"))]
            (jobs/expire! queue (+ now day -1)))
          (is (.exists source))
          (jobs/expire! queue (+ now day))
          (is (not (.exists source)))
          (is (= "keep" (slurp outside)))
          (is (not (contains? check :stderr)))
          (is (= (str output "\n[stderr]\nwarning") (jobs/report queue id "sast")))
          (jobs/expire! queue (+ now (* 30 day)))
          (is (nil? (jobs/report queue id "sast")))
          (is (not (.exists (io/file dir "reports"))))
          (is (true? (:reports-expired (jobs/lookup queue id))))
          (with-redefs [jobs/lookup (fn [& _] (is false "Read after cleanup"))]
            (jobs/expire! queue (+ now (* 31 day))))
          (is (= [check] (:checks (jobs/lookup queue id)))))))))

(deftest legacy-history-index
  (let [defaults (assoc (config/load-config) :workdir (str *root* "/work") :storage {:path (str *root* "/db")})
        id (str (random-uuid))
        now (System/currentTimeMillis)
        job {:id id :created now :updated now :status "ready" :managed true :finished now
             :source-expired true :settings {:retention {:report-days 1}} :files [{:filename "private.clj"}]}]
    (.mkdirs (io/file (:workdir defaults) id "reports"))
    (with-open [db (config/open-db defaults)]
      (.put db (.getBytes (str "job/" id) "UTF-8") (.getBytes (pr-str job) "UTF-8"))
      (let [queue (jobs/start db defaults nil)]
        (.close (:worker queue))
        (is (= job (jobs/lookup queue id)))
        (is (some? (.get db (.getBytes (str "summary/" id) "UTF-8"))))))
    (with-open [db (config/open-db defaults)]
      (let [queue (with-redefs [reports/next-expiry (fn [_] (is false "Rebuilt an existing summary"))]
                    (jobs/start db defaults nil))]
        (with-open [_worker (:worker queue)]
          (is (= [(select-keys job [:id :created :updated :status])] (jobs/history queue)))
          (jobs/expire! queue (+ now 86400000))
          (is (:reports-expired (jobs/lookup queue id))))))))

(deftest paged-history
  (let [defaults (assoc (config/load-config) :workdir (str *root* "/work") :storage {:path (str *root* "/db")})
        save (fn [queue id] (#'jobs/save! queue {:id id :created 1 :status "ready"}))]
    (with-open [db (config/open-db defaults)]
      (let [queue (jobs/start db defaults nil)]
        (with-open [_worker (:worker queue)]
          (is (= 0 (:size (jobs/history-page queue {}))))
          (doseq [n (range 101)] (save queue (format "%03d" n)))
          (let [first-page (jobs/history-page queue {})
                second-page (jobs/history-page queue {:start (:older first-page)})
                last-page (jobs/history-page queue {:start (:older second-page)})
                known (mapv (fn [[_ job]] [(:id job) (:updated job)]) (:changes first-page))]
            (is (= [50 50 1] (mapv :size [first-page second-page last-page])))
            (is (= (map :id (jobs/history queue))
                   (map (comp :id second) (mapcat :changes [first-page second-page last-page]))))
            (is (nil? (:older last-page)))
            (is (= (:older first-page) (:newer last-page)))
            (is (nil? (:newer second-page)))
            (is (empty? (:changes (jobs/history-page queue {:known known}))))
            (let [updated (save queue "100")]
              (is (= [[0 updated]] (:changes (jobs/history-page queue {:known known})))))
            (save queue "101")
            (let [changes (:changes (jobs/history-page queue {:known known}))]
              (is (= "101" (:id (second (first changes)))))
              (is (= [2 1] (nth changes 2))))))))))

(deftest advisory-review
  (let [defaults (assoc (config/load-config) :analysis {} :storage {:path (str *root* "/db")})
        file {:filename "app.clj" :additions 1 :patch "@@ -1 +1,2 @@\n context\n+;;TODO"}
        pr {:repo "org/repo" :path "/repos/org/repo/pulls/7" :head "a" :base "b"
            :files [file (assoc file :filename "other.txt") (assoc file :status "removed")]}
        finding {:path "app.clj" :line 2 :message "Check this"}
        calls (atom 0)
        reply (atom {:output (json/write-str {:findings [finding]})})
        current (atom {:state "open" :head {:sha "a"} :base {:sha "b"}})]
    (with-open [db (config/open-db defaults)]
      (let [queue (jobs/start db defaults "github-secret")
            run (fn [id]
                  (#'jobs/process! queue {:id id :created 1})
                  (jobs/lookup queue id))]
        (with-open [_worker (:worker queue)]
          (with-redefs [reviewer/fetch-pr (fn [_ _] pr)
                        reviewer/get-json (fn [_ path] (if (= path (:path pr)) @current []))
                        ai/enabled? #{"org/repo"}
                        ai/configuration (fn [] {:base_url "https://example.org" :api_key "model-secret"
                                                 :model "test" :prompt "Review"})
                        runner/ai! (fn [_ _ input]
                                     (swap! calls inc)
                                     (let [body (String. ^bytes input "UTF-8")]
                                       (is (not (.contains body "github-secret")))
                                       (is (= [{:path "app.clj" :patch (:patch file)}]
                                              (:files (json/read-str body :key-fn keyword)))))
                                     @reply)]
            (let [job (run "ok")]
              (is (= {:status "passed" :findings [finding]} (:ai job)))
              (is (= 1 (count (:suggestions job))))
              (is (not (.contains (pr-str job) "secret")))
              (reset! reply {:status "timeout"})
              (let [failed (run "timeout")]
                (is (= "ready" (:status failed)))
                (is (= "timeout" (get-in failed [:ai :status])))
                (is (= (:preview job) (:preview failed)))))
            (with-redefs [ai/enabled? #{}] (is (nil? (:ai (run "disabled")))))
            (swap! current assoc-in [:base :sha] "changed")
            (is (= "failed" (:status (run "stale"))))
            (doseq [files [[] [(dissoc file :patch)] [(assoc file :patch (apply str (repeat 131072 "a")))]]]
              (is (= "skipped" (:status (ai/review! "token" (assoc pr :files files) {})))))
            (is (= 2 @calls))))))))

(deftest ai-report-validation
  (let [parse #(contract/report [{:path "a.clj" :patch "@@ -1 +1,2 @@\n context\n+code"}] %)
        finding {:path "a.clj" :line 2 :message "Problem"}]
    (is (= {:status "passed" :findings []} (parse "{\"findings\":[]}")))
    (doseq [text (concat ["{" "{\"findings\":[]} extra"]
                         (for [change [{:line 1} {:line 2.0} {:path "b.clj"} {:message " "} {:extra true}]]
                           (json/write-str {:findings [finding (merge finding change)]})))]
      (is (= "invalid report" (:status (parse text)))))))

(deftest restart-queue
  (let [defaults (assoc (config/load-config) :workdir (str *root* "/work") :storage {:path (str *root* "/db")})
        calls (atom [])]
    (with-open [db (config/open-db defaults)]

      (let [queue (jobs/start db defaults "secret")]
        (with-open [_worker (:worker queue)]
          (doseq [state ["running" "publishing" "queued"]]
            (#'jobs/save! queue {:id state :url "https://github.com/org/repo/pull/7" :repo "org/repo"
                                :status state :created 1})))))
    (with-redefs [reviewer/fetch-pr (fn [_ _] {:repo "org/repo" :files [] :head "abc" :base "def"})
                  jobs/fetch-source! (fn [_ _ _])
                  runner/check! (fn [_ label _]
                                  (swap! calls conj label)
                                  {:name label :status "unavailable"})]
      (with-open [db (config/open-db defaults)]
        (let [queue (jobs/start db defaults "secret")]
          (.close (:worker queue))
          (is (= "unknown" (:status (jobs/lookup queue "publishing"))))
          (is (= "failed" (:status (jobs/lookup queue "running"))))
          (is (= "ready" (:status (jobs/lookup queue "queued"))))
          (is (= ["tests" "lint" "sast" "dast"] @calls)))))
    (with-open [db (config/open-db defaults)]
      (let [queue (jobs/start db defaults "secret")]
        (with-open [_worker (:worker queue)]
          (is (= 3 (count (jobs/history queue))))
          (is (= 4 (count (:checks (jobs/lookup queue "queued")))))
          (is (not (.contains (pr-str (jobs/lookup queue "queued")) "secret"))))))))

(deftest publication-does-not-block-reports
  (let [defaults (assoc (config/load-config) :workdir (str *root* "/work") :storage {:path (str *root* "/db")})
        id (str (random-uuid))
        dir (io/file (:workdir defaults) id)
        started (promise)
        resume (promise)
        calls (atom 0)]
    (.mkdirs (io/file dir "reports"))
    (with-open [db (config/open-db defaults)]
      (let [queue (jobs/start db defaults "secret")]
        (with-open [_worker (:worker queue)]
          (#'jobs/save! queue {:id id :status "ready" :preview "v1" :suggestions [{}]
                              :managed true :finished (System/currentTimeMillis) :source-expired true
                              :settings {:retention {:report-days 1}}
                              :checks [(reports/store! dir {:name "tests" :status "passed" :output "ok"})]})
          (with-redefs [reviewer/fetch-pr (fn [_ _] {})
                        reviewer/analyze (fn [& _] {})
                        reviewer/publish! (fn [& _]
                                            (swap! calls inc)
                                            (deliver started true)
                                            (deref resume 5000 nil)
                                            1)]
            (let [publish #(jobs/approve! queue {:id id :preview "v1" :approved [0]})
                  result (future (publish))]
              (try
                (is (true? (deref started 2000 false)))
                (is (= "publishing" (:status (jobs/lookup queue id))))
                (is (= "ok" (deref (future (jobs/expire! queue Long/MAX_VALUE)
                                           (jobs/report queue id "tests")) 2000 :blocked)))
                (finally (deliver resume true)))
              (is (= "published" (:status @result)))
              (is (thrown? clojure.lang.ExceptionInfo (publish)))
              (is (= 1 @calls))
              (jobs/expire! queue Long/MAX_VALUE)
              (is (nil? (jobs/report queue id "tests"))))))))))

(deftest check-progress-writes
  (let [kinds [:tests :lint :sast :dast]
        job {:id "progress" :settings {:analysis (zipmap kinds (repeat {:enabled true}))}}
        writes (atom [])]
    (.mkdir (io/file *root* "work"))
    (with-redefs [jobs/fetch-source! (fn [& _])
                  runner/check! (fn [_ label _] {:name label :status "unavailable"})]
      (#'jobs/checks! {:workdir (io/file *root* "work")} nil job
                      (fn [& kvs] (swap! writes conj (apply hash-map kvs))))
      (is (= 7 (count @writes)))
      (is (= [0 1 2 3 4] (map count (keep :checks @writes))))
      (is (= (mapv name kinds) (mapv :name (last (keep :checks @writes))))))))

(deftest cleanup-after-fetch-error
  (let [job {:id "failed-fetch"}]
    (with-redefs [jobs/fetch-source! (fn [dir _ _]
                                       (.mkdir dir)
                                       (spit (io/file dir "partial") "data")
                                       (throw (java.io.IOException.)))]
      (is (thrown? java.io.IOException (#'jobs/checks! {:workdir *root*} nil job (fn [& _]))))
      (is (not (.exists (io/file *root* "failed-fetch/source")))))))

(deftest scanner-report-line-endings
  (doseq [[kind key] [["lint" :findings] ["sast" :results]]]
    (let [report (json/write-str {key []})]
      (doseq [ending ["" "\n" "\r\n"]]
        (is (= [] (#'reports/parse-findings kind (str report ending)))))
      (is (nil? (#'reports/parse-findings kind (str report "\n" report)))))))

(deftest truncated-scanner-output
  (.mkdir (io/file *root* "reports"))
  (let [check (reports/store! *root* {:name "lint" :status "passed" :truncated true
                                     :output (json/write-str {:findings []})})]
    (is (= "invalid report" (:status check)))
    (is (not (contains? check :findings)))))
