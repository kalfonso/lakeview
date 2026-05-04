(ns lakeview.audit
  "API audit log per PRD::Security baseline.

   PRD requires every view-read to append a row to `audit_events`
   capturing user, timestamp, catalog, namespace, and table scope.
   Implemented as a Ring middleware (`wrap-audit-log`) that runs
   the handler, then writes one row to `audit_events` post-response.

   Slice-of-the-day boundaries:
     - tenant_id -- recorded as nil until tenant scoping lands.
     - user_id   -- recorded as the bearer-token fingerprint (first
                    8 chars of SHA-256). OIDC subject claims replace
                    this when `wrap-bearer-token` is upgraded.
     - request_id -- honoured from the `x-request-id` request header
                     when present; otherwise a UUID is generated.
                     Always echoed on the response.

   The middleware is intentionally NOT yet attached to the `/api/v1`
   route stack. It lands as a separate change so the schema and the
   recording surface can be reviewed in isolation, before they touch
   `lakeview.api/router` (currently in flight on multiple PRs)."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.security MessageDigest)
           (java.util UUID)))

(set! *warn-on-reflection* true)

(defn- token-fingerprint
  "Stable fingerprint of a bearer token for audit attribution without
   storing the secret. SHA-256, hex-encoded, first 8 chars."
  [^String token]
  (when token
    (let [md  (MessageDigest/getInstance "SHA-256")
          buf (.digest md (.getBytes token "UTF-8"))
          hex (apply str (map #(format "%02x" %) buf))]
      (subs hex 0 8))))

(defn- bearer-token [req]
  (let [authz (get-in req [:headers "authorization"])]
    (when (and (string? authz)
               (.startsWith ^String authz "Bearer "))
      (subs authz 7))))

(defn- request-id [req]
  (or (get-in req [:headers "x-request-id"])
      (str (UUID/randomUUID))))

(defn- remote-addr [req]
  (or (get-in req [:headers "x-forwarded-for"])
      (:remote-addr req)))

(defn record!
  "Insert one row into `audit_events`. Returns the row's :id.

   `event` keys (all values may be nil unless noted):
     :occurred-at   java.time.OffsetDateTime  -- defaults to now()
     :tenant-id     UUID
     :user-id       String
     :request-id    String                    -- required
     :action        String                    -- required
     :method        String                    -- required, validated by CHECK
     :path          String                    -- required
     :catalog-id    Long
     :namespace-id  Long
     :table-id      Long
     :http-status   Integer                   -- required, 100-599
     :duration-ms   Integer
     :remote-addr   String"
  [ds {:keys [occurred-at tenant-id user-id request-id action method path
              catalog-id namespace-id table-id http-status duration-ms
              remote-addr]}]
  (let [row (jdbc/execute-one!
             ds
             ["INSERT INTO audit_events
                 (occurred_at, tenant_id, user_id, request_id, action,
                  method, path, catalog_id, namespace_id, table_id,
                  http_status, duration_ms, remote_addr)
               VALUES (COALESCE(?, now()), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               RETURNING id"
              occurred-at tenant-id user-id request-id action
              method path catalog-id namespace-id table-id
              http-status duration-ms remote-addr]
             {:builder-fn rs/as-unqualified-kebab-maps})]
    (:id row)))

(defn- route-action
  "Derive a stable logical action name from the matched reitit route.
   Falls back to `<method>:<uri>` when the route is unknown."
  [{:keys [request-method uri] :as req}]
  (let [method (some-> request-method name str/upper-case)
        ;; reitit-ring puts the matched data under :reitit.core/match
        match  (:reitit.core/match req)
        tmpl   (some-> match :template)
        named  (some-> match :data :name)]
    (cond
      named         (name named)
      tmpl          (str method " " tmpl)
      :else         (str method " " uri))))

(defn- safe-record! [ds event]
  (try
    (record! ds event)
    (catch Throwable t
      ;; Audit-log writes must never break a real request. Print and
      ;; move on; the operator can monitor `audit_events` lag if writes
      ;; start failing. (Stderr keeps it visible without dragging in a
      ;; logger dependency the rest of slice 1 does not yet use.)
      (binding [*out* *err*]
        (println "[lakeview.audit] failed to record event:"
                 (.getMessage t)))
      nil)))

(defn wrap-audit-log
  "Ring middleware. Runs `handler`, attaches `x-request-id` to the
   response, and writes one row to `audit_events` after the response
   is produced.

   Options:
     :datasource  required. javax.sql.DataSource for `audit_events` writes.
     :async?      when true, dispatch the DB write on a future so the
                  HTTP latency budget is not affected. Default true.
     :tenant-fn   (fn [req] tenant-uuid) -- pluggable tenant resolver.
                  Default returns nil until tenant scoping lands."
  [handler {:keys [datasource async? tenant-fn]
            :or   {async?    true
                   tenant-fn (constantly nil)}}]
  (assert datasource "wrap-audit-log requires :datasource")
  (fn [req]
    (let [rid    (request-id req)
          start  (System/currentTimeMillis)
          req+   (assoc req ::request-id rid)
          resp   (handler req+)
          status (or (:status resp) 500)
          ev     {:request-id  rid
                  :tenant-id   (tenant-fn req+)
                  :user-id     (token-fingerprint (bearer-token req+))
                  :action      (route-action req+)
                  :method      (-> req+ :request-method name
                                   str/upper-case)
                  :path        (:uri req+)
                  :http-status status
                  :duration-ms (- (System/currentTimeMillis) start)
                  :remote-addr (remote-addr req+)}
          write  (fn [] (safe-record! datasource ev))]
      (if async?
        (future (write))
        (write))
      (-> resp
          (assoc-in [:headers "x-request-id"] rid)))))
