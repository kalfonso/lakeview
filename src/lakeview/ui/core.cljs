(ns lakeview.ui.core
  "Root re-frame app for the LakeView UI.

   Slice 1 ships only the Health tab live; Storage/Timeline/Schema/
   Streaming render placeholder panels so the layout is testable
   end-to-end without expanding scope (per issue #40 'Out of scope').
   Catalog and table are read from `?catalog=&schema=&table=` query
   params so the dev fixture can be opened with a deep link.

   Auto-refresh (issue #69) polls `/health` on a default 30 s cadence;
   override with `?refresh=N` (seconds, clamped to >= 5)."
  (:require [reagent.dom.client :as rdom]
            [re-frame.core :as rf]
            [lakeview.ui.poll :as poll]
            [lakeview.ui.views.health :as health]))

(def ^:private default-table-ref
  "Hard-coded fallback for the local test-fixture (test-fixture/README.md).
   Slice 1 has no tenant/table picker; later slices add the navigation."
  {:catalog-id "iceberg-rest"
   :schema     "demo"
   :table      "orders"})

(defn- query [k]
  (when (exists? js/URLSearchParams)
    (.get (js/URLSearchParams. (.. js/window -location -search)) k)))

(defn- table-ref-from-query []
  {:catalog-id (or (query "catalog") (:catalog-id default-table-ref))
   :schema     (or (query "schema")  (:schema     default-table-ref))
   :table      (or (query "table")   (:table      default-table-ref))})

;; ----- re-frame seed ------------------------------------------------------

(rf/reg-event-db
 :app/init
 (fn [_ [_ table-ref]]
   {:active-tab :health
    :table-ref  table-ref}))

(rf/reg-event-db
 :app/select-tab
 (fn [db [_ tab]] (assoc db :active-tab tab)))

(rf/reg-sub :app/active-tab (fn [db _] (:active-tab db)))
(rf/reg-sub :app/table-ref  (fn [db _] (:table-ref db)))

;; ----- layout ------------------------------------------------------------

(def ^:private tabs
  "[id label] pairs. Order matches the mockup's table-detail tabs."
  [[:health    "Health"]
   [:storage   "Storage"]
   [:timeline  "Timeline"]
   [:schema    "Schema"]
   [:streaming "Streaming"]])

(defn- placeholder [label]
  [:div.placeholder
   (str label " - placeholder. Lands in a later slice.")])

(defn- tab-panel [active]
  (case active
    :health [health/live-panel]
    [placeholder (some (fn [[k l]] (when (= k active) l)) tabs)]))

(defn- tab-strip []
  (let [active @(rf/subscribe [:app/active-tab])]
    [:div.tabs
     (for [[id label] tabs]
       ^{:key (name id)}
       [:div {:class (str "tab" (when (= id active) " active"))
              :on-click #(rf/dispatch [:app/select-tab id])}
        label])]))

(defn- topbar [{:keys [catalog-id schema table]}]
  [:div.topbar
   [:div.breadcrumb
    [:a "fleet"]
    [:span.sep "/"]
    [:a catalog-id]
    [:span.sep "/"]
    [:a schema]
    [:span.sep "/"]
    [:span.cur table]]])

(defn- sidebar []
  [:div.sidebar
   [:div.sidebar-logo
    [:div.logo-mark]
    [:span.logo-text "LakeView"]
    [:span.logo-version "v1"]]
   [:div.nav-section
    [:div.nav-label "tools"]
    [:div.nav-item.active "Health (slice 1)"]]
   [:div.sidebar-bottom
    [:div.sync-status [:div.sync-dot] "dev token"]]])

(defn root []
  (let [active    @(rf/subscribe [:app/active-tab])
        table-ref @(rf/subscribe [:app/table-ref])]
    [:div.app
     [sidebar]
     [:div.main
      [topbar table-ref]
      [:div.content
       [:div.page-header
        [:div
         [:div.page-title (:table table-ref)]
         [:div.page-subtitle
          (str (:catalog-id table-ref) " . " (:schema table-ref) "." (:table table-ref))]]]
       [tab-strip]
       [tab-panel active]]]]))

;; ----- mount -------------------------------------------------------------

(defonce ^:private root-instance (atom nil))

(defn ^:export init []
  (let [table-ref   (table-ref-from-query)
        interval-ms (or (poll/parse-refresh-param (query "refresh"))
                        poll/default-interval-ms)]
    (rf/dispatch-sync [:app/init table-ref])
    (rf/dispatch [:health/fetch table-ref])
    (poll/start-polling! {:table-ref table-ref :interval-ms interval-ms})
    (when-let [el (.getElementById js/document "app")]
      (when-not @root-instance
        (reset! root-instance (rdom/create-root el)))
      (rdom/render @root-instance [root]))))
