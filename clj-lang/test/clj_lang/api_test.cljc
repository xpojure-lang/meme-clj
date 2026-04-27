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
