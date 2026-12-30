(ns reviewer-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is run-tests successful?]]
            [agent-test]
            [config-test]
            [web-test]
            [runner-test]
            [jobs-test]
            [reviewer :as reviewer]))

(deftest comment-spacing
  (is (= ";; TODO: handle empty input"
         (reviewer/replacement ";;TODO: handle empty input")))
  (is (= " \t;; a;;b  " (reviewer/replacement " \t;;a;;b  "))))

(deftest ignored-lines
  (doseq [line ["" ";;" ";; TODO" ";TODO" ";;;TODO" ";;Привет" ";;123"
                "x ;;TODO" ";;TODO ```"]]
    (is (nil? (reviewer/replacement line)) (pr-str line))))

(deftest acceptance-patch
  (let [file {:filename "src/app.clj"
              :patch "@@ -10,3 +10,4 @@\n (ns app)\n-;; old\n+;; new\n+;;TODO: handle empty input\n (def retries 3)"}]
    (is (= {:commit_id "abc"
            :event "COMMENT"
            :body "Reviewlab suggestions"
            :comments [{:path "src/app.clj"
                        :line 12
                        :side "RIGHT"
                        :body "Add a space after the comment marker.\n\n```suggestion\n;; TODO: handle empty input\n```"}]}
           (reviewer/review "abc" (reviewer/suggestions file))))))

(deftest one-review-for-multiple-files
  (let [files [{:filename "a.clj" :patch "@@ -0,0 +1 @@\n+;;First"}
               {:filename "b.cljs" :patch "@@ -0,0 +1 @@\n+;;Second"}]
        review (reviewer/review "abc" (mapcat reviewer/suggestions files))]
    (is (= ["a.clj" "b.cljs"] (mapv :path (:comments review))))
    (is (nil? (reviewer/review "abc" [])))))

(deftest hunk-boundaries
  (let [patch (str "--- a/app.clj\n+++ b/app.clj\n"
                   "@@ -1,2 +1,4 @@\n ;;Context\n-;;Deleted\n+\n+++value\n+;;First\n"
                   "@@ -19 +21 @@ function\n-;;Old\n\\ No newline at end of file\n+;;Second")]
    (is (= [[2 ""] [3 "++value"] [4 ";;First"] [21 ";;Second"]]
           (reviewer/added-lines patch)))))

(deftest no-suggestions
  (doseq [patch ["" "@@ -1 +0,0 @@\n-;;Deleted" "@@ -1 +1 @@\n ;;Context"]]
    (is (= [] (reviewer/suggestions {:filename "app.clj" :patch patch})))))

(def url "https://github.com/example/my.repo-1/pull/42")
(def open-pr {:state "open" :head {:sha "abc"} :base {:sha "def"} :changed_files 101})

(deftest invalid-input-before-http
  (with-redefs [reviewer/send-request (fn [_] (is false "Unexpected HTTP request"))]
    (doseq [input [nil "" [url] "http://github.com/a/b/pull/1"
                   "https://user@github.com/a/b/pull/1" "https://github.com:443/a/b/pull/1"
                   "https://github.com//b/pull/1" "https://github.com/a//pull/1"
                   "https://github.com/a/../pull/1" "https://github.com/a/b/pull/0"
                   "https://github.com/a/b/pull/01" (str url "?q=1") (str url "#diff")]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"URL" (reviewer/fetch-pr input "token"))))
    (doseq [token [nil "" " \t"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"GITHUB_TOKEN" (reviewer/fetch-pr url token))))))

(deftest repository-review
  (is (= {:repository true :repo "org/app"} (reviewer/parse-target "https://github.com/org/app/")))
  (is (= (reviewer/parse-pr url) (reviewer/parse-target url)))
  (doseq [bad ["https://github.com/org/.." "https://github.com/org/app?ref=main"
               "https://user@github.com/org/app" "https://github.com/org/app/tree/main"]]
    (is (thrown? clojure.lang.ExceptionInfo (reviewer/parse-target bad))))
  (let [job {:repo "org/app" :head (apply str (repeat 40 "a")) :branch "main"
             :checks [{:name "lint" :findings [{:path "a.clj" :line 2 :column 12 :rule "unused-binding"}]}]}
        analysis (reviewer/analyze-repo job [["a.clj" 1 ";;Fix"] ["a.clj" 2 "(defn new [arg] 2)"]
                                             ["b.cljc" 1 ";;More"]] 2)
        ready (merge job analysis {:approved [0]})]
    (is (= [";; Fix" "(defn new [_arg] 2)"] (mapv :after (:suggestions analysis))))
    (is (= 1 (:skipped analysis)))
    (is (empty? (:suggestions (reviewer/analyze-repo job [] 50))))
    (with-redefs [reviewer/send-request (fn [_] (is false "Unexpected write"))]
      (doseq [invalid [(assoc ready :approved []) (assoc ready :preview "stale")]]
        (is (thrown? clojure.lang.ExceptionInfo (reviewer/create-pr! "token" invalid))))
      (doseq [change [{:branch "other"} {:head "moved"}]]
        (with-redefs [reviewer/fetch-repo (fn [& _] (merge job change))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"branch changed"
                                (reviewer/create-pr! "token" ready))))))))

