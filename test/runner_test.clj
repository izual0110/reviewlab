(ns runner-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :refer [sh]]
            [clojure.test :refer [deftest is use-fixtures]]
            [runner :as runner])
  (:import [ch.qos.logback.core.read ListAppender]
           [org.slf4j LoggerFactory]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *dir* nil)

(use-fixtures :once
  (fn [tests]
    (binding [*dir* (.toFile (Files/createTempDirectory "runner-" (make-array FileAttribute 0)))]
      (try
        (spit (io/file *dir* "tracked") "committed")
        (let [env {"PATH" "/usr/bin:/bin" "GIT_CONFIG_NOSYSTEM" "1" "GIT_CONFIG_GLOBAL" "/dev/null"}]
          (doseq [args [["init" "--quiet" "--template="] ["add" "tracked"]
                        ["-c" "user.name=test" "-c" "user.email=test@example.org" "commit" "-qm" "test"]]]
            (let [{:keys [exit err]} (apply sh "git" (concat args [:dir *dir* :env env]))]
              (is (zero? exit) err))))
        (spit (io/file *dir* "tracked") "modified")
        (spit (io/file *dir* "untracked") "local")
        (.mkdir (io/file *dir* "empty"))
        (tests)
        (finally
          (doseq [file (reverse (file-seq *dir*))] (io/delete-file file)))))))

(def request {:name "lint" :profile "clojure" :timeout 5 :memory-mb 1024 :cpus 2})
(def spec {:image "local:1" :command ["tool" "a b; echo literal"] :timeout 3})
(def profiles {"clojure" {:lint spec}})

(defn- run [request]
  (runner/check! (io/file *dir* ".git") (:name request)
                 (assoc request :profiles profiles :head "HEAD" :job-id (str (random-uuid)))))

(defn- check [script calls header]
  (with-redefs [runner/docker-process (fn [args]
                                (swap! calls conj (vec args))
                                (ProcessBuilder. ["sh" "-c" (if (= "run" (first args)) script "exit 0")]))]
    (run header)))

