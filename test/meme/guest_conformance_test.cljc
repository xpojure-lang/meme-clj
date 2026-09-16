(ns meme.guest-conformance-test
  "Cross-guest conformance table — one shared input table, a per-guest
  expected column, asserted against all three registered guests.

  **This is a CHARACTERIZATION tier.** It pins what the three guests do
  *today*, including where they are wrong. Every row that asserts buggy
  behaviour carries a `CHARACTERIZATION — F<n>` comment naming the finding
  from `doc/review-2026-09.md`; the batch that fixes the finding flips the
  row in the same commit. A characterization test of a bug is green, so the
  all-tiers-green rule holds. (`meme/snapshot_test` is the same idea applied
  to tokens and forms; commit `f25e6e1` is the precedent for correcting a
  test that had pinned buggy behaviour.)

  **Why it lives in `test/meme/`.** No guest code is merged here —
  sovereignty is policy, and this is a *test* that reads three guests,
  which is exactly what `test/meme/` is for. The point of the per-guest
  column is that divergence becomes data. The discard rules differ per
  guest today (a lone top-level `#_a` survives in clj-lang and vanishes in
  both M-expression guests) and that asymmetry was buried in three files
  until it was written down as a table.

  **The two columns and what they mean.**

  - The *text* column is characterization. It changes when a batch lands.
  - The *form* column is an invariant. Every row's rendered text must
    re-read to the same form the toolkit's own native Clojure surface
    reads from the same input. That is true today for every discard row —
    at HEAD, F1 is a pure text-loss bug, not a form-corruption bug — and
    it is exactly what a naive RC3a breaks. Emitting `#_a(f x)` would keep
    the discard text and destroy the form.

  **The oracle** is `meme.tools.clj.parser.api/clj->forms` — the toolkit's
  own native Clojure-surface reading of the same input. It is portable, so
  this tier runs on both JVM and ClojureScript, and it sidesteps `#()`
  gensym naming, which makes `clojure.core/read-string` unusable as a
  direct oracle here. `meme.vendor-cross-check-test` is what gates that
  reading against `clojure.core/read-string` (baseline 0 divergences), so
  the chain to real Clojure is closed there, not re-litigated here.

  **Form equality is not enough.** `clojure.core/=` ignores metadata and
  `pr-str` hides it, so a metadata-relocation bug passes both. The
  soundness table below compares with `same-form?`, which walks the whole
  tree comparing `meta` at every node. The review's original refutation of
  the sugar-head claim was wrong precisely because it compared printed
  output."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [m1clj-lang.api :as m1]
            [m2clj-lang.api :as m2]
            [clj-lang.api :as cl]
            [meme.tools.clj.parser.api :as clj-parser]))

;; ---------------------------------------------------------------------------
;; The guests
;; ---------------------------------------------------------------------------

(defn- clj-render
  "clj-lang's analogue of clj->m1clj: Clojure source in, Clojure source out,
   through the same AST tier and this guest's own printer."
  [src]
  (cl/format-clj src {:style "flat"}))

(def ^:private guests
  "The three registered guests, each as {surface-render, surface-read}.
   Keyed in the same order every table below uses."
  [{:id :m1clj :render m1/clj->m1clj :read m1/m1clj->forms}
   {:id :m2clj :render m2/clj->m2clj :read m2/m2clj->forms}
   {:id :clj   :render clj-render    :read clj-parser/clj->forms}])

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- attempt
  "Run `f`, returning its value or `[::threw <message>]`. Several rows in the
   soundness table throw on re-read — that is the finding, not a test error."
  [f]
  (try (f)
       (catch #?(:clj Throwable :cljs :default) e
         [::threw (or #?(:clj (.getMessage ^Throwable e) :cljs (.-message e))
                      "<no message>")])))

(defn- threw? [x] (and (vector? x) (= ::threw (first x))))

(defn- has-meta?
  [x]
  #?(:clj  (instance? clojure.lang.IObj x)
     :cljs (satisfies? IWithMeta x)))

