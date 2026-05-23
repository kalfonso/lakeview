(ns lakeview.orphan-files
  "Detect files under an Iceberg table's storage prefix that are no
   longer referenced by any live snapshot, manifest list, manifest,
   data file, or delete file (issue #100).

   Strategy mirrors the reference detector in the issue body:

     1. Collect every file path the iceberg metadata still references
        (metadata.json, previous metadata files, snapshot manifest
        lists, manifests, data files, delete files + their
        `referencedDataFile`).
     2. List every file that physically exists under the table
        location via `SupportsPrefixOperations.listPrefix`.
     3. Orphans = listed - referenced, filtered by mtime cutoff
        (files newer than `now - older-than-days` are skipped to
        avoid flagging an in-flight commit).
     4. Group orphans by partition path so the UI's Orphan-files
        pane can report \"this partition has N stray files totalling
        M bytes\".

   Path comparison is done after normalising the storage URI to a
   canonical form: `s3a://` -> `s3://`, `abfs://` -> `abfss://`, and
   trailing slashes stripped. Iceberg metadata may record a path
   under one scheme alias while the FileIO lists it under another,
   so without normalisation `Set.contains` misses a real reference."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import (java.util.concurrent TimeUnit)
           (org.apache.iceberg ContentFile DeleteFile HasTableOperations
                               ManifestContent ManifestFile ManifestFiles
                               ManifestReader Snapshot Table TableMetadata
                               TableMetadata$MetadataLogEntry)
           (org.apache.iceberg.io FileIO FileInfo SupportsPrefixOperations)))

(set! *warn-on-reflection* true)

(def ^:private default-older-than-days 3)
(def ^:private default-max-files       500)

(defn normalise
  "Canonicalise a storage path for set comparison. `s3a://` and `abfs://`
   are common aliases for `s3://` and `abfss://`; trailing slashes are
   stripped so a metadata location recorded with a slash still matches
   the listing's version without one."
  ^String [^String path]
  (when path
    (let [p (-> path
                (str/replace "s3a://"  "s3://")
                (str/replace "abfs://" "abfss://"))]
      (if (str/ends-with? p "/")
        (subs p 0 (dec (count p)))
        p))))

(defn- conj-known [acc ^String path]
  (if-let [p (normalise path)]
    (conj acc p)
    acc))

(defn- open-manifest-reader
  ^ManifestReader [^Table table ^ManifestFile manifest]
  (if (= (.content manifest) ManifestContent/DATA)
    (ManifestFiles/read manifest (.io table) (.specs table))
    (ManifestFiles/readDeleteManifest manifest (.io table) (.specs table))))

(defn- collect-from-manifest
  "Accumulate every data/delete-file path inside one manifest into the
   running known-set. Failures are logged and the manifest is skipped --
   a single corrupt manifest must not abort the whole detector."
  [^Table table acc ^ManifestFile mf]
  (try
    (with-open [reader (open-manifest-reader table mf)]
      (let [it  (.iterator reader)
            !a  (volatile! acc)]
        (while (.hasNext it)
          (let [^ContentFile cf (.next it)]
            (vswap! !a conj-known (str (.path cf)))
            (when (instance? DeleteFile cf)
              (when-let [r (.referencedDataFile ^DeleteFile cf)]
                (vswap! !a conj-known r)))))
        @!a))
    (catch Exception e
      (log/warnf "orphan-detector: cannot read manifest %s -- %s"
                 (.path mf) (.getMessage e))
      acc)))

(defn- snapshot-manifests
  [^Table table ^Snapshot snap]
  (try
    (vec (.allManifests snap (.io table)))
    (catch Exception e
      (log/warnf "orphan-detector: skip snapshot %s -- %s"
                 (.snapshotId snap) (.getMessage e))
      [])))

(defn- collect-known-files
  "Walk every reachable iceberg artefact and accumulate normalised
   paths into a hash-set."
  [^Table table]
  (let [ops      (.operations ^HasTableOperations table)
        ^TableMetadata md (.current ops)
        with-md   (-> #{}
                      (conj-known (.metadataFileLocation md))
                      (as-> acc
                            (reduce (fn [a ^TableMetadata$MetadataLogEntry e]
                                      (conj-known a (.file e)))
                                    acc
                                    (.previousFiles md))))]
    (reduce (fn [acc ^Snapshot snap]
              (let [with-list (cond-> acc
                                (.manifestListLocation snap)
                                (conj-known (.manifestListLocation snap)))]
                (reduce (fn [a mf] (collect-from-manifest table a mf))
                        with-list
                        (snapshot-manifests table snap))))
            with-md
            (.snapshots table))))

