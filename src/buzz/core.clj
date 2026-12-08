(ns buzz.core
  "Splits component definitions into server and browser code.

  A `buzz/defn` body runs on the server and returns Hiccup. A `(client ...)`
  form in it is an island: browser code that Squint compiles to JavaScript.
  Inside an island:

    a server local   is evaluated here on every render and its value is passed
                     to the browser

    (server ...)     the same, for an expression

    (server! ...)    becomes a handler here that closes over the server locals.
                     The browser gets an `rpc!` call in its place, carrying the
                     browser values the expression needs

  Later renders send only values."
  (:refer-clojure :exclude [defn])
  (:require [buzz.impl.hub :as hub]
            [buzz.impl.page :as page]
            [buzz.impl.parts :as parts]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [squint.compiler :as squint]))

(defmacro server
  "A value from the server. Evaluated here on every render and pushed to the
  browser as a slot. Value position only, so an event handler uses `server!`."
  [& _]
  (throw (ex-info "(server ...) used outside (client ...)" {})))

(defmacro server!
  "Something for the server to do, from an event handler. The browser gets a
  promise: empty when it worked, rejected when it did not. Wrap the last form in
  `reply` to send a value back.

    (server! (delete! (client id)))
    (server! (swap! db dissoc (client id)) (reply :ok))
    (server! (reply (taken? (client name))))"
  [& _]
  (throw (ex-info "(server! ...) used outside (client ...)" {})))

