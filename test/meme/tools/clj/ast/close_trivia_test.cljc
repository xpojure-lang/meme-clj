(ns meme.tools.clj.ast.close-trivia-test
  "Scar tissue (C3): the AST tier must capture comments that sit between a
   collection's last child and its CLOSING delimiter on a `:close-trivia`
   record field, so the lossless printers can re-emit them.

   The close-token trivia is already captured by the parser
   (`parse-until` drains it onto the close token's `:trivia/before`); the
   build pass copies it to `:close-trivia` for all seven delimited node
   kinds. Three of those records (CljReaderCond / CljNamespacedMap /
   CljAnonFn) gained the field specifically for this; the four collections
   already carried it. This test pins population for every kind, including
   the three newly-fielded records."
  (:require [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.parser.api :as clj-parser]))

(defn- close-comment-raws
  "Raw text of every :comment trivium on a node's :close-trivia."
  [node]
  (->> (:close-trivia node)
       (filterv #(= :comment (:type %)))
       (mapv :raw)))

(defn- root-node
  "Parse `src` via the native Clojure parser and return its single
   top-level AST node."
  [src]
  (first (:children (clj-parser/clj->ast src nil))))

(deftest close-trivia-populated-for-every-delimited-kind
  (testing "a comment before the closing delimiter lands on :close-trivia"
    (doseq [[label src] [[:list      "(f a b\n ;; cc\n)"]
                         [:vector    "[1 2 3\n ;; cc\n]"]
                         [:map       "{:a 1 :b 2\n ;; cc\n}"]
                         [:set       "#{1 2\n ;; cc\n}"]
                         [:reader-cond "#?(:clj 1 :cljs 2\n ;; cc\n)"]
                         [:nsmap     "#:x{:a 1\n ;; cc\n}"]
                         [:anon-fn   "#(inc %\n ;; cc\n)"]]]
      (testing label
        (is (= [";; cc"] (close-comment-raws (root-node src)))
            (str label " must carry its close comment"))))))

(deftest no-close-trivia-when-clean
  (testing "a collection with no trailing comment carries an empty :close-trivia"
    (doseq [src ["[1 2 3]" "(f a b)" "{:a 1}" "#{1 2}" "#?(:clj 1)" "#:x{:a 1}" "#(inc %)"]]
      (is (= [] (close-comment-raws (root-node src)))
          (str src " — no close comment")))))

(deftest multiple-close-comments-preserved-in-order
  (testing "stacked comment lines before a close delimiter all survive"
    (is (= [";; one" ";; two"]
           (close-comment-raws (root-node "[1 2\n ;; one\n ;; two\n]"))))))

(deftest namespaced-map-close-trivia-on-outer-not-inner
  (testing "the `}` of #:x{...} belongs to the outer CljNamespacedMap"
    (let [nm (root-node "#:x{:a 1\n ;; cc\n}")]
      (is (= [";; cc"] (close-comment-raws nm)) "outer node carries it")
      (is (= [] (close-comment-raws (:inner nm))) "inner CljMap stays empty"))))
