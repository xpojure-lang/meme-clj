(ns m2clj-lang.printer-test
  "Scar tissue: the m2clj printer's bare-paren rendering rule.

   In :m2clj mode, a quoted non-empty list (whether stored as a CljQuote
   AST node or as a plain (quote ...) form) renders as bare-paren
   `(elements)`. Tick-over-list `'(x y z)` is canonicalised away because
   in m2clj source it would mean double-quote.

   In :clj mode, all CljQuote variants render as `'<inner>` (Clojure has
   no bare-paren-as-list notation)."
  (:require [clojure.test :refer [deftest is testing]]
            #?@(:clj [[meme.tools.clj.forms :as forms]])
            [clojure.string :as str]
            [meme.tools.parser :as parser]
            [m2clj-lang.api :as api]
            [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.ast.nodes :as nodes]
            [m2clj-lang.grammar :as grammar]
            [m2clj-lang.api :as m2]
            [m2clj-lang.formatter.flat :as flat]))

(defn- read-forms [src]
  (-> (parser/parse src grammar/grammar)
      (ast-build/cst->ast nil)
      (ast-lower/ast->forms nil)))

(defn- roundtrip
  "Parse src, format as m2clj, re-parse. Return [printed reparsed-forms]."
  [src]
  (let [forms (read-forms src)
        printed (flat/format-forms forms)
        reparsed (read-forms printed)]
    [printed reparsed forms]))

;; ---------------------------------------------------------------------------
;; Plain-form path: (quote ...) special-case
;; ---------------------------------------------------------------------------

