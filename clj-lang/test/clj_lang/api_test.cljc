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
;; Scar tissue (RC3b / F18): `format-clj`'s no-forms branch returns the
;; preamble-STRIPPED body, not the raw argument.
;;
;; Every other branch parses `(strip-source-preamble source)` and so returns
;; text with no BOM/shebang. The no-forms branch handed `source` straight
;; back, which made the function's contract depend on whether the file
;; happened to contain a form. `meme format` re-attaches the preamble, so on
;; a shebang-only file it wrote shebang+shebang — and again on the next run.
;;
;; Sovereign: clj-lang's own copy. It matters here even though .clj files
;; rarely carry a shebang, because `meme format` is one code path over every
;; registered guest and the CLI must not have to special-case a lang.
;; ---------------------------------------------------------------------------

(deftest format-clj-no-forms-branch-drops-the-preamble
  (testing "a shebang-only file formats to the empty body"
    (is (= "" (clj-lang/format-clj "#!/usr/bin/env bb\n" nil))))
  (testing "a BOM-only file too — this was never shebang-specific"
    (is (= "" (clj-lang/format-clj "﻿" nil))))
  (testing "a preamble followed by form-less trivia keeps the trivia only"
    (is (= "; note\n" (clj-lang/format-clj "#!/usr/bin/env bb\n; note\n" nil))))
  (testing "the no-forms contract matches the branch that DOES have forms"
    (is (= "(println 1)" (clj-lang/format-clj "#!/usr/bin/env bb\n(println 1)\n" nil))))
  (testing "a form-less file with no preamble is returned unchanged"
    (doseq [src ["" "\n   \n" "; one\n; two\n"]]
      (is (= src (clj-lang/format-clj src nil)) (pr-str src))))
  (testing "a discard-only file is NOT form-less — RC3a made it printable"
    ;; Before RC3a the printer filtered CljDiscard out, the child list came
    ;; back empty, and this took the no-forms branch. Now the discard is a
    ;; real child and gets printed, so the trailing newline is the caller's
    ;; to add — which is exactly what `render-output` does.
    (is (= "#_a" (clj-lang/format-clj "#_a\n" nil))))

  (testing "idempotent — feeding the output back in is a no-op"
    (doseq [src ["#!/usr/bin/env bb\n" "; one\n" "#_a\n" ""]]
      (let [once (clj-lang/format-clj src nil)]
        (is (= once (clj-lang/format-clj once nil)) (pr-str src))))))
