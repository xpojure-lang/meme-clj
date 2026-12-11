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
     ;; Canon reads through `clj->ast`; `:style "flat"` is `clj->m1clj`.
     (testing "2-arity forwards opts to the reader"
       (let [received (atom :unset)
             read lang/clj->ast]
         (with-redefs [lang/clj->ast (fn [s opts] (reset! received opts) (read s opts))]
           (lang/to-m1clj "x" {:probe :forwarded})
           (is (= {:probe :forwarded} @received)))))
     (testing "2-arity forwards opts to clj->m1clj under :style \"flat\""
       (let [received (atom :unset)]
         (with-redefs [lang/clj->m1clj (fn
                                         ([_] (reset! received :one-arity))
                                         ([_ opts] (reset! received opts)))]
           (lang/to-m1clj "x" {:style "flat" :probe :forwarded})
           (is (= {:style "flat" :probe :forwarded} @received)))))))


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
;; Scar tissue (RC3b / F18; M13). The reader stripped a BOM and a shebang
;; before parsing and `meme format` put them back; the no-forms branch handed
;; its argument straight back, so a shebang-only file doubled on every run
;; (F18), and every line number after a shebang was one short (M13). Since
;; Phase 2 of the 2026-09-26 remediation they are trivia: the writer keeps
;; them, exactly once, and nothing is prepended.
;;
;; Sovereign: the other guests carry the same row in their own api tests.
;; ---------------------------------------------------------------------------

(deftest format-m1clj-keeps-the-preamble-as-trivia
  (testing "a file of nothing but a preamble comes back as written"
    (doseq [src ["#!/usr/bin/env bb\n" "\uFEFF" "\uFEFF#!/usr/bin/env bb\n"
                 "#!/usr/bin/env bb\n; note\n"]]
      (is (= src (lang/format-m1clj src nil)) (pr-str src))))
  (testing "with a form, the preamble is written once, in front of it"
    (is (= "#!/usr/bin/env bb\nprintln(1)" (lang/format-m1clj "#!/usr/bin/env bb\nprintln(1)\n" nil)))
    (is (= "\uFEFF#!/usr/bin/env bb\nprintln(1)"
           (lang/format-m1clj "\uFEFF#!/usr/bin/env bb\nprintln(1)\n" nil))))
  (testing "a form-less file with no preamble is returned unchanged"
    (doseq [src ["" "\n   \n" "; one\n; two\n"]]
      (is (= src (lang/format-m1clj src nil)) (pr-str src))))
  (testing "a discard-only file is form-less, like a comment-only one"
    ;; RC3a made a discard a printed child, so this file stopped being
    ;; form-less. Since Phase 2 a discard is trivia, and a file of nothing
    ;; but trivia is returned unchanged.
    (is (= "#_a\n" (lang/format-m1clj "#_a\n" nil))))
  (testing "idempotent — feeding the output back in is a no-op"
    (doseq [src ["#!/usr/bin/env bb\n" "#!/usr/bin/env bb\nprintln(1)\n" "; one\n" "#_a\n" ""]]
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
    (is (= "(fn* [%1 %2] #?(:clj %1 :cljs %2))"
           (lang/m1clj->clj "#(#?(:clj % :cljs %2))" nil))))
  (testing "F4: the emitted text re-reads to the very same form"
    (let [src "#(#?(:clj % :cljs %2))"]
      (is (= (lang/m1clj->forms src)
             (lang/clj->forms (lang/m1clj->clj src nil))))))
  (testing "F4: shapes without a reader conditional are unchanged"
    (is (= "(fn* [] 42)" (lang/m1clj->clj "#(42)" nil)))
    (is (= "(fn* [%1] %1)" (lang/m1clj->clj "#(%)" nil)))))
