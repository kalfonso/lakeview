(ns lakeview.ui.dom
  "Tiny DOM helpers used by the LakeView UI namespaces.

   The UI keeps the imperative DOM-manipulation style the inline JS
   used (innerHTML / textContent / classList). These helpers wrap the
   browser APIs so callers stay terse and the call sites read more
   like Clojure than JS interop.")

(defn $
  "document.getElementById. Returns nil when the id is not present."
  [id]
  (when (exists? js/document)
    (.getElementById js/document id)))

(defn query-all
  "document.querySelectorAll returning a seq of elements."
  [selector]
  (when (exists? js/document)
    (let [nodes (.querySelectorAll js/document selector)]
      (array-seq nodes))))

(defn on
  "addEventListener; no-op when `el` is nil. Returns el for chaining."
  [el event-name handler]
  (when el (.addEventListener el event-name handler))
  el)

(defn set-text!
  "Set textContent on `el` to `s`. No-op when `el` is nil."
  [el s]
  (when el (set! (.-textContent el) (str s))))

(defn set-html!
  "Set innerHTML on `el` to `s`. No-op when `el` is nil."
  [el s]
  (when el (set! (.-innerHTML el) (str s))))

(defn set-style!
  "Set a single CSS property on `el.style`."
  [el prop value]
  (when el (.setProperty (.-style el) prop value)))

(defn set-display!
  "Set the inline `display` property on `el`. Pass \"\" to revert to
   the stylesheet-controlled value."
  [el value]
  (when el (set! (.. el -style -display) (or value ""))))

(defn set-class!
  "Replace `className` on `el`."
  [el cls]
  (when el (set! (.-className el) (str cls))))

(defn add-class!
  [el cls]
  (when el (.add (.-classList el) cls)))

(defn remove-class!
  [el cls]
  (when el (.remove (.-classList el) cls)))

(defn toggle-class!
  [el cls on?]
  (when el (.toggle (.-classList el) cls (boolean on?))))

(defn escape-html
  "HTML-escape any value before splicing it into an innerHTML string.
   Without this the Schema tab renders only `struct` for
   `struct<topic string, ...>` -- the browser parses the `<` as the
   start of an HTML tag."
  [s]
  (let [s (if (nil? s) "" (str s))]
    (-> s
        (.replace (js/RegExp. "&" "g") "&amp;")
        (.replace (js/RegExp. "<" "g") "&lt;")
        (.replace (js/RegExp. ">" "g") "&gt;")
        (.replace (js/RegExp. "\"" "g") "&quot;")
        (.replace (js/RegExp. "'" "g") "&#39;"))))
