(ns lakeview.catalog
  "Catalog adapter protocol.

   A catalog adapter knows how to discover the namespace/table topology
   of an Iceberg catalog, resolve a table reference to its current
   metadata pointer, and compute the operational metrics each view
   needs by walking manifests/data files through the Iceberg Java SDK.

   Until issue #90 (the Trino removal) the metric computation lived on
   a parallel `lakeview.engine` protocol that ran SQL against the
   customer's query engine. That path is gone; everything runs through
   the catalog adapter now (DESIGN.md option 1, direct metadata read).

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
     `:type` is rendered one level deep: a struct field expands as
     `struct<name type, ...>` with each child shown compactly (nested
     structs collapse to `struct`, lists to `list`, maps to `map`).
     The full recursive shape is available via `load-table-schema-json`.")
  (load-table-schema-json [this table-ref]
    "Return the table's current Iceberg schema as the Iceberg-native
     JSON string (`org.apache.iceberg.SchemaParser/toJson`). Backs the
     Schema tab's \"View JSON\" popup and the `/schema/full` endpoint
     so operators can see the full recursive shape (every stable id,
     every nested field) on demand.")
  (list-schemas [this table-ref]
    "Return every historical schema known to the table as
     `[{:schema-id N :fields [{:id N :name S :type S :required? bool
                                :doc S} ...]} ...]`, sorted by
     `:schema-id` ascending. Each `:fields` entry follows the same
     contract as `load-table-schema` -- top-level field rows with
     one-level-deep type expansion. Used by the schema-evolution
     view (#97) to diff adjacent schemas by stable column id.")
  (list-snapshots [this table-ref]
    "Return the table's full snapshot list (newest first), each entry
     `{:snapshot-id N :parent-id N|nil :committed-at-ms N
       :operation S :summary {S S} :schema-id N|nil :current? bool}`.

     `:summary` is the verbatim Iceberg Snapshot summary map (engine
     name, files added/deleted, records added, etc.). Backs the
     Snapshots tab (issue #86): the row list comes from the field
     projection here; the click-to-detail stat-card consumes the
     summary map directly without a second roundtrip.")
  (compute-table-stats [this table-ref opts]
    "Walk the table's manifests/data files via the Iceberg Java SDK
     and return everything the operational views consume:
     `{:metrics {...} :partitions [...] :file-formats [...]
       :snapshots [...] :latest-added-bytes N}`. See
     `lakeview.catalog.iceberg-metrics/table->stats` for the contract.
     `opts` accepts `:small-file-threshold-bytes` (default 32 MiB)."))

(defn table-ref?
  "Predicate: is `x` a well-formed table reference?"
  [x]
  (and (map? x)
       (every? #(and (contains? x %) (string? (get x %)))
               [:catalog :schema :table])))
