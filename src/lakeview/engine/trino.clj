(ns lakeview.engine.trino
  "Trino JDBC implementation of `lakeview.engine/QueryEngine`.

   Receives Trino-shaped SQL strings from `lakeview.sql.trino`, executes
   them against a real Trino cluster via JDBC, and returns row maps with
   keyword keys matching the SQL aliases.

   Per `docs/API.md` §4.2: snapshot rows preserve snake_case column
   names (matching the engine's metadata view shape); analytics layers
   re-key to kebab-case downstream."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.engine :as engine])
  (:import (java.io Closeable)
           (java.sql Connection)
           (java.util Properties)))

(set! *warn-on-reflection* true)

(defn- ^Properties build-properties
  "Translate a connection-config map into a JDBC Properties object.

   Keys consumed (all optional except :user):
     :user                Trino username (required)
     :password            password for username/password auth
     :ssl                 boolean, enables HTTPS transport
     :session-properties  map of {string string} session params
                          (e.g. {\"query_max_run_time\" \"5m\"})

   Unknown keys are ignored. The session-property map is encoded into
   Trino's `sessionProperties` JDBC property as a comma-separated
   k=v list per Trino JDBC docs."
  [{:keys [user password ssl session-properties]}]
  (when-not (string? user)
    (throw (ex-info "Trino engine requires :user (string)" {:user user})))
  (let [props (Properties.)]
    (.setProperty props "user" user)
    (when password
      (.setProperty props "password" password))
    (when ssl
      (.setProperty props "SSL" "true"))
    (when (seq session-properties)
      (.setProperty props "sessionProperties"
                    (->> session-properties
                         (map (fn [[k v]] (str k "=" v)))
                         (str/join ","))))
    props))

(defn- normalize-row
  "Lower-case all column names so the keyword keys match the SQL aliases
   exactly (Trino returns aliases in their original case via
   ResultSetMetaData but some drivers upper-case them; tests expect
   lower-case keywords)."
  [row]
  (reduce-kv
   (fn [acc k v]
     (assoc acc (keyword (str/lower-case (name k))) v))
   {}
   row))

(defrecord TrinoEngine [id ^javax.sql.DataSource datasource closed?]
  engine/QueryEngine
  (engine-id [_] id)
  (execute-sql [_ sql]
    (when @closed?
      (throw (ex-info "Trino engine is closed" {:engine-id id})))
    (try
      (->> (jdbc/execute! datasource [sql]
                          {:builder-fn rs/as-unqualified-lower-maps})
           (mapv normalize-row))
      (catch Exception e
        (throw (ex-info "Trino query failed"
                        {:engine-id id
                         :sql sql
                         :cause (.getMessage e)}
                        e)))))

  Closeable
  (close [_]
    (reset! closed? true)
    (when (instance? Closeable datasource)
      (.close ^Closeable datasource))))

(defn- jdbc-url
  "Build a `jdbc:trino://...` URL from config.

   :url, if provided, wins. Otherwise compose from :host (required when
   :url absent), :port (default 8080), :catalog (optional default
   catalog), and :schema (optional default schema)."
  [{:keys [url host port catalog schema]}]
  (or url
      (let [host (or host
                     (throw (ex-info "Trino engine requires :url or :host" {})))
            port (or port 8080)]
        (cond-> (format "jdbc:trino://%s:%d" host port)
          catalog (str "/" catalog)
          (and catalog schema) (str "/" schema)))))

(defn engine
  "Build a `TrinoEngine` from a config map.

   Required keys: :user (string), and either :url or :host.
   Optional keys: :id (defaults to :trino), :password, :ssl, :port,
   :catalog, :schema, :session-properties.

   Returns a record satisfying `lakeview.engine/QueryEngine` and
   `java.io.Closeable`."
  [{:keys [id] :or {id :trino} :as config}]
  (let [url   (jdbc-url config)
        props (build-properties config)
        ;; next.jdbc's `get-datasource` does not accept a `:properties`
        ;; map directly -- the Trino JDBC driver receives it as an
        ;; unknown connection property named "properties". Wrap a
        ;; bespoke `javax.sql.DataSource` that calls
        ;; `DriverManager/getConnection(url, props)` instead.
        ds    (reify javax.sql.DataSource
                (getConnection [_]
                  (java.sql.DriverManager/getConnection url props))
                (getConnection [_ user pwd]
                  (let [p (Properties.)]
                    (.putAll p props)
                    (.setProperty p "user" user)
                    (when pwd (.setProperty p "password" pwd))
                    (java.sql.DriverManager/getConnection url p))))]
    (->TrinoEngine id ds (atom false))))
