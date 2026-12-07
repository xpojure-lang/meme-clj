(ns m2clj-lang.run-test
  "Runtime scars for the m2clj file runner.

   m2clj is a sovereign guest, so it gets its own runtime test file rather
   than sharing m1clj's. The fix these pin lives in
   `meme.tools.clj.expander`, which is genuinely toolkit-tier and shared by
   every guest — but 'the toolkit is shared' is a claim about the code, and a
   test is what makes it a claim about the behavior."
  (:require [clojure.test :refer [deftest is testing]]
            [m2clj-lang.run :as run]))

;; ---------------------------------------------------------------------------
;; Scar tissue: a syntax-quoted #() compiles (F6)
;; ---------------------------------------------------------------------------

(deftest syntax-quoted-anon-fn-compiles
  (testing "the parameter is gensymmed, not namespace-qualified"
    (let [[_ params] (run/run-string "`#(inc(%))")]
      (is (= 1 (count params)))
      (is (nil? (namespace (first params))) (pr-str params))))
  (testing "so the form compiles and runs"
    (is (= 3 ((eval (run/run-string "`#(inc(%))")) 2)))
    (is (= 3 ((eval (run/run-string "`#(+(%1 %2))")) 1 2)))
    (is (= 6 ((eval (run/run-string "`#(apply(+ %&))")) 1 2 3))))
  (testing "two anon fns in one syntax-quote get different parameters"
    (let [[f1 f2] (run/run-string "`[#(inc(%)) #(dec(%))]")]
      (is (not= (first (second f1)) (first (second f2))))))
  (testing "a bare % symbol outside an anon fn is still resolved"
    (is (qualified-symbol? (run/run-string "`%1")))))

(deftest m2clj-bare-paren-anon-fn-data-is-gensymmed-too
  ;; KNOWN DIVERGENCE, and m2clj is where it is most visible: its whole
  ;; distinguishing rule is that a bare paren IS a data list, so
  ;; `` `(fn* [%1] %1) `` is quoted DATA, and Clojure gives `user/%1` for it.
  ;; The rule keys on shape because the forms tier carries no marker
  ;; distinguishing a reader-generated `%1` from a hand-written one, so the
  ;; data list is gensymmed as well. Recorded in doc/design-decisions.md; the
  ;; alternative is leaving every syntax-quoted `#()` uncompilable.
  (let [form (run/run-string "`(fn* [%1] %1)")
        [_ inner] form
        [_ params] inner]
    (is (= 'quote (first form)) "a bare paren lowers to a quote — m2clj's rule")
    (is (nil? (namespace (first params)))
        (str "gensymmed, where clojure.core would qualify: " (pr-str form))))
  (testing "the shape is `fn*`, the head `#()` lowers to; a hand-written fn is data"
    (let [[_ [_ params]] (run/run-string "`(fn [%1] %1)")]
      (is (qualified-symbol? (first params)) "qualified, as clojure.core qualifies it"))))
