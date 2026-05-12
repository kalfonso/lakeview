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
                                 orders, shipments}; absent = no bootstrap
     LAKEVIEW_AUTO_MIGRATE       'false'/'0'/'no'/'off' to skip the
                                 startup `migrate!` call. Default is
                                 true so existing deployments do not
                                 change behaviour. Operators that prefer
                                 out-of-band migrations (CI step ahead
                                 of deploy) flip this off and run
                                 `lakeview migrate` themselves.

   CLI subcommands (single-shot, do NOT boot the HTTP server):
     migrate                Apply every pending migration.
     rollback               Roll back the last applied migration.
     rollback --to <id>     Roll back to a target id (0 = unwind all).
     pending                Print the list of unapplied migration names.
     state                  Print the list of applied migration names.

   No subcommand -> run the long-lived server (default behaviour)."
  (:require [lakeview.migrations :as migrations]
            [lakeview.system :as system])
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

   The `:config` keys are persisted on `catalogs.config` (JSONB) and
   fed verbatim to `lakeview.catalog.rest/open` when the Schema tab
   needs to load a table through the Iceberg Java SDK. S3 wiring is
   what the fixture's ministack accepts; production deployments
   persist their own warehouse + creds the same way."
  []
  {:tenant-id     fixture-tenant-id
   :name          "iceberg-rest"
   :type          "rest"
   :config        {:uri                   "http://iceberg-rest:8181"
                   :warehouse             "s3://warehouse/"
                   :s3-endpoint           "http://ministack:4566"
                   :s3-region             "us-east-1"
                   :s3-access-key         "test"
                   :s3-secret-key         "test"
                   :s3-path-style-access? true}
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

(def ^:private off-values
  "Env-string spellings recognised as 'no, do not run migrations'."
  #{"false" "0" "no" "off"})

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
        bootstrap  (bootstrap-from-profile (getenv "LAKEVIEW_BOOTSTRAP_PROFILE"))
        auto-mig   (let [v (getenv "LAKEVIEW_AUTO_MIGRATE")]
                     (not (and v (contains? off-values
                                             (clojure.string/lower-case v)))))]
    (cond-> {:db   {:jdbcUrl pg}
             :http {:port port :join? false}
             :auth {:dev-token (getenv "LAKEVIEW_DEV_TOKEN")}
             :auto-migrate? auto-mig}
      trino-url (assoc :engine {:url trino-url :user trino-user})
      bootstrap (assoc :bootstrap bootstrap))))

(defn config
  "Read configuration from `System/getenv`."
  []
  (config-from-env #(System/getenv %)))

;; ----- CLI subcommand parsing -----------------------------------------

(defn parse-command
  "Parse argv into a dispatch token. Returns one of:

     [:serve]              -- no args, run the long-lived server
     [:migrate]            -- `migrate` subcommand
     [:rollback]           -- `rollback` (last only)
     [:rollback-to <id>]   -- `rollback --to <id>`
     [:pending]            -- `pending`
     [:state]              -- `state`

   Throws on unknown subcommands and malformed --to values so the
   caller exits with a non-zero status."
  [args]
  (let [[cmd & rest-args] args]
    (case cmd
      nil        [:serve]
      "migrate"  [:migrate]
      "pending"  [:pending]
      "state"    [:state]
      "rollback" (cond
                   (empty? rest-args)
                   [:rollback]

                   (and (= "--to" (first rest-args))
                        (some? (second rest-args)))
                   (let [raw (second rest-args)
                         n   (try (Long/parseLong raw)
                                  (catch NumberFormatException _ nil))]
                     (when (nil? n)
                       (throw (ex-info (str "--to expects a non-negative integer, got "
                                            (pr-str raw))
                                       {:arg raw})))
                     [:rollback-to n])

                   :else
                   (throw (ex-info "--to expects an integer id (e.g. `rollback --to 3`)"
                                   {:args args})))
      (throw (ex-info (str "unknown subcommand: " (pr-str cmd)
                           " (try migrate / rollback / pending / state)")
                      {:subcommand cmd})))))

;; ----- one-shot operations --------------------------------------------

(defn- run-cli! [cmd cfg]
  (let [db (:db cfg)]
    (case (first cmd)
      :migrate
      (do (migrations/migrate! db)
          (println "migrate: completed."))

      :rollback
      (do (migrations/rollback! db)
          (println "rollback: completed."))

      :rollback-to
      (let [target (second cmd)
            {:keys [rolled-back]} (migrations/rollback-to! db target)]
        (println (str "rollback-to " target ": rolled back ids "
                      (pr-str rolled-back))))

      :pending
      (let [ns (migrations/pending-names db)]
        (if (seq ns)
          (do (println "pending migrations:")
              (doseq [n ns] (println "  " n)))
          (println "pending migrations: (none)")))

      :state
      (let [ns (migrations/applied-names db)]
        (if (seq ns)
          (do (println "applied migrations:")
              (doseq [n ns] (println "  " n)))
          (println "applied migrations: (none)"))))))

;; ----- server boot ----------------------------------------------------

(defonce ^:private running (atom nil))

(defn- run-server! [cfg]
  (when @running (system/stop! @running))
  ;; `system/start!` reads `:auto-migrate?` and skips its internal
  ;; `migrate!` call when false. Operators that flipped
  ;; `LAKEVIEW_AUTO_MIGRATE=false` are expected to have run
  ;; `lakeview migrate` out of band before the server starts.
  (let [sys (system/start! cfg)]
    (reset! running sys)
    (println "LakeView listening on port" (get-in cfg [:http :port]))
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. #(when @running (system/stop! @running))))
    (when-let [server (:server sys)]
      (.join server))))

(defn -main
  [& args]
  (let [cmd (parse-command args)
        cfg (config)]
    (case (first cmd)
      :serve (run-server! cfg)
      (run-cli! cmd cfg))))
