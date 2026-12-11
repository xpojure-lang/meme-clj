(ns meme.tools.clj.ast.lower-test
  "Unit tests for the reader: meme.tools.parser/parse → ast.build/cst->ast →
   ast.lower/ast->forms, driven directly, below the stages pipeline and the
   guest APIs. Integration-level behaviour is covered elsewhere (stages_test,
   reader/*_test); here we assert that lowering produces the right Clojure
   values, preserves the right metadata, and raises errors with position info
   for malformed input.

   Until Phase 1 of the 2026-09-26 remediation the eval path had its own
   reader, `meme.tools.clj.cst-reader`, tested here by `cst_reader_test`;
   `ast/equivalence_test` compared the two. Both are gone, and their cases
   live on below against the one reader."
  (:require [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.forms :as forms]
            [m1clj-lang.grammar :as grammar]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [meme.tools.parser :as pratt]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- read-src
  "Parse m1clj source and lower it. Returns the vector of forms."
  ([src] (read-src src nil))
  ([src opts]
   (-> (pratt/parse src grammar/grammar)
       (ast-build/cst->ast opts)
       (ast-lower/ast->forms opts))))

(defn- read-clj-src
  "Read source through the native Clojure grammar."
  [src]
  (-> (pratt/parse src clj-grammar/grammar)
      (ast-build/cst->ast nil)
      (ast-lower/ast->forms nil)))

(defn- read1
  "Read the single top-level form from src."
  ([src] (read1 src nil))
  ([src opts] (first (read-src src opts))))

(defn- ex-data-of
  "Try to read src; return ex-data of the thrown exception, or nil."
  [src]
  (try (read-src src) nil
       (catch #?(:clj Throwable :cljs :default) e
         (ex-data e))))

;; ---------------------------------------------------------------------------
;; Atoms: symbol, boolean, nil
;; ---------------------------------------------------------------------------

(deftest read-symbol
  (is (= 'foo (read1 "foo")))
  (is (= 'foo/bar (read1 "foo/bar")))
  (is (= '/ (read1 "/"))))

(deftest read-nil-true-false
  (is (nil? (read1 "nil")))
  (is (true? (read1 "true")))
  (is (false? (read1 "false"))))

(deftest read-invalid-slash-symbol
  (testing "symbols starting with / (other than bare /) are rejected with position"
    (let [d (ex-data-of "/foo")]
      (is (some? d))
      (is (= 1 (:line d)))
      (is (= 1 (:col d))))))

;; ---------------------------------------------------------------------------
;; Atoms: keywords
;; ---------------------------------------------------------------------------

(deftest read-keyword-simple
  (is (= :foo (read1 ":foo")))
  (is (= :foo/bar (read1 ":foo/bar")))
  (is (= (keyword "/") (read1 ":/"))))

(deftest read-keyword-malformed
  (testing "bare colon, trailing slash, double-colon inside — all raise with position"
    (doseq [src [":" ":foo/" "::"]]
      (let [d (ex-data-of src)]
        (is (some? d) (str "expected throw for " (pr-str src)))
        (is (integer? (:line d)))
        (is (integer? (:col d)))))))

(deftest read-auto-keyword-with-resolver
  (testing "::kw uses :resolve-keyword opt"
    (let [form (read1 "::foo" {:resolve-keyword (fn [_raw] :resolved/foo)})]
      (is (= :resolved/foo form)))))

(deftest read-namespaced-map-alias-with-resolver
  ;; #::alias{...} resolves the alias to its target namespace via the same
  ;; :resolve-keyword fn as ::alias/kw — previously the raw alias text was
  ;; used verbatim, qualifying keys to the wrong namespace.
  (testing "#::alias{...} resolves the alias"
    (is (= {:clojure.string/a 1 :clojure.string/b 2}
           (read1 "#::str{:a 1 :b 2}" {:resolve-keyword (fn [_raw] :clojure.string/_)}))))
  ;; D4: bare #::{...} resolves to the current ns when a resolver is present,
  ;; just like #::alias. The no-slash `::_` keyword's namespace is the current
  ;; ns; here the stub resolver maps it to :x/_, so keys qualify to :x/…
  (testing "bare #::{...} resolves to the current ns via the resolver"
    (is (= {:x/a 1} (read1 "#::{:a 1}" {:resolve-keyword (fn [_raw] :x/_)}))))
  (testing "bare #::{...} with NO resolver stays unqualified (batch / tooling)"
    (is (= {:a 1} (read1 "#::{:a 1}" nil))))
  (testing "literal #:ns{...} uses the namespace verbatim (no resolution)"
    (is (= {:foo/a 1} (read1 "#:foo{:a 1}" {:resolve-keyword (fn [_raw] :clojure.string/_)}))))
  (testing "no resolver — alias kept verbatim (prior behavior preserved)"
    (is (= {:str/a 1} (read1 "#::str{:a 1}" nil)))))

;; ---------------------------------------------------------------------------
;; Atoms: numbers, strings, chars, regex
;; ---------------------------------------------------------------------------

(deftest read-numbers
  (is (= 42 (read1 "42")))
  (is (= -3 (read1 "-3")))
  (is (= 3.14 (read1 "3.14"))))

(deftest read-string-literal
  (is (= "hi" (read1 "\"hi\"")))
  (is (= "a\nb" (read1 "\"a\\nb\""))))

(deftest read-char
  (is (= \a (read1 "\\a")))
  (is (= \newline (read1 "\\newline"))))

#?(:clj
   (deftest read-regex
     ;; Regex equality is identity on JVM; compare pattern text.
     (is (= "abc" (str (read1 "#\"abc\""))))))

;; ---------------------------------------------------------------------------
;; Collections
;; ---------------------------------------------------------------------------

(deftest read-empty-list-and-call
  (testing "() reads as the empty list"
    (is (= '() (read1 "()"))))
  (testing "f() reads as (f)"
    (is (= '(f) (read1 "f()")))))

(deftest read-call
  (is (= '(+ 1 2) (read1 "+(1 2)")))
  (is (= '(foo bar baz) (read1 "foo(bar baz)"))))

(deftest read-vector
  (is (= [1 2 3] (read1 "[1 2 3]")))
  (is (= [] (read1 "[]")))
  (is (= '[foo "x" :k] (read1 "[foo \"x\" :k]"))))

(deftest read-map
  (is (= {:a 1 :b 2} (read1 "{:a 1 :b 2}")))
  (is (= {} (read1 "{}"))))

(deftest read-map-odd-count-error
  (let [d (ex-data-of "{:a}")]
    (is (some? d))
    (is (integer? (:line d)))))

(deftest read-map-duplicate-key-error
  (let [d (ex-data-of "{:a 1 :a 2}")]
    (is (some? d))))

(deftest read-set
  (is (= #{1 2 3} (read1 "#{1 2 3}")))
  (is (= #{} (read1 "#{}"))))

(deftest read-set-duplicate-error
  (let [d (ex-data-of "#{:a :a}")]
    (is (some? d))))

(deftest read-set-just-builds-a-set
  (testing "the form path is plain — source order lives on the AST"
    (let [s (read1 "#{3 1 2}")]
      (is (= #{1 2 3} s))
      (is (nil? (:m1clj/insertion-order (meta s)))))))

(deftest a-discard-does-not-count-toward-map-parity
  ;; A `#_` is not a form, so it must not flip the even-count check. Build used
  ;; to count retained discards and throw a spurious "even number of forms".
  (doseq [[src expected] [["{:a 1 #_:b :c 2}"      {:a 1 :c 2}]
                          ["{:a #_:x 1 :b 2}"      {:a 1 :b 2}]
                          ["{#_:x :a 1 :b 2}"      {:a 1 :b 2}]
                          ["#:foo{:a 1 #_:b :c 2}" {:foo/a 1 :foo/c 2}]
                          ["#:foo{:a #_:x 1 :b 2}" {:foo/a 1 :foo/b 2}]]]
    (is (= expected (read1 src)) src)))

;; ---------------------------------------------------------------------------
;; Reader-sugar forms: quote, deref, var-quote
;; ---------------------------------------------------------------------------

(deftest read-quote-lowers-to-call
  (let [form (read1 "'x")]
    (is (= '(quote x) form))))

(deftest read-quote-call-and-sugar-converge-in-form-path
  (testing "quote(x) and 'x both lower to the same plain (quote x) form"
    (is (= (read1 "quote(x)") (read1 "'x")))))

(deftest read-deref-lowers-to-call
  (let [form (read1 "@x")]
    (is (= '(clojure.core/deref x) form))))

(deftest read-var-quote-lowers-to-call
  (let [form (read1 "#'foo")]
    (is (= '(var foo) form))))

(deftest read-var-quote-of-a-non-symbol
  ;; A read error until DIFF-6: what a `var` may name is the compiler's rule.
  (is (= '(var 42) (read1 "#'42")))
  (is (= '(var (f x)) (read1 "#'f(x)"))))

;; ---------------------------------------------------------------------------
;; Metadata
;; ---------------------------------------------------------------------------

(deftest read-keyword-meta
  (let [form (read1 "^:private foo")]
    (is (= 'foo form))
    (is (true? (:private (meta form))))))

(deftest read-symbol-tag-meta
  (let [form (read1 "^String x")]
    (is (= 'x form))
    (is (= 'String (:tag (meta form))))))

(deftest read-map-meta
  (let [form (read1 "^{:a 1} x")]
    (is (= 'x form))
    (is (= 1 (:a (meta form))))))

(deftest read-meta-chain-merges
  (testing "multiple ^ annotations merge into the form's metadata map"
    (let [form (read1 "^:a ^:b ^:c x")]
      (is (= {:a true :b true :c true} (meta form))))))

(deftest read-meta-on-non-metadatable-error
  (let [d (ex-data-of "^:private 42")]
    (is (some? d))))

;; ---------------------------------------------------------------------------
;; Syntax-quote: records survive lowering
;; ---------------------------------------------------------------------------

(deftest read-syntax-quote-preserves-record
  (testing "`foo produces a CljSyntaxQuote node (not expanded)"
    (let [form (read1 "`foo")]
      (is (forms/syntax-quote? form))
      (is (= 'foo (:form form))))))

(deftest read-unquote-inside-syntax-quote
  (testing "`~x nests CljUnquote inside CljSyntaxQuote"
    (let [form (read1 "`~x")]
      (is (forms/syntax-quote? form))
      (is (forms/unquote? (:form form))))))

(deftest read-unquote-splicing-inside-syntax-quote
  (testing "`[~@xs] preserves CljUnquoteSplicing inside the vector"
    (let [form (read1 "`[~@xs]")]
      (is (forms/syntax-quote? form))
      (let [inner (:form form)]
        (is (vector? inner))
        (is (some forms/unquote-splicing? inner))))))

;; ---------------------------------------------------------------------------
;; Reader conditionals: records, not materialized
;; ---------------------------------------------------------------------------

(deftest read-reader-conditional-preserves-record
  (testing "#? reads to a CljReaderConditional — no platform materialization"
    (let [form (read1 "#?(:clj 1 :cljs 2)")]
      (is (forms/clj-reader-conditional? form))
      (is (false? (forms/rc-splicing? form)))
      (is (= '(:clj 1 :cljs 2) (forms/rc-form form))))))

(deftest read-splicing-reader-conditional-preserves-record
  (testing "#?@ carries :splicing? true"
    (let [v (read1 "[1 #?@(:clj [2 3])]")]
      (is (vector? v))
      (is (forms/clj-reader-conditional? (nth v 1)))
      (is (true? (forms/rc-splicing? (nth v 1)))))))

(deftest a-map-holding-a-splice-lowers-to-a-deferred-map
  (testing "its entries wait on the platform: a CljDeferredMap, positioned"
    (let [m (read1 "{:x 1 #?@(:clj [:a 1])}")]
      (is (forms/deferred-map? m))
      (is (= 3 (count (:items m))))
      (is (nil? (:qual-ns m)))
      (is (= {:line 1 :col 1} (forms/deferred-map-position m)))))
  (testing "a namespaced one carries the namespace its keys will take"
    (is (= "foo" (:qual-ns (read1 "#:foo{#?@(:clj [:a 1])}"))))))

;; ---------------------------------------------------------------------------
;; Anonymous functions
;; ---------------------------------------------------------------------------

(deftest read-anon-fn-single-body
  (let [form (read1 "#(+(%1 %2))")]
    (is (= 'fn* (first form)))
    (is (vector? (nth form 1)))
    (is (= 2 (count (nth form 1))))))

(deftest read-anon-fn-rest-arg
  (let [form (read1 "#(apply(+ %&))")
        params (nth form 1)]
    (is (= '& (nth params (- (count params) 2))))))

(deftest read-anon-fn-empty-body-error
  (let [d (ex-data-of "#()")]
    (is (some? d))))

(deftest read-anon-fn-nested-error
  (let [d (ex-data-of "#(+(#(*(%1 2)) 1))")]
    (is (some? d))))

;; Scar tissue (review B7): a % inside a user (fn …) nested in an #() belongs
;; to the OUTER #() (Clojure's #() scoping). The eval path's reader
;; mis-scoped it, leaving % unbound, while there were two readers.
(deftest anon-fn-percent-binds-across-a-nested-user-fn
  (is (= '[(fn* [%1] (reduce (fn [_ p] (parser %1)) xs))]
         (read-src "#(reduce(fn([_ p] parser(%)) xs))")))
  (is (= '[(fn* [%1] (mapv (fn [x] (vector %1 x)) coll))]
         (read-src "#(mapv(fn([x] vector(% x)) coll))"))))

;; ---------------------------------------------------------------------------
;; Namespaced maps
;; ---------------------------------------------------------------------------

(deftest read-namespaced-map-qualifies-keys
  (let [form (read1 "#:user{:name \"ada\" :age 40}")]
    (is (map? form))
    (is (contains? form :user/name))
    (is (contains? form :user/age))))

(deftest read-namespaced-map-odd-count-error
  (let [d (ex-data-of "#:user{:a}")]
    (is (some? d))))

;; Scar tissue (review B6): symbol keys in a namespaced map were qualified by
;; NEITHER of the two readers, so a test that only compared them agreed on a
;; WRONG value. Pinned to Clojure's value.
(deftest namespaced-map-symbol-keys-oracle
  (testing "bare symbol keys are qualified with the map namespace"
    (is (= '{my.ns/a 1 my.ns/b 2} (read1 "#:my.ns{a 1 b 2}"))))
  (testing "`_` namespace unqualifies a symbol key"
    (is (= '{a 1} (read1 "#:my.ns{_/a 1}"))))
  (testing "already-qualified symbol key is preserved"
    (is (= '{q/x 1} (read1 "#:my.ns{q/x 1}")))))

;; ---------------------------------------------------------------------------
;; Discards and shebang
;; ---------------------------------------------------------------------------

(deftest read-discard-drops-form
  (is (= ['a] (read-src "#_ 1 a")))
  (is (= [1 3] (read1 "[1 #_2 3]")))
  (is (= '(f x) (read1 "f(#_arg x)"))))

(deftest read-shebang-dropped
  (testing "a #! line at top level is filtered, not emitted"
    (is (= '[42] (read-src "#!/usr/bin/env meme\n42")))))

;; ---------------------------------------------------------------------------
;; Errors: position info and :incomplete tag
;; ---------------------------------------------------------------------------

(deftest read-unclosed-call-incomplete
  (let [d (ex-data-of "foo(")]
    (is (some? d))
    (is (true? (:incomplete d)))))

(deftest read-unclosed-vector-incomplete
  (let [d (ex-data-of "[1 2")]
    (is (some? d))
    (is (true? (:incomplete d)))))

(deftest read-error-carries-line-col
  (let [d (ex-data-of "/foo")]
    (is (= 1 (:line d)))
    (is (= 1 (:col d)))))

;; ---------------------------------------------------------------------------
;; Depth guard
;; ---------------------------------------------------------------------------

(deftest read-depth-guard
  (testing "absurdly-deep input raises instead of stack-overflowing"
    (let [src (str (apply str (repeat 2000 "[")) (apply str (repeat 2000 "]")))
          d (ex-data-of src)]
      (is (some? d))
      (is (integer? (:line d))))))

;; ---------------------------------------------------------------------------
;; Trailing whitespace surfaced via metadata on result vector
;; ---------------------------------------------------------------------------

(deftest read-trailing-whitespace-in-meta
  (let [result (read-src "42\n\n")]
    (is (= [42] (vec result)))
    (is (string? (:trailing-ws (meta result))))))

;; ---------------------------------------------------------------------------
;; The native grammar's `:list` (F11)
;;
;; Under m1clj's grammar the `:list` node is produced only by
;; `nud-empty-or-error`, and only once it has already found the `)`, so it is
;; always empty and always closed. Under the NATIVE Clojure grammar `:list` is
;; every list: the eval path's reader once dropped its children (`(+ 1 2)` read
;; as `()`) and classified an unclosed `(` as complete.
;; ---------------------------------------------------------------------------

(deftest list-branch-reads-its-children
  (testing "the children are read"
    (is (= ['(+ 1 2)] (read-clj-src "(+ 1 2)")))
    (is (= ['(a)] (read-clj-src "(a)")))
    (is (= ['(a (b c))] (read-clj-src "(a (b c))"))))
  (testing "an empty list is an empty list"
    (is (= ['()] (read-clj-src "()")))
    (is (= ['()] (read-src "()"))))
  (testing "the m1clj path, which only ever sees `()`, agrees"
    (is (= ['(f x)] (read-src "f(x)")))))

(deftest list-branch-checks-for-a-closing-delimiter
  (testing "an unclosed list is :incomplete, not a silently empty one"
    (let [data (try (read-clj-src "(+ 1 2") nil
                    (catch #?(:clj Throwable :cljs :default) e (ex-data e)))]
      (is (true? (:incomplete data))
          "the REPL reads :incomplete as 'keep reading', not as an error")
      (is (integer? (:line data)))))
  (testing "the sibling branches"
    (is (true? (:incomplete (ex-data-of "[1 2"))))
    (is (true? (:incomplete (ex-data-of "{:a 1"))))))

;; ---------------------------------------------------------------------------
;; find-duplicate's presence contract (2026-09-17 review, F6).
;;
;; The predecessor returned the duplicate element itself, so callers using
;; `when-let` could not distinguish "the duplicate is nil/false" from "there is
;; no duplicate". The vector wrapper is the contract its call sites depend on;
;; assert it directly so a future simplification back to a bare return fails
;; here and not in every collection branch.
;; ---------------------------------------------------------------------------

(deftest find-duplicate-returns-presence-not-the-value
  (testing "a falsy duplicate is reported as present"
    (is (= [nil]   (ast-lower/find-duplicate [nil nil])))
    (is (= [false] (ast-lower/find-duplicate [false false])))
    (is (= [nil]   (ast-lower/find-duplicate [:a nil :b nil]))))
  (testing "a truthy duplicate is reported the same way"
    (is (= [:a] (ast-lower/find-duplicate [:a :b :a])))
    (is (= [1]  (ast-lower/find-duplicate [1 2 1]))))
  (testing "no duplicate is nil, including among falsy elements"
    (is (nil? (ast-lower/find-duplicate [])))
    (is (nil? (ast-lower/find-duplicate [nil])))
    (is (nil? (ast-lower/find-duplicate [nil false])))
    (is (nil? (ast-lower/find-duplicate [:a :b]))))
  (testing "keys compare with the host's equality, NaN included (M5, R4)"
    (is (nil? (ast-lower/find-duplicate [##NaN])))
    ;; On Jolt one box is not one key (doc/jolt-gaps.md, JH-2).
    #?(:jolt (let [nan (Double/valueOf Double/NaN)]
               (is (nil? (ast-lower/find-duplicate [nan 1 nan])) "JH-2, now one key"))
       :clj (let [nan (Double/valueOf Double/NaN)]
              (is (some? (ast-lower/find-duplicate [nan 1 nan])) "one box is one key")
              (is (nil? (ast-lower/find-duplicate [nan (Double/valueOf Double/NaN)]))
                  "two boxes are two keys, as in Clojure"))
       :cljs (is (nil? (ast-lower/find-duplicate [##NaN 1 ##NaN])))))
  (testing "the FIRST duplicate is returned, with its original notation"
    (is (= [:a] (ast-lower/find-duplicate [:a :b :b :a])))
    (let [raw (forms/->CljRaw 255 "0xFF")
          [dup] (ast-lower/find-duplicate [raw 255])]
      (is (forms/raw? dup) "the notation-carrying element is preserved for the error message")
      (is (= 255 (ast-lower/canonical-key dup))))))

;; ---------------------------------------------------------------------------
;; ast->form on a CljRoot is a category error — it's a multi-form container,
;; not a form. The Lowerable arm rejects it with a typed ex-info so callers
;; get a clear pointer to ast->forms instead of a cryptic protocol-dispatch
;; failure.
;; ---------------------------------------------------------------------------

(deftest ast-form-on-root-throws
  (let [root (-> (pratt/parse "1 2 3" grammar/grammar) (ast-build/cst->ast nil))]
    (is (thrown-with-msg?
         #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
         #"ast->forms"
         (ast-lower/ast->form root)))
    (try
      (ast-lower/ast->form root)
      (is false "expected throw")
      (catch #?(:clj clojure.lang.ExceptionInfo :cljs js/Error) e
        (is (= :meme.tools.clj.ast.lower/root-lowered-as-form
               (:type (ex-data e))))))))

;; I3's census, checked on itself: it passes an intact build and names what a
;; broken one lost. The JVM test tier runs it on every read the suite makes
;; (the `meme.trivia-census` property in deps.edn's `:test` alias).
(deftest the-trivia-census-names-what-build-lost
  (let [cst (pratt/parse "[a ;c\n #_x b]" grammar/grammar)
        root (ast-build/cst->ast cst)
        check #'meme.tools.clj.ast.build/check-census!]
    (is (nil? (check cst root)))
    (let [broken (update-in root [:children 0 :children 1] assoc :trivia [])
          d (try (check cst broken) nil
                 (catch #?(:clj Exception :cljs :default) e (ex-data e)))]
      (is (= :m1clj/trivia-census (:type d)))
      (is (= [[3 :comment]] (vec (:lost d))))
      (is (= [1 0] [(:cst-discards d) (:ast-discards d)])))))

;; G-2 (Phase 2's review). The census compared sets, so trivia hung twice —
;; the M6 class, written twice — passed it.
(deftest the-trivia-census-sees-a-duplicate
  (let [cst (pratt/parse "[a ;c\n b]" clj-grammar/grammar)
        root (ast-build/cst->ast cst)
        comment-entry (first (filter #(= :comment (:type %)) (get-in root [:children 0 :children 1 :trivia])))
        doubled (update-in root [:children 0 :children 0 :trivia] conj comment-entry)
        d (try (#'meme.tools.clj.ast.build/check-census! cst doubled) nil
               (catch #?(:clj Exception :cljs :default) e (ex-data e)))]
    (is (= :m1clj/trivia-census (:type d)))
    (is (seq (:duplicated d)))))

;; H6. The eval path selected for one platform keyword, `:clj` on Babashka,
;; so `#?(:bb …)` was never taken there: `bb meme run` printed the `:clj`
;; branch of a file whose `:bb` branch `bb` itself runs. A host has a SET of
;; features — Babashka's is `#{:bb :clj}` — and Clojure matches them in the
;; order the conditional is written. This namespace runs on the JVM, under
;; Babashka (`bb test-portable`) and on ClojureScript, and each asserts its own.
(deftest eval-mode-selects-for-the-hosts-features
  (let [rd (fn [src] (-> (pratt/parse src clj-grammar/grammar)
                         (ast-build/cst->ast nil)
                         (ast-lower/ast->forms {:mode :eval :read-cond :allow})))
        host #?(:clj (if (System/getProperty "babashka.version") :bb :clj)
                :cljs :cljs)]
    (is (= [host] (rd "#?(:bb :bb :cljs :cljs :clj :clj)")))
    (is (= [(if (= :cljs host) :cljs :clj)] (rd "#?(:clj :clj :bb :bb :cljs :cljs)"))
        "in source order: Babashka takes a :clj branch written first")
    (testing ":features names another set"
      (is (= [:x] (-> (pratt/parse "#?(:bb 1 :clj 2 :mine :x)" clj-grammar/grammar)
                      (ast-build/cst->ast nil)
                      (ast-lower/ast->forms {:mode :eval :read-cond :allow :features #{:mine}})))))))

;; ---------------------------------------------------------------------------
;; A `#?@` at the top level that selects a branch is refused, as `load`
;; refuses it (G6-1) — on every host. Babashka reads one as it reads `#?`,
;; the branch as one form (`bb -e '#?@(:clj [1 2])'` is `[1 2]`), and after
;; Phase 4's review the reader did the same when Babashka ran it (P4-R4).
;; That was a reading rule of Babashka's applied to Clojure source, which the
;; owner declined (D-11, 2026-12-08): a guest file is read by Clojure's rules
;; wherever it runs. This namespace runs under `bb test-portable`, where the
;; refusal below was `[[1 2]]`.
;; ---------------------------------------------------------------------------

(deftest a-top-level-splice-is-refused-on-every-host
  (let [rd (fn [src] (-> (pratt/parse src clj-grammar/grammar)
                         (ast-build/cst->ast {:mode :eval :read-cond :allow :features #{:clj}})
                         (ast-lower/ast->forms {:mode :eval :read-cond :allow :features #{:clj}})))]
    (doseq [src ["#?@(:clj [1 2])" "#?@(:clj (+ 1 2))" "#?@(:clj [])" "1 #?@(:clj [2]) 3"]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                            #"Reader conditional splicing not allowed at the top level"
                            (rd src))
          src))
    (testing "no branch: nothing, on every host"
      (is (= [] (rd "#?@(:cljs [1 2])"))))
    (testing "inside a collection it splices, on every host"
      (is (= [[1 2]] (rd "[#?@(:clj [1 2])]"))))))
