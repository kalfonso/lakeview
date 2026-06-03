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
     {:uuid :location :metadata-location :format-version :schema-id
      :partition-spec-id :sort-order-id :sort-order :current-snapshot-id
      :properties}.

     `:uuid` is the iceberg `TableMetadata` uuid (stable across renames).
     `:location` is the storage prefix that owns the table's data /
     metadata files. `:sort-order` is the human-readable sort-order
     expression (`field-name DIR NULL-ORDER, ...`) or the literal
     `unsorted` for sort-order id 0. `:current-snapshot-id` is a string
     so the 64-bit id survives the JavaScript number range.

     Backs the schema-evolution view (#97) and the Table-info tab
     (#100) -- callers that only need the metadata pointer can ignore
     the new fields.")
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
     `opts` accepts `:small-file-threshold-bytes` (default 32 MiB).")
  (detect-orphan-files [this table-ref opts]
    "Walk the table's iceberg metadata chain to build the set of files
     still referenced, then list every file that physically lives
     under the table location and report the set difference.

     Returns `{:total-files N :total-bytes N
               :older-than-days N
               :older-than-ms N
               :location S :supported? bool
               :partitions [{:partition S :files N :bytes N} ...]
               :files [{:path S :bytes N :partition S
                        :created-at-ms N|nil} ...]
               :notes [S ...]}`.

     `:partitions` rolls each orphan up by its `<key>=<value>` segment
     under the table's `data/` prefix. Orphans outside `data/` (stray
     `metadata/...` files) bucket as `(non-data)` so they remain
     visible without polluting partition stats.

     `:supported?` is false when the underlying FileIO cannot
     enumerate the storage prefix (e.g. HadoopFileIO without FS
     fallback wired in); `:notes` carries an operator-readable reason
     and the rest of the payload is zeroed.

     `opts` accepts:
       :older-than-days  default 3 -- files newer than `now - N days`
                         are not reported. Set to 0 to surface every
                         unreferenced file (useful for demos, noisy
                         in production due to in-flight commits).
       :max-files        default 500 -- cap on the flat `:files` list
                         to bound the response size."))

(defn table-ref?
  "Predicate: is `x` a well-formed table reference?"
  [x]
  (and (map? x)
       (every? #(and (contains? x %) (string? (get x %)))
               [:catalog :schema :table])))
