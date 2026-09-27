(ns meme.guest-conformance-test
  "Cross-guest conformance table — one shared input table, a per-guest
  expected column, asserted against all three registered guests.

  **This is a CHARACTERIZATION tier.** It pins what the three guests do
  *today*, including where they are wrong. Every row that asserts buggy
  behaviour carries a `CHARACTERIZATION — F<n>` comment naming the finding
  from the 2026-09 review (removed from `doc/` once its remediation landed;
  in git history at `54c475a`); the batch that fixes the finding flips the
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
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.expander :as expander]))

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

(defn- keep-user-meta
  "Copy `from`'s user-visible metadata onto `to`, dropping reader position
   keys. Returns `to` unchanged when there is none."
  [from to]
  (if-let [m (not-empty (forms/strip-internal-meta (meta from)))]
    (with-meta to m)
    to))

(defn- canonical-unquotes
  "Rewrite meme's `CljUnquote` / `CljUnquoteSplicing` records into the list
   spelling Clojure's own reader produces: `(clojure.core/unquote x)`.

   The two spellings are ONE form. `LispReader` lowers `~x` to that list and
   `SyntaxQuoteReader` decides what is an unquote by testing exactly that
   shape; meme lowers `~x` to a record instead so the printer can put the
   `~` back. RC4 makes the printer emit the list spelling for an unquote in
   *call-head* position, where a `~` would bind to the whole call — so a
   sound round trip legitimately changes spelling without changing the form,
   and a comparison that cannot see through that would report the repair as
   a corruption.

   This is a NORMALISATION, not a weakening: `=` still has to hold after it,
   metadata included. The toolkit asserts the same equivalence in
   `meme.tools.clj.forms/sq-unquote?`, and
   `unquote-head-respelling-expands-identically` proves it holds where it
   matters — the expansion actually evaluated."
  [form]
  (let [walk (fn walk [x]
               (cond
                 ;; User metadata is carried across, or this normalisation
                 ;; would delete it from BOTH sides and go blind to exactly
                 ;; the corruption `same-form?` exists to catch. Position
                 ;; keys are dropped on purpose: the reader hangs :line/:col
                 ;; on the record, the re-read list spelling has none, and
                 ;; comparing two different texts' columns is meaningless.
                 (forms/unquote? x)
                 (keep-user-meta x (list 'clojure.core/unquote (walk (:form x))))

                 (forms/unquote-splicing? x)
                 (keep-user-meta x (list 'clojure.core/unquote-splicing (walk (:form x))))

                 ;; Records before map?, and rebuilt with assoc so the record
                 ;; type survives (into/empty would flatten it to a map).
                 (record? x)
                 (reduce (fn [r [k v]] (assoc r k (walk v))) x x)

                 (map? x)    (into (empty x) (map (fn [[k v]] [(walk k) (walk v)])) x)
                 (set? x)    (into (empty x) (map walk) x)
                 (vector? x) (with-meta (mapv walk x) (meta x))
                 (seq? x)    (with-meta (apply list (map walk x)) (meta x))
                 :else       x))]
    (walk form)))

(defn- sound?
  "True when re-reading the guest's rendered text yields the oracle form,
   metadata included, modulo the two spellings of an unquote."
  [guest clj-src]
  (let [{:keys [forms]} (round-trip guest clj-src)
        orc (oracle clj-src)]
    (and (not (threw? forms))
         (not (threw? orc))
         (same-form? (canonical-unquotes forms) (canonical-unquotes orc)))))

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
   ;; Stacked discards. `CljDiscard` now carries the earlier operands in
   ;; `:stacked`, so every marker and every discarded form survives the AST
   ;; round trip in all three guests. Before that the inner operand — and any
   ;; comment inside it — was deleted, and `meme format` wrote the loss to disk.
   ["#_#_a b c"           "#_#_a b\n\nc"       "#_#_a b\n\nc"       "#_#_a b\n\nc"]
   ["[#_#_ 1 2 3]"        "[#_#_1 2 3]"        "[#_#_1 2 3]"        "[#_#_1 2 3]"]
   ["[#_#_#_ 1 2 3 4]"    "[#_#_#_1 2 3 4]"    "[#_#_#_1 2 3 4]"    "[#_#_#_1 2 3 4]"]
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
   guests render the head outside the parens, so `(@f x)` became `@f(x)` —
   and re-reading that applied the prefix to the whole call instead of to
   the head. Eight notations were unsound in m1clj; m2clj had a ninth,
   because it re-sugared an explicit `(quote f)` head into `'f`.

   After RC4 five of them are REPAIRED and three are REFUSED. A refusal is
   still not `sound?` — a render that throws cannot be trusted either — so
   those three rows stay `false`, for the opposite reason. The deftest below
   says which is which, and `unrepresentable-head-is-a-refusal-not-a-lie`
   pins the difference so a regression cannot quietly turn a refusal back
   into a corruption.

   clj-lang is sound on every row. It has real parens."
  ;;  clj source                    m1clj  m2clj  clj    finding
  [["(@f x)"                        true   true   true   "F3"]
   ["('f x)"                        true   true   true   "F3"]
   ["(#'f x)"                       true   true   true   "F3"]
   [syntax-quote-head-src           false  false  true   "F3"]
   ["(~f x)"                        true   true   true   "F3"]
   ["(~@f x)"                       true   true   true   "F3"]
   ["(#inst \"2020-01-01\" x)"      false  false  true   "F3"]
   ["(^{:tag String} f x)"          false  false  true   "F3"]
   ["((quote f) x)"                 true   true   true   "F20"]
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
   ["(#?(:clj 1) x)"                true   true   true   "none"]
   ;; A record head. F12 makes a record render as `#ns.Rec{…}`, which is a
   ;; tag prefix like any other — so a record head became unsound the moment
   ;; records started printing correctly, and RC4's seam has to cover it.
   ;; The literal reads as a record only where a factory var exists, so the
   ;; row uses a tag that does not resolve; it still renders `#…{…}`.
   ["(#no.Such{:a 1} x)"            false  false  true   "F3+F12"]])

(deftest sugar-call-head-soundness
  ;; LIVE INVARIANT as of RC4 — was CHARACTERIZATION for F3, F20.
  ;;
  ;; RC4's rule is "preserve a notation only when re-reading the emitted
  ;; text yields the same form", and it has two outcomes:
  ;;
  ;;   re-spelled  `@f`, `'f` and `#'f` have an exact call spelling —
  ;;               `clojure.core/deref(f)`, `quote(f)`, `var(f)` — so those
  ;;               rows flip to `true`, and so does m2clj's `((quote f) x)`,
  ;;               which is F20.
  ;;
  ;;               `~f` and `~@f` flip too, but for a different reason worth
  ;;               keeping straight: they are re-spelled to
  ;;               `clojure.core/unquote(f)` and
  ;;               `clojure.core/unquote-splicing(f)`, which is the list
  ;;               form CLOJURE'S OWN READER produces for them. meme's
  ;;               reader lowers `~f` to a record instead, so the re-read
  ;;               form differs in SPELLING from the oracle's; `sound?`
  ;;               normalises the two spellings, and
  ;;               `unquote-head-respelling-expands-identically` proves
  ;;               they expand to the same code.
  ;;
  ;;   refused     syntax-quote, a tagged literal and `^meta` have no call
  ;;               spelling at all. RC4 throws
  ;;               `:m1clj/unrepresentable-head` instead of emitting text
  ;;               that lies. A render that throws is also not sound, so
  ;;               those cells STAY `false` — for the opposite reason.
  ;;
  ;; `sound?` is deliberately two-valued. It answers "can this text be
  ;; trusted", which is the question the tier exists to ask, and a refusal
  ;; and a corruption are both "no". The next deftest is what tells them
  ;; apart.
  (testing "re-reading a rendered prefix-notation call head"
    (doseq [[src sound-m1 sound-m2 sound-clj finding] sugar-head-table
            [guest expected] (map vector guests [sound-m1 sound-m2 sound-clj])]
      (is (= expected (sound? guest src))
          (str (name (:id guest)) " " (pr-str src) " (" finding ") — rendered "
               (pr-str (render guest src)))))))

(deftest the-two-m-expression-guests-now-share-one-unsound-set
  ;; F20 CLOSED. Before RC4 the two M-expression guests did NOT share an
  ;; unsound set, and nothing recorded that: m2clj re-spelled an explicit
  ;; `(quote f)` head as `'f`, so a form that was sound in m1clj was corrupt
  ;; in m2clj. Both now emit the explicit call spelling in head position.
  (testing "an explicit (quote f) head"
    (is (= "quote(f)(x)" (render (guest-by :m1clj) "((quote f) x)")))
    (is (= "quote(f)(x)" (render (guest-by :m2clj) "((quote f) x)"))
        "F20: m2clj no longer re-sugars a quote in head position")
    (is (= [(list (list 'quote 'f) 'x)] (m1/m1clj->forms "quote(f)(x)")))
    (is (= [(list (list 'quote 'f) 'x)] (m2/m2clj->forms "quote(f)(x)"))))
  (testing "m2clj keeps its bare-paren spelling where that IS sound"
    ;; A quoted non-empty list renders as m2clj's bare paren, which is
    ;; self-delimiting — so it stays, and RC4 must not over-rewrite it.
    (is (= "(a b)(x)" (render (guest-by :m2clj) "((quote (a b)) x)")))
    (is (= [(list (list 'quote (list 'a 'b)) 'x)]
           (m2/m2clj->forms "(a b)(x)"))))
  (testing "the unsound counts"
    ;; A guard on the table's shape, not on guest behavior — the row-by-row
    ;; assertions above are what exercise the guests. It exists so that
    ;; deleting a row to make a batch look finished shows up as a failure.
    (let [unsound (fn [idx] (count (remove #(nth % idx) sugar-head-table)))]
      (is (= 4 (unsound 1)) "m1clj — syntax-quote, #tag, ^meta, record head")
      (is (= 4 (unsound 2)) "m2clj — the same four, F20 closed")
      (is (= 0 (unsound 3)) "clj-lang"))))

(deftest unrepresentable-head-is-a-refusal-not-a-lie
  ;; The distinction `sound?` cannot draw. Both a refusal and a corruption
  ;; are "not sound", so without this the three remaining `false` rows are
  ;; indistinguishable from the eight the batch started with.
  (doseq [[guest-id src notation]
          [[:m1clj syntax-quote-head-src            "`"]
           [:m2clj syntax-quote-head-src            "`"]
           [:m1clj "(#inst \"2020-01-01\" x)"       "#inst"]
           [:m2clj "(#inst \"2020-01-01\" x)"       "#inst"]
           [:m1clj "(^{:tag String} f x)"           "^meta"]
           [:m2clj "(^{:tag String} f x)"           "^meta"]
           [:m1clj "(#no.Such{:a 1} x)"             "#no.Such"]
           [:m2clj "(#no.Such{:a 1} x)"             "#no.Such"]]]
    (let [e (try ((:render (guest-by guest-id)) src)
                 nil
                 (catch #?(:clj Throwable :cljs :default) ex ex))]
      (is (some? e)
          (str (name guest-id) " " (pr-str src) " must refuse, not emit"))
      (when e
        (is (= :m1clj/unrepresentable-head (:type (ex-data e))))
        (is (= notation (:notation (ex-data e))))
        (is (contains? (ex-data e) :line)
            "the refusal carries a source position")))))

(deftest every-unrepresentable-head-in-one-input-is-reported-at-once
  ;; Q3's decision: collect every site during the walk the printer already
  ;; does, then throw once. Reporting only the first would make a file with
  ;; twelve of them take twelve runs to clean up.
  (let [src "(^String f x)\n\n(^long g y)\n"
        e   (try (m1/clj->m1clj src) nil
                 (catch #?(:clj Throwable :cljs :default) ex ex))]
    (is (some? e))
    (when e
      (let [{:keys [sites secondary line]} (ex-data e)]
        (is (= 2 (count sites)))
        (is (= [1 3] (mapv :line sites)))
        (is (= 1 line) "the first site is the primary location")
        (is (= [{:line 3 :col 2 :label "^meta"}] secondary)
            "the rest ride as :secondary, which format-error renders")))))

(deftest the-unquote-normalisation-does-not-hide-metadata-loss
  ;; `canonical-unquotes` is the one place `sound?` is allowed to see past a
  ;; difference, so it needs its own guard: a normalisation that quietly
  ;; dropped metadata would blind the whole soundness table to the corruption
  ;; class `same-form?` was written to catch.
  (let [with-m    (forms/->CljUnquote (with-meta 'f {:tag 'String}))
        without-m (forms/->CljUnquote 'f)]
    (testing "user metadata survives the rewrite on both sides"
      (is (= '(clojure.core/unquote f) (canonical-unquotes with-m)))
      (is (= {:tag 'String} (meta (second (canonical-unquotes with-m))))))
    (testing "so a form that lost it still compares unequal"
      (is (not (same-form? (canonical-unquotes with-m)
                           (canonical-unquotes without-m))))))
  (testing "reader position keys are dropped, since the two texts differ"
    ;; The record carries :line/:col from the reader; the re-read list
    ;; spelling carries none. Keeping them would fail every row for a
    ;; difference that is not about the form.
    (let [positioned (with-meta (forms/->CljUnquote 'f) {:line 1 :col 2})]
      (is (nil? (meta (canonical-unquotes positioned)))))))

(deftest unquote-head-respelling-expands-identically
  ;; The load-bearing claim behind flipping the `(~f x)` and `(~@f x)` rows.
  ;; `sound?` normalises meme's CljUnquote record against Clojure's list
  ;; spelling; that normalisation is only legitimate if the two spellings
  ;; produce the same CODE. They do, because the expander tests for both
  ;; (`meme.tools.clj.forms/sq-unquote?`), exactly as Clojure's
  ;; SyntaxQuoteReader tests `isUnquote` on the list it reads `~f` into.
  (let [via-clj #(expander/expand-forms (clj-parser/clj->forms %))
        via-m1  #(expander/expand-forms (m1/m1clj->forms (m1/clj->m1clj %)))]
    (testing "an unquote in head position"
      (is (= "`clojure.core/unquote(f)(x)" (m1/clj->m1clj "`(~f x)"))
          "the head is re-spelled; a `~` there would bind to the whole call")
      (is (= (via-clj "`(~f x)") (via-m1 "`(~f x)"))))
    (testing "an unquote-splicing in head position"
      (is (= "`clojure.core/unquote-splicing(f)(x)" (m1/clj->m1clj "`(~@f x)")))
      (is (= (via-clj "`(~@f x)") (via-m1 "`(~@f x)"))))
    (testing "argument position keeps its prefix — it is already delimited"
      (is (= "`f(~a ~@b)" (m1/clj->m1clj "`(f ~a ~@b)")))
      (is (= (via-clj "`(f ~a ~@b)") (via-m1 "`(f ~a ~@b)"))))
    (testing "the round trip a macro body actually takes"
      ;; `(~f ~@args) — the largest class that would have been refused had
      ;; the plan's clause (c) been taken: 29 sites across 12 vendored files.
      (let [src "(defmacro m [f & args] `(~f ~@args))"]
        (is (= "defmacro(m [f & args] `clojure.core/unquote(f)(~@args))"
               (m1/clj->m1clj src)))
        (is (= (via-clj src) (via-m1 src)))))))

(deftest metadata-on-a-call-head-is-refused-not-relocated
  ;; F3's most dangerous shape, and the reason `same-form?` exists.
  ;; `^{:tag String}` belongs to the head symbol `f`. Before RC4 a round
  ;; trip moved it onto the enclosing list, and BOTH of the comparisons a
  ;; test would normally reach for said the trip was clean — `=` ignores
  ;; metadata and `pr-str` hides it. The review's original refutation of
  ;; this claim failed exactly here.
  (let [src "(^{:tag String} f x)"
        orc (first (clj-parser/clj->forms src))]
    (testing "where the tag belongs"
      (is (= {:tag 'String} (meta (first orc))) "oracle: on the head symbol")
      (is (nil? (meta orc))                     "oracle: not on the list"))
    (testing "the conversion now refuses instead of relocating it"
      (let [e (try (m1/clj->m1clj src) nil
                   (catch #?(:clj Throwable :cljs :default) ex ex))]
        (is (some? e))
        (is (= :m1clj/unrepresentable-head (:type (ex-data e))))))
    (testing "the shape that made it invisible, pinned on the AST"
      ;; Kept as a live demonstration that `=` and `pr-str` cannot see this,
      ;; so nobody re-derives the wrong refutation. Built by hand rather than
      ;; by round-tripping, since the round trip no longer produces it.
      (let [relocated (with-meta (list 'f 'x) {:tag 'String})]
        (is (= orc relocated))
        (is (= (pr-str orc) (pr-str relocated)))
        (is (not (same-form? orc relocated))
            "only same-form? sees the difference")))))

(deftest hinted-arity-vectors-are-the-common-shape-that-now-refuses
  ;; The admitted coverage loss, stated as a test rather than only in prose.
  ;; `(defn f (^String [x] x) ...)` is ordinary hinted multi-arity Clojure:
  ;; the arity list's head is a hinted VECTOR, so it hits the same refusal.
  ;; This did not round-trip before either — the tag relocated from `[x]` to
  ;; the enclosing arity list, silently. RC4 makes that loud.
  (let [src "(defn f (^String [x] x) ([x y] x))"
        e   (try (m1/clj->m1clj src) nil
                 (catch #?(:clj Throwable :cljs :default) ex ex))]
    (is (some? e))
    (is (= :m1clj/unrepresentable-head (:type (ex-data e)))))
  (testing "the unhinted control still converts"
    (is (= "defn(f [x](x) [x y](x))" (m1/clj->m1clj "(defn f ([x] x) ([x y] x))")))))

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

(deftest a-discard-after-a-prefix-macro-is-stepped-over
  ;; F5 CLOSED. Previously the worst row in this file: unlike every discard
  ;; row in section 1, this one corrupted the FORM, not just the text. The
  ;; prefix parselet fetched the next node without skipping discards, so
  ;; `@#_a b` deref'd `nil` and left `b` stranded as a second top-level form.
  ;; `#_` is not a value, so a prefix binds past it — fixed in the Pratt
  ;; engine (`parse-operand` + the grammars' `:transparent-nodes`), for every
  ;; guest at once.
  (testing "the form is what Clojure reads"
    (is (= [(list 'clojure.core/deref 'b)] (m1/m1clj->forms "@#_a b")))
    (is (= [(list 'clojure.core/deref 'b)] (m2/m2clj->forms "@#_a b")))
    (is (= [(list 'clojure.core/deref 'b)] (clj-parser/clj->forms "@#_a b")))
    (is (= [(list 'quote 'b)] (m1/m1clj->forms "'#_a b")))
    (is (= [(list 'quote 'b)] (m2/m2clj->forms "'#_a b")))
    (is (= [(list 'quote 'b)] (clj-parser/clj->forms "'#_a b")))
    (is (= [(list 'var 'b)] (m1/m1clj->forms "#'#_a b")))
    (is (= [(list 'var 'b)] (m2/m2clj->forms "#'#_a b")))
    (is (= [(list 'var 'b)] (clj-parser/clj->forms "#'#_a b"))))
  (testing "metadata applies to the form past the discard"
    (doseq [[id read-fn] [[:m1clj m1/m1clj->forms]
                          [:m2clj m2/m2clj->forms]
                          [:clj   clj-parser/clj->forms]]]
      (let [r (first (read-fn "^:m #_a b"))]
        (is (= 'b r) (name id))
        (is (= {:m true} (meta r)) (name id)))))
  (testing "stacked discards are all stepped over"
    (is (= [(list 'quote 'b)] (m1/m1clj->forms "'#_a #_c b"))))
  (testing "the printer half — the discard TEXT still survives"
    ;; RC5-discard has two halves. The parser half stops the prefix parselet
    ;; consuming the discard as its operand; the printer half has to keep
    ;; emitting the discard once it is no longer the operand. A parser-only
    ;; fix turns the form rows above green while silently deleting this text,
    ;; and nothing else in the suite would notice. It is now ONE form rather
    ;; than two, and the text is byte-identical to the input.
    (doseq [src ["@#_a b" "'#_a b" "#'#_a b" "^:m #_a b" "'#_a #_c b"]]
      (is (= src (m1/format-m1clj src nil)) (str "m1clj " (pr-str src)))
      (is (= src (m2/format-m2clj src nil)) (str "m2clj " (pr-str src)))
      (is (= src (cl/format-clj src nil))   (str "clj-lang " (pr-str src)))))
  (testing "a discard inside a MAP still pairs correctly"
    ;; Why the skipped discards ride as trivia rather than as a spliced
    ;; child: a child would land in the enclosing collection, and in a map
    ;; that shifts every key/value pairing.
    (is (= [{(list 'quote 'b) 1}] (m1/m1clj->forms "{'#_a b 1}")))
    (is (= "{'#_a b 1}" (m1/format-m1clj "{'#_a b 1}" nil))))
  (testing "a bare discard is unaffected"
    (is (= ['b] (m1/m1clj->forms "#_a b")))
    (is (= ['c] (m1/m1clj->forms "#_#_a b c")))))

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
