(ns jolt-http.codec
  "HTTP/1.1 codec: build a request on the wire and read a framed response from a
  `read!` function (byte-array | nil). Framing follows RFC 9112: Content-Length
  when declared, else chunked, else close-delimited; a bodyless status (1xx/204/
  304) or a HEAD request carries no body."
  (:require [clojure.string :as str]))

(def ^:private max-head-bytes 65536)

(defn- concat-bytes [arrays]
  (let [total (reduce + 0 (map #(alength ^bytes %) arrays))
        out (byte-array total)]
    (loop [as (seq arrays) off 0]
      (if-not as
        out
        (let [^bytes a (first as)]
          (System/arraycopy a 0 out off (alength a))
          (recur (next as) (+ off (alength a))))))))

(defn- subbytes ^bytes [^bytes ba start end]
  (let [out (byte-array (- end start))]
    (dotimes [i (- end start)]
      (aset out i (aget ba (+ start i))))
    out))

(defn- ensure-capacity [^bytes acc have need]
  (if (<= need (alength acc))
    acc
    (let [out (byte-array (max need (* 2 (alength acc))))]
      (System/arraycopy acc 0 out 0 have)
      out)))

;; --- request -----------------------------------------------------------------
(def default-user-agent
  (str "jolt-http/0.1 (jolt " (or (System/getProperty "jolt.version") "jolt") ")"))

(defn- header-safe? [s]
  (let [t (str s)]
    (not (or (str/includes? t "\r") (str/includes? t "\n")))))

(defn- host-header [host port scheme]
  (if (= port (get {"http" 80 "https" 443} scheme))
    host
    (str host ":" port)))

;; Header names the library owns: the request line and framing come from the URL
;; and body, never from a caller-supplied header.
(def ^:private reserved-headers #{"host" "content-length" "connection" "transfer-encoding"})

(defn- emit-user-headers [headers]
  (let [sb (StringBuilder.)]
    (doseq [[k v] headers]
      (let [kname (if (keyword? k) (name k) (str k))
            kn (str/lower-case kname)]
        (when (reserved-headers kn)
          (throw (ex-info (str "header " kn " is managed by the library")
                          {:header kname})))
        (when-not (and (header-safe? kname) (header-safe? (str v)))
          (throw (ex-info (str "header name/value contains CR or LF: " kname)
                          {:header kname})))
        (if (vector? v)
          (doseq [vv v] (.append sb (str kname ": " vv "\r\n")))
          (.append sb (str kname ": " v "\r\n")))))
    (.toString sb)))

(defn body-bytes [body]
  (cond
    (nil? body) nil
    (string? body) (.getBytes ^String body "UTF-8")
    (bytes? body) body
    :else (.getBytes ^String (str body) "UTF-8")))

(defn build-request-bytes
  "Encode a request map into the bytes to write. req:
  {:method :host :port :path :query :headers :body}. The library owns Host,
  Content-Length and Connection (close, v1 has no keep-alive); a caller header
  with those names throws."
  [{:keys [method scheme host port path query headers body]}]
  (let [m (str/upper-case (name (or method :get)))
        target (str path (when (seq query) (str "?" query)))
        ^bytes body (body-bytes body)
        sb (StringBuilder.)]
    (.append sb (str m " " target " HTTP/1.1\r\n"))
    (.append sb (str "Host: " (host-header host port scheme) "\r\n"))
    (.append sb (str "User-Agent: " default-user-agent "\r\n"))
    (.append sb "Accept: */*\r\n")
    (.append sb (emit-user-headers headers))
    (when body (.append sb (str "Content-Length: " (alength body) "\r\n")))
    (.append sb "Connection: close\r\n\r\n")
    (let [head (.getBytes (.toString sb) "UTF-8")]
      (if body (concat-bytes [head body]) head))))

;; --- response ----------------------------------------------------------------
(defn- head-end [^bytes bs have]
  (let [last-start (- have 4)]
    (loop [i 0]
      (when (<= i last-start)
        (if (and (= 13 (aget bs i)) (= 10 (aget bs (inc i)))
                 (= 13 (aget bs (+ i 2))) (= 10 (aget bs (+ i 3))))
          i
          (recur (inc i)))))))

(defn- parse-status-line [line]
  (let [parts (str/split (or line "") #"\s+")]
    {:version (nth parts 0 nil)
     :status  (some-> (nth parts 1 nil) parse-long)
     :reason  (str/join " " (drop 2 parts))}))

(defn- parse-head ^bytes [head]
  (let [s (String. head "ISO-8859-1")
        lines (str/split s #"\r\n")
        {:keys [version status reason]} (parse-status-line (first lines))
        headers (reduce
                 (fn [m line]
                   (if-let [c (str/index-of line ":")]
                     (let [k (str/lower-case (str/trim (subs line 0 c)))
                           v (str/trim (subs line (inc c)))]
                       (if-let [prev (get m k)]
                         (assoc m k (str prev "," v))
                         (assoc m k v)))
                     m))
                 {} (rest lines))]
    {:version version :status status :reason reason :headers headers}))

(defn- read-into [read! acc have]
  (if-let [chunk (read!)]
    (let [n (alength ^bytes chunk)
          acc (ensure-capacity acc have (+ have n))]
      (System/arraycopy chunk 0 acc have n)
      [acc (+ have n)])
    nil))

(defn- read-head [read!]
  (loop [acc (byte-array 1024) have 0]
    (if-let [idx (head-end acc have)]
      {:head (subbytes acc 0 idx) :rest (subbytes acc (+ idx 4) have)}
      (if (> have max-head-bytes)
        (throw (ex-info "response head too large" {:limit max-head-bytes}))
        (if-let [[a h] (read-into read! acc have)]
          (recur a h)
          (throw (ex-info "connection closed before response head" {})))))))

(defn- read-fixed [read! ^bytes buf n]
  (loop [acc buf have (alength buf)]
    (if (>= have n)
      (subbytes acc 0 n)
      (if-let [[a h] (read-into read! acc have)]
        (recur a h)
        (throw (ex-info (str "connection closed mid-body: expected " n " bytes, got " have)
                        {:expected n :got have}))))))

(defn- read-eof [read! ^bytes buf]
  (loop [acc buf have (alength buf)]
    (if-let [[a h] (read-into read! acc have)]
      (recur a h)
      (subbytes acc 0 have))))

(defn- crlf-index [^bytes bs from have]
  (loop [i from]
    (cond
      (>= (inc i) have) nil
      (and (= 13 (aget bs i)) (= 10 (aget bs (inc i)))) i
      :else (recur (inc i)))))

(defn- chunk-size [^bytes bs start end]
  (loop [i start v 0 any false]
    (if (= i end)
      (when any v)
      (let [b (bit-and 0xff (aget bs i))]
        (cond
          (= b 59) (when any v)                                  ; ';' extension
          (<= 48 b 57)  (recur (inc i) (+' (*' v 16) (- b 48)) true)
          (<= 97 b 102) (recur (inc i) (+' (*' v 16) (- b 87)) true)
          (<= 65 b 70)  (recur (inc i) (+' (*' v 16) (- b 55)) true)
          :else nil)))))

(defn- read-chunked [read! ^bytes buf]
  (let [out (java.io.ByteArrayOutputStream.)]
    (loop [acc buf have (alength buf) pos 0]
      (if-let [crlf (crlf-index acc pos have)]
        (let [size (chunk-size acc pos crlf)]
          (when-not size (throw (ex-info "bad chunk size" {})))
          (if (zero? size)
            (.toByteArray out)                      ; 0 chunk: done (trailers ignored)
            (let [start (+ crlf 2)
                  need (+ start size 2)]
              (if (< have need)
                (if-let [[a h] (read-into read! acc have)]
                  (recur a h pos)
                  (throw (ex-info "truncated chunk" {})))
                (do
                  (.write out acc start size)
                  (recur acc have need))))))
        (if-let [[a h] (read-into read! acc have)]
          (recur a h pos)
          (throw (ex-info "connection closed in chunk size" {})))))))

(defn read-response
  "Read one full response over `read!` (byte-array | nil at EOF) and return
  {:version :status :reason :headers :body}, where :body is a byte array and
  :headers a map of lower-case name -> string (repeats comma-joined). `method`
  is the request method as a keyword; a HEAD response has no body. Throws on a
  malformed or truncated response."
  [read! method]
  (let [{:keys [head rest]} (read-head read!)
        parsed (parse-head head)
        status (or (:status parsed)
                   (throw (ex-info "malformed status line" {:head (String. head "ISO-8859-1")})))
        headers (:headers parsed)
        te (get headers "transfer-encoding")
        cl (get headers "content-length")
        chunked? (and te (str/includes? (str/lower-case te) "chunked"))
        bodyless? (or (= method :head)
                      (<= 100 status 199)
                      (= 204 status)
                      (= 304 status))]
    (assoc parsed :body
           (cond
             bodyless? (byte-array 0)
             chunked? (read-chunked read! rest)
             cl (read-fixed read! rest
                            (or (parse-long (str/trim cl))
                                (throw (ex-info "bad Content-Length" {:value cl}))))
             :else (read-eof read! rest)))))
