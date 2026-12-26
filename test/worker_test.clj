(ns worker-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]
            [worker :as worker])
  (:import [ch.qos.logback.core.read ListAppender]
           [java.io ByteArrayInputStream]
           [org.slf4j LoggerFactory]))

(def request {:name "lint" :profile "clojure" :timeout 5 :memory-mb 1024 :cpus 2})
(def spec {:image "local:1" :command ["tool" "a b; echo literal"] :timeout 3})
(def profiles {"clojure" {:lint spec}})

(defn- input [line]
  (ByteArrayInputStream. (.getBytes (str line "\narchive") "UTF-8")))

(defn- check [script calls header]
  (with-redefs [worker/engine-process (fn [_ args]
                                (swap! calls conj (vec args))
                                (ProcessBuilder. ["sh" "-c" (if (= "run" (first args)) script "exit 0")]))]
    (#'worker/execute "docker" profiles (input (json/write-str header)))))

(deftest archive-and-command
  (let [calls (atom [])
        result (check "cat" calls request)
        args (first @calls)]
    (is (= {:name "lint" :status "passed" :output "archive"} (dissoc result :duration)))
    (is (nat-int? (:duration result)))
    (is (= ["check" "tool" "a b; echo literal"] (take-last 3 args)))
    (is (every? (set args) ["--pull=never" "--network=none" "--user=65534:65534"
                            "--cap-drop=ALL" "--read-only" "--cpus=2" "--pids-limit=128"
                            "--memory=1024m" "--memory-swap=1024m" "--entrypoint=/bin/sh"
                            "--security-opt=no-new-privileges" "--env=HTTPS_PROXY="]))
    (is (= 3 (:timeout (#'worker/check-spec profiles request))))))

(deftest rootless-podman
  (let [builder (#'worker/container "sample" (assoc spec :engine "podman-rootless"))
        args (.command builder)]
    (is (= ["podman-rootless" "run"] (take 2 args)))
    (is (every? (set args) ["--rm" "--network=none" "--pull=never" "--read-only"
                            "--cap-drop=ALL" "--security-opt=no-new-privileges" "--user=65534:65534"
                            "--ulimit=nproc=128:128" "--timeout=3" "--http-proxy=false"]))
    (is (not-any? #(re-find #"^--(memory|cpus|volume|mount)" %) args)))
  (with-redefs [worker/engine-process (fn [engine _]
                                       (is (= "podman-rootless" engine))
                                       (throw (java.io.IOException. "missing podman")))]
    (is (= "unavailable" (:status (#'worker/execute "podman-rootless" profiles (input (json/write-str request))))))))

(deftest strict-request
  (let [calls (atom [])]
    (with-redefs [worker/engine-process (fn [_ args] (swap! calls conj args) (throw (Exception.)))]
      (doseq [line (concat ["" "[]" "{" (str (json/write-str request) "{}")
                            (str "{\"name\":\"tests\"," (subs (json/write-str request) 1))
                            (str (json/write-str request) (.repeat " " 4096))]
                           (map #(json/write-str (merge request %))
                                [{:name "other"} {:profile "missing"} {:command ["bad"]} {:image "bad"}
                                 {:timeout 0} {:timeout 3601} {:timeout 1.5} {:timeout nil}
                                 {:cpus 0} {:cpus 5} {:memory-mb 255} {:memory-mb 4097}]))]
        (is (= "unavailable" (:status (#'worker/execute "docker" profiles (input line))))))
      (is (empty? @calls))))
  (doseq [name ["tests" "lint" "sast" "dast"]
          limits [{:timeout 1 :memory-mb 256 :cpus 1} {:timeout 3600 :memory-mb 4096 :cpus 4}]]
    (is (#'worker/check-spec {"clojure" {(keyword name) spec}} (merge request limits {:name name})))))

(deftest exit-and-output
  (let [run #(select-keys (check (str "cat >/dev/null; " %) (atom []) request) [:status :output])]
    (is (= {:status "passed" :output ""} (run "exit 0")))
    (is (= {:status "failed" :output "details"} (run "printf details >&2; exit 1")))
    (is (= {:status "unavailable" :output ""} (run "printf diagnostic >&2; exit 125")))
    (is (= 65536 (count (:output (run "dd if=/dev/zero bs=1024 count=512 2>/dev/null")))))))

(deftest diagnostic-log
  (let [logger (LoggerFactory/getLogger "worker")
        events (doto (ListAppender.) (.start))]
    (.addAppender logger events)
    (try
      (check "cat >/dev/null; echo private-output >&2; exit 125" (atom []) request)
      (let [event (last (.list events))]
        (is (= "WARN" (str (.getLevel event))))
        (is (= "Check unavailable: engine=docker image=local:1 exit=125" (.getFormattedMessage event))))
      (finally
        (.detachAppender logger events)
        (.stop events)))))

(deftest cancellation-removes-named-container
  (let [started (promise)
        removed (promise)]
    (with-redefs [worker/engine-process (fn [engine args]
                                  (is (= "podman-rootless" engine))
                                  (if (= "run" (first args))
                                    (do (deliver started (vec args)) (ProcessBuilder. ["sleep" "10"]))
                                    (do (deliver removed args) (ProcessBuilder. ["true"]))))]
      (let [task (future (#'worker/execute "podman-rootless" profiles (input (json/write-str request))))
            run (deref started 2000 nil)]
        (future-cancel task)
        (is (some? run))
        (is (= ["rm" "--force" (nth run (inc (.indexOf run "--name")))] (deref removed 2000 nil)))))))

(deftest timeout-removes-named-container
  (let [calls (atom [])]
    (is (= "timeout" (:status (check "exec sleep 10" calls (assoc request :timeout 1)))))
    (let [[run rm] @calls]
      (is (= ["rm" "--force" (nth run (inc (.indexOf run "--name")))] rm)))))