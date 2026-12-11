(ns clj-lang.printer-test
  "Printer-level tests — exercising seams like style's :slot-renderers
   override.  Output-level behavior lives in formatter/flat_test and
   formatter/canon_test; these tests target specific printer contracts."
  (:require [clojure.test :refer [deftest is testing]]
            #?@(:clj [[clojure.string :as str]
                      [clj-lang.formatter.flat :as fmt]
                      [meme.tools.clj.forms :as forms]])
            [clj-lang.printer :as printer]
            [clj-lang.form-shape :as form-shape]
            [clj-lang.api :as clj]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.ast.nodes :as nodes]
            [meme.tools.render :as render]))

(defn- render
  "Convenience: format a form through the printer and render at `width`."
  ([form width]
   (render form width nil))
  ([form width style]
   (render/layout
    (printer/to-doc form style form-shape/registry)
    width)))

;; ---------------------------------------------------------------------------
;; Default slot renderers — baseline behavior
;; ---------------------------------------------------------------------------

(deftest clause-default-renders-as-pair
  (testing ":clause slot value (a [test value] pair) renders joined by a space"
    (is (= "(cond a 1 b 2)"
           (render '(cond a 1 b 2) ##Inf)))))

(deftest bindings-default-renders-columnar
  (testing ":bindings slot uses columnar pair layout via binding-vector-doc"
    (is (= "(let [x 1 y 2] (+ x y))"
           (render '(let [x 1 y 2] (+ x y)) ##Inf)))))

;; ---------------------------------------------------------------------------
;; Style's :slot-renderers overrides the default
;; ---------------------------------------------------------------------------

(deftest slot-renderer-override-takes-precedence
  (testing "a style with :slot-renderers override replaces the default"
    (let [arrow-clause (fn [value _ctx]
                         (let [[a b] value]
                           (render/doc-cat
                            (render/text (pr-str a))
                            (render/text " => ")
                            (render/text (pr-str b)))))
          style {:slot-renderers {:clause arrow-clause}}]
      (is (= "(cond a => 1 b => 2)"
             (render '(cond a 1 b 2) ##Inf style))))))

(deftest partial-slot-renderer-override-keeps-other-defaults
  (testing "overriding one slot keeps defaults for others"
    (let [boxed-bindings (fn [_value _ctx]
                           (render/text "<bindings>"))
          style {:slot-renderers {:bindings boxed-bindings}}
          result (render '(let [x 1] (cond a 1 b 2)) ##Inf style)]
      (is (re-find #"<bindings>" result))
      (is (re-find #"a 1 b 2" result)))))

(deftest unknown-slot-falls-back-to-to-doc-inner
  (testing "a slot without any renderer (default or override) uses plain recursion"
    (let [custom-registry (assoc form-shape/registry
                                 'my-form (fn [args]
                                            [[:custom-slot (first args)]]))
          doc (printer/to-doc '(my-form 42) nil custom-registry)]
      (is (= "(my-form 42)" (render/layout doc ##Inf))))))

;; ---------------------------------------------------------------------------
;; Reader-sugar in the form path
;;
;; After the AST cutover, the form printer is structural. `(quote x)` still
;; collapses to `'x` because that's canonical Clojure pretty-printing, but
;; `@x`, `#'x`, and `#()` require the AST tier to disambiguate user notation
;; from explicit calls.  Lossless clj→clj round-trip lives in `format-clj`
;; (source-driven, AST-backed).
;; ---------------------------------------------------------------------------

(deftest quote-renders-as-call-in-form-path
  (testing "(quote x) prints structurally; ' sugar requires AST"
    (is (= "(quote x)" (render (list 'quote 'x) ##Inf)))))

(deftest deref-renders-as-call-in-form-path
  (testing "(clojure.core/deref x) prints structurally; @ requires AST"
    (is (re-find #"\(clojure\.core/deref x\)$"
                 (render (list 'clojure.core/deref 'x) ##Inf)))))

(deftest var-renders-as-call-in-form-path
  (testing "(var x) prints structurally; #' requires AST"
    (is (= "(var x)" (render (list 'var 'x) ##Inf)))))

;; ---------------------------------------------------------------------------
;; Metadata preservation through to-doc
;; ---------------------------------------------------------------------------

(deftest user-metadata-renders-as-caret
  (testing "^:private on a symbol round-trips as a caret-prefixed form"
    (let [form (with-meta 'x {:private true})]
      (is (re-find #"\^:private x" (render form ##Inf)))))
  (testing "^{:a 1 :b 2} with an explicit map renders the map"
    (let [form (with-meta 'x {:a 1 :b 2})
          out  (render form ##Inf)]
      (is (re-find #"\^" out))
      (is (re-find #":a 1" out))
      (is (re-find #":b 2" out)))))

(deftest internal-metadata-does-not-leak
  (testing "position keys (:line, :col, :column, :file) are not emitted"
    (let [form (with-meta 'x {:line 1 :col 1 :column 1 :file "f.clj"})]
      (is (= "x" (render form ##Inf))))))

;; ---------------------------------------------------------------------------
;; Anonymous-fn shorthand — AST-only after cutover
;; ---------------------------------------------------------------------------

(deftest anon-fn-renders-as-call-in-form-path
  (testing "(fn [%1] body) in the form path renders as a plain fn call"
    (let [form (list 'fn '[%1] (list 'inc '%1))]
      (is (re-find #"^\(fn " (render form ##Inf))))))

;; Scar tissue (review B7, sovereign copy): clj-lang's printer emits native
;; Clojure, so a non-list anon-fn body that leaves bare % produces the
;; uncompilable (fn [%1] %). Native #(...) always has a LIST body (preserved as
;; #(...)), so this branch is reached only via programmatically-constructed AST
;; (tooling); the fix guards it. Build a CljAnonFn whose body is the bare symbol
;; % and assert the printer normalizes it.
(deftest anon-fn-bare-percent-normalized
  (testing "non-list bare-% anon-fn body normalizes % → %1 (compilable)"
    (let [node (nodes/->CljAnonFn (nodes/->CljSymbol "%" nil nil []) nil nil nil [])
          out  (render node ##Inf)]
      (is (= "(fn* [%1] %1)" out))
      #?(:clj (is (= 5 ((eval (read-string out)) 5)) "compiles to the identity fn")))))

;; Scar tissue (review B5, sovereign copy): ^::foo keeps its :: (auto-resolve
;; was dropped when the chain keyword was rebuilt into a plain map).
(deftest meta-chain-auto-resolve-keyword-preserved
  (testing "^::foo / ^::ns/name keep :: through format-clj"
    (is (re-find #"\^::foo\b" (clj/format-clj "^::foo x" nil)))
    (is (re-find #"\^::ns/name\b" (clj/format-clj "^::ns/name x" nil)))))

;; Scar tissue (review B9, sovereign copy): a leading comment on a binding key
;; must not inflate the columnar key width.
(deftest canon-binding-key-width-excludes-leading-comment
  (let [out (clj/format-clj "(let [x 1\n      ;; comment about y\n      y 2]\n  x)" {:width 40})]
    (is (re-find #"\[x 1\n" out))
    (is (not (re-find #"x {2,}1" out)))
    (is (re-find #";; comment about y" out))))

;; ---------------------------------------------------------------------------
;; Programmatically-constructed AST nodes (:raw nil) must render as their value
;; ---------------------------------------------------------------------------

(deftest raw-less-atom-nodes-render-as-values
  (testing "CljNumber/CljChar AST nodes without :raw render the value, not a map literal"
    (let [num-out  (render (nodes/->CljNumber 42 nil nil []) ##Inf)
          char-out (render (nodes/->CljChar \a nil nil []) ##Inf)]
      (is (= "42" num-out))
      (is (= "\\a" char-out))
      (is (not (re-find #"\{" num-out)) "number node must not render as a map literal")
      (is (not (re-find #"\{" char-out)) "char node must not render as a map literal"))))

;; ---------------------------------------------------------------------------
;; Tagged-literal plain-form branch — portable keyword access (:tag / :form).
;; Sovereign parity with m1clj / m2clj; functional output net for the bb
;; host-interop fix (host .-tag / .-form would throw under native-image). The
;; bb runtime guard is test/examples/tests/16_printer_host_interop.m1clj.
;; ---------------------------------------------------------------------------

(deftest print-tagged-literal
  (testing "unknown tagged literal renders via the plain-form branch (JVM + CLJS)"
    (is (= "#foo/bar [1 2]" (render (tagged-literal 'foo/bar [1 2]) ##Inf)))
    (is (= "#inst \"2024-01-01\"" (render (tagged-literal 'inst "2024-01-01") ##Inf)))))

(deftest print-string-tag-metadata
  (testing "single string tag keeps its string spelling, not ^{:tag \"X\"}"
    (is (= "^\"java.lang.String\" x"
           (render (with-meta 'x {:tag "java.lang.String"}) ##Inf)))
    (is (= "^\"[B\" x" (render (with-meta 'x {:tag "[B"}) ##Inf)))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C3): close-trivia round-trip through the clj-lang printer.
;; Native S-expressions — both call geometry builders hug the close paren,
;; so the close comment must be inserted explicitly before the delimiter.
;; The bb tier only runs .m1clj examples, so a clj-lang-only regression is
;; invisible there; this .cljc scar covers JVM + CLJS.
;; ---------------------------------------------------------------------------

(deftest close-comment-preserved-per-kind
  (testing "comment before a closing delimiter survives and re-reads identically"
    (doseq [src ["(f a b\n ;; close note\n)"
                 "[1 2 3\n ;; close note\n]"
                 "{:a 1\n ;; close note\n}"
                 "#{1 2\n ;; close note\n}"
                 "#:x{:a 1\n ;; close note\n}"
                 "#?(:clj 1 :cljs 2\n ;; close note\n)"
                 "#(inc %\n ;; close note\n)"
                 "(defn foo [x]\n  (+ x 1)\n  ;; tail\n)"]]
      (let [out (clj/format-clj src nil)]
        (is (re-find #";; (close note|tail)" out) (str "comment dropped for: " src))
        (is (= (clj-parser/clj->forms src) (clj-parser/clj->forms out))
            (str "forms changed for: " src "\n got: " out))))))

;; ---------------------------------------------------------------------------
;; Sovereign twin of the M-expression guests' discard scars (F1, RC3a). Until
;; Phase 2 of the 2026-09-26 remediation the M-expression printers collapsed a
;; list of nothing but discards to `()` and re-seated a discard written before
;; the head; clj-lang, with real parens, did neither. A discard is trivia now,
;; written back where it was in every guest, and here verbatim.
;; ---------------------------------------------------------------------------

(deftest discards-print-verbatim-with-no-collapse-and-no-re-seating
  (testing "a headless all-discard list keeps its text"
    (is (= "(#_a #_b)" (clj/format-clj "(#_a #_b)" {:style "flat"})))
    (is (= "(#_a)" (clj/format-clj "(#_a)" {:style "flat"})))
    (is (= [()] (clj-parser/clj->forms (clj/format-clj "(#_a #_b)" {:style "flat"})))
        "and still lowers to the empty list"))
  (testing "a discard before the head stays before the head — no re-seating"
    (is (= "(#_a f x)" (clj/format-clj "(#_a f x)" {:style "flat"})))
    (is (= "(#_a #_b f #_c x)" (clj/format-clj "(#_a #_b f #_c x)" {:style "flat"}))))
  (testing "nested, and inside collections"
    (is (= "((#_a #_b) x)" (clj/format-clj "((#_a #_b) x)" {:style "flat"})))
    (is (= "{:k (#_a #_b)}" (clj/format-clj "{:k (#_a #_b)}" {:style "flat"})))
    (is (= "[1 #_2 3]" (clj/format-clj "[1 #_2 3]" {:style "flat"})))
    (is (= "#{1 #_2 3}" (clj/format-clj "#{1 #_2 3}" {:style "flat"}))))
  (testing "every one of those re-reads to the form the native surface reads"
    (doseq [src ["(#_a #_b)" "(#_a)" "(#_a f x)" "(#_a #_b f #_c x)"
                 "((#_a #_b) x)" "{:k (#_a #_b)}" "[1 #_2 3]" "#{1 #_2 3}"]]
      (is (= (clj-parser/clj->forms src)
             (clj-parser/clj->forms (clj/format-clj src {:style "flat"})))
          src))))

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
       (is (str/starts-with? (fmt/format-forms [(->PrinterTestRec 1 2)]) "#"))
       (is (str/includes? (fmt/format-forms [(->PrinterTestRec 1 2)]) "PrinterTestRec"))
       (is (str/includes? (fmt/format-forms [(->PrinterTestRec 1 2)]) "{:a 1 :b 2}")))
     (testing "a dashed record name is not munged"
       ;; Jolt munges it in the class itself, and the toolkit writes the
       ;; class's name (doc/jolt-gaps.md, JH-4).
       (is (str/includes? (fmt/format-forms [(->Printer-Dashed 1)])
                          #?(:jolt "Printer_Dashed" :clj "Printer-Dashed"))))
     (testing "nested inside a collection"
       (is (str/includes? (fmt/format-forms [{:k (->PrinterTestRec 1 2)}]) "PrinterTestRec")))
     (testing "a plain map is untouched"
       (is (= "{:a 1}" (fmt/format-forms [{:a 1}]))))
     (testing "the toolkit's own sentinel records are NOT tagged literals"
       ;; CljAutoKeyword, CljRaw and friends are records too; rendering one as
       ;; `#meme.tools.clj.forms.CljRaw{…}` would be nonsense.
       (is (= "::foo" (fmt/format-forms [(forms/deferred-auto-keyword "::foo")]))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F4): the head-line split must preserve slot
;; order. See m1clj-lang.printer-test for the full note — the defect was
;; `group-by` in the slot partition, which emitted every head-set slot before
;; every remaining one, so a custom `:head-line-slots #{:params}` rewrote
;; `(defn f [x] x)` as `(defn [x] f x)`. Sovereign copy per guest.
;; ---------------------------------------------------------------------------

(def ^:private reordering-style {:style {:head-line-slots #{:params}}})

(deftest head-line-slots-does-not-reorder-arguments
  (testing "the review's case"
    (is (= "(defn f [x] x)" (clj/format-clj "(defn f [x] x)" reordering-style))))
  (testing "re-reading gives back the same forms — the property that matters"
    (doseq [src ["(defn f [x] x)"
                 "(defn f [x y] (+ x y))"
                 "(fn [x] x)"
                 "(defmacro m [x] x)"
                 "(let [a 1] a)"
                 "(loop [i 0] i)"]]
      (is (= (clj-parser/clj->forms src)
             (clj-parser/clj->forms (clj/format-clj src reordering-style)))
          src))))
