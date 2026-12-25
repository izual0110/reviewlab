(ns web-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [config :as config]
            [reviewer :as reviewer]
            [web :as web])
  (:import [java.net URI]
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

(deftest local-ui
  (let [root (.toFile (Files/createTempDirectory "reviewlab-web" (make-array FileAttribute 0)))
        defaults (assoc (config/load-config) :workdir (str root "/work") :storage {:path (str root "/db")})
        {:keys [url] :as app} (web/start defaults "secret" 0)
        repo {:repo "org/repo"}
        original (select-keys defaults [:analysis :review])]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [post #(request client url %1 url %2)]
          (doseq [path ["/" "/style.css" "/app.js"]]
            (let [[status content] (request client url path nil nil)]
              (is (= 200 status))
              (is (seq content))))
          (is (= 404 (first (request client url "/config.edn" nil nil))))
          (is (= 403 (first (request client url "/api/settings" "https://example.com" repo))))
          (is (= 400 (first (post "/api/settings" {:repo "org/.."}))))
          (is (= 400 (first (post "/api/settings" (assoc repo :settings {:token "secret"})))))
          (is (= [200 original] (post "/api/settings" repo)))
          (let [updated (assoc-in original [:review :max-suggestions] 2)]
            (is (= [200 updated] (post "/api/settings" (assoc repo :settings updated))))
            (is (= [200 updated] (post "/api/settings" repo)))
            (is (= [200 original] (post "/api/settings" (assoc repo :settings {})))))
          (let [input {:url "https://github.com/org/repo/pull/7"}
                file {:filename "app.clj" :status "added" :additions 1 :deletions 0}]
            (with-redefs [reviewer/fetch-pr (fn [args token]
                                              (is (= [(:url input)] args))
                                              (is (= "secret" token))
                                              {:head "abc" :base "def" :files [(assoc file :patch "private")]})]
              (is (= [200 {:head "abc" :base "def" :files [file]}] (post "/api/pr" input))))
            (with-redefs [reviewer/send-request (fn [_] [403 "secret"])]
              (is (= [400 {:error "GitHub HTTP 403"}] (post "/api/pr" input)))))))
      (finally
        (web/stop app)
        (doseq [file (reverse (file-seq root))] (io/delete-file file))))))
(ns web-test)
