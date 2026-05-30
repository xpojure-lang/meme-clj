(ns m1clj-lang.run-test
  "Tests for the m1clj-lang.run module."
  (:require [clojure.test :refer [deftest is testing]]
            [m1clj-lang.api :as lang]
            [m1clj-lang.run :as run]
            [meme.tools.clj.run :as clj-run]))

;; ---------------------------------------------------------------------------
;; run-string
;; ---------------------------------------------------------------------------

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
    (is (= 1 (run/run-string "#?(:clj 1 :cljs 2)")))))

(deftest run-string-reader-conditional-splicing
  (testing "#?@ splices into call arguments"
    (is (= [1 2] (run/run-string "vector(#?@(:clj [1 2] :cljs [3]))")))))

(deftest run-string-reader-conditional-in-syntax-quote
  (testing "` around #? evaluates and returns a symbol (matches Clojure)"
    ;; `x on JVM evals to 'user-ns/x — a symbol whose name is "x".
    (let [result (run/run-string "`#?(:clj x :cljs y)")]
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
  (testing "shebang line is stripped before parsing"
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
