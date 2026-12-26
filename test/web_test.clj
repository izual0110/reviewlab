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

(deftest local-ui
  (let [root (.toFile (Files/createTempDirectory "reviewlab-web" (make-array FileAttribute 0)))
        defaults (assoc (config/load-config) :worker :local :workdir (str root "/work") :storage {:path (str root "/db")})
        {:keys [url] :as app} (web/start defaults "secret" 0)
        repo {:repo "org/repo"}
        original (assoc (select-keys defaults [:profiles :analysis :execution :retention :review]) :local true)]
    (try
      (let [address (.getAddress (.getAddress ^HttpServer (:server app)))
            host (get-in defaults [:web :host])]
        (if (= "0.0.0.0" host)
          (is (.isAnyLocalAddress address))
          (is (= (InetAddress/getByName host) address))))
      (with-open [client (HttpClient/newHttpClient)]
        (let [post #(request client url %1 url %2)]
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
            (is (= [200 updated] (post "/api/settings" (assoc repo :settings (dissoc updated :profiles :local)))))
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
                revision (atom "abc")
                payload (atom nil)
                calls (atom [])]
            (is (= 200 (first (post "/api/settings" (assoc repo :settings {:review {:max-suggestions 2}
                                                                              :analysis {:sast {:enabled false} :dast {:enabled false}}})))))
            (is (= 400 (first (post "/api/queue" {:url "not a PR"}))))
            (is (= 404 (first (post "/api/job" {:id "missing"}))))
            (is (= 403 (first (request client url "/api/approve" "https://example.com" {}))))
            (with-redefs [jobs/checkout! (fn [dir _ _] (.mkdir dir))
                          runner/check! (fn [_ label _]
                                                                    {:name label :status "passed"
                                                                     :output (if (= label "lint")
                                                                               (json/write-str {:findings [{:type "unused-binding" :row 2 :col 12
                                                                                                            :filename "./app.clj" :level "warning"
                                                                                                            :message "Unused binding arg"}]})
                                                                               "ok")})
                          reviewer/send-request
                          (fn [req]
                            (let [path (.getPath (.uri req))]
                              (swap! calls conj [(.method req) path])
                              (condp = path
                                root [200 (json/write-str {:head {:sha @revision} :base {:sha "def"}
                                                          :changed_files 1 :state "open"})]
                                (str root "/files") [200 (json/write-str [file])]
                                (str root "/comments") [200 "[]"]
                                (str root "/reviews")
                                (do (reset! payload (request-json req)) [200 "{}"]))))]
              (let [id (:id (second (post "/api/queue" input)))]
                (is (= "waiting" (:status (await-job post id))))
                (is (= 202 (first (post "/api/run" {:id id :head "abc" :run false}))))
                (let [result (await-job post id)]
                  (is (= "ready" (:status result)))
                  (is (seq (:suggestions result)))
                  (is (empty? (:checks result)))
                  (is (not (.exists (io/file (:workdir defaults) id))))))
              (let [id (:id (second (post "/api/queue" input)))]
                (is (= "waiting" (:status (await-job post id))))
                (reset! revision "changed")
                (is (= 202 (first (post "/api/run" {:id id :head "abc" :run true}))))
                (is (= "failed" (:status (await-job post id))))
                (is (not (.exists (io/file (:workdir defaults) id))))
                (reset! revision "abc"))
              (let [[status {:keys [id]}] (post "/api/queue" input)
                    request {:id id :head "abc" :run true}
                    _ (is (= "waiting" (:status (await-job post id))))
                    _ (is (not (.exists (io/file (:workdir defaults) id))))
                    _ (is (= 400 (first (post "/api/run" (assoc request :head "old")))))
                    _ (is (= 400 (first (post "/api/run" (assoc request :run "yes")))))
                    _ (is (= 202 (first (post "/api/run" request))))
                    result (await-job post id)
                    approval {:id id :preview (:preview result)}]
                (is (= 202 status))
                (is (= 400 (first (post "/api/run" request))))
                (is (= "ready" (:status result)))
                (is (.isDirectory (io/file (:workdir defaults) id "source")))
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
                (is (= 400 (first (post "/api/approve" (assoc approval :preview "stale")))))
                (is (= {:status "published" :published 2}
                       (select-keys (second (post "/api/approve" approval)) [:status :published])))
                (is (= 400 (first (post "/api/approve" approval))))
                (is (= "COMMENT" (:event @payload)))
                (is (= (first (reviewer/suggestions file)) (first (:comments @payload))))
                (is (= {:path "app.clj" :line 2 :side "RIGHT"
                        :body "Mark the unused argument with an underscore.\n\n```suggestion\n(defn foo [_arg] 2)\n```"}
                       (second (:comments @payload))))
                (is (= [["GET" root] ["POST" (str root "/reviews")]] (take-last 2 @calls)))
                (is (= 1 (count (filter #(= "POST" (first %)) @calls))))))
            (with-redefs [reviewer/send-request (fn [_] [403 "secret"])]
              (let [job (await-job post (:id (second (post "/api/queue" input))))]
                (is (= "failed" (:status job)))
                (is (= "GitHub HTTP 403" (:error job))))))))
      (finally
        (web/stop app)
        (doseq [file (reverse (file-seq root))] (io/delete-file file))))))
(ns web-test)
