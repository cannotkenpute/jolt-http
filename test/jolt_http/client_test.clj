(ns jolt-http.client-test
  "Tests for jolt-http. The codec and URL namespaces are tested purely; the
  client is exercised end to end against a minimal loopback HTTP/1.1 server
  built on jolt.socket.native, so no network or external dependency is needed.
  Run with: jolt -M:test -m jolt-http.client-test"
  (:require [clojure.test :refer [deftest is testing run-tests]]
            [clojure.string :as str]
            [jolt.socket.native :as native]
            [jolt.ffi :as ffi]
            [jolt-http.url :as url]
            [jolt-http.codec :as codec]
            [jolt-http.client :as client]
            [jolt-http.server :as server]))

;; --- URL ---------------------------------------------------------------------
(deftest url-encoding
  (is (= "a%20b" (url/percent-encode "a b")))
  (is (= "caf%C3%A9" (url/percent-encode "café")))
  (is (= "azAZ09-._~" (url/percent-encode "azAZ09-._~")))
  (is (= "a=1&b=2" (url/format-query {:a 1 :b 2})))
  (is (= "q=a%20b&q=c" (url/format-query {:q ["a b" "c"]})))
  (is (nil? (url/format-query {})))
  (is (nil? (url/format-query nil))))

(deftest url-parse
  (is (= {:scheme "http" :host "example.com" :port nil :path "/" :query nil}
         (url/parse "http://example.com")))
  (is (= {:scheme "https" :host "example.com" :port 8443 :path "/a/b" :query "x=1"}
         (url/parse "https://example.com:8443/a/b?x=1")))
  (is (= {:scheme "http" :host "::1" :port 8080 :path "/" :query nil}
         (url/parse "http://[::1]:8080/")))
  (is (= {:scheme "https" :host "example.com" :port nil :path "/" :query nil}
         (url/parse "https://user:pass@example.com")))
  (is (thrown? Exception (url/parse "example.com")))
  (is (thrown? Exception (url/parse "ftp://example.com"))))

(deftest url-resolve-location
  (let [base (url/parse "https://example.com:8443/a/b/c?q=1")]
    (is (= "https://example.com:8443/z" (url/resolve-location base "/z")))
    (is (= "https://other.org/x" (url/resolve-location base "https://other.org/x")))
    (is (= "https://other.org/x" (url/resolve-location base "//other.org/x")))
    (is (= "https://example.com:8443/a/b/d" (url/resolve-location base "d")))))

;; --- codec -------------------------------------------------------------------
(defn- read!-of [byte-arrays]
  (let [state (volatile! (seq byte-arrays))]
    (fn [] (when-let [b (first @state)]
             (vreset! state (rest @state))
             b))))

(defn- ^bytes bs [s] (.getBytes s "ISO-8859-1"))

(deftest codec-build-request
  (let [req (codec/build-request-bytes
             {:method :get :scheme "http" :host "example.com" :port 80
              :path "/x" :query "a=1" :headers {} :body nil})
        s (String. req "ISO-8859-1")]
    (is (str/starts-with? s "GET /x?a=1 HTTP/1.1\r\n"))
    (is (str/includes? s "Host: example.com\r\n"))
    (is (str/includes? s "Connection: close\r\n"))
    (is (not (str/includes? s "Content-Length")))))

(deftest codec-build-request-port-and-body
  (let [req (codec/build-request-bytes
             {:method :post :scheme "https" :host "example.com" :port 8443
              :path "/submit" :query nil :headers {"X-Token" "abc"} :body "hi"})
        s (String. req "ISO-8859-1")]
    (is (str/starts-with? s "POST /submit HTTP/1.1\r\n"))
    (is (str/includes? s "Host: example.com:8443\r\n"))
    (is (str/includes? s "X-Token: abc\r\n"))
    (is (str/includes? s "Content-Length: 2\r\n"))
    (is (str/ends-with? s "\r\n\r\nhi"))))

(deftest codec-reserved-header-throws
  (is (thrown? Exception
               (codec/build-request-bytes
                {:method :get :scheme "http" :host "h" :port 80 :path "/"
                 :query nil :headers {"Content-Length" "999"} :body nil}))))

(deftest codec-fixed-length
  (let [r (codec/read-response
           (read!-of [(bs "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello")])
           :get)]
    (is (= 200 (:status r)))
    (is (= "OK" (:reason r)))
    (is (= "HTTP/1.1" (:version r)))
    (is (= "text/plain" (get-in r [:headers "content-type"])))
    (is (= "hello" (String. ^bytes (:body r) "UTF-8")))))

