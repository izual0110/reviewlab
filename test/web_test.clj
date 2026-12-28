(ns web-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [config :as config]
            [jobs :as jobs]
            [runner :as runner]
            [reviewer :as reviewer]
            [web :as web])
  (:import [com.sun.net.httpserver HttpServer]
           [java.net InetAddress URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Duration]))

(defn- request [client url path origin body]
  (let [builder (-> (HttpRequest/newBuilder (URI/create (str url path)))
                    (.timeout (Duration/ofSeconds 5)))]
    (when body
      (doto builder
        (.header "Content-Type" "application/json")
        (.header "Origin" origin)
        (.POST (HttpRequest$BodyPublishers/ofString (json/write-str body)))))
    (let [res (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))]
      [(.statusCode res) (if body (json/read-str (.body res) :key-fn keyword) (.body res))])))

(defn- request-json [req]
  (let [out (java.io.ByteArrayOutputStream.)]
    (.subscribe (.get (.bodyPublisher req))
                (reify java.util.concurrent.Flow$Subscriber
                  (onSubscribe [_ sub] (.request sub Long/MAX_VALUE))
                  (onNext [_ buffer] (.write (java.nio.channels.Channels/newChannel out) buffer))
                  (onError [_ e] (throw e))
                  (onComplete [_])))
    (json/read-str (.toString out "UTF-8") :key-fn keyword)))

