(ns ai
  (:require [review-contract :as contract]
            [clojure.string :as str]
            [reviewer :as reviewer]
            [runner :as runner]))

(defn enabled? [repo]
  (contains? (set (map str/trim (str/split (or (System/getenv "AI_REPOS") "") #","))) repo))

(defn- configuration []
  {:base_url (System/getenv "AI_BASE_URL") :model (System/getenv "AI_MODEL")
   :prompt (System/getenv "AI_PROMPT")
   :api_key (str/trim (slurp "/run/secrets/AI_API_KEY" :encoding "UTF-8"))})

(defn- invoke! [execution files]
  (try
    (let [config (configuration)]
      (if (some str/blank? (vals config))
        {:status "unavailable"}
        (let [{:keys [output] :as result} (runner/ai! execution (:base_url config) (contract/encode (assoc config :files files)))]
          (if output (contract/report files output) result))))
    (catch InterruptedException e (throw e))
    (catch Exception _ {:status "unavailable"})))

(defn review! [token pr execution]
  (let [files (vec (for [{:keys [filename patch additions] :as file} (:files pr)
                         :when (and (reviewer/eligible? file) (pos-int? additions))]
                     {:path filename :patch patch}))]
    (cond
      (empty? files) {:status "skipped" :reason "No eligible additions."}
      (some #(str/blank? (:patch %)) files) {:status "skipped" :reason "Missing patch."}
      (> (alength ^bytes (contract/encode files)) 131072) {:status "skipped" :reason "Diff exceeds 128 KiB."}
      :else (do (reviewer/verify-pr! token pr)
                (invoke! execution files)))))
(ns ai)