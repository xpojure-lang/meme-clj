(ns meme.trivia-conservation-test
  "G1 — trivia conservation (the 2026-09-26 remediation plan, invariant I8).

   Every writer — `format`, `to-clj`, `to-m1clj`, `to-m2clj`, in every guest —
   hands back every comment and every `#_` marker it was given, and the same
   forms. The vendor gates compare FORMS, which is why a comment written
   before `#?(` (C1) was deleted on disk through four review cycles without a
   test noticing.

   Comments and markers are counted from the CST, source and output alike:
   the parser keeps every token, so the census is exact where a regex over
   the text would guess at strings and char literals.

   Two tiers:
   - corpus: the vendored libraries and this repo's own sources, each writer
     once, at the default width.
   - mutation: small seeds, one per construct, with a comment, a discard and
     a stacked discard inserted at every token boundary, at two widths. This
     is the tier that finds two-token nodes (`#?` + `(`, `#:a` + `{`, the
     stacked `#_` markers, `#(`), where trivia goes missing.

   CHARACTERIZATION. Rows asserting known-bad behaviour are tagged by finding
   id — `doc/review-2026-09-26.md`, or `G1-n` for a loss this gate found
   itself. The phase that fixes a finding deletes its rows. A row that stops
   failing fails the test, so the table cannot go stale."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [m1clj-lang.api :as m1]
            [m1clj-lang.grammar :as m1-grammar]
            [m2clj-lang.api :as m2]
            [m2clj-lang.grammar :as m2-grammar]
            [clj-lang.api :as clj-lang]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [meme.tools.clj.expander :as expander]
            [meme.tools.clj.stages :as stages]
            [meme.tools.parser :as parser]
            [meme.test-util :as tu]))

;; ---------------------------------------------------------------------------
;; Census
;; ---------------------------------------------------------------------------

(def ^:private guests
  {:clj   {:grammar clj-grammar/grammar :->forms clj-parser/clj->forms}
   :m1clj {:grammar m1-grammar/grammar  :->forms m1/m1clj->forms}
   :m2clj {:grammar m2-grammar/grammar  :->forms m2/m2clj->forms}})

(defn- cst-tokens
  "Every token in a CST, trivia included, once each. Tokens are keyed by
   offset and type, so a token reachable from two CST fields counts once."
  [cst]
  (let [acc (volatile! {})]
    (letfn [(walk [x]
              (cond
                (map? x) (do (when (and (:offset x) (:type x) (string? (:raw x)))
                               (vswap! acc assoc [(:offset x) (:type x)] x))
                             (run! walk (vals x)))
                (sequential? x) (run! walk x)
                :else nil))]
      (walk cst))
    (vals @acc)))

