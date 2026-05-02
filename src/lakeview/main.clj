(ns lakeview.main
  "Slice 1 entry point.

   Reads connection settings from environment variables (Twelve-Factor
   style) so the same uberjar can be used in CI, dev, and prod without
   bundling secrets:

     LAKEVIEW_PG_URL   jdbc:postgresql://... (default points at the
                       docker-compose fixture)
     LAKEVIEW_TRINO_URL jdbc:trino://... (optional; engine disabled when
                                          absent)
     LAKEVIEW_TRINO_USER  username for the Trino engine
     LAKEVIEW_HTTP_PORT   default 8090
     LAKEVIEW_DEV_TOKEN   bearer token enforced on /api/v1 routes
                          (engine = no-auth when absent)"
  (:require [lakeview.system :as system])
  (:gen-class))

(defn- env [k default] (or (System/getenv k) default))

(defn config
  []
  (let [trino-url  (env "LAKEVIEW_TRINO_URL" nil)
        trino-user (env "LAKEVIEW_TRINO_USER" "lakeview")]
    (cond-> {:db   {:jdbcUrl (env "LAKEVIEW_PG_URL"
                                  "jdbc:postgresql://localhost:5432/lakeview?user=lakeview&password=lakeview")}
             :http {:port (Integer/parseInt (env "LAKEVIEW_HTTP_PORT" "8090"))
                    :join? false}
             :auth {:dev-token (env "LAKEVIEW_DEV_TOKEN" nil)}}
      trino-url (assoc :engine {:url trino-url :user trino-user}))))

(defonce ^:private running (atom nil))

(defn -main
  [& _]
  (when @running (system/stop! @running))
  (let [sys (system/start! (config))]
    (reset! running sys)
    (println "LakeView slice 1 listening on port"
             (get-in (config) [:http :port]))
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. #(when @running (system/stop! @running))))
    (when-let [server (:server sys)]
      (.join server))))
