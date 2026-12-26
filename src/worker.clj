(ns worker
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream InputStream OutputStream]
           [java.lang ProcessBuilder$Redirect]
           [java.nio ByteBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.util.concurrent Callable FutureTask TimeUnit]))

(defn- async [^Callable f]
  (let [task (FutureTask. f)]
    (Thread/startVirtualThread task)
    task))

(defn- header [^InputStream in]
  ;; A text reader could buffer the first bytes of the tar stream.
  (let [line (ByteArrayOutputStream.)
        fields (atom #{"name" "profile" "timeout" "memory-mb" "cpus"})]
    (loop []
      (let [b (.read in)]
        (cond
          (= 10 b)
          (let [text (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap (.toByteArray line)))
                request (json/read-str (.strip (str text)) :extra-data-fn json/on-extra-throw
                                       :key-fn (fn [k]
                                                 (when-not (@fields k)
                                                   (throw (ex-info "Invalid header field" {})))
                                                 (swap! fields disj k)
                                                 (keyword k)))]
            (when (and (map? request) (empty? @fields)) request))
          (or (neg? b) (>= (.size line) 4096)) nil
          :else (do (.write line b) (recur)))))))

(defn- check-spec [profiles {:keys [name profile timeout memory-mb cpus]}]
  (when (and (#{"tests" "lint" "sast" "dast"} name)
             (string? profile) (not (empty? profile))
             (integer? timeout) (<= 1 timeout 3600)
             (integer? memory-mb) (<= 256 memory-mb 4096)
             (integer? cpus) (<= 1 cpus 4))
    (let [{:keys [image command] limit :timeout :as spec} (get-in profiles [profile (keyword name)])]
      (when (and (string? image) (seq image) (vector? command) (seq command)
                 (every? string? command) (seq (first command)) (pos-int? limit))
        (assoc spec :timeout (min timeout limit) :memory-mb memory-mb :cpus cpus)))))

(defn- docker ^ProcessBuilder [args]
  (let [builder (ProcessBuilder. ^java.util.List (into ["docker"] args))]
    (.retainAll (.keySet (.environment builder)) ["PATH" "HOME" "LANG"])
    builder))

(defn- container ^ProcessBuilder [id {:keys [image command memory-mb cpus]}]
  ;; Docker can inject proxies from the client's config even without -e.
  (let [proxies ["HTTP_PROXY" "HTTPS_PROXY" "FTP_PROXY" "ALL_PROXY" "NO_PROXY"
                 "http_proxy" "https_proxy" "ftp_proxy" "all_proxy" "no_proxy"]]
    (doto (docker (concat ["run" "--rm" "--name" id "--pull=never" "--interactive"
                           "--network=none" "--read-only" "--user=65534:65534"
                           "--cap-drop=ALL" "--security-opt=no-new-privileges"
                           (str "--cpus=" cpus) "--pids-limit=128"
                           (str "--memory=" memory-mb "m") (str "--memory-swap=" memory-mb "m")
                           "--tmpfs=/tmp:rw,exec,nosuid,nodev,size=256m,mode=1777" "--env=HOME=/tmp"]
                          (map #(str "--env=" % "=") proxies)
                          ["--entrypoint=/bin/sh" "--" image "-c"
                           "mkdir /tmp/work && cd /tmp/work && tar -xf - && cat >/dev/null || exit 125; exec \"$@\" </dev/null"
                           "check"] command))
      (.redirectErrorStream true))))

(defn- output [^InputStream stream]
  (with-open [in stream]
    (let [prefix (.readNBytes in 65536)
          decoder (doto (.newDecoder StandardCharsets/UTF_8)
                    (.onMalformedInput CodingErrorAction/REPLACE)
                    (.replaceWith "?"))]
      (.transferTo in (OutputStream/nullOutputStream))
      (str (.decode decoder (ByteBuffer/wrap prefix))))))

(defn- cleanup [id]
  (try
    (let [rm (.start (doto (docker ["rm" "--force" id])
                       (.redirectOutput ProcessBuilder$Redirect/DISCARD)
                       (.redirectError ProcessBuilder$Redirect/DISCARD)))]
      (try
        (.waitFor rm 3 TimeUnit/SECONDS)
        (finally (when (.isAlive rm) (.destroyForcibly (.toHandle rm))))))
    (catch java.io.IOException _ nil)))

(defn- local-process [dir command]
  (let [argv (mapv #(if (str/starts-with? % "checks/") (.getAbsolutePath (io/file %)) %) command)
        builder (ProcessBuilder. ^java.util.List argv)]
    (.retainAll (.keySet (.environment builder)) ["PATH" "HOME" "LANG" "JAVA_HOME"])
    (doto builder (.directory dir) (.redirectErrorStream true))))

(defn- run-check [in {:keys [timeout dir local] :as spec}]
  (let [id (str "reviewlab-" (random-uuid))
        deadline (+ (System/nanoTime) (* timeout 1000000000))
        left #(max 0 (quot (- deadline (System/nanoTime)) 1000000))
        ^Process run (.start (if dir (local-process dir local) (container id spec)))
        stop #(when (.isAlive run)
                (when dir
                  (with-open [children (.descendants run)]
                    (doseq [child (iterator-seq (.iterator children))] (.destroyForcibly child))))
                (.destroyForcibly (.toHandle run))
                (when-not dir (cleanup id)))
        hook (Thread. ^Runnable stop)]
    (try
      (.addShutdownHook (Runtime/getRuntime) hook)
      (let [text (async #(output (.getInputStream run)))
            sent (async #(with-open [out (.getOutputStream run)] (.transferTo ^InputStream in out)))]
        (cond
          (not (.waitFor run (left) TimeUnit/MILLISECONDS)) ["timeout" ""]
          (<= 125 (.exitValue run) 127) ["unavailable" ""]
          (nil? (deref sent (left) nil)) ["timeout" ""]
          :else (if-let [s (deref text (left) nil)]
                  [(if (zero? (.exitValue run)) "passed" "failed") s]
                  ["timeout" ""])))
      (finally
        (stop)
        (.removeShutdownHook (Runtime/getRuntime) hook)))))

(defn local-check! [dir name {:keys [profile timeout]}]
  (let [start (System/nanoTime)
        [status text]
        (try
          (let [profiles (edn/read-string (slurp "worker.edn" :encoding "UTF-8"))
                {:keys [local] limit :timeout} (get-in profiles [profile (keyword name)])]
            (if (and (vector? local) (seq local) (every? string? local) (pos-int? limit))
              (run-check (InputStream/nullInputStream) {:dir dir :local local :timeout (min limit timeout)})
              ["unavailable" ""]))
          (catch java.io.IOException _ ["unavailable" ""]))]
    {:name name :status status :output text :duration (quot (- (System/nanoTime) start) 1000000)}))

(defn- execute [profiles in]
  (let [start (System/nanoTime)
        request (try (deref (async #(header in)) 5000 nil) (catch Exception _ nil))
        spec (check-spec profiles request)
        [status text] (if spec
                        (try (run-check in spec) (catch Exception _ ["unavailable" ""]))
                        ["unavailable" ""])]
    {:name (when (string? (:name request)) (:name request)) :status status :output text
     :duration (quot (- (System/nanoTime) start) 1000000)}))

(defn -main [& _]
  (let [profiles (try (edn/read-string (slurp "worker.edn" :encoding "UTF-8"))
                      (catch Exception _ {}))
        result (execute profiles System/in)
        line (str (json/write-str result) "\n")]
    (deref (async #(do (.write System/out (.getBytes line StandardCharsets/UTF_8))
                       (.flush System/out))) 3000 nil)))