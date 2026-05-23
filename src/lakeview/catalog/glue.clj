(ns lakeview.catalog.glue
  "AWS Glue Iceberg catalog adapter.

   Wraps `org.apache.iceberg.aws.glue.GlueCatalog` (from iceberg-aws)
   and exposes the five `lakeview.catalog/CatalogAdapter` methods:
   `catalog-id`, `list-namespaces`, `list-tables`, `current-snapshot`,
   `load-table-metadata`.

   Slice 1 / table-info component, parallel to `lakeview.catalog.rest`
   (issue #36). v1 supports the AWS SDK default credential provider
   chain (env vars, IAM role, profile); static credentials are passed
   through `:access-key`/`:secret-key` for LocalStack and dev only."
  (:require [lakeview.catalog :as catalog]
            [lakeview.catalog.iceberg-metrics :as ice-metrics]
            [lakeview.catalog.iceberg-schema :as ice]
            [lakeview.orphan-files :as orphans])
  (:import (java.io Closeable)
           (org.apache.iceberg HasTableOperations Snapshot Table)
           (org.apache.iceberg.aws.glue GlueCatalog)
           (org.apache.iceberg.catalog Namespace TableIdentifier)))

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
  "Translate adapter config into the property map GlueCatalog expects.

   The bare minimum is `:warehouse` (S3 location). Region defaults to
   the AWS SDK chain unless explicitly supplied. The `:glue-endpoint`
   and `:s3-endpoint` knobs exist for LocalStack and other emulators;
   production deployments should leave them unset and let the SDK
   pick them up from the region.

   `:access-key` / `:secret-key` are passthrough for the S3FileIO path
   only -- they configure how Iceberg reads metadata.json/manifests from
   S3, not how the Glue client authenticates to the Glue API. The Glue
   client itself reads credentials from the AWS SDK default chain (env
   vars, instance profile, EKS IRSA, SSO). For LocalStack dev runs,
   export AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY in the JVM env."
  [{:keys [warehouse region glue-endpoint s3-endpoint
           access-key secret-key s3-path-style-access?
           glue-catalog-id glue-skip-archive?
           extra-properties]}]
  (cond-> {}
    warehouse              (assoc "warehouse" warehouse)
    s3-endpoint            (assoc "io-impl"     "org.apache.iceberg.aws.s3.S3FileIO"
                                  "s3.endpoint" s3-endpoint)
    region                 (assoc "client.region" region)
    glue-endpoint          (assoc "glue.endpoint" glue-endpoint)
    access-key             (assoc "s3.access-key-id" access-key)
    secret-key             (assoc "s3.secret-access-key" secret-key)
    s3-path-style-access?  (assoc "s3.path-style-access" "true")
    glue-catalog-id        (assoc "glue.id" glue-catalog-id)
    (some? glue-skip-archive?) (assoc "glue.skip-archive" (str (boolean glue-skip-archive?)))
    (seq extra-properties) (merge extra-properties)))

(defrecord GlueCatalogAdapter [id ^GlueCatalog glue-catalog]
  catalog/CatalogAdapter
  (catalog-id [_] id)

  (list-namespaces [_]
    (mapv namespace->vec (.listNamespaces glue-catalog)))

  (list-tables [_ ns-segments]
    (let [ns (->namespace ns-segments)]
      (mapv #(table-identifier->ref id %)
            (.listTables glue-catalog ns))))

  (current-snapshot [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (snapshot->map (.currentSnapshot table))))

  (load-table-metadata [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (table-metadata->map table)))

  (load-table-schema [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (ice/schema->map (.schema table) (.schemaId (.schema table)))))

  (load-table-schema-json [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (ice/schema->json (.schema table))))

  (list-schemas [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (->> (.schemas table)
           (mapv (fn [^java.util.Map$Entry e]
                   (ice/schema->map (.getValue e) (int (.getKey e)))))
           (sort-by :schema-id)
           vec)))

  (list-snapshots [_ table-ref]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (table-snapshots table)))

  (compute-table-stats [_ table-ref opts]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (ice-metrics/table->stats table opts)))

  (detect-orphan-files [_ table-ref opts]
    (let [tid   (->table-identifier table-ref)
          table (.loadTable glue-catalog tid)]
      (orphans/detect table opts)))

  Closeable
  (close [_]
    (.close glue-catalog)))

(defn open
  "Open a connection to an AWS Glue Iceberg catalog.

   Required config keys:
   - `:id`         stable adapter id (string or keyword) returned by
                   `catalog-id` and recorded on every table-ref.
   - `:warehouse`  S3 warehouse location, e.g. \"s3://bucket/iceberg/\".

   Optional config keys:
   - `:region`                AWS region for both Glue and S3 clients.
   - `:glue-endpoint`         override Glue endpoint (LocalStack: http://localhost:4566).
   - `:s3-endpoint`           override S3 endpoint (LocalStack/MinIO).
   - `:access-key`            static AWS access key id (LocalStack only).
   - `:secret-key`            static AWS secret access key (LocalStack only).
   - `:s3-path-style-access?` use path-style URLs (required for LocalStack/MinIO).
   - `:glue-catalog-id`       override the Glue catalog id (default: account id).
   - `:glue-skip-archive?`    skip Glue table version archives.
   - `:extra-properties`      passthrough map for any other GlueCatalog property.

   Returns a `GlueCatalogAdapter` which is also `Closeable`. Always close
   it when the system stops to release the underlying AWS clients."
  [{:keys [id warehouse] :as config}]
  (when-not (string? warehouse)
    (throw (ex-info "Glue catalog requires a :warehouse string"
                    {:id id})))
  (let [adapter-id (or id "glue")
        cat        (GlueCatalog.)
        props      (build-properties config)]
    (.initialize cat (str adapter-id) props)
    (->GlueCatalogAdapter adapter-id cat)))
