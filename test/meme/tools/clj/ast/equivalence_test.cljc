(ns meme.tools.clj.ast.equivalence-test
  "Phase A2 acceptance: prove that the AST tier round-trips through CST
  identically to the existing form-layer reader.

  For every input, we run two pipelines:
    Reference: source → parser → cst-reader/read-forms → forms
    AST:       source → parser → cst->ast → ast->forms → forms

  Both must produce the same forms, including metadata (`:m1clj/*` keys).
  Discrepancies fail the test — they reveal cases the AST tier can't yet
  represent, which become work items before A3 (the public API switch).

  Test inputs use m1clj syntax (every `(...)` has an adjacent head)."
  (:require [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.cst-reader :as cst-reader]
            [meme.tools.parser :as parser]
            [m1clj-lang.grammar :as grammar])
  #?(:clj (:import [java.util.regex Pattern])))

(defn- parse [src]
  (parser/parse src grammar/grammar))

(defn- ref-forms
  ([src] (ref-forms src nil))
  ([src opts] (cst-reader/read-forms (parse src) opts)))

(defn- ast-forms
  ([src] (ast-forms src nil))
  ([src opts]
   (-> (parse src)
       (ast-build/cst->ast opts)
       (ast-lower/ast->forms opts))))

(defn- regex? [x]
  #?(:clj (instance? Pattern x) :cljs (instance? js/RegExp x)))

(defn- forms=
  "Structural + metadata equality, recursing into collections.
  Special-cases regex (Pattern equality is identity-based, so inner regex
  inside a vector would otherwise short-circuit `=` to false at the outer
  level) by comparing str representation."
  [a b]
  (cond
    (and (regex? a) (regex? b))
    (= (str a) (str b))

    (and (coll? a) (coll? b))
    (and (= (type a) (type b))
         (= (count a) (count b))
         (= (meta a) (meta b))
         (every? identity (map forms= a b)))

    :else
    (and (= a b)
         (= (meta a) (meta b)))))

(defn- check-equiv [src]
  (let [r (ref-forms src)
        a (ast-forms src)]
    (is (forms= r a)
        (str "form mismatch on: " (pr-str src)
             "\n  ref: " (pr-str r)
             "\n  ref-meta: " (pr-str (meta r))
             "\n  ast: " (pr-str a)
             "\n  ast-meta: " (pr-str (meta a))))))

;; ---------------------------------------------------------------------------
;; Atomic literals
;; ---------------------------------------------------------------------------

(deftest atoms-equiv
  (doseq [src (concat
                ["nil" "true" "false"
                 "42" "1.5e2" "-3" "0"
                 "\\A" "\\u0041" "\\space"
                 "\"hello\"" "\"hi\\nbye\""
                 "#\"foo\\d+\""
                 "foo" "my.ns/foo" "+"
                 ":kw" ":ns/kw" ":/"
                 "::foo"]
                ;; Hex / BigInt / BigDecimal / Ratio are JVM-only — see PRD.
                #?(:clj ["0x2A" "42N" "1.5M" "1/2"]
                   :cljs []))]
    (testing src
      (check-equiv src))))

;; ---------------------------------------------------------------------------
;; Calls and lists
;; ---------------------------------------------------------------------------

(deftest calls-equiv
  (doseq [src ["()" "f()" "f(x)" "f(x y z)"
               "+(1 2 3)"
               "let([a 1 b 2] +(a b))"
               "if(true 1 2)"
               "defn(greet [name] println(name))"]]
    (testing src
      (check-equiv src))))

;; ---------------------------------------------------------------------------
;; Collections
;; ---------------------------------------------------------------------------

(deftest collections-equiv
  (doseq [src ["[]" "[1 2 3]" "[a [b c]]"
               "{}" "{:a 1 :b 2}"
               "#{}" "#{1 2 3}"
               "[1 \"two\" :three]"
               "{:nested {:k :v}}"]]
    (testing src
      (check-equiv src))))

;; ---------------------------------------------------------------------------
;; Reader sugar — m1clj syntax (no bare parens)
;; ---------------------------------------------------------------------------

(deftest sugar-equiv
  (doseq [src ["'x"
               "'foo(a b)"        ; '(foo a b)
               "@x"
               "@atom(1)"          ; @(atom 1) — but wait, is atom(1) valid?
               "#'foo"
               "`x"
               "`foo(~a ~@b)"
               "#(+ % 1)"
               "#(* %1 %2)"]]
    (testing src
      (check-equiv src))))

;; ---------------------------------------------------------------------------
;; Tagged / reader-cond / namespaced map
;; ---------------------------------------------------------------------------

(deftest dispatch-equiv
  (doseq [src ["#?(:clj 1 :cljs 2)"
               "#?@(:clj [1 2] :cljs [3 4])"
               "#:my.ns{:a 1 :b 2}"
               "#:my.ns{a 1 b 2}"
               "#:my.ns{_/a 1}"
               "#:my.ns{q/x 1}"
               "#::{:a 1}"
               "#inst \"2024-01-01\""
               "#uuid \"00000000-0000-0000-0000-000000000000\""]]
    (testing src
      (check-equiv src))))

;; Scar tissue (review B6): symbol keys in a namespaced map were qualified by
;; NEITHER pipeline, so check-equiv (which only asserts ref == ast) agreed on a
;; WRONG value. Pin the absolute, oracle-matching value so the twins cannot
;; silently re-drift in lockstep.
(deftest namespaced-map-symbol-keys-oracle
  (testing "bare symbol keys are qualified with the map namespace"
    (is (= '[{my.ns/a 1 my.ns/b 2}] (ast-forms "#:my.ns{a 1 b 2}")))
    (is (= '[{my.ns/a 1 my.ns/b 2}] (ref-forms "#:my.ns{a 1 b 2}"))))
  (testing "`_` namespace unqualifies a symbol key"
    (is (= '[{a 1}] (ast-forms "#:my.ns{_/a 1}")))
    (is (= '[{a 1}] (ref-forms "#:my.ns{_/a 1}"))))
  (testing "already-qualified symbol key is preserved"
    (is (= '[{q/x 1}] (ast-forms "#:my.ns{q/x 1}")))
    (is (= '[{q/x 1}] (ref-forms "#:my.ns{q/x 1}")))))

;; Scar tissue (review B7): a % inside a user (fn …) nested in an #() belongs to
;; the OUTER #() (Clojure's #() scoping). The AST tier was correct; the
;; cst-reader (eval) twin mis-scoped it, leaving % unbound. check-equiv pins
;; ref == ast (it diverged before the fix); the direct assertion pins the
;; concrete corrected form.
(deftest anon-fn-nested-user-fn-equiv
  (doseq [src ["#(reduce(fn([_ p] parser(%)) xs))"
               "#(mapv(fn([x] vector(% x)) coll))"]]
    (testing src (check-equiv src)))
  (testing "% binds to the outer #() across a nested user (fn …)"
    (is (= '[(fn [%1] (reduce (fn [_ p] (parser %1)) xs))]
           (ref-forms "#(reduce(fn([_ p] parser(%)) xs))")))))

;; ---------------------------------------------------------------------------
;; Metadata
;; ---------------------------------------------------------------------------

(deftest meta-equiv
  (doseq [src ["^:private foo"
               "^String s"
               "^{:doc \"hi\"} x"
               "^:a ^:b ^:c x"]]
    (testing src
      (check-equiv src))))

;; ---------------------------------------------------------------------------
;; Trivia (comments, whitespace) on metadatable forms — m1clj syntax
;; ---------------------------------------------------------------------------

(deftest trivia-equiv
  (doseq [src [";; top-level comment\nfoo"
               "f(\n  ;; inner\n  bar)"
               "[1 ;; after\n2]"
               "{:k ;; comment\n:v}"]]
    (testing src
      (check-equiv src))))

;; ---------------------------------------------------------------------------
;; Discards — m1clj syntax
;; ---------------------------------------------------------------------------

(deftest discard-equiv
  (doseq [src ["#_x"
               "#_x y"
               "[1 #_2 3]"
               "f(#_arg x)"
               ;; Discards inside map / namespaced-map literals: a `#_` is not a
               ;; form, so it must not flip the even-count parity check. The AST
               ;; build path used to count retained discards and throw a spurious
               ;; "even number of forms" error where cst-reader / read-string
               ;; accept the input.
               "{:a 1 #_:b :c 2}"
               "{:a #_:x 1 :b 2}"
               "{#_:x :a 1 :b 2}"
               "#:foo{:a 1 #_:b :c 2}"
               "#:foo{:a #_:x 1 :b 2}"]]
    (testing src
      (check-equiv src))))

;; ---------------------------------------------------------------------------
;; Real-world snippets — proper m1clj syntax
;; ---------------------------------------------------------------------------

(deftest realistic-equiv
  (let [snippets
        ["ns(my.app :require([clojure.string :as str]))"
         "defn(consume [{:keys [a b]}] +(a b))"
         "->(coll filter(odd?) map(inc))"
         "cond(::done :a ::pending :b)"
         "defprotocol(P foo([this]))"]]
    (doseq [src snippets]
      (testing src
        (check-equiv src)))))

;; ast->form on a CljRoot is a category error — it's a multi-form
;; container, not a form. The Lowerable arm rejects it with a typed
;; ex-info so callers get a clear pointer to ast->forms instead of a
;; cryptic protocol-dispatch failure.
(deftest ast-form-on-root-throws
  (let [root (-> (parse "1 2 3") (ast-build/cst->ast nil))]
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
