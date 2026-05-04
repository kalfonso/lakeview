(ns lakeview.migrations
  "Migratus entrypoint for the `resources/migrations/` SQL set.

   `migratus-config` builds the canonical config for the system; CLI
   entry points (`migrate!`, `rollback!`) are the same the system uses
   at startup. Two reasons to keep them separate from `lakeview.system`:
   migration state is observable independently of the running app, and
   a CI job (or human operator) can run them ahead of a deploy."
  (:require [migratus.core :as migratus]))

(defn migratus-config
  "Build a migratus config map for a `next.jdbc` datasource spec.

   `db-spec` may be either:
     - a map with :jdbcUrl plus optional :user/:password
     - or a `javax.sql.DataSource`
   migratus accepts both via `:db`."
  [db-spec]
  {:store         :database
   :migration-dir "migrations"
   :db            db-spec})

(defn migrate!
  "Apply all pending migrations against `db-spec`. Returns the migratus
   result (`nil` on success, otherwise a vector of failures)."
  [db-spec]
  (migratus/migrate (migratus-config db-spec)))

(defn rollback!
  "Roll back the last applied migration."
  [db-spec]
  (migratus/rollback (migratus-config db-spec)))

(defn pending
  "Return the list of unapplied migration names."
  [db-spec]
  (migratus/pending-list (migratus-config db-spec)))
