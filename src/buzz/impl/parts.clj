(ns buzz.impl.parts
  "Shared state for compiled browser code: client functions, islands and the
  wire format of a rendered tree."
  (:require [clojure.string :as str]))

;; Incremented when a buzz/defn or a client function is evaluated.
(defonce revision (atom 0))

(def ^:dynamic *request*
  "The Ring request of the current render or action."
  nil)

(defn fn-part?
  "Returns true if `x` is a client function."
  [x]
  (boolean (and (fn? x) (::fn-part (meta x)))))

(defn fn-part-meta
  "Returns `m` marked as client function metadata."
  [m]
  (assoc m ::fn-part true))

(defn js-name
  "Returns a JavaScript binding for a qualified part name. The namespace
  prevents collisions and bare reserved-word bindings."
  [sym]
  (str/replace (munge (str sym)) "." "_DOT_"))

(defn parts-closure
  "Returns metadata for every part reachable from `syms`."
  [syms]
  (loop [todo (seq syms) seen {}]
    (if-let [[s & more] todo]
      (if (contains? seen s)
        (recur more seen)
        (let [m (some-> (try (resolve s) (catch Exception _ nil)) deref meta)]
          (if (::fn-part m)
            (recur (concat more (:buzz/parts m)) (assoc seen s m))
            (recur more seen))))
      seen)))

(defn handlers-for
  "Returns the merged handlers for every part reachable from `syms`."
  [syms]
  (into {} (mapcat (comp :buzz/handlers val)) (parts-closure syms)))

;; Function name -> island id -> {:js :init :locals :parts}.
(defonce ^:private islands (atom {}))

(defn register-islands!
  "Replaces the islands of the function named `fn-id` with `m`."
  [fn-id m]
  (swap! islands assoc fn-id m))

(defn all-islands
  "Returns every registered island by id."
  []
  (into {} (mapcat val) @islands))

(def ^:dynamic *seen*
  "An atom holding the ids of the islands a page has made, or nil."
  nil)

(defn hiccup
  "Returns `x` marked as Hiccup, so that the wire format keeps its seqs apart
  from its vectors."
  [x]
  (if (or (vector? x) (seq? x))
    (vary-meta x assoc ::hiccup true)
    x))

(defn island
  "Returns the Hiccup of one island. The vector renders the first paint. Its
  metadata holds what a connection needs: the slot values and the handlers."
  [id key names vals init-ssr ssr handlers]
  (when *seen* (swap! *seen* conj id))
  (with-meta [(fn [] (apply ssr nil (concat vals (map atom (apply init-ssr vals)))))]
    {::island {:id id :key key :names names :vals vals :handlers handlers
               :ssr ssr :init-ssr init-ssr}}))

(defn- island-of [x]
  (when (vector? x) (::island (meta x))))

(defn- unsendable [what]
  (ex-info (str what " cannot be sent to the browser") {::unsendable true}))

(declare ^:private wire*)

(defn- wire-island
  [ctx {:keys [id key names vals handlers]}]
  (let [k    (if (some? key)
               (str "k" key)
               (str "#" (dec (get (vswap! (:ordinals ctx) update id (fnil inc 0)) id))))
        inst (str id "|" k)]
    (vswap! (:islands ctx) conj id)
    (when (seq handlers)
      (vswap! (:handlers ctx) assoc inst handlers))
    ["buzz/island" id k
     (mapv (fn [v nm]
             (try (wire* ctx v false)
                  (catch clojure.lang.ExceptionInfo e
                    (if (::unsendable (ex-data e))
                      (throw (ex-info (str (pr-str nm) " in " id ": " (ex-message e))
                                      {:island id :slot nm}))
                      (throw e)))))
           vals names)]))

(defn- wire*
  [ctx x hiccup?]
  (let [hiccup? (or hiccup? (::hiccup (meta x)))]
    (cond
      (island-of x) (wire-island ctx (island-of x))
      (map? x)      (reduce-kv (fn [m k v] (assoc m k (wire* ctx v false))) {} x)
      (vector? x)   (cond
                      (not hiccup?)   (mapv #(wire* ctx % false) x)
                      (fn? (first x)) (wire* ctx (apply (first x) (rest x)) true)
                      :else           (mapv #(wire* ctx % true) x))
      (or (sequential? x) (set? x))
      (if hiccup?
        (into ["buzz/seq"] (map #(wire* ctx % true)) x)
        (mapv #(wire* ctx % false) x))
      (fn? x) (throw (unsendable "A function"))
      (instance? clojure.lang.IDeref x) (throw (unsendable (str "A value of type " (.getSimpleName (class x)))))
      :else x)))

(defn wire
  "Returns what one render of a mount sends and keeps:

    :tree      the Hiccup as JSON-ready data, with a marker for each island
    :handlers  instance -> handler id -> handler, for this connection
    :islands   the ids of the islands in the tree"
  [hiccup]
  (let [ctx {:ordinals (volatile! {}) :handlers (volatile! {}) :islands (volatile! #{})}
        tree (wire* ctx hiccup true)]
    {:tree tree :handlers @(:handlers ctx) :islands @(:islands ctx)}))
