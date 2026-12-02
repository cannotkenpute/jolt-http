(ns jolt-http.transport
  "Plain-TCP transport: DNS resolution, non-blocking connect with a deadline,
  and buffered send/recv over jolt.socket.native. A connection is returned as a
  map of closures {:read! :write! :close!} so the HTTP layer stays agnostic to
  whether the bytes run over TCP or TLS."
  (:require [jolt.ffi :as ffi]
            [jolt.socket.native :as native]))

(def ^:private recv-bufsize 65536)

(defn- connect-error-message [host port err]
  (str "could not connect to " host ":" port
       (cond
         (nil? err) ""
         (= err :timeout) " (connect timed out)"
         :else (str " (errno " err ": " (native/error-message err) ")"))))

(defn- connect-one
  "Connect fd to one resolved address within timeout-ms. nil when connected,
  otherwise the error: :timeout for none in time, or an errno. The connect runs
  non-blocking and is waited on with poll(2), because SO_SNDTIMEO bounds a
  connect only on Linux. The fd is returned to blocking mode on success."
  [fd a timeout-ms]
  (native/set-blocking! fd false)
  (let [[rc code] (native/c-connect fd (:addr a) (:addrlen a))
        err (cond
              (zero? rc) nil
              (not (native/connect-pending? code)) code
              :else
              (let [ev (native/poll-one fd native/pollout timeout-ms)]
                (cond
                  (zero? ev) :timeout
                  (neg? ev) -1
                  :else (let [e (native/pending-error fd)]
                          (when-not (zero? e) e)))))]
    (when-not err (native/set-blocking! fd true))
    err))

(defn connect
  "Open a connected TCP socket to host:port, trying every address the name
  resolves to. timeout-ms bounds the whole connect (each attempt gets the full
  budget). SO_RCVTIMEO/SO_SNDTIMEO are set to read-timeout-ms so a stalled peer
  cannot wedge a call forever. Returns {:kind :tcp :fd fd :read! :write! :close!}."
  [host port {:keys [connect-timeout-ms read-timeout-ms write-timeout-ms]}]
  (let [{:keys [addrs error message]} (native/resolve-addrs host port)]
    (when error
      (throw (ex-info (str "DNS lookup failed for " host ": " message)
                      {:host host :error error})))
    (try
      (loop [[a & more] addrs err nil]
        (if-not a
          (throw (ex-info (connect-error-message host port err)
                          {:host host :port port :error err}))
          (let [[fd e] (native/c-socket (:family a)
                                        (bit-or native/sock-stream (or native/sock-cloexec 0)) 0)]
            (if (neg? fd)
              (recur more (or err e))
              (let [_ (native/close-on-exec! fd)
                    code (connect-one fd a connect-timeout-ms)]
                (if (nil? code)
                  (do
                    (native/set-timeout! fd native/so-rcvtimeo read-timeout-ms)
                    (native/set-timeout! fd native/so-sndtimeo write-timeout-ms)
                    fd)
                  (do (native/c-close fd) (recur more code))))))))
      (finally (native/free-addrs! addrs)))))

(defn recv-bytes
  "Read one bufferful from fd: a byte array, or nil at EOF. Throws on timeout
  or error."
  [fd]
  (let [buf (ffi/alloc recv-bufsize)]
    (try
      (loop []
        (let [[got e] (native/c-recv fd buf recv-bufsize 0)]
          (cond
            (pos? got) (ffi/read-array buf got)
            (zero? got) nil
            (native/eintr? e) (recur)
            (or (native/eagain? e) (= e native/etimedout))
            (throw (ex-info "recv timed out" {:syscall "recv" :error e}))
            :else
            (throw (ex-info (str "recv failed: " (native/error-message e))
                            {:syscall "recv" :error e})))))
      (finally (ffi/free buf)))))

(defn send-bytes
  "Write a whole byte array to fd, looping over partial sends and EINTR."
  [fd ^bytes data]
  (let [n (alength data)
        buf (ffi/alloc (max 1 n))]
    (try
      (ffi/write-array buf data)
      (loop [off 0]
        (when (< off n)
          (let [[sent e] (native/c-send fd (+ buf off) (- n off) native/msg-nosignal)]
            (cond
              (pos? sent) (recur (+ off sent))
              (native/eintr? e) (recur off)
              :else
              (throw (ex-info (str "send failed: " (native/error-message e))
                              {:syscall "send" :error e}))))))
      (finally (ffi/free buf)))))

(defn close-fd [fd]
  (native/c-close fd)
  nil)

(defn open
  "Open a plain TCP connection and return it as {:kind :tcp :read! :write!
  :close!}, where read! -> byte-array | nil (EOF), write! -> nil, close! -> nil."
  [host port opts]
  (let [fd (connect host port opts)]
    {:kind :tcp
     :read!  (fn [] (recv-bytes fd))
     :write! (fn [^bytes ba] (send-bytes fd ba))
     :close! (fn [] (close-fd fd))}))
