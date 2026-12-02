(ns jolt-http.cli
  "A tiny process manager for Jolt HTTP apps.

  jolt-http run <name>      start <name> in the background (PID file in ~/.jolt-http)
  jolt-http stop <name>     stop the running <name>
  jolt-http restart <name>  stop, then start <name>

  `run` launches `jolt -M:examples -m <name>` from the current directory (the
  app's classpath comes from that project's deps.edn), detached, with its
  output captured to ~/.jolt-http/<name>.log and its pid to ~/.jolt-http/<name>.pid.
  The jolt binary is resolved from $JOLT_BIN, defaulting to `jolt` on PATH."
  (:require [clojure.java.shell :as shell]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:refer-clojure :exclude [run!]))

(def ^:private runtime-dir (str (System/getProperty "user.home") "/.jolt-http"))

(defn- jolt-bin [] (or (System/getenv "JOLT_BIN") "jolt"))
(defn- pid-file [name] (str runtime-dir "/" name ".pid"))
(defn- log-file [name] (str runtime-dir "/" name ".log"))

(defn- ensure-runtime-dir! []
  (.mkdirs (io/file runtime-dir)))

(defn- read-pid [name]
  (let [f (io/file (pid-file name))]
    (when (.exists f)
      (some-> (str/trim (slurp f)) parse-long))))

(defn- alive? [pid]
  (and pid (= 0 (:exit (shell/sh "kill" "-0" (str pid))))))

(defn- run! [name]
  (when-not name
    (println "usage: jolt-http run <name>")
    (System/exit 2))
  (ensure-runtime-dir!)
  (if-let [pid (read-pid name)]
    (do
      (if (alive? pid)
        (println (str name " is already running (pid " pid ")"))
        (do (println (str name " has a stale pid file (" pid "); removing"))
            (io/delete-file (pid-file name) true)))
      (System/exit 0)))
  (let [res (shell/sh "bash" "-c"
                      (str "nohup " (jolt-bin) " -M:examples -m " name
                           " > " (log-file name) " 2>&1 < /dev/null & echo $!"))
        pid (str/trim (:out res))]
    (if (and (zero? (:exit res)) (seq pid) (parse-long pid))
      (do (spit (pid-file name) pid)
          (println (str "started " name " (pid " pid ")"))
          (println (str "log: " (log-file name))))
      (do (println (str "failed to start " name ": " (str/trim (or (:err res) "") ": " (:out res))))
          (System/exit 1)))))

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

(defn- restart! [name]
  (when-not name
    (println "usage: jolt-http restart <name>")
    (System/exit 2))
  (stop! name)
  (Thread/sleep 300)
  (run! name))

(defn -main [& args]
  (case (first args)
    "run"     (run! (second args))
    "stop"    (stop! (second args))
    "restart" (restart! (second args))
    (println "usage: jolt-http {run|stop|restart} <name>"))
  (shutdown-agents))
