(ns lakeview.system
  "System lifecycle hook points.

   Slice 1 issue #34 lands the dependency graph; the component wiring
   itself (catalog adapters, query engines, scheduler, persistence,
   REST handler) is stitched in subsequent slice-1 PRs.

   Until then, `start!` and `stop!` are placeholders so consumers (REPL
   workflow, future scanner main, integration tests) can depend on a
   stable namespace.")

(defn start!
  "Start the LakeView system from a config map. Returns a system value
   that should be passed back to `stop!`. The component graph lands in
   slice-1 follow-up PRs (#37 engine, #38 persistence, #39 scanner+REST)."
  [_config]
  {:status :stub})

(defn stop!
  "Stop a running LakeView system. Idempotent: safe to call on a stub or
   a partially-started system."
  [_system]
  :stopped)
