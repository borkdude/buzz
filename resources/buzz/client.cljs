;; The runtime. Squint compiles this on the server and serves the result as an
;; ES module. The components arrive the same way, as a module the browser
;; imports, so the page never evaluates anything it was handed at runtime.

(ns client
  (:require ["/_buzz/reagami.mjs" :as reagami]
            ["/components.mjs" :as components]
            ["/rpc.mjs" :as rpc]))

(def mounts (js/Map.))                               ; el -> {:tree ... :node ...}
(def states (js/Map.))                               ; instance -> {:atoms ... :el ...}
(def registry #js {:v (.-registry components)})      ; replaced on reload
(def drawing #js {:el nil :seen nil})                ; the mount being drawn

(defn- component [id] (aget (.-v registry) id))

(declare draw!)

;; The module holds the islands the page had made when it was served. One the
;; server made later is fetched here, once, and the page drawn again.
(def fetched (js/Set.))

(defn- fetch-island! [id]
  (if (.has fetched id)
    (js/console.error (str "buzz: no island " id))
    (do (.add fetched id)
        (-> (js/import (str "/components.mjs?island=" (js/encodeURIComponent id)))
            (.then (fn [m]
                     (set! (.-v registry) (.-registry m))
                     (doseq [el (js/Array.from (.keys mounts))]
                       (draw! el))))))))

;; `(local-state init)` becomes an atom here. Watching it is what makes setting
;; one redraw without asking the server anything.
;;
;; A reconnect or a live reload draws again. Browser state belongs to the
;; browser, so it is kept when the island still has the same number of
;; local-state forms, and started over when the shape changed under it.
(defn- state-for [id inst vals]
  (let [c    (component id)
        prev (.get states inst)]
    (if (and prev (= (count (.-atoms prev)) (.-nlocals c)))
      prev
      (let [el    (.-el drawing)
            atoms (mapv atom (.apply (.-init c) nil vals))
            state #js {:atoms atoms :el el}]
        (doseq [a atoms]
          (add-watch a ::draw (fn [_ _ _ _] (draw! el))))
        (.set states inst state)
        state))))

;; What an island marker becomes: a function Reagami calls while it renders.
;; The instance comes first, then the server slots, then the browser's own.
(defn- island [id inst vals]
  (if (component id)
    (let [state (state-for id inst vals)]
      (.add (.-seen drawing) inst)
      (.apply (.-f (component id)) nil (.concat #js [inst] vals (.-atoms state))))
    (do (fetch-island! id) nil)))

;; The server sends Hiccup as JSON, where a seq and a vector are both arrays.
;; It marks its seqs and its islands, and this puts them back.
(defn- revive [x]
  (cond
    (js/Array.isArray x)
    (let [head (aget x 0)]
      (cond
        (= "buzz/island" head)
        #js [island (aget x 1) (str (aget x 1) "|" (aget x 2)) (.map (aget x 3) revive)]
        (= "buzz/seq" head) (map identity (.map (.slice x 1) revive))
        :else (.map x revive)))

    (and (some? x) (= "object" (js/typeof x)))
    (do (doseq [k (js/Object.keys x)]
          (aset x k (revive (aget x k))))
        x)

    :else x))

;; State of an island that left the tree goes with it.
(defn- sweep! [el seen]
  (doseq [[inst state] (js/Array.from states)]
    (when (and (= el (.-el state)) (not (.has seen inst)))
      (.delete states inst))))

(defn- draw! [el]
  (when-let [mount (.get mounts el)]
    (let [seen (js/Set.)]
      (set! (.-el drawing) el)
      (set! (.-seen drawing) seen)
      (try
        (reagami/render (.-node mount) (.-tree mount))
        (sweep! el seen)
        (catch :default e
          (js/console.error (str "buzz: render of " el " threw") e))))))

(defn- mount! [el tree]
  (.set mounts el #js {:tree (revive tree) :node (js/document.getElementById el)})
  (draw! el))

;; A patch can arrive for a mount whose mount frame is still on its way:
;; renders and stream opening run on different server threads. The mount that
;; follows carries the full current state, so an early patch can be dropped.
(defn- patch! [el tree]
  (when-let [mount (.get mounts el)]
    (set! (.-tree mount) (revive tree))
    (draw! el)))

;; Live reload. The query string is what makes the browser fetch the module
;; again instead of handing back the one it already has.
(defn- reload! [rev el tree]
  (-> (js/import (str "/components.mjs?v=" rev))
      (.then (fn [m]
               (set! (.-v registry) (.-registry m))
               (patch! el tree)))))

(defn- handle [[op a b c]]
  (case op
    "session" (rpc/set-session! a)
    "mount"   (mount! a b)
    "patch"   (patch! a b)
    "reload"  (reload! a b c)
    nil))

;; No reconnect loop: EventSource does that itself.
(def stream
  (doto (js/EventSource. (str "/events" js/location.search))
    (.addEventListener "message" (fn [e] (handle (js/JSON.parse (.-data e)))))))

;; A page in the back/forward cache holds its connection open.
(.addEventListener js/window "pagehide" (fn [_] (.close stream)))

;; A closed EventSource does not reopen.
(.addEventListener js/window "pageshow"
                   (fn [e] (when (.-persisted e) (.reload js/location))))
