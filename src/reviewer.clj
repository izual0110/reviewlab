(ns reviewer
  (:gen-class)
  (:require [clojure.string :as str]))

(defn replacement [line]
  (when (and (re-find #"^[ \t]*;;[A-Za-z]" line)
             (not (str/includes? line "```")))
    (str/replace-first line ";;" ";; ")))

(defn -main [& _args]
  (binding [*out* *err*]
    (println "GitHub review is not implemented yet. No requests sent."))
  (System/exit 1))
