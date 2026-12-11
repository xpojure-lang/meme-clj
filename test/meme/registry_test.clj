(ns meme.registry-test
  "End-to-end tests for lang command maps, EDN loading, and user
   lang registration."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [meme.registry :as registry]
            [meme.test-registry :as test-registry]
            ;; Explicit requires trigger built-in self-registration so
            ;; the reserved-extension guard sees every built-in's extensions.
            [m1clj-lang.api]
            [m2clj-lang.api]
            [clj-lang.api]
            [m1clj-lang.run :as run]))

(def all-langs
  (into {} (map (fn [n] [n (registry/resolve-lang n)])
                [:m1clj])))

(defn- tmp-file
  "Create a uniquely-named temp file with the given extension. Auto-deleted on JVM exit."
  [prefix ext]
  (let [f (java.io.File/createTempFile prefix ext)]
    (.deleteOnExit f)
    (str f)))

(use-fixtures :each (fn [f] (test-registry/clear-user-langs!) (f) (test-registry/clear-user-langs!)))

(defn- registry-resolver
  "Test-side glue matching what the CLI wires: :lang opt wins, extension falls
   through to the registry. Used to exercise run-file's injected dispatch hook."
  [path opts]
  (let [explicit (:lang opts)]
    (if explicit
      (:run (registry/resolve-lang explicit))
      (when-let [[_n l] (registry/resolve-by-extension path)]
        (:run l)))))

;; ============================================================
;; Every built-in lang has the expected shape
;; ============================================================

(deftest all-langs-have-to-clj
  (doseq [[lang-name l] all-langs]
    (testing (str lang-name " has :to-clj")
      (is (fn? (:to-clj l))))))

(deftest all-langs-have-to-m1clj
  (doseq [[lang-name l] all-langs]
    (testing (str lang-name " has :to-m1clj")
      (is (fn? (:to-m1clj l))))))

(deftest all-langs-have-format
  (doseq [[lang-name l] all-langs]
    (testing (str lang-name " has :format")
      (is (fn? (:format l))))))

(deftest all-langs-have-run
  (doseq [[lang-name l] all-langs]
    (testing (str lang-name " has :run")
      (is (fn? (:run l))))))

;; ============================================================
;; Every lang's commands work end-to-end
;; ============================================================

(deftest all-langs-run
  (doseq [[lang-name l] all-langs
          :when (:run l)]
    (testing (str lang-name " :run")
      (is (= 42 ((:run l) "+(21 21)" {}))))))

(deftest all-langs-format
  (doseq [[lang-name l] all-langs
          :when (:format l)]
    (testing (str lang-name " :format")
      (is (= "def( x 42)" ((:format l) "def( x 42)" {}))))))

(deftest all-langs-to-clj
  (doseq [[lang-name l] all-langs
          :when (:to-clj l)]
    (testing (str lang-name " :to-clj")
      (is (= "(f x y)" ((:to-clj l) "f(x y)"))))))

(deftest all-langs-to-m1clj
  (doseq [[lang-name l] all-langs
          :when (:to-m1clj l)]
    (testing (str lang-name " :to-m1clj")
      (is (= "f(x y)" ((:to-m1clj l) "(f x y)"))))))

;; ============================================================
;; check-support
;; ============================================================

(deftest check-support-passes-for-all
  (doseq [[lang-name l] all-langs
          cmd (filter keyword? (keys l))]
    (registry/check-support l lang-name cmd)))

(deftest check-support-passes-for-repl
  (testing "meme supports :repl"
    (is (registry/supports? (:m1clj all-langs) :repl))))

;; ============================================================
;; All langs agree on basic to-clj output
;; ============================================================

(deftest all-langs-agree-on-to-clj
  (doseq [src ["f(x y)" "+(1 2)" "def( x 42)" "[1 2 3]"]]
    (let [results (into {} (map (fn [[n l]] [n ((:to-clj l) src)]) all-langs))
          first-result (val (first results))]
      (doseq [[lang-name result] results]
        (is (= first-result result)
            (str lang-name " diverges on: " src))))))

