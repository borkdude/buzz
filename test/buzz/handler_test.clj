(ns buzz.handler-test
  (:require [babashka.fs :as fs]
            [buzz.core :as handler :refer [client local-state observe reply request
                                           server server!]]
            [buzz.impl.hub :as hub]
            [buzz.source :as source]
            [buzz.stream :as stream]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as http]))

(defn- next-frame
  "The next SSE frame. Headings, chunk sizes and heartbeats are not frames."
  [rdr]
  (loop []
    (when-let [line (.readLine rdr)]
      (if (str/starts-with? line "data: ")
        (json/parse-string (subs line 6))
        (recur)))))

(defn- island-name
  "The component an island id names: buzz.handler-test/panel#0 is panel."
  [id]
  (second (re-find #"/([^/#]+)#" id)))

(defn- next-event
  "The next SSE frame, with a tree that is one island reduced to the component
  name and the slot values: [\"mount\" \"panel\" \"app\" [0 1]]."
  [rdr]
  (let [frame (next-frame rdr)
        tree  (last frame)]
    (if (and (sequential? tree) (= "buzz/island" (first tree)))
      (let [[_ id _ vals] tree
            nm (island-name id)]
        (case (first frame)
          "mount"  ["mount" nm (second frame) vals]
          "patch"  ["patch" nm vals]
          "reload" ["reload" (second frame) nm vals]))
      frame)))

(defn- silent?
  "Whether nothing arrives within `ms`. A frame that is never sent cannot be
  waited for, so this is a timeout on purpose."
  [sock rdr ms]
  (.setSoTimeout sock (int ms))
  (try
    (nil? (next-event rdr))
    (catch java.net.SocketTimeoutException _ true)
    (finally (.setSoTimeout sock 5000))))

(defn- open-events
  "One browser on the page. Reading SSE by hand keeps the assertions on what the
  browser is actually sent."
  ([port] (open-events port {}))
  ([port headers] (open-events port headers "/events"))
  ([port headers uri]
   (let [sock (java.net.Socket. "127.0.0.1" (int port))]
    (.setSoTimeout sock 5000)
    (doto (.getOutputStream sock)
      (.write (.getBytes (str "GET " uri " HTTP/1.1\r\nHost: localhost\r\n"
                              (apply str (for [[k v] headers] (str k ": " v "\r\n")))
                              "\r\n")))
      (.flush))
    (let [rdr (java.io.BufferedReader.
               (java.io.InputStreamReader. (.getInputStream sock) "UTF-8"))
          ;; the token Buzz hands out, which an rpc has to come back with
          token (loop [tok nil]
                  (let [line (.readLine rdr)]
                    (cond
                      (or (nil? line) (str/blank? line)) tok
                      (str/starts-with? (str/lower-case line) "set-cookie:")
                      (recur (second (re-find #"buzz-browser=([^;]+)" line)))
                      :else (recur tok))))
          [_ session] (next-event rdr)]
      {:sock sock :rdr rdr :session session :token token :port port}))))

(defn- with-connection
  "Serves `spec` on a free port and opens one connection to it, as user alice."
  [spec f]
  (let [ui   (handler/handler spec)
        stop (http/run-server (fn [req] (or (ui req) {:status 404 :body "no"}))
                              {:port 0})
        ;; asking for port 0 and reading back what was bound leaves no window
        ;; for another process to take the port first
        port (:local-port (meta stop))
        {:keys [sock] :as conn} (open-events port {"X-User" "alice"})]
    (try
      (f (assoc conn :ui ui))
      (finally
        (.close sock)
        (stop)))))

(defn- registry-of
  "The handler's own connections, riding on its meta for tests to look at."
  [ui]
  @(::handler/registry (meta ui)))

(defn- rpc
  "One POST to /rpc, the way the browser makes it, carrying the token the stream
  handed out. Returns [status body]."
  ([conn handler-id args] (rpc conn handler-id args nil))
  ([{:keys [port session token uri no-header] :or {uri "/rpc"}} handler-id args named]
  (let [;; "desk/0" names a handler of the island in component desk. A
        ;; qualified id names a handler of a client function. `named` gives
        ;; the instance and the handler as they are.
        [_ nm n] (when handler-id (re-matches #"([^./]+)/(\d+)" handler-id))
        island   (when nm (str "buzz.handler-test/" nm "#0"))
        call     (cond
                   named (into [session] (conj named args))
                   nm    [session (str island "|#0") (str island "/" n) args]
                   :else [session nil handler-id args])
        payload  (.getBytes (json/generate-string call) "UTF-8")]
    (with-open [sock (java.net.Socket. "127.0.0.1" (int port))]
      (.setSoTimeout sock 5000)
      (doto (.getOutputStream sock)
        ;; asking to close lets the body be read to the end of the stream,
        ;; without a length to parse first
        (.write (.getBytes (str "POST " uri " HTTP/1.1\r\n"
                                "Host: localhost\r\n"
                                "Content-Type: application/json\r\n"
                                (when-not no-header "X-Buzz-RPC: 1\r\n")
                                (when token (str "Cookie: buzz-browser=" token "\r\n"))
                                "Content-Length: " (alength payload) "\r\n"
                                "Connection: close\r\n\r\n")
                           "UTF-8"))
        (.write payload)
        (.flush))
      (let [[head body] (str/split (slurp (.getInputStream sock)) #"\r\n\r\n" 2)
            status (second (str/split (first (str/split-lines head)) #" "))]
        [(Integer/parseInt status) (or body "")])))))

;; Two slots over a watched atom. Redefining this is the reload.
(def ^:private panel-q (atom 0))
(def ^:private panel-src (handler/atom-source panel-q))

(handler/defn panel []
  (client
    [:p (server (observe panel-src [])) (server (inc (observe panel-src [])))]))

(def ^:private two-slots '(handler/defn panel [] (client [:p (server (observe panel-src [])) (server (inc (observe panel-src [])))])))
(def ^:private one-slot '(handler/defn panel [] (client [:p (server (observe panel-src []))])))

(defn- redefine!
  "Re-evaluates a defui here, which is what a REPL does. The runner is in
  another namespace, so this says which one."
  [form]
  (binding [*ns* (the-ns 'buzz.handler-test)]
    (eval form)))

(def ^:private panel-spec
  {:title "panel"
   :mounts [{:el "app" :ui #'panel}]})

;; Re-evaluating a defui rebuilds every open connection. The instance a
;; connection holds and the watches feeding it have to be replaced together, or
;; a later patch carries the slots of code the browser has stopped running.
(deftest a-reload-replaces-what-a-connection-watches
  (reset! panel-q 0)
  (with-connection panel-spec
    (fn [{:keys [rdr]}]
      (try
        (testing "a connection is mounted with the slots of the current code"
          (is (= ["mount" "panel" "app" [0 1]] (next-event rdr))))

        (testing "changing watched state patches the connection"
          (swap! panel-q inc)
          (is (= ["patch" "panel" [1 2]] (next-event rdr))))

        (testing "redefining the component sends the new shape"
          (redefine! one-slot)
          (let [[kind _rev id vals] (next-event rdr)]
            (is (= "reload" kind))
            (is (= "panel" id))
            (is (= [1] vals))))

        (testing "and a later change patches with the new shape, not the old"
          (swap! panel-q inc)
          (is (= ["patch" "panel" [2]] (next-event rdr))))

        (finally (redefine! two-slots))))))

;; The slot reads one key. The other is there to be written without the browser
;; hearing about it.
(def ^:private board-st (atom {:shown 0 :hidden 0}))
(def ^:private board-src (handler/atom-source board-st))

(handler/defn board []
  (client
    [:p (server (:shown (observe board-src [])))]))

(def ^:private board-spec
  {:title "board"
   :mounts [{:el "app" :ui #'board}]})

;; A watched atom says something was written, not that this mount has anything
;; to say. Rather than declare what a component reads, the slots are run and the
;; frame is sent only when a value differs.
(deftest a-write-that-changes-no-slot-sends-nothing
  (reset! board-st {:shown 0 :hidden 0})
  (with-connection board-spec
    (fn [{:keys [sock rdr]}]

      (testing "the connection is mounted with the value the slot reads"
        (is (= ["mount" "board" "app" [0]] (next-event rdr))))

      (testing "writing state no slot reads sends nothing"
        (swap! board-st update :hidden inc)
        (is (silent? sock rdr 300)))

      (testing "writing the same value again sends nothing"
        (swap! board-st update :shown identity)
        (is (silent? sock rdr 300)))

      (testing "a value that differs is sent"
        (swap! board-st update :shown inc)
        (is (= ["patch" "board" [1]] (next-event rdr)))))))

;; Three handlers. The first answers nothing, the second replies with a value,
;; and the third fails.
(def ^:private log (atom []))

(handler/defn desk []
  (client
    [:p
     [:button {:on-click (fn [_] (server! (swap! log conj :quiet)))} "quiet"]
     [:button {:on-click (fn [_] (server! (reply (count @log))))} "ask"]
     [:button {:on-click (fn [_] (server! (throw (ex-info "the database password" {}))))} "boom"]]))

(def ^:private desk-spec
  {:title "desk"
   :mounts [{:el "app" :ui #'desk}]})

(deftest a-handler-answers-over-rpc
  (reset! log [])
  (with-connection desk-spec
    (fn [conn]

      (testing "a handler with no reply says so rather than sending a body"
        (is (= [204 ""] (rpc conn "desk/0" [])))
        (is (= [:quiet] @log)))

      (testing "a reply carries the value back"
        (is (= [200 "1"] (rpc conn "desk/1" []))))

      (testing "a handler that throws fails the browser's promise"
        (let [[status body] (rpc conn "desk/2" [])]
          (is (= 500 status))
          (is (= {"error" "handler failed"} (json/parse-string body)))
          (testing "and says nothing about why"
            (is (not (str/includes? body "database password"))))))

      (testing "an unknown handler is not found"
        (is (= [404 "{\"error\":\"no such handler\"}"]
               (rpc conn "desk/9" []))))

      (testing "a handler cannot be reached without a session"
        (is (= 404 (first (rpc (assoc conn :session "made-up") "desk/0" []))))))))

;; No slots and no handlers. This one is only here to be rendered into a page.
(handler/defn greeting []
  (client
    [:p "hello"]))

(def ^:private page-spec
  {:title "a title"
   :head (str "<link rel=\"stylesheet\" href=\"/style.css\" nonce=\"NONCE\">"
              "<style nonce=\"NONCE\">p {color: red}</style>")
   :mounts [{:el "app" :ui #'greeting}]})

(defn- directive [csp name]
  (some #(when (str/starts-with? % (str name " ")) %) (str/split csp #"; ")))

(defn- nonce-of [csp]
  (second (re-find #"nonce-([^']+)'" csp)))

;; The page is handed out with a policy it has to satisfy itself. Nothing in the
;; browser evaluates Clojure or JavaScript from a string, so the policy says so
;; and the browser holds the page to it.
(deftest the-page-carries-the-nonce-its-policy-names
  (let [ui (handler/handler page-spec)
        {:keys [status headers body]} (ui {:uri "/"})
        csp (get headers "Content-Security-Policy")
        nonce (nonce-of csp)]

    (testing "the page is written from the spec"
      (is (= 200 status))
      (is (str/includes? body "<title>a title</title>"))
      (is (str/includes? body "/style.css"))
      (testing "with a div per mount holding its first render"
        (is (str/includes? body "<div id=\"app\"><p>hello</p></div>"))))

    (testing "NONCE in :head becomes the nonce the policy names"
      (is (str/includes? body (str "<style nonce=\"" nonce "\">")))
      (is (not (str/includes? body "NONCE"))))

    (testing "every script the page carries is named by the policy"
      (is (some? nonce))
      (is (pos? (count (re-seq #"nonce=" body))))
      (is (= (count (re-seq #"nonce=" body))
             (count (re-seq (re-pattern (str "nonce=\"" nonce "\"")) body)))))

    (testing "no script may be built from a string"
      (is (not (str/includes? csp "unsafe-eval")))
      (is (not (str/includes? (directive csp "script-src") "unsafe-inline"))))

    (testing "a style attribute is allowed and a style element still needs the nonce"
      (is (= "style-src-attr 'unsafe-inline'" (directive csp "style-src-attr")))
      (is (= (str "style-src 'nonce-" nonce "'") (directive csp "style-src"))))

    (testing "a second request is named by a nonce of its own"
      (is (not= nonce (nonce-of (get-in (ui {:uri "/"}) [:headers "Content-Security-Policy"])))))

    (testing "a request the page does not own is declined rather than answered"
      (is (nil? (ui {:uri "/feed.xml"}))))))

(defn- index-spec
  "A spec whose page is the given file rather than one Buzz writes."
  [html]
  (let [f (fs/create-temp-file {:suffix ".html"})]
    (fs/delete-on-exit f)
    (spit (fs/file f) html)
    {:index (str f)
     :mounts [{:el "app" :ui #'greeting}]}))

;; With an :index the page is yours. Buzz fills in the mount comments and the
;; nonce, and touches nothing else.
(deftest an-index-file-is-filled-in-rather-than-written
  (let [ui (handler/handler
            (index-spec (str "<!DOCTYPE html>\n<html>\n<body>\n"
                             "<h1>mine</h1>\n"
                             "<div id=\"app\"><!--app--></div>\n"
                             "<script type=\"importmap\" nonce=\"NONCE\">"
                             "{\"imports\": {\"squint-cljs/core.js\": \"SQUINT_CORE\"}}</script>\n"
                             "</body>\n</html>\n")))
        {:keys [status headers body]} (ui {:uri "/"})
        nonce (nonce-of (get headers "Content-Security-Policy"))]

    (testing "SQUINT_CORE becomes the versioned URL of the squint runtime"
      (is (re-find #"\"squint-cljs/core.js\": \"/_buzz/squint-core\.js\?v=[0-9a-f]{12}\"" body))
      (is (not (str/includes? body "SQUINT_CORE"))))

    (testing "the comment becomes the first render of that mount"
      (is (= 200 status))
      (is (str/includes? body "<div id=\"app\"><p>hello</p></div>"))
      (is (not (str/includes? body "<!--app-->"))))

    (testing "NONCE becomes the nonce the policy names"
      (is (str/includes? body (str "nonce=\"" nonce "\"")))
      (is (not (str/includes? body "NONCE"))))

    (testing "the rest of the file is left alone"
      (is (str/includes? body "<h1>mine</h1>")))))

(deftest an-index-without-a-comment-is-still-served
  (let [ui (handler/handler (index-spec "<html><body><div id=\"app\"></div></body></html>"))
        {:keys [status body]} (ui {:uri "/"})]
    (testing "the page arrives empty and the browser fills it in"
      (is (= 200 status))
      (is (str/includes? body "<div id=\"app\"></div>"))
      (is (not (str/includes? body "hello"))))))

;; A page can hold more than one mount. Each gets its own instance and its
;; own slots, so nothing one does reaches the other.
(def ^:private left-n (atom 0))
(def ^:private right-n (atom 100))
(def ^:private left-src (handler/atom-source left-n))
(def ^:private right-src (handler/atom-source right-n))

(handler/defn left-tally []
  (client
    [:p (server (observe left-src [])) [:button {:on-click (fn [_] (server! (swap! left-n inc)))} "+"]]))

(handler/defn right-tally []
  (client
    [:p (server (observe right-src [])) [:button {:on-click (fn [_] (server! (swap! right-n dec)))} "-"]]))

(def ^:private two-mounts-spec
  {:title "two"
   :mounts [{:el "left" :ui #'left-tally}
            {:el "right" :ui #'right-tally}]})

(deftest each-mount-is-its-own
  (reset! left-n 0)
  (reset! right-n 100)
  (with-connection two-mounts-spec
    (fn [{:keys [sock rdr] :as conn}]

      (testing "every mount arrives with the value it was built with"
        (is (= ["mount" "left-tally" "left" [0]] (next-event rdr)))
        (is (= ["mount" "right-tally" "right" [100]] (next-event rdr))))

      (testing "writing what one mount reads patches that mount alone"
        (swap! left-n inc)
        (is (= ["patch" "left-tally" [1]] (next-event rdr)))
        (is (silent? sock rdr 300)))

      (testing "a handler belongs to the mount it came from"
        (is (= 204 (first (rpc conn "right-tally/0" []))))
        (is (= 1 @left-n))
        (is (= 99 @right-n))
        (is (= ["patch" "right-tally" [99]] (next-event rdr)))))))

;; The headline the readme makes: state the server owns is the same for every
;; browser, and state a browser owns is its own.
(def ^:private shared (atom 0))
(def ^:private shared-src (handler/atom-source shared))

(def ^:private seen (atom {}))
(def ^:private seen-src (handler/atom-source seen))

(handler/defn ticker []
  (client
    [:p (server (observe shared-src [])) (server (or (observe seen-src [(handler/connection (request))]) 0))]))

(def ^:private ticker-spec
  {:title "ticker"
   :mounts [{:el "app" :ui #'ticker}]})

(deftest a-watched-atom-reaches-every-connection
  (reset! shared 0)
  (reset! seen {})
  (with-connection ticker-spec
    (fn [one]
      (let [two (open-events (:port one))]
        (try
          (testing "each browser mounts with the values its request selects"
            (is (not= (:session one) (:session two)))
            (is (= ["mount" "ticker" "app" [0 0]] (next-event (:rdr one))))
            (is (= ["mount" "ticker" "app" [0 0]] (next-event (:rdr two)))))

          (testing "a write to watched state reaches both"
            (swap! shared inc)
            (is (= ["patch" "ticker" [1 0]] (next-event (:rdr one))))
            (is (= ["patch" "ticker" [1 0]] (next-event (:rdr two)))))

          (testing "a write under one connection's key patches only that one:
                    the others' slots run and their values did not change"
            (swap! seen assoc (:session two) 1)
            (is (= ["patch" "ticker" [1 1]] (next-event (:rdr two))))
            (is (silent? (:sock one) (:rdr one) 300)))

          (finally (.close (:sock two))))))))

(defn- until
  "Polls until `f` answers, or the deadline passes. A close is noticed on
  another thread, so this waits for it rather than assuming it has happened."
  [ms f]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) deadline)
            (Thread/sleep 10)
            (recur))))))

(handler/defn leaky []
  (client
    [:p (server 0)]))

(def ^:private left-behind (atom nil))

(def ^:private leaky-spec
  {:title "leaky"
   :mounts [{:el "app" :ui #'leaky}]
   :on-close (fn [req] (reset! left-behind (handler/connection req)))})

;; A browser that goes away is dropped from its handler's registry, and the
;; application hears which connection it was, so state it keyed goes with it.
(deftest a-closed-connection-is-forgotten
  (reset! left-behind nil)
  (with-connection leaky-spec
    (fn [{:keys [sock rdr session ui]}]

      (testing "while it is open the registry holds it"
        (is (= ["mount" "leaky" "app" [0]] (next-event rdr)))
        (is (contains? (registry-of ui) session)))

      (.close sock)

      (testing "closing it drops the connection"
        (is (until 3000 #(not (contains? (registry-of ui) session)))))

      (testing "and the app is told which one ended"
        (is (until 3000 #(= session @left-behind)))))))

(client
  (defn badge [n]
    [:em n]))

(def ^:private card-q (atom 0))
(def ^:private card-src (handler/atom-source card-q))

(handler/defn card []
  (client
    [:p (badge (server (observe card-src [])))]))

(def ^:private louder-badge '(client (defn badge [n] [:em n "!"])))
(def ^:private plain-badge  '(client (defn badge [n] [:em n])))

(def ^:private card-spec
  {:title "card"
   :mounts [{:el "app" :ui #'card}]})

(deftest editing-a-part-reloads-the-pages-that-show-it
  (reset! card-q 0)
  (with-connection card-spec
    (fn [{:keys [rdr ui]}]
      (try
        (testing "the component passes its slot through the part"
          (is (= ["mount" "card" "app" [0]] (next-event rdr))))

        (testing "editing the part reloads the page"
          (redefine! louder-badge)
          (let [[kind _rev id vals] (next-event rdr)]
            (is (= "reload" kind))
            (is (= "card" id))
            (is (= [0] vals))))

        (testing "the module contains the edited part"
          (is (str/includes? (:body (ui {:uri "/components.mjs"})) "\"!\"")))

        (finally (redefine! plain-badge))))))

(def ^:private steps (atom 0))
(def ^:private steps-src (handler/atom-source steps))

(client
  (defn step-button [label]
    [:button {:on-click (fn [_] (server! (swap! steps inc)))} label]))

(handler/defn stepped-panel []
  (client
    [:div (server (observe steps-src [])) (step-button "go")]))

(def ^:private stepped-spec
  {:title "stepped"
   :mounts [{:el "app" :ui #'stepped-panel}]})

(deftest a-function-part-serves-and-answers-through-its-component
  (reset! steps 0)
  (with-connection stepped-spec
    (fn [{:keys [rdr ui] :as conn}]
      (testing "the mount carries the component's slot"
        (is (= ["mount" "stepped-panel" "app" [0]] (next-event rdr))))

      (testing "the module defines the part the component calls"
        (let [body (:body (ui {:uri "/components.mjs"}))]
          (is (str/includes? body "const buzz_DOT_handler_test_SLASH_step_button = "))
          (is (str/includes? body "buzz_DOT_handler_test_SLASH_step_button("))))

      (testing "the mount dispatches to the part handler"
        (is (= 204 (first (rpc conn "buzz.handler-test/step-button/0" []))))
        (is (= 1 @steps))
        (is (= ["patch" "stepped-panel" [1]] (next-event rdr)))))))

;; The request mark, end to end. A slot reads the request that opened the
;; stream, a handler reads the rpc that carried the call, and the connection
;; accessor names the same connection in both, so state keyed by it agrees.
(defonce ^:private seen-conn (atom nil))
(defonce ^:private closed (atom nil))

(handler/defn req-panel []
  (client
    [:div
     [:p (server (str (get-in (request) [:headers "x-user"])
                      "/" (some? (handler/connection (request)))))]
     [:button {:on-click (fn [_] (server! (reply (do (reset! seen-conn (handler/connection (request)))
                                                     (get-in (request) [:headers "x-user"] "nobody")))))}
      "who"]]))

(def ^:private req-spec
  {:title "req"
   :mounts [{:el "app" :ui #'req-panel}]
   :on-close (fn [req] (reset! closed (handler/connection req)))})

(deftest the-request-reaches-slots-and-handlers
  (reset! seen-conn nil)
  (reset! closed nil)
  (with-connection req-spec
    (fn [{:keys [sock rdr session] :as conn}]

      (testing "a slot reads the request that opened the stream"
        (is (= ["mount" "req-panel" "app" ["alice/true"]] (next-event rdr))))

      (testing "a handler reads the rpc, which carries no x-user header"
        (is (= [200 "\"nobody\""] (rpc conn "req-panel/0" []))))

      (testing "slot and handler name the same connection"
        (is (= session @seen-conn)))

      (testing "closing the stream tells the app which connection ended"
        (.close sock)
        (is (until 3000 #(= session @closed)))))))

;; A `:ui` mount names its component by var. Nothing closes over a
;; connection, so one instance serves them all, and the request keeps their
;; renders apart.
(handler/defn shared-ui []
  (client
    [:p (server (get-in (request) [:headers "x-user"] "nobody"))]))

(def ^:private shared-spec
  {:title "shared"
   :mounts [{:el "app" :ui #'shared-ui}]})

(def ^:private louder-shared
  '(handler/defn shared-ui [] (client [:p (server (get-in (request) [:headers "x-user"] "nobody")) "!"])))

(def ^:private plain-shared
  '(handler/defn shared-ui [] (client [:p (server (get-in (request) [:headers "x-user"] "nobody"))])))

(deftest a-ui-var-renders-for-every-connection
  (with-connection shared-spec
    (fn [{:keys [rdr port]}]
      (is (= ["mount" "shared-ui" "app" ["alice"]] (next-event rdr)))
      (let [bob (open-events port {"X-User" "bob"})]
        (try
          (testing "each connection renders from its own request"
            (is (= ["mount" "shared-ui" "app" ["bob"]] (next-event (:rdr bob)))))

          (testing "a reload reaches both"
            (try
              (redefine! louder-shared)
              (is (= "reload" (first (next-event rdr))))
              (is (= "reload" (first (next-event (:rdr bob)))))
              (finally (redefine! plain-shared))))

          (finally (.close (:sock bob))))))))

;; What the browser imports. The registry entries are read by client.cljs as
;; `.-f`, `.-init` and `.-nlocals`, so the names here are a contract between two
;; files that nothing else holds together.
(def ^:private gauge-q (atom 0))
(def ^:private gauge-src (handler/atom-source gauge-q))

(handler/defn gauge []
  (client
    (let [seen (local-state 0)]
      [:p (server (observe gauge-src [])) @seen])))

(def ^:private gauge-spec
  {:title "gauge"
   :mounts [{:el "app" :ui #'gauge}]})

(deftest the-browser-is-served-the-modules-it-imports
  (let [ui (handler/handler gauge-spec)]

    (testing "the runtime is compiled here and served as a module"
      (doseq [uri ["/client.mjs" "/rpc.mjs" "/components.mjs"]]
        (let [{:keys [status headers body]} (ui {:uri uri})]
          (is (= 200 status) uri)
          (is (= "text/javascript" (get headers "Content-Type")) uri)
          (testing "and never cached, so an edit is never served stale"
            (is (= "no-store" (get headers "Cache-Control")) uri))
          (is (pos? (count body)) uri))))

    (testing "the browser libraries come from the classpath"
      (let [page    (:body (ui {:uri "/"}))
            client  (:body (ui {:uri "/client.mjs"}))
            squint  (second (re-find #"\"squint-cljs/core.js\": \"(/_buzz/squint-core\.js\?v=[0-9a-f]{12})\"" page))
            reagami (second (re-find #"from '(/_buzz/reagami\.mjs\?v=[0-9a-f]{12})'" client))]
        (is (some? squint))
        (is (some? reagami))
        (is (not (str/includes? page "esm.sh")))
        (is (not (str/includes? client "esm.sh")))
        (let [[uri query] (str/split squint #"\?")
              {:keys [status headers body]} (ui {:uri uri :query-string query})]
          (is (= 200 status))
          (is (= "text/javascript" (get headers "Content-Type")))
          (is (= (slurp (io/resource "squint/core.js")) body))
          (testing "and kept for a year with the version in the URL"
            (is (= "public, max-age=31536000, immutable" (get headers "Cache-Control"))))
          (testing "and revalidated without the version"
            (is (= "no-cache" (get-in (ui {:uri uri}) [:headers "Cache-Control"])))
            (is (= 304 (:status (ui {:uri uri :headers {"if-none-match" (get headers "ETag")}}))))))
        (let [[uri query] (str/split reagami #"\?")
              {:keys [status headers body]} (ui {:uri uri :query-string query})]
          (is (= 200 status))
          (is (= "public, max-age=31536000, immutable" (get headers "Cache-Control")))
          (is (str/includes? body "from 'squint-cljs/core.js'"))
          (is (str/includes? body "render")))))

    (testing "the components module imports what it needs"
      (let [_    (ui {:uri "/"})
            body (:body (ui {:uri "/components.mjs"}))]
        (is (str/includes? body "import * as SQ from \"squint-cljs/core.js\""))
        (is (str/includes? body "from \"/rpc.mjs\""))

        (testing "and holds one entry per component, named as the client reads it"
          (is (str/includes? body "\"buzz.handler-test/gauge#0\": {f: "))
          (is (str/includes? body ", init: "))
          (is (str/includes? body ", nlocals: 1}")))))

    (testing "a module the page does not serve is declined"
      (is (nil? (ui {:uri "/nope.mjs"}))))))

;; A slot reads the request that opened the stream, so the page mounts already
;; knowing who is looking at it.
(handler/defn greeter []
  (client
    [:p (server (get-in (request) [:headers "x-user"] "nobody"))
     [:button {:on-click (fn [_] (server! (reply (get-in (request) [:headers "x-user"] "nobody"))))}
      "who am i"]]))

(def ^:private greeter-spec
  {:title "greeter"
   :mounts [{:el "app" :ui #'greeter}]})

;; A session id arrives in the rpc body, so on its own it would be a second way
;; to be someone: learn one, send it, and the connection answers. The token
;; Buzz hands a browser is what ties the two together.
(deftest a-connection-answers-only-the-browser-that-opened-it
  (with-connection greeter-spec
    (fn [{:keys [port] :as alice}]
      (let [bob (open-events port {"X-User" "bob"})]
        (try
          (testing "another browser cannot drive a connection by its session id"
            (is (= 404 (first (rpc (assoc bob :token (:token alice))
                                   "greeter/0" [])))))

          (testing "and neither can a browser carrying no token at all"
            (is (= 404 (first (rpc (dissoc bob :token) "greeter/0" [])))))

          (testing "the browser that opened it still gets through, and the
                    handler reads its own rpc, which carries no name"
            (is (= [200 "\"nobody\""] (rpc bob "greeter/0" []))))

          (testing "and only when it asks the way the runtime does"
            (is (= 404 (first (rpc (assoc bob :no-header true) "greeter/0" [])))))

          (finally (.close (:sock bob))))))))

;; Each handler holds its own registry, so a session id from one page finds
;; nothing at another one's endpoint. Two handlers on one server is the
;; ordinary arrangement: a sign in page and the page behind it.
(deftest a-connection-answers-only-through-the-page-that-built-it
  (let [main  (handler/handler greeter-spec)
        other (handler/handler (assoc greeter-spec :path "/other"))
        stop  (http/run-server (fn [req] (or (other req) (main req) {:status 404 :body "no"}))
                               {:port 0})
        port  (:local-port (meta stop))]
    (try
      (let [conn (open-events port {"X-User" "alice"} "/other/events")]
        (try
          (testing "the page that built the connection answers it"
            (is (= [200 "\"nobody\""]
                   (rpc (assoc conn :uri "/other/rpc") "greeter/0" []))))

          (testing "another page's rpc endpoint does not, though the id is the same"
            (is (= 404 (first (rpc (assoc conn :uri "/rpc") "greeter/0" [])))))

          (finally (.close (:sock conn)))))
      (finally (stop)))))

(deftest the-first-paint-is-rendered-for-the-request-that-asked
  (let [ui (handler/handler greeter-spec)
        body (:body (ui {:uri "/" :headers {"x-user" "carol"}}))]
    (testing "so a page arrives already showing who is looking at it"
      (is (str/includes? body "<div id=\"app\"><p>carol"))
      (is (not (str/includes? body "nobody"))))))

;; The page belongs to the handler, not to the library. Two of them in one
;; process used to share one global, so the second silently replaced the first.
(handler/defn doorway [] (client [:p "the doorway"]))
(handler/defn parlour [] (client [:p "the parlour"]))

(def ^:private doorway-spec
  {:title "doorway" :mounts [{:el "door" :ui #'doorway}]})

(def ^:private parlour-spec
  {:title "parlour" :mounts [{:el "room" :ui #'parlour}]})

(deftest two-handlers-serve-two-pages
  (let [door  (handler/handler doorway-spec)
        room  (handler/handler parlour-spec)
        page  (fn [ui] (:body (ui {:uri "/"})))]

    (testing "each one keeps the title it was given"
      (is (str/includes? (page door) "<title>doorway</title>"))
      (is (str/includes? (page room) "<title>parlour</title>")))

    (testing "and its own mount, rendered into its own element"
      (is (str/includes? (page door) "<div id=\"door\"><p>the doorway</p></div>"))
      (is (str/includes? (page room) "<div id=\"room\"><p>the parlour</p></div>")))

    (testing "so does the module each browser imports"
      (is (str/includes? (:body (door {:uri "/components.mjs"})) "\"buzz.handler-test/doorway#0\": {f: "))
      (is (not (str/includes? (:body (door {:uri "/components.mjs"})) "parlour"))))

    (testing "the one built first is not the one that changed"
      (is (str/includes? (page door) "the doorway")))))

;; A handler under a `:path` has to answer for its own stream and its own
;; modules. The browser asks for whatever URLs the page it was served names, so
;; the path goes into the compiled runtime rather than into a global.
(def ^:private door-at-path
  {:title "doorway" :path "/signin"
   :mounts [{:el "door" :ui #'doorway}]})

(deftest a-handler-answers-under-its-own-path
  (let [door (handler/handler door-at-path)
        room (handler/handler parlour-spec)]

    (testing "the page is served at the path, with or without a slash"
      (is (= 200 (:status (door {:uri "/signin"}))))
      (is (= 200 (:status (door {:uri "/signin/"})))))

    (testing "and not at the root, which belongs to the other one"
      (is (nil? (door {:uri "/"})))
      (is (= 200 (:status (room {:uri "/"})))))

    (testing "the page names its own runtime"
      (is (str/includes? (:body (door {:uri "/signin"})) "src=\"/signin/client.mjs\"")))

    (testing "which asks for its own stream and its own rpc, with the page's query string"
      (let [client (:body (door {:uri "/signin/client.mjs"}))
            rpc-js (:body (door {:uri "/signin/rpc.mjs"}))]
        (is (re-find #"EventSource\(.*\"/signin/events\".*location\.search" client))
        (is (re-find #"fetch\(.*\"/signin/rpc\".*location\.search" rpc-js))))

    (testing "and the same URL for the browser libraries as any other handler"
      (is (re-find #"\"/_buzz/squint-core\.js\?v=" (:body (door {:uri "/signin"}))))
      (is (re-find #"from '/_buzz/reagami\.mjs\?v=" (:body (door {:uri "/signin/client.mjs"}))))
      (is (= 200 (:status (door {:uri "/_buzz/squint-core.js"}))))
      (is (= 200 (:status (door {:uri "/_buzz/reagami.mjs"})))))

    (testing "and its own components, importing its own rpc module"
      (let [body (:body (door {:uri "/signin/components.mjs"}))]
        (is (str/includes? body "\"buzz.handler-test/doorway#0\": {f: "))
        (is (str/includes? body "from \"/signin/rpc.mjs\""))
        (is (not (str/includes? body "parlour")))))

    (testing "a handler with no path is unchanged"
      (is (str/includes? (:body (room {:uri "/"})) "src=\"/client.mjs\""))
      (is (re-find #"EventSource\(.*\"/events\".*location\.search" (:body (room {:uri "/client.mjs"})))))))

;; `(reply v resp)` answers with a value and adds to the http response it
;; arrives in, which is how a handler sets a cookie.
(handler/defn gate []
  (client
    [:div
     [:button {:on-click (fn [_] (server! (reply :in {:headers {"Set-Cookie" "who=alice; HttpOnly"}})))} "in"]
     [:button {:on-click (fn [_] (server! (reply :plain)))} "plain"]
     [:button {:on-click (fn [_] (server! (reply :made {:status 201})))} "made"]]))

(def ^:private gate-spec
  {:title "gate" :mounts [{:el "app" :ui #'gate}]})

(defn- rpc-raw
  "The whole response, headers and all."
  [{:keys [port session token]} handler-id]
  (let [[_ nm n] (re-matches #"([^./]+)/(\d+)" handler-id)
        island   (str "buzz.handler-test/" nm "#0")
        payload  (.getBytes (json/generate-string
                             [session (str island "|#0") (str island "/" n) []])
                            "UTF-8")]
    (with-open [sock (java.net.Socket. "127.0.0.1" (int port))]
      (.setSoTimeout sock 5000)
      (doto (.getOutputStream sock)
        (.write (.getBytes (str "POST /rpc HTTP/1.1\r\nHost: localhost\r\n"
                                "X-Buzz-RPC: 1\r\n"
                                (when token (str "Cookie: buzz-browser=" token "\r\n"))
                                "Content-Length: " (alength payload) "\r\n"
                                "Connection: close\r\n\r\n")))
        (.write payload)
        (.flush))
      (slurp (.getInputStream sock)))))

(deftest a-reply-can-add-to-its-response
  (with-connection gate-spec
    (fn [conn]

      (testing "the value still arrives as the body"
        (let [raw (rpc-raw conn "gate/0")]
          (is (str/includes? raw "\"in\""))

          (testing "and the header is on the wire"
            (is (str/includes? raw "Set-Cookie: who=alice; HttpOnly")))

          (testing "beside the ones the response already had"
            (is (str/includes? raw "Content-Type: application/json")))))

      (testing "a reply with no response is unchanged"
        (let [raw (rpc-raw conn "gate/1")]
          (is (str/includes? raw "\"plain\""))
          (is (not (str/includes? raw "Set-Cookie")))))

      (testing "anything else in the map is part of the response too"
        (is (str/includes? (rpc-raw conn "gate/2") "HTTP/1.1 201"))))))

;; The stream is the one response plain Ring cannot make, so it is the whole
;; of what an adapter provides. A fake one drives a page with no server and no
;; socket, which is also what running Buzz on another server looks like.
(handler/defn faked []
  (client
    [:p (server (observe shared-src []))]))

(def ^:private faked-spec
  {:title "faked"
   :mounts [{:el "app" :ui #'faked}]})

(defn- mounted?
  "Whether a fake stream has received its mount frame. The lane writes the
  session and mount frames after `on-open` returns, so a fake adapter awaits
  them where a socket test blocks on the read."
  [frames]
  (str/includes? (str (last @frames)) "\"mount\""))

(deftest the-stream-is-served-through-an-adapter
  (reset! shared 0)
  (let [frames  (atom [])
        opened  (atom nil)
        closed  (atom nil)
        fake    (fn [_req {:keys [status on-open on-close]}]
                  (reset! opened on-open)
                  (reset! closed on-close)
                  {:status status :body :fake-stream})
        ui      (handler/handler (assoc faked-spec :adapter fake))
        resp    (ui {:uri "/events"})
        ch      (reify stream/Channel
                  (send! [_ s] (swap! frames conj s))
                  (close! [_] nil))]

    (testing "the adapter's answer is the response"
      (is (= :fake-stream (:body resp))))

    (@opened ch)

    (testing "the session and the mount arrive as frames"
      (is (until 2000 #(= 2 (count @frames))))
      (is (str/starts-with? (first @frames) "data: [\"session\""))
      (is (str/includes? (second @frames) "\"mount\"")))

    (testing "a watched write patches through the same channel"
      (swap! shared inc)
      (is (until 2000 #(str/includes? (str (last @frames)) "\"patch\""))))

    ;; The lane clears the registry as it exits, so this is asked for rather
    ;; than assumed: a render still in flight finishes before the teardown.
    (testing "the close callback drops the connection"
      (@closed)
      (is (until 2000 #(empty? (registry-of ui)))))))

;; A second server. Capra streams through StreamableResponseBody rather than
;; a channel, so if a page runs on it unchanged the adapter seam holds. It
;; runs under babashka too, which this test also proves.
(deftest capra-serves-the-same-page
  (reset! shared 0)
  (let [run-server (requiring-resolve 'capra.server/run-server)
        adapter    @(requiring-resolve 'buzz.capra/adapter)
        port       (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
        ;; Use a short interval to fill the disconnected client's queue.
        ui         (handler/handler (assoc faked-spec :adapter adapter
                                           :render-interval-ms 5))
        server     (run-server (fn [req] (or (ui req) {:status 404 :body "no"}))
                               :port port)]
    (try
      (let [{:keys [rdr sock] :as conn} (open-events port)]
        (testing "the stream opens and mounts"
          (is (= ["mount" "faked" "app" [0]] (next-event rdr))))

        (testing "a watched write patches through capra"
          (swap! shared inc)
          (is (= ["patch" "faked" [1]] (next-event rdr))))

        (testing "the rpc endpoint is plain ring, so it just works"
          (is (= 404 (first (rpc (assoc conn :session "made-up") "nope/0" [])))))

        (testing "a disconnected client is removed while writes continue"
          (.close sock)
          ;; Allow the 256-slot queue to fill and time out after disconnect.
          (is (until 10000 #(do (swap! shared inc)
                               (empty? (registry-of ui)))))))
      (finally (.close server)))))

;; :render-interval-ms collapses a burst of writes into a few renders that
;; carry the last state. Driven through the fake adapter, so the assertions
;; are on the frames a browser would get.
(defonce ^:private pulse (atom 0))
(def ^:private pulse-src (handler/atom-source pulse))

(handler/defn coalesced-ui []
  (client
    [:p (server (observe pulse-src []))]))

(deftest render-interval-collapses-a-burst
  (reset! pulse 0)
  (let [frames (atom [])
        opened (atom nil)
        fake   (fn [_req {:keys [status on-open]}]
                 (reset! opened on-open)
                 {:status status :body :fake-stream})
        ui     (handler/handler {:title "coalesced"
                                 :render-interval-ms 25
                                 :mounts [{:el "app" :ui #'coalesced-ui}]
                                 :adapter fake})
        _      (ui {:uri "/events"})
        ch     (reify stream/Channel
                 (send! [_ s] (swap! frames conj s) true)
                 (close! [_] nil))]
    (@opened ch)
    (is (until 2000 #(mounted? frames)))

    (testing "a lone write patches promptly"
      (swap! pulse inc)
      (is (until 2000 #(str/includes? (str (last @frames)) "\"patch\""))))

    (testing "a burst collapses into a few renders and ends on the last state"
      (let [start (count @frames)]
        (dotimes [_ 100] (swap! pulse inc))
        (is (until 2000 #(str/includes? (str (last @frames)) "[101]")))
        (testing "far fewer frames than writes"
          (is (< (- (count @frames) start) 20)))))

    (testing "idle means no further frames"
      (let [n (count @frames)]
        (Thread/sleep 120)
        (is (= n (count @frames)))))))

(deftest render-interval-survives-concurrent-writers
  (reset! pulse 0)
  (let [frames (atom [])
        opened (atom nil)
        fake   (fn [_req {:keys [status on-open]}]
                 (reset! opened on-open)
                 {:status status :body :fake-stream})
        ui     (handler/handler {:title "stress"
                                 :render-interval-ms 5
                                 :mounts [{:el "app" :ui #'coalesced-ui}]
                                 :adapter fake})
        _      (ui {:uri "/events"})
        ch     (reify stream/Channel
                 (send! [_ s] (swap! frames conj s) true)
                 (close! [_] nil))]
    (@opened ch)
    (is (until 2000 #(mounted? frames)))
    (let [threads 8
          writes  500
          workers (mapv (fn [_] (future (dotimes [_ writes] (swap! pulse inc))))
                        (range threads))]
      (run! deref workers)
      (testing "the final state arrives, whatever the interleaving"
        (is (until 3000 #(str/includes? (str (last @frames))
                                        (str "[" (* threads writes) "]")))))
      (testing "far fewer frames than writes"
        (is (< (count @frames) 400))))))

;; A slot that throws must not kill the scheduler: the failed render is
;; reported and the next write renders normally.
(defonce ^:private flaky (atom 0))
(def ^:private flaky-src (handler/atom-source flaky))

(defn- explode-on-neg [n]
  (if (neg? n) (throw (ex-info "boom" {})) n))

(handler/defn flaky-ui []
  (client
    [:p (server (explode-on-neg (observe flaky-src [])))]))

(deftest render-interval-survives-a-throwing-slot
  (reset! flaky 0)
  (let [frames (atom [])
        opened (atom nil)
        fake   (fn [_req {:keys [status on-open]}]
                 (reset! opened on-open)
                 {:status status :body :fake-stream})
        ui     (handler/handler {:title "flaky"
                                 :render-interval-ms 10
                                 :mounts [{:el "app" :ui #'flaky-ui}]
                                 :adapter fake})
        _      (ui {:uri "/events"})
        ch     (reify stream/Channel
                 (send! [_ s] (swap! frames conj s) true)
                 (close! [_] nil))]
    (@opened ch)
    (is (until 2000 #(mounted? frames)))
    (testing "a write whose render throws sends nothing"
      (let [n (count @frames)]
        (reset! flaky -1)
        (Thread/sleep 100)
        (is (= n (count @frames)))))
    (testing "the scheduler survives and the next write patches"
      (reset! flaky 7)
      (is (until 2000 #(str/includes? (str (last @frames)) "[7]"))))))

;; A per-connection slot can throw for one connection while the others are
;; fine. The failure costs that connection its frame, nobody else's, and the
;; connection recovers on the next healthy render.
(defonce ^:private poisoned (atom #{}))
(defonce ^:private beat (atom 0))
(def ^:private beat-src (handler/atom-source beat))

(defn- guard [conn n]
  (if (@poisoned conn) (throw (ex-info "poisoned" {})) n))

(handler/defn isolated-ui []
  (client
    [:p (server (guard (handler/connection (request)) (observe beat-src [])))]))

(deftest a-throwing-connection-does-not-starve-the-others
  (reset! poisoned #{})
  (reset! beat 0)
  (let [opens  (atom [])
        fake   (fn [_req {:keys [status on-open]}]
                 (swap! opens conj on-open)
                 {:status status :body :fake-stream})
        ;; synchronous renders, so the assertions need no polling
        ui     (handler/handler {:title "isolated"
                                 :render-interval-ms 0
                                 :mounts [{:el "app" :ui #'isolated-ui}]
                                 :adapter fake})
        open!  (fn []
                 (ui {:uri "/events"})
                 (let [frames (atom [])
                       ch (reify stream/Channel
                            (send! [_ s] (swap! frames conj s) true)
                            (close! [_] nil))]
                   ((last @opens) ch)
                   (is (until 2000 #(mounted? frames)))
                   {:frames frames
                    :session (second (json/parse-string (subs (first @frames) 6)))}))
        one    (open!)
        two    (open!)]

    (testing "both patch while healthy"
      (swap! beat inc)
      (is (str/includes? (str (last @(:frames one))) "[1]"))
      (is (str/includes? (str (last @(:frames two))) "[1]")))

    (testing "a poisoned connection misses its frame, the other still patches"
      (swap! poisoned conj (:session two))
      (let [before (count @(:frames two))]
        (swap! beat inc)
        (is (str/includes? (str (last @(:frames one))) "[2]"))
        (is (= before (count @(:frames two))))))

    (testing "the poisoned connection recovers with the latest state"
      (reset! poisoned #{})
      (swap! beat inc)
      (is (str/includes? (str (last @(:frames one))) "[3]"))
      (is (str/includes? (str (last @(:frames two))) "[3]")))))

;; ---------------------------------------------------------------------------
;; Sources and topics
;;
(defonce ^:private ledger (atom {"alice" ["water the plants"]
                                "bob"   ["renew the domain"]}))

(def ^:private ledger-source (handler/atom-source ledger))

(defonce ^:private slot-runs (atom {}))

(defn- user-of [req] (get-in req [:headers "x-user"]))

(defn- ran! [req] (swap! slot-runs update (user-of req) (fnil inc 0)))

(handler/defn observed-notes []
  (client
    [:ul (for [n (server (do (ran! (request))
                             (observe ledger-source [(user-of (request))])))]
           [:li n])]))

(handler/defn coarse-notes []
  (client
    [:ul (for [n (server (do (ran! (request))
                             (get (observe ledger-source []) (user-of (request)))))]
           [:li n])]))

(defn- ledger-subscriptions
  "Returns the subscribed keys of `ledger-source`."
  []
  (into #{} (comp (filter #(= ledger-source (:source %))) (map :k))
        (hub/subscriptions)))

(defn- with-two
  "Serves `spec` and opens one connection as alice and one as bob, each past
  its mount frame."
  [spec f]
  (let [ui    (handler/handler spec)
        stop  (http/run-server (fn [req] (or (ui req) {:status 404 :body "no"}))
                               {:port 0})
        port  (:local-port (meta stop))
        alice (open-events port {"X-User" "alice"})
        bob   (open-events port {"X-User" "bob"})]
    (next-event (:rdr alice))
    (next-event (:rdr bob))
    (reset! slot-runs {})
    (try
      (f {:ui ui :port port :alice alice :bob bob})
      (finally
        (.close ^java.net.Socket (:sock alice))
        (.close ^java.net.Socket (:sock bob))
        (stop)))))

(deftest a-write-reaches-only-the-connections-that-observed-it
  (with-two {:mounts [{:el "app" :ui #'observed-notes}] :render-interval-ms 0}
    (fn [{:keys [alice bob]}]
      (swap! ledger update "alice" conj "call the vet")
      (testing "the connection that read the changed key is patched"
        (is (= "patch" (first (next-event (:rdr alice))))))
      (testing "the other connection is not written to"
        (is (silent? (:sock bob) (:rdr bob) 300)))
      (testing "the other connection does not render"
        (is (= {"alice" 1} @slot-runs))))))

(deftest a-coarse-key-runs-every-connection-that-reads-it
  (with-two {:mounts [{:el "app" :ui #'coarse-notes}]
             :render-interval-ms 0}
    (fn [{:keys [alice bob]}]
      (swap! ledger update "alice" conj "call the vet")
      (is (= "patch" (first (next-event (:rdr alice)))))
      (testing "bob's slot runs even though nothing of his changed"
        (is (= {"alice" 1 "bob" 1} @slot-runs)))
      (testing "unchanged values produce no patch"
        (is (silent? (:sock bob) (:rdr bob) 300))))))

(deftest invalidating-a-topic-nobody-holds-does-nothing
  (with-two {:mounts [{:el "app" :ui #'observed-notes}] :render-interval-ms 0}
    (fn [{:keys [alice bob]}]
      (hub/invalidate! [:nobody-holds-this])
      (is (silent? (:sock alice) (:rdr alice) 300))
      (is (silent? (:sock bob) (:rdr bob) 300))
      (is (= {} @slot-runs)))))

;; One subscription per key per process, however many connections read it, and
;; released once the last of them lets go.
(deftest a-source-is-subscribed-once-and-released-after-the-last-connection
  (let [grace @hub/release-grace-ms]
    (reset! hub/release-grace-ms 0)
    (try
      (with-two {:mounts [{:el "app" :ui #'observed-notes}] :render-interval-ms 0}
        (fn [_]
          (testing "one subscription per key, not per connection"
            (is (= #{["alice"] ["bob"]} (ledger-subscriptions))))))
      (testing "both connections gone, both subscriptions released"
        (is (until 3000 #(empty? (ledger-subscriptions)))))
      (finally (reset! hub/release-grace-ms grace)))))

;; Write during rendering to check that a subsequent render delivers the change.
(defonce ^:private race-state (atom {:x 0}))
(def ^:private race-source (handler/atom-source race-state))
(defonce ^:private race-armed (atom true))

(handler/defn racer []
  (client
    [:p (server (let [v (observe race-source [:x])]
                  (when (compare-and-set! race-armed true false)
                    (swap! race-state update :x inc))
                  v))]))

(deftest a-change-during-the-first-render-is-not-lost
  (reset! race-state {:x 0})
  (reset! race-armed true)
  (with-connection {:mounts [{:el "app" :ui #'racer}] :render-interval-ms 0}
    (fn [{:keys [rdr]}]
      (testing "the mount frame carries what the slot read"
        (is (= ["mount" "racer" "app" [0]] (next-event rdr))))
      (testing "the change that landed during that render still arrives"
        (is (= ["patch" "racer" [1]] (next-event rdr)))))))

;; ---------------------------------------------------------------------------
;; Which reads register
;;
(defonce ^:private ways (atom {:direct 0 :thread 0 :future 0 :lazy 0}))
(def ^:private ways-source (handler/atom-source ways))

(handler/defn reader-ways []
  (client
    [:div
     [:p (server @(future (observe ways-source [:future])))]
     [:p (server (vec (map (fn [k] (observe ways-source [k])) [:lazy])))]
     [:p (server (let [p (promise)]
                   (.start (Thread. ^Runnable
                                    (fn [] (deliver p (observe ways-source [:thread])))))
                   @p))]
     [:p (server (:direct @ways))]]))

(defn- registered-keys
  "Returns the source keys observed by connections to `ui`."
  [ui]
  (let [registry (::handler/registry (meta ui))
        index (:index (first (filter #(= registry (:registry %)) (hub/entries))))]
    (into (sorted-set)
          (comp (filter hub/source-topic?) (map (comp first :k)))
          (mapcat val (:by-session @index)))))

(deftest which-reads-register
  (reset! ways {:direct 0 :thread 0 :future 0 :lazy 0})
  (with-connection {:mounts [{:el "app" :ui #'reader-ways}] :render-interval-ms 0}
    (fn [{:keys [rdr ui]}]
      (is (= ["mount" "reader-ways" "app" [0 [0] 0 0]] (next-event rdr)))
      (testing "a future conveys the binding, and a lazy seq is realised in the render"
        (is (= #{:future :lazy} (registered-keys ui))))
      (testing "reads on a new thread do not register subscriptions"
        (is (not (contains? (registered-keys ui) :thread))))
      (testing "a read that never touches a source registers nothing"
        (is (not (contains? (registered-keys ui) :direct)))))))

(deftest a-lost-read-never-reaches-the-browser
  (reset! ways {:direct 0 :thread 0 :future 0 :lazy 0})
  (with-connection {:mounts [{:el "app" :ui #'reader-ways}] :render-interval-ms 0}
    (fn [{:keys [sock rdr]}]
      (next-event rdr)

      (testing "changes to observed keys trigger a render"
        (swap! ways update :future inc)
        (is (= ["patch" "reader-ways" [1 [0] 0 0]] (next-event rdr)))
        (swap! ways update :lazy inc)
        (is (= ["patch" "reader-ways" [1 [1] 0 0]] (next-event rdr))))

      (testing "changes to untracked keys do not trigger a render"
        (swap! ways update :thread inc)
        (is (silent? sock rdr 300))
        (swap! ways update :direct inc)
        (is (silent? sock rdr 300)))

      (testing "a later render includes values read without tracking"
        (swap! ways update :future inc)
        (is (= ["patch" "reader-ways" [2 [1] 1 1]] (next-event rdr)))))))

;; ---------------------------------------------------------------------------
;; The Source contract
;;
(defn- check-source
  "Runs the contract against `source`. `write!` puts a value at `k`."
  [label source k write!]
  (testing label
    (write! 1)
    (let [handle (atom nil)
          seen   (atom [])
          h      (source/-subscribe source k (fn [] (swap! seen conj @@handle)))]
      (reset! handle h)
      (testing "the handle holds the current value once subscribed"
        (is (= 1 @h)))

      (testing "the handle holds the new value before notify is called"
        (write! 2)
        (is (= [2] @seen))
        (is (= 2 @h)))

      (testing "a change after unsubscribe does not notify"
        (source/-unsubscribe source k h)
        (write! 3)
        (is (= [2] @seen))))

    (testing "closing one handle leaves another for the same key alone"
      (let [first-h (source/-subscribe source k (fn []))
            seen    (atom 0)
            second-h (source/-subscribe source k (fn [] (swap! seen inc)))]
        (source/-unsubscribe source k first-h)
        (write! 5)
        (is (= 1 @seen))
        (is (= 5 @second-h))
        (source/-unsubscribe source k second-h)))))

(defonce ^:private pushed (atom {}))
(defonce ^:private pushes (atom {}))

(defrecord PushSource []
  source/Source
  (-subscribe [_ k notify]
    (let [cache (atom ::none)]
      (swap! pushes assoc cache {:k k :notify notify})
      (compare-and-set! cache ::none (get @pushed k))
      cache))
  (-unsubscribe [_ _ handle]
    (swap! pushes dissoc handle)))

(defn- push! [k v]
  (swap! pushed assoc k v)
  (doseq [[cache sub] @pushes :when (= k (:k sub))]
    (reset! cache v)
    ((:notify sub))))

(deftest sources-hold-the-contract
  (let [a (atom {})]
    (check-source "atom-source" (handler/atom-source a) [:k]
                  #(swap! a assoc :k %)))
  (reset! pushed {})
  (reset! pushes {})
  (check-source "a source with no store" (->PushSource) :k #(push! :k %)))

;; ---------------------------------------------------------------------------
;; Subscription lifecycle

(defonce ^:private lease (atom {:x 0}))
(def ^:private lease-source (handler/atom-source lease))

(defn- lease-subs []
  (into #{} (comp (filter #(= lease-source (:source %))) (map :k))
        (hub/subscriptions)))

(defmacro ^:private with-grace [ms & body]
  `(let [was# @hub/release-grace-ms]
     (reset! hub/release-grace-ms ~ms)
     (try ~@body (finally (reset! hub/release-grace-ms was#)))))

(deftest a-read-outside-a-render-does-not-leak-a-subscription
  (with-grace 500
    (testing "reads outside a render release their subscriptions"
      (dotimes [i 20] (observe lease-source [(str "tok-" i)]))
      (is (= 20 (count (lease-subs))))
      (is (until 3000 #(empty? (lease-subs)))))))

(handler/defn lease-page []
  (client
    [:p (server (observe lease-source [:x]))]))

(deftest a-page-request-without-a-stream-does-not-leak-a-subscription
  (with-grace 200
    (let [ui (handler/handler {:title "lease" :mounts [{:el "app" :ui #'lease-page}]})]
      (ui {:uri "/" :headers {}})
      (is (until 3000 #(empty? (lease-subs)))))))

(deftest a-delayed-release-does-not-close-a-subscription-taken-since
  (with-grace 50
    (let [t (hub/->SourceTopic lease-source [:x])]
      (observe lease-source [:x])       ; takes it and schedules a release
      (Thread/sleep 10)
      (hub/sub-for t)                   ; takes it again, before that release runs
      (Thread/sleep 200)                ; the first release has now had its turn
      (testing "the release was scheduled for a generation that is no longer current"
        (is (contains? (hub/subscriptions) t)))
      (testing "the current handle receives updates"
        (let [handle (hub/sub-for t)]
          (swap! lease update :x inc)
          (is (= (:x @lease) @handle))))
      (observe lease-source [:x])       ; schedules one for the current generation
      (is (until 3000 #(empty? (lease-subs)))))))

(deftest keys-of-different-shapes-do-not-fight-over-one-watch
  (with-grace 500
    (let [scalar (hub/->SourceTopic lease-source :x)
          vector (hub/->SourceTopic lease-source [:x])]
      (observe lease-source :x)
      (observe lease-source [:x])
      ;; hold the handles, so the assertions do not take the subscriptions
      ;; again and keep them alive past their release
      (let [h1 (hub/sub-for scalar)
            h2 (hub/sub-for vector)]
        (swap! lease update :x inc)
        (testing "both topics saw the write"
          (is (= (:x @lease) @h1))
          (is (= (:x @lease) @h2))))
      (observe lease-source :x)
      (observe lease-source [:x])
      (is (until 3000 #(empty? (lease-subs)))))))

;; Check that concurrent writes leave the handle with the latest value.
(deftest a-handle-settles-on-the-latest-value-under-concurrent-writers
  (dotimes [_ 20]
    (let [a   (atom {:x 0})
          src (handler/atom-source a)
          h   (source/-subscribe src [:x] (fn []))
          ws  (doall (for [_ (range 4)]
                       (future (dotimes [_ 200] (swap! a update :x inc)))))]
      (doseq [w ws] @w)
      (is (= (:x @a) @h))
      (source/-unsubscribe src [:x] h))))

(deftest a-release-for-a-held-key-leaves-the-subscription-alone
  (with-grace 50
    (reset! ledger {"alice" ["water the plants"]})
    (with-two {:mounts [{:el "app" :ui #'observed-notes}] :render-interval-ms 0}
      (fn [{:keys [alice]}]
        ;; what a router or an rpc handler does: observe outside a render
        (observe ledger-source ["alice"])
        (Thread/sleep 200)                ; the release it scheduled has run
        (testing "the connection's subscription survives"
          (is (contains? (into #{} (map :k) (hub/subscriptions)) ["alice"])))
        (testing "later changes update the page"
          (swap! ledger update "alice" conj "call the vet")
          (is (= "patch" (first (next-event (:rdr alice))))))))))

(deftest a-connection-is-registered-before-its-first-frame
  (with-connection {:mounts [{:el "app" :ui #'desk}] :render-interval-ms 0}
    (fn [{:keys [ui session] :as conn}]
      (testing "the registered session accepts RPC calls"
        (is (contains? (registry-of ui) session))
        (is (= [204 ""] (rpc conn "desk/0" [])))))))

(defonce ^:private hangup (atom {:x 0}))
(def ^:private hangup-source (handler/atom-source hangup))

(handler/defn hangup-page []
  (client
    [:p (server (observe hangup-source [:x]))]))

(deftest a-write-does-not-hang-on-a-connection-that-just-went-away
  (reset! hangup {:x 0})
  (let [ui   (handler/handler {:mounts [{:el "app" :ui #'hangup-page}]
                               :render-interval-ms 0})
        stop (http/run-server (fn [req] (or (ui req) {:status 404 :body "no"}))
                              {:port 0})
        port (:local-port (meta stop))]
    (try
      (testing "closing sockets while writing never blocks the writer"
        (dotimes [_ 15]
          (let [conn (open-events port {"X-User" "alice"})]
            (next-event (:rdr conn))
            ;; the close and the write race on purpose
            (future (.close ^java.net.Socket (:sock conn)))
            (let [done (future (swap! hangup update :x inc) :written)]
              (is (= :written (deref done 4000 :timed-out)))))))
      (finally (stop)))))

(defn- captured-out
  "Calls `f` with a writer and captures output through the root binding of
  `*out*`. Returns the captured string and restores the original binding."
  [f]
  (let [sw   (java.io.StringWriter.)
        root (alter-var-root #'*out* identity)]
    (alter-var-root #'*out* (constantly sw))
    (try (f sw) (finally (alter-var-root #'*out* (constantly root))))
    (str sw)))

(defonce ^:private closed-count (atom 0))

(handler/defn plain-page []
  (client
    [:p (server (observe hangup-source [:x]))]))

(deftest a-throwing-on-close-still-finishes-the-teardown
  (reset! closed-count 0)
  (let [ui   (handler/handler {:mounts [{:el "app" :ui #'plain-page}]
                               :render-interval-ms 0
                               :on-close (fn [_]
                                           (swap! closed-count inc)
                                           (throw (ex-info "on-close blew up" {})))})
        stop (http/run-server (fn [req] (or (ui req) {:status 404 :body "no"}))
                              {:port 0})
        port (:local-port (meta stop))
        ;; Keep capturing until the close failure has been logged.
        out  (captured-out
              (fn [sw]
                (let [conn (open-events port {"X-User" "alice"})]
                  (next-event (:rdr conn))
                  (.close ^java.net.Socket (:sock conn))
                  (is (until 3000 #(str/includes? (str sw) "on-close blew up"))))))]
    (try
      (testing "the hook ran and the connection is gone anyway"
        (is (= 1 @closed-count))
        (is (empty? (registry-of ui))))
      (testing "the close failure is logged"
        (is (str/includes? out "on-close blew up")))
      (finally (stop)))))

(handler/defn notepad []
  (client
    (let [text (local-state "first words")]
      [:p @text])))

(deftest the-first-paint-shows-a-locals-initial-value
  (let [ui (handler/handler {:title "notepad" :mounts [{:el "app" :ui #'notepad}]})
        body (:body (ui {:uri "/"}))]
    (is (str/includes? body "<p>first words</p>"))))

;; The server part of a component runs per connection, so a handler made there
;; keeps what that connection's render saw.
(def ^:private signed (atom []))
(def ^:private signed-src (handler/atom-source signed))

(handler/defn guestbook []
  (let [who (get-in (request) [:headers "x-user"] "nobody")]
    [:main
     [:h1 "guests " (count (observe signed-src []))]
     (client
       [:button {:on-click (fn [_] (server! (swap! signed conj who)))} "sign as " who])]))

(def ^:private guestbook-spec
  {:title "guestbook" :mounts [{:el "app" :ui #'guestbook}]})

(deftest a-handler-keeps-the-server-locals-of-its-connection
  (reset! signed [])
  (with-connection guestbook-spec
    (fn [{:keys [rdr port] :as alice}]
      (testing "the tree is server Hiccup with the island marked in it"
        (is (= ["mount" "app"
                ["main" ["h1" "guests " 0]
                 ["buzz/island" "buzz.handler-test/guestbook#0" "#0" ["alice"]]]]
               (next-frame rdr))))

      (let [bob (open-events port {"X-User" "bob"})]
        (try
          (next-frame (:rdr bob))

          (testing "a handler runs the closure of its own connection"
            (is (= 204 (first (rpc bob "guestbook/0" []))))
            (is (= ["bob"] @signed)))

          (testing "a change in the server part is a patch of the tree"
            (is (= ["patch" "app"
                    ["main" ["h1" "guests " 1]
                     ["buzz/island" "buzz.handler-test/guestbook#0" "#0" ["alice"]]]]
                   (next-frame rdr))))

          (testing "the same handler id runs another closure for another connection"
            (is (= 204 (first (rpc alice "guestbook/0" []))))
            (is (= ["bob" "alice"] @signed)))

          (finally (.close (:sock bob))))))))

(def ^:private open-items (atom [1 2]))
(def ^:private open-items-src (handler/atom-source open-items))

(handler/defn checklist []
  [:ul (for [id (observe open-items-src [])]
         ^{:key id}
         (client [:li {:on-click (fn [_] (server! (swap! open-items (fn [v] (vec (remove #{id} v))))))}
                  id]))])

(def ^:private checklist-spec
  {:title "checklist" :mounts [{:el "app" :ui #'checklist}]})

(defn- keyed-rpc
  "One POST to /rpc for handler 0 of the checklist island with key `k`."
  [conn k]
  (let [island "buzz.handler-test/checklist#0"]
    (rpc conn nil [] [(str island "|k" k) (str island "/0")])))

(deftest a-keyed-island-answers-for-its-own-item
  (reset! open-items [1 2])
  (with-connection checklist-spec
    (fn [{:keys [rdr] :as conn}]
      (next-frame rdr)

      (testing "the key picks the closure"
        (is (= 204 (first (keyed-rpc conn 2))))
        (is (= [1] @open-items)))

      (testing "an instance that left the tree has no handler"
        (next-frame rdr)
        (is (= 404 (first (keyed-rpc conn 2))))
        (is (= [1] @open-items))))))

(def ^:private show-extra (atom false))
(def ^:private show-extra-src (handler/atom-source show-extra))

(handler/defn sometimes []
  [:div (when (observe show-extra-src [])
          (client [:p.extra "late"]))])

(def ^:private sometimes-spec
  {:title "sometimes" :mounts [{:el "app" :ui #'sometimes}]})

(deftest the-module-holds-the-islands-the-page-has-made
  (reset! show-extra false)
  (with-connection sometimes-spec
    (fn [{:keys [rdr ui]}]
      (next-frame rdr)

      (testing "an island not made yet is left out"
        (is (not (str/includes? (:body (ui {:uri "/components.mjs"})) "sometimes#0"))))

      (testing "and is served once a render made it"
        (reset! show-extra true)
        (next-frame rdr)
        (is (str/includes? (:body (ui {:uri "/components.mjs"})) "sometimes#0"))))))
