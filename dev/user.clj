(ns user
  "REPL entry point for `clojure -M:dev` workflow.

   Loads on REPL start, exposes `start`/`stop` shortcuts wrapping
   `lakeview.system`. Component wiring is a stub until slice-1
   follow-up PRs land (#37 engine, #38 persistence, #39 scanner+REST)."
  (:require [lakeview.system :as system]))

(defonce ^:private system* (atom nil))

(defn start
  ([] (start {}))
  ([config]
   (when @system*
     (throw (ex-info "system already running" {})))
   (reset! system* (system/start! config))))

(defn stop []
  (when-let [s @system*]
    (system/stop! s)
    (reset! system* nil)))

(defn restart
  ([] (restart {}))
  ([config]
   (stop)
   (start config)))