(defn- await-job [post id]
  (loop [attempts 100]
    (let [[_ job] (post "/api/job" {:id id})]
      (if (and (pos? attempts) (#{"queued" "running"} (:status job)))
        (do (Thread/sleep 20) (recur (dec attempts)))
        job))))

(deftest reject-wildcard-listeners
  (doseq [host ["0.0.0.0" "::"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"specific web listener"
                          (web/start {:web {:host host}} nil 0)))))

(deftest repository-to-pull-request
  (let [root (.toFile (Files/createTempDirectory "reviewlab-repo" (make-array FileAttribute 0)))
        defaults (assoc (config/load-config) :workdir (str root "/work") :storage {:path (str root "/db")})
        {:keys [url] :as app} (web/start defaults "secret" 0)
        head (apply str (repeat 40 "a"))
        tree (apply str (repeat 40 "b"))
        bytes (.getBytes ";;First\r\n;;Next\r\n" "UTF-8")
        writes (atom [])]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (with-redefs [jobs/fetch-source! (fn [dir _ job]
                                           (is (= [true "main" head] ((juxt :repository :branch :head) job)))
                                           (.mkdir dir))
                      jobs/repository-lines (fn [_ _] [["app.clj" 1 ";;First"] ["app.clj" 2 ";;Next"]])
                      runner/check! (fn [_ label _] {:name label :status "unavailable"})
                      reviewer/send-request
                      (fn [req]
                        (let [path (.getPath (.uri req))
                              post? (= "POST" (.method req))
                              body (when post? (request-json req))]
                          (when post? (swap! writes conj [path body]))
                          [(if post? 201 200)
                           (json/write-str
                            (condp = path
                              "/repos/org/app" {:default_branch "main"}
                              "/repos/org/app/commits/main" {:sha head :commit {:tree {:sha tree}}}
                              (str "/repos/org/app/git/trees/" tree)
                              {:tree [{:path "app.clj" :mode "100755" :size (alength bytes) :sha "blob"}]}
                              "/repos/org/app/git/blobs/blob"
                              {:encoding "base64" :sha "blob" :content (.encodeToString (java.util.Base64/getEncoder) bytes)}
                              "/repos/org/app/git/trees" {:sha "new-tree"}
                              "/repos/org/app/git/commits" {:sha "new-commit"}
                              "/repos/org/app/git/refs" {:ref (:ref body) :object {:sha "new-commit"}}
                              "/repos/org/app/pulls" {:number 42}))]))]
          (let [post #(request client url %1 url %2)
                [status {:keys [id]}] (post "/api/queue" {:url "https://github.com/org/app"})
                job (await-job post id)
                approval {:id id :preview (:preview job) :approved [1] :action "create-pr"}]
            (is (= 202 status))
            (is (= "ready" (:status job)))
            (is (= 2 (count (:suggestions job))))
            (is (not (.exists (io/file (:workdir defaults) id "source"))))
            (is (= 400 (first (post "/api/approve" (assoc approval :approved [])))))
            (is (= 400 (first (post "/api/approve" (dissoc approval :action)))))
            (is (empty? @writes))
            (is (= {:status "published" :published 1 :pull-url "https://github.com/org/app/pull/42"}
                   (select-keys (second (post "/api/approve" approval)) [:status :published :pull-url])))
            (is (= 400 (first (post "/api/approve" approval))))
            (is (= 4 (count @writes)))
            (let [[tree-body commit ref pr] (map second @writes)]
              (is (= {:base_tree tree :tree [{:path "app.clj" :type "blob" :mode "100755"
                                              :content ";;First\r\n;; Next\r\n"}]} tree-body))
              (is (= [[head] "new-tree"] ((juxt :parents :tree) commit)))
              (is (= {:ref (str "refs/heads/reviewlab/" id) :sha "new-commit"} ref))
              (is (= ["main" (str "reviewlab/" id)] ((juxt :base :head) pr)))))))
      (finally
        (web/stop app)
        (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(deftest docker-ui
  (let [root (.toFile (Files/createTempDirectory "reviewlab-web" (make-array FileAttribute 0)))
        defaults (assoc (config/web-config (config/load-config) {}) :workdir (str root "/work") :storage {:path (str root "/db")})
        legacy {:id (str (random-uuid)) :created 1 :status "waiting" :head "abc"
                :settings {:local true :retention {:source-days 1}}}
        _ (with-open [db (config/open-db defaults)]
            (.put db (.getBytes (str "job/" (:id legacy)) "UTF-8") (.getBytes (pr-str legacy) "UTF-8")))
        {:keys [url] :as app} (web/start defaults "secret" 0)
        repo {:repo "org/repo"}
        original (assoc (select-keys defaults [:analysis :execution :retention :review])
                        :profiles ["clojure"])]
    (try
      (let [address (.getAddress (.getAddress ^HttpServer (:server app)))
            host (get-in defaults [:web :host])]
        (is (= (InetAddress/getByName host) address)))
      (with-open [client (HttpClient/newHttpClient)]
        (let [post #(request client url %1 url %2)]
          (is (= 404 (first (post "/api/run" {:id (:id legacy) :head "abc" :run true}))))
          (is (= "failed" (:status (second (post "/api/job" {:id (:id legacy)})))))
          (let [[status page] (post "/api/queue" {:start nil})
                [position summary] (first (:changes page))]
            (is (= [200 1 1 0 (:id legacy)] [status (:total page) (:size page) position (:id summary)]))
            (is (= [200 (assoc page :changes [])]
                   (post "/api/queue" {:start nil :known [[(:id summary) (:updated summary)]]}))))
          (doseq [invalid [{:start "missing"} {:start nil :known [1]} {:start nil :known (repeat 51 ["id" 1])}]]
            (is (= 400 (first (post "/api/queue" invalid)))))
          (doseq [path ["/" "/style.css" "/app.js"]]
            (let [[status content] (request client url path nil nil)]
              (is (= 200 status))
              (is (seq content))))
          (is (= 404 (first (request client url "/config.edn" nil nil))))
          (is (= 403 (first (request client url "/api/repos" "https://example.com" {}))))
          (with-redefs [reviewer/send-request (constantly [200 "[]"])]
            (is (= [200 {:repos [] :github true}] (post "/api/repos" {}))))
          (is (= 403 (first (request client url "/api/settings" "https://example.com" repo))))
          (is (= 400 (first (post "/api/settings" {:repo "org/.."}))))
          (is (= 400 (first (post "/api/settings" (assoc repo :settings {:token "secret"})))))
          (is (= [200 original] (post "/api/settings" repo)))
          (let [updated (assoc-in original [:review :max-suggestions] 2)]
            (is (= [200 updated] (post "/api/settings" (assoc repo :settings (dissoc updated :profiles)))))
            (is (= [200 updated] (post "/api/settings" repo)))
            (with-redefs [jobs/history (constantly [{:repo "org/older"}])
                          reviewer/send-request (constantly [200 "[{\"full_name\":\"Org/Repo\"},{\"full_name\":\"a/new\"}]"])]
              (is (= [200 {:repos ["a/new" "org/older" "Org/Repo"] :github true}] (post "/api/repos" {}))))
            (with-redefs [reviewer/send-request (constantly [403 "denied"])]
              (is (= [200 {:repos ["org/repo"] :github false}] (post "/api/repos" {}))))
            (is (= [200 original] (post "/api/settings" (assoc repo :settings {})))))
          (let [input {:url "https://github.com/org/repo/pull/7"}
                file {:filename "app.clj" :patch "@@ -0,0 +1,3 @@\n+;;Fix\n+(defn foo [arg] 2)\n+;;Next" :status "added" :additions 3 :deletions 0}
                root "/repos/org/repo/pulls/7"
                payload (atom nil)
                calls (atom [])]
            (is (= 200 (first (post "/api/settings" (assoc repo :settings {:review {:max-suggestions 2}
                                                                              :analysis {:sast {:enabled false} :dast {:enabled false}}})))))
            (is (= 400 (first (post "/api/queue" {:url "not a PR"}))))
            (is (= 404 (first (post "/api/job" {:id "missing"}))))
            (is (= 403 (first (request client url "/api/approve" "https://example.com" {}))))
            (with-redefs [jobs/fetch-source! (fn [dir _ _] (.mkdir dir))
                          runner/check! (fn [_ label _]
                                          {:name label :status "passed"
                                           :output (if (= label "lint")
                                                     (str (json/write-str
                                                           {:findings [{:type "unused-binding" :row 2 :col 12
                                                                        :filename "./app.clj" :level "warning"
                                                                        :message "Unused binding arg"}]}) "\n")
                                                     "ok")})
                          reviewer/send-request
                          (fn [req]
                            (let [path (.getPath (.uri req))]
                              (swap! calls conj [(.method req) path])
                              (condp = path
                                root [200 (json/write-str {:head {:sha "abc"} :base {:sha "def"}
                                                          :changed_files 1 :state "open"})]
                                (str root "/files") [200 (json/write-str [file])]
                                (str root "/comments") [200 "[]"]
                                (str root "/reviews")
                                (do (reset! payload (request-json req)) [200 "{}"]))))]
              (let [[status {:keys [id]}] (post "/api/queue" input)
                    result (await-job post id)
                    approval {:id id :preview (:preview result) :approved [1]}]
                (is (= 202 status))
                (is (= "ready" (:status result)))
                (is (not (.exists (io/file (:workdir defaults) id "source"))))
                (is (= {:report-days 30} (get-in result [:settings :retention])))
                (is (= (:execution defaults) (get-in result [:settings :execution])))
                (is (not-any? :output (:checks result)))
                (is (= [200 {:output "ok"}] (post "/api/report" {:id id :name "tests"})))
                (is (= 404 (first (post "/api/report" {:id id :name "../source"}))))
                (is (= 404 (first (post "/api/report" {:id ".." :name "tests"}))))
                (is (= ["passed" "passed" "disabled" "disabled"] (mapv :status (:checks result))))
                (is (= id (:id (first (:jobs (second (post "/api/queue" {})))))))
                (is (= {:head "abc" :base "def" :files [(dissoc file :patch)] :skipped 1 :duplicate 0
                        :suggestions [{:path "app.clj" :line 1 :before ";;Fix" :after ";; Fix"}
                                      {:path "app.clj" :line 2 :rule "unused-binding" :before "(defn foo [arg] 2)"
                                       :after "(defn foo [_arg] 2)"}]}
                       (select-keys result [:head :base :files :skipped :duplicate :suggestions])))
                (is (every? #(= "GET" (first %)) @calls))
                (is (= 400 (first (post "/api/approve" (assoc approval :action "create-pr")))))
                (is (= 400 (first (post "/api/approve" (assoc approval :preview "stale")))))
                (is (= 400 (first (post "/api/approve" (dissoc approval :approved)))))
                (doseq [invalid [[] [1 1] [1 0] [-1] [2] [0.5] ["1"] true]]
                  (is (= 400 (first (post "/api/approve" (assoc approval :approved invalid))))))
                (is (nil? @payload))
                (is (= {:status "published" :published 1 :approved [1]}
                       (select-keys (second (post "/api/approve" approval)) [:status :published :approved])))
                (is (= 400 (first (post "/api/approve" approval))))
                (is (= "COMMENT" (:event @payload)))
                (is (= 1 (count (:comments @payload))))
                (is (= {:path "app.clj" :line 2 :side "RIGHT"
                        :body "Mark the unused argument with an underscore.\n\n```suggestion\n(defn foo [_arg] 2)\n```"}
                       (first (:comments @payload))))
                (is (= [["GET" root] ["POST" (str root "/reviews")]] (take-last 2 @calls)))
                (is (= 1 (count (filter #(= "POST" (first %)) @calls))))))
            (with-redefs [reviewer/send-request (fn [_] [403 "secret"])]
              (let [job (await-job post (:id (second (post "/api/queue" input))))]
                (is (= "failed" (:status job)))
                (is (= "GitHub HTTP 403 reading data. Check repository access and token permissions." (:error job))))))))
      (finally
        (web/stop app)
        (doseq [file (reverse (file-seq root))] (io/delete-file file))))))
(ns web-test)
