(ns web
  (:gen-class)
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [config :as config]
            [jobs :as jobs]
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
        (config/save! db defaults repo settings))
      (response 200 (assoc (select-keys (config/for-repo db defaults repo)
                                        [:analysis :execution :retention :review])
                           :profiles (keys (:profiles defaults))))
      (catch clojure.lang.ExceptionInfo _
        (response 400 {:error "Invalid repository settings."})))))

(defn- repositories [{:keys [db token] :as queue}]
  (let [github (try (reviewer/repositories token)
                    (catch java.io.IOException _ nil)
                    (catch clojure.lang.ExceptionInfo _ nil))
        names (concat github (keep :repo (jobs/history queue)) (config/saved-repos db))]
    (response 200 {:repos (into (sorted-set-by String/CASE_INSENSITIVE_ORDER) names)
                   :github (some? github)})))

(defn- api [{:keys [db defaults] :as queue} path {:keys [id url preview approved] :as body}]
  (try
    (case path
      "/api/repos" (repositories queue)
      "/api/settings" (settings db defaults body)
      "/api/queue" (cond
                     (contains? body :url) (response 202 (jobs/enqueue! queue url))
                     (contains? body :start) (response 200 (jobs/history-page queue body))
                     :else (response 200 {:jobs (jobs/history queue)}))
      "/api/job" (if-let [job (jobs/lookup queue id)]
                   (response 200 job)
                   (response 404 {:error "Review not found."}))
      "/api/report" (if-let [output (jobs/report queue id (:name body))]
                      (response 200 {:output output})
                      (response 404 {:error "Report not found or expired."}))
      "/api/approve" (response 200 (jobs/approve! queue id preview approved)))
    (catch clojure.lang.ExceptionInfo e
      (if-let [reason (::reviewer/reason (ex-data e))]
        (response 400 {:error reason})
        (throw e)))))

(defn- route [^HttpExchange exchange queue]
  (let [headers (.getRequestHeaders exchange)
        host (str "127.0.0.1:" (.getPort (.getLocalAddress exchange)))
        path (.getPath (.getRequestURI exchange))
        method (.getRequestMethod exchange)
        [mime resource] (assets path)]
    (cond
      (not= host (.getFirst headers "Host")) (response 403 {:error "Invalid host."})
      (and resource (= "GET" method)) [200 mime (slurp (io/resource resource) :encoding "UTF-8")]
      (not (#{"/api/queue" "/api/job" "/api/report" "/api/approve" "/api/settings" "/api/repos"} path)) (response 404 {:error "Not found."})
      (not= "POST" method) (response 405 {:error "Use the POST method."})
      (not= (str "http://" host) (.getFirst headers "Origin")) (response 403 {:error "Invalid request origin."})
      (not= "application/json" (.getFirst headers "Content-Type")) (response 415 {:error "Expected JSON."})
      :else
      (let [data (.readNBytes (.getRequestBody exchange) 8193)
            body (when (< (alength data) 8193)
                   (try (json/read-str (String. data StandardCharsets/UTF_8) :key-fn keyword)
                        (catch Exception _ nil)))]
        (if (map? body)
          (api queue path body)
          (response 400 {:error "Invalid request."}))))))

(defn- serve [^HttpExchange exchange queue]
  (with-open [exchange exchange]
    (let [[status mime content] (try (route exchange queue)
                                     (catch Exception e
                                       (log/errorf "Request failed: %s" (.getName (class e)))
                                       (response 500 {:error "Internal server error."})))
          data (.getBytes ^String content StandardCharsets/UTF_8)]
      (doto (.getResponseHeaders exchange)
        (.set "Content-Type" (str mime "; charset=utf-8"))
        (.set "Cache-Control" "no-store")
        (.set "X-Content-Type-Options" "nosniff")
        (.set "Content-Security-Policy" "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"))
      (.sendResponseHeaders exchange status (alength data))
      (.write (.getResponseBody exchange) data))))

(defn start [defaults token port]
  (let [address (InetSocketAddress. ^String (get-in defaults [:web :host]) (int port))
        _ (when (or (.isUnresolved address) (.isAnyLocalAddress (.getAddress address)))
            (throw (ex-info "Expected a specific web listener address." {})))
        db (config/open-db defaults)]
    (try
      (let [server (HttpServer/create address 0)
            queue (jobs/start db defaults token)]
        (.createContext server "/" (reify HttpHandler (handle [_ exchange] (serve exchange queue))))
        (.setExecutor server (Executors/newFixedThreadPool 4))
        (.start server)
        {:server server :worker (:worker queue) :db db :url (str "http://127.0.0.1:" (.getPort (.getAddress server)))})
      (catch Exception e
        (.close db)
        (throw e)))))

(defn stop [{:keys [^HttpServer server db ^ExecutorService worker]}]
  (.stop server 1)
  (with-open [pool ^ExecutorService (.getExecutor server)]
    (.shutdownNow pool))
  (with-open [pool worker]
    (.shutdownNow pool))
  (.close db))

(defn -main [& _]
  (let [defaults (config/web-config (config/load-config) (System/getenv))
        port (get-in defaults [:web :port])
        app (try (start defaults (System/getenv "GITHUB_TOKEN") port)
                 (catch java.net.BindException e
                   (throw (ex-info (str "Cannot bind port " port ". Check the listener or set REVIEWLAB_PORT.") {} e))))]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(stop app)))
    (log/infof "Reviewlab %s listening on %s" (:url app) (.getAddress ^HttpServer (:server app)))))