(defmacro reply
  "Marks what a `server!` answers with. Last form only. A reply is a snapshot,
  not a subscription: use a `server` slot for anything that should stay live.

  A second argument adds to the http response the answer arrives in, which is
  how a handler sets a cookie:

    (reply :ok {:headers {\"Set-Cookie\" \"session=abc; HttpOnly; Path=/\"}})"
  [& _]
  (throw (ex-info "(reply ...) used outside (server! ...)" {})))

(defmacro local-state
  "State the browser owns: an atom holding `init`. Made once when the island
  mounts, not on every render, and watched, so changing it redraws without
  asking the server anything.

    (let [playing (local-state nil)]
      [:button {:on-click (fn [_] (reset! playing id))} \"play\"])"
  [& _]
  (throw (ex-info "(local-state ...) used outside (client ...)" {})))

(clojure.core/defn request
  "Returns the current Ring request, or nil if there is none. During a render,
  this is the request that opened the stream. In `(server! ...)`, this is the
  RPC request.

    (notes-for (whoami (request)))
    (server! (delete! (whoami (request)) id))"
  []
  parts/*request*)

(def ^:private host-keys #{:clj :cljs :default})

(defn- host-branches
  [args]
  (when (odd? (count args))
    (throw (ex-info "(host ...) takes :clj, :cljs and :default branches in pairs"
                    {:args (vec args)})))
  (let [m (apply hash-map args)]
    (when-let [k (some #(when-not (host-keys %) %) (keys m))]
      (throw (ex-info (str "(host ...) takes :clj, :cljs and :default, not " (pr-str k))
                      {:args (vec args)})))
    m))

(defn- host-branch
  [m k]
  (get m k (get m :default)))

(defmacro host
  "Picks the branch for the side the code runs on, like `#?` does for the
  reader. In `(client ...)` the browser runs `:cljs` and the first paint runs
  `:clj`. A missing branch is `:default`, or nil. Outside `(client ...)` the
  code is JVM code and `:clj` is the result.

    (client
      (defn parse [s]
        (host :clj (Double/parseDouble s) :cljs (js/parseFloat s))))"
  [& args]
  (host-branch (host-branches args) :clj))

(declare client)

(def ^:private marks
  {#'server :server, #'server! :server!, #'reply :reply,
   #'client :client, #'local-state :local-state, #'request :request,
   #'host :host})

(defn- mark
  [head]
  (when (symbol? head)
    (marks (try (resolve head) (catch Exception _ nil)))))

(def ^:private ^:dynamic *self*
  nil)

(declare ^:private split-part-body)
(declare ^:private handlers-form)

(defn- part-var
  "The var a head symbol names, if it names one and is not shadowed."
  [head scope]
  (when (and (symbol? head) (not (scope head)))
    (when-let [v (try (resolve head) (catch Exception _ nil))]
      (when (and (var? v) (bound? v)) v))))

(def ^:private host-sym 'buzz.core/host*)

(defn- host-form? [x]
  (and (seq? x) (= host-sym (first x))))

(defn- browser-forms
  "Keeps the `:cljs` side of every host form."
  [form]
  (walk/postwalk (fn [x] (if (host-form? x) (nth x 2) x)) form))

(def ^:private lambda-heads '#{fn fn*})
(def ^:private let-heads '#{let let* loop loop* when-let if-let when-some if-some
                            dotimes when-first})
(def ^:private seq-heads '#{for doseq})

(defn- syms
  "Every simple symbol in `form`, in depth-first order."
  [form]
  (filter simple-symbol? (tree-seq coll? seq form)))

(defn- binder-syms
  "The names a binding form introduces. Over-approximates destructuring, which
  is safe here: an extra name can only widen what a handler carries."
  [form]
  (disj (set (syms form)) '&))

(declare ^:private conv)

(defn- refuse-host
  "Throws when server code contains a `(host ...)` form."
  [expr where]
  (when (some #(and (seq? %) (= :host (mark (first %)))) (tree-seq coll? seq expr))
    (throw (ex-info (str "(host ...) picks a browser side, so it has no place in " where)
                    {:expr expr}))))

(defn- slot!
  "`(server ...)` in value position. Hoists the expression to a parameter of the
  client function. Nothing crosses from the browser here: a slot is evaluated
  before the browser renders, so there is nothing of its to read yet."
  [expr _scope acc]
  (when (some #(and (seq? %) (= :client (mark (first %)))) (tree-seq coll? seq expr))
    (throw (ex-info "(client ...) only works inside a handler, not in value position"
                    {:expr expr})))
  (refuse-host expr "(server ...)")
  (let [sym (gensym "slot__")]
    (swap! acc update :slots conj {:sym sym :expr expr})
    sym))

(defn- capture!
  "A server local used in an island. Its value is a slot. Each local takes one
  slot, however often the island names it."
  [local acc]
  (or (get-in @acc [:captures local])
      (let [sym (gensym "slot__")]
        (swap! acc update :slots conj {:sym sym :expr local})
        (swap! acc assoc-in [:captures local] sym)
        sym)))

(defn- lift-client
  "Replaces every `(client expr)` with a fresh name. Returns the expression the
  server runs and the [name expr] pairs the browser has to supply."
  [expr]
  (let [found (atom [])
        server-expr (walk/postwalk
                     (fn [x]
                       (if (and (seq? x) (= :client (mark (first x))))
                         (do (when-not (= 2 (count x))
                               (throw (ex-info "(client ...) takes one expression" {:form x})))
                             (let [sym (gensym "arg__")]
                               (swap! found conj [sym (second x)])
                               sym))
                         x))
                     expr)]
    [server-expr @found]))

(defn- browser-deref?
  [x scope]
  (and (seq? x) (= 2 (count x))
       (contains? '#{deref clojure.core/deref} (first x))
       (simple-symbol? (second x))
       (contains? scope (second x))))

(defn- lift-scope
  "Finds the browser locals a server expression names. A local crosses by
  value, and `@local` crosses as the value it holds. Returns the expression the
  server runs and the [name expr] pairs the browser has to supply."
  [expr scope]
  (let [found (atom [])
        expr  (walk/postwalk
               (fn [x]
                 (if (browser-deref? x scope)
                   (let [sym (gensym "arg__")]
                     (swap! found conj [sym x])
                     sym)
                   x))
               expr)
        bare  (distinct (filter scope (syms expr)))]
    [expr (into @found (map (fn [s] [s s])) bare)]))

(defn- reply-form? [x]
  (and (seq? x) (= :reply (mark (first x)))))

(defn- handler!
  "`(server! ...)` in an event handler. Registers what the server does and
  returns the call the browser makes in its place, carrying the `(client ...)`
  expressions as arguments. A trailing `(reply x)` says the response carries x,
  and `(reply x resp)` adds `resp` to the http response it arrives in."
  [forms scope comp-id acc]
  (let [tail    (last forms)
        answer? (reply-form? tail)
        _       (when (and answer? (not (#{2 3} (count tail))))
                  (throw (ex-info "(reply ...) takes a value and an optional response"
                                  {:form tail})))
        ;; Which shape of reply this is, is known here. A handler that asks for
        ;; nothing from the response is left exactly as it was.
        resp?   (and answer? (= 3 (count tail)))
        body    (cond
                  resp?   (concat (butlast forms) [(vec (rest tail))])
                  answer? (concat (butlast forms) [(second tail)])
                  :else   forms)
        expr    (if (= 1 (count body)) (first body) (cons 'do body))]
    (when (some reply-form? (tree-seq coll? seq expr))
      (throw (ex-info "(reply ...) must be the last form of a (server! ...)"
                      {:forms (vec forms)})))
    (let [[server-expr pairs] (lift-client expr)
          [server-expr more]  (lift-scope server-expr scope)
          pairs (into pairs more)
          _ (refuse-host server-expr "(server! ...)")
          id (str comp-id "/" (count (:handlers @acc)))]
      (swap! acc update :handlers conj
             [id {:params (mapv first pairs) :expr server-expr
                  :reply (if resp? :response answer?)}])
      (list 'rpc! (:inst-sym @acc) id
            (mapv #(conv (second %) scope true comp-id acc) pairs)))))

(defn- conv-bindings
  "Walks a binding vector left to right, so each init sees the names bound
  before it. Returns [scope converted-vector]."
  [bvec scope lambda? comp-id acc]
  (reduce (fn [[sc out] [b init]]
            (cond
              (= :let b)   (let [[sc' inner] (conv-bindings init sc lambda? comp-id acc)]
                             [sc' (conj out b inner)])
              (keyword? b) [sc (conj out b (conv init sc lambda? comp-id acc))]
              :else        [(into sc (binder-syms b))
                            (conj out b (conv init sc lambda? comp-id acc))]))
          [scope []]
          (partition 2 bvec)))

(defn- conv-arity [params body scope comp-id acc]
  (let [sc (into scope (binder-syms params))]
    (cons params (mapv #(conv % sc true comp-id acc) body))))

(defn- conv-fn [form scope comp-id acc]
  (let [[head & more] form
        fname (when (simple-symbol? (first more)) (first more))
        more  (if fname (rest more) more)
        scope (cond-> scope fname (conj fname))
        tail  (if (vector? (first more))
                (conv-arity (first more) (rest more) scope comp-id acc)
                (mapv #(conv-arity (first %) (rest %) scope comp-id acc) more))]
    (apply list (concat [head] (when fname [fname]) tail))))

(defn- conv-let [form scope lambda? comp-id acc]
  (let [[head bvec & body] form
        [scope' bvec'] (conv-bindings bvec scope lambda? comp-id acc)]
    (apply list head bvec' (mapv #(conv % scope' lambda? comp-id acc) body))))

(def js-name
  "Returns a qualified part name as a JavaScript module binding."
  parts/js-name)

(defn- js-part-sym
  "Returns the symbol used for part calls and module declarations."
  [qualified]
  (symbol (js-name qualified)))

(defn- fn-part-call
  [{:keys [qualified arity simple]} args scope lambda? comp-id acc]
  (when-not (= arity (count args))
    (throw (ex-info (str simple " expects " arity
                         (if (= 1 arity) " argument" " arguments")
                         ", received " (count args))
                    {:part qualified :args (vec args)})))
  (swap! acc update :parts conj qualified)
  (swap! acc update :part-syms assoc (js-part-sym qualified) qualified)
  (apply list (js-part-sym qualified)
         (mapv #(conv % scope lambda? comp-id acc) args)))

(defn- conv
  "Rewrites `form` into the form the browser evaluates, recording slots and
  handlers in `acc` along the way."
  [form scope lambda? comp-id acc]
  (cond
    (and (seq? form) (seq form))
    (let [head (first form)
          args (rest form)
          mk   (when-not (and (simple-symbol? head) (scope head))
                 (mark head))]
      (cond
        ;; Each marker has one legal place. Somewhere else is an error, never a
        ;; different meaning.
        (= :server mk)
        (if lambda?
          (throw (ex-info "(server ...) is a value. An event handler wants (server! ...)"
                          {:form form}))
          (slot! (if (= 1 (count args)) (first args) (cons 'do args)) scope acc))

        (= :server! mk)
        (if lambda?
          (handler! args scope comp-id acc)
          (throw (ex-info "(server! ...) is an effect, so it needs an event handler to be in"
                          {:form form})))

        (= :reply mk)
        (throw (ex-info "(reply ...) only goes at the end of a (server! ...)" {:form form}))
        ;; `(client init)` in value position is a slot the browser owns: an atom
        ;; the runtime makes from `init` and redraws on. Inside a handler the
        ;; code is already the browser's, so it would say nothing.
        ;; `(local-state init)` is state the browser owns: an atom made once at
        ;; mount, not per render, and watched.
        (= :local-state mk)
        (if lambda?
          (throw (ex-info "(local-state ...) declares state, so it belongs in the body rather than a handler"
                          {:form form}))
          (let [sym (gensym "local__")]
            (swap! acc update :locals conj
                   {:sym sym :init (conv (first args) scope false comp-id acc)})
            sym))

        ;; Anything reaching here is a `client` outside a `server!`, since the
        ;; ones inside are lifted out before the walk.
        (= :client mk)
        (throw (ex-info "(client ...) crosses a value into a (server! ...). Browser state is (local-state ...)"
                        {:form form}))

        (= :request mk)
        (throw (ex-info "(request) is server code, so it goes in (server ...) or (server! ...)"
                        {:form form}))

        ;; Both sides stay in the form until the split: `browser-forms` keeps
        ;; the `:cljs` branch for Squint and `ssr-form` keeps `:clj`.
        (= :host mk)
        (let [m (host-branches args)]
          (list host-sym
                (host-branch m :clj)
                (conv (host-branch m :cljs) scope lambda? comp-id acc)))
        (= 'quote head)  form
        (lambda-heads head) (conv-fn form scope comp-id acc)
        (let-heads head)    (conv-let form scope lambda? comp-id acc)
        (seq-heads head)    (conv-let form scope lambda? comp-id acc)
        :else
        (let [v     (when-not (contains? (:env @acc) head) (part-var head scope))
              value (when v @v)]
          (cond
            ;; Resolve self-recursion before the part var exists.
            (and *self* (= head (:name *self*)) (not (scope head)))
            (fn-part-call {:qualified (:qualified *self*) :arity (:arity *self*)
                           :simple (:name *self*)}
                          args scope lambda? comp-id acc)

            (parts/fn-part? value)
            (let [m (meta value)]
              (fn-part-call {:qualified (:buzz/name m) :arity (:buzz/arity m)
                             :simple (symbol (name (:buzz/name m)))}
                            args scope lambda? comp-id acc))

            :else
            (apply list (mapv #(conv % scope lambda? comp-id acc) form))))))

    (vector? form) (mapv #(conv % scope lambda? comp-id acc) form)
    (map? form)    (into {} (mapv (fn [[k v]] [(conv k scope lambda? comp-id acc)
                                               (conv v scope lambda? comp-id acc)])
                                  form))
    (set? form)    (into #{} (mapv #(conv % scope lambda? comp-id acc) form))

    (and (simple-symbol? form) (not (scope form)) (contains? (:env @acc) form))
    (capture! form acc)

    :else form))

(defn- js-symbol
  "The first `js/` symbol in `form` outside a quote, if any. A `host` form
  left for the JVM to expand counts only its `:clj` branch."
  [form]
  (cond
    (and (seq? form) (= 'quote (first form))) nil
    (and (seq? form) (= :host (mark (first form))))
    (js-symbol (host-branch (host-branches (rest form)) :clj))
    (coll? form) (some js-symbol form)
    (and (symbol? form) (= "js" (namespace form))) form
    :else nil))

(defn- refuse-js
  "Throws when code the JVM compiles for the first paint refers to `js/`."
  [forms where]
  (when-let [s (some js-symbol forms)]
    (throw (ex-info (str s " in " where " runs on the first paint too. "
                         "Wrap browser-only code in (host :cljs ...)")
                    {:symbol s :forms (vec forms)}))))

(clojure.core/defn browser-only
  "Throws. The first paint called code that only runs in the browser. Public
  because `client` expands into a call to it."
  [what]
  (throw (ex-info (str what " runs in the browser only. Wrap it in (host :cljs ...)")
                  {:form what})))

(defn- js-sym? [x]
  (and (symbol? x) (= "js" (namespace x))))

(defn- jvm-class? [sym]
  (class? (try (resolve sym) (catch Exception _ nil))))

(defn- browser-only-form?
  "`js/` symbols, `set!` on a `js/` symbol or an interop target, and `new` of
  anything but a JVM class. None of these compile on the JVM."
  [x]
  (or (js-sym? x)
      (and (seq? x) (= 'set! (first x))
           (or (seq? (second x)) (js-sym? (second x))))
      (and (seq? x) (= 'new (first x)) (symbol? (second x))
           (not (jvm-class? (second x))))))

(defn- lambda-form? [x]
  (and (seq? x) (contains? lambda-heads (first x))))

(defn- ssr-walk
  "Inside a `fn`, browser-only forms become stubs that throw when called.
  Outside one they stay, for `refuse-js` to report. A `host` form leaves its
  `:clj` branch as written."
  [form lambda?]
  (cond
    (and lambda? (browser-only-form? form))
    (list `browser-only (if (symbol? form) (str form) (str "(" (first form) " ...)")))

    (map? form)
    (into {} (mapv (fn [[k v]] [(ssr-walk k lambda?) (ssr-walk v lambda?)]) form))

    (vector? form) (mapv #(ssr-walk % lambda?) form)
    (set? form)    (into #{} (mapv #(ssr-walk % lambda?) form))
    (seq? form)    (cond
                     (= 'quote (first form)) form
                     (host-form? form) (second form)
                     ;; Omit handlers passed as arguments from server rendering.
                     (= 'rpc! (first form)) nil
                     (lambda-form? form) (apply list (mapv #(ssr-walk % true) form))
                     (and (= 'catch (first form)) (= :default (second form)))
                     (apply list 'catch 'Throwable (mapv #(ssr-walk % lambda?) (drop 2 form)))
                     :else (apply list (mapv #(ssr-walk % lambda?) form)))
    :else form))

(defn- ssr-form
  "The same form, but renderable here."
  [form]
  (ssr-walk form false))

(def revision
  "Revision counter incremented when a buzz/defn or a client function is
  evaluated."
  parts/revision)

;; Keep each buzz/defn form so callers can be recompiled after an arity change.
(defonce ^:private components (atom {}))

(def ^:dynamic ^:private *recompiling* false)

(clojure.core/defn register!
  "Records a component so that a part change can expand it again. Public because
  `buzz/defn` expands into a call to it, and a macro cannot reach a private var
  from the namespace it expands in."
  [nm spec]
  (swap! components assoc nm spec)
  (when-not *recompiling* (swap! revision inc)))

(clojure.core/defn recompile!
  "Expands every buzz/defn again. Called when a client function's arity changes."
  []
  (binding [*recompiling* true]
    (doseq [[_ {:keys [ns form]}] @components]
      (binding [*ns* (the-ns ns)]
        (eval form))))
  (swap! revision inc))

(defn- to-js
  "Compiles the browser form to a self-contained JavaScript expression. `SQ` and
  `rpc_BANG_` are left free, so the browser supplies both as arguments rather
  than through globals. Squint runs here, at macro expansion, so the result is a
  string constant like any other.

  The form goes to `compile*` as data rather than through `compile-string`.
  Printing it would drop metadata, and squint reads `^:async` from there."
  [form]
  (:body (squint/compile* [form]
                          {:context :expr :core-alias "SQ" :elide-imports true})))

(defn- handlers-form
  [handlers]
  (into {} (map (fn [[id h]]
                  [id {:fn `(fn ~(:params h) ~(:expr h))
                       :reply (:reply h)}]))
        handlers))

(defn- new-acc [env inst-sym]
  (atom {:slots [] :handlers [] :locals [] :parts #{} :part-syms {} :captures {}
         :env env :inst-sym inst-sym}))

(defn- split-part-body
  [qualified argv body]
  (let [acc   (new-acc #{} nil)
        forms (mapv #(conv % (binder-syms argv) false (str qualified) acc) body)
        {:keys [slots handlers locals parts part-syms]} @acc
        nm    (name qualified)]
    (when (seq slots)
      (throw (ex-info (str "(server ...) in " nm " must be passed from an island: "
                           "(" nm " (server ...))")
                      {:part qualified :expr (:expr (first slots))})))
    (when (seq locals)
      (throw (ex-info (str "(local-state ...) in " nm
                           " must be created in an island and passed as an argument")
                      {:part qualified})))
    {:js        (to-js (browser-forms (apply list 'fn argv forms)))
     ;; Restore part vars for server rendering.
     :ssr-forms (doto (mapv ssr-form (walk/postwalk-replace part-syms forms))
                  (refuse-js nm))
     :handlers  handlers
     :parts     parts}))

(clojure.core/defn touch!
  "Increments the revision without recompiling components."
  []
  (swap! revision inc))

(def parts-closure
  "Returns metadata for every part reachable from `syms`."
  parts/parts-closure)

(defn- split-island
  "Returns the pieces an island is made of. The browser function takes the
  instance first, then the slots, then its own state."
  [body id env]
  (let [inst  (gensym "inst__")
        acc   (new-acc env inst)
        forms (mapv #(conv % #{} false id acc) body)
        {:keys [slots handlers locals parts part-syms]} @acc
        slot-syms (mapv :sym slots)
        params    (into slot-syms (mapv :sym locals))
        inits     (mapv :init locals)]
    {:js         (to-js (browser-forms (apply list 'fn (into [inst] params) forms)))
     ;; the initial values take the slots, so a local can start from what the
     ;; server sent rather than only from a literal
     :init-js    (to-js (browser-forms (list 'fn slot-syms inits)))
     :init-syms  slot-syms
     :init-ssr   (doto (mapv ssr-form (walk/postwalk-replace part-syms inits))
                   (refuse-js "(local-state ...)"))
     :locals     (count locals)
     :ssr-forms  (doto (mapv ssr-form (walk/postwalk-replace part-syms forms))
                   (refuse-js id))
     :slot-exprs (mapv :expr slots)
     :handlers   handlers
     :parts      parts
     :params     (into [inst] params)}))

(defn- part-form
  "Returns the definition of one client function: a `(defn name doc? [args]
  body)` form, compiled for the browser and for this side."
  [[_ nm & more :as form]]
  (let [[doc more] (if (string? (first more))
                     [(first more) (rest more)]
                     [nil more])
        [argv & body] more]
    (when-not (vector? argv)
      (throw (ex-info (str "A client function takes one arity: (defn " nm " [args] body)")
                      {:part nm :form form})))
    (when (some #{'&} argv)
      (throw (ex-info (str "The client function " nm " takes a fixed number of arguments, so no &")
                      {:part nm :params argv})))
    (let [qualified (symbol (str *ns*) (str nm))
          nm        (cond-> nm doc (vary-meta assoc :doc doc))
          {:keys [js ssr-forms handlers parts]}
          (binding [*self* {:name nm :qualified qualified :arity (count argv)}]
            (split-part-body qualified argv body))]
      `(do (let [was# (when-let [v# (resolve '~nm)] (when (bound? v#) @v#))]
             (def ~nm (with-meta (fn ~argv ~@ssr-forms)
                        (parts/fn-part-meta
                         {:buzz/name '~qualified
                          :buzz/arity ~(count argv)
                          :buzz/js ~js
                          :buzz/parts '~(vec parts)
                          :buzz/handlers ~(handlers-form handlers)})))
             ;; Recompile callers only when the argument count changes.
             (if (and (parts/fn-part? was#)
                      (not= ~(count argv) (:buzz/arity (meta was#))))
               (recompile!)
               (touch!)))
           (var ~nm)))))

;; Marker local -> {:id :islands :forms}, for the buzz/defn being expanded. The
;; marker is how a `client` form finds the function it is in.
(defonce ^:private expanding (atom {}))

(def ^:private marker-prefix "buzz-fn--")

(defn- marker? [sym]
  (str/starts-with? (name sym) marker-prefix))

(defn- island-form
  [marker env form]
  (let [{:keys [id islands forms]} (get @expanding marker)
        ;; `for` expands its body twice. Both copies are one island.
        seen [(select-keys (meta form) [:line :column]) form]]
    (or (get forms seen)
        (let [code-id (str id "#" (count islands))
              {:keys [js init-js init-syms init-ssr locals ssr-forms slot-exprs handlers
                      parts params]} (split-island (rest form) code-id env)
              expansion `(parts/island ~code-id ~(:key (meta form))
                                       '~(vec slot-exprs) ~(vec slot-exprs)
                                       (fn ~init-syms ~init-ssr)
                                       (fn ~params ~@ssr-forms)
                                       ~(handlers-form handlers))]
          (swap! expanding update marker
                 #(-> %
                      (update :islands conj [code-id {:js js :init init-js :locals locals
                                                      :parts (vec parts)}])
                      (assoc-in [:forms seen] expansion)))
          expansion))))

(defn- defn-form? [x]
  (and (seq? x) (symbol? (first x)) (= "defn" (name (first x)))))

(defmacro client
  "Browser code. Squint compiles it to JavaScript.

  Inside `buzz/defn` it is an island and returns Hiccup. A server local in it
  is sent to the browser as a value. Give islands made in a loop a key:

    (for [t todos]
      ^{:key (:id t)} (client [:li (:title t)]))

  At the top level it takes `defn` forms and defines functions for islands to
  call. The first paint calls the same functions on this side:

    (client
      (defn row [item]
        [:li (:title item)]))

  Inside `(server! ...)` it marks a browser expression whose value crosses:

    (server! (add! (client (.. e -target -value))))"
  [& forms]
  (let [locals (keys &env)]
    (cond
      (some marker? locals)
      (island-form (str (some #(when (marker? %) %) locals))
                   (set (remove marker? locals))
                   &form)

      (and (empty? locals) (seq forms) (every? defn-form? forms))
      `(do ~@(map part-form forms))

      (empty? locals)
      (throw (ex-info "(client ...) at the top level takes defn forms. An island goes in buzz/defn"
                      {:form &form}))

      :else
      (throw (ex-info "(client ...) is an island, so it needs a buzz/defn to be in"
                      {:form &form})))))

(defmacro finish-defn
  "Registers the islands found while `marker`'s function was expanded. Public
  because `buzz/defn` expands into a call to it."
  [marker qualified]
  (let [islands (:islands (get @expanding marker))]
    (swap! expanding dissoc marker)
    `(parts/register-islands! '~qualified '~(into {} islands))))

(defmacro defn
  "Defines a component: a server function that returns Hiccup. Takes one arity
  and an optional docstring. Use `(client ...)` in the body for the parts the
  browser runs.

    (buzz/defn todo-list [conn]
      (let [todos (all-todos conn)]
        (client
          [:ul (for [t todos]
                 [:li {:on-click (fn [_] (server! (toggle! conn (:id t))))}
                  (:title t)])])))"
  [nm & more]
  (let [[doc more] (if (string? (first more))
                     [(first more) (rest more)]
                     [nil more])
        [argv & body] more]
    (when-not (vector? argv)
      (throw (ex-info (str "buzz/defn " nm " takes one arity: (buzz/defn name [args] body)")
                      {:name nm :form &form})))
    (let [qualified (symbol (str *ns*) (str nm))
          marker    (str marker-prefix (js-name qualified))
          nm        (cond-> nm doc (vary-meta assoc :doc doc))]
      (swap! expanding assoc marker {:id qualified :islands []})
      `(do (def ~nm (fn ~argv
                      (let [~(symbol marker) nil]
                        (parts/hiccup (do ~@body)))))
           (finish-defn ~marker ~qualified)
           (register! '~qualified {:ns '~(ns-name *ns*) :form '~&form})
           (var ~nm)))))

(def handler
  "Returns a Ring handler for `spec`. See `buzz.stream` for `:adapter`.

  Rendering is asynchronous. Each connection renders independently, at most
  once per `:render-interval-ms` (default 20). The first change triggers a
  render immediately. Changes within the interval are combined into one
  render with the latest state. Set `:render-interval-ms` to 0 to wait for
  affected connections to render before a write returns."
  page/handler)

(def connection
  "Returns the connection ID in `req`. Returns nil before the stream opens.
  A reconnect gets a new ID."
  page/connection)

(def token
  "Returns the Buzz browser token in `req`. The token persists across tabs and
  reconnects."
  page/token)

(def observe
  "Returns the value at `k` in `source`. Inside `server`, subscribes the
  connection to changes at that key. Outside a render, reads the value
  without subscribing a connection.

    (server (observe todos [:todos (whoami (request))]))"
  hub/observe)

(def atom-source
  "Returns a source for an atom. Observe a path with `(observe source path)`.
  Use `[]` for the whole atom or a scalar key for a top-level value."
  hub/atom-source)
