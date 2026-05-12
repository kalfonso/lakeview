(ns lakeview.test-doubles
  "In-memory CatalogAdapter and QueryEngine doubles for tests.

   Lets the views layer be exercised end-to-end without any real catalog
   or warehouse connection."
  (:require [clojure.string :as str]
            [lakeview.catalog :as catalog]
            [lakeview.engine :as engine]))

(defrecord ScriptedEngine [id scripted-rows calls]
  engine/QueryEngine
  (engine-id [_] id)
  (execute-sql [_ sql]
    (swap! calls conj sql)
    (let [match (some (fn [[needle rows]]
                        (when (str/includes? sql needle) rows))
                      scripted-rows)]
      (or match []))))

(defn scripted-engine
  "Build a scripted engine. `rows-by-needle` is a seq of [needle rows]
   pairs. The first needle that appears in the executed SQL wins, so
   order more specific needles first.

   The :calls atom records every SQL string executed."
  ([rows-by-needle] (scripted-engine :test rows-by-needle))
  ([id rows-by-needle]
   (->ScriptedEngine id rows-by-needle (atom []))))

(defrecord StaticCatalog [id namespaces tables-by-ns
                          snapshot-by-ref metadata-by-ref
                          schema-by-ref schema-json-by-ref
                          snapshots-by-ref]
  catalog/CatalogAdapter
  (catalog-id [_] id)
  (list-namespaces [_] namespaces)
  (list-tables [_ ns] (get tables-by-ns ns []))
  (current-snapshot [_ table-ref] (get snapshot-by-ref table-ref))
  (load-table-metadata [_ table-ref] (get metadata-by-ref table-ref))
  (load-table-schema [_ table-ref] (get schema-by-ref table-ref))
  (load-table-schema-json [_ table-ref] (get schema-json-by-ref table-ref))
  (list-snapshots [_ table-ref] (get snapshots-by-ref table-ref [])))

(defn static-catalog
  "Build a fully-static catalog double from a config map:
   {:id ... :namespaces [[ns]] :tables-by-ns {[ns] [tref]}
    :snapshot-by-ref {tref {...}} :metadata-by-ref {tref {...}}
    :schema-by-ref {tref {:schema-id N :fields [...]}}
    :schema-json-by-ref {tref \"{...}\"}
    :snapshots-by-ref {tref [{...} ...]}}"
  [{:keys [id namespaces tables-by-ns snapshot-by-ref metadata-by-ref
           schema-by-ref schema-json-by-ref snapshots-by-ref]
    :or   {id :test namespaces [] tables-by-ns {}
           snapshot-by-ref {} metadata-by-ref {}
           schema-by-ref {} schema-json-by-ref {}
           snapshots-by-ref {}}}]
  (->StaticCatalog id namespaces tables-by-ns
                   snapshot-by-ref metadata-by-ref
                   schema-by-ref schema-json-by-ref
                   snapshots-by-ref))
