(ns m1clj-lang.printer-test
  "Printer-level tests — exercising seams like style's :slot-renderers
   override.  Output-level behavior lives in formatter/flat_test and
   formatter/canon_test; these tests target specific printer contracts."
  (:require [clojure.test :refer [deftest is testing]]
            #?@(:clj [[clojure.string :as str]
                      [m1clj-lang.formatter.flat :as fmt]
                      [meme.tools.clj.forms :as forms]])
            [m1clj-lang.printer :as printer]
            [m1clj-lang.api :as api]
            [m1clj-lang.form-shape :as form-shape]
            [meme.tools.clj.ast.nodes :as nodes]
            [meme.tools.render :as render]))

(defn- render-at
  "Convenience: format a form through the printer and render at `width`."
  ([form width] (render-at form width nil))
  ([form width style]
   (render/layout
    (printer/to-doc form :m1clj style form-shape/registry)
    width)))

(defn- render-clj
  "Render through the printer in :clj mode."
  [form width]
  (render/layout
   (printer/to-doc form :clj nil form-shape/registry)
   width))

;; ---------------------------------------------------------------------------
;; Default slot renderers — baseline behavior
;; ---------------------------------------------------------------------------

(deftest clause-default-renders-as-pair
  (testing ":clause slot value (a [test value] pair) renders joined by a space"
    ;; cond pairs render as `test value` — not as vector literals
    (is (= "cond(a 1 b 2)"
           (render-at '(cond a 1 b 2) ##Inf)))))

(deftest bindings-default-renders-columnar
  (testing ":bindings slot uses columnar pair layout via binding-vector-doc"
    ;; Flat width — columnar padding is invisible
    (is (= "let([x 1 y 2] +(x y))"
           (render-at '(let [x 1 y 2] (+ x y)) ##Inf)))))

;; ---------------------------------------------------------------------------
;; Style's :slot-renderers overrides the default
;; ---------------------------------------------------------------------------

(deftest slot-renderer-override-takes-precedence
  (testing "a style with :slot-renderers override replaces the default"
    (let [;; Custom :clause renderer that joins with ` => ` instead of a space
          arrow-clause (fn [value _ctx]
                         (let [[a b] value]
                           (render/doc-cat
                            (render/text (pr-str a))
                            (render/text " => ")
                            (render/text (pr-str b)))))
          style {:slot-renderers {:clause arrow-clause}}]
      (is (= "cond(a => 1 b => 2)"
             (render-at '(cond a 1 b 2) ##Inf style))))))

(deftest partial-slot-renderer-override-keeps-other-defaults
  (testing "overriding one slot keeps defaults for others"
    (let [;; Override only :bindings; :clause still uses default
          boxed-bindings (fn [_value _ctx]
                           (render/text "<bindings>"))
          style {:slot-renderers {:bindings boxed-bindings}}
          ;; Form has both :bindings (via let) and :clause (via cond)
          result (render-at '(let [x 1] (cond a 1 b 2)) ##Inf style)]
      ;; bindings slot uses the override; clause default still active
      (is (re-find #"<bindings>" result))
      (is (re-find #"a 1 b 2" result)))))

(deftest unknown-slot-falls-back-to-to-doc-inner
  (testing "a slot without any renderer (default or override) uses plain recursion"
    ;; Add an unregistered slot via a custom form-shape registry.  The slot
    ;; name has no default and no override — printer falls back to
    ;; to-doc-inner, rendering the value as a plain form.
    (let [custom-registry (assoc form-shape/registry
                                 'my-form (fn [args]
                                            [[:custom-slot (first args)]]))
          doc (printer/to-doc '(my-form 42) :m1clj nil custom-registry)]
      (is (= "my-form(42)" (render/layout doc ##Inf))))))

;; ---------------------------------------------------------------------------
;; :m1clj vs :clj mode dispatch — the two notations
;; ---------------------------------------------------------------------------

(deftest mode-dispatch-call-notation
  (testing ":m1clj mode emits head-adjacent call syntax"
    (is (= "f(x y)" (render-at '(f x y) ##Inf))))
  (testing ":clj mode emits S-expression call syntax"
    (is (= "(f x y)" (render-clj '(f x y) ##Inf))))
  (testing "nested calls preserve mode"
    (is (= "f(g(x))"   (render-at  '(f (g x)) ##Inf)))
    (is (= "(f (g x))" (render-clj '(f (g x)) ##Inf)))))

(deftest mode-dispatch-data-literals-agree
  (testing "vectors, maps, sets render identically in both modes"
    (is (= "[1 2 3]" (render-at  '[1 2 3] ##Inf)))
    (is (= "[1 2 3]" (render-clj '[1 2 3] ##Inf)))
    (is (= "{:a 1}"  (render-at  '{:a 1}  ##Inf)))
    (is (= "{:a 1}"  (render-clj '{:a 1}  ##Inf)))))

;; ---------------------------------------------------------------------------
;; Reader-sugar in the form path
;;
;; After the AST cutover, the form printer is structural. `(quote x)` still
;; collapses to `'x` because that's canonical Clojure pretty-printing, but
;; `@x`, `#'x`, and `#()` require the AST tier to disambiguate user notation
;; from explicit calls.  Lossless meme→meme round-trip lives in `format-m1clj`
;; (source-driven, AST-backed).
;; ---------------------------------------------------------------------------

(deftest quote-renders-as-call-in-form-path
  (testing "(quote x) prints structurally; ' sugar requires AST"
    (is (= "quote(x)" (render-at (list 'quote 'x) ##Inf)))))

(deftest deref-renders-as-call-in-form-path
  (testing "(clojure.core/deref x) prints structurally; @ requires AST"
    (is (re-find #"deref\(x\)$"
                 (render-at (list 'clojure.core/deref 'x) ##Inf)))))

(deftest var-renders-as-call-in-form-path
  (testing "(var x) prints structurally; #' requires AST"
    (is (= "var(x)" (render-at (list 'var 'x) ##Inf)))))

;; ---------------------------------------------------------------------------
;; Metadata preservation through to-doc
;; ---------------------------------------------------------------------------

(deftest user-metadata-renders-as-caret
  (testing "^:private on a symbol round-trips as a caret-prefixed form"
    (let [form (with-meta 'x {:private true})]
      (is (re-find #"\^:private x" (render-at form ##Inf)))))
  (testing "^{:a 1 :b 2} with an explicit map renders the map"
    (let [form (with-meta 'x {:a 1 :b 2})
          out  (render-at form ##Inf)]
      (is (re-find #"\^" out))
      (is (re-find #":a 1" out))
      (is (re-find #":b 2" out)))))

(deftest internal-metadata-does-not-leak
  (testing "position keys (:line, :col, :column, :file) are not emitted"
    (let [form (with-meta 'x {:line 1 :col 1 :column 1 :file "f.m1clj"})]
      (is (= "x" (render-at form ##Inf))))))

;; ---------------------------------------------------------------------------
;; Anonymous-fn shorthand — AST-only after cutover
;; ---------------------------------------------------------------------------

(deftest anon-fn-renders-as-call-in-form-path
  (testing "(fn [%1] body) in the form path renders as a plain fn call"
    (let [form (list 'fn '[%1] (list 'inc '%1))]
      (is (re-find #"^fn\(" (render-at form ##Inf))))))

;; ---------------------------------------------------------------------------
;; Programmatically-constructed AST nodes (:raw nil) must render as their value
;; ---------------------------------------------------------------------------

(deftest raw-less-atom-nodes-render-as-values
  (testing "CljNumber/CljChar AST nodes without :raw render the value, not a map literal"
    (let [num-out  (render-at (nodes/->CljNumber 42 nil nil []) ##Inf)
          char-out (render-at (nodes/->CljChar \a nil nil []) ##Inf)]
      (is (= "42" num-out))
      (is (= "\\a" char-out))
      (is (not (re-find #"\{" num-out)) "number node must not render as a map literal")
      (is (not (re-find #"\{" char-out)) "char node must not render as a map literal"))))

;; ---------------------------------------------------------------------------
;; Plain-form TaggedLiteral branch — must use keyword (:tag/:form) access, not
;; host `.-tag`/`.-form` interop (which crashes on bb/GraalVM native-image).
;; This is the host-interop-sensitive path; the bb `test-portable` task runs
;; this ns under Babashka so the branch is exercised on the GraalVM/SCI tier.
;; m2clj-lang and clj-lang carry their own (sovereign) equivalents.
;; ---------------------------------------------------------------------------

(deftest print-tagged-literal
  (testing "unknown tagged literal renders via the plain-form branch (JVM + CLJS)"
    (is (= "#foo/bar [1 2]" (render-at (tagged-literal 'foo/bar [1 2]) ##Inf)))
    (is (= "#inst \"2024-01-01\"" (render-at (tagged-literal 'inst "2024-01-01") ##Inf)))))

;; ---------------------------------------------------------------------------
;; Call heads — the soundness rule (F3)
;;
;; A prefix notation binds to the next complete form INCLUDING its call
;; suffix, so `@f(x)` reads as `@(f x)`. Preserving the user's prefix on a
;; call head therefore emits text whose documented reading is a different
;; form. The printer re-spells where an exact spelling exists and refuses
;; where none does.
;; ---------------------------------------------------------------------------

(deftest prefix-call-heads-are-rewritten-or-refused
  (testing "rewritten to an exact explicit spelling"
    (is (= "clojure.core/deref(f)(x)" (api/clj->m1clj "(@f x)")))
    (is (= "quote(f)(x)"              (api/clj->m1clj "('f x)")))
    (is (= "var(f)(x)"                (api/clj->m1clj "(#'f x)")))
    (testing "and the rewrite nests"
      (is (= "clojure.core/deref(atom(inc))(1)" (api/clj->m1clj "(@(atom inc) 1)")))))
  (testing "rewritten to the list spelling Clojure's own reader produces"
    (is (= "`clojure.core/unquote(f)(x)"          (api/clj->m1clj "`(~f x)")))
    (is (= "`clojure.core/unquote-splicing(f)(x)" (api/clj->m1clj "`(~@f x)"))))
  (testing "refused — no sound spelling exists"
    (doseq [[src notation] [[(str "(" \` "f x)")       "`"]
                            ["(#inst \"2020-01-01\" x)" "#inst"]
                            ["(^{:tag String} f x)"     "^meta"]]]
      (let [e (try (api/clj->m1clj src) nil
                   (catch #?(:clj Throwable :cljs :default) ex ex))]
        (is (some? e) src)
        (when e
          (is (= :m1clj/unrepresentable-head (:type (ex-data e))) src)
          (is (= notation (:notation (ex-data e))) src)
          (is (contains? (ex-data e) :line) src)))))
  (testing ":clj mode passes every notation through — parens delimit the head"
    ;; The seam is mode-gated. An S-expression delimits its own head, so
    ;; there is nothing to rewrite and nothing to refuse, and `m1clj->clj`
    ;; must keep working on sources the m1clj surface refuses.
    (is (= "(^String f x)"
           (render-clj (list (with-meta 'f {:tag 'String}) 'x) ##Inf)))
    (is (= "((clojure.core/deref f) x)"
           (render-clj (list (list 'clojure.core/deref 'f) 'x) ##Inf)))
    (is (= "^{:tag String} (f x)"
           (api/m1clj->clj "^{:tag String} f(x)"))
        "m1clj source whose metadata is on the CALL still converts")))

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

#?(:clj
   (deftest record-call-head-is-refused
     ;; F12 makes a record render `#ns.Rec{…}`, which is tag-prefixed — so a
     ;; record head became unsound the moment records started printing
     ;; correctly. Measured: `#user.Rec {:a 1}(x)` re-reads as
     ;; `#user.Rec ({:a 1} x)`.
     (let [e (try (fmt/format-forms [(list (->PrinterTestRec 1 2) 'x)]) nil
                  (catch Throwable ex ex))]
       (is (some? e))
       (is (= :m1clj/unrepresentable-head (:type (ex-data e))))
       (is (str/includes? (:notation (ex-data e)) "PrinterTestRec")))
     (testing "a record in argument position is fine"
       (is (str/includes? (fmt/format-forms [(list 'f (->PrinterTestRec 1 2))]) "PrinterTestRec")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F4): the head-line split must preserve slot
;; order.
;;
;; `:head-line-slots` selects which slots may share the call head's line on a
;; break. It must not decide which arguments come FIRST. The partition used
;; `group-by`, which emits every selected slot before every remaining one, so
;; `{:style {:head-line-slots #{:params}}}` turned `defn(f [x] x)` into
;; `defn([x] f x)` — valid syntax that re-reads as `(defn [x] f x)`, a
;; different and invalid definition.
;;
;; No shipped style triggers it: every registered form has its head-set slots
;; as a contiguous prefix under canon/style, so `group-by` and `take-while`
;; agreed. But `formatter.canon` and doc/api.md both advertise "a narrower
;; :head-line-slots set" as supported, and that is exactly the shape that
;; breaks. The assertion that matters is the round trip, not the string.
;; ---------------------------------------------------------------------------

(def ^:private reordering-style {:style {:head-line-slots #{:params}}})

(deftest head-line-slots-does-not-reorder-arguments
  (testing "the review's case"
    (is (= "defn(f [x] x)" (api/format-m1clj "defn(f [x] x)" reordering-style))))
  (testing "re-reading gives back the same forms — the property that matters"
    (doseq [src ["defn(f [x] x)"
                 "defn(f [x y] +(x y))"
                 "fn([x] x)"
                 "defmacro(m [x] x)"
                 "let([a 1] a)"
                 "loop([i 0] i)"]]
      (is (= (api/m1clj->forms src)
             (api/m1clj->forms (api/format-m1clj src reordering-style)))
          src)))
  (testing "a narrower set is still a live axis, not silently ignored"
    ;; How much rides on the head line when the form breaks, and each variant
    ;; still re-reads to the same form.
    (let [src "defn(f [a b] body-one body-two body-three body-four)"
          at  (fn [head-set] (api/format-m1clj src {:width 30
                                                    :style {:head-line-slots head-set}}))
          none (at #{})
          name-only (at #{:name})
          name+params (at #{:name :params})]
      (is (not= none name-only))
      (is (not= name-only name+params))
      (doseq [out [none name-only name+params]]
        (is (= (api/m1clj->forms src) (api/m1clj->forms out)) out)))))
