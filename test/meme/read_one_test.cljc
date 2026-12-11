(ns meme.read-one-test
  "The one-form reader (doc/jolt-plan-2026-12-11.md, J3): `read-m1clj`,
   `read-m2clj`, `read-clj` and the toolkit's `read-one`. Read from an
   offset, it returns the form and where the form ended, so a host can
   read on from there. Run on every host: the JVM, ClojureScript, Jolt."
  (:require [clojure.test :refer [deftest is testing]]
            [m1clj-lang.api :as m1]
            [m2clj-lang.api :as m2]
            [clj-lang.api :as clj]
            [meme.tools.clj.parser.api :as clj-parser]))

(def ^:private guests
  [[:m1clj m1/read-m1clj m1/m1clj->forms]
   [:m2clj m2/read-m2clj m2/m2clj->forms]
   [:clj clj/read-clj clj-parser/clj->forms]])

(defn- read-all
  "Every form of `s`, one `read` at a time from offset 0."
  [read s opts]
  (loop [pos 0 acc []]
    (if-let [[form end] (read s pos opts)]
      (recur end (conj acc form))
      acc)))

(def ^:private sources
  {:m1clj ["" "  " "f(x)" "f(x) g(y)" "f(x) ;c\n g(y)" "#_a b" "a #_b" "#_a #_b"
           "#!/bin/sh\nf(x)" "\uFEFFf(x)" "[1 2] {:a 1} #{3}" "'x `y @z `[~z]" "nil nil"
           "#?(:clj 1 :cljs 2) 3" "f(\n  x\n  ;; c\n  y)" "a,b,,c"]
   :m2clj ["" "(a b) c" "f(x) (y)" "() f()" "#_(a) b"]
   :clj   ["" "(f x) (g y)" "(f x) ;c\n(g y)" "#_a b" "#!/bin/sh\n(f x)" "nil nil"
           "#?(:clj 1 :cljs 2) 3"]})

(deftest one-form-at-a-time-is-the-whole-source
  (doseq [[lang read forms] guests
          s (sources lang)
          opts [nil {:mode :eval :read-cond :allow}]]
    (is (= (forms s opts) (read-all read s opts))
        (str lang " " (pr-str s) " " opts))))

(deftest the-end-is-where-the-form-ends
  (testing "before the trivia after it, which a postfix rule looked past"
    (is (= ['(f x) 4] (m1/read-m1clj "f(x) ;c\n" 0)))
    (is (= ['f 1] (m1/read-m1clj "f (x)" 0)) "spacing: `f (x)` is two forms")
    (is (= ['(f x) 5] (clj/read-clj "(f x)  " 0))))
  (testing "after what it read past: leading trivia and discards"
    (is (= ['b 9] (m1/read-m1clj " ;c\n#_a b" 0))))
  (testing "from an offset, the rest is the host's"
    ;; How Jolt reads `#~f(x) (+ 1 2)`: the guest form from just past the
    ;; dispatch character, and then Clojure from where it ended.
    (let [src "#~f(x) (+ 1 2)"
          [form end] (m1/read-m1clj src 2)]
      (is (= '(f x) form))
      (is (= " (+ 1 2)" (subs src end)))))
  (testing "m2clj reads a bare paren where m1clj refuses one"
    (is (= [''(x) 5] (m2/read-m2clj "f (x)" 1)))
    (is (thrown? #?(:clj Exception :cljs :default) (m1/read-m1clj "f (x)" 1)))))

(deftest nothing-left-is-nil
  (doseq [[lang read] guests
          s ["" "   " ";c" "#_x" " #_x ;c\n"]]
    (is (nil? (read s 0)) (str lang " " (pr-str s)))
    (is (nil? (read s (count s))) (str lang " " (pr-str s) " at its end")))
  (testing "nil read is not nothing left"
    (is (= [nil 3] (m1/read-m1clj "nil" 0)))))

(deftest a-branch-for-another-platform-is-read-past
  (let [opts {:mode :eval :read-cond :allow}]
    (is (= [2 #?(:clj 13 :cljs 12)]
           (clj/read-clj #?(:clj "#?(:cljs 1) 2" :cljs "#?(:clj 1) 2") 0 opts)))
    (is (nil? (clj/read-clj #?(:clj "#?(:cljs 1)" :cljs "#?(:clj 1)") 0 opts)))))

(deftest errors-are-the-whole-sources
  (testing "an unfinished form is incomplete, as at the end of a stream"
    (let [e (try (m1/read-m1clj "a f(x" 2) nil
                 (catch #?(:clj Exception :cljs :default) e e))]
      (is (some? e))
      (is (true? (:incomplete (ex-data e))))))
  (testing "a position is the source's, not the offset's"
    (let [e (try (m1/read-m1clj "a\nb\n  {:a}" 4) nil
                 (catch #?(:clj Exception :cljs :default) e e))]
      (is (= {:line 3 :col 3} (select-keys (ex-data e) [:line :col])))))
  (testing "a discard is read for its errors, as `read` reads it"
    (is (thrown? #?(:clj Exception :cljs :default) (m1/read-m1clj "#_{:a} b" 0)))))

(deftest a-form-read-for-eval-has-the-sources-position
  (let [[form] (m1/read-m1clj "a\n\n  f(x)" 2 {:mode :eval})]
    (is (= {:line 3 :column 3} (select-keys (meta form) [:line :column])))))

#?(:clj
   (deftest reading-a-source-form-by-form-reads-its-lines-once
     ;; Positions need the source's line starts, and the engine built them
     ;; over the whole source on every call: reading a file one form at a
     ;; time was quadratic in its length (12,000 forms, 314 KB: 4.6 s, a
     ;; tenth of that read whole). J4 reads that way, and the J6 proposal
     ;; asks Jolt's loader to.
     (let [built (atom 0)
           real @#'meme.tools.parser/build-line-starts
           src (apply str (for [i (range 50)] (str "f" i "(x)\n")))]
       (with-redefs [meme.tools.parser/build-line-starts (fn [s] (swap! built inc) (real s))]
         (is (= 50 (loop [pos 0 n 0]
                     (if-let [[_ end] (m1/read-m1clj src pos)] (recur end (inc n)) n))))
         (is (= 1 @built) "the line starts of one source, once")
         (testing "the same string again: none"
           (m1/read-m1clj src 0)
           (is (= 1 @built)))
         (testing "the same text in another string: its own, since the cache is by identity"
           (m1/read-m1clj (apply str (seq src)) 0)
           (is (= 2 @built)))))))