(deftest read-all-files
  (let [root "https://api.github.com/repos/example/my.repo-1/pulls/42"
        first-page (mapv #(hash-map :filename (str % ".txt")) (range 100))
        last-file {:filename "app.clj" :patch "@@ -0,0 +1 @@\n+;;TODO"}
        requests (atom [])]
    (with-redefs [reviewer/send-request
                  (fn [request]
                    (is (= "GET" (.method request)))
                    (is (= ["Bearer token"] (.allValues (.headers request) "Authorization")))
                    (is (.isPresent (.timeout request)))
                    (swap! requests conj (str (.uri request)))
                    [200 (json/write-str (case (count @requests)
                                           1 open-pr
                                           2 (map #(assoc % :patch "ignored" :sha "unused") first-page)
                                           3 [(assoc last-file :blob_url "unused")]))])]
      (is (= {:head "abc" :base "def" :repo "example/my.repo-1" :path "/repos/example/my.repo-1/pulls/42"
                    :files (conj first-page last-file)}
             (reviewer/fetch-pr (str url "/") "token")))
      (is (= [root (str root "/files?per_page=100&page=1") (str root "/files?per_page=100&page=2")]
             @requests)))))

(deftest repositories
  (let [pages (atom [])
        names (mapv #(str "org/repo" %) (range 101))]
    (with-redefs [reviewer/send-request
                  (fn [req]
                    (swap! pages conj (str (.uri req)))
                    (let [page (if (= 1 (count @pages)) (take 100 names) (drop 100 names))]
                      [200 (json/write-str (map #(hash-map :full_name %) page))]))]
      (is (nil? (reviewer/repositories nil)))
      (is (empty? @pages))
      (is (= names (reviewer/repositories "token")))
      (is (= ["https://api.github.com/user/repos?sort=full_name&per_page=100&page=1"
              "https://api.github.com/user/repos?sort=full_name&per_page=100&page=2"] @pages)))))

(deftest page-boundaries
  (doseq [n [0 100 101]]
    (let [calls (atom 0)]
      (with-redefs [reviewer/send-request
                    (fn [_]
                      [200 (json/write-str (case (swap! calls inc)
                                             1 (assoc open-pr :changed_files n)
                                             2 (repeat 100 {:filename "file.txt"})
                                             3 []))])]
        (if (= n 101)
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"File count" (reviewer/fetch-pr url "token")))
          (is (= n (count (:files (reviewer/fetch-pr url "token"))))))
        (is (= ({0 1 100 2 101 3} n) @calls))))))

(deftest reject-pr-before-files
  (doseq [metadata [(assoc open-pr :state "closed") (assoc open-pr :changed_files 3001) (dissoc open-pr :head)]]
    (let [calls (atom 0)]
      (with-redefs [reviewer/send-request (fn [_] (swap! calls inc) [200 (json/write-str metadata)])]
        (is (thrown? clojure.lang.ExceptionInfo (reviewer/fetch-pr url "token")))
        (is (= 1 @calls))))))

(deftest analyze-changes
  (let [file {:filename "app.clj" :patch "@@ -0,0 +1 @@\n+;;Fix"}
        pr {:path "/pr" :head "abc" :base "def"
            :files [(assoc file :filename "readme.md") (assoc file :status "removed")
                    {:filename "missing.cljs"}]}
        files (mapv #(assoc file :filename %) ["a.cljc" "b.cljs" "c.clj" "d.clj" "e.clj" "f.clj"])
        existing (mapv #(assoc (first (reviewer/suggestions %)) :original_commit_id "abc" :original_line 1) files)
        pages (atom [])]
    (with-redefs [reviewer/send-request
                  (fn [req]
                    (swap! pages conj (.getQuery (.uri req)))
                    [200 (json/write-str (if (= 1 (count @pages))
                                           (repeat 100 (assoc (first existing) :side "LEFT"))
                                           [(second existing) (second existing)
                                            (assoc (first existing) :original_commit_id "old")]))])]
      (is (= {:suggestions [] :duplicate 0 :skipped 1}
             (dissoc (reviewer/analyze "token" pr 5) :preview)))
      (is (empty? @pages))
      (let [result (reviewer/analyze "token" (assoc pr :files (cons (first files) files)) 5)]
        (is (= ["a.cljc" "c.clj" "d.clj" "e.clj"] (mapv :path (:suggestions result))))
        (is (= 2 (:duplicate result)))
        (is (= 1 (:skipped result)))
        (is (= ["per_page=100&page=1" "per_page=100&page=2"] @pages))))
    (with-redefs [reviewer/send-request (fn [_] [200 (json/write-str existing)])]
      (let [selected [{:path "a.cljc" :line 1 :before ";;Fix" :after ";; Fix"}]]
        (is (= (set selected) (#'reviewer/existing-comments "token" "/pr" "abc" selected)))))
    (with-redefs [reviewer/send-request (fn [_] [200 (json/write-str (take 5 existing))])]
      (is (= {:suggestions [] :duplicate 5 :skipped 1}
             (dissoc (reviewer/analyze "token" (assoc pr :files files) 5) :preview))))))

(deftest lint-suggestions-only-for-matching-additions
  (let [pr {:head "abc" :base "def" :path "/pr"
            :files [{:filename "a.clj" :patch "@@ -1 +1,3 @@\n (defn old [arg] 1)\n+(defn new [arg] 2)\n+(defn other [x y] 3)"}]}
        hit {:rule "unused-binding" :path "a.clj" :line 2 :column 12 :message "Not replacement code"}
        analyze (fn [name finding]
                  (reviewer/analyze "token" (assoc pr :checks [{:name name :findings [finding]}]) 5))]
    (with-redefs [reviewer/send-request (fn [_] [200 "[]"])]
      (is (= [{:path "a.clj" :line 2 :before "(defn new [arg] 2)" :after "(defn new [_arg] 2)" :rule "unused-binding"}]
             (:suggestions (analyze "lint" hit))))
      (is (empty? (:suggestions (analyze "sast" hit))))
      (doseq [change [{:rule "other"} {:path "b.clj"} {:line 1} {:line 3 :column 14} {:column 13}]]
        (is (empty? (:suggestions (analyze "lint" (merge hit change)))))))))

(deftest publication-guards
  (let [pr {:path "/pr" :head "abc" :base "def"}
        result {:preview "id" :suggestions [{:path "app.clj" :line 1 :after ";; Fix"}]}
        posts (atom 0)]
    (with-redefs [reviewer/send-request (fn [_] (is false "Unexpected request"))]
      (is (thrown? clojure.lang.ExceptionInfo (reviewer/publish! "token" pr result "stale" [0])))
      (is (thrown? clojure.lang.ExceptionInfo (reviewer/publish! "token" pr (assoc result :suggestions []) "id" [0]))))
    (doseq [metadata [(assoc open-pr :state "closed") (assoc open-pr :head {:sha "new"})
                      (assoc open-pr :base {:sha "new"})]]
      (with-redefs [reviewer/send-request (fn [req] (is (= "GET" (.method req))) [200 (json/write-str metadata)])]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed" (reviewer/publish! "token" pr result "id" [0])))))
    (doseq [[status message] [[403 #"403 publishing review.*Pull requests: Read and write"]
                                  [422 #"^GitHub HTTP 422$"] [nil #"outcome unknown"]]]
      (reset! posts 0)
      (with-redefs [reviewer/send-request (fn [req]
                                            (if (= "GET" (.method req))
                                              [200 (json/write-str open-pr)]
                                              (do (swap! posts inc)
                                                  (if status [status "secret"]
                                                      (throw (java.net.http.HttpTimeoutException. "secret"))))))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo message (reviewer/publish! "token" pr result "id" [0])))
        (is (= 1 @posts))))))

(deftest github-publication-diagnostics
  (let [pr {:path "/repos/org/repo/pulls/7" :head "abc" :base "def"}
        result {:preview "id" :suggestions [{:path "app.clj" :line 1 :after ";; Fix"}]}]
    (doseq [[message expected] [["Resource not accessible by personal access token" #"personal access token.*Read and write"]
                                ["Resource not accessible by integration" #"GitHub App installation"]
                                ["You have exceeded a secondary rate limit. secret" #"rate limit reached"]]]
      (with-redefs [reviewer/send-request
                    (fn [req]
                      (if (= "GET" (.method req))
                        [200 (json/write-str open-pr)]
                        [403 (json/write-str {:message message :details "secret"})
                         {"x-github-request-id" ["ABCD:1234"] "x-ratelimit-remaining" ["42"]}]))]
        (let [reason (try (reviewer/publish! "token" pr result "id" [0])
                          (catch clojure.lang.ExceptionInfo e (::reviewer/reason (ex-data e))))]
          (is (re-find expected reason))
          (is (not (re-find #"secret" reason))))))))

(deftest safe-github-errors
  (doseq [[headers hint] [[{} "Check repository access and token permissions."]
                          [{"x-ratelimit-remaining" ["0"]} "GitHub rate limit reached. Wait before trying again."]
                          [{"retry-after" ["60"]} "GitHub rate limit reached. Wait before trying again."]
                          [{"x-github-sso" ["required; url=secret"]} "Authorize the token for the organization's SSO."]]]
    (with-redefs [reviewer/send-request (constantly [403 "secret" headers])]
      (is (= (str "GitHub HTTP 403 reading data. " hint)
             (try (reviewer/fetch-pr url "token")
                  (catch clojure.lang.ExceptionInfo e (::reviewer/reason (ex-data e))))))))
  (doseq [status [301 422]]
    (with-redefs [reviewer/send-request (fn [_] [status "secret"])]
      (is (= (str "GitHub HTTP " status)
             (try (reviewer/fetch-pr url "token")
                  (catch clojure.lang.ExceptionInfo e (::reviewer/reason (ex-data e)))))))))

(defn -main []
  (let [result (run-tests 'agent-test 'reviewer-test 'config-test 'web-test 'runner-test 'jobs-test)]
    (shutdown-agents)
    (when-not (successful? result) (System/exit 1))))
(ns reviewer-test)
