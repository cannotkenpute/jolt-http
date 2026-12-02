(ns jolt-http.server
  "A minimal blocking HTTP/1.1 server for Jolt over jolt.socket.native. The
  acceptor blocks in accept() and hands each connection to a future, so every
  request is served on its own thread. Small services and demos only — for a
  production server see ring-chez-adapter."
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]
            [jolt.socket.native :as native]))

(def ^:private status-text
  {200 "OK" 201 "Created" 204 "No Content" 301 "Moved Permanently"
   302 "Found" 303 "See Other" 304 "Not Modified" 400 "Bad Request"
   401 "Unauthorized" 403 "Forbidden" 404 "Not Found" 405 "Method Not Allowed"
   500 "Internal Server Error" 503 "Service Unavailable"})

(defn- concat-bytes [arrays]
  (let [total (reduce + 0 (map #(alength ^bytes %) arrays))
        out (byte-array total)]
    (loop [as (seq arrays) off 0]
      (if-not as
        out
        (let [^bytes a (first as)]
          (System/arraycopy a 0 out off (alength a))
          (recur (next as) (+ off (alength a))))))))

(defn- head-end
  "Index of the \\r\\n\\r\\n terminator in bs[0,n), or nil."
  [^bytes bs]
  (let [n (alength bs)]
    (loop [i 0]
      (when (<= i (- n 4))
        (if (and (= 13 (aget bs i)) (= 10 (aget bs (inc i)))
                 (= 13 (aget bs (+ i 2))) (= 10 (aget bs (+ i 3))))
          i
          (recur (inc i)))))))

(defn- content-length [head]
  (let [low (str/lower-case head)]
    (when-let [i (str/index-of low "content-length:")]
      (when-let [e (str/index-of low "\r\n" i)]
        (parse-long (str/trim (subs low (+ i 15) e)))))))

(declare read-some)

(defn- read-request
  "Read one request: {:head string :body byte-array}. Reads until the head
  terminator, then a Content-Length body (0 when absent)."
  [fd]
  (let [buf (ffi/alloc 65536)]
    (try
      (loop [acc (byte-array 0)]
        (if-let [he (head-end acc)]
          (let [head (String. acc 0 he "ISO-8859-1")
                clen (or (content-length head) 0)
                body-start (+ he 4)
                need (+ body-start clen)]
            (loop [acc acc]
              (if (>= (alength acc) need)
                {:head head
                 :body (let [out (byte-array clen)]
                         (System/arraycopy acc body-start out 0 clen)
                         out)}
                (if-let [more (read-some fd buf)]
                  (recur (concat-bytes [acc more]))
                  {:head head :body (byte-array 0)}))))
          (if-let [more (read-some fd buf)]
            (recur (concat-bytes [acc more]))
            {:head (String. acc "ISO-8859-1") :body (byte-array 0)})))
      (finally (ffi/free buf)))))

(defn- read-some [fd buf]
  (let [[got _] (native/c-recv fd buf 65536 0)]
    (when (pos? got) (ffi/read-array buf got))))

(defn- parse-request [head ^bytes body]
  (let [lines (str/split (or head "") #"\r\n")
        parts (str/split (or (first lines) "") #" ")
        headers (reduce (fn [m line]
                          (if-let [c (str/index-of line ":")]
                            (assoc m (str/lower-case (str/trim (subs line 0 c)))
                                   (str/trim (subs line (inc c))))
                            m))
                        {} (rest lines))]
    {:method (keyword (str/lower-case (or (first parts) "get")))
     :target (or (second parts) "/")
     :headers headers
     :body body}))

(defn- send-bytes [fd ^bytes data]
  (let [n (alength data) buf (ffi/alloc (max 1 n))]
    (try
      (ffi/write-array buf data)
      (loop [off 0]
        (when (< off n)
          (let [[sent e] (native/c-send fd (+ buf off) (- n off) native/msg-nosignal)]
            (cond
              (pos? sent) (recur (+ off sent))
              (native/eintr? e) (recur off)
              :else nil))))
      (finally (ffi/free buf)))))

(defn response-bytes
  "Encode a response map {:status :headers :body} into the bytes to send. The
  server owns Content-Length and Connection (close). :body is a string or byte
  array."
  [{:keys [status headers body]}]
  (let [status (or status 200)
        ^bytes body-bytes (cond
                            (nil? body) (byte-array 0)
                            (string? body) (.getBytes ^String body "UTF-8")
                            (bytes? body) body
                            :else (.getBytes ^String (str body) "UTF-8"))
        sb (StringBuilder.)]
    (.append sb (str "HTTP/1.1 " status " " (get status-text status "OK") "\r\n"))
    (doseq [[k v] (or headers {})]
      (let [kname (if (keyword? k) (name k) (str k))]
        (when-not (contains? #{"content-length" "connection" "transfer-encoding"}
                             (str/lower-case kname))
          (if (vector? v)
            (doseq [vv v] (.append sb (str kname ": " vv "\r\n")))
            (.append sb (str kname ": " v "\r\n"))))))
    (.append sb (str "Content-Length: " (alength body-bytes) "\r\n"))
    (.append sb "Connection: close\r\n\r\n")
    (let [head (.getBytes (.toString sb) "UTF-8")]
      (concat-bytes [head body-bytes]))))

(defn- accept-one [fd]
  (let [[sa lenp] (native/alloc-sockaddr)]
    (try (native/c-accept fd sa lenp)
         (finally (ffi/free sa) (ffi/free lenp)))))

(defn- serve [handler fd]
  (try
    (let [{:keys [head body]} (read-request fd)
          response (handler (parse-request head body))]
      (when response
        (send-bytes fd (response-bytes response))))
    (catch Throwable t
      (.printStackTrace ^Throwable t))
    (finally (native/c-close fd))))

(defn run-server
  "Serve `handler` forever. handler: (fn [request] response), where request =
  {:method :target :headers :body} and response = {:status :headers :body}.
  opts: {:host (default \"127.0.0.1\") :port (default 8080)}. Blocks the calling
  thread in an accept loop; each connection is served on a future."
  ([handler] (run-server handler {}))
  ([handler {:keys [host port]}]
   (let [host (or host "127.0.0.1")
         port (or port 8080)
         {:keys [addrs error message]} (native/resolve-addrs host port {:passive? true})]
     (when error
       (throw (ex-info (str "could not resolve " host ": " message) {:host host :error error})))
     (let [a (first addrs)
           [fd se] (native/c-socket (:family a) (bit-or native/sock-stream (or native/sock-cloexec 0)) 0)]
       (when (neg? fd) (throw (ex-info "socket() failed" {:error se})))
       (try
         (native/set-listener-reuse! fd)
         (let [[br be] (native/c-bind fd (:addr a) (:addrlen a))]
           (when (neg? br) (throw (ex-info "bind() failed" {:error be :port port}))))
         (let [[lr le] (native/c-listen fd 128)]
           (when (neg? lr) (throw (ex-info "listen() failed" {:error le}))))
         (println (str "jolt-http listening on http://" host ":" port))
         (flush)
         (loop []
           (let [[cfd _] (accept-one fd)]
             (when (pos? cfd)
               (future (serve handler cfd))
               (recur))))
         (finally (native/c-close fd) (native/free-addrs! addrs)))))))
