(ns lakeview.json
  "Project-wide jsonista object mapper.

   `docs/API.md` §1.2 fixes the JSON wire shape: kebab-case keys, integer
   bytes, no automatic key conversion. The mapper here just tells
   jsonista to keep keyword names verbatim (no `keyword->camelCase`)
   and decode JSON object keys back into keywords on read."
  (:refer-clojure :exclude [read])
  (:require [jsonista.core :as json]))

(def mapper
  (json/object-mapper
   {:encode-key-fn name
    :decode-key-fn keyword}))

(defn write [v] (json/write-value-as-string v mapper))
(defn read  [s] (json/read-value s mapper))
