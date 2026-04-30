(ns lakeview.engine
  "Query engine connector protocol.

   A query engine runs SQL produced by lakeview.sql.* against Iceberg
   metadata views ($files, $snapshots, $manifests, $all_data_files, ...)
   and returns rows as plain Clojure maps. v1 engines: Trino, Athena,
   Spark, Snowflake, Databricks SQL (DESIGN.md §6.1).

   Each engine implementation owns its dialect translation: receive a
   Trino-shaped SQL string, rewrite per-dialect if needed, execute, and
   normalize result column names to keywords matching the SQL aliases.")

(defprotocol QueryEngine
  "Executes Iceberg metadata-view SQL against a customer query engine."
  (engine-id [this]
    "Stable identifier, e.g. :trino, :athena, :snowflake, :spark.")
  (execute-sql [this sql]
    "Run `sql` and return a vector of row maps. Column names are keywords
     matching the SQL aliases (e.g. :total_files, :snapshot_id). The engine
     is responsible for any dialect rewrites needed to make Trino-shaped
     SQL run on the underlying database."))

(defn engine?
  "Predicate: is `x` a QueryEngine implementation?"
  [x]
  (satisfies? QueryEngine x))
