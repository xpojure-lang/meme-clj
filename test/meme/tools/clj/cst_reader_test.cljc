(ns meme.tools.clj.cst-reader-test
  "Isolated unit tests for meme.tools.clj.cst-reader.

   These tests drive the CST reader directly via meme.tools.parser/parse →
   cst-reader/read-forms, bypassing the higher-level stages pipeline and the
   m1clj-lang.api wrappers. Integration-level behavior is covered elsewhere
   (stages_test, reader/*_test) — here we assert that read-forms produces the
   right Clojure values, preserves the right metadata, and raises errors with
   position info for malformed input."
  (:require [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.cst-reader :as cst-reader]
            [meme.tools.clj.forms :as forms]
            [m1clj-lang.grammar :as grammar]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [meme.tools.parser :as pratt]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- read-src
  "Parse source and run cst-reader/read-forms on the resulting CST. Returns
   the vector of forms."
  ([src] (read-src src nil))
  ([src opts] (cst-reader/read-forms (pratt/parse src grammar/grammar) opts)))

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
  (testing "after the AST cutover the form path is plain — order lives on AST"
    (let [s (read1 "#{3 1 2}")]
      (is (= #{1 2 3} s))
      (is (nil? (:m1clj/insertion-order (meta s)))))))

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

(deftest read-var-quote-non-symbol-error
  (let [d (ex-data-of "#'42")]
    (is (some? d))))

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
    (let [form (read1 "^:a ^:b x")]
      (is (true? (:a (meta form))))
      (is (true? (:b (meta form)))))))

(deftest read-meta-on-non-metadatable-error
  (let [d (ex-data-of "^:private 42")]
    (is (some? d))))

;; ---------------------------------------------------------------------------
;; Syntax-quote AST: records survive read-forms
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
    (let [form (first (read1 "[1 #?@(:clj [2 3])]"))]
      ;; The first elt is 1; the record is the second — but vectors read
      ;; verbatim, so read1 here returns the vector. Just grab index 1.
      (is (= 1 form)))
    (let [v (read1 "[1 #?@(:clj [2 3])]")]
      (is (vector? v))
      (is (forms/clj-reader-conditional? (nth v 1)))
      (is (true? (forms/rc-splicing? (nth v 1)))))))

;; ---------------------------------------------------------------------------
;; Anonymous functions
;; ---------------------------------------------------------------------------

(deftest read-anon-fn-single-body
  (let [form (read1 "#(+ %1 %2)")]
    (is (= 'fn (first form)))
    (is (vector? (nth form 1)))
    (is (= 2 (count (nth form 1))))))

(deftest read-anon-fn-rest-arg
  (let [form (read1 "#(apply + %&)")
        params (nth form 1)]
    (is (= '& (nth params (- (count params) 2))))))

(deftest read-anon-fn-empty-body-error
  (let [d (ex-data-of "#()")]
    (is (some? d))))

(deftest read-anon-fn-nested-error
  (let [d (ex-data-of "#(+ #(* %1 2) 1)")]
    (is (some? d))))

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

;; ---------------------------------------------------------------------------
;; Discards and shebang
;; ---------------------------------------------------------------------------

(deftest read-discard-drops-form
  (is (= ['a] (read-src "#_ 1 a"))))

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
;; The `:list` branch (F11)
;;
;; It was literally `:list (list)` — the one delimited branch that read no
;; children and called no `check-closed!`. Under m1clj's grammar the node is
;; produced only by `nud-empty-or-error`, and only once it has already found
;; the `)`, so it is always empty and always closed; that is why returning an
;; empty list looked right. Under the NATIVE Clojure grammar `:list` is every
;; list, so both halves of the omission bite at once.
;; ---------------------------------------------------------------------------

(defn- read-clj-src
  "Read source through the native Clojure grammar — the path that reaches the
   `:list` branch for a non-empty list."
  [src]
  (cst-reader/read-forms (pratt/parse src clj-grammar/grammar) nil))

(deftest list-branch-reads-its-children
  (testing "the children are no longer dropped"
    (is (= ['(+ 1 2)] (read-clj-src "(+ 1 2)")))
    (is (= ['(a)] (read-clj-src "(a)")))
    (is (= ['(a (b c))] (read-clj-src "(a (b c))"))))
  (testing "an empty list is still an empty list"
    (is (= ['()] (read-clj-src "()")))
    (is (= ['()] (read-src "()"))))
  (testing "the m1clj path, which only ever sees `()`, is unchanged"
    (is (= ['()] (read-src "()")))
    (is (= ['(f x)] (read-src "f(x)")))))

(deftest list-branch-checks-for-a-closing-delimiter
  (testing "an unclosed list is :incomplete, not a silently empty one"
    ;; Native grammar only. Under m1clj `(+ 1 2` is a bare-paren ERROR, which
    ;; is why the missing check never showed there — and why the m2clj REPL,
    ;; whose bare parens are valid, classified a lone `(` as :complete and
    ;; evaluated an empty list.
    (let [data (try (read-clj-src "(+ 1 2") nil
                    (catch #?(:clj Throwable :cljs :default) e (ex-data e)))]
      (is (true? (:incomplete data))
          "the REPL reads :incomplete as 'keep reading', not as an error")
      (is (integer? (:line data)))))
  (testing "the sibling branches were already right"
    (is (true? (:incomplete (ex-data-of "[1 2"))))
    (is (true? (:incomplete (ex-data-of "{:a 1"))))))

;; ---------------------------------------------------------------------------
;; find-duplicate's presence contract (2026-09-17 review, F6).
;;
;; The predecessor returned the duplicate element itself, so callers using
;; `when-let` could not distinguish "the duplicate is nil/false" from "there is
;; no duplicate". The vector wrapper is the contract those nine call sites
;; depend on; assert it directly so a future simplification back to a bare
;; return fails here and not in six collection branches.
;; ---------------------------------------------------------------------------

(deftest find-duplicate-returns-presence-not-the-value
  (testing "a falsy duplicate is reported as present"
    (is (= [nil]   (cst-reader/find-duplicate [nil nil])))
    (is (= [false] (cst-reader/find-duplicate [false false])))
    (is (= [nil]   (cst-reader/find-duplicate [:a nil :b nil]))))
  (testing "a truthy duplicate is reported the same way"
    (is (= [:a] (cst-reader/find-duplicate [:a :b :a])))
    (is (= [1]  (cst-reader/find-duplicate [1 2 1]))))
  (testing "no duplicate is nil, including among falsy elements"
    (is (nil? (cst-reader/find-duplicate [])))
    (is (nil? (cst-reader/find-duplicate [nil])))
    (is (nil? (cst-reader/find-duplicate [nil false])))
    (is (nil? (cst-reader/find-duplicate [:a :b]))))
  (testing "the FIRST duplicate is returned, with its original notation"
    (is (= [:a] (cst-reader/find-duplicate [:a :b :b :a])))
    (let [raw (forms/->CljRaw 255 "0xFF")
          [dup] (cst-reader/find-duplicate [raw 255])]
      (is (forms/raw? dup) "the notation-carrying element is preserved for the error message")
      (is (= 255 (cst-reader/canonical-key dup))))))
