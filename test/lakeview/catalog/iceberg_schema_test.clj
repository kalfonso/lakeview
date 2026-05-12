(ns lakeview.catalog.iceberg-schema-test
  "Pin the wire shape the Schema tab consumes. The formatter takes an
   Iceberg `Schema` (the same one returned by `Table.schema()`) and
   produces `{:schema-id N :fields [{:id :name :type :required? :doc} ...]}`
   with `:type` rendered in Iceberg-native vocabulary."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.catalog.iceberg-schema :as ice])
  (:import (org.apache.iceberg Schema)
           (org.apache.iceberg.types Types$BinaryType Types$IntegerType
                                     Types$ListType Types$LongType
                                     Types$MapType Types$NestedField
                                     Types$StringType Types$StructType
                                     Types$TimestampType)))

(defn- nf [^long id ^String name type]
  (Types$NestedField/optional (int id) name type))

(defn- required-nf [^long id ^String name type]
  (Types$NestedField/required (int id) name type))

(defn- struct-of [fields]
  (Types$StructType/of (java.util.ArrayList. ^java.util.Collection fields)))

(deftest renders-primitive-types-with-iceberg-names
  (let [schema (Schema.
                (into-array Types$NestedField
                            [(nf 1 "id"     (Types$LongType/get))
                             (nf 2 "name"   (Types$StringType/get))
                             (nf 3 "bytes"  (Types$BinaryType/get))
                             (nf 4 "qty"    (Types$IntegerType/get))
                             (nf 5 "ts"     (Types$TimestampType/withZone))]))
        out    (ice/schema->map schema 7)
        types  (mapv (juxt :name :type) (:fields out))]
    (is (= 7 (:schema-id out)))
    (is (= [["id" "long"] ["name" "string"] ["bytes" "binary"]
            ["qty" "int"] ["ts" "timestamptz"]]
           types))))

(deftest renders-struct-inline
  (let [inner  (struct-of [(nf 11 "topic"     (Types$StringType/get))
                           (nf 12 "partition" (Types$IntegerType/get))
                           (nf 13 "offset"    (Types$LongType/get))
                           (nf 14 "ts"        (Types$TimestampType/withZone))])
        schema (Schema.
                (into-array Types$NestedField
                            [(nf 1 "kafka_metadata" inner)]))
        f      (-> (ice/schema->map schema 0) :fields first)]
    (is (= "struct<topic string, partition int, offset long, ts timestamptz>"
           (:type f)))))

(deftest renders-nested-struct-as-bare-keyword
  ;; The Schema tab renders one level deep: a struct field shows its
  ;; immediate children with each child's compact type. If a child is
  ;; itself a struct/list/map, it collapses to a bare keyword instead
  ;; of recursing -- operators get the full nested shape via the
  ;; separate full-JSON popup, not by overflowing the type column.
  (let [address (struct-of [(nf 31 "street" (Types$StringType/get))
                            (nf 32 "zip"    (Types$StringType/get))])
        outer   (struct-of [(nf 21 "customer_id" (Types$LongType/get))
                            (nf 22 "address"     address)])
        schema  (Schema.
                 (into-array Types$NestedField
                             [(nf 1 "value" outer)]))
        f       (-> (ice/schema->map schema 0) :fields first)]
    (is (= "struct<customer_id long, address struct>"
           (:type f))
        "address collapses to bare `struct`; no nested street/zip leak")))

(deftest renders-nested-list-and-map-as-bare-keywords
  (let [outer  (struct-of
                [(nf 11 "tags"
                     (Types$ListType/ofOptional (int 200) (Types$StringType/get)))
                 (nf 12 "labels"
                     (Types$MapType/ofOptional (int 201) (int 202)
                                               (Types$StringType/get)
                                               (Types$LongType/get)))])
        schema (Schema.
                (into-array Types$NestedField
                            [(nf 1 "meta" outer)]))
        f      (-> (ice/schema->map schema 0) :fields first)]
    (is (= "struct<tags list, labels map>" (:type f))
        "list/map children also collapse to bare keywords inside a struct")))

(deftest renders-list-and-map-types
  (let [schema (Schema.
                (into-array Types$NestedField
                            [(nf 1 "tags"
                                 (Types$ListType/ofOptional
                                  (int 100) (Types$StringType/get)))
                             (nf 2 "labels"
                                 (Types$MapType/ofOptional
                                  (int 101) (int 102)
                                  (Types$StringType/get)
                                  (Types$LongType/get)))]))
        fs     (:fields (ice/schema->map schema 0))]
    (is (= "list<string>" (:type (first fs))))
    (is (= "map<string, long>" (:type (second fs))))))

(deftest records-field-id-required-and-doc
  (let [schema (Schema.
                (into-array Types$NestedField
                            [(Types$NestedField/required
                              (int 1) "id"
                              (Types$LongType/get)
                              "primary key")
                             (nf 2 "name" (Types$StringType/get))]))
        fs     (:fields (ice/schema->map schema 0))]
    (testing "field ids preserved (Iceberg's stable IDs)"
      (is (= [1 2] (mapv :id fs))))
    (testing "required? mirrors Iceberg's Field.isRequired"
      (is (true?  (:required? (first fs))))
      (is (false? (:required? (second fs)))))
    (testing "doc passes through (empty string for nil)"
      (is (= "primary key" (:doc (first fs))))
      (is (= "" (:doc (second fs)))))))
