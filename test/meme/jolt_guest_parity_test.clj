(ns meme.jolt-guest-parity-test
  "On Clojure text the Jolt guest is the clj guest. Jolt's surface is
   Clojure's plus additions that Clojure refuses: separators, `#$`, user
   dispatch macros. So every Clojure source reads to the same forms in both
   guests, in both modes, and formats to the same text. Two sovereign
   copies of a printer stay one until a guest means them to differ. One
   branch does: a tag of one punctuation character before a delimiter,
   which clj-lang writes `#% [1]` and the Jolt guest `#%[1]`. No source
   here has one.

   Over the repo's own sources: the toolkit, the guests and their tests.
   JVM only."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clj-lang.api :as clj]
            [jolt-lang.api :as jolt]
            [meme.test-util :as tu]
            [meme.tools.clj.parser.api :as clj-parser]))

(def ^:private roots
  ["src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src" "jolt-lang/src"
   "test/meme" "clj-lang/test" "jolt-lang/test"])

(defn- sources []
  (for [root roots
        ^java.io.File f (file-seq (io/file root))
        :let [path (.getPath f)]
        :when (re-find #"\.clj[cs]?$" path)]
    path))

(deftest the-sources-are-there
  (is (< 100 (count (sources)))))

(defn- outcome
  "The forms `read` gives, normalized (a regex is a Pattern, equal only to
   itself), or the error it throws: an `::alias/kw` read for eval in a
   namespace without the alias throws in both guests."
  [read src opts]
  (try (mapv tu/normalize-form (read src opts))
       (catch Exception e [:error (ex-message e)])))

(deftest clojure-reads-the-same-in-both-guests
  ;; Jolt's features for both: the Jolt guest reads for Jolt by default,
  ;; and the sources' `#?(:jolt …)` branches are then read too.
  (let [eval-opts {:mode :eval :read-cond :allow :features #{:jolt :clj}}]
    (doseq [path (sources)
            :let [src (slurp path)]]
      (testing path
        (is (= (outcome clj-parser/clj->forms src nil) (outcome jolt/jolt->forms src nil))
            "tooling forms")
        (is (= (outcome clj-parser/clj->forms src eval-opts)
               (outcome jolt/jolt->forms src eval-opts))
            "eval forms")))))

(deftest clojure-formats-the-same-in-both-guests
  (doseq [path (sources)
          :let [src (slurp path)]
          style [nil "flat"]]
    (is (= (clj/format-clj src {:style style}) (jolt/format-jolt src {:style style}))
        (str path " " style))))