;; ============================================================
;; EDN lang loading
;; ============================================================

(deftest load-edn-lang
  (testing "EDN lang file loads and :run resolves to a fn"
    (let [core-path (tmp-file "test-edn-core" ".m1clj")
          edn-path  (tmp-file "test-edn-lang" ".edn")]
      (spit core-path "; empty prelude")
      (spit edn-path (str "{:extension \".myl\"\n"
                          " :run \"" core-path "\"\n"
                          " :format :m1clj}"))
      (let [l (registry/load-edn edn-path)]
        (is (fn? (:run l)))
        (is (= [".myl"] (:extensions l)))))))

(deftest load-edn-format-delegates
  (testing ":format :m1clj in EDN resolves to built-in format"
    (let [core-path (tmp-file "test-edn-core" ".m1clj")
          edn-path  (tmp-file "test-edn-lang" ".edn")]
      (spit core-path "; empty prelude")
      (spit edn-path (str "{:extension \".myl\"\n"
                          " :run \"" core-path "\"\n"
                          " :format :m1clj}"))
      (let [l (registry/load-edn edn-path)]
        (is (= "def( x 42)" ((:format l) "def( x 42)" {})))))))

(deftest load-edn-run-evals-core-then-user
  (testing "EDN :run evals core.m1clj before user source"
    (let [core-path (tmp-file "test-edn-core" ".m1clj")
          edn-path (tmp-file "test-edn-lang" ".edn")]
      (spit core-path "defn(double [x] *(2 x))")
      (spit edn-path (str "{:run \"" core-path "\"}"))
      (let [l (registry/load-edn edn-path)]
        (is (= 84 ((:run l) "double(42)" {})))))))

;; ============================================================
;; User lang registration (migrated from registry_test)
;; ============================================================

