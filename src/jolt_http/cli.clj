(ns jolt-http.cli
  "A tiny process manager for Jolt HTTP apps.

  jolt-http run <name>[:port]      start <name> in the background and confirm it is serving
  jolt-http stop <name>            stop the running <name>
  jolt-http restart <name>[:port]  stop, then start <name>

  `run` launches `jolt -M:examples -m <name> <port>` from the current directory
  (the app's classpath comes from that project's deps.edn), detached, with its
  output captured to ~/.jolt-http/<name>.log and its pid to ~/.jolt-http/<name>.pid,
  then polls the port until the server accepts connections. The port defaults to
  8080 when omitted. The jolt binary is resolved from $JOLT_BIN, defaulting to
  `jolt` on PATH."
  (:require [clojure.java.shell :as shell]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [jolt-http.transport :as transport])
  (:refer-clojure :exclude [run!]))

(def ^:private runtime-dir (str (System/getProperty "user.home") "/.jolt-http"))
(def ^:private default-port 8080)

(defn- jolt-bin [] (or (System/getenv "JOLT_BIN") "jolt"))
(defn- pid-file [name] (str runtime-dir "/" name ".pid"))
(defn- log-file [name] (str runtime-dir "/" name ".log"))

(defn- ensure-runtime-dir! []
  (.mkdirs (io/file runtime-dir)))

(defn- find-project-dir
  "The nearest deps.edn/bb.edn from the current directory upward, or nil."
  []
  (loop [dir (.getCanonicalFile (io/file (System/getProperty "user.dir")))]
    (cond
      (.exists (io/file dir "deps.edn")) (.getPath dir)
      (.exists (io/file dir "bb.edn")) (.getPath dir)
      (nil? (.getParentFile dir)) nil
      :else (recur (.getParentFile dir)))))

(defn- parse-target
  "\"name[:port]\" -> {:name :port}. The port defaults to default-port; an
  unparseable port or empty name yields nil."
  [s]
  (when s
    (let [[name port-str] (str/split s #":" 2)]
      (cond
        (str/blank? name) nil
        (and port-str (not (parse-long port-str))) nil
        :else {:name name :port (if port-str (parse-long port-str) default-port)}))))

(defn- read-pid [name]
  (let [f (io/file (pid-file name))]
    (when (.exists f)
      (some-> (str/trim (slurp f)) parse-long))))

(defn- alive? [pid]
  (and pid (= 0 (:exit (shell/sh "kill" "-0" (str pid))))))

(defn- port-open? [port]
  (try
    (let [fd (transport/connect "127.0.0.1" port
                                {:connect-timeout-ms 1000 :read-timeout-ms 1000 :write-timeout-ms 1000})]
      (transport/close-fd fd)
      true)
    (catch Throwable _ false)))

(defn- wait-until-serving [port timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (port-open? port) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 100) (recur))))))

(defn- run! [target]
  (let [{:keys [name port]} (parse-target target)]
    (when-not name
      (println "usage: jolt-http run <name>[:port]")
      (System/exit 2))
    (ensure-runtime-dir!)
    (when (alive? (read-pid name))
      (println (str name " is already running (pid " (read-pid name) ")"))
      (System/exit 0))
    (when-let [stale (read-pid name)]
      (println (str name " has a stale pid file (" stale "); removing"))
      (io/delete-file (pid-file name) true))
    (let [proj-dir (find-project-dir)]
      (when-not proj-dir
        (println (str "no deps.edn (or bb.edn) found here or in any parent directory — "
                      "run jolt-http from inside a Jolt project"))
        (System/exit 1))
      (let [res (shell/sh "bash" "-c"
                          (str "nohup " (jolt-bin) " -M:examples -m " name " " port
                               " > " (log-file name) " 2>&1 < /dev/null & echo $!")
                          :dir proj-dir)
            pid (str/trim (:out res))]
        (if (and (zero? (:exit res)) (seq pid) (parse-long pid))
          (do
            (spit (pid-file name) pid)
            (if (wait-until-serving port 8000)
              (println (str "✓ " name " is running on http://127.0.0.1:" port " (pid " pid ")"))
              (do
                (println (str "started " name " (pid " pid ") but nothing is answering on port "
                              port " yet — see " (log-file name)))
                (System/exit 1))))
          (do
            (println (str "failed to start " name ": " (str/trim (or (:err res) "")) " " (:out res)))
            (System/exit 1)))))))

(defn- stop! [name]
  (when-not name
    (println "usage: jolt-http stop <name>")
    (System/exit 2))
  (if-let [pid (read-pid name)]
    (do
      (shell/sh "kill" (str pid))
      (io/delete-file (pid-file name) true)
      (println (str "stopped " name " (pid " pid ")")))
    (println (str name " is not running"))))

(defn- restart! [target]
  (let [{:keys [name port]} (parse-target target)]
    (when-not name
      (println "usage: jolt-http restart <name>[:port]")
      (System/exit 2))
    (stop! name)
    (Thread/sleep 300)
    (run! (str name ":" port))))

(defn -main [& args]
  (case (first args)
    "run"     (run! (second args))
    "stop"    (stop! (second args))
    "restart" (restart! (second args))
    (println "usage: jolt-http {run|stop|restart} <name>[:port]"))
  (shutdown-agents))
