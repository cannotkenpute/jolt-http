(ns hello-world
  "A minimal Jolt app served with jolt-http: every request answers with plain
  text 'hello world' (not HTML). Run with:
  jolt -M:examples -m hello-world [port]   (default port 8080)"
  (:require [jolt-http.server :as server]))

(defn handler
  "Respond to every request with 'hello world' as text/plain."
  [_request]
  {:status 200
   :headers {"Content-Type" "text/plain"}
   :body "hello world"})

(defn -main [& args]
  (let [port (parse-long (or (first args) "8080"))]
    (server/run-server handler {:host "127.0.0.1" :port port})))
