(ns runner-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :refer [sh]]
            [clojure.test :refer [deftest is use-fixtures]]
            [runner :as runner])
  (:import [java.nio.file Files]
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

(def spec {:profile "clojure" :timeout 5 :memory-mb 1024 :cpus 2})
(def result {:name "lint" :status "passed" :output "committed" :duration 42})

(defn- check [script]
  (runner/check! *dir* "lint" (assoc spec :worker ["sh" "-c" script "stub"] :token "secret")))

(deftest direct-process
  (let [run (fn [argv]
              (with-redefs [clojure.core/slurp
                            (fn [_ & _] (pr-str {"clojure" {:tests {:local argv :timeout 1}}}))]
                (runner/check! *dir* "tests" (assoc spec :worker :local))))]
    (is (= {:name "tests" :status "passed" :output "modified"}
           (dissoc (run ["sh" "-ec" "! printenv GITHUB_TOKEN; ! printenv SSH_AUTH_SOCK; cat tracked"]) :duration)))
    (is (= "failed" (:status (run ["false"]))))
    (is (= "unavailable" (:status (run ["reviewlab-no-such-command"]))))
    (is (= "timeout" (:status (run ["sleep" "5"]))))))

(deftest committed-input-and-protocol
  (let [reply (check (str "set -eu; test $# = 0; "
                          "env | grep -Ev '^(PATH|HOME|JAVA_HOME|SSH_AUTH_SOCK|LANG|PWD|SHLVL|_)=' && exit 1; "
                          "IFS= read -r header; test \"$header\" = '" (json/write-str (merge {:name "lint"} spec)) "' || exit 2; "
                          "printf '{\"name\":\"lint\",\"status\":\"passed\",\"output\":\"'; "
                          "tar -xOf -; printf '\",\"duration\":42}\\n'"))]
    (is (= result reply))))

(deftest worker-cli-round-trip
  (let [stub '(do (require 'worker)
                  (with-redefs [clojure.core/slurp (fn [path & _]
                                                     (when (= path "worker.edn")
                                                       (pr-str {"clojure" {:lint {:image "stub" :command ["check"] :timeout 3}}})))
                                worker/engine-process (fn [engine _]
                                                        (assert (= "podman-rootless" engine))
                                                        (ProcessBuilder. ["tar" "-xOf" "-"]))]
                    (worker/-main "podman-rootless")))
        argv ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" (pr-str stub)]
        reply (runner/check! *dir* "lint" (assoc spec :worker argv))]
    (is (= (dissoc result :duration) (dissoc reply :duration)))
    (is (nat-int? (:duration reply)))))

(deftest transport-deadline
  (let [reply (runner/check! *dir* "lint" (assoc spec :timeout 1 :worker ["sleep" "30"]))]
    (is (= "timeout" (:status reply)))
    (is (< (:duration reply) 16000))))

(deftest unavailable-on-transport-errors
  (let [valid (json/write-str result)]
    (doseq [text ["" "not json" (str valid valid) (str valid "\n" valid)
                  (json/write-str (assoc result :extra 1)) (json/write-str (assoc result :name "tests"))
                  (json/write-str (assoc result :status "unknown")) (json/write-str (assoc result :duration -1))
                  (json/write-str (assoc result :output nil)) (json/write-str (dissoc result :duration))]]
      (is (= "unavailable" (:status (check (str "cat >/dev/null; printf '%s' '" text "'")))) text))
    (is (= "unavailable" (:status (check (str "cat >/dev/null; echo '" valid "'; exit 1")))))
    (is (= "unavailable" (:status (check "cat >/dev/null; dd if=/dev/zero bs=1024 count=512 2>/dev/null"))))
    (is (= "unavailable" (:status (runner/check! *dir* "lint" spec))))
    (binding [*dir* (io/file *dir* "empty")]
      (is (= "unavailable" (:status (check (str "cat >/dev/null; echo '" valid "'"))))))))

(deftest output-byte-limit
  (doseq [[n status] [[65536 "passed"] [65537 "unavailable"]]]
    (is (= status (:status (check (str "cat >/dev/null; printf '{\"name\":\"lint\",\"status\":\"passed\",\"output\":\"'; "
                                      "dd if=/dev/zero bs=" n " count=1 2>/dev/null | tr '\\000' a; "
                                      "printf '\",\"duration\":42}'")))))))
