(ns web
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [config :as config]
            [reviewer :as reviewer])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent Executors ExecutorService]))

(def assets {"/" ["text/html" "public/index.html"]
             "/style.css" ["text/css" "public/style.css"]
             "/app.js" ["text/javascript" "public/app.js"]})

(defn- response [status data]
  [status "application/json" (json/write-str data)])

(defn- settings [db defaults {:keys [repo settings] :as body}]
  (if-not (and (string? repo) (re-matches #"[A-Za-z0-9-]+/(?!\.{1,2}$)[A-Za-z0-9_.-]+" repo))
    (response 400 {:error "Enter the repository as owner/repo."})
    (try
      (when (contains? body :settings)
        (config/save! db repo settings))
      (response 200 (select-keys (config/for-repo db defaults repo) [:analysis :review]))
      (catch clojure.lang.ExceptionInfo _
        (response 400 {:error "Invalid repository settings."})))))

(defn- pull-request [token url]
  (try
    (let [pr (reviewer/fetch-pr [(if (string? url) url "")] token)]
      (response 200 (update pr :files #(mapv (fn [file] (select-keys file [:filename :status :additions :deletions])) %))))
    (catch Exception e
      (if-let [reason (::reviewer/reason (ex-data e))]
        (response 400 {:error reason})
        (response 502 {:error "Could not fetch data from GitHub."})))))

(defn- route [^HttpExchange exchange db defaults token]
  (let [headers (.getRequestHeaders exchange)
        host (str "127.0.0.1:" (.getPort (.getLocalAddress exchange)))
        path (.getPath (.getRequestURI exchange))
        method (.getRequestMethod exchange)
        [mime resource] (assets path)]
    (cond
      (not= host (.getFirst headers "Host")) (response 403 {:error "Invalid host."})
      (and resource (= "GET" method)) [200 mime (slurp (io/resource resource) :encoding "UTF-8")]
      (not (#{"/api/pr" "/api/settings"} path)) (response 404 {:error "Not found."})
      (not= "POST" method) (response 405 {:error "Use the POST method."})
      (not= (str "http://" host) (.getFirst headers "Origin")) (response 403 {:error "Invalid request origin."})
      (not= "application/json" (.getFirst headers "Content-Type")) (response 415 {:error "Expected JSON."})
      :else
      (let [data (.readNBytes (.getRequestBody exchange) 8193)
            body (when (< (alength data) 8193)
                   (try (json/read-str (String. data StandardCharsets/UTF_8) :key-fn keyword)
                        (catch Exception _ nil)))]
        (cond
          (not (map? body)) (response 400 {:error "Invalid request."})
          (= path "/api/pr") (pull-request token (:url body))
          :else (settings db defaults body))))))

(defn- serve [^HttpExchange exchange db defaults token]
  (with-open [exchange exchange]
    (let [[status mime content] (try (route exchange db defaults token)
                                     (catch Exception _ (response 500 {:error "Internal server error."})))
          data (.getBytes ^String content StandardCharsets/UTF_8)]
      (doto (.getResponseHeaders exchange)
        (.set "Content-Type" (str mime "; charset=utf-8"))
        (.set "Cache-Control" "no-store")
        (.set "X-Content-Type-Options" "nosniff")
        (.set "Content-Security-Policy" "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"))
      (.sendResponseHeaders exchange status (alength data))
      (.write (.getResponseBody exchange) data))))

(defn start [defaults token port]
  (let [db (config/open-db defaults)]
    (try
      (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 0)]
        (.createContext server "/" (reify HttpHandler (handle [_ exchange] (serve exchange db defaults token))))
        (.setExecutor server (Executors/newFixedThreadPool 4))
        (.start server)
        {:server server :db db :url (str "http://127.0.0.1:" (.getPort (.getAddress server)))})
      (catch Exception e
        (.close db)
        (throw e)))))

(defn stop [{:keys [^HttpServer server db]}]
  (.stop server 1)
  (with-open [pool ^ExecutorService (.getExecutor server)]
    (.shutdownNow pool))
  (.close db))

(defn -main [& _]
  (let [app (start (config/load-config) (System/getenv "GITHUB_TOKEN") 8080)]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(stop app)))
    (println "Reviewlab" (:url app))))
(ns web)
