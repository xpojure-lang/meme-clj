(ns meme.tools.run-test
  "Tests for meme.tools.run — the generic, language-agnostic eval pipeline.

   The meme-specific wrapper is tested in m1clj-lang.run-test. These tests
   exercise the generic layer directly, covering :pre conditions, eval-fn
   exception propagation, prelude ordering, the split-units/prepare-unit loop,
   and run-file dispatch via resolve-run-fn."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [meme.tools.host :as host]
            [meme.tools.run :as trun]))

;; ---------------------------------------------------------------------------
;; Minimal stand-in parser and expander
;; ---------------------------------------------------------------------------

(defn- stub-run-fn
  "Pretend-parser: returns one form per line, each form being a symbol
   built from the (trimmed) line. Empty lines produce no form."
  [src _opts]
  {:forms (->> (str/split-lines src)
               (map str/trim)
               (remove empty?)
               (mapv symbol))})

(defn- identity-expand [forms _opts] forms)

(def ^:private base-opts
  "The legacy single-operation shape: one :run-fn over the whole source."
  {:run-fn stub-run-fn
   :expand-forms identity-expand})

(defn- stub-split-units
  "Pretend-splitter: one unit per non-blank line, as raw text."
  [src _opts]
  (->> (str/split-lines src)
       (map str/trim)
       (remove empty?)
       vec))

(defn- stub-prepare-unit
  "Pretend-preparer: one form per unit, the symbol named by the unit."
  [unit _opts]
  [(symbol unit)])

(def ^:private pair-opts
  "The two-operation shape: split once, prepare inside the loop."
  {:split-units stub-split-units
   :prepare-unit stub-prepare-unit
   :expand-forms identity-expand})

;; ---------------------------------------------------------------------------
;; :pre condition failures
;; ---------------------------------------------------------------------------

(deftest run-string-requires-string-source
  (testing "non-string source trips :pre"
    (is (thrown? AssertionError (trun/run-string 42 base-opts)))
    (is (thrown? AssertionError (trun/run-string nil base-opts)))))

(deftest run-string-requires-run-fn
  (testing "missing :run-fn trips :pre"
    (is (thrown? AssertionError
                 (trun/run-string "a" (dissoc base-opts :run-fn))))))

(deftest run-string-requires-expand-fn
  (testing "missing :expand-forms trips :pre"
    (is (thrown? AssertionError
                 (trun/run-string "a" (dissoc base-opts :expand-forms))))))

;; ---------------------------------------------------------------------------
;; eval-fn: exception propagation and ordering
;; ---------------------------------------------------------------------------

(deftest eval-fn-exception-propagates
  (testing "an exception from :eval is surfaced, not swallowed"
    (let [boom (fn [_] (throw (ex-info "boom" {:from :eval-fn})))
          e (try (trun/run-string "a" (assoc base-opts :eval boom)) nil
                 (catch Throwable e e))]
      (if (host/fact :compiler-exception?)
        ;; As `Compiler.load` surfaces it (D-9): wrapped, phase `:execution`.
        (do (is (instance? clojure.lang.Compiler$CompilerException e))
            (is (= :execution (:clojure.error/phase (ex-data e))))
            (is (= "boom" (ex-message (ex-cause e))))
            (is (= {:from :eval-fn} (ex-data (ex-cause e)))))
        ;; A host whose loads wrap nothing the toolkit can build: as raised.
        (is (= {:from :eval-fn} (ex-data e)))))))