(defn- census
  "The trivia a writer must conserve: the multiset of comment texts (trailing
   whitespace aside — a formatter may re-indent) and the number of `#_`
   markers."
  [guest src]
  (let [toks (cst-tokens (parser/parse (stages/strip-source-preamble src)
                                       (get-in guests [guest :grammar])))]
    {:comments (->> toks (filter #(= :comment (:type %))) (map (comp str/trimr :raw)) frequencies)
     :discards (->> toks (filter #(= :discard (:type %))) count)}))

(defn- forms
  "Forms with syntax-quotes expanded and gensyms normalised — two readings
   of one program allocate different gensyms inside a syntax-quote."
  [guest src]
  (mapv tu/normalize-form (expander/expand-forms ((get-in guests [guest :->forms]) src))))

(defn- refusal?
  "The documented `:m1clj/unrepresentable-head` refusal: the writer declines
   rather than emit text that reads differently. Not a conservation failure."
  [e]
  (= :m1clj/unrepresentable-head (:type (ex-data e))))

(defn- problem
  "nil when `write` conserves `src`, else a map naming what went wrong."
  [src from to write idempotent?]
  (let [out (try (write src)
                 (catch Throwable e (if (refusal? e) ::refused {:kind :throws :message (ex-message e)})))]
    (cond
      (= ::refused out) nil
      (map? out) out
      :else
      (let [before (census from src)
            after  (try (census to out) (catch Throwable e {:error (ex-message e)}))]
        (cond
          (:error after) {:kind :reparse :out out :message (:error after)}

          (not= (:comments before) (:comments after))
          {:kind :comments :out out
           :lost (into {} (for [[c n] (:comments before)
                                :let [d (- n (get-in after [:comments c] 0))] :when (pos? d)] [c d]))
           :gained (into {} (for [[c n] (:comments after)
                                  :let [d (- n (get-in before [:comments c] 0))] :when (pos? d)] [c d]))}

          (not= (:discards before) (:discards after))
          {:kind :discards :out out :before (:discards before) :after (:discards after)}

          (not= (forms from src) (try (forms to out) (catch Throwable e [::unreadable (ex-message e)])))
          {:kind :forms :out out}

          (and idempotent? (not= out (write out)))
          {:kind :idempotent :out out})))))

;; ---------------------------------------------------------------------------
;; Writers
;; ---------------------------------------------------------------------------

(def ^:private writers
  "[id from to widths write-fn]. `widths` nil means the writer is flat and
   takes no width; a formatter is also checked for idempotence."
  [[:clj-fmt   :clj   :clj   [30 80] #(clj-lang/format-clj %1 {:width %2})]
   [:to-m1clj  :clj   :m1clj nil     (fn [s _] (m1/clj->m1clj s))]
   [:to-m2clj  :clj   :m2clj nil     (fn [s _] (m2/clj->m2clj s))]
   [:m1-fmt    :m1clj :m1clj [30 80] #(m1/format-m1clj %1 {:width %2})]
   [:m1-to-clj :m1clj :clj   nil     (fn [s _] (m1/m1clj->clj s))]
   [:m2-fmt    :m2clj :m2clj [30 80] #(m2/format-m2clj %1 {:width %2})]
   [:m2-to-clj :m2clj :clj   nil     (fn [s _] (m2/m2clj->clj s))]])

(def ^:private all-writers (set (map first writers)))

;; ---------------------------------------------------------------------------
;; Corpus tier
;; ---------------------------------------------------------------------------

(def ^:private corpus-known-bad
  "file → finding, for every clj-source writer (`:clj-fmt`, `:to-m1clj`,
   `:to-m2clj`)."
  {"src/meme/tools/clj/ast/lower.cljc"                              :C1
   "src/meme/tools/clj/forms.cljc"                                  :C1
   "src/meme/tools/clj/lex.cljc"                                    :C1
   "src/meme/tools/clj/resolve.cljc"                                :C1
   "test/vendor/malli/src/malli/clj_kondo.cljc"                     :C1
   "test/vendor/malli/src/malli/core.cljc"                          :C1
   "test/vendor/malli/src/malli/dev/cljs.cljc"                      :C1
   "test/vendor/malli/src/malli/dev/cljs_kondo_preload.cljc"        :C1
   "test/vendor/malli/src/malli/experimental.cljc"                  :C1
   "test/vendor/malli/test/malli/generator_test.cljc"               :C1
   "test/vendor/specter/src/clj/com/rpl/specter.cljc"               :C1
   "test/vendor/specter/src/clj/com/rpl/specter/impl.cljc"          :C1
   "test/vendor/specter/test/com/rpl/specter/core_test.cljc"        :C1})

(defn- files-under [dir re]
  (->> (file-seq (io/file dir))
       (filter #(.isFile ^java.io.File %))
       (filter #(re-find re (.getName ^java.io.File %)))
       (map #(.getPath ^java.io.File %))
       sort))

(def ^:private clj-corpus-dirs ["test/vendor" "src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src"])
(def ^:private m1clj-corpus-dirs ["test/examples" "test/resources" "examples"])

(defn- corpus-problems
  "{[writer file] problem} over every corpus file its guest can read."
  [files guest]
  (into {}
        (for [f files
              :let [src (slurp f)]
              :when (try ((get-in guests [guest :->forms]) src) true (catch Throwable _ false))
              [id from to _ write] writers
              :when (= from guest)
              :let [p (problem src from to #(write % 80) false)]
              :when p]
          [[id f] p])))

(deftest corpus-writers-conserve-trivia
  (let [clj-files   (mapcat #(files-under % #"\.cljc?$") clj-corpus-dirs)
        m1clj-files (mapcat #(files-under % #"\.m1clj$") m1clj-corpus-dirs)
        actual      (merge (corpus-problems clj-files :clj)
                           (corpus-problems m1clj-files :m1clj))
        expected    (set (for [[f _] corpus-known-bad
                               id [:clj-fmt :to-m1clj :to-m2clj]]
                           [id f]))
        unexpected  (apply dissoc actual expected)
        fixed       (set/difference expected (set (keys actual)))]
    (testing "the corpus is not empty (G5: no vacuous pass)"
      (is (some #(str/starts-with? % "test/vendor/") clj-files)
          "test/vendor is empty — run `git submodule update --init`")
      (is (seq m1clj-files)))
    (testing "no writer loses trivia outside the known-bad rows"
      (doseq [[[id f] p] (sort-by key unexpected)]
        (is (nil? p) (str id " " f " — " (pr-str (dissoc p :out))))))
    (testing "every known-bad row still fails — delete the rows a fix closes"
      (is (empty? fixed) (str "no longer failing: " (pr-str (sort fixed)))))))

;; ---------------------------------------------------------------------------
;; Mutation tier
;; ---------------------------------------------------------------------------

(def ^:private seeds
  "Clojure source, one construct each. The m1clj and m2clj writers see the
   seed converted into their guest first, then mutated there."
  ["\"s\"" "\\a" "#\"re\"" "42" ":k" "::k" "nil" "sym" "ns/sym"
   "[1 2]" "{:a 1 :b 2}" "#{1 2}" "(f x y)" "()" "(f)"
   "'x" "(quote (x y))" "(f (quote x) y)" "[(quote) x]"
   "(f @x)" "(f #'x)" "(f ^:k x)" "^{:a 1} [x]" "(f ^String x)"
   "`(a ~b ~@c)" "(f `x)" "#(inc %)" "(map #(f % 1) xs)"
   "#inst \"2020-01-01T00:00:00Z\"" "(f #uuid \"00000000-0000-0000-0000-000000000000\")"
   "[1 #?(:clj 2 :cljs 3)]" "[1 #?@(:clj [2 3])]" "(f #?(:clj 1) 2)" "{:a #?(:clj 1)}"
   "#?(:clj 1)" "[1 #:user{:a 1}]" "[1 #::{:a 1}]" "#:user{:a 1 :b 2}"
   "(f #_x y)" "[#_#_ a b c]" "[#_ #_ a b c]" "{:a 1 #_#_ :b 2 :c 3}"
   "(defn f [x] (+ x 1))" "(defn f \"doc\" [x] x)" "(let [a 1 b 2] (+ a b))"
   "(cond a b :else c)" "(case x 1 :a 2 :b :c)" "(ns foo (:require [a.b :as c]))"
   "(try (f) (catch Exception e (g e)) (finally (h)))" "(-> x (f 1) (g 2))"
   "(fn [a & more] a)" "(loop [i 0] (recur (inc i)))" "(defrecord R [a b])"
   "(.method obj arg)" "(Foo. 1)" "(Math/abs -1)"])

(def ^:private insertions [";; zz\n" "#_zz " "#_#_ y1 y2 "])

(def ^:private mutation-known-bad
  "seed → {finding #{writer}}. Every seed absent here conserves under every
   writer and every insertion."
  (let [rc {:C1 all-writers}]
    {"[1 #?(:clj 2 :cljs 3)]" rc
     "[1 #?@(:clj [2 3])]"    rc
     "(f #?(:clj 1) 2)"       rc
     "{:a #?(:clj 1)}"        rc
     "[1 #:user{:a 1}]"       rc
     "[1 #::{:a 1}]"          rc
     "#?(:clj 1)"             rc
     "#:user{:a 1 :b 2}"      rc
     ;; A comment between the stacked markers (`#_` ;; zz `#_ a b`).
     "[#_ #_ a b c]"          {:H4 #{:clj-fmt :to-m1clj :to-m2clj}}
     ;; `(#_zz)` has no m1clj spelling while `#_` is a parsed node: m1clj's
     ;; `()` admits a comment but not a discard, so the writer drops it.
     "()"                     {:G1-2 #{:to-m1clj :to-m2clj}}
     ;; m2clj collapses `(quote x)` to sugar and drops the comment inside.
     "(quote (x y))"          {:C5 #{:to-m2clj}}
     "(f (quote x) y)"        {:C5 #{:to-m2clj}}
     ;; m2clj writes `quote(#_zz)` back as `'#_zz`, which quotes the NEXT form.
     "[(quote) x]"            {:C4 #{:m2-fmt}}
     ;; clj `#(`: a comment attached to two nodes is written twice (M6); a
     ;; discard inside a guest `#()` is dropped (the D4 residual); the close
     ;; trivia of a guest `#()` body is dropped on the way to Clojure (G1-1).
     "#(inc %)"               {:M6 #{:to-m1clj :to-m2clj}
                               :D4 #{:m1-fmt :m2-fmt :m1-to-clj :m2-to-clj}
                               :G1-1 #{:m1-to-clj :m2-to-clj}}
     "(map #(f % 1) xs)"      {:M6 #{:to-m1clj :to-m2clj}
                               :D4 #{:m1-fmt :m2-fmt :m1-to-clj :m2-to-clj}
                               :G1-1 #{:m1-to-clj :m2-to-clj}}}))

(defn- insertion-points
  "Offsets where text can go without landing inside a string, a comment or a
   char literal: both sides of whitespace, after an opener, before a closer,
   and the two ends."
  [^String s]
  (let [n (count s)]
    (loop [i 0 state :code acc #{0 n}]
      (if (>= i n)
        (sort acc)
        (let [c (.charAt s i)]
          (case state
            :string  (cond (= c \\) (recur (+ i 2) :string acc)
                           (= c \") (recur (inc i) :code acc)
                           :else    (recur (inc i) :string acc))
            :comment (recur (inc i) (if (= c \newline) :code :comment) acc)
            :code
            (cond
              (= c \") (recur (inc i) :string acc)
              (= c \;) (recur (inc i) :comment acc)
              (= c \\) (recur (loop [j (+ i 2)]
                                (if (and (< j n) (Character/isLetterOrDigit (.charAt s j))) (recur (inc j)) j))
                              :code acc)
              (Character/isWhitespace c) (recur (inc i) :code (conj acc i (inc i)))
              (#{\( \[ \{} c)            (recur (inc i) :code (conj acc (inc i)))
              (#{\) \] \}} c)            (recur (inc i) :code (conj acc i))
              :else                      (recur (inc i) :code acc))))))))

(defn- in-guest [seed guest]
  (case guest
    :clj   seed
    :m1clj (m1/clj->m1clj seed)
    :m2clj (m2/clj->m2clj seed)))

(defn- mutation-problems
  "{[seed writer] first-problem} over every insertion that leaves the forms
   unchanged. An insertion that changes the program (`#_` in front of the
   only form, say) says nothing about the writer."
  []
  (reduce
    (fn [acc [k p]] (if (contains? acc k) acc (assoc acc k p)))
    {}
    (for [seed seeds
          [id from to widths write] writers
          :let [base (in-guest seed from)
                base-forms (forms from base)]
          at (insertion-points base)
          ins insertions
          :let [src (str (subs base 0 at) ins (subs base at))]
          :when (= base-forms (try (forms from src) (catch Throwable _ ::unreadable)))
          w (or widths [nil])
          :let [p (problem src from to #(write % w) (some? widths))]
          :when p]
      [[seed id] (assoc p :src src :width w)])))

(deftest inserted-trivia-survives-every-writer
  (let [actual     (mutation-problems)
        expected   (set (for [[seed by-finding] mutation-known-bad
                              [_ ids] by-finding
                              id ids]
                          [seed id]))
        unexpected (apply dissoc actual expected)
        fixed      (set/difference expected (set (keys actual)))]
    (testing "no writer loses inserted trivia outside the known-bad rows"
      (doseq [[[seed id] p] (sort-by (comp str key) unexpected)]
        (is (nil? p) (str id " on seed " (pr-str seed) " — " (pr-str p)))))
    (testing "every known-bad row still fails — delete the rows a fix closes"
      (is (empty? fixed) (str "no longer failing: " (pr-str (sort-by str fixed)))))))