(deftest plain-form-quote-of-list-renders-as-bare-paren
  (testing "(quote (x y z)) form → bare paren"
    (is (= "(x y z)" (flat/format-form '(quote (x y z))))))
  (testing "(quote (1 2 3)) form → bare paren"
    (is (= "(1 2 3)" (flat/format-form '(quote (1 2 3))))))
  (testing "(quote (quote x)) form → bare paren containing a symbol"
    (is (= "(quote x)" (flat/format-form '(quote (quote x)))))))

;; Scar tissue (review B4): the bare-paren canonicalisation must fire for
;; quoted LISTS only, never vectors. Before the fix the guard was
;; `(sequential? arg)` — true for vectors — so (quote [1 2 3]) rendered as
;; "(1 2 3)", which re-reads as a quoted LIST, silently corrupting the type.
;; value-equality alone cannot catch this (both read as sequential), so assert
;; the rendered string AND the re-read type.
(deftest plain-form-quote-of-vector-renders-as-tick
  (testing "(quote [1 2 3]) form → '[1 2 3], NOT bare paren"
    (is (= "'[1 2 3]" (flat/format-form '(quote [1 2 3])))))
  (testing "(quote []) empty vector → '[]"
    (is (= "'[]" (flat/format-form '(quote [])))))
  (testing "round-trip preserves the vector type (must not degrade to a list)"
    (let [out      (flat/format-form '(quote [1 2 3]))
          reparsed (m2/m2clj->forms out)]
      (is (= [(list 'quote [1 2 3])] reparsed))
      (is (vector? (second (first reparsed))) "inner must stay a vector")
      (is (not (seq? (second (first reparsed))))))))

(deftest plain-form-quote-of-set-and-map-stay-tick
  (testing "non-sequential quoted collections keep tick notation (guard must not broaden to coll?)"
    (is (= "'#{1}" (flat/format-form '(quote #{1}))))
    (is (= "'{:a 1}" (flat/format-form '(quote {:a 1}))))))

;; Scar tissue (review B7, sovereign copy): :clj-mode non-list anon-fn body must
;; normalize bare % so #(%) emits compilable (fn* [%1] %1), not (fn* [%1] %).
(deftest anon-fn-clj-mode-bare-percent-normalized
  (testing "#(%) → compilable (fn* [%1] %1)"
    (is (= "(fn* [%1] %1)" (m2/m2clj->clj "#(%)")))
    (is (= "(fn* [%1] [%1])" (m2/m2clj->clj "#([%])"))))
  #?(:clj
     (testing "emitted Clojure compiles to an identity fn"
       (is (= 7 ((eval (read-string (m2/m2clj->clj "#(%)"))) 7))))))

;; Scar tissue (review B5, sovereign copy): ^::foo keeps its :: (auto-resolve
;; was dropped when the chain keyword was rebuilt into a plain map).
(deftest meta-chain-auto-resolve-keyword-preserved
  (testing "^::foo / ^::sql/spec keep :: through format-m2clj"
    (is (re-find #"\^::foo\b" (m2/format-m2clj "^::foo x" nil)))
    (is (re-find #"\^::sql/spec\b" (m2/format-m2clj "^::sql/spec x" nil)))))

;; Scar tissue (review B9, sovereign copy): a leading comment on a binding key
;; must not inflate the columnar key width.
(deftest canon-binding-key-width-excludes-leading-comment
  (let [out (m2/format-m2clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})]
    (is (re-find #"\[x 1\n" out))
    (is (not (re-find #"x {2,}1" out)))
    (is (re-find #";; comment about y" out))))

(deftest plain-form-quote-of-symbol-renders-as-tick
  (testing "(quote foo) form → 'foo"
    (is (= "'foo" (flat/format-form '(quote foo)))))
  (testing "(quote :kw) form → ':kw"
    (is (= "':kw" (flat/format-form '(quote :kw)))))
  (testing "(quote 42) form → '42"
    (is (= "'42" (flat/format-form '(quote 42))))))

(deftest plain-form-quote-of-empty-list-renders-as-tick
  (testing "(quote ()) form → '() — bare paren on empty would lose the quote"
    (is (= "'()" (flat/format-form '(quote ()))))))

;; ---------------------------------------------------------------------------
;; AST-driven path: CljQuote rendering
;; ---------------------------------------------------------------------------

(deftest ast-bare-notation-renders-as-bare-paren
  (testing "CljQuote with :bare notation over a non-empty list → (...)"
    (let [list-node (nodes/->CljList
                      [(nodes/->CljSymbol "x" nil nil [])
                       (nodes/->CljSymbol "y" nil nil [])]
                      nil [] [])
          q (nodes/->CljQuote list-node nil [] :bare)]
      (is (= "(x y)" (flat/format-form q))))))

(deftest ast-tick-notation-over-list-canonicalises-to-bare-paren
  (testing ":tick over a non-empty list also renders as bare paren in m2clj mode"
    (let [list-node (nodes/->CljList
                      [(nodes/->CljSymbol "x" nil nil [])]
                      nil [] [])
          q (nodes/->CljQuote list-node nil [] :tick)]
      (is (= "(x)" (flat/format-form q))
          ":tick over list canonicalises — `'(x)` would mean double-quote in m2clj"))))

(deftest ast-tick-over-symbol-stays-tick
  (testing "'foo (CljQuote :tick over CljSymbol) → 'foo"
    (let [sym (nodes/->CljSymbol "foo" nil nil [])
          q (nodes/->CljQuote sym nil [] :tick)]
      (is (= "'foo" (flat/format-form q))))))

;; ---------------------------------------------------------------------------
;; :clj mode never uses bare-paren — Clojure has no such notation
;; ---------------------------------------------------------------------------

(deftest clj-mode-always-emits-tick
  (testing ":clj mode renders (quote (x y z)) as '(x y z)"
    (is (= "'(x y z)" (flat/format-clj ['(quote (x y z))]))))
  (testing ":clj mode renders (quote foo) as 'foo"
    (is (= "'foo" (flat/format-clj ['(quote foo)])))))

;; ---------------------------------------------------------------------------
;; Roundtrip: source → forms → m2clj-print → re-parse → forms
;; ---------------------------------------------------------------------------

(deftest source-roundtrip-bare-paren
  (let [cases ["(x y z)"
               "()"
               "(quote 1 2 3)"
               "+(1 2)"
               "f((a b) c)"
               "let([x 1] (+ x x))"
               "let([x 1] +(x x))"
               "(f(a b) c)"
               "((1 2) 3)"
               "f(() 1)"]]
    (doseq [src cases]
      (testing (str "round-trip: " src)
        (let [[printed reparsed forms] (roundtrip src)]
          (is (= forms reparsed)
              (str "form equality lost: src=" src
                   " printed=" printed
                   " reparsed=" reparsed)))))))

(deftest tick-over-bare-paren-roundtrips-as-double-quote
  (testing "user-written '(x y z) means double-quote in m2clj; print + reparse preserves the form"
    (let [[_ reparsed forms] (roundtrip "'(x y z)")]
      (is (= forms reparsed))
      (is (= [(list 'quote (list 'quote '(x y z)))] forms)
          "the form layer sees the double-quote unambiguously"))))

;; ---------------------------------------------------------------------------
;; The (quote 1 2 3) example — the canonical "this would be illegal in Clojure
;; but is fine as data in m2clj" case
;; ---------------------------------------------------------------------------

(deftest quote-symbol-as-data-roundtrips
  (testing "(quote 1 2 3) — illegal call in Clojure, valid data in m2clj"
    (let [[printed _ forms] (roundtrip "(quote 1 2 3)")]
      (is (= "(quote 1 2 3)" printed))
      (is (= '[(quote (quote 1 2 3))] forms)))))

;; ---------------------------------------------------------------------------
;; Programmatically-constructed AST nodes (:raw nil) must render as their value
;; ---------------------------------------------------------------------------

(deftest raw-less-atom-nodes-render-as-values
  (testing "CljNumber/CljChar AST nodes without :raw render the value, not a map literal"
    (let [num-out  (flat/format-form (nodes/->CljNumber 42 nil nil []))
          char-out (flat/format-form (nodes/->CljChar \a nil nil []))]
      (is (= "42" num-out))
      (is (= "\\a" char-out))
      (is (not (re-find #"\{" num-out)) "number node must not render as a map literal")
      (is (not (re-find #"\{" char-out)) "char node must not render as a map literal"))))

;; ---------------------------------------------------------------------------
;; Tagged-literal plain-form branch — portable keyword access (:tag / :form).
;; Sovereign parity with m1clj / clj-lang; functional output net for the bb
;; host-interop fix (host .-tag / .-form would throw under native-image). The
;; bb runtime guard is test/examples/tests/16_printer_host_interop.m1clj.
;; ---------------------------------------------------------------------------

(deftest print-tagged-literal
  (testing "unknown tagged literal renders via the plain-form branch (JVM + CLJS)"
    (is (= "#foo/bar [1 2]" (flat/format-form (tagged-literal 'foo/bar [1 2]))))
    (is (= "#inst \"2024-01-01\"" (flat/format-form (tagged-literal 'inst "2024-01-01"))))))

(deftest print-string-tag-metadata
  (testing "single string tag keeps its string spelling, not ^{:tag \"X\"}"
    (is (= "^\"java.lang.String\" x"
           (flat/format-form (with-meta 'x {:tag "java.lang.String"}))))
    (is (= "^\"[B\" x" (flat/format-form (with-meta 'x {:tag "[B"}))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C4): a leading comment before a bare paren must live on the
;; synthesized outer CljQuote only, not be duplicated onto the inner CljList.
;; Latent (output is correct today because the printer reads the outer node),
;; but a future walker consuming the inner node's trivia would double-emit it.
;; ---------------------------------------------------------------------------

(deftest bare-list-leading-trivia-not-duplicated
  (testing "the leading comment is on the CljQuote, the inner CljList has none"
    (let [ast        (-> (parser/parse ";lead\n(x y z)" grammar/grammar)
                         (ast-build/cst->ast nil))
          quote-node (first (:children ast))
          inner      (:form quote-node)]
      (is (= :bare (:notation quote-node)))
      (is (instance? meme.tools.clj.ast.nodes.CljList inner))
      (is (seq (:trivia quote-node)) "outer CljQuote carries the leading comment")
      (is (empty? (:trivia inner)) "inner CljList must not duplicate the leading trivia"))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C3): close-trivia round-trip through the m2clj printer.
;;
;; The bare-paren CASE is the one place m2clj's emission genuinely diverges
;; from m1clj: a `CljQuote{:bare}` renders the INNER CljList's children via
;; collection-doc, bypassing the inner node — so the inner CljList's
;; :close-trivia (where the `:bare-list` build attached the close comment)
;; must be threaded in explicitly. This test guards that divergence.
;; ---------------------------------------------------------------------------

(deftest close-comment-preserved-incl-bare-paren
  (testing "comment before a closing delimiter survives and re-reads identically"
    (doseq [src ["(x y z\n ;; bare note\n)"       ; bare-paren — the divergence
                 "[1 2 3\n ;; close note\n]"
                 "{:a 1\n ;; close note\n}"
                 "f(a b\n ;; close note\n)"
                 "#:x{:a 1\n ;; close note\n}"
                 "#?(:clj 1\n ;; close note\n)"
                 "#(inc %\n ;; close note\n)"]]
      (let [out (m2/format-m2clj src nil)]
        (is (re-find #";; (bare|close) note" out) (str "comment dropped for: " src))
        (is (= (m2/m2clj->forms src) (m2/m2clj->forms out))
            (str "forms changed for: " src "\n got: " out))))))

(deftest bare-paren-close-comment-lands-before-close
  (testing "the bare-paren close comment is emitted on its own line before `)`"
    (let [out (m2/format-m2clj "(x y\n ;; tail\n)" nil)]
      (is (re-find #"(?s);; tail.*\)" out) "comment precedes the close paren")
      (is (= (m2/m2clj->forms "(x y\n ;; tail\n)") (m2/m2clj->forms out))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC3a / F1): discards survive the printer — and the m2clj-only
;; discrimination that makes it safe.
;;
;; m2clj has TWO paren spellings, and a discard means something different in
;; each. A node that is ALREADY a bare-paren quote (`CljQuote{:notation :bare}`,
;; or a `(quote <list>)` arriving from Clojure source) keeps its discards
;; verbatim: the paren supplies the quote, so `(#_a #_b)` re-reads to
;; `(quote ())` — the same form, with the text kept.
;;
;; A plain `CljList` holding nothing but discards must not become a bare
;; paren with content. Since Phase 2 a discard is trivia, so that list has no
;; children at all, and a paren with no children is `()` in m2clj — the empty
;; list, discards and all.
;; ---------------------------------------------------------------------------

(deftest a-list-of-discards-keeps-its-form-and-its-text
  ;; Before Phase 2 of the 2026-09-26 remediation a list of nothing but
  ;; discards had no head and collapsed to `()`, text dropped. A discard is
  ;; trivia now: the list is empty and keeps its discards before `)`.
  (testing "from Clojure source: the empty list, written with its discards"
    (is (= "(#_a)" (m2/clj->m2clj "(#_a)")))
    (is (= "(#_a #_b)" (m2/clj->m2clj "(#_a #_b)")))
    (testing "and the form is the EMPTY LIST, not (quote ()): a paren with no
              children is `()` in m2clj, not the bare-paren quote"
      (is (= [()] (m2/m2clj->forms (m2/clj->m2clj "(#_a #_b)"))))
      (is (= (m2/clj->forms "(#_a #_b)")
             (m2/m2clj->forms (m2/clj->m2clj "(#_a #_b)"))))))
  (testing "in m2clj source `(#_a #_b)` is that same empty list"
    (let [out (m2/format-m2clj "(#_a #_b)" nil)]
      (is (= "(#_a #_b)" out))
      (is (= [()] (m2/m2clj->forms out)))))
  (testing "an explicit (quote <list of discards>) from Clojure source"
    (let [out (m2/clj->m2clj "(quote (#_a #_b))")]
      (is (= "'(#_a #_b)" out))
      (is (= (m2/clj->forms "(quote (#_a #_b))") (m2/m2clj->forms out)))))
  (testing "a discard before the head goes in front of the call"
    (is (= "#_a f(x)" (m2/clj->m2clj "(#_a f x)")))
    (is (= "#_a #_b f(#_c x)" (m2/clj->m2clj "(#_a #_b f #_c x)")))
    (is (= [(list 'f 'x)] (m2/m2clj->forms (m2/clj->m2clj "(#_a #_b f #_c x)")))))
  (testing "`(quote #_a x)` collapses, and the discard rides on `x`"
    (let [out (m2/clj->m2clj "(quote #_a x)")]
      (is (= "'#_a x" out))
      (is (= (m2/clj->forms "(quote #_a x)") (m2/m2clj->forms out)))))
  (testing "`(#_a quote x)` does not collapse: `'x` has no place for the discard (C5)"
    (let [out (m2/clj->m2clj "(#_a quote x)")]
      (is (str/includes? out "#_a"))
      (is (= (m2/clj->forms "(#_a quote x)") (m2/m2clj->forms out)))))
  (testing "a lone top-level discard is not erased"
    (is (= "#_a" (m2/clj->m2clj "#_a")))
    (is (= "#_a" (m2/format-m2clj "#_a" nil)))))

;; Scar tissue (RC3a / F19): a leading comment on a call HEAD forced the whole
;; call to break. m2clj inherits m1clj's geometry, so it inherited the bug.
(deftest leading-comment-does-not-explode-a-call-that-fits
  (testing "the commented call stays on one line, like the bare one"
    (is (= ";; a note\nf(1 2)" (m2/format-m2clj ";; a note\nf(1 2)\n" nil)))
    (is (= "f(1 2)" (m2/format-m2clj "f(1 2)\n" nil))))
  (testing "the comment is still emitted and the form is unchanged"
    (let [out (m2/format-m2clj ";; a note\nf(1 2)\n" nil)]
      (is (str/includes? out ";; a note"))
      (is (= (m2/m2clj->forms "f(1 2)") (m2/m2clj->forms out))))))

;; Scar tissue (RC3a / F22): the `:bindings` slot renderer is reached from
;; `slot->doc` without passing through `to-doc-inner`, so the binding vector's
;; leading trivia and :close-trivia were dropped and deleted from disk.
(deftest binding-vector-keeps-close-and-leading-comments
  (testing "a comment trailing the last binding pair, and one before `]`"
    (doseq [src ["let([a 1 ;; ta\n     b 2 ;; tb\n    ]\n  a)"
                 "let([a 1\n     ;; before close\n    ] a)"
                 "let(;; about the bindings\n  [a 1] a)"]]
      (let [out (m2/format-m2clj src nil)]
        (is (re-find #";; (ta|tb|before close|about the bindings)" out)
            (str "comment dropped for: " src))
        (is (= (m2/m2clj->forms src) (m2/m2clj->forms out))
            (str "forms changed for: " src)))))
  (testing "both comments survive, not just the relocated first one"
    (let [out (m2/format-m2clj "let([a 1 ;; ta\n     b 2 ;; tb\n    ]\n  a)" nil)]
      (is (str/includes? out ";; ta"))
      (is (str/includes? out ";; tb"))
      (is (= out (m2/format-m2clj out nil)) "and it is idempotent"))))

;; ---------------------------------------------------------------------------
;; Sovereign twin of m1clj-lang.api-test's F4 scar (RC2a). Same rule, m2clj's
;; own surface and entry points.
;; ---------------------------------------------------------------------------

(deftest anon-fn-clj-output-counts-percent-inside-reader-conditionals
  (testing "F4: arity spans every #? branch, and bare % is renamed"
    (is (= "(fn* [%1 %2] #?(:clj %1 :cljs %2))"
           (m2/m2clj->clj "#(#?(:clj % :cljs %2))" nil))))
  (testing "F4: the emitted text re-reads to the very same form"
    (let [src "#(#?(:clj % :cljs %2))"]
      (is (= (m2/m2clj->forms src)
             (m2/clj->forms (m2/m2clj->clj src nil))))))
  (testing "F4: shapes without a reader conditional are unchanged"
    (is (= "(fn* [] 42)" (m2/m2clj->clj "#(42)" nil)))
    (is (= "(fn* [%1] %1)" (m2/m2clj->clj "#(%)" nil)))))

;; ---------------------------------------------------------------------------
;; Call heads — the soundness rule (F20, F3)
;;
;; m2clj's bare-paren canonicalisation is right everywhere EXCEPT head
;; position. `((quote f) x)` rendered as `'f(x)`, where the tick swallows the
;; whole call and the form comes back as `(quote (f x))` — a case m1clj
;; passed and m2clj failed. That asymmetry is F20, and it is the sovereignty
;; tax made concrete: the same defect family, present in one guest's printer
;; and not the other's, so the fix is a second sovereign copy rather than a
;; lifted module.
;; ---------------------------------------------------------------------------

(deftest quote-head-is-spelled-out-not-re-sugared
  (testing "F20: an explicit (quote f) head keeps its form"
    (is (= "quote(f)(x)" (m2/clj->m2clj "((quote f) x)")))
    (is (= ['((quote f) x)] (m2/m2clj->forms "quote(f)(x)"))))
  (testing "the plain-form path agrees with the AST path"
    (is (= "quote(f)(x)" (flat/format-forms [(list (list 'quote 'f) 'x)]))))
  (testing "a quoted non-empty list head keeps the bare paren — it delimits itself"
    (is (= "(a b)(x)" (m2/clj->m2clj "((quote (a b)) x)")))
    (is (= ['((quote (a b)) x)] (m2/m2clj->forms "(a b)(x)"))))
  (testing "and outside head position nothing changes"
    (is (= "f('g)" (m2/clj->m2clj "(f (quote g))")))
    (is (= "f((a b))" (m2/clj->m2clj "(f (quote (a b)))")))))

(deftest prefix-call-heads-are-rewritten-or-refused
  (testing "rewritten to an exact explicit spelling"
    (is (= "clojure.core/deref(f)(x)" (m2/clj->m2clj "(@f x)")))
    (is (= "quote(f)(x)"              (m2/clj->m2clj "('f x)")))
    (is (= "var(f)(x)"                (m2/clj->m2clj "(#'f x)")))
    (doseq [[src expected] [["(@f x)"  '((clojure.core/deref f) x)]
                            ["('f x)"  '((quote f) x)]
                            ["(#'f x)" '((var f) x)]]]
      (is (= [expected] (m2/m2clj->forms (m2/clj->m2clj src))) src)))
  (testing "rewritten to the list spelling Clojure's own reader produces"
    (is (= "`clojure.core/unquote(f)(x)"           (m2/clj->m2clj "`(~f x)")))
    (is (= "`clojure.core/unquote-splicing(f)(x)"  (m2/clj->m2clj "`(~@f x)"))))
  (testing "refused — no sound spelling exists"
    (doseq [[src notation] [[(str "(" \` "f x)")       "`"]
                            ["(#inst \"2020-01-01\" x)" "#inst"]
                            ["(^{:tag String} f x)"     "^meta"]]]
      (let [e (try (m2/clj->m2clj src) nil
                   (catch #?(:clj Throwable :cljs :default) ex ex))]
        (is (some? e) src)
        (when e
          (is (= :m1clj/unrepresentable-head (:type (ex-data e))) src)
          (is (= notation (:notation (ex-data e))) src)))))
  (testing "self-delimiting heads are untouched"
    (doseq [src ["((var f) x)" "((f g) x)" "(#(inc %) x)" "(#{1} x)"
                 "([] x)" "({} x)" "(\"str\" x)" "(:kw x)" "(1 x)" "(nil x)"]]
      (is (string? (m2/clj->m2clj src)) src))))

;; ---------------------------------------------------------------------------
;; Records render as their tagged literal (F12)
;;
;; A record satisfies `map?`, so without a branch of its own it renders as a
;; plain `{:a 1}` and the tag is gone — silent, permanent loss of the record
;; type on a documented round trip. That is the same class of defect as F1,
;; and it would have been INTRODUCED by the fix for F12, which is what makes
;; `#ns.Rec{…}` read back as a record in the first place.
;;
;; The tag is read off `pr-str`, not the class name: under Babashka every
;; record is a `sci.impl.records.SciRecord`, so `(.getName (class r))` names
;; the wrong thing entirely.
;; ---------------------------------------------------------------------------

#?(:clj (defrecord PrinterTestRec [a b]))
#?(:clj (defrecord Printer-Dashed [a]))

#?(:clj
   (deftest record-renders-as-its-tagged-literal
     (testing "the tag survives"
       (is (str/starts-with? (flat/format-forms [(->PrinterTestRec 1 2)]) "#"))
       (is (str/includes? (flat/format-forms [(->PrinterTestRec 1 2)]) "PrinterTestRec"))
       (is (str/includes? (flat/format-forms [(->PrinterTestRec 1 2)]) "{:a 1 :b 2}")))
     (testing "a dashed record name is not munged"
       ;; Jolt munges it in the class itself, and the toolkit writes the
       ;; class's name (doc/jolt-gaps.md, JH-4).
       (is (str/includes? (flat/format-forms [(->Printer-Dashed 1)])
                          #?(:jolt "Printer_Dashed" :clj "Printer-Dashed"))))
     (testing "nested inside a collection"
       (is (str/includes? (flat/format-forms [{:k (->PrinterTestRec 1 2)}]) "PrinterTestRec")))
     (testing "a plain map is untouched"
       (is (= "{:a 1}" (flat/format-forms [{:a 1}]))))
     (testing "the toolkit's own sentinel records are NOT tagged literals"
       ;; CljAutoKeyword, CljRaw and friends are records too; rendering one as
       ;; `#meme.tools.clj.forms.CljRaw{…}` would be nonsense.
       (is (= "::foo" (flat/format-forms [(forms/deferred-auto-keyword "::foo")]))))))

#?(:clj
   (deftest record-call-head-is-refused
     ;; F12 makes a record render `#ns.Rec{…}`, which is tag-prefixed — so a
     ;; record head became unsound the moment records started printing
     ;; correctly. Measured: `#user.Rec {:a 1}(x)` re-reads as
     ;; `#user.Rec ({:a 1} x)`.
     (let [e (try (flat/format-forms [(list (->PrinterTestRec 1 2) 'x)]) nil
                  (catch Throwable ex ex))]
       (is (some? e))
       (is (= :m1clj/unrepresentable-head (:type (ex-data e))))
       (is (str/includes? (:notation (ex-data e)) "PrinterTestRec")))
     (testing "a record in argument position is fine"
       (is (str/includes? (flat/format-forms [(list 'f (->PrinterTestRec 1 2))]) "PrinterTestRec")))))

;; ---------------------------------------------------------------------------
;; 2026-09-17 F2: canonicalising an explicit `quote(…)` call to its collapsed
;; notation deleted the outer node's close comments — `'x` and `(f x)` have no
;; outer delimiter left to carry them. The list branch was worse than a
;; deletion: it threaded the OUTER node's comments onto the ARGUMENT list's
;; `)`, substituting one comment for the other.
;;
;; Same seam as the raw-children count that already keeps `quote(#_a x)` from
;; collapsing: a notation may be collapsed only when nothing is lost.
;; ---------------------------------------------------------------------------

(deftest quote-collapse-keeps-close-comments
  (let [fmt #(api/format-m2clj % {})]
    (testing "a scalar argument — the outer comment was dropped"
      (let [out (fmt "quote(x ;keep\n)")]
        (is (str/includes? out ";keep"))
        (is (not= "'x" out))))

    (testing "a list argument — the inner comment was replaced by the outer"
      (let [out (fmt "quote(f(x ;inner\n) ;outer\n)")]
        (is (str/includes? out ";inner"))
        (is (str/includes? out ";outer"))))

    (testing "only the inner has a comment — collapse, and carry it"
      (let [out (fmt "quote(f(x ;inner\n))")]
        (is (str/includes? out ";inner"))
        (is (str/starts-with? out "("))))

    (testing "no comments — collapse exactly as before"
      (is (= "'x"      (fmt "quote(x)")))
      (is (= "(f x)"   (fmt "quote(f(x))")))
      (is (= "'[1 2]"  (fmt "quote([1 2])")))
      (is (= "'()"     (fmt "quote(())"))))

    (testing "every case still re-reads to the same forms"
      (doseq [src ["quote(x ;keep\n)" "quote(f(x ;inner\n) ;outer\n)"
                   "quote(f(x ;inner\n))" "quote(x)" "quote(f(x))"]]
        (is (= (api/m2clj->forms src) (api/m2clj->forms (fmt src)))
            (str "forms changed: " src))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F4): the head-line split must preserve slot
;; order. See m1clj-lang.printer-test for the full note — the defect was
;; `group-by` in the slot partition, which emitted every head-set slot before
;; every remaining one, so a custom `:head-line-slots #{:params}` rewrote
;; `defn(f [x] x)` as `defn([x] f x)`. Sovereign copy per guest.
;; ---------------------------------------------------------------------------

(def ^:private reordering-style {:style {:head-line-slots #{:params}}})

(deftest head-line-slots-does-not-reorder-arguments
  (testing "the review's case"
    (is (= "defn(f [x] x)" (api/format-m2clj "defn(f [x] x)" reordering-style))))
  (testing "re-reading gives back the same forms — the property that matters"
    (doseq [src ["defn(f [x] x)"
                 "defn(f [x y] +(x y))"
                 "fn([x] x)"
                 "defmacro(m [x] x)"
                 "let([a 1] a)"
                 "loop([i 0] i)"]]
      (is (= (api/m2clj->forms src)
             (api/m2clj->forms (api/format-m2clj src reordering-style)))
          src))))
