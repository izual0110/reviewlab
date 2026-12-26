(ns runner
  (:require [clojure.data.json :as json]
            [clojure.tools.logging :as log]
            [worker :as worker])
  (:import [java.io File InputStream]
           [java.lang ProcessBuilder$Redirect]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent TimeUnit]))

(defn- archive ^ProcessBuilder [^File dir]
  ;; Pin the repository: a missing checkout must not archive a parent repository.
  (let [git (ProcessBuilder. ["git" "--git-dir=.git" "-c" "core.hooksPath=/dev/null"
                              "archive" "--format=tar" "HEAD"])]
    (doto (.environment git)
      (.clear)
      (.putAll {"PATH" "/usr/bin:/bin" "GIT_CONFIG_NOSYSTEM" "1"
                "GIT_CONFIG_GLOBAL" "/dev/null" "GIT_ATTR_NOSYSTEM" "1"
                "GIT_ALLOW_PROTOCOL" "" "GIT_TERMINAL_PROMPT" "0"}))
    (doto git
      (.directory dir)
      (.redirectError ProcessBuilder$Redirect/DISCARD))))

(def ^:private podman-worker ["clojure" "-M:worker" "podman-rootless"])

(defn- launch [argv]
  (let [builder (ProcessBuilder. ^java.util.List argv)]
    (.retainAll (.keySet (.environment builder))
                (cond-> ["PATH" "HOME" "JAVA_HOME" "SSH_AUTH_SOCK" "LANG"]
                  (= argv podman-worker) (conj "LOG_LEVEL")))
    (.redirectError builder (if (= argv podman-worker) ProcessBuilder$Redirect/INHERIT ProcessBuilder$Redirect/DISCARD))
    (.start builder)))

(defn- response [^InputStream in expected]
  ;; Each byte of output can expand to six bytes in JSON (e.g. \u0000).
  (let [limit (+ (* 6 65536) 1024)
        ^bytes data (with-open [stream in] (.readNBytes stream (inc limit)))]
    (when (<= (alength data) limit)
      (let [line (.strip (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap data))))
            fields (atom #{"name" "status" "duration" "output"})
            {:keys [name status output duration] :as result}
            (json/read-str line :extra-data-fn json/on-extra-throw
                           :key-fn (fn [k]
                                     (when-not (@fields k)
                                       (throw (ex-info "Invalid result field" {})))
                                     (swap! fields disj k)
                                     (keyword k)))]
        (when (and (map? result) (= expected name)
                   (#{"passed" "failed" "timeout" "unavailable"} status)
                   (nat-int? duration) (string? output)
                   (<= (alength (.getBytes ^String output StandardCharsets/UTF_8)) 65536))
          result)))))

(defn- stop [^Process process]
  ;; Process.destroy closes stdin synchronously and can block behind a pipe writer.
  (when (.isAlive process)
    (.destroy (.toHandle process))
    (try
      (.waitFor process 4 TimeUnit/SECONDS)
      (finally (when (.isAlive process) (.destroyForcibly (.toHandle process)))))))

(defn- exchange [dir ^Process run ^bytes header name left error]
  (let [git (.start (archive dir))]
    (try
      (.close (.getOutputStream git))
      (let [reply (future (response (.getInputStream run) name))
            sent (future (with-open [out (.getOutputStream run)
                                     in (.getInputStream git)]
                           (.write out header)
                           (.transferTo in out)))]
        (cond
          (not (.waitFor run (left) TimeUnit/MILLISECONDS)) (error "timeout")
          (not (zero? (.exitValue run))) (error "unavailable")
          (not (.waitFor git (left) TimeUnit/MILLISECONDS)) (error "timeout")
          (not (zero? (.exitValue git))) (error "unavailable")
          (nil? (deref sent (left) nil)) (error "timeout")
          :else (or (deref reply (left) (error "timeout")) (error "unavailable"))))
      (finally (when (.isAlive git) (.destroyForcibly (.toHandle git)))))))

(defn- isolated-check!
  "Send tracked HEAD files to a trusted worker, never the checkout path or local changes."
  [dir name {:keys [worker profile timeout memory-mb cpus]}]
  (let [start (System/nanoTime)
        error (fn [status] {:name name :status status :output ""
                            :duration (quot (- (System/nanoTime) start) 1000000)})]
    (try
      (when-not (and (instance? File dir) (vector? worker) (seq worker) (every? string? worker)
                     (#{"tests" "lint" "sast" "dast"} name) (string? profile) (<= 1 (count profile) 4096)
                     (integer? timeout) (<= 1 timeout 3600)
                     (integer? memory-mb) (<= 256 memory-mb 4096)
                     (integer? cpus) (<= 1 cpus 4))
        (throw (ex-info "Invalid worker request" {})))
      (let [header (.getBytes (str (json/write-str {:name name :profile profile :timeout timeout
                                                     :memory-mb memory-mb :cpus cpus}) "\n")
                              StandardCharsets/UTF_8)
            deadline (+ start (* (+ timeout 8) 1000000000))
            left #(max 0 (quot (- deadline (System/nanoTime)) 1000000))]
        (when (> (alength header) 4097) (throw (ex-info "Header too large" {})))
        (let [^Process run (launch worker)]
          (try
            (exchange dir run header name left error)
            (finally (stop run)))))
      (catch InterruptedException e (throw e))
      (catch Exception e
        (log/errorf "check=%s worker transport failed: %s" name (.getName (class e)))
        (error "unavailable")))))

(defn check! [dir name spec]
  (case (:worker spec)
    :local (worker/local-check! dir name spec)
    :podman (isolated-check! dir name (assoc spec :worker podman-worker))
    (isolated-check! dir name spec)))
