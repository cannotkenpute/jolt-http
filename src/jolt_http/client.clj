(ns jolt-http.client
  "Explicit HTTP client for Jolt. One `request` call opens a connection, writes
  the request, reads one framed response, and closes. Plain HTTP runs over
  jolt.socket.native; HTTPS adds a verified OpenSSL TLS layer. No JVM, no
  java.net, no keep-alive pooling in v1 — the connection always sends
  `Connection: close`."
  (:require [clojure.string :as str]
            [jolt-http.url :as url]
            [jolt-http.transport :as transport]
            [jolt-http.tls :as tls]
            [jolt-http.codec :as codec])
  (:refer-clojure :exclude [get]))

(def default-timeout-ms 30000)
(def default-max-redirects 5)
(def ^:private redirect-statuses #{301 302 303 307 308})

(defn- open-connection [scheme host port opts]
  (if (= scheme "https")
    (tls/open host port opts)
    (transport/open host port opts)))

(defn- send-and-read [scheme host port method req]
  (let [conn (open-connection scheme host port req)]
    (try
      (codec/read-response
       (do ((:write! conn) (codec/build-request-bytes req))
           (:read! conn))
       method)
      (finally ((:close! conn))))))

(defn- assemble-url [{:keys [url query-params]}]
  (let [q (url/format-query query-params)]
    (if (seq q)
      (str url (if (str/includes? url "?") "&" "?") q)
      url)))

(defn- decode-body [resp as]
  (let [^bytes b (:body resp)]
    (assoc resp :body (if (= as :bytes) b (String. b "UTF-8")))))

(defn request
  "Send one HTTP request.

  req: {:method (default :get), :url (absolute http/https), :headers (map),
        :query-params (map, appended to the URL), :body (string or byte array)}.

  opts: {:timeout-ms (default 30000; connect + read),
         :connect-timeout-ms / :read-timeout-ms (override the shared timeout),
         :follow-redirects (default true),
         :max-redirects (default 5),
         :as (:string default, or :bytes)}.

  Returns {:version :status :reason :headers :body}, where :headers maps
  lower-case names to strings and :body is a UTF-8 string (or a byte array with
  :as :bytes). Redirects are followed up to :max-redirects times: 301/302/303
  switch to GET, 307/308 preserve the method and body."
  ([] (request {}))
  ([req] (request req {}))
  ([{:keys [method url headers query-params body] :as req} opts]
   (when-not url (throw (ex-info "request requires :url" {})))
   (let [{:keys [timeout-ms connect-timeout-ms read-timeout-ms follow-redirects
                 max-redirects as]}
         (merge {:timeout-ms default-timeout-ms
                 :follow-redirects true
                 :max-redirects default-max-redirects
                 :as :string}
                opts)
         conn-opts {:connect-timeout-ms (or connect-timeout-ms timeout-ms)
                    :read-timeout-ms (or read-timeout-ms timeout-ms)
                    :write-timeout-ms (or read-timeout-ms timeout-ms)}
         method (or method :get)
         start-url (assemble-url req)]
     (loop [target start-url
            method method
            body body
            n 0]
       (let [parsed (url/parse target)
             scheme (:scheme parsed)
             host (:host parsed)
             port (or (:port parsed) (url/default-ports scheme))
             resp (send-and-read scheme host port method
                                 (merge conn-opts
                                        {:method method
                                         :scheme scheme :host host :port port
                                         :path (:path parsed) :query (:query parsed)
                                         :headers headers :body body}))]
         (if (and follow-redirects
                  (contains? redirect-statuses (:status resp))
                  (< n max-redirects)
                  (get-in resp [:headers "location"]))
           (let [loc (get-in resp [:headers "location"])
                 next-url (url/resolve-location parsed loc)]
             (if (contains? #{301 302 303} (:status resp))
               (recur next-url :get nil (inc n))
               (recur next-url method body (inc n))))
           (decode-body resp as)))))))

(defn get     [url & [opts]] (request {:method :get     :url url} opts))
(defn head    [url & [opts]] (request {:method :head    :url url} opts))
(defn options [url & [opts]] (request {:method :options :url url} opts))
(defn delete  [url & [opts]] (request {:method :delete  :url url} opts))
(defn post    [url body & [opts]] (request {:method :post   :url url :body body} opts))
(defn put     [url body & [opts]] (request {:method :put    :url url :body body} opts))
(defn patch   [url body & [opts]] (request {:method :patch  :url url :body body} opts))
