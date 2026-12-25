(ns reviewer-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is run-tests successful?]]
            [config-test]
            [web-test]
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
    (doseq [args [[] [url url] ["http://github.com/a/b/pull/1"]
                  ["https://user@github.com/a/b/pull/1"] ["https://github.com:443/a/b/pull/1"]
                  ["https://github.com//b/pull/1"] ["https://github.com/a//pull/1"]
                  ["https://github.com/a/../pull/1"] ["https://github.com/a/b/pull/0"]
                  ["https://github.com/a/b/pull/01"] [(str url "?q=1")] [(str url "#diff")]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"URL" (reviewer/fetch-pr args "token"))))
    (doseq [token [nil "" " \t"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"GITHUB_TOKEN" (reviewer/fetch-pr [url] token))))))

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
                    [200 (json/write-str (case (count @requests) 1 open-pr 2 first-page 3 [last-file]))])]
      (is (= {:head "abc" :base "def" :files (conj first-page last-file)}
             (reviewer/fetch-pr [(str url "/")] "token")))
      (is (= [root (str root "/files?per_page=100&page=1") (str root "/files?per_page=100&page=2")]
             @requests)))))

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
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"File count" (reviewer/fetch-pr [url] "token")))
          (is (= (str "files=" n "\n") (with-out-str (is (zero? (reviewer/run [url] "token")))))))
        (is (= ({0 1 100 2 101 3} n) @calls))))))

(deftest reject-pr-before-files
  (doseq [metadata [(assoc open-pr :state "closed") (assoc open-pr :changed_files 3001) (dissoc open-pr :head)]]
    (let [calls (atom 0)]
      (with-redefs [reviewer/send-request (fn [_] (swap! calls inc) [200 (json/write-str metadata)])]
        (is (thrown? clojure.lang.ExceptionInfo (reviewer/fetch-pr [url] "token")))
        (is (= 1 @calls))))))

(deftest safe-cli-errors
  (doseq [status [301 403 422 200 nil]]
    (let [calls (atom 0)
          err (java.io.StringWriter.)]
      (with-redefs [reviewer/send-request (fn [_]
                                            (swap! calls inc)
                                            (if status [status "secret"] (throw (java.io.IOException. "secret"))))]
        (binding [*err* err]
          (is (= "" (with-out-str (is (= 1 (reviewer/run [url] "secret")))))))
        (is (= 1 @calls))
        (is (re-find #"published=0 duplicate=0 skipped=0" (str err)))
        (is (not (re-find #"secret" (str err))))))))

(defn -main []
  (when-not (successful? (run-tests 'reviewer-test 'config-test 'web-test))
    (System/exit 1)))
(ns reviewer-test)
