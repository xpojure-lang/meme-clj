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
            [jolt-lang.api :as jolt]
            [jolt-lang.grammar :as jolt-grammar]
            [meme.registry :as registry]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [meme.tools.clj.expander :as expander]
            [meme.tools.parser :as parser]
            [meme.test-util :as tu]))

;; ---------------------------------------------------------------------------
;; Census
;; ---------------------------------------------------------------------------

(def ^:private guests
  {:clj   {:grammar clj-grammar/grammar :->forms clj-parser/clj->forms}
   :m1clj {:grammar m1-grammar/grammar  :->forms m1/m1clj->forms}
   :m2clj {:grammar m2-grammar/grammar  :->forms m2/m2clj->forms}
   :jolt  {:grammar jolt-grammar/grammar :->forms jolt/jolt->forms}})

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
  (let [toks (cst-tokens (parser/parse src (get-in guests [guest :grammar])))]
    {:comments (->> toks (filter #(= :comment (:type %))) (map (comp str/trimr :raw)) frequencies)
     :discards (->> toks (filter #(= :discard (:type %))) count)}))

(defn- forms
  "Forms with syntax-quotes expanded and gensyms normalised — two readings
   of one program allocate different gensyms inside a syntax-quote."
  [guest src]
  (mapv tu/normalize-form (expander/expand-forms ((get-in guests [guest :->forms]) src))))

(defn- refusal?
  "The documented `:m1clj/unrepresentable-head` refusal: the writer declines
   rather than emit text that reads differently. Not a conservation failure
   — from a writer of M-expressions, the only writers that can meet a head
   they cannot write. Any other writer that refuses has failed: counting
   every refusal as no problem let a writer that refused everything pass."
  [to e]
  (and (#{:m1clj :m2clj} to)
       (= :m1clj/unrepresentable-head (:type (ex-data e)))))

(defn- problem
  "nil when `write` conserves `src`, else a map naming what went wrong.
   `settle` (nil: no check) is canon at the writer's width in the guest
   written: what a formatter makes of its own output, or what `format` makes
   of a converter's. A writer that lays out as canon does is a fixed point of
   it, so `format --check` passes on a file it has just written."
  [src from to write settle]
  (let [out (try (write src)
                 (catch Throwable e (if (refusal? to e) ::refused {:kind :throws :message (ex-message e)})))]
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

          (and settle (not= out (settle out)))
          {:kind :not-canon :out out :canon (settle out)})))))

;; ---------------------------------------------------------------------------
;; Writers
;; ---------------------------------------------------------------------------

(def ^:private canon-of
  "guest → (fn [text width] → canon text): `format` of that guest."
  {:clj   #(clj-lang/format-clj %1 {:width %2})
   :m1clj #(m1/format-m1clj %1 {:width %2})
   :m2clj #(m2/format-m2clj %1 {:width %2})
   :jolt  #(jolt/format-jolt %1 {:width %2})})

(def ^:private writers
  "[id from to widths write-fn]. `widths` nil means the writer is flat and
   takes no width; every other writer lays out as canon does, and is checked
   to be a fixed point of canon in the guest it writes (`problem`'s
   `settle`). The `:cli-` writers are the adapters the CLI's converters
   call, which take the CLI's opts; the library converters are the rows
   above them. `--style clj` is canon in clj mode, so its output is clj-lang
   canon."
  [[:clj-fmt   :clj   :clj   [30 80] #(clj-lang/format-clj %1 {:width %2})]
   [:to-m1clj  :clj   :m1clj nil     (fn [s _] (m1/clj->m1clj s))]
   [:to-m2clj  :clj   :m2clj nil     (fn [s _] (m2/clj->m2clj s))]
   [:m1-fmt    :m1clj :m1clj [30 80] #(m1/format-m1clj %1 {:width %2})]
   [:m1-to-clj :m1clj :clj   nil     (fn [s _] (m1/m1clj->clj s))]
   [:m2-fmt    :m2clj :m2clj [30 80] #(m2/format-m2clj %1 {:width %2})]
   [:m2-to-clj :m2clj :clj   nil     (fn [s _] (m2/m2clj->clj s))]
   [:cli-to-m1clj  :clj   :m1clj [30 80] #(m1/to-m1clj %1 {:width %2})]
   [:cli-to-m2clj  :clj   :m2clj [30 80] #(m2/to-m2clj %1 {:width %2})]
   [:cli-m1-to-clj :m1clj :clj   [30 80] #(m1/to-clj %1 {:width %2})]
   [:cli-m2-to-clj :m2clj :clj   [30 80] #(m2/to-clj %1 {:width %2})]
   [:m1-style-clj  :m1clj :clj   [30 80] #(m1/format-m1clj %1 {:width %2 :style "clj"})]
   [:m2-style-clj  :m2clj :clj   [30 80] #(m2/format-m2clj %1 {:width %2 :style "clj"})]
   [:jolt-fmt      :jolt  :jolt  [30 80] #(jolt/format-jolt %1 {:width %2})]
   [:jolt-to-clj   :jolt  :clj   [30 80] #(jolt/jolt->clj %1 {:width %2})]])

(defn- settle-for
  "`problem`'s `settle` for a writer of `to` at width `w`; nil for a flat
   writer."
  [to widths w]
  (when (some? widths) #((canon-of to) % w)))

;; ---------------------------------------------------------------------------
;; Corpus tier
;; ---------------------------------------------------------------------------

(def ^:private corpus-known-bad
  "file → finding, for every clj-source writer (`:clj-fmt`, `:to-m1clj`,
   `:to-m2clj`). Empty: C1 was the last loss the corpus shows (40 comment
   lines in 13 files, closed in Phase 0)."
  {})

(defn- files-under [dir re]
  (->> (file-seq (io/file dir))
       (filter #(.isFile ^java.io.File %))
       (filter #(re-find re (.getName ^java.io.File %)))
       (map #(.getPath ^java.io.File %))
       sort))

(def ^:private corpus-dirs
  ["test/vendor" "src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src"
   "jolt-lang/src" "jolt-host" "test/examples" "test/resources" "examples"])

(defn- corpus-files
  "[file guest] for every file under the corpus dirs whose extension a guest
   claims — the registry's table, so a new extension joins the gate by being
   claimed. The m2clj writers read the m1clj files too: m2clj adds a meaning
   only to a bare paren, which m1clj rejects, so every m1clj file is m2clj,
   and there is no m2clj corpus of its own."
  []
  (for [d corpus-dirs
        f (files-under d #"")
        :let [[guest] (registry/resolve-by-extension f)]
        :when (guests guest)
        g (if (= :m1clj guest) [:m1clj :m2clj] [guest])]
    [f g]))

(def ^:private corpus-unreadable
  "Corpus files the toolkit cannot read, each with the reason. A file that
   stops reading fails the test, and so does one of these that reads: an
   unreadable file is one no writer is checked on. Four files hid there
   through Phase 0 — malli's `transform.cljc`, both guests' `api.cljc` and an
   example test — all a map holding `#?@` that build rejected (P1-1)."
  {"test/resources/test_meme_ns/broken.m1clj" "a deliberately unclosed call, for the loader's error tests"})

(defn- readable? [guest src]
  (try ((get-in guests [guest :->forms]) src) true (catch Throwable _ false)))

(defn- corpus-problems
  "{[writer file] problem} over every corpus file its guest can read."
  [files]
  (into {}
        (for [[f guest] files
              :let [src (slurp f)]
              :when (readable? guest src)
              [id from to _ write] writers
              :when (= from guest)
              :let [p (problem src from to #(write % 80) nil)]
              :when p]
          [[id f] p])))

(deftest corpus-writers-conserve-trivia
  (let [files       (corpus-files)
        actual      (corpus-problems files)
        expected    (set (for [[f _] corpus-known-bad
                               id [:clj-fmt :to-m1clj :to-m2clj :cli-to-m1clj :cli-to-m2clj]]
                           [id f]))
        unexpected  (apply dissoc actual expected)
        fixed       (set/difference expected (set (keys actual)))]
    (testing "the corpus is not empty (G5: no vacuous pass)"
      (is (some (fn [[f g]] (and (= :clj g) (str/starts-with? f "test/vendor/"))) files)
          "test/vendor is empty — run `git submodule update --init`")
      (testing "and every writer has files to write"
        (is (= (set (map second writers)) (set (map second files))))))
    (testing "every corpus file is read, or listed as unreadable"
      (is (= (set (keys corpus-unreadable))
             (set (for [[f g] files :when (not (readable? g (slurp f)))] f)))))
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
   ;; A quoted list of one element: m2clj writes it as a bare paren, whose
   ;; head is inside it (the Phase 2 review's R2).
   "'(a)" "(f '(a))" "(quote (a))"
   ;; A list in head position: a quote call, whose `)` m2clj dropped the
   ;; trivia before (W6), and whose own leading trivia the converters
   ;; dropped (W68).
   "((quote x) y)"
   ;; A call as a columnar key, in a map and a binding vector, wide enough to
   ;; break at both widths: a `#_` before it sits on the key or on its head
   ;; by parser, and the key was measured without it (Phase C's review,
   ;; finding 1). And a quoted list as a call head, which m2clj writes as a
   ;; bare paren with what precedes it inside the call.
   "{(k :a) (fn [event] (println \"clicked\" event) (update! event) (render! event))}"
   "(let [(g x) (h yyyy zzzz) (k x) (m aaaaaaaaaa bbbbbbbbbb cccccccccc dddddddddd)] a)"
   "('(a b) x)"
   "(defn f [x] (+ x 1))" "(defn f \"doc\" [x] x)" "(let [a 1 b 2] (+ a b))"
   "(cond a b :else c)" "(case x 1 :a 2 :b :c)" "(ns foo (:require [a.b :as c]))"
   "(try (f) (catch Exception e (g e)) (finally (h)))" "(-> x (f 1) (g 2))"
   "(fn [a & more] a)" "(loop [i 0] (recur (inc i)))" "(defrecord R [a b])"
   "(.method obj arg)" "(Foo. 1)" "(Math/abs -1)"])

(def ^:private insertions [";; zz\n" "#_zz " "#_#_ y1 y2 "])

(def ^:private mutation-known-bad
  "finding → [writers claims?]. `claims?` takes a problem — `:base`, the seed
   in the writer's source guest; `:ins`, the insertion; `:at`, its offset —
   and says whether the loss is this finding's.

   A predicate per finding rather than a list of [seed writer] pairs: a pair
   that already fails for one reason would hide a second loss under it (the
   Phase 0 review stripped every comment from `#(` sources under `:m1-fmt`
   and this tier still passed). A problem no finding claims fails the test,
   and so does a [finding writer] that claims nothing — the phase that fixes
   a finding deletes its row, one writer at a time if need be."
  ;; Empty since Phase 2, which made a discard trivia: H4, G1-1, G1-2, C4,
  ;; M6 and D4 closed by construction, and C5 with the rule that a quote
  ;; collapses only when nothing written around it is lost. Phase C's seed
  ;; with a list in head position found W6 and W68; both are closed.
  {})

(defn- claimed-by
  "The finding that claims problem `p`, or nil."
  [p]
  (some (fn [[id [writers claims?]]]
          (when (and (writers (:writer p)) (claims? p)) id))
        mutation-known-bad))

(defn- insertion-points
  "Offsets where text can go without landing inside a string, a comment or a
   char literal: both sides of whitespace, after an opener, before a closer,
   after a prefix operator (between `'` and its operand — the Phase 2 review
   found a loss there that no other point reached), and the two ends."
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
              (#{\' \@ \` \^} c)         (recur (inc i) :code (conj acc (inc i)))
              :else                      (recur (inc i) :code acc))))))))

(defn- in-guest [seed guest]
  (case guest
    :clj   seed
    :m1clj (m1/clj->m1clj seed)
    :m2clj (m2/clj->m2clj seed)
    ;; Clojure is Jolt's surface as it is.
    :jolt  seed))

(defn- mutation-problems
  "Every problem, over every insertion that leaves the forms unchanged. An
   insertion that changes the program (`#_` in front of the only form, say)
   says nothing about the writer."
  []
  (vec
    (for [seed seeds
          [id from to widths write] writers
          :let [base (in-guest seed from)
                base-forms (forms from base)]
          at (insertion-points base)
          ins insertions
          :let [src (str (subs base 0 at) ins (subs base at))]
          :when (= base-forms (try (forms from src) (catch Throwable _ ::unreadable)))
          w (or widths [nil])
          :let [p (problem src from to #(write % w) (settle-for to widths w))]
          :when p]
      (assoc p :seed seed :writer id :base base :at at :ins ins :src src :width w))))

(deftest inserted-trivia-survives-every-writer
  (let [problems   (mutation-problems)
        unexpected (remove claimed-by problems)
        claimed    (set (keep #(when-let [id (claimed-by %)] [id (:writer %)]) problems))
        expected   (set (for [[id [writers _]] mutation-known-bad, w writers] [id w]))
        fixed      (set/difference expected claimed)]
    (testing "no writer loses inserted trivia outside the known-bad rows"
      (doseq [p (take 25 (sort-by (juxt :seed (comp str :writer) :at) unexpected))]
        (is (nil? p) (str (:writer p) " on seed " (pr-str (:seed p)) " — " (pr-str (dissoc p :out)))))
      (is (empty? unexpected) (str (count unexpected) " unclaimed problem(s)")))
    (testing "every known-bad row still fails — delete the rows a fix closes"
      (is (empty? fixed) (str "no longer failing: " (pr-str (sort-by str fixed)))))))