(defn- list-actual-files
  "Return a vector of `[path size created-at-ms]` triples under
   `table.location()`. Returns nil if the FileIO does not support
   prefix listing; the caller surfaces the unsupported state in the
   payload."
  [^Table table]
  (let [^FileIO io (.io table)
        prefix     (normalise (.location table))]
    (when (instance? SupportsPrefixOperations io)
      (let [iter (.listPrefix ^SupportsPrefixOperations io prefix)
            out  (transient [])]
        (doseq [^FileInfo fi iter]
          (conj! out [(.location fi) (.size fi) (.createdAtMillis fi)]))
        (persistent! out)))))

(defn partition-for
  "Extract the partition portion of a file path under `<table-loc>/data/`.

   For an iceberg-laid-out data file the path is
   `<table-loc>/data/<partition-key>=<value>/.../<filename>`. The
   partition rollup uses every segment between `/data/` and the
   trailing filename. Files outside `/data/` bucket as `(non-data)`."
  [^String table-location ^String path]
  (let [loc  (normalise table-location)
        p    (normalise path)
        data (str loc "/data/")]
    (if (str/starts-with? p data)
      (let [tail (subs p (count data))
            slash-idx (.lastIndexOf tail "/")]
        (if (neg? slash-idx)
          "(root)"
          (subs tail 0 slash-idx)))
      "(non-data)")))

(defn- compute-cutoff-ms [^long older-than-days]
  (- (System/currentTimeMillis)
     (.toMillis TimeUnit/DAYS older-than-days)))

(defn- include-orphan?
  [created-at-ms ^long cutoff-ms]
  (cond
    (nil? created-at-ms)         true
    (zero? (long created-at-ms)) true
    :else                        (< (long created-at-ms) cutoff-ms)))

(defn detect
  "Pure-data orphan detection entry point. Takes an Iceberg `Table` and
   returns the wire payload documented in
   `lakeview.catalog/detect-orphan-files`. Pulled out of the protocol
   implementations so both adapters share one code path and the logic
   can be unit-tested with a small fake.

   `opts` keys (see protocol docstring for defaults):
     :older-than-days  cutoff floor on file mtime; skips in-flight
                       commits.
     :max-files        cap on the flat `:files` list."
  [^Table table opts]
  (let [days        (long (or (:older-than-days opts) default-older-than-days))
        max-files   (long (or (:max-files opts) default-max-files))
        cutoff-ms   (compute-cutoff-ms days)
        location    (normalise (.location table))
        listing     (try (list-actual-files table)
                         (catch Exception e
                           (log/warnf "orphan-detector: list-prefix failed -- %s"
                                      (.getMessage e))
                           ::failed))]
    (cond
      (nil? listing)
      {:supported?      false
       :total-files     0
       :total-bytes     0
       :older-than-days days
       :older-than-ms   cutoff-ms
       :location        location
       :partitions      []
       :files           []
       :notes           ["The catalog's FileIO does not implement SupportsPrefixOperations; orphan listing is unavailable for this storage backend."]}

      (= ::failed listing)
      {:supported?      false
       :total-files     0
       :total-bytes     0
       :older-than-days days
       :older-than-ms   cutoff-ms
       :location        location
       :partitions      []
       :files           []
       :notes           ["Listing the table prefix failed -- check storage credentials and network access."]}

      :else
      (let [known   (collect-known-files table)
            orphans (->> listing
                         (remove (fn [[p _ _]] (contains? known (normalise p))))
                         (filter (fn [[_ _ mt]] (include-orphan? mt cutoff-ms)))
                         (sort-by first))
            with-meta (mapv (fn [[p sz mt]]
                              {:path           (normalise p)
                               :bytes          (long sz)
                               :partition      (partition-for location p)
                               :created-at-ms  mt})
                            orphans)
            by-partition (->> with-meta
                              (group-by :partition)
                              (mapv (fn [[part rows]]
                                      {:partition part
                                       :files     (count rows)
                                       :bytes     (reduce + 0 (map :bytes rows))}))
                              (sort-by (fn [r] (- (long (:bytes r)))))
                              vec)
            total-bytes (reduce + 0 (map :bytes with-meta))]
        {:supported?      true
         :total-files     (count with-meta)
         :total-bytes     total-bytes
         :older-than-days days
         :older-than-ms   cutoff-ms
         :location        location
         :partitions      by-partition
         :files           (vec (take max-files with-meta))
         :notes           []}))))
