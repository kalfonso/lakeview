(ns lakeview.main
  "Slice 1 entry point.

   Reads connection settings from environment variables (Twelve-Factor
   style) so the same uberjar can be used in CI, dev, and prod without
   bundling secrets:

     LAKEVIEW_PG_URL   jdbc:postgresql://... (REQUIRED unless
                       LAKEVIEW_PROFILE=dev, in which case it
                       defaults to the docker-compose fixture)
     LAKEVIEW_PROFILE  'dev' enables fixture defaults; any other
                       value (or absent) requires explicit env
                       config and fails fast on missing values
     LAKEVIEW_TRINO_URL jdbc:trino://... (optional; engine disabled when
                                          absent)
     LAKEVIEW_TRINO_USER  username for the Trino engine
     LAKEVIEW_HTTP_PORT   default 8090
     LAKEVIEW_DEV_TOKEN   bearer token enforced on /api/v1 routes
                          (engine = no-auth when absent)"
  (:require [lakeview.system :as system])
  (:gen-class))

(defn- env [k default] (or (System/getenv k) default))

(def ^:private dev-pg-url
  "jdbc:postgresql://localhost:5432/lakeview?user=lakeview&password=lakeview")

(defn- dev-profile? [] (= "dev" (env "LAKEVIEW_PROFILE" nil)))

(defn- pg-url []
  (or (env "LAKEVIEW_PG_URL" nil)
      (when (dev-profile?) dev-pg-url)
      (throw (ex-info
              "LAKEVIEW_PG_URL is required (set LAKEVIEW_PROFILE=dev to use the fixture default)"
              {:env-var "LAKEVIEW_PG_URL"}))))

(defn config
  []
  (let [trino-url  (env "LAKEVIEW_TRINO_URL" nil)
        trino-user (env "LAKEVIEW_TRINO_USER" "lakeview")]
    (cond-> {:db   {:jdbcUrl (pg-url)}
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
