(ns nex.types.json
  (:require [clojure.data.json :as json]
            [nex.types.runtime :as rt]))

(deftype ^:private ObjectKey [name ^long position])
;; One object key as read from the document. A deftype keeps identity
;; equality, so two keys of the same name in one object stay two entries in
;; the map data.json builds instead of the later one silently replacing the
;; earlier. `position` is the key's place in the whole document: data.json
;; builds a hash map for an object of more than 8 keys, and sorting by
;; position restores the order the keys were written in.

(defn- place-name [path]
  (if (= path "") "the top level" path))

(defn- key-path [path k]
  (if (= path "") k (str path "." k)))

(defn- convert
  [value path strict?]
  (cond
    (nil? value) nil
    (string? value) (rt/->nex-string value)
    (boolean? value) value
    (integer? value)
    (let [n (long value)]
      (if (<= Integer/MIN_VALUE n Integer/MAX_VALUE)
        (int n)
        n))
    (number? value) (double value)
    (sequential? value)
    (rt/nex-array-from
     (into [] (map-indexed (fn [i v] (convert v (str path "[" i "]") strict?))) value))
    (map? value)
    (let [m (rt/nex-map)]
      (doseq [[k v] (sort-by (fn [[k _]] (if (instance? ObjectKey k) (.-position ^ObjectKey k) 0))
                             value)]
        (let [k (if (instance? ObjectKey k) (.-name ^ObjectKey k) (str k))
              nk (rt/->nex-string k)]
          (when (and strict? (rt/nex-map-contains-key m nk))
            (throw (ex-info (str "Json: " (place-name path) " has key \"" k "\" twice")
                            {:path path :key k})))
          (rt/nex-map-put m nk (convert v (key-path path k) strict?))))
      m)
    :else value))

(defn json-value->nex
  "A value read by clojure.data.json, as Nex values. Keys of a map
  whose keys are ObjectKeys (from `read-json`) are put in document order."
  [value]
  (convert value "" false))

(defn- read-json
  [text strict?]
  (let [counter (volatile! -1)
        parsed (json/read-str (str text)
                              :key-fn (fn [k] (ObjectKey. k (vswap! counter inc))))]
    (convert parsed "" strict?)))

(defn nex-value->json
  [value]
  (cond
    (nil? value) nil
    (or (string? value) (boolean? value) (number? value)) value
    (rt/nex-wide-string? value) (rt/host-string value)
    (rt/nex-char? value) (str value)
    (rt/nex-array? value) (mapv nex-value->json value)
    (rt/nex-map? value)
    ;; A LinkedHashMap, not a Clojure map, which past 8 entries would write
    ;; the keys out in hash order instead of the map's own.
    (let [out (java.util.LinkedHashMap.)]
      (doseq [[k v] (rt/nex-map-entries value)]
        (.put out (str k) (nex-value->json v)))
      out)
    (rt/nex-set? value) (mapv nex-value->json (rt/nex-set-seq value))
    :else (throw (ex-info (str "Value is not JSON-serializable: " (pr-str (type value)))
                          {:value value}))))

(defn nex-json-parse
  "Parse JSON text into Nex values. An object that has the same key twice
  is an error, naming where it is: `Json: points[2] has key \"x\" twice`."
  [text]
  (read-json text true))

(defn nex-json-parse-lenient
  "Parse JSON text into Nex values. Of an object's keys written twice, the
  last value is kept, at the place of the first."
  [text]
  (read-json text false))

(defn nex-json-stringify
  [value]
  (json/write-str (nex-value->json value)))
