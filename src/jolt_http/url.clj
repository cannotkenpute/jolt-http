(ns jolt-http.url
  "URL parsing, percent-encoding and query-string building (RFC 3986), with no
  dependencies beyond clojure.core and clojure.string."
  (:require [clojure.string :as str]))

(def default-ports
  "Scheme -> default port when the authority does not name one."
  {"http" 80 "https" 443})

(def ^:private hex-digits "0123456789ABCDEF")

(defn- byte-hex
  "The two-uppercase-hex-digit form of an octet."
  [^long b]
  (let [b (bit-and b 0xff)]
    (str (nth hex-digits (bit-shift-right b 4))
         (nth hex-digits (bit-and b 0xf)))))

(defn- unreserved?
  "RFC 3986 §2.3: ALPHA / DIGIT / - . _ ~."
  [^char c]
  (or (<= (int \a) (int c) (int \z))
      (<= (int \A) (int c) (int \Z))
      (<= (int \0) (int c) (int \9))
      (contains? #{\- \. \_ \~} c)))

(defn percent-encode
  "Percent-encode a string: unreserved characters pass through, every other
  byte (UTF-8 encoded) becomes %XX."
  [s]
  (let [sb (StringBuilder.)]
    (doseq [^char c (str s)]
      (if (unreserved? c)
        (.append sb c)
        (doseq [^byte b (.getBytes ^String (str c) "UTF-8")]
          (.append sb "%")
          (.append sb (byte-hex (int b))))))
    (.toString sb)))

(defn format-query
  "Encode params into a query string (no leading '?'), or nil when empty.
  params: a map of key -> value. A key is a keyword or string; a value is
  anything printable. A vector value repeats the key once per element; a nil
  value is dropped."
  [params]
  (let [pairs (mapcat
               (fn [[k v]]
                 (let [k (percent-encode (if (keyword? k) (name k) (str k)))
                       vv (if (vector? v) v [v])]
                   (for [x vv :when (some? x)]
                     (str k "=" (percent-encode (str x))))))
               params)]
    (when (seq pairs) (str/join "&" pairs))))

(defn- parse-authority
  "authority -> {:host :port}. Handles host:port, [v6]:port, and a leading
  userinfo (user[:pass]@) which is discarded."
  [authority]
  (let [authority (if-let [at (str/last-index-of authority "@")]
                    (subs authority (inc at))
                    authority)]
    (if (str/starts-with? authority "[")
      (let [close (str/index-of authority "]")]
        (when-not close
          (throw (ex-info "unterminated IPv6 literal" {:authority authority})))
        {:host (subs authority 1 close)
         :port (let [after (subs authority (inc close))]
                 (when (str/starts-with? after ":")
                   (parse-long (subs after 1))))})
      (let [colon (str/last-index-of authority ":")]
        (if (and colon (not (str/includes? (subs authority (inc colon)) ":")))
          {:host (subs authority 0 colon)
           :port (parse-long (subs authority (inc colon)))}
          {:host authority :port nil})))))

(defn parse
  "Parse an absolute http(s) URL into
  {:scheme :host :port :path :query}, where :port is nil when the authority
  omitted it and :query is nil when there is none. Throws on a non-absolute
  URL, an unsupported scheme, or an unterminated IPv6 literal."
  [spec]
  (let [s (str spec)
        scheme-end (str/index-of s "://")]
    (when-not scheme-end
      (throw (ex-info "URL must be absolute (http:// or https://)" {:url s})))
    (let [scheme (str/lower-case (subs s 0 scheme-end))]
      (when-not (contains? #{"http" "https"} scheme)
        (throw (ex-info (str "unsupported scheme: " scheme) {:url s :scheme scheme})))
      (let [rest (subs s (+ scheme-end 3))
            slash (str/index-of rest "/")
            authority (if slash (subs rest 0 slash) rest)
            path-part (if slash (subs rest slash) "/")
            qmark (str/index-of path-part "?")
            path (if qmark (subs path-part 0 qmark) path-part)
            query (when qmark (subs path-part (inc qmark)))
            {:keys [host port]} (parse-authority authority)]
        (when (str/blank? host)
          (throw (ex-info "URL has an empty host" {:url s})))
        {:scheme scheme :host host :port port :path path :query query}))))

(defn resolve-location
  "Resolve a redirect Location against the base URL map from `parse`, per RFC
  9110 §10.2.2 (absolute-form, network-path, absolute-path, or a relative
  reference resolved against the base path). Returns a URL string."
  [base loc]
  (let [loc (str loc)
        base-origin (str (:scheme base) "://" (:host base)
                         (let [p (:port base)]
                           (if (and p (not= p (get default-ports (:scheme base))))
                             (str ":" p)
                             "")))]
    (cond
      (str/starts-with? loc "http://")  loc
      (str/starts-with? loc "https://") loc
      (str/starts-with? loc "//")       (str (:scheme base) ":" loc)
      (str/starts-with? loc "/")        (str base-origin loc)
      :else
      ;; relative to the directory of the base path
      (let [base-path (or (:path base) "/")
            dir (if-let [sl (str/last-index-of base-path "/")]
                  (subs base-path 0 (inc sl))
                  "/")]
        (str base-origin dir loc)))))
