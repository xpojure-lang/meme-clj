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
     (testing "2-arity forwards opts to clj->m2clj"
       (let [received (atom :unset)]
         (with-redefs [api/clj->m2clj (fn
                                        ([_] (reset! received :one-arity))
                                        ([_ opts] (reset! received opts)))]
           (api/to-m2clj "x" {:probe :forwarded})
           (is (= {:probe :forwarded} @received)))))))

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
;; Scar tissue (RC3b / F18): `format-m2clj`'s no-forms branch returns the
;; preamble-STRIPPED body, not the raw argument.
;;
;; Every other branch parses `(strip-source-preamble source)` and so returns
;; text with no BOM/shebang. The no-forms branch handed `source` straight
;; back, which made the function's contract depend on whether the file
;; happened to contain a form. `meme format` re-attaches the preamble, so on
;; a shebang-only file it wrote shebang+shebang — and again on the next run,
;; until the file no longer parsed.
;;
;; Sovereign: this is m2clj's own copy of the fix, deliberately not shared
;; with m1clj or clj-lang. m2clj's parse of the body differs (bare parens are
;; list literals here), so the two langs can diverge on what "no forms" means
;; without either having to move.
;; ---------------------------------------------------------------------------

(deftest format-m2clj-no-forms-branch-drops-the-preamble
  (testing "a shebang-only file formats to the empty body"
    (is (= "" (api/format-m2clj "#!/usr/bin/env bb\n" nil))))
  (testing "a BOM-only file too — this was never shebang-specific"
    (is (= "" (api/format-m2clj "﻿" nil))))
  (testing "a preamble followed by form-less trivia keeps the trivia only"
    (is (= "; note\n" (api/format-m2clj "#!/usr/bin/env bb\n; note\n" nil))))
  (testing "the no-forms contract matches the branch that DOES have forms"
    (is (= "println(1)" (api/format-m2clj "#!/usr/bin/env bb\nprintln(1)\n" nil))))
  (testing "a bare paren IS a form in m2clj, so it takes the other branch"
    ;; The sovereign discrimination: this input has no forms in m1clj (it is
    ;; a parse error there) and one form here.
    (is (= "(1 2 3)" (api/format-m2clj "#!/usr/bin/env bb\n(1 2 3)\n" nil))))
  (testing "a form-less file with no preamble is returned unchanged"
    (doseq [src ["" "\n   \n" "; one\n; two\n"]]
      (is (= src (api/format-m2clj src nil)) (pr-str src))))
  (testing "a discard-only file is NOT form-less — RC3a made it printable"
    ;; Before RC3a the printer filtered CljDiscard out, the child list came
    ;; back empty, and this took the no-forms branch. Now the discard is a
    ;; real child and gets printed, so the trailing newline is the caller's
    ;; to add — which is exactly what `render-output` does.
    (is (= "#_a" (api/format-m2clj "#_a\n" nil))))

  (testing "idempotent — feeding the output back in is a no-op"
    (doseq [src ["#!/usr/bin/env bb\n" "; one\n" "#_a\n" ""]]
      (let [once (api/format-m2clj src nil)]
        (is (= once (api/format-m2clj once nil)) (pr-str src))))))