(deftest eval-fn-throw-mid-sequence-halts-remaining
  (testing "when :eval throws on form N, forms after N are not evaluated"
    (let [seen (atom [])
          eval-fn (fn [form]
                    (if (= form 'boom)
                      (throw (ex-info "stop" {}))
                      (do (swap! seen conj form) form)))]
      (is (thrown? Exception
                   (trun/run-string "a\nboom\nc"
                                    (assoc base-opts :eval eval-fn))))
      ;; `a` was evaluated; `c` was not.
      (is (= ['a] @seen)))))

;; ---------------------------------------------------------------------------
;; Prelude evaluation
;; ---------------------------------------------------------------------------

(deftest prelude-evaluated-before-user-forms
  (testing "prelude forms run first, in order, before any user form"
    (let [seen (atom [])
          eval-fn (fn [form] (swap! seen conj form) nil)]
      (trun/run-string "u1\nu2"
                       (assoc base-opts
                              :eval eval-fn
                              :prelude ['p1 'p2]))
      (is (= ['p1 'p2 'u1 'u2] @seen)))))

(deftest prelude-passed-through-expand-forms
  (testing "prelude is expanded via :expand-forms just like user forms"
    (let [expand-calls (atom [])
          expand-fn (fn [forms _opts]
                      (swap! expand-calls conj (vec forms))
                      forms)]
      (trun/run-string "u1"
                       (assoc base-opts
                              :expand-forms expand-fn
                              :eval (constantly nil)
                              :prelude ['p1]))
      ;; Expand is called for the prelude; user forms flow through run-fn
      ;; (which the stub doesn't expand). The point is that the prelude
      ;; passes through the expander.
      (is (some #{['p1]} @expand-calls)))))

;; ---------------------------------------------------------------------------
;; Return value
;; ---------------------------------------------------------------------------

(deftest run-string-returns-last-eval-result
  (is (= :third
         (trun/run-string "a\nb\nc"
                          (assoc base-opts
                                 :eval (fn [form]
                                         (case form
                                           a :first
                                           b :second
                                           c :third)))))))

(deftest run-string-empty-source-returns-nil
  (is (nil? (trun/run-string "" base-opts))))

;; ---------------------------------------------------------------------------
;; run-file dispatch
;; ---------------------------------------------------------------------------

(deftest run-file-dispatches-via-resolve-run-fn
  (testing "when resolve-run-fn returns a lang-run, that is called with (src opts)"
    (let [tmp (doto (java.io.File/createTempFile "run-file-dispatch" ".txt")
                (.deleteOnExit))
          _ (spit tmp "hello\n")
          lang-called? (atom false)
          lang-run (fn [src _opts]
                     (reset! lang-called? true)
                     (is (= "hello\n" src))
                     :lang-result)
          resolve-run-fn (fn [path _opts]
                           (is (= (.getAbsolutePath tmp) path))
                           lang-run)]
      (is (= :lang-result
             (trun/run-file (.getAbsolutePath tmp) base-opts resolve-run-fn)))
      (is @lang-called?))))

(deftest run-file-falls-back-to-run-string
  (testing "when resolve-run-fn returns nil, falls back to the generic run-string pipeline"
    (let [tmp (doto (java.io.File/createTempFile "run-file-fallback" ".txt")
                (.deleteOnExit))
          _ (spit tmp "alpha\n")
          seen (atom [])
          opts (assoc base-opts :eval (fn [form] (swap! seen conj form) form))]
      (trun/run-file (.getAbsolutePath tmp) opts (constantly nil))
      (is (= ['alpha] @seen)))))

(deftest run-file-without-resolve-run-fn-uses-run-string
  (testing "the 2-arity run-file delegates straight to run-string"
    (let [tmp (doto (java.io.File/createTempFile "run-file-2arity" ".txt")
                (.deleteOnExit))
          _ (spit tmp "beta\n")
          seen (atom [])
          opts (assoc base-opts :eval (fn [form] (swap! seen conj form) form))]
      (trun/run-file (.getAbsolutePath tmp) opts)
      (is (= ['beta] @seen)))))

(deftest run-file-missing-file-throws
  (testing "a path that does not exist surfaces the slurp IOException"
    (is (thrown? java.io.FileNotFoundException
                 (trun/run-file "/nonexistent/path/to/nothing.txt" base-opts)))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F10, RC1a): the eval pipeline must not leak *ns* to the caller.
;;
;; Nothing bound *ns*, so a file's own `ns` form escaped: after `run-file` the
;; CALLER's *ns* pointed at the file's namespace, and every later unqualified
;; resolve in the caller resolved there. `bb meme run` exited 1 after any `ns`
;; form for the same reason. The frame goes around the prelude and the eval
;; loop; `slurp` stays outside it so a missing file throws exactly as before.
;; ---------------------------------------------------------------------------

(deftest run-string-does-not-leak-ns-to-the-caller
  (let [before (ns-name *ns*)
        target (ns-name (create-ns 'meme.tools.run-test.scar-a))]
    (testing "an in-band namespace switch is visible to the forms that follow it"
      (is (= target
             (trun/run-string "x"
                              {:run-fn (fn [_ _]
                                          ;; Fully qualified: `create-ns` does
                                          ;; not refer clojure.core, so a bare
                                          ;; `ns-name` would not resolve once
                                          ;; the switch has happened.
                                          {:forms ['(in-ns 'meme.tools.run-test.scar-a)
                                                   '(clojure.core/ns-name clojure.core/*ns*)]})
                               :expand-forms (fn [forms _] forms)}))))
    (testing "and is gone once the run returns"
      (is (= before (ns-name *ns*))))
    (remove-ns 'meme.tools.run-test.scar-a)))

(deftest run-string-restores-ns-even-when-eval-throws
  (let [before (ns-name *ns*)]
    (is (thrown? Exception
                 (trun/run-string "x"
                                  {:run-fn (fn [_ _] {:forms ['(in-ns 'meme.tools.run-test.scar-b)
                                                              '(clojure.core/throw
                                                                 (clojure.core/ex-info "boom" {}))]})
                                   :expand-forms (fn [forms _] forms)})))
    (is (= before (ns-name *ns*))
        "binding restores on the exceptional path too")
    (remove-ns 'meme.tools.run-test.scar-b)))

(deftest run-file-slurp-stays-outside-the-binding-frame
  (testing "a missing file still throws the same exception from the same place"
    (is (thrown? java.io.FileNotFoundException
                 (trun/run-file "/definitely/not/a/real/file.m1clj"
                                {:run-fn (fn [_ _] {:forms []})
                                 :expand-forms (fn [forms _] forms)})))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F8, RC1b): the loop prepares one unit at a time.
;;
;; `run-string` used to take a single `:run-fn` over the whole source and hand
;; back every form before the first one was evaluated. That is the structural
;; reason a file's own `ns`, `require` and `alias` were invisible to the forms
;; below them: by the time the first form ran, the last form had already been
;; read, its syntax-quotes expanded against the caller's namespace.
;;
;; The contract is now a pair — `:split-units` runs once, `:prepare-unit` runs
;; inside the loop — and `:run-fn` survives as the degenerate case of it: the
;; whole source as one already-prepared unit. That is deliberate. A second,
;; forked code path inside this function would be twin-path divergence, which
;; both reviews name as the dominant defect class in this codebase, installed
;; in the one file every eval path in the programme passes through.
;; ---------------------------------------------------------------------------

(deftest run-string-interleaves-prepare-and-eval
  (testing "each unit is prepared immediately before it is evaluated"
    (let [trace (atom [])
          opts {:split-units (fn [src _] (stub-split-units src nil))
                :prepare-unit (fn [u _] (swap! trace conj [:prepare u]) [(symbol u)])
                :expand-forms identity-expand
                :eval (fn [f] (swap! trace conj [:eval f]) f)}]
      (trun/run-string "a\nb\nc" opts)
      (is (= [[:prepare "a"] [:eval 'a]
              [:prepare "b"] [:eval 'b]
              [:prepare "c"] [:eval 'c]]
             @trace))
      (testing "— not all three prepares first, which is what the batch loop did"
        (is (not= [[:prepare "a"] [:prepare "b"] [:prepare "c"]]
                  (vec (take 3 @trace))))))))

(deftest run-string-splits-once-before-any-eval
  (testing "split-units is called exactly once, and before the first eval"
    (let [trace (atom [])
          opts {:split-units (fn [src _] (swap! trace conj :split) (stub-split-units src nil))
                :prepare-unit stub-prepare-unit
                :expand-forms identity-expand
                :eval (fn [f] (swap! trace conj [:eval f]) f)}]
      (trun/run-string "a\nb" opts)
      (is (= [:split [:eval 'a] [:eval 'b]] @trace))))
  (testing "whatever split-units rejects, it rejects before any form evaluates"
    ;; This is the generic tier's half of the fail-fast contract, and all of it.
    ;; How much ill-formedness a given language catches here rather than in
    ;; prepare-unit is that language's decision — see meme.tools.clj.run, where
    ;; the Clojure-surface parser turns out to be error-tolerant and defers
    ;; nearly everything to the per-unit read.
    (let [evaled (atom [])]
      (let [e (try (trun/run-string "a\nb" {:split-units (fn [_ _] (throw (ex-info "bad syntax" {})))
                                            :prepare-unit stub-prepare-unit
                                            :expand-forms identity-expand
                                            :eval (fn [f] (swap! evaled conj f) f)})
                   nil
                   (catch Throwable e e))]
        (if (host/fact :compiler-exception?)
          ;; As `Compiler.load` throws a reader's error (D-9).
          (do (is (instance? clojure.lang.Compiler$CompilerException e))
              (is (= :read-source (:clojure.error/phase (ex-data e))))
              (is (= "bad syntax" (ex-message (ex-cause e)))))
          (is (= "bad syntax" (ex-message e)))))
      (is (= [] @evaled)))))

(deftest run-string-unit-yielding-no-forms-keeps-previous-result
  (testing "a unit that prepares to zero forms does not reset the result to nil"
    ;; A top-level `#_`, a shebang sentinel and a `#?` with no matching branch
    ;; all land here. Under the batch loop they were filtered out of one form
    ;; vector and could not reach the return value at all; under this loop they
    ;; are units, and `reduce` with an accumulator is what carries the previous
    ;; result across them.
    (let [opts (assoc pair-opts
                      :prepare-unit (fn [u _] (if (= u "skip") [] [(symbol u)]))
                      :eval (fn [f] (case f a :first b :second)))]
      (is (= :second (trun/run-string "a\nskip\nb" opts)))
      (testing "including a trailing empty unit"
        (is (= :first (trun/run-string "a\nskip" opts))))
      (testing "and a source of nothing but empty units still returns nil"
        (is (nil? (trun/run-string "skip\nskip" opts)))))))

(deftest run-string-accepts-either-injection-shape
  (testing ":split-units without :prepare-unit trips :pre"
    (is (thrown? AssertionError
                 (trun/run-string "a" {:split-units stub-split-units
                                       :expand-forms identity-expand}))))
  (testing ":prepare-unit without :split-units trips :pre"
    (is (thrown? AssertionError
                 (trun/run-string "a" {:prepare-unit stub-prepare-unit
                                       :expand-forms identity-expand}))))
  (testing "the pair alone is enough — no :run-fn needed"
    (is (= 'b (trun/run-string "a\nb" (assoc pair-opts :eval identity)))))
  (testing ":run-fn alone is still enough"
    (is (= 'b (trun/run-string "a\nb" (assoc base-opts :eval identity))))))

(deftest legacy-run-fn-is-one-already-prepared-unit
  (testing ":run-fn is called once, with the whole source"
    (let [calls (atom [])]
      (trun/run-string "a\nb\nc"
                       (assoc base-opts
                              :eval (constantly nil)
                              :run-fn (fn [src o] (swap! calls conj src) (stub-run-fn src o))))
      (is (= ["a\nb\nc"] @calls))))
  (testing "and an explicit :split-units still wins over it"
    (let [calls (atom [])]
      (trun/run-string "a\nb"
                       (assoc base-opts
                              :eval (constantly nil)
                              :split-units stub-split-units
                              :prepare-unit (fn [u o] (swap! calls conj u) (stub-prepare-unit u o))))
      (is (= ["a" "b"] @calls)))))

(deftest a-form-evaluating-to-reduced-does-not-truncate-the-run
  ;; `reduce` stops early when its step fn returns a `Reduced`, and here the
  ;; step fn is user code: the form being evaluated, through an injectable
  ;; `:eval`. A `(reduced x)` anywhere would have swallowed everything after
  ;; it — silently, with the run reporting success. `clojure.core/load` has no
  ;; such trap. The loop uses doseq over a volatile so neither does this.
  (let [seen (atom [])
        opts {:split-units (fn [src _] (stub-split-units src nil))
              :prepare-unit (fn [u _] (if (= u "pair") '[a b] [(symbol u)]))
              :expand-forms identity-expand
              :eval (fn [f] (swap! seen conj f) (if (= f 'a) (reduced :halt) f))}]
    (testing "a Reduced from form 1 of a multi-form unit does not skip form 2"
      (is (= ['a 'b] (do (trun/run-string "pair" opts) @seen))))
    (testing "nor does it skip the units after it"
      (reset! seen [])
      (trun/run-string "pair\nc" opts)
      (is (= ['a 'b 'c] @seen)))
    (testing "and the returned value is whatever the last form evaluated to"
      (reset! seen [])
      (is (= 'c (trun/run-string "pair\nc" opts))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (Phase 4 — C6, M24, G4-1, G4-2, L12): the load context.
;;
;; `Compiler.load` pushes one set of thread bindings around every source it
;; loads. The toolkit had four hand-written frames, each a different subset:
;; `*ns*` alone in `run-string`, `*ns*` and `*file*` in each loader branch.
;; So a guest source's `set!` of a compiler var changed the CALLER's value,
;; and threw on a thread with no frame; `run-file` left the caller's
;; `*file*`. `e2e.load-parity-test` measures the same against Clojure in a
;; fresh JVM; these pin the one list where it is written.
;; ---------------------------------------------------------------------------

(deftest the-load-context-ends-with-the-source
  (testing "a set! of a compiler var does not reach the caller"
    (binding [*unchecked-math* false *warn-on-reflection* false]
      (trun/with-load-context {}
        (fn []
          (set! *unchecked-math* true)
          (set! *warn-on-reflection* true)
          (set! *data-readers* (assoc *data-readers* 'scar/t identity))))
      (is (false? *unchecked-math*))
      (is (false? *warn-on-reflection*))
      (is (not (contains? *data-readers* 'scar/t)))))
  (testing "nor does its namespace"
    (let [before *ns*]
      (trun/with-load-context {} (fn [] (in-ns 'meme.tools.run-test.scratch)))
      (is (= before *ns*))
      (remove-ns 'meme.tools.run-test.scratch)))
  (testing "on a thread with no bindings there is a frame for set! to change"
    (let [p (promise)]
      (doto (Thread. (fn [] (deliver p (try (trun/with-load-context {}
                                              (fn [] (set! *unchecked-math* true) :ok))
                                            (catch Throwable t t)))))
        (.start))
      (is (= :ok (deref p 10000 :timeout))))))

(deftest the-load-context-names-the-source
  (testing "a file: *file* is its path, *source-path* its name"
    (is (= ["/x/y/app.m1clj" "app.m1clj"]
           (trun/with-load-context {:file "/x/y/app.m1clj" :source-name "app.m1clj"}
             (fn [] [*file* @#'clojure.core/*source-path*])))))
  (testing "a string has neither, whatever the caller's are — as under load-string"
    (binding [*file* "caller.clj"]
      (is (= [nil "NO_SOURCE_FILE"]
             (trun/with-load-context {} (fn [] [*file* @#'clojure.core/*source-path*]))))))
  (testing "*read-eval* is true, whatever the caller has, where the host's load binds it"
    (binding [*read-eval* false]
      (is (= (contains? (host/fact :load-binds) :read-eval)
             (trun/with-load-context {} (fn [] *read-eval*))))
      (is (false? *read-eval*))))
  (testing "source-identity is what Compiler.loadFile passes: absolute path, last segment"
    (let [{:keys [file source-name]} (trun/source-identity "some/dir/app.m1clj")]
      (is (= "app.m1clj" source-name))
      (is (.isAbsolute (java.io.File. ^String file)))
      (is (str/ends-with? file "some/dir/app.m1clj")))))

(deftest run-string-and-run-file-load-inside-the-context
  (let [seen (atom nil)
        opts {:run-fn (fn [_ _] {:forms ['probe]})
              :expand-forms (fn [forms _] forms)
              :eval (fn [_] (reset! seen [*file* @#'clojure.core/*source-path*]) :ran)}]
    (testing "run-string: a string"
      (binding [*file* "caller.clj"]
        (trun/run-string "x" opts)
        (is (= [nil "NO_SOURCE_FILE"] @seen))))
    (testing "run-string told its file"
      (trun/run-string "x" (assoc opts :file "/a/b.m1clj" :source-name "b.m1clj"))
      (is (= ["/a/b.m1clj" "b.m1clj"] @seen)))
    (testing "run-file names the file it read, absolutely"
      (let [f (java.io.File/createTempFile "load-context" ".m1clj")]
        (try
          (spit f "x")
          (trun/run-file (str f) opts)
          (is (= [(.getAbsolutePath f) (.getName f)] @seen))
          (finally (.delete f)))))
    (testing "and a lang-supplied runner is told which file it is"
      (let [f (java.io.File/createTempFile "load-context" ".m1clj")
            got (atom nil)]
        (try
          (spit f "x")
          (trun/run-file (str f) opts (fn [_ _] (fn [_src o] (reset! got (select-keys o [:file :source-name])))))
          (is (= {:file (.getAbsolutePath f) :source-name (.getName f)} @got))
          (finally (.delete f)))))))

;; ---------------------------------------------------------------------------
;; Phase 4 adversarial review
;; ---------------------------------------------------------------------------

(deftest the-legacy-run-fn-still-has-its-forms-expanded
  ;; P4-R2. `:run-fn` is the old contract: it returns the forms a reader
  ;; makes, and `:expand-forms` turns them into what `eval` takes. The pair
  ;; replaced it for sources read in eval mode, which need no expansion, and
  ;; the expansion went with it — here in Phase 3, in the REPL in Phase 4. A
  ;; caller still on `:run-fn` then evaluated syntax-quote records.
  (let [opts {:run-fn (fn [_ _] {:forms [:raw 1]})
              :expand-forms (fn [forms _] (map #(if (= :raw %) :expanded %) forms))
              :eval identity}
        seen (atom [])]
    (testing "run-string"
      (trun/run-string "x" (assoc opts :eval #(do (swap! seen conj %) %)))
      (is (= [:expanded 1] @seen)))
    (testing "the pair is not expanded: its units are prepared for eval already"
      (reset! seen [])
      (trun/run-string "x" {:split-units (fn [s _] [s])
                            :prepare-unit (fn [_ _] [:raw])
                            :expand-forms (fn [_ _] (throw (ex-info "not for units" {})))
                            :eval #(do (swap! seen conj %) %)})
      (is (= [:raw] @seen)))))
