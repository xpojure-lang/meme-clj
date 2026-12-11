(ns m1clj-lang.run-test
  "Tests for the m1clj-lang.run module."
  (:require [clojure.test :refer [deftest is testing]]
            [m1clj-lang.api :as lang]
            [m1clj-lang.run :as run]
            [meme.tools.clj.run :as clj-run]
            [meme.test-util :as tu]))

;; ---------------------------------------------------------------------------
;; run-string
;; ---------------------------------------------------------------------------

(defn- load-error
  "The error a failed load is about. `run-string` throws what `Compiler.load`
   throws (D-9): a CompilerException, with the error as its cause. Anything
   else escapes, and fails the test that called this."
  [f]
  (try (f) nil
       (catch clojure.lang.Compiler$CompilerException e (ex-cause e))))

(deftest run-string-single-form
  (testing "evaluates a single form and returns the result"
    (is (= 3 (run/run-string "+(1 2)")))))

(deftest run-string-multiple-forms-returns-last
  (testing "evaluates all forms, returns the last result"
    (is (= 42 (run/run-string "+(1 2)\n42")))))

(deftest run-string-empty
  (testing "empty string returns nil"
    (is (nil? (run/run-string "")))))

(deftest run-string-parse-error
  (testing "parse error propagates"
    (is (thrown? Exception (run/run-string "foo(")))))

