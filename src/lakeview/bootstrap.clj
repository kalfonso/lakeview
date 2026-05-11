(ns lakeview.bootstrap
  "Idempotent registration of a catalog + namespace + tables in the
   LakeView metadata store, used by `lakeview.system/start!` to wire
   `make ui-up` and the docker-compose lakeview service to a known set
   of demo tables without requiring the operator to hand-curl
   onboarding endpoints (issue #67).

   Returns scanner-target maps shaped for `lakeview.scanner/scanner-loop!`
   minus `:datasource` and `:engine`, which the system layer attaches.

   v1 constraints:
     - single namespace per call (slice-1 supports single-level
       namespaces only -- multi-part Iceberg namespaces are issue #57)
     - the engine table-ref uses `:trino-catalog` when present, falling
       back to `:name` so the lakeview catalog name and the Trino-side
       JDBC catalog name can differ (the docker fixture has
       `iceberg-rest` as the lakeview name and `iceberg` as Trino's
       catalog ID)."
  (:require [clojure.string :as str]
            [lakeview.persistence :as p]))

(defn- table-ref-string [catalog-name namespace-parts table-name]
  (str catalog-name "."
       (str/join "." namespace-parts)
       "."
       table-name))

(defn bootstrap!
  "Register `(catalog, namespace, tables...)` into the metadata store
   and return scanner-target maps.

   Spec:
     :tenant-id      UUID                          (required)
     :name           string -- catalogs.name        (required)
     :type           string -- catalogs.type        (required: rest/glue/...)
     :config         map   -- catalogs.config jsonb (required, may be {})
     :namespace      vector of strings              (required, single-level only)
     :tables         seq of table names             (required, may be empty)
     :trino-catalog  string -- engine-side catalog  (optional, defaults to :name)
     :interval-ms    long   -- scanner cadence      (optional, default 300_000)

   Returns:
     {:catalog-id     <bigint>
      :namespace-id   <bigint>
      :scanner-targets [{:tenant-id ... :catalog-id ... :table-id ...
                         :table-ref {:catalog :schema :table}
                         :interval-ms ...} ...]}"
  [datasource {:keys [tenant-id name type config namespace tables
                      trino-catalog interval-ms]
               :or   {interval-ms 300000}}]
  (let [cid       (p/upsert-catalog! datasource
                                     {:tenant-id tenant-id
                                      :name      name
                                      :type      type
                                      ;; Persist `:trino_catalog` in
                                      ;; the JSONB so the API can
                                      ;; recover the engine-side
                                      ;; catalog at request time
                                      ;; (issue #79; /storage runs
                                      ;; live against the engine).
                                      :config    (cond-> (or config {})
                                                   trino-catalog
                                                   (assoc :trino_catalog
                                                          trino-catalog))})
        nsid      (p/upsert-namespace! datasource
                                       {:catalog-id cid :parts namespace})
        engine-cat (or trino-catalog name)
        schema     (str/join "." namespace)
        targets   (mapv (fn [tbl]
                          (let [tid (p/upsert-table!
                                     datasource
                                     {:catalog-id   cid
                                      :namespace-id nsid
                                      :name         tbl
                                      :table-ref    (table-ref-string
                                                     name namespace tbl)})]
                            {:tenant-id   tenant-id
                             :catalog-id  cid
                             :table-id    tid
                             :table-ref   {:catalog engine-cat
                                           :schema  schema
                                           :table   tbl}
                             :interval-ms interval-ms}))
                        tables)]
    {:catalog-id      cid
     :namespace-id    nsid
     :scanner-targets targets}))
