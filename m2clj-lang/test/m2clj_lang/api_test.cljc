(ns m2clj-lang.api-test
  "Public API surface for m2clj-lang."
  (:require [clojure.test :refer [deftest is testing]]
            [m2clj-lang.api :as api]))

;; ---------------------------------------------------------------------------
;; m2clj→forms / forms→m2clj
;; ---------------------------------------------------------------------------

(deftest m2clj-to-forms-roundtrip
  (testing "round-trip via plain-form path"
    (let [src "println(str(\"the literal list (1 2 3) is: \" (1 2 3)))"
          forms (api/m2clj->forms src)
          printed (api/forms->m2clj forms)
          reparsed (api/m2clj->forms printed)]
      (is (= forms reparsed)
          (str "form equality lost: src=" src
               " printed=" printed)))))

(deftest m2clj-bare-paren-as-list
  (testing "(quote 1 2 3) — illegal call in Clojure, valid data in m2clj"
    (is (= '[(quote (quote 1 2 3))] (api/m2clj->forms "(quote 1 2 3)"))))
  (testing "+(1 2) is a call"
    (is (= '[(+ 1 2)] (api/m2clj->forms "+(1 2)"))))
  (testing "(+ 1 2) is a literal list (not callable)"
    (is (= '[(quote (+ 1 2))] (api/m2clj->forms "(+ 1 2)")))))

;; ---------------------------------------------------------------------------
;; m2clj↔clj conversion
;; ---------------------------------------------------------------------------

(deftest m2clj-to-clj-conversion
  (testing "bare-paren list literal → clj 'quote sugar"
    (is (= "'(x y z)" (api/m2clj->clj "(x y z)"))))
  (testing "call form preserved"
    (is (= "(+ 1 2)" (api/m2clj->clj "+(1 2)"))))
  (testing "mixed body: call with literal-list arg"
    (is (= "(f '(a b) c)" (api/m2clj->clj "f((a b) c)")))))

(deftest clj-to-m2clj-conversion
  (testing "clj 'quote sugar → m2clj bare-paren"
    (is (= "(x y z)" (api/clj->m2clj "'(x y z)"))))
  (testing "explicit (quote (x y z)) → m2clj bare-paren (canonicalised)"
    (is (= "(x y z)" (api/clj->m2clj "(quote (x y z))"))))
  (testing "explicit (quote sym) → 'sym"
    (is (= "'sym" (api/clj->m2clj "(quote sym)"))))
  (testing "call form → m2clj call form"
    (is (= "+(1 2)" (api/clj->m2clj "(+ 1 2)")))))

#?(:clj
   (deftest to-m2clj-forwards-opts
     ;; Scar: 2-arity previously called (to-m2clj source), discarding opts.
     ;; Canon reads through `clj->ast`; `:style "flat"` is `clj->m2clj`.
     (testing "2-arity forwards opts to the reader"
       (let [received (atom :unset)
             read api/clj->ast]
         (with-redefs [api/clj->ast (fn [s opts] (reset! received opts) (read s opts))]
           (api/to-m2clj "x" {:probe :forwarded})
           (is (= {:probe :forwarded} @received)))))
     (testing "2-arity forwards opts to clj->m2clj under :style \"flat\""
       (let [received (atom :unset)]
         (with-redefs [api/clj->m2clj (fn
                                         ([_] (reset! received :one-arity))
                                         ([_ opts] (reset! received opts)))]
           (api/to-m2clj "x" {:style "flat" :probe :forwarded})
           (is (= {:style "flat" :probe :forwarded} @received)))))))

;; ---------------------------------------------------------------------------
;; Lang registration — m2clj is a built-in
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest lang-map-shape
     (testing "m2clj lang-map exposes the expected commands"
       (is (= ".m2clj" (:extension api/lang-map)))
       (is (some? (:format api/lang-map)))
       (is (some? (:to-clj api/lang-map)))
       (is (some? (:to-m2clj api/lang-map)))
       (is (some? (:run api/lang-map)))
       (is (some? (:repl api/lang-map)))
       (is (some? (:form-shape api/lang-map))))))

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

(deftest format-m2clj-keeps-the-preamble-as-trivia
  (testing "a file of nothing but a preamble comes back as written"
    (doseq [src ["#!/usr/bin/env bb\n" "\uFEFF" "\uFEFF#!/usr/bin/env bb\n"
                 "#!/usr/bin/env bb\n; note\n"]]
      (is (= src (api/format-m2clj src nil)) (pr-str src))))
  (testing "with a form, the preamble is written once, in front of it"
    (is (= "#!/usr/bin/env bb\nprintln(1)" (api/format-m2clj "#!/usr/bin/env bb\nprintln(1)\n" nil)))
    (is (= "\uFEFF#!/usr/bin/env bb\nprintln(1)"
           (api/format-m2clj "\uFEFF#!/usr/bin/env bb\nprintln(1)\n" nil))))
  (testing "a form-less file with no preamble is returned unchanged"
    (doseq [src ["" "\n   \n" "; one\n; two\n"]]
      (is (= src (api/format-m2clj src nil)) (pr-str src))))
  (testing "a discard-only file is form-less, like a comment-only one"
    ;; RC3a made a discard a printed child, so this file stopped being
    ;; form-less. Since Phase 2 a discard is trivia, and a file of nothing
    ;; but trivia is returned unchanged.
    (is (= "#_a\n" (api/format-m2clj "#_a\n" nil))))
  (testing "idempotent — feeding the output back in is a no-op"
    (doseq [src ["#!/usr/bin/env bb\n" "#!/usr/bin/env bb\nprintln(1)\n" "; one\n" "#_a\n" ""]]
      (let [once (api/format-m2clj src nil)]
        (is (= once (api/format-m2clj once nil)) (pr-str src))))))
