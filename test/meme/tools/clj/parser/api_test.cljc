(ns meme.tools.clj.parser.api-test
  "Public API for the native Clojure parser. Smoke-tests each entry
   point in isolation; deeper coverage of grammar wiring is in
   `meme.tools.clj.parser.grammar-test`."
  (:require [clojure.string]
            [clojure.test :refer [deftest testing is]]
            [meme.tools.clj.forms]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.resolve]))

(deftest parse-string-produces-lossless-cst
  (testing "every top-level form yields a CST node"
    (let [cst (clj-parser/parse-string "(defn f [x] (* x x))")]
      (is (= 1 (count cst)))
      (is (= :list (:node (first cst))))))

  (testing "trailing trivia is preserved on the CST root metadata"
    (let [cst (clj-parser/parse-string "1\n;; tail comment\n")]
      (is (some? (:trivia/after (meta cst)))))))

(deftest clj->ast-returns-CljRoot
  (let [ast (clj-parser/clj->ast "[1 2 3]")]
    (is (instance? meme.tools.clj.ast.nodes.CljRoot ast))
    (is (instance? meme.tools.clj.ast.nodes.CljVector (first (:children ast))))))

(deftest clj->forms-evaluates-to-plain-data
  (testing "primitive forms"
    (is (= [42] (clj-parser/clj->forms "42")))
    (is (= ['(f x y)] (clj-parser/clj->forms "(f x y)")))
    (is (= [[1 2 3]] (clj-parser/clj->forms "[1 2 3]"))))

  (testing "shebang preamble is stripped before parsing"
    (let [src "#!/usr/bin/env clojure\n(println \"hi\")"
          forms (clj-parser/clj->forms src)]
      (is (= 1 (count forms)))
      (is (= 'println (first (first forms))))))

  (testing "BOM preamble is stripped"
    (let [src (str (char 0xFEFF) "(+ 1 2)")
          forms (clj-parser/clj->forms src)]
      (is (= ['(+ 1 2)] forms)))))

(deftest opts-grammar-override
  (testing "a caller can supply an alternate grammar"
    ;; We pass m1clj's grammar shape (loaded only on JVM in this test) to
    ;; verify the override is respected. Using clj's grammar by default
    ;; means `f(x)` is two forms; m1clj's makes it a call.
    #?(:clj
       (let [m1clj-grammar @(requiring-resolve 'm1clj-lang.grammar/grammar)
             ast (clj-parser/clj->ast "f(x)" {:grammar m1clj-grammar})
             forms (clj-parser/clj->forms "f(x)" {:grammar m1clj-grammar})]
         (is (= 1 (count (:children ast))))
         (is (= ['(f x)] forms)))
       :cljs (is true))))

(deftest opts-resolve-number-reads-a-guests-numbers
  ;; A guest whose numbers are not Clojure's passes its own reader for a
  ;; number token (the Jolt guest's digit separators). Without it, the
  ;; token is Clojure's, and that is refused.
  (let [ungrouped (fn [raw _loc]
                    (let [v (meme.tools.clj.resolve/resolve-number
                             (clojure.string/replace raw "_" "") nil)]
                      (meme.tools.clj.forms/->CljRaw
                       (if (meme.tools.clj.forms/raw? v) (:value v) v) raw)))]
    (is (thrown? #?(:clj Exception :cljs :default) (clj-parser/clj->forms "1_000")))
    (testing "the value for eval, the spelling for tooling"
      (is (= [1000] (clj-parser/clj->forms "1_000" {:mode :eval :resolve-number ungrouped})))
      (is (= "1_000" (:raw (first (clj-parser/clj->forms "1_000" {:resolve-number ungrouped}))))))
    (testing "the AST keeps both"
      (is (= [1000 "1_000"]
             ((juxt :value :raw)
              (first (:children (clj-parser/clj->ast "1_000" {:resolve-number ungrouped})))))))
    (testing "every number token, inside a form and as a map key"
      (is (= ['(f 1000 [2000]) {3000 :k}]
             (clj-parser/clj->forms "(f 1_000 [2_000]) {3_000 :k}"
                                    {:mode :eval :resolve-number ungrouped}))))
    (testing "an AST read with it lowers to eval forms without it: they take the value"
      ;; Lowering read the spelling again in every mode, with Clojure's
      ;; reader unless the opts named the guest's, so a caller lowering a
      ;; guest's AST with opts of its own was refused `1_000`.
      (let [ast (clj-parser/clj->ast "[1_000 0xFF]" {:resolve-number ungrouped})]
        (is (= [[1000 255]] (ast-lower/ast->forms ast {:mode :eval})))
        (testing "tooling forms keep the notation, so they read it with the guest's reader"
          (is (= "1_000" (:raw (ffirst (ast-lower/ast->forms
                                         ast {:resolve-number ungrouped}))))))))))
