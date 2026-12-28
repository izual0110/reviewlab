(ns config
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [org.rocksdb Options RocksDB]))

(defn- only-keys? [m allowed]
  (and (map? m) (every? allowed (keys m))))

(defn- in-range? [n low high]
  (and (integer? n) (<= low n high)))

(defn- check-settings [profiles settings]
  (when-not (and (only-keys? settings #{:analysis :execution :retention :review})
                 (every? map? (vals settings)))
    (throw (ex-info "Invalid settings sections." {})))
  (doseq [[section options] settings
          [k v] options]
    (when-not (case section
                :analysis (and (#{:tests :lint :sast :dast} k)
                               (or (= v {:enabled true}) (= v {:enabled false})))
                :execution (case k
                             :profile (and (string? v) (contains? profiles v))
                             :timeout (in-range? v 1 3600)
                             :memory-mb (in-range? v 256 4096)
                             :cpus (in-range? v 1 4)
                             false)
                :retention (and (= :report-days k) (in-range? v 1 365))
                :review (and (= k :max-suggestions) (in-range? v 1 9007199254740991)))
      (throw (ex-info "Invalid setting." {:section section :key k}))))
  settings)

(defn- nonblank? [s]
  (and (string? s) (not (str/blank? s))))

(defn load-config []
  (let [{:keys [web workdir storage profiles] :as config}
        (edn/read-string (slurp (io/resource "config.edn") :encoding "UTF-8"))]
    (when-not (and (only-keys? web #{:host :port}) (nonblank? (:host web)) (in-range? (:port web) 1 65535))
      (throw (ex-info "Expected web.host and web.port (1–65535) in config.edn." {})))
    (when-not (and (nonblank? workdir) (only-keys? storage #{:path}) (nonblank? (:path storage)))
      (throw (ex-info "Expected workdir and storage.path in config.edn." {})))
    (when-not (and (map? profiles) (seq profiles) (every? nonblank? (keys profiles))
                   (every? #(and (map? %) (seq %)) (vals profiles)))
      (throw (ex-info "Invalid profiles in config.edn." {})))
    (check-settings profiles (dissoc config :web :workdir :storage :profiles))
    (when-not (and (= 4 (count (:analysis config))) (= 4 (count (:execution config)))
                   (get-in config [:retention :report-days]) (:max-suggestions (:review config)))
      (throw (ex-info "Missing defaults in config.edn." {})))
    config))

(defn web-config [defaults env]
  (let [mode (get env "REVIEWLAB_MODE" "host")
        host (case mode
               "host" (get-in defaults [:web :host])
               ("devcontainer" "production") (get env "HOSTNAME"))
        port (if-let [value (get env "REVIEWLAB_PORT")]
               (parse-long value)
               (get-in defaults [:web :port]))]
    (when-not (nonblank? host)
      (throw (ex-info "Missing container hostname." {})))
    (when-not (in-range? port 1 65535)
      (throw (ex-info "Expected REVIEWLAB_PORT between 1 and 65535." {})))
    (assoc defaults :web {:host host :port port})))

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

(defn saved-repos [^RocksDB db]
  (let [prefix (repo-key "")]
    (with-open [it (.newIterator db)]
      (.seek it prefix)
      (loop [repos []]
        (let [key (when (.isValid it) (String. (.key it) StandardCharsets/UTF_8))]
          (if (and key (str/starts-with? key "config/github/"))
            (do (.next it) (recur (conj repos (subs key (alength prefix)))))
            (do (.status it) repos)))))))

(defn save!
  ([db repo settings] (save! db (load-config) repo settings))
  ([^RocksDB db defaults repo settings]
   (check-settings (:profiles defaults) settings)
   (.put db (repo-key repo) (.getBytes (pr-str settings) StandardCharsets/UTF_8))))

(defn for-repo [^RocksDB db defaults repo]
  (if-let [data (.get db (repo-key repo))]
    (let [saved (edn/read-string (String. ^bytes data StandardCharsets/UTF_8))
          settings (cond-> saved
                     (map? (:retention saved)) (update :retention dissoc :source-days))]
      (merge-with merge defaults (check-settings (:profiles defaults) settings)))
    defaults))
