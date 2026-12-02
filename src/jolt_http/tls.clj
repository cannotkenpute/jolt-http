(ns jolt-http.tls
  "Verified TLS client for HTTPS. A plain TCP socket (from jolt-http.transport)
  carries ciphertext; TLS runs against in-memory BIOs over the system OpenSSL
  via jolt.ffi, so no raw fd ever reaches OpenSSL. libcrypto then libssl
  lazy-load on first use from an ordered candidate list (mirroring jolt's own
  resolver transport): JOLT_OPENSSL_LIBDIR first, then on macOS the Homebrew
  paths, on Windows the OpenSSL 3 Git for Windows ships, then the bare sonames.
  On macOS the system /usr/lib libcrypto is a protected Apple image that aborts
  the process if dlopen'd, so it is deliberately never a candidate."
  (:require [jolt.ffi :as ffi]
            [jolt.winsock :as winsock]
            [jolt.socket.native :as native]
            [jolt-http.transport :as transport]
            [clojure.string :as str]))

(def ^:private os-name (str/lower-case (or (System/getProperty "os.name") "")))
(def ^:private macos? (str/includes? os-name "mac"))
(def ^:private windows? (str/includes? os-name "windows"))

(def ^:private crypto-names
  (cond
    macos?   ["libcrypto.3.dylib" "libcrypto.dylib"]
    windows? ["libcrypto-3-x64.dll" "libcrypto-3.dll" "libcrypto-1_1-x64.dll"]
    :else    ["libcrypto.so.3" "libcrypto.so.1.1" "libcrypto.so"]))

(def ^:private ssl-names
  (cond
    macos?   ["libssl.3.dylib" "libssl.dylib"]
    windows? ["libssl-3-x64.dll" "libssl-3.dll" "libssl-1_1-x64.dll"]
    :else    ["libssl.so.3" "libssl.so.1.1" "libssl.so"]))

(def ^:private crypto-candidates
  (if macos?
    ["/opt/homebrew/opt/openssl@3/lib/libcrypto.dylib"
     "/opt/homebrew/lib/libcrypto.dylib"
     "/usr/local/opt/openssl@3/lib/libcrypto.dylib"]
    crypto-names))

(def ^:private ssl-candidates
  (if macos?
    ["/opt/homebrew/opt/openssl@3/lib/libssl.dylib"
     "/opt/homebrew/lib/libssl.dylib"
     "/usr/local/opt/openssl@3/lib/libssl.dylib"]
    ssl-names))

(defn- openssl-libdirs []
  (let [explicit (System/getenv "JOLT_OPENSSL_LIBDIR")]
    (cond-> []
      (not (str/blank? explicit)) (conj explicit))))

(defn- dir-join [dir name]
  (str dir (if (and (str/includes? dir "\\") (not (str/includes? dir "/"))) "\\" "/") name))

