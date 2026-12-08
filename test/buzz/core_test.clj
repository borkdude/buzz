(ns buzz.core-test
  (:require [buzz.core :as b :refer [client host local-state reply request server server!]]
            [buzz.impl.parts :as parts]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- inst
  "Returns the pieces of one call of component `f`: what the browser runs, and
  what this side keeps to feed it."
  [f & args]
  (let [island #(::parts/island (meta (apply f args)))
        {:keys [id ssr init-ssr handlers]} (island)
        {:keys [js init locals parts]} (get (parts/all-islands) id)]
    {:id id :js js :init init :locals locals :parts parts
     :slots #(:vals (island))
     :handlers (merge (parts/handlers-for parts) handlers)
     :ssr (partial ssr nil)
     :init-ssr init-ssr}))

;; State the server owns. A component reads it, and a handler changes it.
(def clicks (atom 0))

(b/defn counter []
  (client
    (let [n (server @clicks)]
      [:div
       [:p n]
       [:button {:on-click (fn [_] (server! (swap! clicks inc)))} "+1"]])))

(deftest a-component-splits-into-slots-and-handlers
  (reset! clicks 0)
  (let [inst (inst counter)]

    (testing "a value position (server ...) becomes a slot, read again each time"
      (is (= [0] ((:slots inst))))
      (swap! clicks inc)
      (is (= [1] ((:slots inst))))
      (testing "and the browser function takes one parameter for it"
        (is (re-find #"function \(inst__\d+, \w+\)" (:js inst)))))

    (testing "a (server! ...) in a handler becomes an entry the browser names"
      (is (= ["buzz.core-test/counter#0/0"] (keys (:handlers inst))))
      (is (false? (:reply (get (:handlers inst) "buzz.core-test/counter#0/0")))
          "nothing is sent back without a reply")
      (testing "and the browser calls it rather than doing the work"
        (is (re-find #"rpc_BANG_\(inst__\d+, \"buzz.core-test/counter#0/0\", \[\]\)" (:js inst)))))

    (testing "running the handler is what changes the state"
      ((:fn (get (:handlers inst) "buzz.core-test/counter#0/0")))
      (is (= 2 @clicks))
      (testing "so the next render sends the new value"
        (is (= [2] ((:slots inst))))))))

(defn- refusal
  "The message a form is refused with. A macro error arrives wrapped on the
  JVM and bare under SCI, so this unwraps to the cause either way. The forms are
  qualified because `eval` resolves in whichever namespace the runner is in."
  [form]
  (try
    (eval form)
    nil
    (catch Throwable e
      (loop [e e] (if-let [c (ex-cause e)] (recur c) (ex-message e))))))

;; Each mark has one place. Somewhere else is an error rather than a second
;; meaning, which is what stops a form quietly doing the wrong thing. The
;; marks are qualified: they resolve like any var, and the runner's namespace
;; refers none of them.
(deftest a-mark-in-the-wrong-place-is-an-error
  (testing "a value cannot be asked for from a handler"
    (is (re-find #"is a value"
                 (refusal '(buzz.core/defn a []
                             (buzz.core/client
                               [:p {:on-click (fn [_] (buzz.core/server (inc 1)))}]))))))

  (testing "an effect cannot happen during a render"
    (is (re-find #"is an effect"
                 (refusal '(buzz.core/defn b [] (buzz.core/client [:p (buzz.core/server! (prn 1))]))))))

  (testing "a reply is the answer, so it comes last"
    (is (re-find #"must be the last form"
                 (refusal '(buzz.core/defn c []
                             (buzz.core/client
                               [:p {:on-click (fn [_] (buzz.core/server!
                                                       (buzz.core/reply 1) (prn 2)))}]))))))

  (testing "client marks a value crossing, not browser state"
    (is (re-find #"crosses a value into"
                 (refusal '(buzz.core/defn d [] (buzz.core/client [:p (buzz.core/client 1)]))))))

  (testing "a reply takes a value and at most a response"
    (is (re-find #"takes a value and an optional response"
                 (refusal '(buzz.core/defn f []
                             (buzz.core/client
                               [:p {:on-click (fn [_] (buzz.core/server! (buzz.core/reply 1 2 3)))}]))))))

  (testing "browser state is declared in the body, not in a handler"
    (is (re-find #"declares state"
                 (refusal '(buzz.core/defn e []
                             (buzz.core/client
                               [:p {:on-click (fn [_] (buzz.core/local-state nil))}])))))))

;; A mark names a var, so it means the same whether it was referred or reached
;; through an alias.
(b/defn aliased []
  (client
    [:div
     [:p (b/server @clicks)]
     [:button {:on-click (fn [_] (b/server! (swap! clicks + (b/client 1))
                                            (b/reply @clicks)))}
      "+1"]]))

(deftest an-alias-marks-as-well-as-a-referred-name
  (reset! clicks 0)
  (let [inst (inst aliased)
        h    (get (:handlers inst) "buzz.core-test/aliased#0/0")]

    (testing "b/server is a slot"
      (is (= [0] ((:slots inst)))))

    (testing "b/server! is a handler"
      (is (= ["buzz.core-test/aliased#0/0"] (keys (:handlers inst)))))

    (testing "b/client became a parameter the browser supplies"
      (is (= 5 ((:fn h) 5)))
      (is (= 5 @clicks)))

    (testing "b/reply says the response carries the value"
      (is (true? (:reply h))))))

(client
  (defn row [item n add!]
    [:li {:on-click add!} item " of " n]))

(b/defn shelf [store]
  (client
    [:ul (row "a" (server (count @store))
              (fn [_] (server! (swap! store conj (client "a")))))
         (row "b" (server (count @store))
              (fn [_] (server! (swap! store conj (client "b")))))]))

(deftest a-part-takes-server-values-as-arguments
  (let [store (atom [])
        inst  (inst shelf store)]

    (testing "the component owns the slots"
      (is (= [0 0] ((:slots inst)))))

    (testing "the component owns passed handlers"
      (is (= ["buzz.core-test/shelf#0/0" "buzz.core-test/shelf#0/1"] (sort (keys (:handlers inst))))))

    (testing "a passed handler captures component arguments"
      ((:fn (get (:handlers inst) "buzz.core-test/shelf#0/0")) "a")
      (is (= ["a"] @store))
      (is (= [1 1] ((:slots inst)))))

    (testing "the wrong argument count is rejected"
      (is (re-find #"expects 3 arguments, received 1"
                   (refusal '(buzz.core/defn bad []
                               (buzz.core/client
                                 [:ul (buzz.core-test/row "a")]))))))))

(deftest a-mark-that-needs-a-component-is-refused-in-a-part
  (testing "server is rejected"
    (is (re-find #"must be passed from an island"
                 (refusal '(buzz.core/client (defn p1 [] [:li (buzz.core/server 1)]))))))

  (testing "local-state is rejected"
    (is (re-find #"must be created in an island"
                 (refusal '(buzz.core/client (defn p2 [] [:li @(buzz.core/local-state 0)])))))))

;; The one mark the server never sees. A local is an atom the browser makes at
;; mount, so nothing about it travels except the code that builds it.
(def store (atom 5))

(b/defn widget []
  (client
    (let [n    (server @store)
          open (local-state false)
          note (local-state "hi")]
      [:p n (str @open) @note])))

(deftest local-state-belongs-to-the-browser
  (let [inst (inst widget)]

    (testing "a local is not a slot, and is counted on its own"
      (is (= [5] ((:slots inst))))
      (is (= 2 (:locals inst))))

    (testing "the initial values are built in the browser rather than sent"
      (is (str/includes? (:init inst) "[false, \"hi\"]")))

    (testing "the browser function takes the slots first, then the locals"
      (is (re-find #"function \(inst__\d+, slot__\d+, local__\d+, local__\d+\)" (:js inst))))

    (testing "nothing about a local reaches the server"
      (is (empty? (:handlers inst)))
      (is (= 1 (count ((:slots inst))))))))

(b/defn seeded []
  (client
    (let [q (local-state (server @store))]
      [:p @q])))

;; A local is made once, in the browser, from whatever the server sent for that
;; render. The values it reads have to be in scope where it is built.
(deftest a-local-can-start-from-a-server-value
  (let [inst (inst seeded)]

    (testing "the server value is a slot like any other"
      (is (= [5] ((:slots inst))))
      (is (= 1 (:locals inst))))

    (testing "and the initial values take the slots, so the one it reads is bound"
      (let [slot   (re-find #"slot__\d+" (:init inst))
            params (second (re-find #"function \(([^)]*)\)" (:init inst)))]
        (is (some? slot))
        (is (str/includes? params slot))))))

(def basket (atom []))

(client
  (defn fruit-row [item]
    [:li.fruit item
     [:button {:on-click (fn [_] (server! (swap! basket conj (client item))))} "add"]]))

(b/defn fruit-list []
  (client
    [:ul (fruit-row "apple") (fruit-row "pear")]))

(deftest a-function-part-is-called-rather-than-spliced
  (reset! basket [])
  (let [inst (inst fruit-list)]

    (testing "the component calls the part by name"
      (is (re-find #"buzz_DOT_core_test_SLASH_fruit_row\(\"apple\"\)" (:js inst)))
      (is (not (str/includes? (:js inst) "swap"))))

    (testing "the component records the part dependency"
      (is (= ['buzz.core-test/fruit-row] (:parts inst))))

    (testing "the part owns its handler"
      (is (= ["buzz.core-test/fruit-row/0"] (keys (:handlers inst))))
      ((:fn (get (:handlers inst) "buzz.core-test/fruit-row/0")) "apple")
      (is (= ["apple"] @basket)))

    (testing "the part adds no slots"
      (is (= [] ((:slots inst)))))

    (testing "server rendering calls the part"
      (is (str/includes? (pr-str ((:ssr inst))) "apple")))

    (testing "the wrong argument count is rejected"
      (is (re-find #"expects 1 argument, received 2"
                   (refusal '(buzz.core/defn bad-call []
                               (buzz.core/client
                                 [:ul (buzz.core-test/fruit-row "a" "b")]))))))))

(def forest-data
  (atom {:label "root"
         :children [{:label "a" :children [{:label "a1" :children []}]}
                    {:label "b" :children []}]}))

(client
  (defn branch [n]
    [:li (:label n)
     (when (seq (:children n))
       [:ul (for [c (:children n)] (branch c))])]))

(b/defn forest []
  (client
    [:ul.forest (branch (server @forest-data))]))

(deftest a-function-part-can-call-itself
  (let [inst (inst forest)]

    (testing "the component passes the tree through one slot"
      (is (re-find #"buzz_DOT_core_test_SLASH_branch\(slot__\d+\)" (:js inst))))

    (testing "the compiled part calls itself"
      (is (str/includes? (:buzz/js (meta branch)) "buzz_DOT_core_test_SLASH_branch(")))

    (testing "server rendering walks the whole tree"
      (is (str/includes? (pr-str (apply (:ssr inst) ((:slots inst)))) "a1")))))

(client
  (defn tally-button []
    [:button {:on-click (fn [_] (server! (swap! clicks inc)))} "+"]))

(b/defn tally-panel []
  (client
    [:div (tally-button)]))

(defn- redefine! [form]
  (binding [*ns* (the-ns 'buzz.core-test)]
    (eval form)))

(deftest an-edited-function-part-reaches-through-its-callers
  (let [before (:js (inst tally-panel))
        rev    @b/revision]
    (try
      (redefine! '(buzz.core/client
                    (defn tally-button []
                      [:button {:on-click (fn [_] (server! (swap! clicks + 2)))} "+2"])))
      (let [inst (inst tally-panel)]
        (testing "the component was not expanded again"
          (is (= before (:js inst))))
        (testing "the revision changes"
          (is (= (inc rev) @b/revision)))
        (testing "the new handler is used"
          (reset! clicks 0)
          ((:fn (get (:handlers inst) "buzz.core-test/tally-button/0")))
          (is (= 2 @clicks))))
      (finally
        (redefine! '(buzz.core/client
                      (defn tally-button []
                        [:button {:on-click (fn [_] (server! (swap! clicks inc)))} "+"])))))))

(client
  (defn delete [x]
    [:li.trash x]))

(b/defn trash-list []
  (client
    [:ul (delete "old")]))

(deftest a-part-may-be-named-after-a-reserved-word
  (let [inst (inst trash-list)]
    (is (re-find #"buzz_DOT_core_test_SLASH_delete\(\"old\"\)" (:js inst)))
    (is (str/includes? (pr-str ((:ssr inst))) "old"))))

;; The request is ambient on the server. During a render it is the request
;; that opened the stream, inside a handler the rpc carrying the call, and it
;; never crosses to the browser.
(b/defn greeter2 []
  (client
    [:div
     [:p (server (get-in (request) [:headers "x-user"] "nobody"))]
     [:button {:on-click (fn [_] (server! (reply (get-in (b/request) [:headers "x-user"]))))}
      "who"]]))

(deftest a-server-form-reads-the-request
  (testing "a slot reads the request of the render"
    (is (= ["alice"] (binding [parts/*request* {:headers {"x-user" "alice"}}]
                       ((:slots (inst greeter2)))))))

  (testing "a handler reads the request of its call"
    (let [h (get (:handlers (inst greeter2)) "buzz.core-test/greeter2#0/0")]
      (is (= "bob" (binding [parts/*request* {:headers {"x-user" "bob"}}]
                     ((:fn h)))))))

  (testing "the request is nil outside a render or a call"
    (is (nil? (request))))

  (testing "the browser function knows nothing about any of it"
    (is (not (str/includes? (:js (inst greeter2)) "x-user")))))

(client
  (defn who-button []
    [:button {:on-click (fn [_] (server! (reply (get-in (request) [:headers "x-user"]))))}
     "who"]))

(b/defn who-panel []
  (client
    [:div (who-button)]))

(deftest a-client-function-handler-reads-the-request
  (let [h (get (:handlers (inst who-panel)) "buzz.core-test/who-button/0")]
    (is (= "carol" (binding [parts/*request* {:headers {"x-user" "carol"}}]
                     ((:fn h)))))))

(deftest the-request-is-refused-in-browser-code
  (testing "in value position"
    (is (re-find #"is server code"
                 (refusal '(buzz.core/defn r1 [] (buzz.core/client [:p (buzz.core/request)]))))))
  (testing "in a local-state init"
    (is (re-find #"is server code"
                 (refusal '(buzz.core/defn r2 []
                             (buzz.core/client
                               (let [q (buzz.core/local-state (buzz.core/request))] [:p @q]))))))))

(b/defn shadowed []
  (client
    (let [server (fn [x] [:em x])]
      [:p (server 1)])))

(deftest a-shadowed-mark-name-is-browser-code
  (let [inst (inst shadowed)]
    (is (= [] ((:slots inst))))
    (is (empty? (:handlers inst)))
    (is (str/includes? (:js inst) "(1)"))))

;; One body, two compilers. A host form gives each side its own branch.
(client
  (defn parse-number [s]
    (host :clj (Double/parseDouble s) :cljs (js/parseFloat s))))

(client
  (defn beep [s]
    (host :cljs (js/alert s))))

(b/defn measure []
  (client
    (let [n (local-state "1.5")]
      [:p (parse-number @n)
       [:button {:on-click (fn [_] (beep (host :cljs (js/String @n))))} "beep"]])))

(deftest a-host-form-picks-a-side
  (testing "the browser runs the :cljs branch"
    (is (str/includes? (:buzz/js (meta parse-number)) "parseFloat(s)"))
    (is (not (str/includes? (:buzz/js (meta parse-number)) "parseDouble"))))

  (testing "the server runs the :clj branch"
    (is (= 1.5 (parse-number "1.5"))))

  (testing "a missing branch is nil"
    (is (nil? (beep "x")))
    (is (str/includes? (:buzz/js (meta beep)) "alert(s)")))

  (testing ":default stands in for a missing side"
    (is (= 3 (host :cljs 2 :default 3))))

  (testing "outside a component the :clj branch is the value"
    (is (= 1 (host :clj 1 :cljs 2))))

  (testing "a handler carries js/ interop through a host form"
    (let [inst (inst measure)]
      (is (str/includes? (:js inst) "String("))
      (is (str/includes? (pr-str ((:ssr inst) (atom "2"))) "2.0"))))

  (testing "server code refuses it"
    (is (re-find #"no place in \(server \.\.\.\)"
                 (refusal '(buzz.core/defn h1 []
                             (buzz.core/client
                               [:p (buzz.core/server (buzz.core/host :clj 1))])))))
    (is (re-find #"no place in \(server! \.\.\.\)"
                 (refusal '(buzz.core/defn h2 []
                             (buzz.core/client
                               [:button {:on-click (fn [_] (buzz.core/server! (buzz.core/host :clj 1)))}]))))))

  (testing "an unknown key is refused"
    (is (re-find #"not :node"
                 (refusal '(buzz.core/client (defn h3 [] (buzz.core/host :node 1))))))))

(client (defn described "A row." [item] [:li item]))

(deftest a-client-function-runs-on-both-sides
  (testing "the docstring lands on the var"
    (is (= "A row." (:doc (meta #'described)))))

  (testing "one arity only"
    (is (re-find #"takes one arity"
                 (refusal '(buzz.core/client (defn two ([] 1) ([x] x)))))))

  (testing "a fixed number of arguments"
    (is (re-find #"so no &"
                 (refusal '(buzz.core/client (defn many [& xs] xs)))))))

(b/defn draft []
  (client
    (let [text (local-state "start")]
      [:p @text])))

(deftest a-local-starts-from-its-init-on-the-first-paint
  (testing "a literal init"
    (let [inst (inst draft)]
      (is (= ["start"] ((:init-ssr inst))))
      (is (= [:p "start"] (apply (:ssr inst) (map atom ((:init-ssr inst))))))))

  (testing "an init read from a server value"
    (let [inst (inst seeded)]
      (is (= [5] (apply (:init-ssr inst) ((:slots inst))))))))

(b/defn clock []
  (client
    (let [now (local-state (host :cljs (js/Date.)))]
      [:p (str @now)])))

(deftest browser-only-code-outside-a-handler-is-refused-by-name
  (testing "a local-state initial value"
    (is (re-find #"js/Date\. in \(local-state \.\.\.\) runs on the first paint too"
                 (refusal '(buzz.core/defn c1 []
                             (buzz.core/client
                               (let [t (buzz.core/local-state (js/Date.))] [:p @t])))))))

  (testing "a component body"
    (is (re-find #"js/alert in \S+/c2#0 runs on the first paint"
                 (refusal '(buzz.core/defn c2 [] (buzz.core/client [:p (js/alert "x")]))))))

  (testing "a function body"
    (is (re-find #"js/alert in c3 runs on the first paint"
                 (refusal '(buzz.core/client (defn c3 [] (js/alert "x")))))))

  (testing "a handler is not first-paint code"
    (is (var? (eval '(buzz.core/defn c4 []
                       (buzz.core/client
                         [:button {:on-click (fn [_] (js/alert "x"))}]))))))

  (testing "a host form makes the initial value nil on the first paint"
    (let [inst (inst clock)]
      (is (= [nil] ((:init-ssr inst))))
      (is (str/includes? (:init inst) "new Date()")))))

(b/defn presence []
  (client
    (let [flags (local-state {:online true :on-call false})
          style {:one 1 :on-top 2}]
      [:p {:on-click (fn [_] (js/alert "x")) :class "p"}
       (str (:online @flags)) (:on-top style)])))

(deftest maps-keep-their-on-keys-on-the-first-paint
  (let [inst (inst presence)]
    (testing "a local-state map keeps every key"
      (is (= [{:online true :on-call false}] ((:init-ssr inst)))))

    (testing "a data map in the body keeps its on keys"
      (let [[tag attrs & body] ((:ssr inst) (atom {:online true :on-call false}))]
        (is (= :p tag))
        (is (fn? (:on-click attrs)))
        (is (= "p" (:class attrs)))
        (is (= ["true" 2] body))))))

(b/defn tagged []
  (client
    (let [status (local-state [:status {:online true}])]
      [:p (str @status)])))

(b/defn extracted []
  (client
    (let [attrs {:on-click (fn [_] (js/alert "x") (new js/Date))
                 :on-input (fn [e]
                             (set! (.. e -target -value) "")
                             (set! js/window.location "/"))}]
      [:button attrs "click"])))

(b/defn ready []
  (client
    (let [hooks (local-state [:status {:on-ready (fn [] true)}])]
      [:p (str @hooks)])))

(b/defn parsed []
  (client
    [:ul (mapv (fn [x] [:li (js/parseFloat x)]) ["1"])]))

(deftest browser-code-inside-a-fn-compiles-and-throws-when-called
  (testing "a tagged data vector keeps its values"
    (is (= [[:status {:online true}]] ((:init-ssr (inst tagged))))))

  (testing "a fn under an on key in data survives and runs"
    (let [[[_ m]] ((:init-ssr (inst ready)))]
      (is (true? ((:on-ready m))))))

  (testing "an attribute map bound by name keeps its handlers, which throw"
    (let [[_ attrs] ((:ssr (inst extracted)))]
      (is (fn? (:on-click attrs)))
      (is (thrown-with-msg? Exception #"js/alert runs in the browser only"
                            ((:on-click attrs) nil)))))

  (testing "a rendering fn with js/ throws on the first paint"
    (is (thrown-with-msg? Exception #"js/parseFloat runs in the browser only"
                          ((:ssr (inst parsed)))))))

(client
  (defn nested-host []
    (host :clj (host :clj 1 :cljs js/NaN)
          :cljs 2)))

(deftest a-host-inside-a-clj-branch-is-expanded-by-the-jvm
  (testing "the inner :cljs branch is never JVM code"
    (is (= 1 (nested-host))))

  (testing "the browser gets the outer :cljs branch"
    (is (str/includes? (:buzz/js (meta nested-host)) "return 2")))

  (testing "js/ in the inner :clj branch is still refused"
    (is (re-find #"js/NaN in n2 runs on the first paint"
                 (refusal '(buzz.core/client
                             (defn n2 []
                               (buzz.core/host :clj (buzz.core/host :clj js/NaN :cljs 1)
                                               :cljs 2))))))))

(def picked (atom []))

(b/defn chooser [items title]
  (let [n (count items)]
    [:section
     [:h2 title]
     (client
       (let [note (local-state "")]
         [:ul {:title title}
          (for [item items]
            [:li {:on-click (fn [_] (server! (swap! picked conj [title item @note])))}
             item " of " n " in " title])]))]))

(defn- island-of [hiccup]
  (::parts/island (meta (peek hiccup))))

(deftest an-island-reads-and-keeps-server-locals
  (reset! picked [])
  (let [{:keys [id vals handlers]} (island-of (chooser ["a" "b"] "fruit"))
        js (:js (get (parts/all-islands) id))]

    (testing "a server local named in the island is a slot"
      (is (= #{"fruit" ["a" "b"] 2} (set vals))))

    (testing "a local named twice takes one slot"
      (is (= 3 (count vals))))

    (testing "a server local in (server! ...) stays in the handler"
      (is (not (str/includes? js "fruit"))))

    (testing "a browser local in (server! ...) crosses by value"
      (is (re-find #"rpc_BANG_\(inst__\d+, \"buzz.core-test/chooser#0/0\", \[.*deref.*, item" js)))

    (testing "the handler takes @local first, then the bare locals"
      ((:fn (get handlers "buzz.core-test/chooser#0/0")) "typed" "b")
      (is (= [["fruit" "b" "typed"]] @picked)))))

(b/defn shadowing [item]
  [:div item
   (client
     [:ul (for [item ["x"]]
            [:li {:on-click (fn [_] (server! (swap! picked conj item)))} item])])])

(deftest a-browser-local-shadows-a-server-local
  (let [{:keys [vals handlers]} (island-of (shadowing "server"))]
    (is (= [] vals))
    (reset! picked [])
    ((:fn (get handlers "buzz.core-test/shadowing#0/0")) "browser")
    (is (= ["browser"] @picked))))

(b/defn tags [names]
  [:p (for [n names]
        ^{:key n} (client [:em n]))
   (client [:b "first"])
   (client [:b "second"])])

(b/defn twice []
  [:div (tags ["a"]) (tags ["b"])])

(deftest an-island-instance-is-named-by-its-key-or-its-order
  (testing "a key names the instance"
    (is (= [:p ["buzz/seq"
                ["buzz/island" "buzz.core-test/tags#0" "kx" ["x"]]
                ["buzz/island" "buzz.core-test/tags#0" "ky" ["y"]]]
            ["buzz/island" "buzz.core-test/tags#1" "#0" []]
            ["buzz/island" "buzz.core-test/tags#2" "#0" []]]
           (:tree (parts/wire (tags ["x" "y"]))))))

  (testing "the order names an instance made twice with no key"
    (let [{:keys [tree]} (parts/wire (twice))]
      (is (= [["buzz/island" "buzz.core-test/tags#1" "#0" []]
              ["buzz/island" "buzz.core-test/tags#1" "#1" []]]
             [(nth (nth tree 1) 2) (nth (nth tree 2) 2)])))))

(b/defn inner [n]
  [:ol (for [i (range n)] [:li i])])

(b/defn outer []
  (client
    (let [list (server (inner 2))
          data (server {:ids (map inc [1 2]) :pair [:a (list 1)]})]
      [:div list (str data)])))

(defn- badge [label] [:em label])

(b/defn plain-server []
  [:p {:class "x"} [badge "hi"] (list "a" "b")])

(deftest the-wire-keeps-seqs-apart-from-vectors-in-hiccup-only
  (testing "a seq in server Hiccup is marked"
    (is (= [:p {:class "x"} [:em "hi"] ["buzz/seq" "a" "b"]]
           (:tree (parts/wire (plain-server))))))

  (testing "a vector with a function first is called"
    (is (= [:em "hi"] (nth (:tree (parts/wire (plain-server))) 2))))

  (testing "Hiccup from a buzz/defn in a slot keeps its marks"
    (let [[_ _ _ [list data]] (:tree (parts/wire (outer)))]
      (is (= [:ol ["buzz/seq" [:li 0] [:li 1]]] list))

      (testing "and data in a slot is sent as it is"
        (is (= {:ids [2 3] :pair [:a [1]]} data))))))

(b/defn leaking [conn]
  (client [:p (str conn)]))

(deftest a-function-or-an-atom-in-a-tree-is-refused
  (testing "an atom in a slot"
    (is (thrown-with-msg? Exception #"conn in buzz.core-test/leaking#0: A value of type Atom cannot be sent"
                          (parts/wire (leaking (atom 1))))))

  (testing "a function in server Hiccup"
    (is (thrown-with-msg? Exception #"A function cannot be sent"
                          (parts/wire [:p {:on-click (fn [_] 1)}])))))

(deftest client-has-one-meaning-per-place
  (testing "at the top level it takes defn forms"
    (is (re-find #"takes defn forms"
                 (refusal '(buzz.core/client [:p "x"])))))

  (testing "in a plain function it is refused"
    (is (re-find #"needs a buzz/defn"
                 (refusal '(defn plain-fn [x] (buzz.core/client [:p x]))))))

  (testing "an island in an island is refused"
    (is (re-find #"crosses a value into"
                 (refusal '(buzz.core/defn nested []
                             (buzz.core/client [:p (buzz.core/client [:b "x"])])))))))

(b/defn documented "Shows a title." [title] [:h1 title])

(deftest buzz-defn-defines-a-server-function
  (testing "the docstring lands on the var"
    (is (= "Shows a title." (:doc (meta #'documented)))))

  (testing "it returns Hiccup"
    (is (= [:h1 "x"] (documented "x"))))

  (testing "one arity only"
    (is (re-find #"takes one arity"
                 (refusal '(buzz.core/defn two-arities ([] 1) ([x] x)))))))

(b/defn careful []
  (client
    [:button {:on-click (fn [_] (try (js/alert "x") (catch :default e (js/console.log e))))}
     "go"]))

(deftest catch-default-compiles-for-the-first-paint
  (let [[_ attrs] ((:ssr (inst careful)))]
    (is (fn? (:on-click attrs)))))