(deftest run-string-custom-eval-fn
  (testing "custom eval-fn is used instead of eval"
    (let [forms-seen (atom [])]
      (run/run-string "+(1 2)" (fn [form] (swap! forms-seen conj form) :ok))
      (is (= ['(+ 1 2)] @forms-seen)))))

(deftest run-string-custom-eval-fn-returns-last
  (testing "returns last eval-fn result"
    (is (= :second
           (run/run-string "foo()\nbar()" (fn [form] (if (= 'bar (first form)) :second :first)))))))

(deftest run-string-eval-fn-throw-halts-remaining-forms
  (testing "the meme wrapper does not swallow eval-fn exceptions; forms after the throw are not evaluated"
    (let [seen (atom [])
          eval-fn (fn [form]
                    (if (= 'boom (first form))
                      (throw (ex-info "stop" {}))
                      (do (swap! seen conj form) form)))]
      (is (thrown? Exception
                   (run/run-string "a()\nboom()\nc()" eval-fn)))
      (is (= '[(a)] @seen)))))

(deftest run-string-opts-map-eval
  (testing "opts map with :eval is used"
    (let [forms-seen (atom [])]
      (run/run-string "+(1 2)" {:eval (fn [form] (swap! forms-seen conj form) :ok)})
      (is (= ['(+ 1 2)] @forms-seen))))
  (testing "opts map :eval returns last result"
    (is (= :second
           (run/run-string "foo()\nbar()" {:eval (fn [form] (if (= 'bar (first form)) :second :first))})))))

;; ---------------------------------------------------------------------------
;; Reader-conditional evaluation in eval pipeline
;; ---------------------------------------------------------------------------

(deftest run-string-evaluates-reader-conditional
  (testing "#? picks the matching platform branch"
    (is (= 1 (run/run-string "#?(:clj 1 :cljs 2)" {:read-cond :allow})))))

(deftest run-string-reader-conditional-splicing
  (testing "#?@ splices into call arguments"
    (is (= [1 2] (run/run-string "vector(#?@(:clj [1 2] :cljs [3]))" {:read-cond :allow})))))

(deftest run-string-reader-conditional-in-syntax-quote
  (testing "` around #? evaluates and returns a symbol (matches Clojure)"
    ;; `x on JVM evals to 'user-ns/x — a symbol whose name is "x".
    (let [result (run/run-string "`#?(:clj x :cljs y)" {:read-cond :allow})]
      (is (symbol? result))
      (is (= "x" (name result))))))

;; ---------------------------------------------------------------------------
;; run-file
;; ---------------------------------------------------------------------------

(deftest run-file-basic
  (testing "runs a .m1clj file and returns last result"
    (let [tmp (java.io.File/createTempFile "m1clj-test" ".m1clj")]
      (try
        (spit tmp "def(x 42)\nx")
        (is (= 42 (run/run-file (str tmp))))
        (finally
          (.delete tmp))))))

(deftest run-file-not-found
  (testing "non-existent file throws"
    (is (thrown? Exception (run/run-file "/tmp/nonexistent-m1clj-file-12345.m1clj")))))

(deftest run-file-syntax-quote-resolves-symbols
  ;; Scar tissue: run-file's :run-fn closure ignored its reader-opts
  ;; argument and re-bound clj-run-fn to the raw caller opts, so
  ;; default-resolve-symbol never reached the expander. `map in a file
  ;; expanded to 'map instead of 'clojure.core/map.
  (testing "`map in a file resolves to clojure.core/map (matches run-string)"
    (let [tmp (java.io.File/createTempFile "m1clj-resolve-test" ".m1clj")]
      (try
        (spit tmp "`map")
        (is (= 'clojure.core/map (run/run-file (str tmp))))
        (finally
          (.delete tmp))))))

;; ---------------------------------------------------------------------------
;; Shebang support
;; ---------------------------------------------------------------------------

(deftest run-string-shebang
  (testing "a shebang line is trivia"
    (is (= 3 (run/run-string "#!/usr/bin/env bb meme-run\n+(1 2)"))))
  (testing "shebang-only file returns nil"
    (is (nil? (run/run-string "#!/usr/bin/env bb meme-run"))))
  (testing "no shebang — normal parsing"
    (is (= 42 (run/run-string "42")))))

(deftest run-string-auto-keyword-resolves-in-declared-ns
  (testing "::foo resolves in the file's declared namespace, not the caller's"
    (let [result (binding [*ns* *ns*]
                   (run/run-string "ns(my.meme.test.ns.kw)\n::foo"))]
      (is (= :my.meme.test.ns.kw/foo result))))
  (testing "::foo without ns declaration resolves in current namespace"
    (is (= (keyword (str (ns-name *ns*)) "bar")
           (run/run-string "::bar")))))

(deftest run-string-prelude-expands-syntax-quotes
  (testing "prelude with syntax-quote expands and evals correctly"
    (let [prelude-forms (lang/m1clj->forms "`map")
          result (run/run-string "42" {:prelude prelude-forms})]
      (is (= 42 result))))
  (testing "prelude with CljRaw values (hex literals) expands correctly"
    (let [prelude-forms (lang/m1clj->forms "def(hex-val 0xFF)")
          result (run/run-string "hex-val" {:prelude prelude-forms})]
      (is (= 255 result)))))

(deftest run-string-syntax-quote-resolves-symbols
  (testing "`map resolves to clojure.core/map"
    (is (= 'clojure.core/map (run/run-string "`map"))))
  (testing "`if stays unqualified (special form)"
    (is (= 'if (run/run-string "`if"))))
  (testing "`do stays unqualified (special form)"
    (is (= 'do (run/run-string "`do"))))
  (testing "already-qualified symbol stays as-is"
    (is (= 'clojure.string/join (run/run-string "`clojure.string/join"))))
  (testing "interop .method stays unqualified"
    (is (= '.toString (run/run-string "`.toString"))))
  (testing "unresolved symbol gets current-ns qualification"
    (let [result (run/run-string "`nonexistent-sym")]
      (is (= (name (ns-name *ns*)) (namespace result)))
      (is (= "nonexistent-sym" (name result)))))
  (testing "class resolves to full name"
    (is (= 'java.lang.String (run/run-string "`String"))))
  (testing "gensym still works with resolution"
    (let [result (run/run-string "`x#")]
      (is (re-find #"__auto__$" (name result))))))

;; Scar tissue (review B1): default-resolve-symbol must consult ns-aliases,
;; matching Clojure's SyntaxQuoteReader.resolveSymbol. Before the fix, an
;; aliased symbol like `str/join` (after (require '[clojure.string :as str]))
;; passed through unchanged instead of resolving to clojure.string/join,
;; breaking the alias/var pattern in macro bodies expanded elsewhere.
(deftest default-resolve-symbol-consults-ns-aliases
  ;; Bind *ns* to this (normal) test namespace so the alias we add, the
  ;; java.lang import, and default-resolve-symbol's *ns* lookups all agree.
  (binding [*ns* (the-ns 'm1clj-lang.run-test)]
    (try
      (alias 'strx 'clojure.string)
      (testing "alias rewrites the ns component to the full ns name"
        (is (= 'clojure.string/join (clj-run/default-resolve-symbol 'strx/join))))
      (testing "alias rewrite is independent of whether the var exists"
        (is (= 'clojure.string/nonexistent
               (clj-run/default-resolve-symbol 'strx/nonexistent))))
      (testing "qualified gensym keeps the bare name, resolves the alias"
        (is (= 'clojure.string/foo# (clj-run/default-resolve-symbol 'strx/foo#))))
      (finally (ns-unalias *ns* 'strx)))
    (testing "fully-qualified ns passes through unchanged"
      (is (= 'clojure.string/join (clj-run/default-resolve-symbol 'clojure.string/join))))
    (testing "Class/member static call still rewrites ns to class (class wins over any alias)"
      (is (= 'java.lang.String/valueOf (clj-run/default-resolve-symbol 'String/valueOf))))))

;; Test moved to meme.registry-test — lang dispatch is no longer a
;; m1clj-lang.run concern (see run-file's :resolve-lang-for-path opt).

(deftest bom-stripping
  (testing "BOM prefix is stripped before parsing"
    (is (= 3 (run/run-string (str "\uFEFF" "+(1 2)")))))
  (testing "source without BOM still works"
    (is (= 3 (run/run-string "+(1 2)")))))

(deftest run-string-numeric-literals
  (testing "hex literal evaluates to its decimal value"
    (is (= 255 (run/run-string "0xFF"))))
  (testing "scientific notation evaluates to a double"
    (is (= 100.0 (run/run-string "1e2"))))
  (testing "negative hex evaluates correctly"
    (is (= -16 (run/run-string "-0x10")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: F4 — record sentinels destroyed inside #() on the EVAL path.
;;
;; The unit-level scars live in meme.tools.clj.forms-test and the read-level
;; ones in meme.regression.reader-test; these two assert the user-visible
;; end of the pipeline, which is where the finding was filed. Each compares
;; against Clojure evaluating the equivalent source in the same *ns*, so the
;; assertion cannot drift with the namespace the runner happens to be in.
;; ---------------------------------------------------------------------------

(deftest anon-fn-auto-keyword-evaluates-like-clojure
  (testing "F4: ::x inside #() resolves as a keyword, not as a literal map"
    ;; Was {{:raw "::x"} 1} — the CljAutoKeyword record rebuilt as a plain map.
    (is (= (eval (read-string "(#(assoc % ::x 1) {})"))
           (run/run-string "#(assoc(% ::x 1))({})"))))
  (testing "F4: the same keyword outside #() always worked — scope stays narrow"
    (is (= (eval (read-string "{::x 1}"))
           (run/run-string "{::x 1}")))))

(deftest anon-fn-reader-conditional-arity-on-eval-path
  (testing "F4: a % in an unselected #? branch still widens the arity"
    ;; Was (fn [] …) — arity 0, so this call threw ArityException.
    (is (= 42 (run/run-string "#(inc(#?(:clj % :cljs %2)))(41 0)" {:read-cond :allow}))))
  (testing "F4: a #?@ splice in a map inside #() still materializes"
    ;; The CljDeferredMap was flattened to a plain map before
    ;; step-evaluate-reader-conditionals could splice it, leaking
    ;; {:items […] :qual-ns nil} into the result.
    (is (= {:x 9 :a 1} (run/run-string "#({:x % #?@(:clj [:a 1])})(9)" {:read-cond :allow})))))

;; ---------------------------------------------------------------------------
;; Scar tissue: F21 — the % → %1 rename built a fresh symbol with
;; `(symbol "%1")`, dropping the type hint, so `#(.length ^String %)`
;; reflected. The `%1` spelling never reaches the rename, which is why
;; testing it made the original refutation look right.
;; ---------------------------------------------------------------------------

(defn- reflection-warnings
  "Eval `src` with reflection warnings on, returning what was written to *err*."
  [src]
  (let [w (java.io.StringWriter.)]
    (binding [*warn-on-reflection* true *err* w]
      (run/run-string src))
    (str w)))

(deftest type-hint-on-bare-percent-survives-the-rename
  (testing "F21: ^String on bare % compiles without reflection"
    (is (= "" (reflection-warnings "#(.length(^String %))"))))
  (testing "F21: the %1 spelling never regressed — it skips the rename"
    (is (= "" (reflection-warnings "#(.length(^String %1))"))))
  (testing "F21: Clojure's own spelling is the parity target"
    (let [w (java.io.StringWriter.)]
      (binding [*warn-on-reflection* true *err* w]
        (eval (read-string "#(.length ^String %)")))
      (is (= "" (str w)))))
  (testing "F21: an UNhinted % must still reflect — proves the capture works"
    ;; Without this control an assertion of "" passes vacuously if the
    ;; *err* rebinding ever stops capturing.
    (is (re-find #"Reflection warning" (reflection-warnings "#(.length(%))")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F10, RC1a): the guest-level repro. A file that declares its own
;; namespace used to leave the caller sitting in it.
;; ---------------------------------------------------------------------------

(deftest run-string-does-not-leak-the-files-namespace
  (let [before (ns-name *ns*)]
    (testing "the file's own ns is in effect for the forms after it"
      (is (= 'f10.fixture
             (run/run-string "ns(f10.fixture) ns-name(*ns*)"
                             {:install-loader? false}))))
    (testing "but the caller is back where it started"
      (is (= before (ns-name *ns*))))
    (remove-ns 'f10.fixture)))

(deftest run-file-does-not-leak-the-files-namespace
  (let [before (ns-name *ns*)
        f (doto (java.io.File/createTempFile "m1clj-f10-" ".m1clj") .deleteOnExit)]
    (spit f "ns(f10.file.fixture)\ndef(x 1)\n")
    (run/run-file (str f) {:install-loader? false})
    (is (= before (ns-name *ns*)))
    (remove-ns 'f10.file.fixture)))

;; ---------------------------------------------------------------------------
;; Scar tissue (F8, RC1b): the runner reads one top-level form, evaluates it,
;; then reads the next.
;;
;; It used to parse, read, materialize reader conditionals and expand every
;; syntax-quote across the whole source before evaluating anything, so a file's
;; own `ns`, `in-ns`, `require` and `alias` were invisible to the forms below
;; them. The REPL was always the control: given the same inputs one at a time
;; it produced the right answers, which is the twin-path divergence both
;; reviews name as the dominant defect class, promoted from a leaf function to
;; a whole pipeline.
;; ---------------------------------------------------------------------------

(deftest run-string-sees-in-file-ns-for-syntax-quote
  (testing "F8: `my-var after an in-file ns resolves in THAT namespace"
    ;; Was user/my-var — whatever namespace the caller happened to be in.
    (is (= 'review.fresh/my-var
           (run/run-string "ns(review.fresh)\n`my-var" {:install-loader? false}))))
  (remove-ns 'review.fresh))

(deftest run-string-sees-in-file-require-alias-for-syntax-quote
  (testing "F8: an alias established BY the file is visible to later forms"
    ;; Was strx2/join — the alias was invisible, so default-resolve-symbol
    ;; passed the symbol through unchanged. This is also what made the 2026-05
    ;; B1 fix inert in practice: its test (below) establishes the alias in the
    ;; CALLING namespace, which is the case that already worked.
    (is (= 'clojure.string/join
           (run/run-string (str "ns(review.aliasing)\n"
                                "require('[clojure.string :as strx2])\n"
                                "`strx2/join")
                           {:install-loader? false}))))
  (remove-ns 'review.aliasing))

(deftest run-file-sees-in-file-ns
  ;; The finding was filed against run-file. run-string is the shared path, but
  ;; a file on disk is what a user actually invokes.
  (let [f (doto (java.io.File/createTempFile "m1clj-f8-" ".m1clj") .deleteOnExit)]
    (spit f "ns(review.f8.file)\ndef(result `my-var)\nresult\n")
    (is (= 'review.f8.file/my-var (run/run-file (str f) {:install-loader? false})))
    (remove-ns 'review.f8.file)))

;; ---------------------------------------------------------------------------
;; Announced behavior change (RC1b): failure ordering.
;;
;; Reading is now interleaved with evaluation, so an error raised at READ time
;; in form N fires after forms 1..N-1 have already run their side effects.
;; That is what `clojure.core/load` does — measured: `(load-string "(println 1)
;; (foo")` prints 1 and then throws.
;;
;; The remediation plan says parse errors stay fail-fast because splitting
;; happens up front. Measured, that is wrong: this parser is error-tolerant, so
;; `parse` itself throws only on `Maximum nesting depth exceeded`. An unclosed
;; delimiter becomes a CST node and raises in `step-read`, which is now per
;; unit. The behavior is right — it is Clojure's — but the reason the plan
;; gives for it is not, and the rows below pin which class is which.
;; ---------------------------------------------------------------------------

(deftest read-error-fires-after-earlier-forms-have-run
  (testing "a malformed reader conditional in form 2 does not un-run form 1"
    (let [seen (atom [])]
      (is (re-find #"even number of forms"
                   (ex-message (load-error #(run/run-string "a() #?(:clj)"
                                                            {:eval (fn [f] (swap! seen conj f) f)
                                                             :read-cond :allow
                                                             :install-loader? false})))))
      (is (= '[(a)] @seen))))
  (testing "and neither does an unclosed delimiter — also a read error here"
    (let [seen (atom [])]
      (is (re-find #"Unclosed call"
                   (ex-message (load-error #(run/run-string "a()\nfoo("
                                                            {:eval (fn [f] (swap! seen conj f) f)
                                                             :install-loader? false})))))
      (is (= '[(a)] @seen)))))

(deftest split-time-error-fires-before-anything-runs
  (testing "the one error class the parser raises itself stops the whole source"
    (let [seen (atom [])
          deep (str "a()\n" (apply str (repeat 5000 "(")) "x")]
      (is (re-find #"nesting depth"
                   (ex-message (load-error #(run/run-string deep {:eval (fn [f] (swap! seen conj f) f)
                                                                  :install-loader? false})))))
      (is (= [] @seen)))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F7, RC2b): `::kw` resolves at READ time against the live
;; namespace, exactly as `clojure.core`'s LispReader does.
;;
;; It used to be deferred to the literal form `(clojure.core/read-string
;; "::hello")`, and the eval path supplied no resolver, so that call survived
;; into evaluated code and ran wherever the enclosing form was evaluated. Two
;; defects followed: a function resolved the keyword against whichever
;; namespace CALLED it, and under `quote` the value was not a keyword at all.
;;
;; Hard-gated on the incremental loop above — read-time resolution is only
;; right once the file's own `(ns …)` has already been evaluated.
;; ---------------------------------------------------------------------------

(deftest auto-keyword-resolves-at-read-time-in-the-files-ns
  (testing "F7: ::hello inside a defn is the file's keyword, not the caller's"
    ;; Was :user/hello — or whatever namespace happened to call get-kw.
    (run/run-string "ns(review.origin)\ndefn(get-kw [] ::hello)" {:install-loader? false})
    (is (= :review.origin/hello ((resolve 'review.origin/get-kw)))))
  (testing "F7: and under quote it is a keyword, not a read-string call"
    ;; Was the two-element list (clojure.core/read-string "::hello").
    (run/run-string "ns(review.origin)\ndef(quoted '::hello)" {:install-loader? false})
    (is (= :review.origin/hello @(resolve 'review.origin/quoted))))
  (remove-ns 'review.origin))

(deftest auto-keyword-unknown-alias-throws-like-clojure       ; Q1
  ;; The resolver used to fall back to `(keyword "nosuch" "kw")` for an
  ;; unregistered alias. On a tooling path that invents a keyword nobody wrote;
  ;; on the eval path it would replace a correct throw with a silently wrong
  ;; value baked into compiled code. Measured against the oracle: Clojure
  ;; resolves through ns-aliases ONLY, and throws otherwise.
  (testing "message and position match clojure.core's wording"
    (let [e (load-error #(run/run-string "ns(review.strict)\n  ::nosuch/kw" {:install-loader? false}))]
      (is (= "Invalid token: ::nosuch/kw (line 2, col 3)" (ex-message e)))
      ;; `:file nil`: an error raised while reading says which source it is
      ;; in, and a string is none (P4-R6).
      ;; The mark says the reader raised it (W36).
      (is (= {:type :m1clj/resolver-error :token "::nosuch/kw" :alias "nosuch"
              :line 2 :col 3 :file nil :meme.tools.clj.errors/reader-error true}
             (ex-data e)))
      (testing "and it carries no :incomplete key, so the REPL re-prompts"
        ;; meme.tools.repl/input-state classifies anything without :incomplete
        ;; as :invalid. A resolver error that looked incomplete would hang the
        ;; prompt waiting for input that can never arrive.
        (is (not (contains? (ex-data e) :incomplete))))))
  (testing "a loaded namespace that is not aliased throws too — measured parity"
    ;; (read-string "::clojure.string/x") throws in Clojure even with
    ;; clojure.string loaded. Aliases are the only resolution path.
    (is (re-find #"Invalid token: ::clojure\.string/x"
                 (ex-message (load-error #(run/run-string "::clojure.string/x"
                                                          {:install-loader? false}))))))
  (remove-ns 'review.strict))

(deftest namespaced-map-unknown-alias-does-not-leak-the-probe  ; Q1
  ;; resolve-namespaced-map-alias resolves `#::alias{…}` by probing with the
  ;; synthetic keyword `::alias/_`, which the user never wrote. With a strict
  ;; resolver the probe's own spelling would surface in the diagnostic.
  ;; Clojure has a separate message for this position; so do we.
  (testing "the message names the alias, not the synthetic ::alias/_ probe"
    (let [e (load-error #(run/run-string "#::nosuch{:a 1}" {:install-loader? false}))]
      (is (re-find #"^Unknown auto-resolved namespace alias: nosuch" (ex-message e)))
      (is (not (re-find #"::nosuch/_" (ex-message e))))
      (is (= "nosuch" (:alias (ex-data e))))))
  (testing "a registered alias still resolves"
    (is (= {:clojure.string/a 1}
           (run/run-string (str "ns(review.nsmap)\n"
                                "require('[clojure.string :as strx3])\n"
                                "#::strx3{:a 1}")
                           {:install-loader? false})))
    (remove-ns 'review.nsmap)))

(deftest bare-namespaced-map-resolves-to-the-files-namespace   ; D4
  ;; Falls out of RC2b: the eval path now has a live resolver, so bare `#::`
  ;; qualifies to the file's own namespace as clojure.core/read-string does.
  ;; Resolver-less tooling paths still leave it unqualified, by design — that
  ;; half is pinned in meme.regression.reader-test.
  (is (= {:review.bare/a 1}
         (run/run-string "ns(review.bare)\n#::{:a 1}" {:install-loader? false})))
  (remove-ns 'review.bare))

;; ---------------------------------------------------------------------------
;; Q5: the `:stages {:run-fn …}` escape hatch is gone, and passing it is an
;; error rather than a silent downgrade. Its only surviving effect would have
;; been to restore pre-RC1 batch semantics — that is, to re-enable F7, F8 and
;; F10 in whichever caller passed it. The generic meme.tools.run injection
;; contract is untouched; this removes only the Clojure-surface tier's private
;; re-exposure of it.
;; ---------------------------------------------------------------------------

(deftest run-entry-points-reject-the-stages-escape-hatch
  (doseq [[label f] [["run-string" #(run/run-string "42" {:stages {:run-fn (fn [_ _] {:forms []})}})]
                     ["run-file"   #(run/run-file "/tmp/never-read.m1clj" {:stages {}})]]]
    (testing label
      (try (f)
           (is false (str label ": expected :m1clj/deprecated-opt, nothing thrown"))
           (catch clojure.lang.ExceptionInfo e
             (is (= :m1clj/deprecated-opt (:type (ex-data e))))
             (is (= :stages (:opt (ex-data e))))
             (is (re-find #"no longer supported" (ex-message e))))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC1b, extra): a data reader registered EARLIER in a file is
;; honoured by a later tagged literal.
;;
;; The remediation plan downgraded this to "plausible but not confirmed" —
;; validation used `alter-var-root`, which `clojure.main` shadows with a thread
;; binding, so neither tree honoured the tag and the probe was confounded.
;; Re-measured with `set!` against a frame the caller owns: before the
;; incremental loop the literal came back as the unresolved TaggedLiteral
;; `#foo [1 2]`, because the whole file was read before the registration ran.
;; It now resolves. The defect is real and closed; only the probe was wrong.
;; ---------------------------------------------------------------------------

(deftest data-reader-registered-earlier-in-the-file-is-honoured
  (binding [*data-readers* *data-readers*]
    (let [result (run/run-string
                   (str "set!(*data-readers* assoc(*data-readers* 'f8tag #'clojure.core/vec))\n"
                        "#f8tag [1 2]")
                   {:install-loader? false})]
      (is (= [1 2] result))
      (is (not (tagged-literal? result))
          "an unresolved tag would come back as #f8tag [1 2] — that was the bug"))))

;; ---------------------------------------------------------------------------
;; DIVERGENCE CLOSED: `clojure.core` READS a discarded form before throwing it
;; away, so `#_::nosuch/kw` throws there. The toolkit used to filter `:discard`
;; CST nodes before `read-node` saw them, so it did not — this deftest pinned
;; the gap under the name `a-discarded-auto-keyword-is-not-validated`, and the
;; note said closing it "means reading discarded forms, which changes error
;; behavior for every construct". That is what the discard-read fix does, on
;; both readers of the time (`cst-reader/read-node` and `ast/lower`; one since
;; Phase 1 of the 2026-09-26 remediation), so the row is flipped here rather
;; than deleted.
;;
;; The observable consequence is bigger than one keyword: an unterminated form
;; inside a discard is now INCOMPLETE input, so the REPL keeps reading instead
;; of returning to the prompt and evaluating the next line as though it were
;; not inside the discard.
;; ---------------------------------------------------------------------------

(deftest a-discarded-auto-keyword-is-validated
  (testing "clojure.core rejects it"
    (is (thrown-with-msg? Exception #"Invalid token: ::nosuch/kw"
                          (read-string "#_::nosuch/kw 42"))))
  (testing "and so does the toolkit — the discard is read, then dropped"
    (is (re-find #"Invalid token: ::nosuch/kw"
                 (ex-message (load-error #(run/run-string "#_::nosuch/kw 42" {:install-loader? false}))))))
  (testing "outside a discard the two agree"
    (is (re-find #"Invalid token: ::nosuch/kw"
                 (ex-message (load-error #(run/run-string "::nosuch/kw" {:install-loader? false}))))))
  (testing "a WELL-FORMED discard is still discarded, not evaluated"
    (is (= 42 (run/run-string "#_::nosuch 42" {:install-loader? false})))
    (is (= 42 (run/run-string "#_throw(ex-info(\"boom\" {})) 42"
                              {:install-loader? false})))))

;; ---------------------------------------------------------------------------
;; Scar tissue: a syntax-quoted #() compiles (F6)
;;
;; Clojure's reader lowers `#(inc %)` to `(fn* [p1__3299#] …)` — an auto-gensym
;; token — so syntax-quote gensyms it. m1clj lowers to `(fn* [%1] …)` with `%1`
;; a plain symbol, so the printer can reconstruct `#()`, and the expander was
;; namespace-qualifying it into `user/%1`. A parameter symbol may not be
;; qualified, so the emitted form would not macroexpand — on the one capability
;; the language leads with.
;; ---------------------------------------------------------------------------

(deftest syntax-quoted-anon-fn-compiles
  (testing "the review's own reproducer"
    (let [form (run/run-string "`#(inc(%))")]
      (is (fn? (eval form)) (pr-str form))
      (is (= 3 ((eval form) 2)))))
  (testing "numbered and rest parameters"
    (is (= 3 ((eval (run/run-string "`#(+(%1 %2))")) 1 2)))
    (is (= 6 ((eval (run/run-string "`#(apply(+ %&))")) 1 2 3))))
  (testing "no parameter is namespace-qualified"
    (doseq [src ["`#(inc(%))" "`#(+(%1 %2))" "`#(apply(+ %&))"]]
      (let [[_ params] (run/run-string src)]
        (is (every? #(nil? (namespace %)) (remove #{'&} params))
            (str src " -> " (pr-str params))))))
  (testing "inside a real macro, which is the shape that matters"
    ;; `~n` sits in argument position on purpose: an unquote in HEAD position
    ;; is a separate rule (F3), and this scar is about the parameter.
    (run/run-string "defmacro(add-n [n] `#(+(% ~n)))")
    (is (= 5 ((eval (macroexpand-1 '(add-n 3))) 2)))))

(deftest each-syntax-quoted-anon-fn-gets-its-own-parameter
  ;; Per-anon-fn scope. Clojure gives two `#()` in one syntax-quote different
  ;; parameters; a per-syntax-quote scope would hand them the same one and the
  ;; two closures would collide.
  (let [[f1 f2] (run/run-string "`[#(inc(%)) #(dec(%))]")]
    (is (not= (first (second f1)) (first (second f2)))
        (str (pr-str f1) " / " (pr-str f2)))))

(deftest a-percent-symbol-outside-an-anon-fn-is-still-resolved
  ;; The case a per-syntax-quote scope gets wrong. `%1` is special only inside
  ;; `#()`; Clojure resolves a bare one, and so does m1clj.
  (is (qualified-symbol? (run/run-string "`%1")))
  (is (qualified-symbol? (first (run/run-string "`[%1]")))))

(deftest anon-fn-parameter-names-match-the-parity-oracle
  ;; The name SHAPE is the parity gate, not cosmetics. Built as
  ;; base + (gensym) + "__auto__" the name is `p1__G__3735__auto__`, whose
  ;; letter after `p1__` misses `meme.test-util/normalize-symbol`'s pattern and
  ;; normalizes differently from the read-string side — measured, that breaks
  ;; the malli, clj-http and hiccup parity gates. Pinned against `normalize-form`
  ;; itself rather than a regex, because a regex loose enough to read naturally
  ;; matches BOTH shapes and cannot catch the defect it exists for.
  (let [[_ params body] (run/run-string "`#(inc(%))")
        oracle (eval (read-string "`#(inc %)"))
        [_ o-params o-body] oracle]
    (is (= (tu/normalize-form params) (tu/normalize-form o-params))
        (str (pr-str params) " vs " (pr-str o-params)))
    (is (= (tu/normalize-form body) (tu/normalize-form o-body)))
    (is (= '[<arg-1>] (tu/normalize-form params))
        "and the normalised form is the canonical arg token"))
  (testing "the rest parameter too"
    (let [[_ params] (run/run-string "`#(apply(+ %&))")
          [_ o-params] (eval (read-string "`#(apply + %&)"))]
      (is (= (tu/normalize-form params) (tu/normalize-form o-params))
          (str (pr-str params) " vs " (pr-str o-params))))))

(deftest an-anon-fn-shaped-data-list-is-gensymmed-too
  ;; KNOWN DIVERGENCE, pinned deliberately. The forms tier carries no marker:
  ;; `#(inc(%))` and a hand-written `fn*([%1] inc(%1))` produce byte-identical
  ;; forms with nil metadata, so the rule has to key on shape and cannot tell a
  ;; reader-generated parameter from a hand-written one. Clojure gives
  ;; `user/%1` here, because its own `#()` never produces a `%1` in the first
  ;; place. Recorded in doc/design-decisions.md under known divergences.
  (let [[_ params] (run/run-string "`fn*([%1] inc(%1))")]
    (is (nil? (namespace (first params)))
        "gensymmed, where clojure.core would qualify it"))
  (testing "a hand-written fn is not the shape: `#()` lowers to fn*, not fn (V2)"
    (let [[_ params] (run/run-string "`fn([%1] inc(%1))")
          [_ o-params] (eval (read-string "`(fn [%1] (inc %1))"))]
      (is (= o-params params) "qualified, as clojure.core qualifies it")))
  (testing "and a vector that is NOT the anon-fn shape is left alone"
    ;; The narrowness of `anon-fn-param-vector` is what bounds the divergence.
    (doseq [src ["`fn*([x %1] identity(x))" "`fn*([%2] identity(%2))"]]
      (let [[_ params] (run/run-string src)]
        (is (every? #(qualified-symbol? %) params)
            (str src " -> " (pr-str params)))))))

;; ---------------------------------------------------------------------------
;; 2026-09-17 F3: `m1clj->forms` read `#user.Rec{:a 1}` as a record, but
;; `run-string` returned the plain map `{:a 1}` — the walkers on the eval path
;; matched the record through `map?` and rebuilt it as an ordinary map. The
;; value lost its type and every protocol implementation it carried.
;; ---------------------------------------------------------------------------

(defrecord RunTestRec [a b])

(deftest a-record-literal-survives-evaluation
  (testing "the review's probe"
    (is (true? (run/run-string "record?(#m1clj_lang.run_test.RunTestRec{:a 1 :b 2})")))
    (is (= (->RunTestRec 1 2)
           (run/run-string "identity(#m1clj_lang.run_test.RunTestRec{:a 1 :b 2})"))))

  (testing "reading alone always worked — it is the eval path that lost it"
    (is (record? (first (lang/m1clj->forms
                         "#m1clj_lang.run_test.RunTestRec{:a 1 :b 2}")))))

  (testing "nested in the collections the walkers rebuild"
    (is (true? (run/run-string
                "record?(first([#m1clj_lang.run_test.RunTestRec{:a 1 :b 2}]))")))
    (is (true? (run/run-string
                "record?(:k({:k #m1clj_lang.run_test.RunTestRec{:a 1 :b 2}}))"))))

  (testing "inside a syntax quote — expand-sq, a site the review did not name"
    (is (true? (run/run-string
                "record?(eval(`#m1clj_lang.run_test.RunTestRec{:a 1 :b 2}))")))
    (testing "and an unquote in there still expands, as it always did"
      (is (= (->RunTestRec 42 0)
             (run/run-string
              "let([x 42] eval(`#m1clj_lang.run_test.RunTestRec{:a ~x :b 0}))")))))

  (testing "a reader conditional inside the literal still materialises"
    (is (= (->RunTestRec 1 3)
           (run/run-string
            "#m1clj_lang.run_test.RunTestRec{:a #?(:clj 1 :cljs 2) :b 3}"
            {:read-cond :allow}))))

  (testing "a plain map is untouched"
    (is (= {:a 1 :b 2} (run/run-string "identity({:a 1 :b 2})")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F14): the eval path hands data readers
;; decoded values. `#inst "\u0032026-01-01"` threw "CljRaw cannot be cast to
;; CharSequence" — the notation wrapper escaped the tooling tier into a runtime
;; callback. Unit coverage is in meme.tools.clj.resolve-test; this pins that
;; run-string, which composes the stages differently, gets it too.
;; ---------------------------------------------------------------------------

(defrecord EvalDecodedRec [a b])

(deftest tagged-literal-readers-get-decoded-values-on-the-eval-path
  (testing "an escaped #inst string evaluates to the same Date as the plain one"
    (is (inst? (run/run-string "identity(#inst \"\\u0032026-01-01\")")))
    (is (= (run/run-string "identity(#inst \"2026-01-01\")")
           (run/run-string "identity(#inst \"\\u0032026-01-01\")"))))
  (testing "#uuid too"
    (is (uuid? (run/run-string "identity(#uuid \"\\u0035eb8b5c8-0000-0000-0000-000000000000\")"))))
  (testing "a record literal's factory gets decoded field values"
    ;; The record branch is a callback too — the map factory is a var call.
    ;; Defined in this namespace so the dotted tag resolves the same way it
    ;; would in user source.
    (is (= [255 1000.0]
           (run/run-string
             (str "let([r #m1clj_lang.run_test.EvalDecodedRec{:a 0xFF :b 1e3}]\n"
                  "  [:a(r) :b(r)])")))))
  (testing "a registered custom reader gets the decoded value, not the wrapper"
    (binding [*data-readers* (assoc *data-readers* 'scar/probe (fn [x] [:got x]))]
      (is (= [:got 255] (run/run-string "identity(#scar/probe 0xFF)")))
      (is (= [:got [1000.0 \newline]]
             (run/run-string "identity(#scar/probe [1e3 \\newline])"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F7): a syntax quote names the var it
;; resolved, not the local spelling that found it.
;;
;; `:refer [join] :rename {join combine}` makes `combine` resolve to the var
;; `clojure.string/join`. The resolver took the NAMESPACE from that var and the
;; NAME from the symbol, emitting `clojure.string/combine` — a var that does
;; not exist — so a guest macro failed with "No such var" where the equivalent
;; native macro returns "a-b".
;;
;; Asserted against the native control's own expansion, not against a
;; hand-written expectation: `load-string` runs the same program through
;; clojure.core, which is the oracle this project measures against.
;; ---------------------------------------------------------------------------

(def ^:private rename-native-src
  (str "(ns scar.f7.native"
       "  (:require [clojure.string :refer [join] :rename {join combine}]))"
       "(defmacro m [xs] `(combine \"-\" ~xs))"
       "[(macroexpand-1 (quote (m [\"a\" \"b\"]))) (m [\"a\" \"b\"])]"))

(def ^:private rename-guest-src
  (str "ns(scar.f7.guest :require([clojure.string :refer [join] :rename {join combine}]))\n"
       "defmacro(m [xs] `combine(\"-\" ~xs))\n"
       "[macroexpand-1('m([\"a\" \"b\"])) m([\"a\" \"b\"])]"))

(deftest syntax-quote-names-the-var-it-resolved
  (let [[native-expansion native-value] (load-string rename-native-src)
        [guest-expansion guest-value] (run/run-string rename-guest-src)]
    (testing "the expansion matches Clojure's, symbol for symbol"
      (is (= native-expansion guest-expansion))
      (is (= 'clojure.string/join (first guest-expansion))
          "the RESOLVED var's name, not the local rename"))
    (testing "and the macro therefore runs"
      (is (= "a-b" native-value))
      (is (= native-value guest-value)))))

(deftest syntax-quote-resolution-unaffected-for-the-ordinary-cases
  (testing "a plain :refer still resolves to the var's own name"
    (is (= "a-b" (run/run-string
                   (str "ns(scar.f7.plain :require([clojure.string :refer [join]]))\n"
                        "defmacro(m [xs] `join(\"-\" ~xs))\n"
                        "m([\"a\" \"b\"])")))))
  (testing "an alias-qualified symbol still resolves through the alias"
    (is (= "a-b" (run/run-string
                   (str "ns(scar.f7.alias :require([clojure.string :as s]))\n"
                        "defmacro(m [xs] `s/join(\"-\" ~xs))\n"
                        "m([\"a\" \"b\"])")))))
  (testing "a var defined in the guest's own namespace still resolves to it"
    (is (= 1 (run/run-string
               (str "ns(scar.f7.own)\n"
                    "defn(mine [x] x)\n"
                    "defmacro(m [] `mine(1))\n"
                    "m()"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C2, 2026-09-26 review): `~`/`~@` in ITEM position inside a
;; nested backtick threw, so macro-writing macros and `once-only` did not
;; compile.
;;
;; The expander carried an `:inside-sq` flag telling the unquote branches
;; whether to preserve an unquote record or to throw. One call site set it
;; (a standalone `~`); the item-position call sites in the list, vector, map
;; and set branches did not, so `~~v` threw "Unquote (~) not in
;; syntax-quote" when it was an item of the inner backtick. The flag is
;; gone: the walker always preserves an unquote for the enclosing level to
;; consume, and the only error site is the leftover check that runs once
;; expansion is complete — where an unquote with no backtick left to consume
;; it really is an error.
;; ---------------------------------------------------------------------------

(deftest nested-backtick-unquotes-in-item-position
  (testing "a macro-writing macro compiles and runs (the review's repro)"
    (is (= 7 (run/run-string
               "ns(c2-defconst)
                defmacro(defconst [nm v] `defmacro(~nm [] `identity(~~v)))
                defconst(seven 7)
                seven()"))))
  (testing "once-only: `~~@` in the inner backtick"
    (is (= [9 1] (run/run-string
                   "ns(c2-once-only)
                    defmacro(once-only [names & body]
                      let([gensyms repeatedly(count(names) gensym)]
                        `let([~@interleave(gensyms repeat(`gensym()))]
                           `let([~~@interleave(gensyms names)]
                              ~let([~@interleave(names gensyms)]
                                 ~@body)))))
                    defmacro(square [x] once-only([x] `*(~x ~x)))
                    let([n atom(0)] [square(do(swap!(n inc) 3)) @n])"))))
  (testing "differential: each item position matches Clojure's own reader"
    (doseq [[m1 clj] [["let([d 1] `a(`b(~inc(~d))))"   "(let [d 1] `(a `(b ~(inc ~d))))"]
                      ["let([d 1] `a(`[b ~inc(~d)]))"   "(let [d 1] `(a `[b ~(inc ~d)]))"]
                      ["let([d 1] `a(`{:b ~inc(~d)}))"  "(let [d 1] `(a `{:b ~(inc ~d)}))"]
                      ["let([d 1] `a(`#{b ~inc(~d)}))"  "(let [d 1] `(a `#{b ~(inc ~d)}))"]
                      ["let([xs [1 2]] `a(`b(~@list(~@xs))))" "(let [xs [1 2]] `(a `(b ~@(list ~@xs))))"]]]
      (is (= (binding [*ns* (the-ns 'user)] (load-string clj))
             (run/run-string (str "in-ns('user) " m1)))
          m1)))
  (testing "an unquote no backtick consumes is still an error"
    (doseq [src ["~x" "~@xs" "`~~x" "[~x]"]]
      (is (re-find #"no matching enclosing syntax-quote"
                   (ex-message (load-error #(run/run-string src))))
          src))))

;; ---------------------------------------------------------------------------
;; Scar (H1, 2026-09-26 review; closed in part by Phase 1). The eval path's own
;; reader built `#()` arity from forms, after discards had become sentinels
;; and without walking metadata, so a `%` inside metadata was left unbound and
;; a `%` inside a discard did not count. Clojure counts both. The one reader
;; builds arity from the AST, walking metadata and discards.
;;
;; Phase 2 closed the rest: a discard written directly in the `#()` body was
;; dropped by build before arity was counted — the same drop that was D4. A
;; discard is trivia now, riding on the body, and the walk reads it.
;; ---------------------------------------------------------------------------

(deftest anon-fn-arity-counts-percent-in-metadata-and-discards
  (doseq [[m1 clj] [["meta(#(identity(^{:k %} []))(5))" "(meta (#(identity ^{:k %} []) 5))"]
                    ["#(vector(%1 #_%&))(1 2 3)"        "(#(vector %1 #_%&) 1 2 3)"]
                    ["#(vector(%1 #_%2))(1 2)"          "(#(vector %1 #_%2) 1 2)"]]]
    (is (= (load-string clj) (run/run-string m1)) m1))
  (testing "a discard directly in the body (H1 with D4)"
    (is (= (load-string "(#(do #_%2 (vector %1)) :a :b)")
           (run/run-string "#(#_%2 vector(%1))(:a :b)")))
    (is (= (load-string "(#(vector %1 #_%2) :a :b)")
           (run/run-string "#(vector(%1) #_%2)(:a :b)"))
        "before the closing paren")))

;; ---------------------------------------------------------------------------
;; Scar (M13, 2026-09-26 review). The runner stripped a shebang line before
;; splitting the source into units, so a runtime or read error after it was
;; reported a line early. The shebang is trivia now.
;; ---------------------------------------------------------------------------

(deftest an-error-after-a-shebang-reports-its-own-line
  (let [e (try (run/run-string "#!/usr/bin/env bb\n+(1 1)\n#{1 1}") nil
               (catch Exception e e))]
    (is (= 3 (:clojure.error/line (ex-data e))) "where the load says it failed")
    (is (= 3 (:line (ex-data (ex-cause e)))) "and where the reader does")))

;; ---------------------------------------------------------------------------
;; Scar (V2, 2026-12-07 review). `#()` lowered to `(fn …)`, and `fn` resolves
;; like any symbol: a namespace with its own `fn`, or a local of that name,
;; captured the literal. It lowers to `fn*` now, as in Clojure's reader.
;; ---------------------------------------------------------------------------

(deftest an-anon-fn-is-not-captured-by-a-shadowed-fn
  (testing "a namespace that excludes `fn` and defines its own"
    (try
      (is (= 2 (binding [*ns* *ns*]
                 (run/run-string
                  (str "ns(m1clj-lang.run-test.shadowed-fn :refer-clojure(:exclude [fn]))\n"
                       "defmacro(fn [& _] :hijacked)\n"
                       "#(inc(%))(1)")))))
      (finally (remove-ns 'm1clj-lang.run-test.shadowed-fn))))
  (testing "a local named `fn`"
    (is (= (load-string "(let [fn identity] (#(inc %) 1))")
           (run/run-string "let([fn identity] #(inc(%))(1))")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (Phase 4 — C6, M24, G4-2): a guest source is loaded as Clojure
;; loads its twin.
;;
;; `(run-string "set!(*unchecked-math* true)")` left the CALLER's
;; `*unchecked-math*` true, where `load-string` of the Clojure text leaves it
;; alone: a caller's arithmetic silently wrapped after it ran a guest source.
;; `run-file` left the caller's `*file*`, so a `defn` in app.m1clj reported
;; whoever called `run-file` as its file.
;; ---------------------------------------------------------------------------

(deftest a-guest-source-does-not-change-the-callers-compiler-vars
  (binding [*unchecked-math* false *warn-on-reflection* false]
    (run/run-string "set!(*unchecked-math* true) set!(*warn-on-reflection* true)")
    (is (false? *unchecked-math*))
    (is (false? *warn-on-reflection*)))
  (testing "inside the source the set! holds for the forms below it"
    (is (true? (run/run-string "set!(*unchecked-math* true) *unchecked-math*")))))

(deftest a-string-has-no-file-and-a-file-has-its-own
  (testing "run-string: *file* is nil and a var reports NO_SOURCE_FILE, as under load-string"
    (binding [*file* "caller.clj"]
      (is (nil? (run/run-string "*file*")))
      (is (= {:file "NO_SOURCE_FILE" :line 2}
             (select-keys (meta (run/run-string "ns(m1clj-lang.run-test.string-scar)\ndefn(f [] 1)"))
                          [:file :line])))))
  (testing "run-file: *file* is the absolute path, and a var's :file with it"
    (let [f (java.io.File/createTempFile "run-file-scar" ".m1clj")]
      (try
        (spit f "ns(m1clj-lang.run-test.file-scar)\n\ndefn(f [] 1)\n[*file* meta(var(f))]")
        (let [[file m] (run/run-file (str f))]
          (is (= (.getAbsolutePath f) file))
          (is (= {:file (.getAbsolutePath f) :line 3} (select-keys m [:file :line]))))
        (finally (.delete f)
                 (remove-ns 'm1clj-lang.run-test.file-scar)
                 (remove-ns 'm1clj-lang.run-test.string-scar))))))

;; ---------------------------------------------------------------------------
;; Phase 6 of the 2026-09-26 remediation
;; ---------------------------------------------------------------------------

(deftest a-macro-can-name-the-var-its-argument-names
  ;; DIFF-6, evaluated. This is `(defmacro bump [v] `(alter-var-root #'~v inc))`.
  (try
    (is (= 2 (run/run-string
              (str "ns(scar.p6.varquote)\n"
                   "def(counter 1)\n"
                   "defmacro(bump [v] `alter-var-root(#'~v inc))\n"
                   "bump(counter)\n"
                   "counter")
              {:install-loader? false})))
    (testing "a var of something that is not a symbol is the compiler's error, as in Clojure"
      (is (thrown? Throwable (run/run-string "#'[a]" {:install-loader? false}))))
    (finally (remove-ns 'scar.p6.varquote))))

;; ---------------------------------------------------------------------------
;; Scar (D-9, decided 2026-12-08). A guest load let a form's error out as it
;; was raised: `meme run` printed `Error: boom`, where the host prints the
;; function, the file and the line, and an embedder catching what `load-string`
;; throws caught nothing. `Compiler.load` throws a CompilerException around
;; every error; a guest load now throws the same one.
;;
;; The table is read by both sides. What is compared is the exception's class
;; and its whole ex-data — phase, line, column, source — and the cause.
;; ---------------------------------------------------------------------------

(defn- failure-facts [f]
  (try (f) :no-error
       (catch Throwable e
         {:class (class e) :data (ex-data e) :message (ex-message e)
          :cause-class (some-> (ex-cause e) class)
          :cause-message (some-> (ex-cause e) ex-message)})))

(deftest a-failed-load-throws-what-compiler-load-throws
  (doseq [[m1 clj]
          [;; where the form before it ended, not where it threw
           ["do(throw(Error.(\"e\")))"                    "(do (throw (Error. \"e\")))"]
           ["def(a 1)\n\n  let([x 1]\n throw(Error.(\"e\")))" "(def a 1)\n\n  (let [x 1]\n (throw (Error. \"e\")))"]
           ["defn(f [] throw(Error.(\"e\")))\n\n f()"     "(defn f [] (throw (Error. \"e\")))\n\n (f)"]
           ["1\n[throw(Error.(\"e\"))]"                   "1\n[(throw (Error. \"e\"))]"]
           ["1\n {:a throw(Error.(\"e\"))}"               "1\n {:a (throw (Error. \"e\"))}"]
           ["1\n @delay(throw(Error.(\"e\")))"            "1\n @(delay (throw (Error. \"e\")))"]
           ["1\n  assert(false)"                          "1\n  (assert false)"]
           ["1\n  require('no.such.ns.d9)"                "1\n  (require 'no.such.ns.d9)"]
           ["1\n  Long/parseLong(\"x\")"                  "1\n  (Long/parseLong \"x\")"]
           ;; whitespace is skipped — commas are whitespace — and nothing else
           ["1 , ,\n ,  do(throw(Error.(\"e\")))"         "1 , ,\n ,  (do (throw (Error. \"e\")))"]
           ["1\n ;; why\n\ndo(throw(Error.(\"e\")))"      "1\n ;; why\n\n(do (throw (Error. \"e\")))"]
           ["1\n  #_x \n do(throw(Error.(\"e\")))"        "1\n  #_x \n (do (throw (Error. \"e\")))"]

           [";; first\ndo(throw(Error.(\"e\")))"          ";; first\n(do (throw (Error. \"e\")))"]
           ["\n\n   do(throw(Error.(\"e\")))"             "\n\n   (do (throw (Error. \"e\")))"]
           ;; what the compiler's own `eval` wraps passes as it is
           ["def(x\n  throw(Error.(\"e\")))"              "(def x\n  (throw (Error. \"e\")))"]
           ["1\n  undefined-fn-d9()"                      "1\n  (undefined-fn-d9)"]
           ["defmacro(m9 [] throw(Error.(\"e\")))\n m9()" "(defmacro m9 [] (throw (Error. \"e\")))\n (m9)"]
           ;; a load inside a load: the inner failure, not wrapped again
           ["1\n load-string(\"\\n\\n(do (throw (Error. \\\"e\\\")))\")"
            "1\n (load-string \"\\n\\n(do (throw (Error. \\\"e\\\")))\")"]
           ;; any Throwable
           ["defn(so9 [] so9())\n do(so9())"              "(defn so9 [] (so9))\n (do (so9))"]
           ;; P7-R2. A ReaderException a FORM raises — the program reads, and
           ;; what it reads is malformed — is caught by `load`'s reader clause
           ;; all the same: `:read-source`, at the inner reader's position,
           ;; with the ReaderException's cause. It was wrapped as `:execution`.
           ["def(a 1)\n\nwith-in-str(\"\\n\\n  (1 2\" read())" "(def a 1)\n\n(with-in-str \"\\n\\n  (1 2\" (read))"]
           ["def(a 1)\n\nwith-in-str(\"\\n 1x\" read())"       "(def a 1)\n\n(with-in-str \"\\n 1x\" (read))"]
           ["1\nthrow(clojure.lang.LispReader$ReaderException.(7 9 ex-info(\"inner\" {:k 1})))"
            "1\n(throw (clojure.lang.LispReader$ReaderException. 7 9 (ex-info \"inner\" {:k 1})))"]]]
    (testing m1
      (is (= (binding [*ns* (the-ns 'user)] (failure-facts #(load-string clj)))
             (binding [*ns* (the-ns 'user)] (failure-facts #(run/run-string m1))))))))

(deftest a-failed-load-names-its-source
  (testing "with a path: `:clojure.error/source`, as `load-file` has it"
    (let [e (try (run/run-string "1\n do(throw(ex-info(\"boom\" {:k 1})))"
                                 {:file "/tmp/d9/x.m1clj" :source-name "x.m1clj"})
                 (catch clojure.lang.Compiler$CompilerException e e))]
      (is (= #:clojure.error{:phase :execution :line 2 :column 2 :source "/tmp/d9/x.m1clj"}
             (ex-data e)))
      (is (= "boom" (ex-message (ex-cause e))))
      (is (= {:k 1} (ex-data (ex-cause e))) "the program's error is the cause, untouched")))
  (testing "a reader's error: phase `:read-source`, at the error's position"
    (let [e (try (run/run-string "def(a 1)\n\n  {:a}" {:file "/tmp/d9/x.m1clj"})
                 (catch clojure.lang.Compiler$CompilerException e e))]
      (is (= #:clojure.error{:phase :read-source :line 3 :column 3 :source "/tmp/d9/x.m1clj"}
             (ex-data e)))
      (is (= {:line 3 :col 3 :file "/tmp/d9/x.m1clj"}
             (select-keys (ex-data (ex-cause e)) [:line :col :file]))
          "the toolkit's error, with its own data, is the cause")))
  (testing "the forms above a failure have run, and the ones below have not"
    (let [seen (atom [])]
      (is (thrown? clojure.lang.Compiler$CompilerException
                   (run/run-string "a()\nboom()\nc()"
                                   {:eval (fn [f] (swap! seen conj f)
                                            (when (= '(boom) f) (throw (ex-info "x" {}))))})))
      (is (= '[(a) (boom)] @seen))))
  ;; P7-R8. What `*default-data-reader-fn*` throws is the program's own
  ;; error: `load` reports it as a read failure with that very object as the
  ;; cause. Its ex-data is not the reader's — a `:line` in it was taken for
  ;; the position (`Syntax error reading source at (999:5)`), and the object
  ;; was replaced by a copy saying `:file nil`.
  (testing "what the program's default data reader throws is the cause, untouched"
    (let [thrown (ex-info "mine" {:line 999 :col 5})
          caught (fn [f] (binding [*default-data-reader-fn* (fn [_ _] (throw thrown))]
                           (try (f) nil (catch Throwable e e))))
          host (caught #(load-string "(def a 1)\n  #foo 1"))
          guest (caught #(run/run-string "def(a 1)\n  #foo 1"))]
      (is (identical? thrown (ex-cause host)))
      (is (identical? thrown (ex-cause guest)))
      (is (= (class host) (class guest)))
      (is (= :read-source (:clojure.error/phase (ex-data host)) (:clojure.error/phase (ex-data guest))))
      (is (not= 999 (:clojure.error/line (ex-data guest))))
      (is (= {:line 999 :col 5} (ex-data (ex-cause guest))))))
  (testing "the prelude is the caller's code and is not wrapped"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"in prelude"
                          (run/run-string "1" {:prelude ['(throw (ex-info "in prelude" {}))]})))))

;; ---------------------------------------------------------------------------
;; Scar (D-10, decided 2026-12-08: maximal parity). The guest reader took a
;; `#?` wherever it was written, so a `.m1clj` ran under `meme run` and
;; `require` whose `.clj` twin — what `meme transpile` writes — the JVM
;; refuses to load. Clojure reads a reader conditional in a `.cljc` and at the
;; REPL, and nowhere else. So does a guest load now: by the host extension
;; the guest file stands for.
;; ---------------------------------------------------------------------------

(deftest a-reader-conditional-is-read-where-clojure-reads-one
  (let [dir (doto (java.io.File/createTempFile "d10" "") (.delete) (.mkdirs))
        file (fn [n text] (let [f (java.io.File. dir n)] (spit f text) (.getPath f)))
        outcome (fn [f] (try [:ok (f)]
                             (catch clojure.lang.Compiler$CompilerException e
                               [(:clojure.error/phase (ex-data e))
                                (re-find #"^Conditional read not allowed" (ex-message (ex-cause e)))])))
        refused [:read-source "Conditional read not allowed"]
        clj "(def a 1)\n #?(:clj (+ a 1) :default :other)\n"
        m1 "def(a 1)\n #?(:clj +(a 1) :default :other)\n"]
    (try
      (binding [*ns* (create-ns 'm1clj-lang.run-test.d10)]
        (refer-clojure)
        (testing "the host: a `.cljc` and nothing else"
          (is (= refused (outcome #(load-file (file "h.clj" clj)))))
          (is (= [:ok 2] (outcome #(load-file (file "h.cljc" clj)))))
          (is (= refused (outcome #(load-string clj)))))
        (testing "a guest file, by the host extension it stands for"
          (is (= refused (outcome #(run/run-file (file "g.m1clj" m1)))))
          (is (= [:ok 2] (outcome #(run/run-file (file "g.m1cljc" m1)))))
          (is (= refused (outcome #(load-file (file "g2.m1clj" m1)))) "through the loader")
          (is (= [:ok 2] (outcome #(load-file (file "g2.m1cljc" m1))))))
        (testing "a string is no `.cljc`, as under `load-string`"
          (is (= refused (outcome #(run/run-string m1))))
          (is (= [:ok 2] (outcome #(run/run-string m1 {:file "/tmp/x.m1cljc"})))
              "unless it is said to come from one")
          (is (= refused (outcome #(run/run-string m1 {:file "/tmp/x.m1clj"}))))
          (is (= [:ok 2] (outcome #(run/run-string m1 {:read-cond :allow})))
              "or the caller asks, with the reader's own option"))
        (testing "nowhere in the source: a discard, a quote, a branch of nothing"
          (doseq [[m1 clj] [["1 #_#?(:clj 2)"        "1 #_#?(:clj 2)"]
                            ["'#?(:clj 2)"           "'#?(:clj 2)"]
                            ["[1 #?@(:cljs [2])]"    "[1 #?@(:cljs [2])]"]
                            ["^#?(:clj :k) []"       "^#?(:clj :k) []"]
                            ["#?(:cljs 1)"           "#?(:cljs 1)"]]]
            (is (= refused (outcome #(load-string clj))) clj)
            (is (= refused (outcome #(run/run-string m1))) m1)))
        (testing "text that only looks like one is text"
          (is (= [:ok "#?(:clj 1)"] (outcome #(run/run-string "\"#?(:clj 1)\""))))
          (is (= [:ok 2] (outcome #(run/run-string "; #?(:clj 1)\n 2"))))))
      (finally
        (remove-ns 'm1clj-lang.run-test.d10)
        (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))
