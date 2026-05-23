(ns lakeview.catalog.rest
  "Iceberg REST catalog adapter.

   Wraps `org.apache.iceberg.rest.RESTCatalog` (from iceberg-core) and
   exposes the four `lakeview.catalog/CatalogAdapter` methods:
   `catalog-id`, `list-namespaces`, `list-tables`, `current-snapshot`,
   `load-table-metadata`.

   Used by slice-1 for catalog discovery against any Iceberg-spec REST
   catalog (Polaris, Nessie, Snowflake-managed, the apache/iceberg-rest
   fixture). Engine-side metadata-view reads stay separate (see
   `lakeview.engine`)."
  (:require [lakeview.catalog :as catalog]
            [lakeview.catalog.iceberg-metrics :as ice-metrics]
            [lakeview.catalog.iceberg-schema :as ice]
            [lakeview.orphan-files :as orphans])
  (:import (java.io Closeable)
           (org.apache.iceberg HasTableOperations Snapshot Table)
           (org.apache.iceberg.catalog Namespace TableIdentifier)
           (org.apache.iceberg.rest RESTCatalog)))

(set! *warn-on-reflection* true)

(defn- ->namespace ^Namespace [segments]
  (Namespace/of (into-array String segments)))

(defn- namespace->vec [^Namespace ns]
  (vec (.levels ns)))

(defn- ->table-identifier ^TableIdentifier [{:keys [schema table]}]
  (TableIdentifier/of (->namespace [schema]) ^String table))

(defn- table-identifier->ref [catalog-id-str ^TableIdentifier id]
  (let [levels (.levels (.namespace id))]
    {:catalog catalog-id-str
     :schema  (last levels)
     :table   (.name id)}))

(defn- snapshot->map [^Snapshot snapshot]
  (when snapshot
    {:snapshot-id     (.snapshotId snapshot)
     :sequence-number (.sequenceNumber snapshot)
     :committed-at-ms (.timestampMillis snapshot)
     :schema-id       (.schemaId snapshot)}))

(defn- snapshot->row [^Snapshot s current-id]
  (let [parent (.parentId s)]
    {:snapshot-id     (.snapshotId s)
     :parent-id       (when parent (long parent))
     :committed-at-ms (.timestampMillis s)
     :operation       (.operation s)
     :schema-id       (when-let [sid (.schemaId s)] (int sid))
     :summary         (into {} (.summary s))
     :current?        (= (.snapshotId s) current-id)}))

(defn- table-snapshots [^Table table]
  (let [current (.currentSnapshot table)
        cid     (when current (.snapshotId current))]
    (->> (.snapshots table)
         (mapv #(snapshot->row % cid))
         (sort-by :committed-at-ms (fn [a b] (compare b a)))
         vec)))

(defn- table-metadata->map [^Table table]
  (let [ops      (.operations ^HasTableOperations table)
        metadata (.current ops)
        cur-snap (.currentSnapshot table)]
    {:uuid               (.uuid metadata)
     :location           (.location table)
     :metadata-location  (.metadataFileLocation metadata)
     :format-version     (.formatVersion metadata)
     :schema-id          (.schemaId (.schema table))
     :partition-spec-id  (.specId (.spec table))
     :sort-order-id      (.orderId (.sortOrder table))
     :sort-order         (ice/sort-order->str table)
     :current-snapshot-id (when cur-snap (str (.snapshotId cur-snap)))
     :properties         (into {} (.properties table))}))

(defn- build-properties
  "Translate adapter config into the property map RESTCatalog expects.
   Pass-through for `:warehouse`, `:s3-endpoint`, `:s3-region`, `:token`,
   `:credential`, plus any `:extra-properties` map for catalog-specific
   knobs (e.g. Polaris's `header.X-Iceberg-Access-Delegation`)."
  [{:keys [uri warehouse token credential s3-endpoint s3-region
           s3-access-key s3-secret-key s3-path-style-access?
           extra-properties]}]
  (cond-> {"uri" uri}
    warehouse              (assoc "warehouse" warehouse)
    token                  (assoc "token" token)
    credential             (assoc "credential" credential)
    s3-endpoint            (assoc "s3.endpoint" s3-endpoint
                                  "io-impl" "org.apache.iceberg.aws.s3.S3FileIO")
    s3-region              (assoc "client.region" s3-region)
    s3-access-key          (assoc "s3.access-key-id" s3-access-key)
    s3-secret-key          (assoc "s3.secret-access-key" s3-secret-key)
    s3-path-style-access?  (assoc "s3.path-style-access" "true")
    (seq extra-properties) (merge extra-properties)))

(defrecord RestCatalogAdapter [id ^RESTCatalog rest-catalog]
  catalog/CatalogAdapter
  (catalog-id [_] id)

  (list-namespaces [_]
    (mapv namespace->vec (.listNamespaces rest-catalog)))

  (list-tables [_ ns-segments]
    (let [ns (->namespace ns-segments)]
      (mapv #(table-identifier->ref id %)
            (.listTables rest-catalog ns))))

  (current-snapshot [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (snapshot->map (.currentSnapshot table))))

  (load-table-metadata [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (table-metadata->map table)))

  (load-table-schema [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (ice/schema->map (.schema table) (.schemaId (.schema table)))))

  (load-table-schema-json [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (ice/schema->json (.schema table))))

  (list-schemas [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (->> (.schemas table)
           (mapv (fn [^java.util.Map$Entry e]
                   (ice/schema->map (.getValue e) (int (.getKey e)))))
           (sort-by :schema-id)
           vec)))

  (list-snapshots [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (table-snapshots table)))

  (compute-table-stats [_ table-ref opts]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (ice-metrics/table->stats table opts)))

  (detect-orphan-files [_ table-ref opts]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable rest-catalog tid)]
      (orphans/detect table opts)))

  Closeable
  (close [_]
    (.close rest-catalog)))

(defn open
  "Open a connection to an Iceberg REST catalog.

   Required config keys:
   - `:id`         stable adapter id (string or keyword) returned by
                   `catalog-id` and recorded on every table-ref.
   - `:uri`        catalog URI, e.g. \"http://localhost:8181\".

   Optional config keys:
   - `:warehouse`             warehouse location override (e.g. \"s3://bucket/path/\")
   - `:token`                 static bearer token for `Authorization: Bearer ...`
   - `:credential`            OAuth client_id:client_secret for the token endpoint
   - `:s3-endpoint`           S3 endpoint override (MinIO / ministack / R2)
   - `:s3-region`             AWS region for S3 operations
   - `:s3-access-key`         S3 access key id
   - `:s3-secret-key`         S3 secret access key
   - `:s3-path-style-access?` use path-style URLs (required for MinIO)
   - `:extra-properties`      passthrough map for any other RESTCatalog property

   Returns a `RestCatalogAdapter` which is also `Closeable`. Always close
   it when the system stops to release the underlying HTTP client."
  [{:keys [id uri] :as config}]
  (when-not (string? uri)
    (throw (ex-info "REST catalog requires a :uri string"
                    {:id (:id config) :uri uri})))
  (let [adapter-id (or id "rest")
        cat        (RESTCatalog.)
        props      (build-properties config)]
    (.initialize cat (str adapter-id) props)
    (->RestCatalogAdapter adapter-id cat)))