(defn- meta-tree
  "The metadata attached at every node of `form`, as a comparable tree.

   Ordered collections keep their child order. Maps and sets collect their
   children into a set, because iteration order is not part of their value —
   but a map keeps each entry's key and value paired inside that set, so
   metadata cannot silently migrate from one entry to another. Records walk
   as maps, which is what makes the `CljSyntaxQuote` / `CljUnquote` AST
   sentinels comparable."
  [form]
  (let [m (when (has-meta? form) (meta form))
        sub (cond
              (map? form)  (set (map (fn [[k v]] [(meta-tree k) (meta-tree v)]) (seq form)))
              (set? form)  (set (map meta-tree (seq form)))
              (coll? form) (vec (map meta-tree (seq form)))
              :else        [])]
    [m sub]))

(defn- same-form?
  "Form equality that does NOT ignore metadata.

   `clojure.core/=` ignores metadata and `pr-str` hides it, so a bug that
   relocates `^{:tag String}` from a call's head to the enclosing list
   passes both. This does not."
  [a b]
  (and (= a b) (= (meta-tree a) (meta-tree b))))

(defn- oracle
  "The toolkit's own native Clojure-surface reading of `clj-src`."
  [clj-src]
  (attempt #(clj-parser/clj->forms clj-src)))

(defn- round-trip
  "Render `clj-src` onto `guest`'s surface and read it back.
   Returns {:text <surface text or ::threw> :forms <forms or ::threw>}."
  [guest clj-src]
  (let [text (attempt #((:render guest) clj-src))]
    {:text  text
     :forms (if (threw? text) text (attempt #((:read guest) text)))}))

(defn- sound?
  "True when re-reading the guest's rendered text yields the oracle form,
   metadata included."
  [guest clj-src]
  (let [{:keys [forms]} (round-trip guest clj-src)
        orc (oracle clj-src)]
    (and (not (threw? forms))
         (not (threw? orc))
         (same-form? forms orc))))

(defn- render
  "The guest's surface text for `clj-src`."
  [guest clj-src]
  (:text (round-trip guest clj-src)))

(defn- guest-by [id] (first (filter #(= id (:id %)) guests)))

;; ---------------------------------------------------------------------------
;; 1. Discards — the per-guest text column
;; ---------------------------------------------------------------------------

(def ^:private discard-table
  "clj-source → the surface text each guest emits today.

   Read the three right-hand columns as the answer to 'what does this guest
   do with a `#_` it was handed?'. Today the answer is 'deletes it' almost
   everywhere; the two exceptions are the whole reason this table exists.

   | row | after RC3a | note |
   |---|---|---|
   | everything inside a list, vector, set | kept | F1 closed |
   | a discard before the head | re-seated as a leading argument, in order | M-expression guests only |
   | a list whose children are ALL discards | collapsed to `()` in m1clj/m2clj | recorded decision |
   | inside a **map** | kept — `without-discards` is semantic, not cosmetic | — |
   | a lone top-level `#_a` | kept in all three | F1 closed |
   | stacked `#_#_a b c` | inner operand still deleted | out of RC3a's scope |
   | a discard inside `#()`, from *guest* source | still deleted at build time | out of RC3a's scope |"
  ;;  clj source            m1clj                m2clj                clj-lang
  [["(#_a f x)"           "f(#_a x)"           "f(#_a x)"           "(#_a f x)"]
   ;; Two or more discards before the head. RC3a (A′) case (3) requires that
   ;; EVERY preceding discard be re-seated as an argument, in order — an
   ;; implementation that keeps only the first still satisfies the single
   ;; discard row above and still re-reads to the oracle form, so without
   ;; these three rows the load-bearing half of commit C1.4 has no test.
   ["(#_a #_b f x)"       "f(#_a #_b x)"       "f(#_a #_b x)"       "(#_a #_b f x)"]
   ["(#_a f #_b x)"       "f(#_a #_b x)"       "f(#_a #_b x)"       "(#_a f #_b x)"]
   ["(#_a #_b f #_c x)"   "f(#_a #_b #_c x)"   "f(#_a #_b #_c x)"   "(#_a #_b f #_c x)"]
   ["(f #_a x)"           "f(#_a x)"           "f(#_a x)"           "(f #_a x)"]
   ["(f x #_a)"           "f(x #_a)"           "f(x #_a)"           "(f x #_a)"]
   ;; The four headless rows. m1clj and m2clj collapse to `()` — a recorded
   ;; DECISION, not an oversight: their head lives OUTSIDE the parens, so
   ;; `#_a()` would re-read as a discard of the whole call and m2clj's
   ;; `(#_a)` would lower to `(quote ())` rather than `()`. clj-lang has
   ;; real parens and keeps the text.
   ["(#_a)"               "()"                 "()"                 "(#_a)"]
   ["(#_a #_b)"           "()"                 "()"                 "(#_a #_b)"]
   ["((#_a #_b) x)"       "()(x)"              "()(x)"              "((#_a #_b) x)"]
   ["{:k (#_a #_b)}"      "{:k ()}"            "{:k ()}"            "{:k (#_a #_b)}"]
   ["#_a (f x)"           "#_a\n\nf(x)"        "#_a\n\nf(x)"        "#_a\n\n(f x)"]
   ;; Out of scope: the CST carries the stacking (parselets.cljc:126) but
   ;; ast/build.cljc:287-288 drops it and CljDiscard has no field for it, so
   ;; the INNER operand is still lost in every guest. The outer one now
   ;; survives, which is why this row moved at all.
   ["#_#_a b c"           "#_b\n\nc"           "#_b\n\nc"           "#_b\n\nc"]
   ;; `#()` from CLOJURE source: the clj parser hands the anon-fn a single
   ;; list child, so the discard lives inside that CljList and the printers
   ;; recover it. From *guest* source the discard never enters the AST at
   ;; all — see `anon-fn-discards-are-lost-on-the-guest-source-path`.
   ["#(#_a inc %)"        "#(inc(#_a %))"      "#(inc(#_a %))"      "#(#_a inc %)"]
   ;; All-discard anon-fn body: the same headless collapse as above.
   ["#(#_x)"              "#(())"              "#(())"              "#(#_x)"]
   ["[1 #_2 3]"           "[1 #_2 3]"          "[1 #_2 3]"          "[1 #_2 3]"]
   ["#{1 #_2 3}"          "#{1 #_2 3}"         "#{1 #_2 3}"         "#{1 #_2 3}"]
   ;; `without-discards` is semantic, not cosmetic: it keeps the map even,
   ;; matching read-string. This row must never move.
   ["{:a 1 #_:b :c 2}"    "{:a 1 #_:b :c 2}"   "{:a 1 #_:b :c 2}"   "{:a 1 #_:b :c 2}"]
   ["#_a"                 "#_a"                "#_a"                "#_a"]])

(deftest discard-text-per-guest
  ;; RC3a has landed; this is no longer a characterization of F1 but the
  ;; contract. What RC3a did to the table was NOT uniform, so "every lost
  ;; `#_` flips" was wrong in both directions. What actually moved:
  ;;
  ;;   re-seated   `(#_a f x)` and the three multi-discard rows → the head
  ;;               is the first non-discard child and every preceding
  ;;               discard becomes a leading argument, in order (A′ case 3).
  ;;               `(f #_a x)`, `(f x #_a)`, `[1 #_2 3]`, `#{1 #_2 3}`
  ;;               likewise keep their discards.
  ;;   unchanged   `(#_a)`, `(#_a #_b)`, `((#_a #_b) x)`, `{:k (#_a #_b)}`
  ;;               stay collapsed to `()` in m1clj and m2clj. That is A′
  ;;               case (2), a recorded DECISION, not an oversight: an
  ;;               M-expression surface cannot put content inside a headless
  ;;               paren. The same four rows DID change in clj-lang, which
  ;;               has real parens and does not collapse.
  ;;   bridge      the lone `#_a` row moved from "" to "#_a" in m1clj and
  ;;               m2clj. That is step (B), not step (A).
  ;;   not blocked The two `#()` rows were tagged "blocked" before the batch,
  ;;               on the plan's claim that the anon-fn body filter kept the
  ;;               discard out of the AST for the M-expression guests. That
  ;;               is true only of GUEST source. From Clojure source the
  ;;               clj parser gives the anon-fn a single list child, the
  ;;               discard rides inside that CljList, and all three guests
  ;;               recover it — so `#(#_a inc %)` moved here. The row that
  ;;               genuinely cannot move is on the guest-source path; it has
  ;;               its own test below.
  ;;   partial     `#_#_a b c` is explicitly out of scope: the OUTER discard
  ;;               now survives, the inner operand is still lost.
  ;;   must-not-move  the map row. `without-discards` is semantic, not
  ;;               cosmetic: it keeps `{:a 1 #_:b :c 2}` even, matching
  ;;               `read-string`.
  (testing "each guest's rendered text for a source containing discards"
    (doseq [[src expect-m1 expect-m2 expect-clj] discard-table
            [guest expected] (map vector guests [expect-m1 expect-m2 expect-clj])]
      (is (= expected (render guest src))
          (str (name (:id guest)) " rendering " (pr-str src))))))

(deftest discard-form-is-preserved-everywhere
  ;; INVARIANT — held before RC3a and must hold after. Before the batch, F1
  ;; was a pure text-loss bug: every row above still re-read to the oracle
  ;; form. A naive RC3a that emits `#_a(f x)` keeps the text and breaks
  ;; this, which is a strictly worse bug than the one it set out to fix.
  ;; If this test fails, the change is wrong — not the test.
  (testing "re-reading the rendered text yields the same form the toolkit reads from the input"
    (doseq [[src] discard-table
            guest guests]
      (is (sound? guest src)
          (str (name (:id guest)) " lost or changed the FORM of " (pr-str src)
               " — rendered " (pr-str (render guest src)))))))

(deftest lone-top-level-discard-survives-in-every-guest
  ;; Was `lone-top-level-discard-diverges-between-guests`, a CHARACTERIZATION
  ;; of F1. RC3a step (B) closed the divergence, so the test is renamed and
  ;; inverted rather than deleted — the asymmetry is the thing worth pinning.
  ;;
  ;; Before the batch: clj-lang kept `#_a`, but only by accident. Its bridge
  ;; filtered the discard out, the child list came back empty, and
  ;; `format-clj`'s `(if (empty? children) source ...)` fallback returned the
  ;; original text. m1clj's and m2clj's `clj->m1clj` / `clj->m2clj` have no
  ;; such fallback, so they returned the empty string — total content loss.
  ;;
  ;; After the batch all three keep the discard for the same reason, and
  ;; clj-lang no longer takes the empty-children fallback at all.
  (testing "a file that is nothing but a discard"
    (is (= "#_a" (render (guest-by :m1clj) "#_a")))
    (is (= "#_a" (render (guest-by :m2clj) "#_a")))
    (is (= "#_a" (render (guest-by :clj)   "#_a"))))
  (testing "preservation is general now, not positional — a real form alongside it"
    (is (= "#_a\n\nf(x)" (render (guest-by :m1clj) "#_a (f x)")))
    (is (= "#_a\n\nf(x)" (render (guest-by :m2clj) "#_a (f x)")))
    (is (= "#_a\n\n(f x)" (render (guest-by :clj) "#_a (f x)")))))

;; ---------------------------------------------------------------------------
;; 2. Sugar call heads — the soundness column
;; ---------------------------------------------------------------------------

(def ^:private syntax-quote-head-src
  ;; Built rather than written literally so the backtick is unambiguous
  ;; in source: the Clojure form `(`f x)`.
  (str "(" \` "f x)"))

(def ^:private sugar-head-table
  "A Clojure list whose HEAD is written in prefix notation. The M-expression
   guests render the head outside the parens, so `(@f x)` becomes `@f(x)` —
   and re-reading that applies the prefix to the whole call instead of to
   the head. Eight notations are unsound in m1clj; m2clj adds a ninth,
   because it re-sugars an explicit `(quote f)` head into `'f`.

   clj-lang is sound on every row. It has real parens."
  ;;  clj source                    m1clj  m2clj  clj    finding
  [["(@f x)"                        false  false  true   "F3"]
   ["('f x)"                        false  false  true   "F3"]
   ["(#'f x)"                       false  false  true   "F3"]
   [syntax-quote-head-src           false  false  true   "F3"]
   ["(~f x)"                        false  false  true   "F3"]
   ["(~@f x)"                       false  false  true   "F3"]
   ["(#inst \"2020-01-01\" x)"      false  false  true   "F3"]
   ["(^{:tag String} f x)"          false  false  true   "F3"]
   ["((quote f) x)"                 true   false  true   "F20"]
   ;; Controls — heads that are already delimited, or are plain values,
   ;; round-trip fine. RC4 must not widen its refusal onto any of these.
   ["((var f) x)"                   true   true   true   "none"]
   ["((f g) x)"                     true   true   true   "none"]
   ["(#(inc %) x)"                  true   true   true   "none"]
   ["(#{1} x)"                      true   true   true   "none"]
   ["([] x)"                        true   true   true   "none"]
   ["({} x)"                        true   true   true   "none"]
   ["(\"str\" x)"                   true   true   true   "none"]
   ["(:kw x)"                       true   true   true   "none"]
   ["(1 x)"                         true   true   true   "none"]
   ["(nil x)"                       true   true   true   "none"]
   ["(#?(:clj 1) x)"                true   true   true   "none"]])

(deftest sugar-call-head-soundness
  ;; CHARACTERIZATION — F3, F20. Every `false` cell is a finding, but RC4
  ;; (commit C3.1) does NOT flip them all to `true`, and expecting that
  ;; would make the batch look half-finished when it is correct.
  ;;
  ;; RC4's rule is "print a head in prefix notation only when re-reading the
  ;; emitted text yields the same form", and it has two outcomes:
  ;;
  ;;   re-spelled  `@f`, `'f` and `#'f` have a call spelling — `deref(f)`,
  ;;               `quote(f)`, `var(f)` — so those rows, plus m2clj's
  ;;               `((quote f) x)`, become `true`.
  ;;   refused     syntax-quote, unquote, unquote-splicing, the tagged
  ;;               literal and `^meta` have no call spelling. RC4 throws
  ;;               `:m1clj/unrepresentable-head` instead of emitting text
  ;;               that lies. A render that throws is also not sound, so
  ;;               those cells STAY `false` — for the opposite reason.
  ;;
  ;; `sound?` is deliberately two-valued. It answers "can this text be
  ;; trusted", which is the question the tier exists to ask, and a refusal
  ;; and a corruption are both "no". Distinguishing them is RC4's own job:
  ;; the plan gives `:m1clj/unrepresentable-head` a third bucket in the
  ;; vendor gate, and that is where the refusal must be asserted.
  (testing "re-reading a rendered prefix-notation call head"
    (doseq [[src sound-m1 sound-m2 sound-clj finding] sugar-head-table
            [guest expected] (map vector guests [sound-m1 sound-m2 sound-clj])]
      (is (= expected (sound? guest src))
          (str (name (:id guest)) " " (pr-str src) " (" finding ") — rendered "
               (pr-str (render guest src)))))))

(deftest m2clj-has-one-more-unsound-head-than-m1clj
  ;; CHARACTERIZATION — F20. The two M-expression guests do NOT share an
  ;; unsound set, and nothing recorded that before. m2clj re-spells an
  ;; explicit `(quote f)` head as `'f`, so a form that is sound in m1clj
  ;; is corrupt in m2clj.
  (testing "an explicit (quote f) head"
    (is (= "quote(f)(x)" (render (guest-by :m1clj) "((quote f) x)")))
    (is (= "'f(x)"       (render (guest-by :m2clj) "((quote f) x)")))
    (is (= [(list (list 'quote 'f) 'x)]
           (m1/m1clj->forms "quote(f)(x)")))
    (is (= [(list 'quote (list 'f 'x))]
           (m2/m2clj->forms "'f(x)"))
        "m2clj re-reads its own output as a quote of the whole call"))
  (testing "the unsound counts"
    ;; A guard on the table's shape, not on guest behavior — the row-by-row
    ;; assertions above are what exercise the guests. It exists so that
    ;; deleting a row to make a batch look finished shows up as a failure.
    (let [unsound (fn [idx] (count (remove #(nth % idx) sugar-head-table)))]
      (is (= 8 (unsound 1)) "m1clj")
      (is (= 9 (unsound 2)) "m2clj")
      (is (= 0 (unsound 3)) "clj-lang"))))

(deftest metadata-on-a-call-head-silently-relocates
  ;; CHARACTERIZATION — F3, and the reason `same-form?` exists.
  ;; `^{:tag String}` belongs to the head symbol `f`. After a round trip it
  ;; is attached to the enclosing list instead. `=` and `pr-str` both say
  ;; the round trip was clean; only `meta` shows the corruption. The
  ;; review's original refutation of this claim failed exactly here.
  (let [src "(^{:tag String} f x)"
        orc (first (clj-parser/clj->forms src))
        rt  (first (m1/m1clj->forms (m1/clj->m1clj src)))]
    (testing "the trap: both of the usual comparisons pass"
      (is (= orc rt))
      (is (= (pr-str orc) (pr-str rt))))
    (testing "the metadata has moved off the head and onto the list"
      (is (= {:tag 'String} (meta (first orc))) "oracle: tag is on the head symbol")
      (is (nil? (meta orc))                     "oracle: nothing on the list")
      (is (nil? (meta (first rt)))              "round trip: head symbol lost its tag")
      (is (= {:tag 'String} (meta rt))          "round trip: tag landed on the list"))
    (testing "which is what same-form? is for"
      (is (not (same-form? orc rt))))))

;; ---------------------------------------------------------------------------
;; 3. The same-surface format path
;; ---------------------------------------------------------------------------

(def ^:private format-discard-table
  "Guest surface in, same guest surface out — the path `bb meme format` uses.
   `clj->m1clj` and `format-m1clj` are different entry points; before RC3a
   they did NOT agree on a discard-only file, so both are still pinned."
  ;;  m1clj source        m1clj format      m2clj source        m2clj format
  [["f(#_a x)"           "f(#_a x)"         "f(#_a x)"          "f(#_a x)"]
   ["f(#_a #_b)"         "f(#_a #_b)"       "f(#_a #_b)"        "f(#_a #_b)"]
   ["[1 #_2 3]"          "[1 #_2 3]"        "[1 #_2 3]"         "[1 #_2 3]"]
   ;; Before RC3a this row survived only because a discard-only file left
   ;; the bridge with no children and `format-m1clj`'s
   ;; `(if (empty? children) source ...)` fallback returned the source
   ;; untouched. Now the discard is a real child and is genuinely printed.
   ["#_a"                "#_a"              "#_a"               "#_a"]])

(deftest format-path-keeps-discards
  ;; Was `format-path-deletes-discards`, a CHARACTERIZATION of F1 on the
  ;; path that writes to disk. RC3a closed it; renamed and inverted.
  (testing "m1clj and m2clj canonical formatting of source containing discards"
    (doseq [[m1-src m1-out m2-src m2-out] format-discard-table]
      (is (= m1-out (m1/format-m1clj m1-src nil)) (str "m1clj format " (pr-str m1-src)))
      (is (= m2-out (m2/format-m2clj m2-src nil)) (str "m2clj format " (pr-str m2-src)))))
  (testing "a discard among real arguments survives a defn body"
    ;; The layout also changes: `#_dead-code` is an extra positional
    ;; argument, and form-shape decomposers index positionally, so `defn`
    ;; no longer matches its `[name params body]` shape and drops to the
    ;; structural body sequence. That is expected churn, not a regression.
    (is (= "defn( f [x] #_dead-code inc(x))"
           (m1/format-m1clj "defn(f [x]\n  #_dead-code\n  inc(x))" nil)))
    (is (str/includes? (m1/format-m1clj "defn(f [x]\n  #_dead-code\n  inc(x))" nil)
                       "#_dead-code")
        "F1 closed: the commented-out form is still in the formatter's output"))
  (testing "clj-lang's own formatter keeps them too, with no headless collapse"
    (is (= "(f #_a x)" (cl/format-clj "(f #_a x)" nil)))
    (is (= "(#_a)"     (cl/format-clj "(#_a)" nil))
        "clj-lang has real parens — it must NOT copy the M-expression collapse")
    (is (= "#_a"       (cl/format-clj "#_a" nil)))))

(deftest anon-fn-discards-are-lost-on-the-guest-source-path
  ;; RC3a does NOT fully close F1, and this is the exact residue.
  ;;
  ;; `meme.tools.clj.ast.build`'s `:anon-fn` branch filters CljDiscard out of
  ;; the children it uses to BUILD CljAnonFn's `:body`, so when the guest's
  ;; own parser hands `#(` a flat child list the discard never enters the
  ;; AST and no printer change can bring it back. Declared out of scope:
  ;; recovering it needs CljAnonFn to carry a child VECTOR rather than one
  ;; body node, threaded through build, lower and three sovereign printers,
  ;; and keeping the discard would make the effective child count 2 and
  ;; wrongly trigger the implicit-`do` wrap at build.cljc:335-340.
  ;;
  ;; The CLOJURE-source path is not affected — see the `#(#_a inc %)` row in
  ;; `discard-table`, where all three guests recover it, because the clj
  ;; parser gives the anon-fn a single CljList child instead.
  (testing "guest source: the discard is dropped at build time"
    (is (= "#(inc(%))" (m1/format-m1clj "#(#_a inc(%))" nil)))
    (is (= "#(inc(%))" (m2/format-m2clj "#(#_a inc(%))" nil))))
  (testing "clj source through the same guests: the discard survives"
    (is (= "#(inc(#_a %))" (m1/clj->m1clj "#(#_a inc %)")))
    (is (= "#(inc(#_a %))" (m2/clj->m2clj "#(#_a inc %)")))
    (is (= "#(#_a inc %)"  (clj-render "#(#_a inc %)"))))
  (testing "an all-discard #() body is still rejected outright on the guest path"
    ;; Pre-existing and unchanged by RC3a: build raises before any printer
    ;; runs, because the filtered body is empty.
    (doseq [[id f] [[:m1clj #(m1/format-m1clj "#(#_x)" nil)]
                    [:m2clj #(m2/format-m2clj "#(#_x)" nil)]]]
      (let [r (attempt f)]
        (is (threw? r) (str (name id) " should throw on #(#_x)"))
        (is (str/includes? (second r) "#() requires a body")
            (str (name id) " message: " (pr-str (second r))))))))

;; ---------------------------------------------------------------------------
;; 4. A discard following a prefix macro
;; ---------------------------------------------------------------------------

(deftest discard-after-a-prefix-macro-is-eaten-as-its-operand
  ;; CHARACTERIZATION — F5, and the worst row in this file: unlike every
  ;; discard row in section 1, this one corrupts the FORM, not just the
  ;; text. The prefix parselet fetches the next node without skipping
  ;; discards, so `@#_a b` derefs `nil` and leaves `b` stranded as a second
  ;; top-level form. Real Clojure reads `(deref b)`. RC5-discard (commit
  ;; C3.7) fixes it in the Pratt engine, for every guest at once.
  (testing "deref"
    (is (= [(list 'clojure.core/deref nil) 'b] (m1/m1clj->forms "@#_a b")))
    (is (= [(list 'clojure.core/deref nil) 'b] (m2/m2clj->forms "@#_a b")))
    (is (= [(list 'clojure.core/deref nil) 'b] (clj-parser/clj->forms "@#_a b"))))
  (testing "quote"
    (is (= [(list 'quote nil) 'b] (m1/m1clj->forms "'#_a b")))
    (is (= [(list 'quote nil) 'b] (m2/m2clj->forms "'#_a b")))
    (is (= [(list 'quote nil) 'b] (clj-parser/clj->forms "'#_a b"))))
  (testing "var-quote rejects the nil outright instead of skipping the discard"
    (doseq [[id read-fn] [[:m1clj m1/m1clj->forms]
                          [:m2clj m2/m2clj->forms]
                          [:clj   clj-parser/clj->forms]]]
      (let [r (attempt #(read-fn "#'#_a b"))]
        (is (threw? r) (str (name id) " should throw on #'#_a b"))
        (is (str/includes? (second r) "requires a symbol")
            (str (name id) " message: " (pr-str (second r)))))))
  (testing "the printer half — the discard TEXT survives today, and must keep surviving"
    ;; RC5-discard has two halves. The parser half stops the prefix parselet
    ;; consuming the discard as its operand; the printer half has to keep
    ;; emitting the discard once it is no longer the operand. A parser-only
    ;; fix turns the form rows above green while silently deleting this text,
    ;; and nothing else in the suite would notice. Pinned for all three
    ;; guests. After RC5-discard these become one form rather than two, but
    ;; `#_a` must still be in the output.
    (doseq [[src expected] [["@#_a b" "@#_a\n\nb"]
                            ["'#_a b" "'#_a\n\nb"]]]
      (is (= expected (m1/format-m1clj src nil)) (str "m1clj " (pr-str src)))
      (is (= expected (m2/format-m2clj src nil)) (str "m2clj " (pr-str src)))
      (is (= expected (cl/format-clj src nil))   (str "clj-lang " (pr-str src))))))

;; ---------------------------------------------------------------------------
;; 5. Lists, quoted and empty
;; ---------------------------------------------------------------------------

(def ^:private list-table
  "Quoted and empty lists across the three guests. Every row is correct
   today.

   These go through the AST path (`clj->ast` → printer → guest reader),
   which is the path both RC3a's (A′) head rewrite and m2clj's bare-paren
   rule touch — `'(1 2 3)` renders as `'1(2 3)` in m1clj and as a bare
   `(1 2 3)` in m2clj, and both must keep re-reading to `(quote (1 2 3))`.

   They do NOT reach `meme.tools.clj.cst-reader`, so they say nothing about
   F11, whose `:list` branch returns a fresh `()` without inspecting
   `:children`. That defect lives on the form path and its test belongs in
   `meme/tools/clj/cst_reader_test` per the plan, not here."
  ;;  clj source          m1clj            m2clj        clj-lang
  [["'()"                "'()"            "'()"        "'()"]
   ["'(1 2 3)"           "'1(2 3)"        "(1 2 3)"    "'(1 2 3)"]
   ["(quote (1 2 3))"    "quote(1(2 3))"  "(1 2 3)"    "(quote (1 2 3))"]
   ["()"                 "()"             "()"         "()"]
   ["(())"               "()()"           "()()"       "(())"]
   ["'[]"                "'[]"            "'[]"        "'[]"]])

(deftest quoted-and-empty-lists
  (testing "each guest's surface text"
    (doseq [[src expect-m1 expect-m2 expect-clj] list-table
            [guest expected] (map vector guests [expect-m1 expect-m2 expect-clj])]
      (is (= expected (render guest src))
          (str (name (:id guest)) " rendering " (pr-str src)))))
  (testing "all sound — the quoted non-empty list keeps its elements in every guest"
    (doseq [[src] list-table
            guest guests]
      (is (sound? guest src)
          (str (name (:id guest)) " " (pr-str src)))))
  (testing "m2clj spells a quoted list as a bare paren, and that must not make () a quote"
    (is (= "()" (render (guest-by :m2clj) "()")))
    (is (= [()] (m2/m2clj->forms "()")) "() is the empty list, not (quote ())")))

;; ---------------------------------------------------------------------------
;; 6. The table is a table
;; ---------------------------------------------------------------------------

(deftest every-table-covers-every-guest
  ;; A guard against the failure mode this tier exists to prevent: a row
  ;; added for one guest and quietly not checked against the other two.
  (testing "three guests, three columns"
    (is (= 3 (count guests)))
    (is (= [:m1clj :m2clj :clj] (mapv :id guests)))
    (doseq [[label table width] [["discard-table" discard-table 4]
                                 ["sugar-head-table" sugar-head-table 5]
                                 ["format-discard-table" format-discard-table 4]
                                 ["list-table" list-table 4]]]
      (doseq [row table]
        (is (= width (count row)) (str label " row " (pr-str (first row))))))))
