(ns lakeview.main
  "LakeView entry point.

   Reads connection settings from environment variables (Twelve-Factor
   style) so the same uberjar can be used in CI, dev, and prod without
   bundling secrets:

     LAKEVIEW_PG_URL             jdbc:postgresql://... (REQUIRED unless
                                 LAKEVIEW_PROFILE=dev, in which case it
                                 defaults to the docker-compose fixture)
     LAKEVIEW_PROFILE            'dev' enables fixture defaults
     LAKEVIEW_TRINO_URL          jdbc:trino://... (engine off when absent)
     LAKEVIEW_TRINO_USER         engine username (default 'lakeview')
     LAKEVIEW_HTTP_PORT          default 8090
     LAKEVIEW_DEV_TOKEN          bearer token enforced on /api/v1
     LAKEVIEW_BOOTSTRAP_PROFILE  'fixture-rest' wires the docker-compose
                                 iceberg-rest catalog with demo.{customers,
                                 orders, shipments}; absent = no bootstrap"
  (:require [lakeview.system :as system])
  (:import (java.util UUID))
  (:gen-class))

(def ^:private dev-pg-url
  "jdbc:postgresql://localhost:5432/lakeview?user=lakeview&password=lakeview")

(def ^:private fixture-tenant-id
  "Deterministic tenant UUID for the docker-compose fixture profile.
   Stable across container restarts so `catalogs.tenant_id` does not
   churn between LakeView restarts."
  (UUID/fromString "00000000-0000-0000-0000-000000000001"))

(defn- fixture-rest-bootstrap
  "Bootstrap config for the iceberg-rest fixture (issue #67).

   Matches the docker-compose service names so LakeView running in the
   same compose network can reach the catalog over its in-cluster DNS."
  []
  {:tenant-id     fixture-tenant-id
   :name          "iceberg-rest"
   :type          "rest"
   :config        {:url "http://iceberg-rest:8181"}
   :namespace     ["demo"]
   :trino-catalog "iceberg"
   :tables        ["customers" "orders" "shipments"]
   :interval-ms   60000})

(defn- bootstrap-from-profile [profile]
  (case profile
    nil            nil
    "fixture-rest" (fixture-rest-bootstrap)
    (throw (ex-info (str "unknown LAKEVIEW_BOOTSTRAP_PROFILE '" profile
                         "' (supported: fixture-rest)")
                    {:profile profile}))))

(defn config-from-env
  "Pure variant of `config` that reads via `getenv` (a `(fn [k] ...)`).
   Decoupled from `System/getenv` so unit tests can stub the environment
   without process-level state."
  [getenv]
  (let [pg         (or (getenv "LAKEVIEW_PG_URL")
                       (when (= "dev" (getenv "LAKEVIEW_PROFILE")) dev-pg-url)
                       (throw (ex-info
                               "LAKEVIEW_PG_URL is required (set LAKEVIEW_PROFILE=dev to use the fixture default)"
                               {:env-var "LAKEVIEW_PG_URL"})))
        trino-url  (getenv "LAKEVIEW_TRINO_URL")
        trino-user (or (getenv "LAKEVIEW_TRINO_USER") "lakeview")
        port       (Integer/parseInt (or (getenv "LAKEVIEW_HTTP_PORT") "8090"))
        bootstrap  (bootstrap-from-profile (getenv "LAKEVIEW_BOOTSTRAP_PROFILE"))]
    (cond-> {:db   {:jdbcUrl pg}
             :http {:port port :join? false}
             :auth {:dev-token (getenv "LAKEVIEW_DEV_TOKEN")}}
      trino-url (assoc :engine {:url trino-url :user trino-user})
      bootstrap (assoc :bootstrap bootstrap))))

(defn config
  "Read configuration from `System/getenv`."
  []
  (config-from-env #(System/getenv %)))

(defonce ^:private running (atom nil))

(defn -main
  [& _]
  (when @running (system/stop! @running))
  (let [sys (system/start! (config))]
    (reset! running sys)
    (println "LakeView listening on port"
             (get-in (config) [:http :port]))
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. #(when @running (system/stop! @running))))
    (when-let [server (:server sys)]
      (.join server))))
