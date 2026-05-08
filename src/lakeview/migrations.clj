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

(defn pending-names
  "Return the list of unapplied migration names (e.g.
   `\"findings\"`). Migratus strips the numeric prefix on output."
  [db-spec]
  (vec (migratus/pending-list (migratus-config db-spec))))

(defn applied-names
  "Return the list of applied migration names, oldest first.
   Migratus strips the numeric prefix on output."
  [db-spec]
  (vec (migratus/completed-list (migratus-config db-spec))))

(defn applied-ids
  "Return the list of applied migration ids (numeric, e.g. 1 2 3 4),
   oldest first. Uses migratus's internal `select-migrations` which
   yields `[id name]` pairs -- `applied-names` strips the id and is
   not enough on its own to drive a targeted rollback."
  [db-spec]
  (->> (migratus/select-migrations (migratus-config db-spec)
                                   migratus/completed-migrations)
       (mapv first)
       sort
       vec))

(defn rollback-to!
  "Roll back every applied migration whose id is greater than
   `target-id`, newest first. `target-id` of 0 unwinds the whole
   stack. A target id greater than the highest applied migration
   is a no-op.

   Operator path for recovering from a bad release: `rollback-to!`
   to the last good id, then redeploy the prior image."
  [db-spec target-id]
  (let [cfg (migratus-config db-spec)
        ;; One down per id keeps each rollback in its own transaction
        ;; -- a mid-stream failure leaves the store recoverable. The
        ;; explicit `apply` is because `migratus/down` is variadic
        ;; (`[config & ids]`).
        ids (->> (applied-ids db-spec)
                 (filter #(> % target-id))
                 (sort >))]
    (doseq [id ids]
      (migratus/down cfg id))
    {:rolled-back (vec ids)}))

(defn pending
  "Backward-compatible alias for `pending-names`."
  [db-spec]
  (pending-names db-spec))
