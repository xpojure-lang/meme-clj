(ns meme.tools.clj.expander-test
  "Unit tests for meme.tools.clj.expander: syntax-quote expansion and
   CljRaw unwrapping."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [m1clj-lang.api :as lang]
            [m2clj-lang.api :as m2]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.expander :as expander]
            [meme.tools.clj.parser.api :as clj]))

;; ---------------------------------------------------------------------------
;; expand-forms — no-op path (no AST nodes)
;; ---------------------------------------------------------------------------

(deftest expand-forms-passthrough
  (testing "plain forms pass through unchanged"
    (is (= [42] (expander/expand-forms [42])))
    (is (= ['foo] (expander/expand-forms ['foo])))
    (is (= ['(+ 1 2)] (expander/expand-forms ['(+ 1 2)])))
    (is (= [[:a :b]] (expander/expand-forms [[:a :b]])))
    (is (= [{:a 1}] (expander/expand-forms [{:a 1}])))))

;; ---------------------------------------------------------------------------
;; CljRaw unwrapping
;; ---------------------------------------------------------------------------

(deftest expand-forms-unwraps-raw
  (testing "CljRaw at top level is unwrapped to plain value"
    (is (= [255] (expander/expand-forms [(forms/->CljRaw 255 "0xFF")]))))
  (testing "CljRaw nested in a list is unwrapped"
    (let [form (list '+ (forms/->CljRaw 10 "0xA") 1)
          result (first (expander/expand-forms [form]))]
      (is (= 10 (second result))))))

;; ---------------------------------------------------------------------------
;; Syntax-quote expansion via m1clj->forms + expand
;; ---------------------------------------------------------------------------

(deftest expand-syntax-quote-symbol
  (testing "syntax-quote on a symbol produces (quote sym)"
    (let [forms (lang/m1clj->forms "`x")
          expanded (expander/expand-forms forms)]
      (is (= '(quote x) (first expanded))))))

(deftest expand-syntax-quote-list
  (testing "syntax-quote on a list produces seq/concat/list"
    (let [forms (lang/m1clj->forms "`foo(x y)")
          expanded (first (expander/expand-forms forms))]
      ;; Should be (seq (concat (list (quote foo)) (list (quote x)) (list (quote y))))
      (is (seq? expanded))
      (is (= 'clojure.core/seq (first expanded))))))

(deftest expand-syntax-quote-with-unquote
  (testing "unquote inside syntax-quote splices the value"
    (let [forms (lang/m1clj->forms "`foo(~x)")
          expanded (first (expander/expand-forms forms))]
      ;; The expansion should reference x directly (not quoted)
      ;; (seq (concat (list (quote foo)) (list x)))
      (is (seq? expanded))
      ;; Find the concat args and check that x appears unquoted
      (let [concat-form (second expanded)
            args (rest concat-form)]
        ;; First arg: (list (quote foo)) — quoted head
        (is (= '(clojure.core/list (quote foo)) (first args)))
        ;; Second arg: (list x) — unquoted
        (is (= '(clojure.core/list x) (second args)))))))

(deftest expand-syntax-quote-with-unquote-splicing
  (testing "unquote-splicing inside syntax-quote splices the collection"
    (let [forms (lang/m1clj->forms "`foo(~@xs)")
          expanded (first (expander/expand-forms forms))
          ;; (seq (concat (list (quote foo)) xs))
          concat-form (second expanded)]
      ;; First arg: (list (quote foo)) — quoted head
      (is (= '(clojure.core/list (quote foo)) (first (rest concat-form))))
      ;; Second arg: xs — spliced directly
      (is (= 'xs (second (rest concat-form)))))))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- collect-auto-gensyms
  "Walk a form tree and collect all symbols ending in __auto__."
  [form]
  (cond
    (symbol? form)
    (if (re-find #"__auto__$" (name form)) [form] [])

    (seq? form)
    (vec (mapcat collect-auto-gensyms form))

    (vector? form)
    (vec (mapcat collect-auto-gensyms form))

    (map? form)
    (vec (mapcat (fn [[k v]] (concat (collect-auto-gensyms k)
                                     (collect-auto-gensyms v))) form))

    (set? form)
    (vec (mapcat collect-auto-gensyms form))

    :else []))

;; ---------------------------------------------------------------------------
;; Gensym consistency
;; ---------------------------------------------------------------------------

(deftest expand-gensym-consistent
  (testing "x# resolves to the same gensym within one syntax-quote"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "`let([x# 1] x#)")))
          gensyms (collect-auto-gensyms expanded)]
      ;; There should be exactly two occurrences of x__NNN__auto__
      (is (= 2 (count gensyms))
          "expected exactly two gensym occurrences")
      (is (= (first gensyms) (second gensyms))
          "both occurrences of x# must resolve to the same gensym")))
  (testing "multiple distinct gensyms within one syntax-quote are independent"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "`let([x# 1 y# 2] +(x# y#))")))
          gensyms (collect-auto-gensyms expanded)
          distinct-syms (set gensyms)]
      ;; x# and y# should produce two different gensyms, each used twice
      (is (= 4 (count gensyms)) "expected four gensym occurrences (x# x2, y# x2)")
      (is (= 2 (count distinct-syms)) "expected two distinct gensym symbols"))))

;; ---------------------------------------------------------------------------
;; Nested syntax-quote
;; ---------------------------------------------------------------------------

(deftest nested-syntax-quote-expands
  (testing "nested backtick does not crash"
    (let [forms (lang/m1clj->forms "``x")
          expanded (expander/expand-forms forms)]
      (is (seq? (first expanded)) "nested syntax-quote should expand to a seq form")))
  (testing "nested backtick produces double-quoting (code that generates the inner expansion)"
    ;; ``x should produce (seq (concat (list (quote quote)) (list (quote x))))
    ;; which evaluates to (quote x), NOT just x.
    ;; This matches Clojure's behavior where nested backticks add quoting levels.
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "``x")))]
      ;; The expansion should be a seq/concat form, not a bare (quote x)
      (is (= 'clojure.core/seq (first expanded)))
      (let [concat-form (second expanded)
            args (rest concat-form)]
        ;; First arg should quote 'quote': (list (quote quote))
        (is (= '(clojure.core/list (quote quote)) (first args)))
        ;; Second arg should quote 'x': (list (quote x))
        (is (= '(clojure.core/list (quote x)) (second args))))))
  (testing "nested backtick on list produces code that generates inner expansion"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "``foo(x)")))]
      ;; Should be a seq/concat form (outer quoting)
      (is (= 'clojure.core/seq (first expanded)))
      ;; The expansion should contain quoted references to clojure.core/seq, etc.
      ;; i.e. code that reconstructs the inner expansion
      (let [concat-form (second expanded)
            first-arg (second concat-form)]
        ;; First element should be (list (quote clojure.core/seq))
        (is (= '(clojure.core/list (quote clojure.core/seq)) first-arg))))))

;; ---------------------------------------------------------------------------
;; expand-syntax-quotes on individual forms
;; ---------------------------------------------------------------------------

(deftest expand-syntax-quotes-vector
  (testing "vectors inside syntax-quote are preserved as vectors"
    (let [forms (lang/m1clj->forms "`[a b]")
          expanded (first (expander/expand-forms forms))]
      ;; Should produce (apply vector (concat ...))
      (is (seq? expanded))
      (is (= 'clojure.core/apply (first expanded)))
      (is (= 'clojure.core/vector (second expanded))))))

(deftest expand-syntax-quotes-self-quoting
  (testing "keywords, numbers, strings are self-quoting inside syntax-quote"
    (let [forms (lang/m1clj->forms "`:foo")
          expanded (first (expander/expand-forms forms))]
      (is (= :foo expanded)))
    (let [forms (lang/m1clj->forms "`42")
          expanded (first (expander/expand-forms forms))]
      (is (= 42 expanded)))
    (let [forms (lang/m1clj->forms "`\"hello\"")
          expanded (first (expander/expand-forms forms))]
      (is (= "hello" expanded)))))

;; ---------------------------------------------------------------------------
;; Gensym scoping across backtick boundaries
;; ---------------------------------------------------------------------------

(deftest gensym-independence-across-backticks
  (testing "same x# in two separate backticks produces different gensyms"
    (let [exp1 (first (expander/expand-forms (lang/m1clj->forms "`x#")))
          exp2 (first (expander/expand-forms (lang/m1clj->forms "`x#")))
          ;; Each is (quote x__NNN__auto__)
          sym1 (second exp1)
          sym2 (second exp2)]
      (is (re-find #"__auto__$" (name sym1)))
      (is (re-find #"__auto__$" (name sym2)))
      (is (not= sym1 sym2)
          "gensyms from separate syntax-quotes must be independent"))))

(deftest gensym-independence-across-nesting-levels
  (testing "x# in outer backtick and x# in nested backtick get different gensyms"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "`list(x# `x#)")))
          gensyms (collect-auto-gensyms expanded)]
      ;; The outer x# and the inner (nested) x# should be different symbols
      ;; because the nested backtick creates a fresh *gensym-env*
      (is (>= (count gensyms) 2)
          "expected at least two gensym occurrences (outer and inner)")
      (let [distinct-syms (set gensyms)]
        (is (= 2 (count distinct-syms))
            "outer and inner x# must resolve to different gensyms")))))

(deftest gensym-escape-with-unquote-quote
  (testing "~'x# prevents gensym — keeps the literal symbol x#"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "`list(x# ~'x#)")))
          gensyms (collect-auto-gensyms expanded)]
      ;; Only the first x# should be gensym'd; ~'x# remains literal x#
      (is (= 1 (count gensyms))
          "only the unescaped x# should be gensym'd")
      ;; The expansion should contain a reference to the literal symbol x#
      ;; via the unquote path: (list (quote x#)) — not (list (quote x__NNN__auto__))
      (let [concat-form (second expanded)
            args (vec (rest concat-form))
            ;; arg 0: (list (quote list))
            ;; arg 1: (list (quote x__NNN__auto__)) — gensym'd
            ;; arg 2: (list (quote x#)) — literal, via ~'x# which is ~(quote x#)
            escaped-arg (nth args 2)
            escaped-sym (second (second escaped-arg))]
        (is (= 'x# escaped-sym)
            "~'x# should preserve the literal symbol x#")))))

;; ---------------------------------------------------------------------------
;; Nested syntax-quote: double-backtick with unquote cancellation
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest double-backtick-eval
     (testing "``x eval produces (quote x) — double quoting"
       (let [expanded (first (expander/expand-forms (lang/m1clj->forms "``x")))]
         (is (= '(quote x) (eval expanded))
             "eval of ``x should produce (quote x)")))
     (testing "``foo(x) eval produces inner expansion code, second eval produces (foo x)"
       (let [expanded (first (expander/expand-forms (lang/m1clj->forms "``foo(x)")))
             once (eval expanded)]
      ;; First eval yields the inner expansion code (seq/concat form)
         (is (seq? once) "first eval should yield a seq form")
      ;; Second eval of that code produces the actual (foo x) list
         (is (= '(foo x) (eval once))
             "double eval of ``foo(x) should produce (foo x)")))))

(deftest double-backtick-single-unquote
  (testing "``~x — one unquote cancels one backtick level"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "``~x")))]
      ;; Result should be (quote x) — the ~ cancels one `, leaving one `
      (is (= '(quote x) expanded)
          "``~x should expand to (quote x)"))))

(deftest double-backtick-double-unquote
  (testing "``~~x — two unquotes cancel both backtick levels"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "``~~x")))]
      ;; Result should be the bare symbol x
      (is (= 'x expanded)
          "``~~x should expand to the bare symbol x"))))

;; ---------------------------------------------------------------------------
;; Nested syntax-quote with gensyms: macro-writing-macro pattern
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest nested-backtick-gensym-scoping
     (testing "gensym in outer backtick is independent of gensym in inner backtick"
    ;; `list(x# `list(x#)) — the outer x# and inner x# should get different gensyms
    ;; because each backtick level has its own *gensym-env*
       (let [expanded (first (expander/expand-forms (lang/m1clj->forms "`list(x# `list(x#))")))
          ;; Eval the outer expansion to get the data form
             evaled (eval expanded)
          ;; evaled is (list OUTER-GENSYM INNER-CODE)
             outer-sym (second evaled)
             inner-code (nth (seq evaled) 2)
          ;; Eval the inner code to get (list INNER-GENSYM)
             inner-evaled (eval inner-code)
             inner-sym (second inner-evaled)]
         (is (re-find #"__auto__$" (name outer-sym))
             "outer x# should be a gensym")
         (is (re-find #"__auto__$" (name inner-sym))
             "inner x# should be a gensym")
         (is (not= outer-sym inner-sym)
             "outer and inner x# must be different gensyms")))))

;; ---------------------------------------------------------------------------
;; :resolve-symbol option
;; ---------------------------------------------------------------------------

(deftest expand-syntax-quote-with-resolve-symbol
  (testing "resolver namespace-qualifies symbols in syntax-quote"
    (let [resolver (fn [sym] (symbol "my.ns" (name sym)))
          expanded (first (expander/expand-forms
                           (lang/m1clj->forms "`foo(x)")
                           {:resolve-symbol resolver}))
          ;; (seq (concat (list (quote my.ns/foo)) (list (quote my.ns/x))))
          concat-form (second expanded)
          args (vec (rest concat-form))]
      (is (= '(clojure.core/list (quote my.ns/foo)) (nth args 0)))
      (is (= '(clojure.core/list (quote my.ns/x)) (nth args 1)))))
  (testing "without resolver, symbols are not namespace-qualified (documented deviation)"
    (let [expanded (first (expander/expand-forms (lang/m1clj->forms "`foo")))]
      (is (= '(quote foo) expanded)
          "without resolver, `foo stays as foo, not current-ns/foo")))
  #?(:clj
     (testing "nested syntax-quote with resolver matches Clojure behavior"
       ;; RT2-H2: ``x with resolver must produce same eval result as Clojure's ``x.
       ;; Without resolver, symbols are unqualified — this is a documented deviation.
       (require 'm1clj-lang.run)
       (let [resolver (resolve 'm1clj-lang.run/default-resolve-symbol)
             expanded (first (expander/expand-forms
                               (lang/m1clj->forms "``x")
                               {:resolve-symbol resolver}))
             meme-result (eval expanded)
             clj-result (eval (read-string "``x"))]
         (is (= meme-result clj-result)
             "``x with resolver should match Clojure's eval result"))))
  (testing "resolver does not affect gensyms on unqualified symbols"
    (let [resolver (fn [sym] (if (namespace sym) sym (symbol "my.ns" (name sym))))
          expanded (first (expander/expand-forms
                           (lang/m1clj->forms "`x#")
                           {:resolve-symbol resolver}))]
      ;; sq-resolve-symbol is called first, then sq-gensym.
      ;; x# is unqualified → gensym fires BEFORE resolver can qualify it.
      ;; Result: (quote x__NNN__auto__)
      (is (re-find #"__auto__$" (name (second expanded)))
          "unqualified x# should be gensym'd")))
  (testing "namespace-qualified x# is NOT gensym'd (matches Clojure)"
    (let [expanded (first (expander/expand-forms
                           (lang/m1clj->forms "`ns/x#")
                           {}))]
      ;; ns/x# has a namespace, so sq-gensym preserves it literally
      (is (= 'ns/x# (second expanded))
          "ns-qualified x# preserved literally"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: CljReaderConditional must survive expand-syntax-quotes.
;; Bug: on CLJS, CljReaderConditional is a defrecord satisfying map?, so
;; expand-syntax-quotes destructured it into a plain map {form: ... :splicing ...}.
;; Fix: check clj-reader-conditional? before map? in both expand-sq and
;; expand-syntax-quotes.
;; ---------------------------------------------------------------------------

(deftest reader-conditional-survives-expansion
  (testing "reader conditional roundtrips through expander at top level"
    (let [forms (lang/m1clj->forms "#?(:clj 1 :cljs 2)")
          expanded (expander/expand-forms forms)]
      (is (= 1 (count expanded)))
      (is (forms/clj-reader-conditional? (first expanded))
          "reader conditional should survive expand-forms as its original type")))
  (testing "reader conditional inside a list survives expansion"
    (let [forms (lang/m1clj->forms "f(#?(:clj 1 :cljs 2))")
          expanded (expander/expand-forms forms)
          inner (second (first expanded))]
      (is (forms/clj-reader-conditional? inner)
          "nested reader conditional should survive expand-forms")))
  (testing "reader conditional inside syntax-quote survives expand-sq"
    (let [forms (lang/m1clj->forms "`#?(:clj x :cljs y)")
          expanded (expander/expand-forms forms)]
      ;; The expansion should not crash — reader conditional is passed through
      (is (some? expanded)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: a bare ~/~@ nested inside a CljReaderConditional must NOT
;; pass silently through expand-forms. expand-syntax-quotes recurses into
;; RC interiors (see clj-reader-conditional? branch in expand-sq), and the
;; expand-time unquote check fires for any ~ that isn't inside a `.
;; ---------------------------------------------------------------------------

(deftest unquote-inside-rc-detected-during-expansion
  (testing "bare ~ inside a reader-conditional branch is caught at expand time"
    (let [unq (forms/->CljUnquote 'x)
          rc  (forms/make-reader-conditional (list :clj unq) false)]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unquote .~."
            (expander/expand-forms [rc])))))
  (testing "bare ~@ inside a reader-conditional branch is caught at expand time"
    (let [unq (forms/->CljUnquoteSplicing 'xs)
          rc  (forms/make-reader-conditional (list :clj unq) false)]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unquote-splicing .~@."
            (expander/expand-forms [rc]))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-26 Phase 0 review, finding 1): a `~` inside a reader
;; conditional that sits inside a backtick has a backtick. C2 moved the
;; unquote check onto the finished expansion, where tooling mode's quoted
;; `(quote #?(:clj ~x))` — what Clojure's `:preserve` makes of it too — looked
;; like an unconsumed `~x`, so `forms->clj` threw on a common cljc-macro
;; pattern that had converted before C2. The check now counts backtick levels
;; on the source form.
;; ---------------------------------------------------------------------------

(deftest unquote-in-a-reader-conditional-inside-a-backtick-has-a-backtick
  (testing "tooling mode quotes the conditional whole"
    (doseq [src ["`foo(#?(:clj ~x))" "`foo(#?@(:clj [~@xs]))"]]
      (is (string? (lang/forms->clj (lang/m1clj->forms src))) src))
    #?(:clj
       (is (= (str "(clojure.core/seq (clojure.core/concat (clojure.core/list (quote foo))"
                   " (clojure.core/list (quote #?(:clj ~x)))))")
              (lang/forms->clj (lang/m1clj->forms "`foo(#?(:clj ~x))")))))
    (is (string? (m2/forms->clj (m2/m2clj->forms "`foo(#?(:clj ~x :cljs ~y))"))))
    (is (= 1 (count (expander/expand-forms
                      (clj/clj->forms "`(let [a# #?(:clj ~jvm :cljs ~js)] a#)"))))))
  (testing "every unquote with no backtick level left is still rejected"
    (doseq [src ["~x" "#?(:clj ~x)" "'#?(:clj ~x)" "`~~x" "`~~@xs"
                 ;; No syntax-quote looks inside a tagged literal.
                 "`[#foo ~x]"]]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"no matching enclosing syntax-quote"
                            (expander/expand-forms (lang/m1clj->forms src)))
          src)))
  (testing "and every one a level consumes is accepted"
    (is (= ['x] (expander/expand-forms (lang/m1clj->forms "``~~x"))))
    (is (= 1 (count (expander/expand-forms (lang/m1clj->forms "``[~~@xs]"))))))
  (testing "an expansion error still reports ahead of the unquote check"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"must be inside a collection"
                          (expander/expand-forms (lang/m1clj->forms "`~@[~x]"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: syntax-quote preserves metadata on collections (RT3-F3)
;; Previously: `^:foo [1 2] lost metadata — no with-meta emitted.
;; ---------------------------------------------------------------------------

(deftest syntax-quote-preserves-collection-metadata
  (testing "`^:foo [1 2] — metadata on vector preserved via with-meta"
    (let [forms (lang/m1clj->forms "`^:foo [1 2]")
          expanded (expander/expand-forms forms)
          result (first expanded)]
      ;; The expansion should wrap in (with-meta ... {:foo true})
      (is (seq? result) "expansion should be a list form")
      (is (= 'clojure.core/with-meta (first result))
          "should emit with-meta wrapper")))
  (testing "`[1 2] — no metadata, no with-meta"
    (let [forms (lang/m1clj->forms "`[1 2]")
          expanded (expander/expand-forms forms)
          result (first expanded)]
      (is (seq? result))
      (is (not= 'clojure.core/with-meta (first result))
          "should NOT emit with-meta when no user metadata"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: ~@ in set literal rejected in syntax-quote (RT3-F16)
;; Previously: silently accepted and expanded.
;; ---------------------------------------------------------------------------

(deftest splice-in-set-allowed-in-syntax-quote
  (testing "`#{~@xs} — unquote-splice in set (matches Clojure)"
    (let [forms (lang/m1clj->forms "`#{~@xs}")
          expanded (first (expander/expand-forms forms))]
      (is (= 'clojure.core/apply (first expanded)))
      (is (= 'clojure.core/hash-set (second expanded))))))

;; ---------------------------------------------------------------------------
;; RT6-F2: Unquote in syntax-quote must unwrap CljRaw and expand nested SQ.
;; Bug: expand-sq returned (:form unquote) bare, leaving CljRaw records
;; ({:value N :raw "..."}) and CljSyntaxQuote records in the expansion.
;; Eval would see these as maps, not as values/expanded syntax-quotes.
;; Fix: process the inner form through expand-syntax-quotes.
;; ---------------------------------------------------------------------------

(deftest unquote-unwraps-meme-raw-in-syntax-quote
  #?(:clj
     (testing "`~0xFF — hex literal inside unquote must expand to the number"
       (let [forms (lang/m1clj->forms "`~0xFF")
             expanded (expander/expand-forms forms)
             result (first expanded)]
         ;; After expansion, the unquoted value should be the plain number 255,
         ;; not a CljRaw record {value: 255, raw: "0xFF"}
         (is (= 255 result) "unquoted hex literal should expand to plain number"))))
  #?(:clj
     (testing "`~0777 — octal literal inside unquote must expand to the number"
       (let [forms (lang/m1clj->forms "`~0777")
             expanded (expander/expand-forms forms)
             result (first expanded)]
         (is (= 511 result) "unquoted octal literal should expand to plain number")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: empty unquote-splice behavior.
;;
;; An external audit suggested that `(~@[]) expands to (nil) in meme.  That
;; claim was twice wrong:
;;   (a) meme cannot parse `(~@[])` — bare parens without a head are rejected
;;       by meme's core rule ("every (...) needs a head");
;;   (b) Clojure itself returns nil (not ()) for `(~@[]), so even if meme
;;       could parse it, matching Clojure's expansion would be the correct
;;       outcome.
;;
;; For shapes meme CAN express (vectors, sets, calls), empty splices
;; produce the expected empty/minimal collection.  Lock the matrix in
;; so a future expander refactor doesn't break Clojure-compatibility.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest empty-splice-expansion-matrix
     (doseq [[label src expected] [["vector with only empty splice"
                                    "`[~@[]]"
                                    []]
                                   ["vector mixing literal and empty splice"
                                    "`[a ~@[]]"
                                    ;; meme's syntax-quote without a resolver
                                    ;; keeps symbols unqualified — expected is
                                    ;; the quoted unqualified symbol, not `a
                                    ;; (which Clojure's reader would resolve).
                                    '[a]]
                                   ["set with empty splice"
                                    "`#{~@[]}"
                                    #{}]
                                   ["call-form with empty splice evaluates correctly"
                                    "`list(~@[])"
                                    '(list)]
                                   ["vector with non-empty splice"
                                    "`[~@[1 2 3]]"
                                    [1 2 3]]]]
       (testing label
         (let [forms (lang/m1clj->forms src)
               expanded (expander/expand-forms forms)
               value (eval (first expanded))]
           (is (= expected value)
               (str "`" src "` must evaluate to " (pr-str expected))))))))

;; Scar tissue (review B8): a leftover ~/~@ inside a tagged-literal interior
;; (outside any syntax-quote) must be rejected like a bare ~, not leaked into
;; eval; and a regex inside a syntax-quote must be (quote re) on both platforms.
(deftest unquote-inside-tagged-literal-detected
  (testing "a leftover ~ inside a tagged-literal interior is rejected"
    (let [tl (tagged-literal 'foo (forms/->CljUnquote 'x))]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"[Uu]nquote"
                            (expander/expand-forms [tl]))))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"[Uu]nquote"
                          (expander/expand-forms (lang/m1clj->forms "#foo ~bar"))))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"[Uu]nquote"
                          (expander/expand-forms (lang/m1clj->forms "#foo [~bar]")))))
  (testing "~@ inside a tagged literal is also rejected"
    (let [tl (tagged-literal 'foo (forms/->CljUnquoteSplicing 'x))]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"[Uu]nquote"
                            (expander/expand-forms [tl])))))
  (testing "positive regression: a valid tagged literal inside syntax-quote still expands"
    (is (some? (expander/expand-forms (lang/m1clj->forms "`#foo [a b]"))))))

(deftest syntax-quote-regex-is-quoted-on-both-platforms
  (testing "`#\"foo\" expands to (quote <regex>) on JVM and CLJS"
    (let [r (first (expander/expand-forms (lang/m1clj->forms "`#\"foo\"")))]
      (is (seq? r))
      (is (= 'quote (first r)))
      #?(:clj  (is (instance? java.util.regex.Pattern (second r)))
         :cljs (is (instance? js/RegExp (second r)))))))

;; ---------------------------------------------------------------------------
;; Both spellings of an unquote expand alike (RC4 / F3)
;;
;; The printer re-spells an unquote in call-head position as
;; `clojure.core/unquote(f)`, because a `~` there would bind to the whole
;; call. That rewrite is only sound if the expander treats the list spelling
;; the way Clojure's SyntaxQuoteReader does. Each test below fails on a
;; one-line revert of the corresponding expander change.
;; ---------------------------------------------------------------------------

(defn- sq
  "Expand a syntax-quoted form built around `inner`."
  [inner]
  (first (expander/expand-forms [(forms/->CljSyntaxQuote inner)])))

(deftest list-spelled-unquote-expands-like-the-record
  (testing "in head position — the shape RC4 emits"
    (is (= (sq (list (forms/->CljUnquote 'f) 'x))
           (sq (list '(clojure.core/unquote f) 'x)))))
  (testing "in argument position"
    (is (= (sq (list 'f (forms/->CljUnquote 'a)))
           (sq (list 'f '(clojure.core/unquote a))))))
  (testing "standing alone — `(clojure.core/unquote f) is f"
    (is (= (sq (forms/->CljUnquote 'f))
           (sq '(clojure.core/unquote f))))
    (is (= 'f (sq '(clojure.core/unquote f)))))
  (testing "inside a vector, a map value and a set"
    (is (= (sq [(forms/->CljUnquote 'a)]) (sq ['(clojure.core/unquote a)])))
    (is (= (sq {:k (forms/->CljUnquote 'a)}) (sq {:k '(clojure.core/unquote a)})))
    (is (= (sq #{(forms/->CljUnquote 'a)}) (sq #{'(clojure.core/unquote a)}))))
  (testing "an unqualified (unquote f) stays an ordinary list"
    ;; Matches the oracle: `(unquote f) quotes the symbol.
    (is (not= 'f (sq '(unquote f))))))

(deftest list-spelled-unquote-splicing-expands-like-the-record
  (testing "splices inside a list"
    (is (= (sq (list 'f (forms/->CljUnquoteSplicing 'xs)))
           (sq (list 'f '(clojure.core/unquote-splicing xs))))))
  (testing "splices inside a vector and a set"
    (is (= (sq ['a (forms/->CljUnquoteSplicing 'xs)])
           (sq ['a '(clojure.core/unquote-splicing xs)])))
    (is (= (sq #{(forms/->CljUnquoteSplicing 'xs)})
           (sq #{'(clojure.core/unquote-splicing xs)}))))
  (testing "standing alone it RAISES, and the branch order is what makes it"
    ;; The list spelling IS a seq. Below the seq? branch it would expand as
    ;; an ordinary two-element list and this test is the only thing that
    ;; catches the reorder. Clojure raises "unquote-splice not in list" for
    ;; the same input — measured.
    (doseq [form [(forms/->CljUnquoteSplicing 'xs)
                  '(clojure.core/unquote-splicing xs)]]
      (is (thrown? #?(:clj Exception :cljs js/Error) (sq form))
          (pr-str form)))))

;; ---------------------------------------------------------------------------
;; Anon-fn parameters inside syntax-quote (F6)
;;
;; Clojure's reader lowers `#(inc %)` to `(fn* [p1__3299#] …)` — an auto-gensym
;; token — so syntax-quote gensyms it and the result compiles. Every guest here
;; lowers to `(fn* [%1] …)` with `%1` a PLAIN symbol so the printer can
;; reconstruct `#()`, and the expander was namespace-qualifying it into
;; `user/%1`: an illegal parameter name, so a syntax-quoted `#()` produced a
;; form that would not compile.
;; ---------------------------------------------------------------------------

(def ^:private test-resolver
  "Stands in for `meme.tools.clj.run/default-resolve-symbol`, which is
   JVM-only. Qualifies into `user`, except for already-qualified symbols and
   the special forms Clojure's own `SyntaxQuoteReader` leaves alone. A resolver
   has to be injected at all because that is the condition F6 is about: with
   none, the expander qualifies nothing and `user/%1` never appears."
  (let [specials '#{fn* def do if let* loop* recur quote var throw try new
                    set! monitor-enter monitor-exit .}]
    (fn [sym]
      (if (or (qualified-symbol? sym) (contains? specials sym))
        sym
        (symbol "user" (name sym))))))

(defn- sq-of
  "Expand a syntax-quote around `form` and return the expansion."
  [form]
  (first (expander/expand-forms [(forms/->CljSyntaxQuote form)]
                                {:resolve-symbol test-resolver})))

(defn- anon-fn [params body] (list 'fn* params body))

(defn- quoted-syms
  "The symbols a syntax-quote expansion will produce, in source order, read off
   the `(quote sym)` forms in the expansion itself.

   Not by evaluating it: `eval` does not exist on ClojureScript, and the
   expander is portable, so the assertions have to be too. The compile check
   below is the one thing that genuinely needs a JVM."
  [expansion]
  (let [acc (volatile! [])]
    ((fn walk [x]
       (cond
         ;; `fn*` is a special form: it is quoted bare, and it is not what
         ;; these tests count.
         (and (seq? x) (= 'quote (first x)) (symbol? (second x)))
         (when-not (= 'fn* (second x)) (vswap! acc conj (second x)))
         (coll? x) (run! walk x)
         :else nil))
     expansion)
    @acc))

(deftest anon-fn-params-are-gensymmed-not-qualified
  (let [[param body-head body-arg] (quoted-syms (sq-of (anon-fn '[%1] (list 'inc '%1))))]
    (testing "the parameter is not namespace-qualified"
      (is (nil? (namespace param)) (str "parameter was " (pr-str param))))
    (testing "and the body refers to the same symbol"
      (is (= param body-arg)))
    (testing "while everything around it still resolves normally"
      (is (qualified-symbol? body-head)))))

#?(:clj
   (deftest a-syntax-quoted-anon-fn-compiles
     ;; The finding itself: `user/%1` is an illegal parameter name, so the
     ;; emitted form would not macroexpand. `fn*` is a special form the
     ;; expander leaves unresolved and the body is the parameter alone, so
     ;; nothing here depends on the test resolver.
     (let [form (eval (sq-of (list 'fn* '[%1] '%1)))]
       (is (fn? (eval form)))
       (is (= 42 ((eval form) 42))))))

(deftest each-anon-fn-form-gets-its-own-parameters
  ;; Per-anon-fn scope, not per-syntax-quote: Clojure gives two `#()` in one
  ;; syntax-quote different parameters, and a per-syntax-quote scope would
  ;; hand them the same one.
  (let [syms (quoted-syms (sq-of [(anon-fn '[%1] (list 'inc '%1))
                                  (anon-fn '[%1] (list 'dec '%1))]))
        params (filterv #(nil? (namespace %)) syms)]
    (is (= 4 (count params)) (pr-str syms))
    (is (= 2 (count (set params)))
        "two anon fns in one syntax-quote must not share a parameter")))

(deftest a-percent-symbol-outside-an-anon-fn-is-still-resolved
  ;; The case a per-syntax-quote scope gets wrong. Clojure resolves a bare
  ;; `%1` to `user/%1`; it is only special inside `#()`.
  (is (every? qualified-symbol? (quoted-syms (sq-of '%1))))
  (is (every? qualified-symbol? (quoted-syms (sq-of ['%1])))))

(deftest a-nested-fn-shadows-only-what-its-own-vector-binds
  (let [outer (list 'fn* '[%1 %2] (list 'vector (anon-fn '[%1] (list 'inc '%1)) '%2))
        syms (quoted-syms (sq-of outer))
        params (filterv #(nil? (namespace %)) syms)
        ;; [outer-%1 outer-%2 inner-%1 inner-body-ref outer-%2-ref]
        [outer-1 outer-2 inner-1 inner-body-arg outer-2-ref] params]
    (is (= 5 (count params)) (pr-str syms))
    (is (not= outer-1 inner-1) "the inner vector rebinds %1")
    (is (= inner-1 inner-body-arg))
    (is (= outer-2 outer-2-ref)
        "%2 is not rebound, so it still refers to the outer parameter")))

(deftest the-rest-parameter-uses-clojures-base-name
  (let [syms (quoted-syms (sq-of (list 'fn* '[& %&] (list 'count '%&))))
        rest-sym (first (filterv #(nil? (namespace %)) syms))]
    (is (str/starts-with? (name rest-sym) "rest__") (pr-str rest-sym))
    (is (str/ends-with? (name rest-sym) "__auto__") (pr-str rest-sym))))

(deftest a-vector-that-is-not-an-anon-fn-shape-is-left-alone
  ;; The rule keys on shape, so the shape must be narrow. None of these is
  ;; what meme's own `#()` lowering produces.
  (doseq [params ['[x %1] '[%2] '[%1 x]]]
    (let [syms (quoted-syms (sq-of (anon-fn params (list 'identity (first params)))))]
      (is (every? qualified-symbol? syms)
          (str (pr-str params) " -> " (pr-str syms))))))

;; The shape rule matched `fn`, `clojure.core/fn` and `cljs.core/fn` as well as
;; `fn*`, from when `#()` lowered to `(fn …)`. It lowers to `(fn* …)` now (V2),
;; so only that head is the reader's own, and a hand-written `(fn [%1] …)` is
;; qualified as Clojure qualifies it.
(deftest only-the-special-form-head-is-an-anon-fn
  (doseq [head '[fn clojure.core/fn cljs.core/fn]]
    (let [syms (quoted-syms (sq-of (list head '[%1] (list 'inc '%1))))]
      (is (every? qualified-symbol? syms) (str head " -> " (pr-str syms))))))

;; G6-5. `` `[^:k ()] `` dropped the `^:k`: the empty-list branch returned
;; before the metadata wrapper every other collection gets.
(deftest metadata-on-an-empty-list-survives-a-syntax-quote
  (is (= '(clojure.core/with-meta (clojure.core/list)
            (clojure.core/apply clojure.core/hash-map
              (clojure.core/seq (clojure.core/concat (clojure.core/list :k)
                                                     (clojure.core/list (quote true))))))
         (sq-of (with-meta () {:k true}))))
  (is (= '(clojure.core/list) (sq-of ())) "and none is invented"))

;; W10. Metadata on a syntax-quoted form lost every key the expander took for
;; its own: the user's `:file`, `:line` and `:col`, and the position the
;; reader gave the form. `` `^{:col 3} [a] `` lost its `with-meta` whole.
;; Clojure wraps when the map holds more than `:line` and `:column`, and then
;; quotes all of it.
(deftest a-syntax-quoted-form-keeps-its-whole-metadata
  (let [quoted-meta (fn [expansion]
                      (when (= 'clojure.core/with-meta (first expansion))
                        (let [[_ _ [_ _ [_ [_ & items]]]] expansion]
                          (apply hash-map (map #(let [x (second %)] (if (seq? x) (second x) x))
                                               items)))))]
    (is (= {:file "gen.clj" :line 10 :column 7}
           (quoted-meta (sq-of (with-meta '(inc 1) {:file "gen.clj" :line 10 :column 7})))))
    (is (= {:col 3} (quoted-meta (sq-of (with-meta '[a] {:col 3})))))
    (is (= {:k true :line 1 :column 2}
           (quoted-meta (sq-of (with-meta '(f) {:k true :line 1 :column 2})))))
    (testing "a position alone adds nothing"
      (is (= (sq-of '(f)) (sq-of (with-meta '(f) {:line 1 :column 2}))))))
  #?(:clj
     (testing "as Clojure's reader expands it, through a `LineNumberingPushbackReader` as `load`
               reads: the map's keys in its order"
       (doseq [src ["`^{:file \"gen.clj\" :line 10} (inc 1)" "`^{:col 3} [a]" "`(f ^:k ())"
                    "`(f ^:k (a))" "`^:k ^{:line 9} ^:j ()"]]
         (let [resolve-symbol (requiring-resolve 'meme.tools.clj.run/default-resolve-symbol)
               toolkit (first (clj/clj->forms src {:mode :eval :resolve-symbol resolve-symbol}))
               host (read (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. src)))]
           ;; Jolt's syntax-quote drops the metadata (doc/jolt-gaps.md, JR-17).
           #?(:jolt (is (not= host toolkit) (str src ": JR-17 is closed, delete the gap"))
              :clj (is (= host toolkit) src)))))))

;; W75, found by Phase E's end run (`bb fuzz-ci`, the cross-check target). A
;; `^` written on a syntax-quote inside another is on the form the inner one
;; reads to, as `MetaReader` puts it there, and the outer one quotes it with
;; that form: `` `^:a `x `` is `(with-meta … {:a true})`. Tooling forms carry
;; it on the inner record, and expanding them dropped it; the eval path read
;; it as Clojure does.
(deftest metadata-on-a-nested-syntax-quote-is-quoted
  (let [quoted-meta (fn [expansion]
                      (when (= 'clojure.core/with-meta (first expansion))
                        (let [[_ _ [_ _ [_ [_ & items]]]] expansion]
                          (apply hash-map (map #(let [x (second %)] (if (seq? x) (second x) x))
                                               items)))))
        tooling #(first (expander/expand-forms (clj/clj->forms %)))
        cases [["`^:a `x" {:a true}] ["`^:a `[x]" {:a true}] ["`^:a `(f x)" {:a true}]
               ["`^:a ``x" {:a true}] ["`^:a `^:b ~x" {:a true}] ["`^:a `~^:b x" {:b true :a true}]]]
    (doseq [[src m] cases]
      (is (= m (quoted-meta (tooling src))) src))
    #?(:jolt
       ;; Jolt's syntax-quote drops the metadata (doc/jolt-gaps.md, JR-17).
       (doseq [[src] cases]
         (is (nil? (quoted-meta (read-string src))) (str src ": JR-17 is closed, delete the gap")))
       :clj
       (testing "as Clojure's reader expands it"
         (let [resolve-symbol (requiring-resolve 'meme.tools.clj.run/default-resolve-symbol)]
           (doseq [src (conj (mapv first cases) "`[^:a `x {:k ^:b `(f)}]")]
             (is (= (binding [*ns* (the-ns 'user)] (read-string src))
                    (binding [*ns* (the-ns 'user)]
                      (first (expander/expand-forms (clj/clj->forms src)
                                                    {:resolve-symbol resolve-symbol}))))
                 src)))))))

;; Phase E review 2. W10 quotes the whole metadata a user writes on a form in
;; a syntax-quote, `:file`, `:line` and `:col` included. A syntax-quote record
;; in tooling forms carries its own `:line` and `:col`, and the expander took
;; every such key on it for the toolkit's: `` `^{:file "gen.clj"} `x `` lost
;; its `with-meta` through `expand-forms` and `forms->clj`, and
;; `^{:file "f" :line 3} `(a)` its metadata.
(deftest metadata-written-on-a-syntax-quote-is-the-users
  (let [quoted-meta (fn [expansion]
                      (when-let [w (first (filter #(and (seq? %) (= 'clojure.core/with-meta (first %)))
                                                  (tree-seq seq? seq expansion)))]
                        (let [[_ _ [_ _ [_ [_ & items]]]] w]
                          (apply hash-map (map #(let [x (second %)] (if (seq? x) (second x) x))
                                               items)))))
        tooling #(first (expander/expand-forms (clj/clj->forms %)))
        nested [["`^{:file \"gen.clj\"} `x" {:file "gen.clj"}]
                ["`(a ^{:file \"f\"} `b)" {:file "f"}]
                ["`^{:col 3} `[a]" {:col 3}]
                ["`^{:file \"f\" :k 1} `(a)" {:file "f" :k 1}]
                ["`^:a `x" {:a true}]]]
    (doseq [[src m] nested]
      (is (= m (quoted-meta (tooling src))) src))
    (is (= {:file "f" :line 3} (meta (tooling "^{:file \"f\" :line 3} `(a)"))))
    (is (nil? (meta (tooling "`(a)"))) "the record's own position is not the user's")
    #?(:jolt
       ;; Jolt's syntax-quote drops the metadata (doc/jolt-gaps.md, JR-17).
       (doseq [[src] nested]
         (is (nil? (quoted-meta (read-string src))) (str src ": JR-17 is closed, delete the gap")))
       :clj
       (testing "as Clojure's reader expands it"
         (let [resolve-symbol (requiring-resolve 'meme.tools.clj.run/default-resolve-symbol)]
           (doseq [[src] nested]
             (is (= (binding [*ns* (the-ns 'user)] (read-string src))
                    (binding [*ns* (the-ns 'user)]
                      (first (expander/expand-forms (clj/clj->forms src)
                                                    {:resolve-symbol resolve-symbol}))))
                 src)))))))

;; G6-8. A syntax-quote returned a tagged value bare, `` `#inst "…" `` as the
;; Date itself. Clojure quotes everything but a keyword, a number, a character
;; and a string; a bare `#uuid` in code happens to evaluate to itself, a
;; TaggedLiteral or a symbol-holding value does not.
(deftest a-syntax-quote-quotes-what-does-not-evaluate-to-itself
  (let [tl (tagged-literal 'foo 1)
        u #uuid "00000000-0000-0000-0000-000000000000"]
    (is (= (list 'quote tl) (sq-of tl)))
    (is (= (list 'quote u) (sq-of u)))
    (is (= [:k 1 "s" \a] (mapv sq-of [:k 1 "s" \a])) "self-evaluating atoms stay bare")))

;; ---------------------------------------------------------------------------
;; 2026-09-17 F3: a defrecord satisfies `map?`, so every walker's generic map
;; branch returned a plain map and the value lost its runtime type and every
;; protocol implementation it carried. Four rebuild sites, not the two the
;; review named: `walk-rc`, `expand-syntax-quotes`, `expand-sq`, and
;; `walk-anon-fn-body*`. Repairing any one leaves the others.
;;
;; Native reference, measured:
;;   (read-string "#user.R{:a `(x)}")                -> record, `` ` `` expanded
;;   (read-string "#(identity #user.R{:a %})")       -> record, `%` substituted
;;   (read-string {:read-cond :allow} "#user.R{:a #?(:clj 1)}") -> record
;; ---------------------------------------------------------------------------

(defrecord ExpanderWalkRec [a b])

(deftest every-walker-keeps-a-record-a-record
  (let [r (->ExpanderWalkRec 1 2)]
    (testing "expand-syntax-quotes — the review's second cited site"
      (is (record? (expander/expand-syntax-quotes r {})))
      (is (= r (expander/expand-syntax-quotes r {}))))
    (testing "walk-anon-fn-body — a site the review did not name"
      (is (record? (forms/walk-anon-fn-body identity r))))
    (testing "nested inside the collections each walker rebuilds"
      (is (record? (first (expander/expand-syntax-quotes [r] {}))))
      (is (record? (:k (expander/expand-syntax-quotes {:k r} {}))))
      (is (record? (first (expander/expand-syntax-quotes (list r) {})))))
    (testing "a plain map is still a plain map"
      (is (not (record? (expander/expand-syntax-quotes {:a 1} {}))))
      (is (= {:a 1} (expander/expand-syntax-quotes {:a 1} {}))))
    (testing "the toolkit's own sentinel records are NOT user records"
      ;; They are defrecords too, and their branches sit above the new one.
      (is (= 255 (expander/expand-syntax-quotes (forms/->CljRaw 255 "0xFF") {}))))))

(deftest rebuild-record-refuses-to-rewrite-a-basis-key
  ;; `dissoc` of a basis key degrades a record to a plain map — which is the
  ;; silent type loss this helper exists to prevent — so a key rewrite is an
  ;; error rather than a quiet downgrade.
  (let [r (->ExpanderWalkRec 1 2)]
    (is (record? (forms/rebuild-record r identity inc nil))
        "walking values only is fine")
    (is (= 2 (:a (forms/rebuild-record r identity inc nil))))
    (let [e (try (forms/rebuild-record r (constantly :zzz) identity nil) nil
                 (catch #?(:clj Exception :cljs :default) ex ex))]
      (is (some? e) "rewriting a basis key must not silently produce a map")
      (is (str/includes? (ex-message e) "basis key")))))
