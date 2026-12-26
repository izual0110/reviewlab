(ns jobs-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is use-fixtures]]
            [config :as config]
            [clojure.data.json :as json]
            [reports :as reports]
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

(defn- verify-checkout [format]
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
                                    (spit (io/file target ".git/FETCH_HEAD") (str head "\n")))
                                  (git! target nil args)))]
        (git! source nil ["bundle" "create" bundle "HEAD"])
        (jobs/checkout! dir "secret" job)
        (is (= ";;TODO" (slurp (io/file dir "app.clj"))))
        (is (= head (git! dir nil ["rev-parse" "HEAD"])))
        (is (not (.contains (slurp (io/file dir ".git/config")) "secret")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Changed revision"
                              (jobs/checkout! (io/file *root* (str "changed-" format)) "secret"
                                              (assoc job :head (apply str (repeat (count head) "a"))))))))))

(deftest pinned-checkout
  (doseq [format ["sha1" "sha256"]] (verify-checkout format)))

(deftest checkout-diagnostics
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid PR head"
                        (jobs/checkout! (io/file *root* "invalid") "secret" {:head "abc"})))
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
            check (reports/store! dir {:name "sast" :status "failed" :output output})]
        (with-open [_worker (:worker queue)]
          (is (= [{:path "a.clj" :line 2 :column 3 :rule "reviewlab.debug-print"
                   :message "Debug print" :severity "warning"}] (:findings check)))
          (is (= "invalid report" (:status (reports/store! dir {:name "lint" :status "passed" :output "{"}))))
          (#'jobs/save! queue {:id id :created now :status "ready" :managed true :finished now
                              :settings (select-keys defaults [:retention]) :checks [check]})
          (jobs/expire! queue (+ now day -1))
          (is (.exists source))
          (jobs/expire! queue (+ now day))
          (is (not (.exists source)))
          (is (= "keep" (slurp outside)))
          (is (= output (jobs/report queue id "sast")))
          (jobs/expire! queue (+ now (* 30 day)))
          (is (nil? (jobs/report queue id "sast")))
          (is (not (.exists (io/file dir "reports"))))
          (is (true? (:reports-expired (jobs/lookup queue id))))
          (is (= [check] (:checks (jobs/lookup queue id)))))))))

(deftest restart-queue
  (let [defaults (assoc (config/load-config) :worker ["clojure" "-M:worker"] :workdir (str *root* "/work") :storage {:path (str *root* "/db")})
        calls (atom [])]
    (with-open [db (config/open-db defaults)]
      (config/save! db "org/repo" {:analysis {:sast {:enabled true} :dast {:enabled true}}})
      (let [queue (jobs/start db defaults "secret")]
        (with-open [_worker (:worker queue)]
          (doseq [state ["running" "publishing" "queued"]]
            (#'jobs/save! queue {:id state :url "https://github.com/org/repo/pull/7" :repo "org/repo"
                                :status state :created 1})))))
    (with-redefs [reviewer/fetch-pr (fn [_ _] {:repo "org/repo" :files [] :head "abc" :base "def"})
                  jobs/checkout! (fn [_ _ _])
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
(ns jobs-test)