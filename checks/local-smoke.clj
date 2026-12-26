;; Run against a trusted Reviewlab checkout, not the server on port 8080.
(require '[config :as config] '[web :as web])
(import '[java.net URI] '[java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
        '[java.nio.file Files FileVisitOption]
        '[java.nio.file.attribute FileAttribute]
        '[java.time Duration])

(let [dir (Files/createTempDirectory "reviewlab-smoke-" (make-array FileAttribute 0))
      defaults (assoc (config/load-config) :web {:host "127.0.0.1" :port 0}
                      :workdir (str dir "/work") :storage {:path (str dir "/db")})
      app (web/start defaults nil 0)]
  (try
    (with-open [client (HttpClient/newHttpClient)]
      (let [request (-> (HttpRequest/newBuilder (URI/create (:url app)))
                        (.timeout (Duration/ofSeconds 5)) .build)
            response (.send client request (HttpResponse$BodyHandlers/discarding))
            header #(.orElse (.firstValue (.headers response) %) "")
            csp (header "Content-Security-Policy")
            nosniff (header "X-Content-Type-Options")]
        (println "HTTP" (.statusCode response))
        (println "Content-Security-Policy:" csp)
        (println "X-Content-Type-Options:" nosniff)
        (when-not (and (= 200 (.statusCode response)) (not (.isBlank csp)) (.equalsIgnoreCase nosniff "nosniff"))
          (throw (ex-info "Unexpected HTTP response" {})))))
    (finally
      (web/stop app)
      (with-open [paths (Files/walk dir (make-array FileVisitOption 0))]
        (doseq [path (reverse (iterator-seq (.iterator paths)))] (Files/deleteIfExists path))))))
