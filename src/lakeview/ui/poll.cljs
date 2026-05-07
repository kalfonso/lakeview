(ns lakeview.ui.poll
  "Auto-refresh for the Health tab (issue #69).

   Polls the `/health` endpoint on a fixed interval, but skips ticks
   when:
     - a previous fetch is still in flight (no overlap),
     - the browser tab is hidden (background tabs do not poll).

   The decision is split into a pure `should-tick?` predicate plus a
   thin imperative `start-polling!` driver, so the state-machine logic
   can be unit-tested without a DOM."
  (:require [re-frame.core :as rf]))

(def ^:const default-interval-ms
  "Default polling cadence for the Health tab. 30 s is comfortably
   above the scanner's 60 s fixture cadence; users see updates within
   one tick of the scanner writing them."
  30000)

(def ^:const min-interval-ms
  "Lower bound for `?refresh=` overrides. Below 5 s the API begins to
   pay back-pressure on the metadata-views path; the bound also
   prevents accidentally pegging the browser at 1 Hz."
  5000)

(defn sanitize-interval-ms
  "Clamp `n` to `min-interval-ms`. nil / NaN / non-numeric inputs fall
   back to `default-interval-ms` rather than throw, since the value
   typically comes from a user-supplied query string."
  [n]
  (cond
    (or (nil? n) (not (number? n)) (js/isNaN n)) default-interval-ms
    (< n min-interval-ms) min-interval-ms
    :else n))

(defn parse-refresh-param
  "Parse the `?refresh=N` query value (seconds) into milliseconds.
   Returns nil for absent / malformed input so the caller can fall
   back to the default."
  [s]
  (when (and (string? s) (seq s))
    (let [n (js/parseInt s 10)]
      (when-not (js/isNaN n)
        (* n 1000)))))

(defn should-tick?
  "Pure decision: does the next interval tick fire a fetch?
   Returns true only when no fetch is in flight AND the tab is visible."
  [{:keys [in-flight? hidden?]}]
  (and (not in-flight?) (not hidden?)))

(defonce ^:private state
  (atom {:in-flight? false :handle nil :table-ref nil}))

(defn- hidden? []
  (when (exists? js/document) (.-hidden js/document)))

(defn- tick! []
  (let [{:keys [table-ref]} @state]
    (when (and table-ref
               (should-tick? {:in-flight? (:in-flight? @state)
                              :hidden?    (hidden?)}))
      (swap! state assoc :in-flight? true)
      (rf/dispatch [:health/fetch table-ref]))))

(defn start-polling!
  "Start (or restart) the polling loop. Idempotent: calling it again
   clears the prior interval before scheduling a new one, so consumers
   can drive a re-arm on table-ref change without leaking handles."
  [{:keys [table-ref interval-ms]}]
  (when-let [h (:handle @state)]
    (js/clearInterval h))
  (let [ms (sanitize-interval-ms interval-ms)
        h  (js/setInterval tick! ms)]
    (reset! state {:in-flight? false :handle h :table-ref table-ref}))
  nil)

(defn stop-polling!
  "Stop the polling loop and forget the in-flight flag. Idempotent."
  []
  (when-let [h (:handle @state)]
    (js/clearInterval h))
  (reset! state {:in-flight? false :handle nil :table-ref nil})
  nil)

(defn fetch-completed!
  "Clear the in-flight flag so the next tick fires. Wired to both
   `:health/loaded` and `:health/failed` so a transient error does
   not stall the polling loop (acceptance criterion for #69)."
  []
  (swap! state assoc :in-flight? false)
  nil)

(rf/reg-fx :health/poll-start
           (fn [{:keys [table-ref interval-ms]}]
             (start-polling! {:table-ref table-ref :interval-ms interval-ms})))

(rf/reg-fx :health/poll-stop
           (fn [_] (stop-polling!)))

(rf/reg-fx :health/poll-completed
           (fn [_] (fetch-completed!)))
