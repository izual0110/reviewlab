(ns config
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [org.rocksdb Options RocksDB]))

(defn- only-keys? [m allowed]
  (and (map? m) (every? allowed (keys m))))

(defn- check-settings [{:keys [analysis review] :or {analysis {} review {}} :as settings}]
  (when-not (and (only-keys? settings #{:analysis :review})
                 (only-keys? analysis #{:sast :dast})
                 (every? #(or (= % {:enabled true}) (= % {:enabled false})) (vals analysis))
                 (only-keys? review #{:max-suggestions})
                 (or (empty? review) (pos-int? (:max-suggestions review))))
    (throw (ex-info "Invalid analysis or review settings." {})))
  settings)

(defn load-config []
  (let [{:keys [workdir storage] :as config} (edn/read-string (slurp "config.edn" :encoding "UTF-8"))]
    (doseq [path [workdir (:path storage)]]
      (when-not (and (string? path) (not (str/blank? path)))
        (throw (ex-info "Expected workdir and storage.path in config.edn." {}))))
    (check-settings (dissoc config :workdir :storage))
    config))

(defn open-db [{:keys [workdir storage]}]
  (RocksDB/loadLibrary)
  (doseq [path [workdir (:path storage)]]
    (let [dir (io/file path)]
      (when-not (or (.mkdirs dir) (.isDirectory dir))
        (throw (ex-info "Cannot create data directory." {:path path})))))
  (with-open [options (doto (Options.) (.setCreateIfMissing true))]
    (RocksDB/open options ^String (:path storage))))

(defn- repo-key [repo]
  (.getBytes (str "config/github/" (str/lower-case repo)) StandardCharsets/UTF_8))

(defn save! [^RocksDB db repo settings]
  (.put db (repo-key repo) (.getBytes (pr-str (check-settings settings)) StandardCharsets/UTF_8)))

(defn for-repo [^RocksDB db defaults repo]
  (if-let [data (.get db (repo-key repo))]
    (merge-with merge defaults (check-settings (edn/read-string (String. ^bytes data StandardCharsets/UTF_8))))
    defaults))
(ns config)