(deftest register-and-resolve-by-extension
  (testing "register a user lang and resolve from extension"
    (registry/register! :test-lang {:extension ".tstl"
                           :run 'm1clj-lang.run/run-string})
    (let [[name _lang] (registry/resolve-by-extension "app.tstl")]
      (is (= :test-lang name)))
    (let [[meme-name _] (registry/resolve-by-extension "app.meme")]
      (is (= :m1clj meme-name) "built-in m1clj resolves by extension"))
    (let [[clj-name _] (registry/resolve-by-extension "app.clj")]
      (is (= :clj clj-name) "built-in :clj resolves by extension")))
  (testing "registered-langs returns names"
    (is (contains? (set (registry/registered-langs)) :test-lang)))
  (testing "resolve-lang finds user langs"
    (is (map? (registry/resolve-lang :test-lang)))))

;; P7-R6. The prelude ran with the SCRIPT's options. D-10 made one of them
;; say whether a reader conditional may be read, and that is a fact about a
;; file: a `.m1clj` prelude read its `#?` whenever the script was `.cljc`-hosted.
(deftest a-prelude-is-read-as-the-file-it-is
  (let [prelude (tmp-file "p7r6-prelude" ".m1clj")
        handler (get @@#'registry/string-handlers :run)]
    (spit prelude "def(p7r6 #?(:clj 1 :default 2))")
    (is (re-find #"Conditional read not allowed"
                 (try ((handler prelude) "42" {:read-cond :allow :file "/x/s.m1cljc" :source-name "s.m1cljc"})
                      "it was read"
                      (catch Exception e (str (ex-message e) " / " (some-> e ex-cause ex-message))))))
    (let [cljc-prelude (tmp-file "p7r6-prelude" ".m1cljc")]
      (spit cljc-prelude "def(p7r6c #?(:clj 1 :default 2))")
      (is (= 42 ((handler cljc-prelude) "42" {})) "and a .m1cljc prelude reads its own"))))

(deftest register-with-prelude-file
  (testing "registered lang auto-loads prelude from extension via run-file"
    (let [core-path (tmp-file "test-prelude-core" ".m1clj")]
      (spit core-path "defn(double [x] *(2 x))")
      (registry/register! :myl {:extension ".myl"
                                :run core-path})
      (let [f (tmp-file "test-lang-dispatch" ".myl")]
        (spit f "double(21)")
        (is (= 42 (run/run-file f {:resolve-lang-for-path registry-resolver})))))))

(deftest register-with-pre-resolved-fn
  (testing "register! accepts pre-resolved functions"
    (registry/register! :mini {:extension ".mini"
                           :run (fn [source opts]
                                  (let [run-string @(resolve 'm1clj-lang.run/run-string)]
                                    (run-string "defn(greet [n] str(\"Hi \" n))" opts)
                                    (run-string source opts)))})
    (let [f (tmp-file "test-mini" ".mini")]
      (spit f "greet(\"world\")")
      (is (= "Hi world" (run/run-file f {:resolve-lang-for-path registry-resolver}))))))

(deftest run-with-explicit-lang
  (testing ":lang opt overrides extension detection"
    (let [core-path (tmp-file "test-explicit-core" ".m1clj")]
      (spit core-path "; empty prelude")
      (registry/register! :myl {:extension ".myl" :run core-path})
      ;; Run a .m1clj file AS :myl (explicit lang, mismatched extension)
      (let [f (tmp-file "test-explicit" ".m1clj")]
        (spit f "+(21 21)")
        (is (= 42 (run/run-file f {:lang :myl
                                   :resolve-lang-for-path registry-resolver})))))))

(deftest run-with-unregistered-lang-throws
  (testing ":lang with an unregistered name throws"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Unknown lang"
                          (run/run-file "/tmp/test.m1clj"
                            {:lang :nonexistent
                             :resolve-lang-for-path registry-resolver})))))

(deftest clear-user-langs-works
  (testing "clear-user-langs! empties user registry"
    (registry/register! :test {:extension ".tst"})
    (is (seq (registry/registered-langs)))
    (test-registry/clear-user-langs!)
    (is (empty? (registry/registered-langs)))))

;; ---------------------------------------------------------------------------
;; RT2-M14: register! should reject built-in lang name overrides.
;; ---------------------------------------------------------------------------

(deftest register-builtin-override-rejected
  (testing ":m1clj override is rejected"
    (is (thrown-with-msg? Exception #"(?i)cannot override"
                          (registry/register! :m1clj {:to-clj identity}))))
  (testing "custom name still works"
    (registry/register! :my-custom-lang {:to-clj identity})
    (test-registry/clear-user-langs!)))

;; ---------------------------------------------------------------------------
;; W40, replacing RT2-H5's guard. An EDN lang's relative paths resolved
;; against the working directory, so `--lang lang/x.edn` found its prelude
;; only when run from the right place; and a path holding `..` was refused,
;; which looked like a sandbox and was none — the same EDN names any symbol
;; for `requiring-resolve`, so loading it runs code. Paths now resolve
;; against the EDN file's directory, `..` included.
;; ---------------------------------------------------------------------------

(deftest an-edn-langs-paths-resolve-against-its-file
  (let [root (doto (java.io.File/createTempFile "w40" "") (.delete) (.mkdirs))
        lang-dir (doto (java.io.File. root "lang") (.mkdirs))
        shared (doto (java.io.File. root "shared") (.mkdirs))]
    (try
      (spit (java.io.File. lang-dir "prelude.m1clj") "def(w40-a 40)")
      (spit (java.io.File. shared "prelude.m1clj") "def(w40-b 2)")
      (testing "a relative prelude is found next to the EDN file"
        (let [edn (java.io.File. lang-dir "here.edn")]
          (spit edn "{:extension \".w40a\" :run \"prelude.m1clj\"}")
          (is (= 41 ((:run (registry/load-edn (str edn))) "inc(w40-a)" {})))))
      (testing "and `..` is a path like any other"
        (let [edn (java.io.File. lang-dir "up.edn")]
          (spit edn "{:extension \".w40b\" :run \"../shared/prelude.m1clj\"}")
          (is (= 3 ((:run (registry/load-edn (str edn))) "inc(w40-b)" {})))))
      (finally
        (doseq [f (reverse (file-seq root))] (.delete ^java.io.File f))))))

;; ---------------------------------------------------------------------------
;; Multi-extension support
;; ---------------------------------------------------------------------------

(deftest multi-extension-registration
  (testing ":extensions vector — both extensions resolve"
    (registry/register! :multi {:extensions [".aa" ".bb"]
                                :run 'm1clj-lang.run/run-string})
    (let [[n _] (registry/resolve-by-extension "app.aa")]
      (is (= :multi n)))
    (let [[n _] (registry/resolve-by-extension "app.bb")]
      (is (= :multi n)))
    (is (nil? (registry/resolve-by-extension "app.cc"))))

  (testing ":extension string normalizes to :extensions vector"
    (let [l (registry/resolve-lang :multi)]
      (is (vector? (:extensions l)))
      (is (= [".aa" ".bb"] (:extensions l)))
      (is (nil? (:extension l)) ":extension key removed after normalization")))

  (testing "mixed :extension + :extensions merged"
    (registry/register! :mixed {:extension ".xx"
                                :extensions [".yy" ".zz"]
                                :run 'm1clj-lang.run/run-string})
    (is (= [".xx" ".yy" ".zz"] (:extensions (registry/resolve-lang :mixed))))
    (is (some? (registry/resolve-by-extension "app.xx")))
    (is (some? (registry/resolve-by-extension "app.zz")))))

(deftest builtin-m1clj-extensions-resolve
  (testing ".m1clj resolves to :m1clj"
    (is (= :m1clj (first (registry/resolve-by-extension "app.m1clj")))))
  (testing ".m1cljc resolves to :m1clj"
    (is (= :m1clj (first (registry/resolve-by-extension "app.m1cljc")))))
  (testing ".m1cljj resolves to :m1clj"
    (is (= :m1clj (first (registry/resolve-by-extension "app.m1cljj")))))
  (testing ".m1cljs resolves to :m1clj"
    (is (= :m1clj (first (registry/resolve-by-extension "app.m1cljs")))))
  (testing "back-compat: deprecated .meme/.memec/.memej/.memejs still resolve to :m1clj"
    (is (= :m1clj (first (registry/resolve-by-extension "app.meme"))))
    (is (= :m1clj (first (registry/resolve-by-extension "app.memec"))))
    (is (= :m1clj (first (registry/resolve-by-extension "app.memej"))))
    (is (= :m1clj (first (registry/resolve-by-extension "app.memejs")))))
  (testing "unknown extension returns nil"
    (is (nil? (registry/resolve-by-extension "app.txt")))))

;; ---------------------------------------------------------------------------
;; C2: Concurrent register! with conflicting extensions — atomic conflict check
;; ---------------------------------------------------------------------------

(deftest concurrent-register-conflict-detection
  (testing "concurrent registrations with same extension — at most one succeeds"
    (let [results (atom [])
          barrier (java.util.concurrent.CyclicBarrier. 2)
          futures (mapv (fn [i]
                          (future
                            (.await barrier)
                            (try
                              (registry/register! (keyword (str "conc" i))
                                                  {:extension ".conflict-test"
                                                   :run 'm1clj-lang.run/run-string})
                              (swap! results conj [:ok i])
                              (catch Exception _
                                (swap! results conj [:error i])))))
                        (range 2))]
      (run! deref futures)
      (let [ok-count (count (filter #(= :ok (first %)) @results))
            error-count (count (filter #(= :error (first %)) @results))]
        (is (<= ok-count 1) "at most one registration should succeed")
        (is (= 2 (+ ok-count error-count)) "both threads should complete")))))

(deftest multi-extension-conflict-detection
  (testing "conflict when new extension overlaps existing extensions vector"
    (registry/register! :owner {:extensions [".p" ".q"]
                                :run 'm1clj-lang.run/run-string})
    (is (thrown-with-msg? Exception #"already claimed"
                          (registry/register! :thief {:extension ".q"
                                                      :run 'm1clj-lang.run/run-string})))))

;; ---------------------------------------------------------------------------
;; Scar tissue: register! used to perform validation inside swap!. Under CAS
;; retries, that meant conflict checks could re-run redundantly. The observable
;; guarantee is that after a failing validation, the registry state is exactly
;; its pre-call state (no partial write, no stray entry for the failing name).
;; ---------------------------------------------------------------------------

(deftest register-failure-leaves-registry-unchanged
  (testing "builtin override throws and does not insert the new name"
    (is (thrown? Exception (registry/register! :m1clj {:to-clj identity})))
    ;; Mclj's builtin entry is still there, unaltered — :m1clj's lang-map has
    ;; :to-clj from the real api, not our identity function.
    (is (not= identity (:to-clj (registry/resolve-lang :m1clj)))))
  (testing "extension conflict throws and does not insert the new name"
    (registry/register! :holder {:extension ".reg-scar"
                                 :run 'm1clj-lang.run/run-string})
    (is (thrown? Exception (registry/register! :intruder {:extension ".reg-scar"
                                                          :run 'm1clj-lang.run/run-string})))
    (is (not (contains? (registry/available-langs) :intruder))
        "failing registration must not leak a partial entry"))
  (testing "every built-in extension is reserved against user registration"
    (doseq [ext [".m1clj" ".meme" ".m2clj" ".clj"]]
      (let [user-name (keyword (str "sneaky" ext))]
        (is (thrown? Exception
                     (registry/register! user-name {:extension ext
                                                    :run 'm1clj-lang.run/run-string}))
            (str ext " must be reserved"))
        (is (not (contains? (registry/available-langs) user-name))
            (str "rejected " ext " registration must not leak a partial entry"))))))

;; ============================================================
;; register-string-handler! is idempotent (first-wins)
;; ============================================================

(deftest register-string-handler-is-first-wins
  (testing "second registration for the same command is a no-op"
    ;; Use a fresh command keyword so we don't collide with :run installed
    ;; by m1clj/m2clj at ns load. We can't unregister a handler (the
    ;; string-handlers atom is private), so the test asserts behavior via
    ;; an EDN config that consults the slot.
    (let [first-handler  (fn [s] (fn [_source _opts] [:first s]))
          second-handler (fn [s] (fn [_source _opts] [:second s]))]
      (registry/register-string-handler! ::scar-cmd first-handler)
      (registry/register-string-handler! ::scar-cmd second-handler)
      (let [resolved (registry/register! :scar-lang {:extension  ".scar"
                                                     ::scar-cmd  "marker"})
            f        (get resolved ::scar-cmd)]
        (is (= [:first "marker"] (f "src" {}))
            "first-registered handler must win over later registrations")))))

;; The extension table (H8/M21, 2026-09-26 review): a user lang names the host
;; extension of each of its extensions the same way a built-in does, and the
;; output paths derive from it.
(deftest user-lang-host-extensions
  (registry/register! :hostx {:extension "hx"
                              :extensions ["hxc" "hxs"]
                              :host-extensions {"hxc" "cljc" ".hxs" ".cljs"}
                              :to-clj identity})
  (let [l (registry/resolve-lang :hostx)]
    (testing "keys and values are dot-prefixed, like :extensions"
      (is (= {".hxc" ".cljc" ".hxs" ".cljs"} (:host-extensions l))))
    (testing "an extension not listed compiles to .clj"
      (is (= ".clj" (registry/host-extension l ".hx"))))
    (testing "both directions"
      (is (= "a/b.cljc" (registry/host-path l "a/b.hxc")))
      (is (= "a/b.clj"  (registry/host-path l "a/b.hx")))
      (is (nil? (registry/host-path l "a/b.m1clj")) "not this lang's extension")
      (is (= "a/b.hxs"  (registry/guest-path l "a/b.cljs"))))
    (testing "it is metadata, not a command"
      (is (not (some #{:host-extensions} (registry/command-keys l)))))))

;; ---------------------------------------------------------------------------
;; W45: `register-builtin!` checked nothing, so registration depended on
;; order. A user lang registered before a built-in's api loaded claimed the
;; built-in's extension, `register!`'s guard passed because the built-in was
;; not there yet, and the built-in then registered beside it. Two langs held
;; `.m1clj`, and extension lookup went to whichever came first: the user
;; lang's. Registering an extension another lang holds throws now, naming
;; both, in either order.
;; ---------------------------------------------------------------------------

(def ^:private registry-atom @#'registry/registry)

(deftest an-extension-another-lang-holds-cannot-be-registered
  (let [saved @registry-atom
        m1clj (get saved :m1clj)]
    (try
      (swap! registry-atom dissoc :m1clj)
      (registry/register! :early {:extensions [".m1clj"] :to-clj (fn [s _] s)})
      (let [e (try (registry/register-builtin! :m1clj m1clj) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e) "the built-in registered beside the user lang")
        (when e
          (is (re-find #":m1clj" (ex-message e)) (ex-message e))
          (is (re-find #":early" (ex-message e)) (ex-message e))
          (is (= ".m1clj" (:extension (ex-data e))))))
      (is (= :early (first (registry/resolve-by-extension "a.m1clj")))
          "a refused registration changes nothing")
      (finally (reset! registry-atom saved)))))

(deftest a-built-in-registers-again-under-its-own-name
  ;; Reloading a guest's api ns registers it again; its own extensions are
  ;; no collision.
  (let [saved @registry-atom]
    (try
      (registry/register-builtin! :m1clj (get saved :m1clj))
      (is (= :m1clj (first (registry/resolve-by-extension "a.m1clj"))))
      (finally (reset! registry-atom saved)))))

;; ---------------------------------------------------------------------------
;; W39: the string `:run` handler is global and the first guest to load
;; installs it, so with m1clj loaded first an m2clj prelude, and the source
;; run after it, were read as m1clj: `(1 2)` was refused. The handler now
;; runs both through the lang the prelude's extension names.
;; ---------------------------------------------------------------------------

(deftest a-prelude-is-run-by-the-lang-its-extension-names
  (let [handler (get @@#'registry/string-handlers :run)]
    (testing "an m2clj prelude and its source are read as m2clj"
      (let [prelude (tmp-file "w39-prelude" ".m2clj")]
        (spit prelude "def(w39-xs (1 2))")
        (is (= 4 ((handler prelude) "+(count(w39-xs) count((3 4)))" {})))))
    (testing "an m1clj prelude is still read as m1clj"
      (let [prelude (tmp-file "w39-prelude" ".m1clj")]
        (spit prelude "def(w39-y 2)")
        (is (= 3 ((handler prelude) "inc(w39-y)" {})))))
    (testing "a prelude no lang runs is refused, by name"
      (let [prelude (tmp-file "w39-prelude" ".txt")]
        (spit prelude "x")
        (let [msg (try (handler prelude) nil
                       (catch clojure.lang.ExceptionInfo e (ex-message e)))]
          (is (some? msg))
          (is (str/includes? (str msg) (str prelude)) msg))))
    ;; Phase D review 6. A prelude in the extension of the lang it defines
    ;; is one no lang claims yet: the lang is registered after its prelude
    ;; is resolved. The old handler ran it as m1clj; the refusal now says
    ;; which extensions a prelude may have.
    (testing "the refusal names the extensions a prelude may have"
      (let [d (doto (java.io.File/createTempFile "d6-lang" "") (.delete) (.mkdirs))
            edn (java.io.File. d "mine.edn")]
        (try
          (spit (java.io.File. d "prelude.mylang") "def(d6 1)")
          (spit edn (pr-str {:extension ".mylang" :run "prelude.mylang"}))
          (let [msg (try (registry/load-edn (str edn)) nil
                         (catch Exception e (ex-message e)))]
            (is (str/includes? (str msg) "prelude.mylang") msg)
            (is (str/includes? (str msg) ".m1clj") msg)
            (is (str/includes? (str msg) ".m2clj") msg))
          (finally (doseq [f (reverse (file-seq d))] (.delete ^java.io.File f))))))))
