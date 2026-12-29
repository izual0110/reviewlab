(ns runner
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import [java.io File InputStream OutputStream]
           [java.lang ProcessBuilder$Redirect]
           [java.nio ByteBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.util.concurrent TimeUnit]))

(defn- archive ^ProcessBuilder [^File dir head]
  (let [git (ProcessBuilder. ["git" "--git-dir=." "-c" "core.hooksPath=/dev/null"
                              "archive" "--format=tar" head])]
    (doto (.environment git)
      (.clear)
      (.putAll {"PATH" "/usr/bin:/bin" "GIT_CONFIG_NOSYSTEM" "1"
                "GIT_CONFIG_GLOBAL" "/dev/null" "GIT_ATTR_NOSYSTEM" "1"
                "GIT_ALLOW_PROTOCOL" "" "GIT_TERMINAL_PROMPT" "0"}))
    (doto git
      (.directory dir)
      (.redirectError ProcessBuilder$Redirect/DISCARD))))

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

(defn- docker-process ^ProcessBuilder [args]
  (let [builder (ProcessBuilder. ^java.util.List (into ["docker"] args))]
    (.retainAll (.keySet (.environment builder)) ["PATH" "HOME" "LANG"])
    builder))

(defn- docker-run [id network {:keys [memory-mb cpus]}]
  ;; Docker can inject proxies from the client's config even without -e.
  (let [proxies ["HTTP_PROXY" "HTTPS_PROXY" "FTP_PROXY" "ALL_PROXY" "NO_PROXY"
                 "http_proxy" "https_proxy" "ftp_proxy" "all_proxy" "no_proxy"]]
    (concat ["run" "--rm" "--name" id "--pull=never" "--interactive"
                           "--log-driver=none" (str "--network=" network) "--read-only" "--user=65534:65534"
                           "--cap-drop=ALL" "--security-opt=no-new-privileges"
                           "--tmpfs=/tmp:rw,exec,nosuid,nodev,size=256m,mode=1777" "--env=HOME=/tmp"
                           (str "--cpus=" cpus) "--pids-limit=128"
                           (str "--memory=" memory-mb "m") (str "--memory-swap=" memory-mb "m")]
                          (map #(str "--env=" % "=") proxies))))

(defn- container ^ProcessBuilder [id {:keys [image command] :as spec}]
  (docker-process (concat (docker-run id "none" spec)
                          ["--entrypoint=/bin/sh" "--" image "-c"
                           "mkdir /tmp/work && cd /tmp/work && tar -xf - && cat >/dev/null || exit 125; exec \"$@\" </dev/null"
                           "check"] command)))

(defn- output [^InputStream stream]
  (with-open [in stream]
    (let [prefix (.readNBytes in 65537)
          decoder (doto (.newDecoder StandardCharsets/UTF_8)
                    (.onMalformedInput CodingErrorAction/REPLACE)
                    (.replaceWith "?"))]
      (.transferTo in (OutputStream/nullOutputStream))
      [(str (.decode decoder (ByteBuffer/wrap prefix 0 (min 65536 (alength prefix)))))
       (> (alength prefix) 65536)])))

(defn cleanup! [& ids]
  (try
    (let [rm (.start (doto (docker-process (into ["rm" "--force"] ids))
                       (.redirectOutput ProcessBuilder$Redirect/DISCARD)
                       (.redirectError ProcessBuilder$Redirect/DISCARD)))]
      (try
        (.waitFor rm 3 TimeUnit/SECONDS)
        (finally (when (.isAlive rm) (.destroyForcibly (.toHandle rm))))))
    (catch java.io.IOException _ nil)))

(defn- ai-network [endpoint]
  ;; The VM operator attests to the outbound policy. Pin the inspected network by ID.
  (let [builder (docker-process ["network" "inspect" "--format"
                                 "{{.Id}} {{index .Labels \"reviewlab.ai.endpoint\"}}"
                                 "reviewlab-ai-egress"])
        p (.start (.redirectError builder ProcessBuilder$Redirect/DISCARD))]
    (try
      (when (and (.waitFor p 3 TimeUnit/SECONDS) (zero? (.exitValue p)))
        (let [[id url] (str/split (str/trim (slurp (.getInputStream p))) #" " 2)]
          (when (and (re-matches #"[0-9a-f]{64}" id) (= url endpoint)) id)))
      (finally (when (.isAlive p) (.destroyForcibly p))))))

(defn ai! [execution endpoint ^bytes input]
  (if-let [network (ai-network endpoint)]
    (let [id (str "reviewlab-ai-" (random-uuid))
          builder (docker-process (concat (docker-run id network execution) ["--" "reviewlab-ai:local"]))
          p (.start (.redirectError builder ProcessBuilder$Redirect/DISCARD))]
      (try
        (let [sent (future (with-open [out (.getOutputStream p)] (.write out input)) true)
              stdout (future (output (.getInputStream p)))]
          (if-not (.waitFor p (min 120 (:timeout execution)) TimeUnit/SECONDS)
            {:status "timeout"}
            (case (.exitValue p)
              0 (let [[text truncated?] (deref stdout 1000 nil)]
                  (if (and (deref sent 1000 false) text (not truncated?))
                    {:output text}
                    {:status "invalid report"}))
              2 {:status "invalid report"}
              (3 125 126 127) {:status "unavailable"}
              4 {:status "timeout"}
              {:status "failed"})))
        (finally
          (when (.isAlive p) (.destroyForcibly (.toHandle p)))
          (cleanup! id))))
    {:status "unavailable"}))

(defn- run-check [dir head id {:keys [timeout image] :as spec}]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000000))
        left #(max 0 (quot (- deadline (System/nanoTime)) 1000000))
        [^Process git ^Process run] (ProcessBuilder/startPipeline [(archive dir head) (container id spec)])]
    (try
      (.close (.getOutputStream git))
      (let [stdout (future (output (.getInputStream run)))
            stderr (future (output (.getErrorStream run)))]
        (if (and (.waitFor run (left) TimeUnit/MILLISECONDS)
                 (.waitFor git (left) TimeUnit/MILLISECONDS))
          (let [code (.exitValue run)
                [text truncated?] (deref stdout (left) nil)
                [diagnostic] (deref stderr (left) nil)]
            (cond
              (or (nil? text) (nil? diagnostic)) {:status "timeout"}
              (or (not (zero? (.exitValue git))) (<= 125 code 127)
                  (and (= 1 code) (str/starts-with? diagnostic "failed to connect to the docker API at ")))
              (do (log/warnf "Check unavailable: image=%s exit=%d git=%d" image code (.exitValue git))
                  {:status "unavailable"})
              :else (cond-> {:status (if (zero? code) "passed" "failed") :output text}
                      truncated? (assoc :truncated true)
                      (seq diagnostic) (assoc :stderr diagnostic))))
          {:status "timeout"}))
      (finally
        (when (.isAlive git) (.destroyForcibly (.toHandle git)))
        (when (.isAlive run)
          (.destroyForcibly (.toHandle run))
          (cleanup! id))))))

(defn check! [dir name {:keys [profiles head job-id] :as request}]
  (let [start (System/nanoTime)
        result (try
                 (if-let [spec (check-spec profiles (assoc request :name name))]
                   (run-check dir head (str "reviewlab-" job-id "-" name) spec)
                   {:status "unavailable"})
                 (catch InterruptedException e (throw e))
                 (catch Exception e
                   (log/errorf "check=%s Docker launch failed: %s" name (.getName (class e)))
                   {:status "unavailable"}))]
    (merge {:name name :duration (quot (- (System/nanoTime) start) 1000000) :output ""} result)))
