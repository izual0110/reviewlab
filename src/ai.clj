(ns ai
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [reviewer :as reviewer]
            [runner :as runner])
  (:import [java.nio.charset StandardCharsets]))

(defn enabled? [repo]
  (contains? (set (map str/trim (str/split (or (System/getenv "AI_REPOS") "") #","))) repo))

(defn- encode [value]
  (.getBytes (json/write-str value :escape-unicode false :escape-slash false) StandardCharsets/UTF_8))

(defn- report [files text]
  (let [invalid {:status "invalid report"}]
    (try
      (let [{:keys [findings] :as result} (json/read-str text :key-fn keyword :extra-data-fn (constantly nil))
            allowed (set (for [{:keys [path patch]} files, [line] (reviewer/added-lines patch)] [path line]))]
        (if (and (= #{:findings} (set (keys result))) (vector? findings) (<= (count findings) 50)
                 (every? (fn [{:keys [path line message] :as item}]
                           (and (= #{:path :line :message} (set (keys item)))
                                (pos-int? line) (allowed [path line])
                                (string? message) (not (str/blank? message))
                                (<= (.codePointCount ^String message 0 (count message)) 2000)))
                         findings))
          {:status "passed" :findings findings}
          invalid))
      (catch Exception _ invalid))))

(defn- configuration []
  {:base_url (System/getenv "AI_BASE_URL") :model (System/getenv "AI_MODEL")
   :prompt (System/getenv "AI_PROMPT")
   :api_key (str/trim (slurp "/run/secrets/AI_API_KEY" :encoding "UTF-8"))})

(defn- invoke! [execution files]
  (try
    (let [config (configuration)]
      (if (some str/blank? (vals config))
        {:status "unavailable"}
        (let [{:keys [output] :as result} (runner/ai! execution (:base_url config) (encode (assoc config :files files)))]
          (if output (report files output) result))))
    (catch InterruptedException e (throw e))
    (catch Exception _ {:status "unavailable"})))

(defn review! [token pr execution]
  (let [files (vec (for [{:keys [filename patch additions] :as file} (:files pr)
                         :when (and (reviewer/eligible? file) (pos-int? additions))]
                     {:path filename :patch patch}))]
    (cond
      (empty? files) {:status "skipped" :reason "No eligible additions."}
      (some #(str/blank? (:patch %)) files) {:status "skipped" :reason "Missing patch."}
      (> (alength ^bytes (encode files)) 131072) {:status "skipped" :reason "Diff exceeds 128 KiB."}
      :else (do (reviewer/verify-pr! token pr)
                (invoke! execution files)))))
(ns ai)