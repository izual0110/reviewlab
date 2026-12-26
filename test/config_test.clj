(ns config-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [config :as config])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest trusted-defaults
  (let [defaults (config/load-config)
        remote (assoc defaults :worker ["ssh" "reviewlab-vm" "reviewlab-worker"])]
    (is (= :podman (:worker defaults)))
        (is (= {:local false :podman true} (config/check-mode defaults)))
    (is (= ["clojure"] (:profiles defaults)))
    (is (not (contains? defaults :checks)))
    (is (= {:tests {:enabled true} :lint {:enabled true}
            :sast {:enabled true} :dast {:enabled true}} (:analysis defaults)))
    (is (= {:profile "clojure" :timeout 300 :memory-mb 1024 :cpus 2} (:execution defaults)))
    (is (= {:source-days 1 :report-days 30} (:retention defaults)))
    (with-redefs [slurp (constantly (pr-str remote))]
      (is (= remote (config/load-config))))
    (doseq [invalid [{:web nil} {:web {:host " " :port 8080}}
                     {:web {:host "0.0.0.0" :port 0}} {:web {:host "0.0.0.0" :port 65536}}
                     {:worker []} {:worker :unknown} {:worker "sh"} {:worker ["ssh" nil]}
                     {:profiles []} {:profiles [" "]} {:profiles ["other"]}
                     {:checks {}} {:execution {:profile "clojure"}}
                     {:retention {:source-days 0 :report-days 30}}]]
      (with-redefs [slurp (constantly (pr-str (merge defaults invalid)))]
        (is (thrown? clojure.lang.ExceptionInfo (config/load-config)) (pr-str invalid))))))

(deftest repository-settings
  (let [root (.toFile (Files/createTempDirectory "reviewlab-" (make-array FileAttribute 0)))
        defaults (assoc (config/load-config)
                        :workdir (str (io/file root "workdir"))
                        :storage {:path (str (io/file root "db"))})]
    (try
      (with-open [db (config/open-db defaults)]
        (is (.isDirectory (io/file (:workdir defaults))))
        (is (= defaults (config/for-repo db defaults "org/repo")))
        (config/save! db "Org/Repo" {:analysis {:sast {:enabled false}} :review {:max-suggestions 3}})
        (doseq [invalid [nil [] {:analysis nil} {:workdir "other"} {:storage {}} {:web {:port 9999}} {:token "secret"}
                         {:worker ["sh"]} {:profiles ["other"]} {:checks {}} {:command ["sh"]}
                         {:analysis {:sast {:enabled "yes"}}} {:analysis {:unknown {:enabled true}}}
                         {:analysis {:tests {:enabled true :command ["sh"]}}}
                         {:execution {:command ["sh"]}} {:execution {:profile "other"}}
                         {:retention {:days 2}} {:review {:max-suggestions 0}}]]
          (is (thrown? clojure.lang.ExceptionInfo (config/save! db defaults "org/repo" invalid))
              (pr-str invalid))))
      (with-open [db (config/open-db defaults)]
        (is (= (-> defaults
                   (assoc-in [:analysis :sast :enabled] false)
                   (assoc-in [:review :max-suggestions] 3))
               (config/for-repo db defaults "org/repo")))
        (is (= defaults (config/for-repo db defaults "org/other")))
        (doseq [[section k low high] [[:execution :timeout 1 3600] [:execution :memory-mb 256 4096]
                                      [:execution :cpus 1 4] [:retention :source-days 1 365]
                                      [:retention :report-days 1 365]]]
          (doseq [v [low high]]
            (config/save! db defaults "org/repo" {section {k v}})
            (is (= (assoc-in defaults [section k] v) (config/for-repo db defaults "org/repo"))))
          (doseq [v [(dec low) (inc high) (double low) nil]]
            (is (thrown? clojure.lang.ExceptionInfo
                         (config/save! db defaults "org/repo" {section {k v}}))
                (pr-str [section k v]))))
        (let [custom (update defaults :profiles conj "other")]
          (config/save! db custom "org/repo" {:execution {:profile "other"}
                                              :analysis {:tests {:enabled false}}})
          (is (= (-> custom (assoc-in [:execution :profile] "other")
                     (assoc-in [:analysis :tests :enabled] false))
                 (config/for-repo db custom "org/repo")))
          (is (thrown? clojure.lang.ExceptionInfo (config/for-repo db defaults "org/repo"))))
        (config/save! db "org/repo" {})
        (is (= defaults (config/for-repo db defaults "org/repo"))))
      (finally
        (doseq [file (reverse (file-seq root))]
          (io/delete-file file))))))
(ns config-test)