(deftest codec-chunked
  (let [r (codec/read-response
           (read!-of [(bs (str "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                              "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"))])
           :get)]
    (is (= "hello world" (String. ^bytes (:body r) "UTF-8")))))

(deftest codec-chunked-split-across-reads
  (let [r (codec/read-response
           (read!-of [(bs "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhe")
                      (bs "llo\r\n6\r\n world\r\n0\r\n\r\n")])
           :get)]
    (is (= "hello world" (String. ^bytes (:body r) "UTF-8")))))

(deftest codec-close-delimited
  (let [r (codec/read-response
           (read!-of [(bs "HTTP/1.1 200 OK\r\n\r\nhello world")])
           :get)]
    (is (= "hello world" (String. ^bytes (:body r) "UTF-8")))))

(deftest codec-head-bodyless
  (let [r (codec/read-response
           (read!-of [(bs "HTTP/1.1 200 OK\r\nContent-Length: 999\r\n\r\n")])
           :head)]
    (is (zero? (alength ^bytes (:body r))))))

(deftest codec-repeated-headers-coalesce
  (let [r (codec/read-response
           (read!-of [(bs "HTTP/1.1 200 OK\r\nSet-Cookie: a=1\r\nSet-Cookie: b=2\r\nContent-Length: 0\r\n\r\n")])
           :get)]
    (is (= "a=1,b=2" (get-in r [:headers "set-cookie"])))))

;; --- loopback test server ----------------------------------------------------
(defn- accept-one [fd]
  (let [[sa lenp] (native/alloc-sockaddr)]
    (try
      (native/c-accept fd sa lenp)
      (finally (ffi/free sa) (ffi/free lenp)))))

(defn- head-end-idx ^long [^bytes bs]
  (let [n (alength bs)]
    (loop [i 0]
      (if (> i (- n 4))
        -1
        (if (and (= 13 (aget bs i)) (= 10 (aget bs (inc i)))
                 (= 13 (aget bs (+ i 2))) (= 10 (aget bs (+ i 3))))
          i
          (recur (inc i)))))))

(defn- request-content-length [head]
  (let [low (str/lower-case head)]
    (when-let [i (str/index-of low "content-length:")]
      (when-let [e (str/index-of low "\r\n" i)]
        (parse-long (str/trim (subs low (+ i 15) e)))))))

(defn- read-request [fd]
  ;; reads one request (head + Content-Length body); returns {:head :body}
  (let [buf (ffi/alloc 65536)]
    (try
      (loop [acc (byte-array 0)]
        (if-let [he (when (>= (alength acc) 4) (head-end-idx acc))]
          (let [head (String. acc 0 he "ISO-8859-1")
                clen (or (request-content-length head) 0)
                body-start (+ he 4)
                need (+ body-start clen)]
            (loop [acc acc]
              (if (>= (alength acc) need)
                {:head head
                 :body (let [out (byte-array clen)]
                         (System/arraycopy acc body-start out 0 clen)
                         out)}
                (let [[got _] (native/c-recv fd buf 65536 0)]
                  (if (pos? got)
                    (let [more (ffi/read-array buf got)
                          merged (byte-array (+ (alength acc) got))]
                      (System/arraycopy acc 0 merged 0 (alength acc))
                      (System/arraycopy more 0 merged (alength acc) got)
                      (recur merged))
                    (recur acc))))))
          (let [[got _] (native/c-recv fd buf 65536 0)]
            (if (pos? got)
              (let [more (ffi/read-array buf got)
                    merged (byte-array (+ (alength acc) got))]
                (System/arraycopy acc 0 merged 0 (alength acc))
                (System/arraycopy more 0 merged (alength acc) got)
                (recur merged))
              {:head (String. acc "ISO-8859-1") :body (byte-array 0)}))))
      (finally (ffi/free buf)))))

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
     :body body
     :body-str (String. body "UTF-8")}))

(defn- serve-conn [fd responder]
  (let [{:keys [head body]} (read-request fd)
        resp (responder (parse-request head body))]
    (when resp
      (let [^bytes out (.getBytes (str resp) "ISO-8859-1")
            n (alength out)
            buf (ffi/alloc (max 1 n))]
        (try
          (ffi/write-array buf out)
          (loop [off 0]
            (when (< off n)
              (let [[sent _] (native/c-send fd (+ buf off) (- n off) native/msg-nosignal)]
                (when (pos? sent) (recur (+ off sent))))))
          (finally (ffi/free buf)))))))

(defn- start-server [responder]
  (let [{:keys [addrs error]} (native/resolve-addrs "127.0.0.1" 0 {:passive? true})]
    (when error (throw (ex-info "test server resolve failed" {:error error})))
    (let [a (first addrs)
          [fd se] (native/c-socket (:family a) (bit-or native/sock-stream (or native/sock-cloexec 0)) 0)]
      (when (neg? fd) (throw (ex-info "socket failed" {:error se})))
      (try
        (native/set-listener-reuse! fd)
        (let [[br be] (native/c-bind fd (:addr a) (:addrlen a))]
          (when (neg? br) (throw (ex-info "bind failed" {:error be}))))
        (let [[lr le] (native/c-listen fd 128)]
          (when (neg? lr) (throw (ex-info "listen failed" {:error le}))))
        (let [port (native/local-port fd)
              stop! (volatile! false)
              acceptor (future
                         (loop []
                           (when-not @stop!
                             (let [[cfd _] (accept-one fd)]
                               (if (pos? cfd)
                                 (do (future (try (serve-conn cfd responder)
                                                  (finally (native/c-close cfd))))
                                     (recur))
                                 (recur))))))]
          {:port port
           :stop! (fn [] (vreset! stop! true)
                    (native/c-close fd)
                    (future-cancel acceptor))})
        (finally (native/free-addrs! addrs))))))

(defmacro with-server [[port-sym responder] & body]
  `(let [srv# (start-server ~responder)]
     (try
       (let [~port-sym (:port srv#)]
         ~@body)
       (finally ((:stop! srv#))))))

;; --- client end-to-end -------------------------------------------------------
(deftest client-get
  (with-server [port (fn [_] "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello")]
    (let [r (client/get (str "http://127.0.0.1:" port "/x") {:timeout-ms 5000})]
      (is (= 200 (:status r)))
      (is (= "hello" (:body r)))
      (is (= "text/plain" (get-in r [:headers "content-type"]))))))

(deftest client-post-echo
  (with-server [port (fn [req]
                       (let [body (str "got method " (name (:method req)) ": " (:body-str req))]
                         (str "HTTP/1.1 200 OK\r\nContent-Length: " (count body) "\r\n\r\n" body)))]
    (let [r (client/post (str "http://127.0.0.1:" port "/submit") "payload=1" {:timeout-ms 5000})]
      (is (= 200 (:status r)))
      (is (str/starts-with? (:body r) "got method post: payload=1")))))

(deftest client-query-params
  (with-server [port (fn [req] (str "HTTP/1.1 200 OK\r\nContent-Length: "
                                    (count (:target req)) "\r\n\r\n" (:target req)))]
    (let [r (client/request {:method :get
                             :url (str "http://127.0.0.1:" port "/search")
                             :query-params {:q "a b" :n 2}}
                            {:timeout-ms 5000})]
      (is (= "/search?q=a%20b&n=2" (:body r))))))

(deftest client-not-found
  (with-server [port (fn [_] "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")]
    (let [r (client/get (str "http://127.0.0.1:" port "/missing") {:timeout-ms 5000})]
      (is (= 404 (:status r))))))

(deftest client-follows-redirect
  (with-server [port (fn [req]
                       (if (= "/start" (:target req))
                         "HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: 0\r\n\r\n"
                         "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"))]
    (let [r (client/get (str "http://127.0.0.1:" port "/start") {:timeout-ms 5000})]
      (is (= 200 (:status r)))
      (is (= "ok" (:body r))))))

(deftest client-no-redirect-when-disabled
  (with-server [port (fn [_] "HTTP/1.1 302 Found\r\nLocation: /x\r\nContent-Length: 0\r\n\r\n")]
    (let [r (client/get (str "http://127.0.0.1:" port "/") {:timeout-ms 5000 :follow-redirects false})]
      (is (= 302 (:status r))))))

(deftest client-chunked-response
  (with-server [port (fn [_] (str "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                                  "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"))]
    (let [r (client/get (str "http://127.0.0.1:" port "/") {:timeout-ms 5000})]
      (is (= "hello world" (:body r))))))

(deftest client-bytes-body
  (with-server [port (fn [_] "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc")]
    (let [r (client/get (str "http://127.0.0.1:" port "/") {:timeout-ms 5000 :as :bytes})]
      (is (bytes? (:body r)))
      (is (= "abc" (String. ^bytes (:body r) "UTF-8"))))))

;; --- server round-trip (client against jolt-http.server) ---------------------
(deftest server-roundtrip
  (let [port 18080
        srv (future (server/run-server
                     (fn [_] {:status 200 :headers {"Content-Type" "text/plain"}
                              :body "hello world"})
                     {:host "127.0.0.1" :port port}))]
    (Thread/sleep 300)
    (try
      (let [r (client/get (str "http://127.0.0.1:" port "/") {:timeout-ms 5000})]
        (is (= 200 (:status r)))
        (is (= "hello world" (:body r)))
        (is (= "text/plain" (get-in r [:headers "content-type"]))))
      (finally (future-cancel srv)))))

(defn -main [& _]
  (let [summary (run-tests 'jolt-http.client-test)]
    (println summary)
    (System/exit (if (and (zero? (:fail summary)) (zero? (:error summary))) 0 1))))
