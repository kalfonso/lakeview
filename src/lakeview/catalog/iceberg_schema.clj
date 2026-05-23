(ns lakeview.catalog.iceberg-schema
  "Project an Iceberg `org.apache.iceberg.Schema` into the wire shape
   the Schema tab consumes (DESIGN.md §7.x \"Schema tab display
   contract\").

   The rendering is intentionally one level deep:
   - the field's direct type expands -- struct<name type, ...>,
     list<elementType>, map<keyType, valueType>;
   - any further nested complex type collapses to a bare keyword
     (`struct`, `list`, `map`), so the type column stays scannable.

   Operators who need the full recursive shape pull it via the separate
   full-JSON endpoint (`SchemaParser.toJson`)."
  (:require [clojure.string :as str])
  (:import (org.apache.iceberg Schema SchemaParser SortOrder Table)
           (org.apache.iceberg.types Type Types$ListType Types$MapType
                                     Types$NestedField Types$StructType)))

(set! *warn-on-reflection* true)

(defn- compact-type
  "One-token type label used for fields inside a struct/list/map.
   Complex types collapse to a bare keyword; primitives use their
   Iceberg `toString` (`string`, `binary`, `int`, `long`,
   `timestamptz`, ...)."
  ^String [^Type t]
  (cond
    (instance? Types$StructType t) "struct"
    (instance? Types$ListType t)   "list"
    (instance? Types$MapType t)    "map"
    :else                          (.toString t)))

(defn- expand-struct ^String [^Types$StructType st]
  (let [parts (mapv (fn [^Types$NestedField f]
                      (str (.name f) " " (compact-type (.type f))))
                    (.fields st))]
    (str "struct<" (str/join ", " parts) ">")))

(defn- expand-list ^String [^Types$ListType lt]
  (str "list<" (compact-type (.elementType lt)) ">"))

(defn- expand-map ^String [^Types$MapType mt]
  (str "map<" (compact-type (.keyType mt))
       ", " (compact-type (.valueType mt)) ">"))

(defn- render-field-type
  "Type label for a top-level field row. Expands one level so a struct
   reads as `struct<name type, ...>`; nested children inside it are
   rendered compactly via `compact-type`."
  ^String [^Type t]
  (cond
    (instance? Types$StructType t) (expand-struct t)
    (instance? Types$ListType t)   (expand-list t)
    (instance? Types$MapType t)    (expand-map t)
    :else                          (.toString t)))

(defn- field->map [^Types$NestedField f]
  {:id        (.fieldId f)
   :name      (.name f)
   :type      (render-field-type (.type f))
   :required? (.isRequired f)
   :doc       (or (.doc f) "")})

(defn schema->map
  "Convert an Iceberg `Schema` + the catalog-side schema id (from the
   current snapshot or metadata pointer) into the wire shape the
   Schema tab consumes."
  [^Schema schema schema-id]
  {:schema-id schema-id
   :fields    (mapv field->map (.columns schema))})

(defn schema->json
  "Iceberg-native JSON serialization of the full schema (recursive
   shape, every stable field id). Backs the `/schema/full` endpoint
   and the Schema tab's \"View JSON\" popup."
  ^String [^Schema schema]
  (SchemaParser/toJson schema))

(defn sort-order->str
  "Render an Iceberg `SortOrder` as the human-readable expression the
   Table-info tab (#100) surfaces, e.g.
   `order_id ASC NULLS LAST, region DESC NULLS FIRST`.

   Returns `unsorted` for the spec's reserved id-0 sentinel (a table
   that has never had a sort order set). Falls back to the column id
   when the field id is no longer resolvable in the table's schema --
   handles the rare case of a sort-order field pointing at a since-
   dropped column."
  ^String [^Table table]
  (let [^SortOrder so (.sortOrder table)]
    (if (or (nil? so) (zero? (.orderId so)) (.isEmpty (.fields so)))
      "unsorted"
      (let [^Schema sch (.schema table)
            parts (mapv (fn [f]
                          (let [src (.sourceId f)
                                col (or (.findColumnName sch src)
                                        (str "id=" src))
                                dir (.name (.direction f))
                                no  (-> (.name (.nullOrder f))
                                        (str/replace "_" " "))]
                            (str col " " dir " " no)))
                        (.fields so))]
        (str/join ", " parts)))))
