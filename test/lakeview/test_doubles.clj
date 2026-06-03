(ns lakeview.test-doubles
  "In-memory CatalogAdapter double for tests.

   Lets the views layer be exercised end-to-end without any real
   catalog connection. Pre-#90 this file also exposed a scripted
   QueryEngine; that path is gone with Trino."
  (:require [lakeview.catalog :as catalog]))

(defrecord StaticCatalog [id namespaces tables-by-ns
                          snapshot-by-ref metadata-by-ref
                          schema-by-ref schema-json-by-ref
                          schemas-by-ref
                          snapshots-by-ref stats-by-ref
                          orphans-by-ref]
  catalog/CatalogAdapter
  (catalog-id [_] id)
  (list-namespaces [_] namespaces)
  (list-tables [_ ns] (get tables-by-ns ns []))
  (current-snapshot [_ table-ref] (get snapshot-by-ref table-ref))
  (load-table-metadata [_ table-ref] (get metadata-by-ref table-ref))
  (load-table-schema [_ table-ref] (get schema-by-ref table-ref))
  (load-table-schema-json [_ table-ref] (get schema-json-by-ref table-ref))
  (list-schemas [_ table-ref] (get schemas-by-ref table-ref []))
  (list-snapshots [_ table-ref] (get snapshots-by-ref table-ref []))
  (compute-table-stats [_ table-ref _opts] (get stats-by-ref table-ref))
  (detect-orphan-files [_ table-ref _opts] (get orphans-by-ref table-ref)))

(defn static-catalog
  "Build a fully-static catalog double from a config map:
   {:id ... :namespaces [[ns]] :tables-by-ns {[ns] [tref]}
    :snapshot-by-ref {tref {...}} :metadata-by-ref {tref {...}}
    :schema-by-ref {tref {:schema-id N :fields [...]}}
    :schema-json-by-ref {tref \"{...}\"}
    :schemas-by-ref {tref [{:schema-id N :fields [...]} ...]}
    :snapshots-by-ref {tref [{...} ...]}
    :stats-by-ref {tref {:metrics {...} :partitions [...] ...}}
    :orphans-by-ref {tref {:supported? bool :total-files N ...}}}"
  [{:keys [id namespaces tables-by-ns snapshot-by-ref metadata-by-ref
           schema-by-ref schema-json-by-ref schemas-by-ref
           snapshots-by-ref stats-by-ref orphans-by-ref]
    :or   {id :test namespaces [] tables-by-ns {}
           snapshot-by-ref {} metadata-by-ref {}
           schema-by-ref {} schema-json-by-ref {}
           schemas-by-ref {}
           snapshots-by-ref {} stats-by-ref {} orphans-by-ref {}}}]
  (->StaticCatalog id namespaces tables-by-ns
                   snapshot-by-ref metadata-by-ref
                   schema-by-ref schema-json-by-ref
                   schemas-by-ref
                   snapshots-by-ref stats-by-ref
                   orphans-by-ref))
