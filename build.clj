(ns build
  (:require [clojure.tools.build.api :as b]))

(defn uber [_]
  (let [opts {:basis (b/create-basis {:project "deps.edn"})
              :class-dir "target/classes"}]
    (b/delete {:path (:class-dir opts)})
    (b/copy-dir (assoc opts :src-dirs ["resources" "src"] :target-dir (:class-dir opts)))
    (b/compile-clj (assoc opts :ns-compile '[reviewer]))
    (b/uber (assoc opts :uber-file "target/reviewlab.jar" :main 'reviewer))))
