(ns config-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [config :as config])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest repository-settings
  (let [root (.toFile (Files/createTempDirectory "reviewlab-" (make-array FileAttribute 0)))
        defaults (assoc (config/load-config)
                        :workdir (str (io/file root "workdir"))
                        :storage {:path (str (io/file root "db"))})]
    (try
      (with-open [db (config/open-db defaults)]
        (is (.isDirectory (io/file (:workdir defaults))))
        (is (= defaults (config/for-repo db defaults "org/repo")))
        (config/save! db "Org/Repo" {:analysis {:sast {:enabled true}} :review {:max-suggestions 3}})
        (doseq [invalid [{:workdir "other"} {:token "secret"} {:analysis {:sast {:enabled "yes"}}}
                         {:review {:max-suggestions 0}}]]
          (is (thrown? clojure.lang.ExceptionInfo (config/save! db "org/repo" invalid)))))
      (with-open [db (config/open-db defaults)]
        (is (= (-> defaults
                   (assoc-in [:analysis :sast :enabled] true)
                   (assoc-in [:review :max-suggestions] 3))
               (config/for-repo db defaults "org/repo")))
        (is (= defaults (config/for-repo db defaults "org/other")))
        (config/save! db "org/repo" {})
        (is (= defaults (config/for-repo db defaults "org/repo"))))
      (finally
        (doseq [file (reverse (file-seq root))]
          (io/delete-file file))))))
(ns config-test)