(deftest isolated-ai-run
  (let [network (apply str (repeat 64 "a"))
        calls (atom [])
        script (atom "cat")
        run #(runner/ai! request % (.getBytes "private-envelope" "UTF-8"))]
    (with-redefs [runner/docker-process
                  (fn [args]
                    (swap! calls conj (vec args))
                    (ProcessBuilder. ["sh" "-c" (case (first args)
                                                  "network" (str "echo " network " https://example.org")
                                                  "run" @script
                                                  "rm" "exit 0")]))]
      (is (= {:status "unavailable"} (run "https://other.example")))
      (is (= ["network"] (map first @calls)))
      (is (= {:output "private-envelope"} (run "https://example.org")))
      (let [[start cleanup] (take-last 2 @calls)]
        (is (every? (set start) [(str "--network=" network) "--read-only" "--pull=never"
                                 "--cap-drop=ALL" "--log-driver=none" "reviewlab-ai:local"]))
        (is (not (.contains (pr-str @calls) "private-envelope")))
        (is (= ["rm" "--force" (nth start 3)] cleanup)))
      (doseq [[cmd status] [["cat >/dev/null; exit 2" "invalid report"]
                            ["cat >/dev/null; exit 125" "unavailable"]
                            ["cat >/dev/null; exit 1" "failed"]
                            ["cat >/dev/null; head -c 65537 /dev/zero" "invalid report"]]]
        (reset! script cmd)
        (is (= {:status status} (run "https://example.org")))))))

(deftest archive-and-command
  (let [calls (atom [])
        result (check "tar -xOf -" calls request)
        args (first @calls)]
    (is (= {:name "lint" :status "passed" :output "committed"} (dissoc result :duration)))
    (is (nat-int? (:duration result)))
    (is (= ["check" "tool" "a b; echo literal"] (take-last 3 args)))
    (is (every? (set args) ["--log-driver=none" "--pull=never" "--network=none" "--user=65534:65534"
                            "--cap-drop=ALL" "--read-only" "--cpus=2" "--pids-limit=128"
                            "--memory=1024m" "--memory-swap=1024m" "--entrypoint=/bin/sh"
                            "--security-opt=no-new-privileges" "--env=HTTPS_PROXY="]))
    (is (= 3 (:timeout (#'runner/check-spec profiles request))))))

(deftest docker-required
  (let [args (.command (#'runner/container "sample" (merge spec request)))]
    (is (= ["docker" "run"] (take 2 args)))
    (is (not-any? #(re-find #"^--(volume|mount)" %) args)))
  (with-redefs [runner/docker-process (fn [_] (throw (java.io.IOException. "missing docker")))]
    (is (= "unavailable" (:status (run request))))))

(deftest strict-request
  (let [calls (atom [])]
    (with-redefs [runner/docker-process (fn [args] (swap! calls conj args) (throw (Exception.)))]
      (doseq [invalid [{:name "other"} {:profile "missing"}
                       {:timeout 0} {:timeout 3601} {:timeout 1.5} {:timeout nil}
                       {:cpus 0} {:cpus 5} {:memory-mb 255} {:memory-mb 4097}]]
        (is (= "unavailable" (:status (run (merge request invalid))))))
      (is (empty? @calls))))
  (doseq [name ["tests" "lint" "sast" "dast"]
          limits [{:timeout 1 :memory-mb 256 :cpus 1} {:timeout 3600 :memory-mb 4096 :cpus 4}]]
    (is (#'runner/check-spec {"clojure" {(keyword name) spec}} (merge request limits {:name name})))))

(deftest exit-and-output
  (let [run #(select-keys (check (str "cat >/dev/null; " %) (atom []) request) [:status :output :stderr :truncated])]
    (is (= {:status "passed" :output ""} (run "exit 0")))
    (is (= {:status "failed" :output "" :stderr "details"} (run "printf details >&2; exit 1")))
    (is (= {:status "unavailable" :output ""}
           (run "echo 'failed to connect to the docker API at unix:///var/run/docker.sock' >&2; exit 1")))
    (is (= {:status "unavailable" :output ""} (run "printf diagnostic >&2; exit 125")))
    (is (= {:status "passed" :output "{}" :stderr "warning"} (run "printf '{}'; printf warning >&2")))
    (is (:truncated (run "dd if=/dev/zero bs=65537 count=1 2>/dev/null")))
    (is (= 65536 (count (:output (run "dd if=/dev/zero bs=1024 count=512 2>/dev/null")))))))

(deftest diagnostic-log
  (let [logger (LoggerFactory/getLogger "runner")
        previous (.getLevel logger)
        events (doto (ListAppender.) (.start))]
    (.setLevel logger ch.qos.logback.classic.Level/WARN)
    (.addAppender logger events)
    (try
      (check "cat >/dev/null; echo private-output >&2; exit 125" (atom []) request)
      (let [event (last (.list events))]
        (is (= "WARN" (str (.getLevel event))))
        (is (= "Check unavailable: image=local:1 exit=125 git=0" (.getFormattedMessage event))))
      (finally
        (.setLevel logger previous)
        (.detachAppender logger events)
        (.stop events)))))

(deftest cancellation-removes-named-container
  (let [started (promise)
        removed (promise)]
    (with-redefs [runner/docker-process (fn [args]
                                  (if (= "run" (first args))
                                    (do (deliver started (vec args)) (ProcessBuilder. ["sleep" "10"]))
                                    (do (deliver removed args) (ProcessBuilder. ["true"]))))]
      (let [task (future (run request))
            run (deref started 2000 nil)]
        (future-cancel task)
        (is (some? run))
        (is (= ["rm" "--force" (nth run (inc (.indexOf run "--name")))] (deref removed 2000 nil)))))))

(deftest timeout-removes-named-container
  (let [calls (atom [])]
    (is (= "timeout" (:status (check "exec sleep 10" calls (assoc request :timeout 1)))))
    (let [[run rm] @calls]
      (is (= ["rm" "--force" (nth run (inc (.indexOf run "--name")))] rm)))))

(deftest archive-failure-is-not-success
  (binding [*dir* (io/file *dir* "empty")]
    (is (= "unavailable" (:status (check "cat" (atom []) request))))))
