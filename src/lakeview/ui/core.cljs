(ns lakeview.ui.core
  "shadow-cljs entry point. The real wiring lives in
   `lakeview.ui.main`; this namespace is kept only because
   `shadow-cljs.edn` pins `:init-fn` to `lakeview.ui.core/init`."
  (:require [lakeview.ui.main :as main]))

(defn ^:export init []
  (main/init))
