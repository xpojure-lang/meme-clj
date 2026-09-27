(ns clj-lang.api-test
  "Smoke tests for the :clj lang.

   The lang's command implementations are wrappers over the parser
   API and the clj-lang printer/formatters. These tests verify that the
   lang map is well-formed, registered, and that each command produces
   recognisable output. Deeper grammar coverage lives in
   `meme.tools.clj.parser.grammar-test`."
  (:require [clojure.test :refer [deftest testing is]]
            [clj-lang.api :as clj-lang]
            #?(:clj [meme.registry :as registry])))

(deftest registers-clj-as-builtin
  #?(:clj
     (testing ":clj appears in the registry with native-Clojure extensions"
       (let [lang (registry/resolve-lang :clj)]
         (is (some? lang))
         (is (= [".clj" ".cljc"] (:extensions lang)))
         (is (every? #(contains? lang %) [:format :to-clj :form-shape]))))
     :cljs (is true)))

(deftest format-clj-roundtrips-clean-source
  (testing "Clojure source through format-clj returns valid Clojure"
    (let [src "(defn greet [name] (str \"Hello, \" name \"!\"))"
          formatted (clj-lang/format-clj src {})]
      (is (string? formatted))
      (is (re-find #"defn\s+greet" formatted))
      (is (re-find #"Hello," formatted)))))

(deftest format-clj-respects-style-opts
  (testing "style \"flat\" produces single-line per form"
    (let [src "(defn f [x y] (+ x y))"
          flat (clj-lang/format-clj src {:style "flat"})]
      (is (= "(defn f [x y] (+ x y))" flat))))

  (testing "default canonical Clojure formatting respects width"
    (let [src "(defn long-name [aaaaa bbbbb ccccc ddddd] (sum aaaaa bbbbb ccccc ddddd))"
          formatted (clj-lang/format-clj src {:width 30})]
      (is (string? formatted))
      ;; Width=30 forces multi-line breaks somewhere.
      (is (re-find #"\n" formatted)))))

(deftest format-empty-source-returns-input
  (testing "empty input round-trips as itself"
    (is (= "" (clj-lang/format-clj "" {})))
    (is (= "  " (clj-lang/format-clj "  " {})))))

(deftest to-clj-normalises-source
  (testing "to-clj is a round-trip through the parser"
    (let [src "(defn f [x] (+ x 1))"
          out (clj-lang/to-clj src)]
      (is (string? out))
      (is (re-find #"defn" out)))))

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

(deftest format-clj-keeps-the-preamble-as-trivia
  (testing "a file of nothing but a preamble comes back as written"
    (doseq [src ["#!/usr/bin/env bb\n" "\uFEFF" "\uFEFF#!/usr/bin/env bb\n"
                 "#!/usr/bin/env bb\n; note\n"]]
      (is (= src (clj-lang/format-clj src nil)) (pr-str src))))
  (testing "with a form, the preamble is written once, in front of it"
    (is (= "#!/usr/bin/env bb\n(println 1)" (clj-lang/format-clj "#!/usr/bin/env bb\n(println 1)\n" nil)))
    (is (= "\uFEFF#!/usr/bin/env bb\n(println 1)"
           (clj-lang/format-clj "\uFEFF#!/usr/bin/env bb\n(println 1)\n" nil))))
  (testing "a form-less file with no preamble is returned unchanged"
    (doseq [src ["" "\n   \n" "; one\n; two\n"]]
      (is (= src (clj-lang/format-clj src nil)) (pr-str src))))
  (testing "a discard-only file is form-less, like a comment-only one"
    ;; RC3a made a discard a printed child, so this file stopped being
    ;; form-less. Since Phase 2 a discard is trivia, and a file of nothing
    ;; but trivia is returned unchanged.
    (is (= "#_a\n" (clj-lang/format-clj "#_a\n" nil))))
  (testing "idempotent — feeding the output back in is a no-op"
    (doseq [src ["#!/usr/bin/env bb\n" "#!/usr/bin/env bb\n(println 1)\n" "; one\n" "#_a\n" ""]]
      (let [once (clj-lang/format-clj src nil)]
        (is (= once (clj-lang/format-clj once nil)) (pr-str src))))))