(defn- lib-candidates [libdirs names fallbacks]
  (into (vec (mapcat (fn [libdir] (map #(dir-join libdir %) names)) libdirs))
        fallbacks))

(def ^:private native-ready? (volatile! false))
(def ^:private native-failure (volatile! nil))

(defn- load-native! []
  (winsock/ensure!)
  (let [libdirs (openssl-libdirs)
        crypto  (:path (ffi/load-library (lib-candidates libdirs crypto-names crypto-candidates)))
        ssl     (:path (ffi/load-library (lib-candidates libdirs ssl-names ssl-candidates)))]
    {:crypto crypto :ssl ssl}))

(defn- ensure-native! []
  (or @native-ready?
      (try
        (load-native!)
        (vreset! native-failure nil)
        (vreset! native-ready? true)
        true
        (catch :default e
          (vreset! native-failure (or (ex-message e) (str e)))
          false))))

(defn transport-load-error []
  (str "the native TLS transport could not be loaded: " @native-failure
       " (set JOLT_OPENSSL_LIBDIR to the directory holding libcrypto and libssl)"))

;; --- OpenSSL bindings (memory BIO) ------------------------------------------
(def ^:private WANT-READ 2)
(def ^:private WANT-WRITE 3)
(def ^:private VERIFY-PEER 1)
(def ^:private BIO-PENDING 10)
(def ^:private SET-TLSEXT-HOSTNAME 55)
(def ^:private NAMETYPE-host-name 0)
(def ^:private SET-MIN-PROTO-VERSION 123)
(def ^:private TLS1_2-VERSION 0x0303)
(def ^:private ssl-chunk 16384)

(ffi/defcfn c-TLS-client-method        "TLS_client_method"               [] :pointer)
(ffi/defcfn c-SSL-CTX-new              "SSL_CTX_new"                     [:pointer] :pointer)
(ffi/defcfn c-SSL-CTX-free             "SSL_CTX_free"                    [:pointer] :void)
(ffi/defcfn c-SSL-CTX-set-verify       "SSL_CTX_set_verify"              [:pointer :int :pointer] :void)
(ffi/defcfn c-SSL-CTX-default-verify   "SSL_CTX_set_default_verify_paths" [:pointer] :int)
(ffi/defcfn c-SSL-new                  "SSL_new"                         [:pointer] :pointer)
(ffi/defcfn c-SSL-free                 "SSL_free"                        [:pointer] :void)
(ffi/defcfn c-SSL-set-bio              "SSL_set_bio"                     [:pointer :pointer :pointer] :void)
(ffi/defcfn c-SSL-set-connect          "SSL_set_connect_state"           [:pointer] :void)
(ffi/defcfn c-SSL-connect              "SSL_connect"                     [:pointer] :int)
(ffi/defcfn c-SSL-read                 "SSL_read"                        [:pointer :pointer :int] :int)
(ffi/defcfn c-SSL-write                "SSL_write"                       [:pointer :pointer :int] :int)
(ffi/defcfn c-SSL-get-error            "SSL_get_error"                   [:pointer :int] :int)
(ffi/defcfn c-SSL-ctrl                 "SSL_ctrl"                        [:pointer :int :int64 :pointer] :int64)
(ffi/defcfn c-SSL-CTX-ctrl             "SSL_CTX_ctrl"                    [:pointer :int :int64 :pointer] :int64)
(ffi/defcfn c-SSL-shutdown             "SSL_shutdown"                    [:pointer] :int)
(ffi/defcfn c-SSL-set1-host            "SSL_set1_host"                   [:pointer :pointer] :int)
(ffi/defcfn c-BIO-new                  "BIO_new"                         [:pointer] :pointer)
(ffi/defcfn c-BIO-s-mem                "BIO_s_mem"                       [] :pointer)
(ffi/defcfn c-BIO-read                 "BIO_read"                        [:pointer :pointer :int] :int)
(ffi/defcfn c-BIO-write                "BIO_write"                       [:pointer :pointer :int] :int)
(ffi/defcfn c-BIO-ctrl                 "BIO_ctrl"                        [:pointer :int :int64 :pointer] :int64)

(defn- cstr [s] (ffi/string->ptr (str s)))
(defn- bio-pending [bio] (c-BIO-ctrl bio BIO-PENDING 0 ffi/null))

;; A TLS stream is {:fd :ssl :ctx :rbio :wbio}. The fd owns the socket; SSL_free
;; owns and frees the BIOs once handed over with SSL_set_bio.
(defn- flush-out [st]
  (let [wbio (:wbio st) fd (:fd st)]
    (loop []
      (let [p (bio-pending wbio)]
        (when (pos? p)
          (let [buf (ffi/alloc p)
                n (c-BIO-read wbio buf p)]
            (when (pos? n) (transport/send-bytes fd (ffi/read-array buf n)))
            (ffi/free buf)
            (recur)))))))

(defn- feed-in [st]
  (let [data (transport/recv-bytes (:fd st))]
    (if (and data (pos? (alength data)))
      (let [n (alength data) buf (ffi/alloc n)]
        (ffi/write-array buf data)
        (c-BIO-write (:rbio st) buf n)
        (ffi/free buf)
        true)
      false)))

(defn- handshake! [st]
  (loop []
    (let [ret (c-SSL-connect (:ssl st))]
      (flush-out st)
      (when (not= ret 1)
        (let [err (c-SSL-get-error (:ssl st) ret)]
          (case err
            2 (if (feed-in st)
                (recur)
                (throw (ex-info "connection closed during TLS handshake" {})))
            3 (recur)
            (throw (ex-info (str "TLS handshake failed (SSL_get_error=" err ")") {}))))))))

(defn- tls-write [st ^bytes data]
  (let [n (alength data)
        buf (ffi/alloc (max 1 n))]
    (ffi/write-array buf data)
    (try
      (loop [off 0]
        (when (< off n)
          (let [wrote (c-SSL-write (:ssl st) (+ buf off) (- n off))]
            (flush-out st)
            (if (pos? wrote)
              (recur (+ off wrote))
              (let [err (c-SSL-get-error (:ssl st) wrote)]
                (if (or (= err WANT-READ) (= err WANT-WRITE))
                  (do (feed-in st) (recur off))
                  (throw (ex-info "TLS write failed" {}))))))))
      (finally (ffi/free buf)))))

(defn- tls-read [st]
  (let [tmp (ffi/alloc ssl-chunk)]
    (try
      (loop []
        (let [got (c-SSL-read (:ssl st) tmp ssl-chunk)]
          (if (pos? got)
            (ffi/read-array tmp got)
            (let [err (c-SSL-get-error (:ssl st) got)]
              (cond
                (= err WANT-READ) (if (feed-in st) (recur) nil)
                (= err WANT-WRITE) (do (flush-out st) (recur))
                :else nil)))))
      (finally (ffi/free tmp)))))

(defn- tls-close [st]
  (try (c-SSL-shutdown (:ssl st)) (catch :default _ nil))
  (try (transport/close-fd (:fd st)) (catch :default _ nil))
  (try (c-SSL-free (:ssl st)) (catch :default _ nil))
  (try (c-SSL-CTX-free (:ctx st)) (catch :default _ nil))
  nil)

(defn- tls-connect
  "Open a verified TLS client connection to host:port. The socket opens first so
  a DNS/connect failure leaks no OpenSSL state."
  [host port opts]
  (let [fd (transport/connect host port opts)
        ctx (c-SSL-CTX-new (c-TLS-client-method))]
    (when (ffi/null? ctx)
      (transport/close-fd fd)
      (throw (ex-info "SSL_CTX_new failed" {})))
    (let [ssl (c-SSL-new ctx)]
      (when (ffi/null? ssl)
        (c-SSL-CTX-free ctx) (transport/close-fd fd)
        (throw (ex-info "SSL_new failed" {})))
      (let [rbio (c-BIO-new (c-BIO-s-mem))
            wbio (c-BIO-new (c-BIO-s-mem))
            st {:fd fd :ssl ssl :ctx ctx :rbio rbio :wbio wbio}]
        (c-SSL-set-bio ssl rbio wbio)
        (try
          (when (zero? (c-SSL-CTX-default-verify ctx))
            (throw (ex-info "no CA trust store (SSL_CTX_set_default_verify_paths)" {})))
          (c-SSL-CTX-set-verify ctx VERIFY-PEER ffi/null)
          (c-SSL-CTX-ctrl ctx SET-MIN-PROTO-VERSION TLS1_2-VERSION ffi/null)
          (c-SSL-set-connect ssl)
          (let [host-buf (cstr host)]
            (try
              (c-SSL-ctrl ssl SET-TLSEXT-HOSTNAME NAMETYPE-host-name host-buf)
              (when-not (= 1 (c-SSL-set1-host ssl host-buf))
                (throw (ex-info "SSL_set1_host failed" {})))
              (finally (ffi/free host-buf))))
          (handshake! st)
          st
          (catch :default e (tls-close st) (throw e)))))))

(defn open
  "Open a verified TLS (HTTPS) connection to host:port and return it as
  {:kind :tls :read! :write! :close!}. Throws when the native transport cannot
  load or the handshake/certificate verification fails."
  [host port opts]
  (when-not (ensure-native!)
    (throw (ex-info (transport-load-error) {})))
  (let [st (tls-connect host port opts)]
    {:kind :tls
     :read!  (fn [] (tls-read st))
     :write! (fn [^bytes ba] (tls-write st ba))
     :close! (fn [] (tls-close st))}))
