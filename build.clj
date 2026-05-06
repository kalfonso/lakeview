(ns build
  "tools.build entry point for the LakeView uberjar.

   Usage:
     clojure -T:build clean
     clojure -T:build uber

   `uber` produces target/lakeview-uber.jar with `lakeview.main` AOT'd as
   the entry point. The shadow-cljs UI bundle (resources/public/js) must
   already exist on disk -- the Dockerfile builds it in a separate stage
   before invoking `clj -T:build uber` so the bundle is on the classpath
   when this jar is built."
  (:require [clojure.tools.build.api :as b]))

(def class-dir "target/classes")
(def uber-file "target/lakeview-uber.jar")
(def basis (delay (b/create-basis {:project "deps.edn"})))

(defn clean [_]
  (b/delete {:path "target"}))

(defn uber [_]
  (clean nil)
  (b/copy-dir {:src-dirs   ["src" "resources"]
               :target-dir class-dir})
  (b/compile-clj {:basis     @basis
                  :src-dirs  ["src"]
                  :class-dir class-dir
                  :ns-compile '[lakeview.main]})
  (b/uber {:class-dir class-dir
           :uber-file uber-file
           :basis     @basis
           :main      'lakeview.main}))
