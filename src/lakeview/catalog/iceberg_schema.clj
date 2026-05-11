(ns lakeview.catalog.iceberg-schema
  "Project an Iceberg `org.apache.iceberg.Schema` into the Clojure shape
   the Schema tab consumes. The aim is to keep the UI talking pure
   Iceberg vocabulary -- `struct<...>`, `binary`, `string`, `int`,
   `long`, `timestamptz`, `list<T>`, `map<K, V>` -- regardless of which
   adapter (REST, Glue, ...) loaded the table."
  (:require [clojure.string :as str])
  (:import (org.apache.iceberg Schema)
           (org.apache.iceberg.types Type Types$ListType Types$MapType
                                     Types$NestedField Types$StructType)))

(set! *warn-on-reflection* true)

(declare ^:private render-type)

(defn- render-struct ^String [^Types$StructType st]
  (let [parts (mapv (fn [^Types$NestedField f]
                      (str (.name f) " " (render-type (.type f))))
                    (.fields st))]
    (str "struct<" (str/join ", " parts) ">")))

(defn- render-list ^String [^Types$ListType lt]
  (str "list<" (render-type (.elementType lt)) ">"))

(defn- render-map ^String [^Types$MapType mt]
  (str "map<" (render-type (.keyType mt))
       ", " (render-type (.valueType mt)) ">"))

(defn- render-type ^String [^Type t]
  (cond
    (instance? Types$StructType t) (render-struct t)
    (instance? Types$ListType t)   (render-list t)
    (instance? Types$MapType t)    (render-map t)
    :else                          (.toString t)))

(defn- field->map [^Types$NestedField f]
  {:id        (.fieldId f)
   :name      (.name f)
   :type      (render-type (.type f))
   :required? (.isRequired f)
   :doc       (or (.doc f) "")})

(defn schema->map
  "Convert an Iceberg `Schema` + the catalog-side schema id (from the
   current snapshot or metadata pointer) into the wire shape the
   Schema tab consumes."
  [^Schema schema schema-id]
  {:schema-id schema-id
   :fields    (mapv field->map (.columns schema))})
