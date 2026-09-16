(ns m1clj-lang.api-test
  "Tests for the m1clj-lang.api language API.

   Run-string and REPL input-state behavior is exercised in m1clj-lang.run-test
   and m1clj-lang.repl-test per the placement table — this file covers the
   text↔forms↔text tracks plus the format/* tracks of the language API."
  (:require [clojure.test :refer [deftest is testing]]
            [m1clj-lang.api :as lang]))

;; ---------------------------------------------------------------------------
;; Text-to-form track
;; ---------------------------------------------------------------------------

(deftest m1clj->forms-test
  (testing "single form"
    (is (= '[(+ 1 2)] (lang/m1clj->forms "+(1 2)"))))
  (testing "multiple forms"
    (is (= '[(def x 42) (println x)]
           (lang/m1clj->forms "def(x 42)\nprintln(x)"))))
  (testing "empty string"
    (is (= [] (lang/m1clj->forms "")))))

(deftest forms->m1clj-test
  (testing "single form"
    (is (= "+(1 2)" (lang/forms->m1clj ['(+ 1 2)]))))
  (testing "multiple forms separated by blank line"
    (is (= "def(x 42)\n\nprintln(x)"
           (lang/forms->m1clj ['(def x 42) '(println x)])))))

;; ---------------------------------------------------------------------------
;; Form-to-text track
;; ---------------------------------------------------------------------------

(deftest forms->clj-test
  (testing "single form"
    (is (= "(+ 1 2)" (lang/forms->clj ['(+ 1 2)]))))
  (testing "multiple forms"
    (is (= "(def x 42)\n\n(println x)"
           (lang/forms->clj ['(def x 42) '(println x)])))))

#?(:clj
   (deftest clj->forms-test
     (testing "single form"
       (is (= '[(defn f [x] (+ x 1))]
              (lang/clj->forms "(defn f [x] (+ x 1))"))))
     (testing "multiple forms"
       (is (= '[(def x 42) (println x)]
              (lang/clj->forms "(def x 42)\n(println x)"))))))

;; ---------------------------------------------------------------------------
;; Text-to-text track
;; ---------------------------------------------------------------------------

(deftest m1clj->clj-test
  (testing "basic conversion"
    (is (= "(+ 1 2)" (lang/m1clj->clj "+(1 2)"))))
  (testing "multiple forms"
    (is (= "(def x 42)\n\n(println x)"
           (lang/m1clj->clj "def(x 42)\nprintln(x)")))))

#?(:clj
   (deftest clj->m1clj-test
     (testing "basic conversion"
       (is (= "+(1 2)" (lang/clj->m1clj "(+ 1 2)"))))))

#?(:clj
   (deftest to-m1clj-forwards-opts
     ;; Scar: 2-arity previously called (to-m1clj source), discarding opts.
     (testing "2-arity forwards opts to clj->m1clj"
       (let [received (atom :unset)]
         (with-redefs [lang/clj->m1clj (fn
                                         ([_] (reset! received :one-arity))
                                         ([_ opts] (reset! received opts)))]
           (lang/to-m1clj "x" {:probe :forwarded})
           (is (= {:probe :forwarded} @received)))))))


;; ---------------------------------------------------------------------------
;; Format
;; ---------------------------------------------------------------------------

(deftest format-m1clj-test
  (testing "basic formatting"
    (is (= "+(1 2)" (lang/format-m1clj "+(1 2)" {}))))
  (testing "empty source returns source"
    (is (= "" (lang/format-m1clj "" {})))))

(deftest format-m1clj-forms-test
  (testing "single short form fits on one line"
    (is (= "+(1 2)" (lang/format-m1clj-forms ['(+ 1 2)]))))
  (testing "multiple forms separated by blank line"
    (is (= "+(1 2)\n\n*(3 4)"
           (lang/format-m1clj-forms ['(+ 1 2) '(* 3 4)]))))
  (testing "empty forms vector → empty string"
    (is (= "" (lang/format-m1clj-forms []))))
  (testing "narrow width forces multi-line"
    (let [out (lang/format-m1clj-forms ['(defn greet [name] (str "Hello " name))]
                                       {:width 20})]
      (is (re-find #"\n" out)))))

;; ---------------------------------------------------------------------------
;; C5: clj->forms deep nesting guard
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest clj->forms-deep-nesting-guard
     (testing "deeply nested Clojure input produces clean error, not StackOverflowError"
       (let [depth 10000
             input (str (apply str (repeat depth "(")) "x" (apply str (repeat depth ")")))]
         (is (thrown-with-msg? Exception #"nesting depth"
                               (lang/clj->forms input)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC3b / F18): `format-m1clj`'s no-forms branch returns the
;; preamble-STRIPPED body, not the raw argument.
;;
;; Every other branch parses `(strip-source-preamble source)` and so returns
;; text with no BOM/shebang. The no-forms branch handed `source` straight
;; back, which made the function's contract depend on whether the file
;; happened to contain a form. `meme format` re-attaches the preamble, so on
;; a shebang-only file it wrote shebang+shebang — and again on the next run,
;; until the file no longer parsed.
;;
;; Sovereign: m2clj and clj-lang carry the same row in their own api tests.
;; ---------------------------------------------------------------------------

(deftest format-m1clj-no-forms-branch-drops-the-preamble
  (testing "a shebang-only file formats to the empty body"
    (is (= "" (lang/format-m1clj "#!/usr/bin/env bb\n" nil))))
  (testing "a BOM-only file too — this was never shebang-specific"
    (is (= "" (lang/format-m1clj "﻿" nil))))
  (testing "a preamble followed by form-less trivia keeps the trivia only"
    (is (= "; note\n" (lang/format-m1clj "#!/usr/bin/env bb\n; note\n" nil))))
  (testing "the no-forms contract matches the branch that DOES have forms"
    ;; The point of the fix: neither branch re-emits the preamble, so a
    ;; caller can prepend it once without knowing which branch ran.
    (is (= "println(1)" (lang/format-m1clj "#!/usr/bin/env bb\nprintln(1)\n" nil))))
  (testing "a form-less file with no preamble is returned unchanged"
    (doseq [src ["" "\n   \n" "; one\n; two\n"]]
      (is (= src (lang/format-m1clj src nil)) (pr-str src))))
  (testing "a discard-only file is NOT form-less — RC3a made it printable"
    ;; Before RC3a the printer filtered CljDiscard out, the child list came
    ;; back empty, and this took the no-forms branch. Now the discard is a
    ;; real child and gets printed, so the trailing newline is the caller's
    ;; to add — which is exactly what `render-output` does.
    (is (= "#_a" (lang/format-m1clj "#_a\n" nil))))

  (testing "idempotent — feeding the output back in is a no-op"
    (doseq [src ["#!/usr/bin/env bb\n" "; one\n" "#_a\n" ""]]
      (let [once (lang/format-m1clj src nil)]
        (is (= once (lang/format-m1clj once nil)) (pr-str src))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F4, RC2a): the anon-fn walker must recurse INTO a reader
;; conditional. Clojure's `#()` reader reads every feature/form pair, selected
;; or not, so a `%` in any branch registers an argument and widens the arity.
;; Treating `#?` as a leaf silently under-counted the parameters.
;; ---------------------------------------------------------------------------

(deftest anon-fn-clj-output-counts-percent-inside-reader-conditionals
  (testing "F4: arity spans every #? branch, and bare % is renamed"
    (is (= "(fn [%1 %2] #?(:clj %1 :cljs %2))"
           (lang/m1clj->clj "#(#?(:clj % :cljs %2))" nil))))
  (testing "F4: the emitted text re-reads to the very same form"
    (let [src "#(#?(:clj % :cljs %2))"]
      (is (= (lang/m1clj->forms src)
             (lang/clj->forms (lang/m1clj->clj src nil))))))
  (testing "F4: shapes without a reader conditional are unchanged"
    (is (= "(fn [] 42)" (lang/m1clj->clj "#(42)" nil)))
    (is (= "(fn [%1] %1)" (lang/m1clj->clj "#(%)" nil)))))
