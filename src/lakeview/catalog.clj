(ns lakeview.catalog
  "Catalog adapter protocol.

   A catalog adapter knows how to discover the namespace/table topology
   of an Iceberg catalog and resolve a table reference to its current
   metadata pointer. It does *not* read manifest or data files; that
   responsibility belongs to a query engine (lakeview.engine) in v1 and
   to the direct-metadata reader in v2 (DESIGN.md option 1).

   Adapter implementations: REST, Glue, Polaris, Nessie, Unity, Snowflake.
   See DESIGN.md §6.1 for the v1 catalog matrix.")

(defprotocol CatalogAdapter
  "Read-only discovery surface over an Iceberg catalog."
  (catalog-id [this]
    "Stable, human-readable identifier for this catalog (e.g. \"prod-glue\").")
  (list-namespaces [this]
    "Return a seq of namespace identifiers. Each identifier is a vector of
     string segments, e.g. [\"analytics\"] or [\"finance\" \"raw\"].")
  (list-tables [this namespace]
    "Return a seq of table-ref maps {:catalog :schema :table} for the given
     namespace identifier (vector of strings).")
  (current-snapshot [this table-ref]
    "Return {:snapshot-id :sequence-number :committed-at-ms :schema-id}
     for the table's current snapshot, or nil if the table has no snapshots.")
  (load-table-metadata [this table-ref]
    "Return a map describing the table's full Iceberg metadata pointer:
     {:metadata-location :format-version :schema-id :partition-spec-id
      :sort-order-id :properties}. Used by the schema-evolution view (PRD
     view 5) where metadata-view queries are insufficient.")
  (load-table-schema [this table-ref]
    "Return the table's current Iceberg schema as
     {:schema-id N
      :fields    [{:id N :name S :type S :required? bool :doc S} ...]}.
     `:type` is an Iceberg-native string: primitives via the Iceberg
     type's own `.toString()` (`string`, `binary`, `int`, `long`,
     `timestamptz`, ...) and nested types formatted inline
     (`struct<name type, ...>`, `list<T>`, `map<K, V>`). Used by the
     Schema tab (PRD view 5 current state) so the UI does not depend on
     a query engine's vocabulary."))

(defn table-ref?
  "Predicate: is `x` a well-formed table reference?"
  [x]
  (and (map? x)
       (every? #(and (contains? x %) (string? (get x %)))
               [:catalog :schema :table])))
