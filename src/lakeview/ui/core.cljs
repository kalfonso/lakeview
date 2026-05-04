(ns lakeview.ui.core
  "Root re-frame app for the LakeView UI.

   Slice 1 ships only the Health tab live; Storage/Timeline/Schema/
   Streaming render placeholder panels so the layout is testable
   end-to-end without expanding scope (per issue #40 'Out of scope').
   Slice 2 adds the live Timeline tab (issue #55) reusing the same
   re-frame skeleton; switching tabs lazy-fetches the data and caches
   it under a per-tab namespace so re-selecting a previously-loaded
   tab is instant.

   Catalog and table are read from `?catalog=&schema=&table=` query
   params so the dev fixture can be opened with a deep link."
  (:require [clojure.string :as str]
            [reagent.dom.client :as rdom]
            [re-frame.core :as rf]
            [lakeview.ui.views.health :as health]
            [lakeview.ui.views.timeline :as timeline]))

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

(defn- fetch-event-for
  "Tab switch dispatches a `:<tab>/fetch` event when one exists. Reuse
   prevents the explicit-cond ladder from sprawling as more slices land."
  [tab table-ref]
  (case tab
    :health   [:health/fetch table-ref]
    :timeline [:timeline/fetch table-ref]
    nil))

(rf/reg-event-fx
 :app/select-tab
 (fn [{:keys [db]} [_ tab]]
   (let [table-ref (:table-ref db)
         tab-key   (case tab :health :health/state :timeline :timeline/state nil)
         loaded?   (and tab-key (some? (get-in db [tab-key :response])))]
     (cond-> {:db (assoc db :active-tab tab)}
       (and (not loaded?) (fetch-event-for tab table-ref))
       (assoc :fx [[:dispatch (fetch-event-for tab table-ref)]])))))

(rf/reg-sub :app/active-tab (fn [db _] (:active-tab db)))
(rf/reg-sub :app/table-ref  (fn [db _] (:table-ref db)))

;; ----- layout ------------------------------------------------------------

(def ^:private tabs
  "[id label live?] tuples. Order matches the mockup's table-detail tabs.
   `live?` flips to true once a slice ships its real panel; the sidebar
   label and the tab-panel dispatch derive from this so adding a slice
   is a one-liner."
  [[:health    "Health"    true]
   [:storage   "Storage"   false]
   [:timeline  "Timeline"  true]
   [:schema    "Schema"    false]
   [:streaming "Streaming" false]])

(def ^:private live-tab-labels
  (->> tabs (filter (fn [[_ _ live?]] live?)) (map second)))

(defn- placeholder [label]
  [:div.placeholder
   (str label " - placeholder. Lands in a later slice.")])

(defn- tab-panel [active]
  (case active
    :health   [health/live-panel]
    :timeline [timeline/live-panel]
    [placeholder (some (fn [[k l]] (when (= k active) l)) tabs)]))

(defn- tab-strip []
  (let [active @(rf/subscribe [:app/active-tab])]
    [:div.tabs
     (for [[id label _] tabs]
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
    [:div.nav-item.active (str/join " + " live-tab-labels)]]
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
  (let [table-ref (table-ref-from-query)]
    (rf/dispatch-sync [:app/init table-ref])
    (rf/dispatch [:health/fetch table-ref])
    (when-let [el (.getElementById js/document "app")]
      (when-not @root-instance
        (reset! root-instance (rdom/create-root el)))
      (rdom/render @root-instance [root]))))
