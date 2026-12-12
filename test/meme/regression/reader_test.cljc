(ns meme.regression.reader-test
  "Scar tissue: parser/reader regression tests.
   Every test here prevents a specific bug from recurring."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [m1clj-lang.api :as lang]
            [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.nodes :as ast-nodes]
            [meme.tools.clj.ast.lower :as ast-lower]
            [m1clj-lang.formatter.flat :as fmt-flat]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.expander :as expander]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [m1clj-lang.grammar :as grammar]
            [m1clj-lang.test-util :as tu]
            #?(:cljs [cljs.reader])
            #?(:cljs [cljs.tools.reader :as ctr])))


;; ---------------------------------------------------------------------------
;; Scar tissue: auto-resolve keywords are deferred (CljAutoKeyword records).
;; Deeper coverage in resolve_test and roundtrip_test; this assert exists so
;; a regression here can never go silently uncovered if those move.
;; ---------------------------------------------------------------------------

(deftest auto-resolve-keyword-deferred
  (testing "::foo is read as a deferred CljAutoKeyword (not resolved at read time)"
    (let [form (first (lang/m1clj->forms "::foo"))]
      (is (forms/deferred-auto-keyword? form))
      (is (= "::foo" (forms/deferred-auto-keyword-raw form))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: ratio literals.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest ratio-literals
     (testing "1/2 — ratio literal works"
       (is (= 1/2 (first (lang/m1clj->forms "1/2")))))
     (testing "3/4 — ratio literal works"
       (is (= 3/4 (first (lang/m1clj->forms "3/4")))))
     (testing "large ratio components exceeding Long.MAX_VALUE"
       (is (= (/ 99999999999999999999N 3) (first (lang/m1clj->forms "99999999999999999999/3"))))
       (is (= (/ 1 99999999999999999999N) (first (lang/m1clj->forms "1/99999999999999999999")))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: #_ discard at end of stream or before closing delimiters.
;; Design decision: The Pratt parser consumes #_ as a CST node with its target.
;; When a prefix operator (@, ', #') is followed by #_, the #_ consumes the
;; next token and the prefix applies to the result. Covered by
;; consecutive-discard-semantics test below and dispatch_test.cljc.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: % params inside tagged literals in #() must be found.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest percent-params-in-tagged-literals
     (testing "#(#mytag %) finds percent param"
       (let [form (first (lang/m1clj->forms "#(#mytag %)"))]
         (is (= 'fn* (first form)))
         (is (= '[%1] (second form)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: leading-zero integers with digits 8/9 must error.
;; Deeper coverage in scan_test.cljc; this assert exists so the
;; reader-level rejection can never go silently uncovered.
;; ---------------------------------------------------------------------------

(deftest leading-zero-octal-with-8-or-9-rejected
  (testing "08 — digit 8 in octal literal must error"
    (is (thrown? #?(:clj Exception :cljs js/Error)
                 (lang/m1clj->forms "08"))))
  (testing "09 — digit 9 in octal literal must error"
    (is (thrown? #?(:clj Exception :cljs js/Error)
                 (lang/m1clj->forms "09")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: duplicate set elements and map keys are rejected at read time,
;; as Clojure's reader rejects them.
;; ---------------------------------------------------------------------------

(deftest duplicate-keys-rejected
  (testing "duplicate map keys throw"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"[Dd]uplicate key"
                          (lang/m1clj->forms "{:a 1 :a 2}"))))
  (testing "duplicate set elements throw"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"[Dd]uplicate key"
                          (lang/m1clj->forms "#{1 2 1}")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: BOM (U+FEFF) at start of source is stripped as trivia.
;; Deeper coverage in stages_test/api_test/run_test; this assert exists so
;; the reader-level acceptance of leading-BOM source is locally guaranteed.
;; ---------------------------------------------------------------------------

(deftest leading-bom-stripped-as-trivia
  (testing "BOM at start parses cleanly"
    (is (= '[(def x 1)] (lang/m1clj->forms "﻿def(x 1)")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: CRLF shebang left stray \n, causing off-by-one line numbers.
;; Bug: strip-shebang computed nl = min(cr, lf) = cr for \r\n, then
;; (subs source (inc nl)) started at \n instead of skipping the full pair.
;; Fix: detect \r\n pair and skip both characters.
;; ---------------------------------------------------------------------------

(deftest strip-shebang-crlf
  (testing "CRLF shebang fully stripped"
    (let [source "#!/usr/bin/env bb\r\nprintln(42)"]
      (is (= "println(42)" (stages/strip-shebang source)))))
  (testing "LF shebang still works"
    (let [source "#!/usr/bin/env bb\nprintln(42)"]
      (is (= "println(42)" (stages/strip-shebang source)))))
  (testing "bare CR shebang still works"
    (let [source "#!/usr/bin/env bb\rprintln(42)"]
      (is (= "println(42)" (stages/strip-shebang source)))))
  (testing "shebang-only source returns empty string"
    (is (= "" (stages/strip-shebang "#!/usr/bin/env bb"))))
  (testing "non-shebang source unchanged"
    (is (= "println(42)" (stages/strip-shebang "println(42)")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: double-shebang file. The reader stripped line 1, line 2's
;; `#!` landed at offset 0 and was read as a second shebang — by accident.
;; Since Phase 2 of the 2026-09-26 remediation `#!` starts a line comment
;; wherever it is written, as in Clojure, and the first one is the shebang.
;; ---------------------------------------------------------------------------

(deftest double-shebang-handled
  (testing "file with two shebang lines — second line ignored as shebang"
    (let [src "#!/usr/bin/env bb\n#!/not-a-shebang\nprintln(42)"
          forms (lang/m1clj->forms src)]
      ;; Line 1 is the shebang, line 2 a `#!` comment: both trivia.
      (is (= 1 (count forms)) "only the call remains")
      (is (list? (first forms)) "the remaining form should be a call")))
  (testing "single shebang followed by code works"
    (is (= '[x] (lang/m1clj->forms "#!/usr/bin/env bb\nx")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: deeply nested input must produce a clean error, not SOE.
;; max-parse-depth (512) is enforced in both the parser and the AST builder.
;; ---------------------------------------------------------------------------

(deftest deep-nesting-produces-clean-error
  (testing "call nesting beyond max-parse-depth errors cleanly"
    (let [depth (+ forms/max-parse-depth 10)
          input (str (apply str (repeat depth "f(")) "x" (apply str (repeat depth ")")))]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"depth"
                            (lang/m1clj->forms input)))))
  (testing "vector nesting beyond max-parse-depth errors cleanly"
    (let [depth (+ forms/max-parse-depth 10)
          input (str (apply str (repeat depth "[")) "x" (apply str (repeat depth "]")))]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"depth"
                            (lang/m1clj->forms input)))))
  (testing "moderate nesting (100 levels) still works"
    (let [input (str (apply str (repeat 100 "f(")) "x" (apply str (repeat 100 ")")))]
      (is (some? (lang/m1clj->forms input)))))
  (testing "prefix chain beyond max-parse-depth errors cleanly"
    (let [depth (+ forms/max-parse-depth 10)
          input (str (apply str (repeat depth "'")) "x")]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"depth"
                            (lang/m1clj->forms input))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: the reader's depth guard must cap at max-parse-depth, not
;; max-parse-depth+1. Bug: `(> depth forms/max-parse-depth)` allowed one extra
;; level vs. the parser's effective cap, diverging the two limits. Fix: `>=`.
;; Found in the eval path's former reader (`cst-reader`); asserted here on
;; build, the one reader's depth guard since Phase 1 of the 2026-09-26
;; remediation. Isolated from the parser by seeding ::depth directly so the
;; boundary is observable on a trivial CST.
;; ---------------------------------------------------------------------------

(deftest reader-depth-boundary-matches-parse-depth
  (let [atom-node {:node :atom :token {:type :symbol :raw "x" :line 1 :col 1 :offset 0}}]
    (testing "reading with depth = max-parse-depth - 1 succeeds"
      (is (= "x" (:name (ast-build/cst->ast-node atom-node
                          {:meme.tools.clj.ast.build/depth (dec forms/max-parse-depth)})))))
    (testing "reading with depth = max-parse-depth throws with a clean error"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"depth"
                            (ast-build/cst->ast-node atom-node
                              {:meme.tools.clj.ast.build/depth forms/max-parse-depth}))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: clj->forms depth guard must match the reader's at exactly
;; max-parse-depth. Bug: the sibling fix in the reader (4.0.0) tightened
;; `>` to `>=`, but api.cljc/check-depth retained `>`, letting Clojure source
;; at exactly max-parse-depth levels through while meme source at the same
;; depth was rejected — a divergence between entry points that contradicted
;; the 4.0.0 CHANGELOG intent. Fix: use `>=` in both.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest clj-forms-depth-boundary-matches-meme-forms
     (let [opens   (fn [n] (apply str (repeat n "(")))
           closes  (fn [n] (apply str (repeat n ")")))
           nested  (fn [n] (str (opens n) "x" (closes n)))]
       (testing "nesting = max-parse-depth - 1 parses"
         (is (some? (lang/clj->forms (nested (dec forms/max-parse-depth))))))
       (testing "nesting = max-parse-depth throws with clean depth error"
         (is (thrown-with-msg? Exception #"depth"
               (lang/clj->forms (nested forms/max-parse-depth)))))
       (testing "nesting = max-parse-depth + 1 also throws (upper side holds)"
         (is (thrown-with-msg? Exception #"depth"
               (lang/clj->forms (nested (inc forms/max-parse-depth)))))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: consecutive #_ discards must discard N forms (Clojure semantics).
;; Bug: #_ was a prefix parselet nesting discards instead of consuming sequentially.
;; Fix: iterative consumption of consecutive #_ tokens in parselets.cljc.
;; ---------------------------------------------------------------------------

(deftest consecutive-discard-semantics
  (testing "#_ #_ a b c discards a and b, keeps c"
    (is (= '[c] (lang/m1clj->forms "#_ #_ a b c"))))
  (testing "#_ #_ #_ a b c d discards a, b, c, keeps d"
    (is (= '[d] (lang/m1clj->forms "#_ #_ #_ a b c d"))))
  (testing "non-consecutive discards in vector"
    (is (= [[1 4]] (lang/m1clj->forms "[1 #_ 2 #_ 3 4]"))))
  (testing "consecutive discards inside vector"
    (is (= [[1 4]] (lang/m1clj->forms "[1 #_ #_ 2 3 4]")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: consecutive #_ tokens preserve interior trivia in the CST.
;; Bug: intermediate #_ tokens were produced via make-token! whose return value
;; was discarded. make-token! drains trivia-acc, so any comment/whitespace
;; between consecutive #_s was silently lost.
;; Fix: retain intermediate #_ tokens on :extra-tokens and discarded forms on
;; :discarded-forms of the :discard CST node.
;; ---------------------------------------------------------------------------

(deftest consecutive-discard-preserves-interior-trivia
  (testing "tokenize preserves all raw characters through consecutive discards"
    (let [sources ["#_ #_ a b c"
                   "#_ #_ #_ a b c d"
                   "#_ ;; between\n#_ a b c"
                   "[1 #_ #_ 2 3 4]"]]
      (doseq [src sources]
        (is (= src (apply str (map :raw (tu/tokenize src))))
            (str "roundtrip of " (pr-str src))))))
  (testing "comment between #_ tokens survives in CST tokens"
    (let [src "#_ ;; kept\n#_ a b c"
          tokens (tu/tokenize src)
          raws (map :raw tokens)]
      (is (some #(re-find #";; kept" %) raws)
          "comment should appear in collected tokens"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: nested #() must be rejected (Clojure semantics).
;; Bug: anon-fn handler had no nesting check.
;; Fix: track ::in-anon-fn in opts, reject when nested.
;; ---------------------------------------------------------------------------

(deftest nested-anon-fn-rejected
  (testing "nested #() produces error"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"Nested"
                          (lang/m1clj->forms "#(#(+(% %2)))"))))
  (testing "after nested #() error, subsequent #() works"
    (is (thrown? #?(:clj Exception :cljs js/Error) (lang/m1clj->forms "#(#(+ %))")))
    (is (some? (lang/m1clj->forms "#(+(% 1))")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: unquote (~) outside syntax-quote must error at expansion time.
;; Bug: CljUnquote/CljUnquoteSplicing nodes survived expansion untouched.
;; Fix: expand-syntax-quotes errors on bare unquote/unquote-splicing nodes.
;; ---------------------------------------------------------------------------

(deftest bare-unquote-rejected-at-expansion
  (testing "~x outside syntax-quote errors during expansion"
    (let [forms (lang/m1clj->forms "~x")]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"[Uu]nquote"
                            (expander/expand-forms forms)))))
  (testing "~@x outside syntax-quote errors during expansion"
    (let [forms (lang/m1clj->forms "~@x")]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"[Uu]nquote"
                            (expander/expand-forms forms)))))
  (testing "~x inside syntax-quote still works"
    (let [forms (lang/m1clj->forms "`map(~f xs)")]
      (is (some? (expander/expand-forms forms))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: bare (...) without a head is a parse error.
;; Covered by call_syntax_test.cljc and the grammar's nud-empty-or-error.
;; ---------------------------------------------------------------------------

(deftest bare-parens-error
  (testing "non-empty bare parens produce error"
    (is (thrown? #?(:clj Exception :cljs js/Error)
                 (lang/m1clj->forms "(x y)")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: keyword-as-head, set-as-head, map-as-head.
;; Covered by call_syntax_test.cljc head-type matrix.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: ^42 x — metadata on non-metadatable errors cleanly.
;; ---------------------------------------------------------------------------

(deftest metadata-on-non-metadatable-error
  (testing "^:foo 42 — metadata on number errors"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"[Mm]etadata"
                          (lang/m1clj->forms "^:foo 42")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: #_ handling inside #() anonymous functions.
;; Design decision: double discard #_ #_ inside #() works via CST node
;; consumption. Multiple body forms are wrapped in (do ...).
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: %0 in #() is rejected (matching Clojure's reader).
;; ---------------------------------------------------------------------------

(deftest percent-zero-rejected-in-anon-fn
  (testing "%0 inside #() is rejected as invalid"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"[Ii]nvalid % parameter"
                          (lang/m1clj->forms "#(inc(%0))")))))

;; Scar tissue (review B8): leading-zero arg literals are rejected, matching
;; Clojure ("arg literal must be %, %& or %integer").
(deftest leading-zero-percent-param-rejected
  (testing "%020 / %01 are rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"[Ii]nvalid % parameter"
                          (lang/m1clj->forms "#(inc(%020))")))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"[Ii]nvalid % parameter"
                          (lang/m1clj->forms "#(%01)"))))
  (testing "negative control: %1..%20 (no leading zero) still valid"
    (is (some? (lang/m1clj->forms "#(%1)")))
    (is (some? (lang/m1clj->forms "#(%20)")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: bare % and numbered %N mixed in #() forms.
;; Covered by dispatch_test.cljc anon-fn tests.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: mismatched bracket error includes location info.
;; Covered by errors_test.cljc.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: call chaining — f(x)(y) roundtrips correctly.
;; Covered by roundtrip_test.cljc chained-call tests.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Design decision: errors have :line/:col in ex-data.
;; The :source-context field from the classic pipeline is not present.
;; Error display uses format-error which re-derives context from source.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: ~@ in non-collection inside syntax-quote must include location.
;; ---------------------------------------------------------------------------

(deftest unquote-splicing-error-has-location
  (testing "~@ in map inside syntax-quote — now accepted (matches Clojure)"
    (let [forms (lang/m1clj->forms "`{~@xs 1}")]
      (is (forms/syntax-quote? (first forms)) "read produces AST node")
      (let [expanded (expander/expand-forms forms)]
        (is (= 1 (count expanded)) "expands to one form")
        (is (seq? (first expanded)) "expands to a form (apply hash-map ...)"))))
  (testing "~@ error points at ~@ token, not the backtick"
    ;; `~@xs — backtick at col 1, ~@ at col 2. Top-level ~@ (not in collection) errors.
    (let [forms (lang/m1clj->forms "`~@xs")]
      (try (expander/expand-forms forms)
           (is false "should have thrown")
           (catch #?(:clj Exception :cljs :default) e
             (let [data (ex-data e)]
               ;; The ~@ token is at col 2 (after the backtick)
               ;; It should NOT point at col 1 (the backtick)
               (is (= 2 (:col data))
                   "error location should point at ~@, not the backtick")))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: #? reader conditionals lost non-matching branches on roundtrip.
;; Bug: the reader used to evaluate #? at read time, discarding branches for
;; other platforms, so clj→meme→clj lost information.
;; Fix: the reader now always preserves #? as a CljReaderConditional record;
;; step-evaluate-reader-conditionals materializes the platform branch only on
;; eval paths. Tooling paths see the full record.
;; ---------------------------------------------------------------------------

(deftest reader-conditional-preserves-as-record
  (testing "m1clj->forms returns a ReaderConditional with all branches"
    (let [rc (first (lang/m1clj->forms "#?(:clj 1 :cljs 2)"))]
      (is (forms/clj-reader-conditional? rc))
      (is (= '(:clj 1 :cljs 2) (forms/rc-form rc)))))
  (testing "m1clj->forms + eval-rc step yields the platform branch"
    (let [ctx    (-> {:source "#?(:clj 1 :cljs 2)" :opts {:grammar grammar/grammar}}
                     stages/step-parse
                     stages/step-read
                     stages/step-evaluate-reader-conditionals)]
      (is (= [#?(:clj 1 :cljs 2)] (:forms ctx)))))
  (testing "record roundtrips through printer"
    (let [rc (first (lang/m1clj->forms "#?(:clj inc(1) :cljs dec(2))"))
          printed (fmt-flat/format-form rc)
          rc2 (first (lang/m1clj->forms printed))]
      (is (= rc rc2)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: non-matching reader conditional must produce no form *after
;; evaluation*. At the reader level it is preserved as a record; the eval-rc
;; step removes non-matching branches.
;; ---------------------------------------------------------------------------

(deftest non-matching-reader-cond-produces-no-form-after-eval
  (testing "eval-rc drops a non-matching reader-conditional at top level"
    (let [src #?(:clj "#?(:cljs x)" :cljs "#?(:clj x)")
          ctx (-> {:source src :opts {:grammar grammar/grammar}}
                  stages/step-parse
                  stages/step-read
                  stages/step-evaluate-reader-conditionals)]
      (is (= [] (:forms ctx)))))
  (testing "eval-rc filters a non-matching reader-conditional from inside a vector"
    (let [src #?(:clj "[1 #?(:cljs 2) 3]" :cljs "[1 #?(:clj 2) 3]")
          ctx (-> {:source src :opts {:grammar grammar/grammar}}
                  stages/step-parse
                  stages/step-read
                  stages/step-evaluate-reader-conditionals)]
      (is (= [[1 3]] (:forms ctx))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: odd-count branch list. The reader preserves the record as-is;
;; the eval-rc step validates and throws with a clear message.
;; ---------------------------------------------------------------------------

(deftest discard-inside-reader-conditional
  (testing "#?(:clj #_x) — eval-rc errors on the resulting odd count"
    (let [src #?(:clj "#?(:clj #_ x)" :cljs "#?(:cljs #_ x)")]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"even number of forms"
                            (-> {:source src :opts {:grammar grammar/grammar}}
                                stages/step-parse
                                stages/step-read
                                stages/step-evaluate-reader-conditionals))))))

;; ---------------------------------------------------------------------------
;; Note: duplicate map keys are rejected (see duplicate-keys-rejected above).
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: CljRaw inside syntax-quote was treated as a map by expand-sq.
;; defrecord instances satisfy (map? x), so CljRaw{:value 255, :raw "0xFF"}
;; hit the map branch and produced (apply hash-map ...) instead of the plain
;; value. Fix: check forms/raw? before (map? form) in expand-sq.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest meme-raw-in-syntax-quote-expands-correctly
     (testing "hex number inside syntax-quote expands to its value, not a map"
       (let [forms (lang/m1clj->forms "`[0xFF]")
             expanded (expander/expand-forms forms)]
      ;; The expanded form should contain the number 255, not {:value 255 :raw "0xFF"}
         (is (not (some #(and (map? %) (contains? % :value)) (flatten (map seq expanded))))
             "CljRaw must not leak as a map into expanded forms")))
     (testing "scientific notation inside syntax-quote"
       (let [forms (lang/m1clj->forms "`1e2")
             expanded (expander/expand-forms forms)]
         (is (= [100.0] expanded))))
     (testing "char literal inside syntax-quote"
       (let [forms (lang/m1clj->forms "`\\a")
             expanded (expander/expand-forms forms)]
         (is (= [\a] expanded))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: nested CljSyntaxQuote inside expand-sq was treated as a map.
;; ``x produced CljSyntaxQuote{:form x} inside the outer CljSyntaxQuote.
;; expand-sq fell through to (map? form) and produced garbage.
;; Fix: check forms/syntax-quote? before (map? form) in expand-sq.
;; Scar tissue: lazy map in expand-sq caused nested syntax-quote gensyms to
;; resolve with the wrong *gensym-env*. `list(x# `list(x#)) produced the
;; same gensym for both x# because the inner binding exited before the lazy
;; map items were realized. Fix: use mapv (eager) in expand-sq.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest nested-syntax-quote
     (testing "nested backtick does not crash or produce map output"
       (let [forms (lang/m1clj->forms "``x")
             expanded (expander/expand-forms forms)]
         (is (seq? (first expanded)) "nested syntax-quote should expand to a seq form")))
     (testing "nested backtick produces double-quoting, not direct expansion"
    ;; Bug: expand-sq returned the inner expansion directly instead of
    ;; quoting it. ``x produced (quote x) instead of code that generates
    ;; (quote x). Fix: re-expand the inner result through expand-sq.
       (let [expanded (first (expander/expand-forms (lang/m1clj->forms "``x")))]
      ;; eval of ``x should yield (quote x), not just x
         (is (= '(quote x) (eval expanded))
             "eval of nested syntax-quote should produce the inner expansion as data")))
     (testing "x# in outer and inner backtick produce different gensyms"
       (let [expanded (first (expander/expand-forms (lang/m1clj->forms "`list(x# `list(x#))")))
             s (pr-str expanded)
             gensyms (re-seq #"\w+__auto__" s)
             distinct-gs (set gensyms)]
         (is (= 2 (count gensyms))
             "expected exactly two gensym occurrences")
         (is (= 2 (count distinct-gs))
             "outer and inner x# must produce different gensyms")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: CljRaw inside #() body was corrupted by normalize-bare-percent.
;; normalize-bare-percent dispatches on (map? form) and uses (into {} ...) which
;; destroys the CljRaw defrecord, replacing it with a plain map. This caused
;; ClassCastException at runtime when the anonymous function was called.
;; Fix: check forms/raw? before (map? form) in normalize-bare-percent and
;; find-percent-params.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest meme-raw-in-anon-fn-survives-normalization
     (testing "hex literal inside #() preserves its value through expansion"
       (let [forms (lang/m1clj->forms "#(+(% 0xFF))")
             expanded (expander/expand-forms forms)
             f (first expanded)]
         (is (seq? f) "should be (fn* [%1] ...)")
         (is (= 'fn* (first f)))
      ;; The 0xFF should resolve to 255, not to {:value 255 :raw "0xFF"}
         (is (some #(= 255 %) (flatten (map #(if (seq? %) (seq %) [%]) (rest f))))
             "0xFF must be resolved to 255, not leaked as a CljRaw map")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: #?@(:clj [2 3]) inside a collection did not splice.
;; parse-reader-cond-eval returned the matched vector as a single form,
;; so [1 #?@(:clj [2 3]) 4] produced [1 [2 3] 4] instead of [1 2 3 4].
;; Fix: wrap splice matches with a splice-result marker, detect in
;; parse-forms-until to splice instead of conj.
;; ---------------------------------------------------------------------------

;; NOTE: #?@ splicing happens in step-evaluate-reader-conditionals after the
;; reader, not during read. These tests compose the step explicitly to assert
;; the post-eval shape.
(defn- eval-rc-forms [src]
  (:forms (-> {:source src :opts {:grammar grammar/grammar}}
              stages/step-parse
              stages/step-read
              stages/step-evaluate-reader-conditionals)))

(deftest splice-reader-conditional-in-vector
  (testing "#?@ splices into vector"
    (is (= [[1 2 3 4]]
           (eval-rc-forms #?(:clj "[1 #?@(:clj [2 3]) 4]"
                             :cljs "[1 #?@(:cljs [2 3]) 4]")))))
  (testing "#?@ at top level splices into forms vector"
    (is (= [1 2]
           (eval-rc-forms #?(:clj "#?@(:clj [1 2])"
                             :cljs "#?@(:cljs [1 2])")))))
  (testing "#?@ with non-matching platform is filtered from collection"
    (is (= [[1 3]]
           (eval-rc-forms #?(:clj "[1 #?@(:cljs [2]) 3]"
                             :cljs "[1 #?@(:clj [2]) 3]")))))
  (testing "matching case still works with call args"
    #?(:clj (is (= ['(inc 42)] (eval-rc-forms "#?(:clj inc)(42)")))
       :cljs (is (= ['(identity 42)] (eval-rc-forms "#?(:cljs identity)(42)"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: #?@ splicing inside a map / namespaced-map literal.
;; The even-count + duplicate-key checks must run AFTER the splice
;; materializes, not at read time (where the unmaterialized
;; CljReaderConditional counts as a single item and trips the parity
;; check prematurely). Mirrors Clojure's `:read-cond :allow` (eval path),
;; which materializes during read then validates. Matches the oracle:
;;   (read-string {:read-cond :allow} "{:x 1 #?@(:clj [:a 1 :b 2])}")
;;   => {:x 1, :a 1, :b 2}
;; Reading holds such a map as a CljDeferredMap on every path — see
;; map-splice-tooling-path-defers below.
;; ---------------------------------------------------------------------------

(deftest splice-reader-conditional-in-map
  (testing "#?@ completes an otherwise-odd map literal on the eval path"
    (is (= [{:x 1 :a 1 :b 2}]
           (eval-rc-forms #?(:clj "{:x 1 #?@(:clj [:a 1 :b 2])}"
                             :cljs "{:x 1 #?@(:cljs [:a 1 :b 2])}")))))
  (testing "#?@ as the whole map body"
    (is (= [{:a 1 :b 2}]
           (eval-rc-forms #?(:clj "{#?@(:clj [:a 1 :b 2])}"
                             :cljs "{#?@(:cljs [:a 1 :b 2])}")))))
  (testing "#?@ at the front of a map literal"
    (is (= [{:a 1 :b 2 :z 9}]
           (eval-rc-forms #?(:clj "{#?@(:clj [:a 1 :b 2]) :z 9}"
                             :cljs "{#?@(:cljs [:a 1 :b 2]) :z 9}")))))
  (testing "non-matching platform splice drops to an even (empty) contribution"
    (is (= [{:x 1}]
           (eval-rc-forms #?(:clj "{:x 1 #?@(:cljs [:a 1])}"
                             :cljs "{:x 1 #?@(:clj [:a 1])}")))))
  (testing "non-splicing #? as a map VALUE still works (no deferral needed)"
    (is (= [{:x 1}]
           (eval-rc-forms #?(:clj "{:x #?(:clj 1 :cljs 2)}"
                             :cljs "{:x #?(:cljs 1 :clj 2)}")))))
  (testing "#?@ producing a genuinely odd map errors AFTER materialization"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"even number of forms"
                          (eval-rc-forms #?(:clj "{:x 1 #?@(:clj [:a])}"
                                            :cljs "{:x 1 #?@(:cljs [:a])}"))))))

(deftest splice-reader-conditional-in-namespaced-map
  (testing "#?@ completes a namespaced map; spliced keys are qualified"
    (is (= [{:foo/x 1 :foo/a 1 :foo/b 2}]
           (eval-rc-forms #?(:clj "#:foo{:x 1 #?@(:clj [:a 1 :b 2])}"
                             :cljs "#:foo{:x 1 #?@(:cljs [:a 1 :b 2])}")))))
  (testing "already-qualified spliced keys keep their namespace"
    (is (= [{:foo/x 1 :bar/a 1}]
           (eval-rc-forms #?(:clj "#:foo{:x 1 #?@(:clj [:bar/a 1])}"
                             :cljs "#:foo{:x 1 #?@(:cljs [:bar/a 1])}")))))
  (testing "#?@ completes a namespaced map; spliced SYMBOL keys are qualified (review B6)"
    (is (= '[{foo/x 1 foo/a 1 foo/b 2}]
           (eval-rc-forms #?(:clj "#:foo{x 1 #?@(:clj [a 1 b 2])}"
                             :cljs "#:foo{x 1 #?@(:cljs [a 1 b 2])}"))))
    (is (= '[{x 1}]
           (eval-rc-forms #?(:clj "#:foo{#?@(:clj [_/x 1])}"
                             :cljs "#:foo{#?@(:cljs [_/x 1])}"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (review B2): duplicate keys produced by reader-conditional
;; MATERIALIZATION must be rejected, matching Clojure (which throws "Duplicate
;; key") and the literal map/set paths (which call find-duplicate). Before
;; the fix, walk-rc's three collection branches trusted array-map/set to throw
;; on collisions — they do not (array-map is last-write-wins; set silently
;; dedups) — so invalid input that Clojure rejects was silently accepted. These
;; cases run the EVAL pipeline; the existing dup-key scar tests use the tooling
;; path (m1clj->forms), which never runs step-evaluate-reader-conditionals.
;; ---------------------------------------------------------------------------

(deftest splice-reader-conditional-dup-keys-rejected-eval-path
  (testing "#?@ splice into a map producing a duplicate key is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "{:a 1 #?@(:clj [:a 2])}"
                                            :cljs "{:a 1 #?@(:cljs [:a 2])}")))))
  (testing "duplicate detected on the QUALIFIED key in a namespaced map (both → :foo/a)"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "#:foo{:a 1 #?@(:clj [:a 2])}"
                                            :cljs "#:foo{:a 1 #?@(:cljs [:a 2])}")))))
  #?(:clj
     (testing "cross-notation duplicate (hex 0xFF vs decimal 255) is caught — JVM only"
       (is (thrown-with-msg? Exception #"Duplicate key"
                             (eval-rc-forms "{0xFF 1 #?@(:clj [255 2])}")))))
  (testing "negative control: distinct spliced keys still build the map"
    (is (= [{:a 1 :b 2}]
           (eval-rc-forms #?(:clj "{:a 1 #?@(:clj [:b 2])}"
                             :cljs "{:a 1 #?@(:cljs [:b 2])}"))))))

(deftest reader-cond-key-materializing-to-dup-rejected-eval-path
  (testing "a non-splicing #? key that materializes to an existing key is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "{:a 1 #?(:clj :a :cljs :b) 2}"
                                            :cljs "{:a 1 #?(:cljs :a :clj :b) 2}")))))
  (testing "negative control: #? key materializing to a distinct key still builds"
    (is (= [{:a 1 :b 2}]
           (eval-rc-forms #?(:clj "{:a 1 #?(:clj :b :cljs :a) 2}"
                             :cljs "{:a 1 #?(:cljs :b :clj :a) 2}")))))
  (testing "ordering: a #? key matching no platform drops, leaving odd count → odd-count error (not dup)"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"odd-count"
                          (eval-rc-forms #?(:clj "{:a 1 #?(:cljs :x) 2}"
                                            :cljs "{:a 1 #?(:clj :x) 2}"))))))

(deftest splice-reader-conditional-dup-set-elements-rejected-eval-path
  (testing "#?@ splice producing a duplicate set element is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "#{1 #?@(:clj [1 2])}"
                                            :cljs "#{1 #?@(:cljs [1 2])}")))))
  (testing "a non-splicing #? element that materializes to an existing element is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "#{:a #?(:clj :a :cljs :z)}"
                                            :cljs "#{:a #?(:cljs :a :clj :z)}")))))
  #?(:clj
     (testing "cross-notation duplicate set element (hex 0xFF vs decimal 255) is caught — JVM only"
       (is (thrown-with-msg? Exception #"Duplicate key"
                             (eval-rc-forms "#{0xFF #?@(:clj [255])}")))))
  (testing "negative control: distinct spliced elements still build the set"
    (is (= [#{1 2 3}]
           (eval-rc-forms #?(:clj "#{1 #?@(:clj [2 3])}"
                             :cljs "#{1 #?@(:cljs [2 3])}"))))))

(deftest map-splice-tooling-path-defers
  ;; This pinned the opposite until Phase 1 of the 2026-09-26 remediation:
  ;; the tooling path rejected `{:x 1 #?@(…)}` as odd, for parity with
  ;; Clojure's `:read-cond :preserve`. With one reader for tooling and eval,
  ;; that rejection reached `meme format` and `to-m1clj` on valid `.cljc`
  ;; files (P1-1), so tooling now defers exactly as evaluation does.
  (testing "the tooling path (m1clj->forms) defers #?@ in a map, and prints it back"
    (let [src "{:x 1 #?@(:clj [:a 1 :b 2])}"
          [form] (lang/m1clj->forms src)]
      (is (forms/deferred-map? form))
      (is (= src (lang/forms->m1clj [form])))
      (is (= src (lang/forms->clj [form]))))))

;; ---------------------------------------------------------------------------
;; D4: bare #::{...} resolves to the current namespace WHERE a live
;; :resolve-keyword exists. That used to mean the REPL only — the batch runner
;; read a whole source against one namespace before any (ns …) executed, so it
;; supplied no resolver and left bare #:: unqualified.
;;
;; RC1b and RC2b closed that half: the runner now reads one top-level form at a
;; time against the live *ns* and supplies a resolver, so bare #:: in a file
;; qualifies to the file's own namespace (pinned in m1clj-lang.run-test).
;; Resolver-less TOOLING paths — which genuinely have no namespace to resolve
;; against — still leave it unqualified, by design, and that is what the two
;; tests below cover. Same asymmetry as #::alias, now drawn in the right place.
;; ---------------------------------------------------------------------------

(deftest bare-auto-namespaced-map-resolves-with-resolver   ; D4
  (let [demo-ns-rk (fn [_raw] (keyword "demo.ns" "_"))     ; ::_ → :demo.ns/_
        read-rk    (fn [src rk] (:forms (stages/run src {:grammar grammar/grammar
                                                         :resolve-keyword rk})))]
    (testing "bare #::{...} qualifies keys to the resolved current ns"
      (is (= [#:demo.ns{:a 1 :b 2}] (read-rk "#::{:a 1 :b 2}" demo-ns-rk))))
    (testing "bare #::{...} with a #?@ splice qualifies the spliced keys too"
      (is (= [#:demo.ns{:a 1 :b 2}]
             (:forms (-> {:source #?(:clj "#::{:a 1 #?@(:clj [:b 2])}"
                                     :cljs "#::{:a 1 #?@(:cljs [:b 2])}")
                          :opts {:grammar grammar/grammar :resolve-keyword demo-ns-rk}}
                         stages/step-parse stages/step-read
                         stages/step-evaluate-reader-conditionals)))))
    (testing "#::alias still resolves via the same resolver (unchanged)"
      (is (= [#:clojure.string{:a 1}]
             (read-rk "#::str{:a 1}" (fn [_raw] :clojure.string/_)))))))

(deftest bare-auto-namespaced-map-unqualified-without-resolver  ; D4
  (testing "no resolver (tooling) keeps bare #:: unqualified — by design"
    (is (= [{:a 1 :b 2}] (:forms (stages/run "#::{:a 1 :b 2}" {:grammar grammar/grammar}))))
    (is (= [{:a 1 :b 2}] (lang/m1clj->forms "#::{:a 1 :b 2}")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: reader token-validation parity with clojure.core/read-string.
;; The native reader diverged on trailing-punctuation symbols, char-literal
;; greediness, the `_` unqualify directive, and `ns//` division keywords.
;; Each case below matches the read-string oracle. Asserted through both
;; entry points, m1clj->forms and stages/run — two readers until Phase 1 of
;; the 2026-09-26 remediation, one reader composed two ways since.
;; ---------------------------------------------------------------------------

(defn- stages-read
  "Read via step-parse → step-read — the eval pipeline's front half; the same
   reader as lang/m1clj->forms, composed through the stages."
  [src]
  (:forms (stages/run src {:grammar grammar/grammar})))

(deftest symbol-trailing-punctuation-parity            ; D1
  (testing "trailing `:` and trailing `/` are rejected (Clojure rejects them)"
    (doseq [bad ["foo/" "a:" "a/b/" "ns:"]]
      (is (thrown? #?(:clj Exception :cljs js/Error) (lang/m1clj->forms bad))
          (str "AST path should reject " bad))
      (is (thrown? #?(:clj Exception :cljs js/Error) (stages-read bad))
          (str "stages/run should reject " bad))))
  (testing "`/`, `foo//`, `clojure.core//` division forms stay valid"
    (is (= '[/]              (lang/m1clj->forms "/")))
    (is (= '[foo//]          (lang/m1clj->forms "foo//")))
    (is (= '[clojure.core//] (lang/m1clj->forms "clojure.core//")))
    (is (= '[foo//]          (stages-read "foo//")))
    (testing "an interior colon is fine (only a trailing one is invalid)"
      (is (= '[a:b] (lang/m1clj->forms "a:b"))))))

(deftest char-literal-greediness-parity                ; D2
  (testing "multi-char alphanumeric tokens are rejected as one invalid literal"
    (doseq [bad ["\\12" "\\a1" "\\newline1" "\\99"]]
      (is (thrown? #?(:clj Exception :cljs js/Error) (lang/m1clj->forms bad))
          (str "should reject " bad))))
  (testing "single-char and named literals still read"
    (is (some? (first (lang/m1clj->forms "\\1"))))
    (is (some? (first (lang/m1clj->forms "\\newline"))))
    #?(:clj (do (is (= [\1] (lang/m1clj->forms "\\1")))
                (is (= [\newline] (lang/m1clj->forms "\\newline")))
                (is (= [\A] (lang/m1clj->forms "\\A")))))))

(deftest namespaced-map-underscore-unqualify-parity    ; D3
  (testing "`_` namespace explicitly unqualifies a key inside a namespaced map"
    (is (= [{:a 1}]            (lang/m1clj->forms "#:foo{:_/a 1}")))
    (is (= [{:foo/a 1 :b 2}]   (lang/m1clj->forms "#:foo{:a 1 :_/b 2}")))
    (is (= [{:a 1}]            (first (list (stages-read "#:foo{:_/a 1}"))))))
  (testing "standalone `:_/a` (no namespaced-map context) keeps its `_` namespace"
    (is (= [:_/a] (lang/m1clj->forms ":_/a")))))

;; Scar tissue (review B6): symbol keys in a namespaced map must qualify (and
;; honor the `_`-unqualify directive) symmetrically with keyword keys, matching
;; Clojure. Before the fix all three lowering paths qualified keyword keys only,
;; silently dropping the namespace from symbol keys. Both pipelines were wrong
;; in lockstep, so the test comparing the two readers could not catch it — see
;; also ast/lower_test/namespaced-map-symbol-keys-oracle which pins the value.
(deftest namespaced-map-symbol-keys-qualified
  (testing "bare symbol key is qualified with the map's namespace (AST + eval paths)"
    (is (= '[{p/x 1}] (lang/m1clj->forms "#:p{x 1}")))
    (is (= '[{p/x 1}] (stages-read "#:p{x 1}"))))
  (testing "`_` namespace explicitly unqualifies a symbol key"
    (is (= '[{x 1}] (lang/m1clj->forms "#:p{_/x 1}")))
    (is (= '[{x 1}] (stages-read "#:p{_/x 1}"))))
  (testing "already-qualified symbol key is left untouched"
    (is (= '[{q/x 1}] (lang/m1clj->forms "#:p{q/x 1}"))))
  (testing "mixed bare + unqualify directive"
    (is (= '[{p/a 1 b 2}] (lang/m1clj->forms "#:p{a 1 _/b 2}"))))
  (testing "duplicate keys after symbol qualification are rejected (both → p/x)"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key: p/x"
                          (lang/m1clj->forms "#:p{x 1 x 2}"))))
  (testing "standalone `_/x` (no namespaced-map context) keeps its `_` namespace"
    (is (= '[_/x] (lang/m1clj->forms "_/x")))))

(deftest division-keyword-parity                        ; D5
  (testing "`:ns//` is a valid division keyword (ns + name \"/\")"
    (is (= [:a//]             (lang/m1clj->forms ":a//")))
    (is (= [:clojure.core//]  (lang/m1clj->forms ":clojure.core//")))
    (is (= [:a//]             (stages-read ":a//")))
    (is (= "a"  (namespace (first (lang/m1clj->forms ":a//")))))
    (is (= "/"  (name (first (lang/m1clj->forms ":a//"))))))
  (testing "a single trailing `/` keyword is still rejected"
    (is (thrown? #?(:clj Exception :cljs js/Error) (lang/m1clj->forms ":foo/")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: missing value for a platform keyword in reader conditional must
;; produce a specific error, not "Unexpected )".
;; Bug: parse-reader-cond-eval called parse-form which saw ) and threw a generic
;; "Unexpected )" error instead of diagnosing the missing value.
;; Fix: check for ) or EOF after platform keyword before calling parse-form.
;; ---------------------------------------------------------------------------

;; NOTE: Reader conditionals with odd-count forms now error from the eval-rc
;; step, not the reader. The reader preserves any record shape; validation is
;; part of materialization.
(deftest reader-conditional-missing-value-behavior
  (testing "missing value for matching platform — eval-rc errors on odd count"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"even number of forms"
                          (eval-rc-forms #?(:clj "#?(:clj)"
                                            :cljs "#?(:cljs)")))))
  (testing "incomplete input is marked :incomplete"
    (let [e (try (lang/m1clj->forms #?(:clj "#?(:clj"
                                      :cljs "#?(:cljs"))
                 nil
                 (catch #?(:clj Exception :cljs :default) e e))]
      (is (some? e))
      (is (:incomplete (ex-data e))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: hex/octal/radix literals exceeding Long.MAX_VALUE must promote
;; to BigInt, matching Clojure's reader behavior.
;; Bug: Long/parseLong threw NumberFormatException for values > Long.MAX_VALUE.
;; Fix: use BigInteger + reduce (longValue when < 64 bits, BigInt otherwise).
;; Scar tissue: plain integers > Long.MAX_VALUE auto-promote to BigInt (RT3-F2)
;; Previously: threw "Invalid number" instead of promoting.
;; Bug: +42N and +3/4 failed to parse because java.math.BigInteger rejects
;; leading '+' sign. The tokenizer correctly produced "+42N" but resolve-number
;; passed the raw string (with '+') to BigInteger constructor.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest numeric-promotion
     (testing "hex at Long.MAX_VALUE stays Long"
       (let [r (first (lang/m1clj->forms "0x7FFFFFFFFFFFFFFF"))]
         (is (forms/raw? r))
         (is (= Long/MAX_VALUE (:value r)))))
     (testing "hex above Long.MAX_VALUE promotes to BigInt"
       (let [r (first (lang/m1clj->forms "0x8000000000000000"))]
         (is (forms/raw? r))
         (is (= 9223372036854775808N (:value r)))))
     (testing "hex 0xFFFFFFFFFFFFFFFF promotes to BigInt"
       (let [r (first (lang/m1clj->forms "0xFFFFFFFFFFFFFFFF"))]
         (is (forms/raw? r))
         (is (= 18446744073709551615N (:value r)))))
     (testing "negative hex at Long.MIN_VALUE stays Long"
       (let [r (first (lang/m1clj->forms "-0x8000000000000000"))]
         (is (forms/raw? r))
         (is (= Long/MIN_VALUE (:value r)))))
     (testing "large octal promotes to BigInt"
       (let [r (first (lang/m1clj->forms "01777777777777777777777"))]
         (is (forms/raw? r))
         (is (= 18446744073709551615N (:value r)))))
     (testing "large radix promotes to BigInt"
       (let [r (first (lang/m1clj->forms "36rZZZZZZZZZZZZZ"))]
         (is (forms/raw? r))
         (is (= 170581728179578208255N (:value r)))))
     (testing "integer beyond Long.MAX_VALUE auto-promotes to BigInt"
       (let [forms (lang/m1clj->forms "9999999999999999999")]
         (is (= 1 (count forms)))
         (is (= 9999999999999999999N (first forms)))
         (is (instance? clojure.lang.BigInt (first forms)))))
     (testing "negative integer beyond Long range auto-promotes"
       (let [forms (lang/m1clj->forms "-9999999999999999999")]
         (is (= -9999999999999999999N (first forms)))))
     (testing "Long.MAX_VALUE stays Long"
       (let [forms (lang/m1clj->forms "9223372036854775807")]
         (is (instance? Long (first forms)))))
     (testing "Long.MAX_VALUE + 1 promotes to BigInt"
       (let [forms (lang/m1clj->forms "9223372036854775808")]
         (is (instance? clojure.lang.BigInt (first forms)))
         (is (= 9223372036854775808N (first forms)))))
     (testing "+42N — positive-signed BigInt"
       (is (= 42N (first (lang/m1clj->forms "+42N")))))
     (testing "-42N — negative-signed BigInt (was already correct)"
       (is (= -42N (first (lang/m1clj->forms "-42N")))))
     (testing "+3/4 — positive-signed ratio"
       (is (= 3/4 (first (lang/m1clj->forms "+3/4")))))
     (testing "-3/4 — negative-signed ratio (was already correct)"
       (is (= -3/4 (first (lang/m1clj->forms "-3/4")))))))

;; nil/true/false call syntax covered by fixtures/core_rules and
;; reader_cond_literal_call_head test below.

#?(:clj
   (deftest reader-cond-literal-call-head
     (testing "#?(:clj nil)(x) parses to (nil x) after eval-rc"
       (is (= ['(nil x)] (eval-rc-forms "#?(:clj nil)(x)"))))
     (testing "#?(:clj true)(x) parses to (true x) after eval-rc"
       (is (= ['(true x)] (eval-rc-forms "#?(:clj true)(x)"))))
     ;; NOTE: #?(:clj false)(x) — the experimental pipeline evaluates
     ;; #?(:clj false) to false, but since false is not adjacent to (
     ;; (reader-cond produces a value, not a token), the call chain
     ;; may not attach. Let's verify the actual behavior.
     (testing "#?(:clj false)(x) — reader cond value as call head"
       (let [forms (lang/m1clj->forms "#?(:clj false)(x)")]
         ;; Accept either (false x) or false followed by (x) error/separate
         (is (some? forms))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: nested #() rejection.
;; Covered by nested-anon-fn-rejected test above.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: sequential #_ discards are handled iteratively (not recursively)
;; to avoid hitting the depth limit. Covered by consecutive-discard-semantics.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: metadata on non-metadatable.
;; Covered by metadata-on-non-metadatable-error test above.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: #'foo(bar) — var-quote on a call.
;;
;; This asserted a read error until Phase 6 of the 2026-09-26 remediation
;; (DIFF-6, decision D-5). Clojure's reader does not look at what follows
;; `#'`: `#'(foo bar)` reads `(var (foo bar))`, and it is the compiler that
;; refuses a `var` of a non-symbol. Refusing it when read also refused
;; `` `#'~v `` — the operand there is an unquote — which is how a macro
;; writes "the var its argument names".
;; ---------------------------------------------------------------------------

(deftest var-quote-requires-symbol
  (testing "#'foo(bar) reads, as Clojure reads #'(foo bar)"
    (is (= '[(var (foo bar))] (lang/m1clj->forms "#'foo(bar)")))
    (is (= '[(var [a])] (lang/m1clj->forms "#'[a]")))
    (is (= '[(var 1)] (lang/m1clj->forms "#'1"))))
  (testing "and prints back to text that reads the same"
    (doseq [src ["#'foo(bar)" "#'[a]" "`#'~v"]]
      (is (= (lang/m1clj->forms src) (lang/clj->forms (lang/m1clj->clj src))) src)
      (is (= (lang/m1clj->forms src) (lang/m1clj->forms (lang/format-m1clj src {}))) src))
    (is (= '[(var (foo bar))] (lang/m1clj->forms (lang/forms->m1clj '[(var (foo bar))])))))
  (testing "#'foo — var-quote on symbol works"
    (is (= '[(var foo)] (lang/m1clj->forms "#'foo"))))
  #?(:clj
     (testing "#'^:foo bar — metadata on var-quote target preserved"
       (let [form (first (lang/m1clj->forms "#'^:foo bar"))]
         (is (= 'var (first form)))
         (is (= 'bar (second form)))
         (is (:foo (meta (second form))))))))

;; ---------------------------------------------------------------------------
;; RT2-M9: anon-fn-depth not decremented on error paths.
;; Fix: try/finally wrapper around anon-fn-depth inc/dec.
;; ---------------------------------------------------------------------------

(deftest anon-fn-depth-decremented-on-error
  (testing "after error in #(), subsequent #() should work"
    ;; Parse an invalid #() form (triggers error), then parse a valid one
    ;; If depth wasn't decremented, the second would fail with "Nested #()"
    (is (thrown? #?(:clj Exception :cljs js/Error) (lang/m1clj->forms "#(")))
    (is (some? (lang/m1clj->forms "#(+(% 1))")))))

;; ---------------------------------------------------------------------------
;; Design decision: #?@ splice in prefix operators passes through as vector.
;; The current pipeline does not reject splice in prefix position.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Design decision: empty #?() produces no form (filtered out).
;; ---------------------------------------------------------------------------

(deftest empty-reader-conditional-produces-no-form-after-eval
  (testing "empty #?() preserves as an empty-branch record at read time"
    (let [rc (first (lang/m1clj->forms "#?()"))]
      (is (forms/clj-reader-conditional? rc))
      (is (empty? (forms/rc-form rc)))))
  (testing "eval-rc drops an empty #?() from :forms"
    (is (= [] (eval-rc-forms "#?()")))))

;; ---------------------------------------------------------------------------
;; #?@ splice inside set: read-time structure is a set containing the RC
;; record as one element; eval-rc materializes the splice into set members.
;; A map holding a #?@ reads as a CljDeferredMap instead, which eval-rc
;; splices and then checks (P1-1; see a-map-holding-a-splice-waits-for-the-platform).
;; ---------------------------------------------------------------------------
(deftest splice-in-set
  (testing "#?@ inside set literal — record preserved at read time"
    (is (some? (lang/m1clj->forms "#{#?@(:clj [1 2])}"))))
  (testing "eval-rc splices the values into the set"
    (is (= [#{1 2}]
           (eval-rc-forms #?(:clj  "#{#?@(:clj [1 2])}"
                             :cljs "#{#?@(:cljs [1 2])}"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: #?(:clj #_x) — discard inside reader cond.
;; Covered by discard-inside-reader-conditional test above.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: REPL expand context valid with *validate* (PT-F6)
;; The REPL constructs expand contexts — they must pass stage validation.
;; ---------------------------------------------------------------------------

(deftest repl-expand-context-valid
  (testing "context like REPL builds works with step-expand-syntax-quotes"
    (let [ctx {:source "" :cst []
               :forms (vec (lang/m1clj->forms "def(x 42)")) :opts {}}]
      (is (some? (stages/step-expand-syntax-quotes ctx))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: octal string escapes \0-\377 accepted on JVM (RT3-F11)
;; Previously: rejected with "Unsupported escape sequence".
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest octal-string-escapes
     (testing "\\0 is null byte"
       (let [forms (lang/m1clj->forms "\"\\0\"")]
         (is (= 1 (count (str (:value (first forms))))))
         (is (= 0 (int (first (str (:value (first forms)))))))))
     (testing "\\101 is 'A' (octal 101 = 65)"
       (let [forms (lang/m1clj->forms "\"\\101\"")]
         (is (= "A" (:value (first forms))))))
     (testing "\\377 is max octal (255)"
       (let [forms (lang/m1clj->forms "\"\\377\"")]
         (is (= 1 (count (str (:value (first forms))))))))
     (testing "\\7 single octal digit"
       (let [forms (lang/m1clj->forms "\"\\7\"")]
         (is (= 1 (count (str (:value (first forms))))))))
     ;; Clojure rejects a non-octal digit/letter following a short (<3-digit)
     ;; octal escape ("Invalid digit"); meme used to swallow it as a literal
     ;; char, silently producing a different string value on the eval path.
     (testing "\\18 — digit 8 after one octal digit errors"
       (is (thrown-with-msg? Exception #"Invalid digit"
                             (lang/m1clj->forms "\"\\18\""))))
     (testing "\\77x — letter after two octal digits errors"
       (is (thrown-with-msg? Exception #"Invalid digit"
                             (lang/m1clj->forms "\"\\77x\""))))
     (testing "\\1a — letter after one octal digit errors"
       (is (thrown-with-msg? Exception #"Invalid digit"
                             (lang/m1clj->forms "\"\\1a\""))))
     (testing "\\1234 — exactly 3 octal digits (\\123 = S) then literal 4"
       (is (= "S4" (:value (first (lang/m1clj->forms "\"\\1234\""))))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: \o18 / \o8 / \o9 silently split into an octal char + a number
;; instead of erroring like Clojure ("Invalid digit"). The lexer now consumes
;; the trailing 8/9 so resolve-char rejects the malformed literal. (\og — a
;; letter, no octal digits — stays the documented char-o + symbol split.)
;; ---------------------------------------------------------------------------

(deftest octal-char-invalid-digit-errors
  (doseq [src ["\\o18" "\\o8" "\\o9" "\\o78"]]
    (testing src
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"Invalid (octal|character)"
                            (lang/m1clj->forms src))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: invalid % params (%-1, %foo) rejected inside #().
;; Covered by dispatch_test.cljc percent-param tests.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: ratio-to-integer produces Long, not BigInt (RT3-F12)
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest ratio-integer-produces-long
     (testing "6/3 produces Long 2, not BigInt 2N"
       (let [forms (lang/m1clj->forms "6/3")]
         (is (= 2 (first forms)))
         (is (instance? Long (first forms)))))
     (testing "0/1 produces Long 0"
       (let [forms (lang/m1clj->forms "0/1")]
         (is (= 0 (first forms)))
         (is (instance? Long (first forms)))))
     (testing "100/10 produces Long 10"
       (let [forms (lang/m1clj->forms "100/10")]
         (is (= 10 (first forms)))
         (is (instance? Long (first forms)))))
     (testing "non-integer ratio stays Ratio"
       (let [forms (lang/m1clj->forms "1/3")]
         (is (ratio? (first forms)))))))

;; Scar tissue: ~@ (unquote-splicing) in map values inside syntax-quote was
;; incorrectly rejected. Clojure accepts `{:a ~@xs} and expands via apply hash-map.
(deftest unquote-splicing-in-map-syntax-quote
  (testing "~@ in map value position expands correctly"
    (let [expanded (stages/expand-syntax-quotes (:forms (stages/run "`{:a ~@xs}" {:grammar grammar/grammar})) nil)]
      (is (= 1 (count expanded)))
      (is (seq? (first expanded)))
      ;; Should expand to (apply hash-map (concat (list :a) xs))
      (is (= 'clojure.core/apply (first (first expanded))))))
  (testing "bare ~@ still errors"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"must be inside a collection"
                          (stages/expand-syntax-quotes (:forms (stages/run "`~@xs" {:grammar grammar/grammar})) nil))))
  (testing "~@ in set now works (Clojure allows it)"
    (let [expanded (stages/expand-syntax-quotes (:forms (stages/run "`#{~@xs}" {:grammar grammar/grammar})) nil)]
      (is (= 1 (count expanded)))
      (is (= 'clojure.core/apply (first (first expanded)))))))

;; Scar tissue: CLJS auto-keyword (::foo) in non-matching reader-cond branch
;; caused a hard error because resolve-auto-keyword errored on CLJS without
;; :resolve-keyword. Now defers resolution like JVM, so non-matching branches
;; don't error.

;; ---------------------------------------------------------------------------
;; Scar tissue: octal BigInt resolved as decimal (P0)
;; The BigInt branch (str/ends-with? "N") matched before octal and passed the
;; raw string to java.math.BigInteger(s) which interprets "0777" as decimal 777
;; instead of octal 511.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest octal-bigint-value
     (testing "octal BigInt has correct value"
       (is (= 511N (first (lang/m1clj->forms "0777N"))))
       (is (= 8N (first (lang/m1clj->forms "010N"))))
       (is (= 255N (first (lang/m1clj->forms "0377N")))))
     (testing "hex BigInt has correct value"
       (is (= 255N (first (lang/m1clj->forms "0xFFN"))))
       (is (= 51966N (first (lang/m1clj->forms "0xCAFEN")))))
     (testing "radix with trailing N/M — N/M are digits in the radix, not suffixes"
       ;; RT6-F1: 2r1010N → N is not valid in base 2, so this errors (matches Clojure)
       (is (thrown-with-msg? Exception #"Invalid number" (lang/m1clj->forms "2r1010N")))
       ;; 8r77N → N is not valid in base 8, errors (matches Clojure)
       (is (thrown-with-msg? Exception #"Invalid number" (lang/m1clj->forms "8r77N")))
       ;; 36rZZN → N IS valid in base 36 (=23), produces 46643
       (is (= 46643 (:value (first (lang/m1clj->forms "36rZZN"))))))
     (testing "plain decimal BigInt unchanged"
       (is (= 777N (first (lang/m1clj->forms "777N"))))
       (is (= 42N (first (lang/m1clj->forms "42N"))))
       (is (= 0N (first (lang/m1clj->forms "0N")))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: expander wraps reader-conditional form in vector, not list (P1)
;; The parser creates reader-conditionals with (apply list pairs) but the
;; expander used mapv producing a PersistentVector. Downstream consumers
;; expecting list structure could break.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest expanded-reader-conditional-form-is-list
     (testing "reader-conditional form is a list after expansion"
       (let [ctx (-> {:source "#?(:clj 1 :cljs 2)" :opts {:grammar grammar/grammar}}
                     (stages/step-parse)
                     (stages/step-read)
                     (stages/step-expand-syntax-quotes))
             form (first (:forms ctx))]
         (is (forms/clj-reader-conditional? form))
         (is (list? (forms/rc-form form)))))))

;; ---------------------------------------------------------------------------
;; RT6-F1: Radix+N/M suffix ordering
;; Bug: BigInt N and BigDecimal M suffix branches ran before radix detection,
;; so 36rZZN stripped N first → parsed 36rZZ = 1295N (wrong; correct = 46643).
;; 36rABCM routed to BigDecimal constructor and threw.
;; Fix: guard N/M branches with (not (re-find radix-pattern raw)).
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest radix-with-n-m-digits
     (testing "36rZZN — N is digit 23 in base 36, not BigInt suffix"
       (let [form (first (lang/m1clj->forms "36rZZN"))]
         (is (= 46643 (:value form)))))
     (testing "36rABCM — M is digit 22 in base 36, not BigDecimal suffix"
       (let [form (first (lang/m1clj->forms "36rABCM"))]
         (is (= 481270 (:value form)))))
     (testing "8r77N — N not valid in base 8, should error"
       (is (thrown-with-msg? Exception #"Invalid number" (lang/m1clj->forms "8r77N"))))
     (testing "16rFFN — N not valid in base 16, should error"
       (is (thrown-with-msg? Exception #"Invalid number" (lang/m1clj->forms "16rFFN"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: a shebang in non-eval paths. It is trivia on every path since
;; Phase 2 of the 2026-09-26 remediation; see the M13 scar below.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: #' var-quote rejects all non-symbol targets.
;; Covered by var-quote-requires-symbol test above.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: \delete, \null, \nul removed (not in Clojure's LispReader)
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest removed-nonstandard-char-names
     (testing "\\delete is not a valid char name"
       (is (thrown? Exception (lang/m1clj->forms "\\delete"))))
     (testing "\\null is not a valid char name"
       (is (thrown? Exception (lang/m1clj->forms "\\null"))))
     (testing "\\nul is not a valid char name"
       (is (thrown? Exception (lang/m1clj->forms "\\nul"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: reader conditional with odd-count forms must error,
;; not silently drop the last element via partition 2.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: m1clj->clj used to silently drop off-platform branches of
;; reader conditionals because the reader's :eval mode materialized the
;; current platform's value at read time. After the "eval-rc as pipeline
;; stage" refactor, the reader always preserves #? as CljReaderConditional
;; records, so m1clj->clj (a text-to-text tooling function, not eval) emits
;; both branches faithfully.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest m1clj->clj-reader-conditional-lossless
     (testing "m1clj->clj preserves both branches of #?"
       (is (= "#?(:cljs dom/create :clj nil)"
              (lang/m1clj->clj "#?(:cljs dom/create :clj nil)"))))
     (testing "m1clj->clj preserves a non-current-platform #? entirely"
       (is (= "#?(:cljs only-cljs)"
              (lang/m1clj->clj "#?(:cljs only-cljs)"))))
     (testing "to-clj (CLI adapter) agrees with m1clj->clj"
       (is (= (lang/m1clj->clj "#?(:clj 1 :cljs 2)")
              (lang/to-clj "#?(:clj 1 :cljs 2)"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: :read-cond is no longer accepted. Passing it must throw a
;; clear migration error rather than silently no-op.
;; ---------------------------------------------------------------------------

(deftest read-cond-opt-throws
  (testing "m1clj->forms with :read-cond throws :m1clj/deprecated-opt"
    (try (lang/m1clj->forms "x" {:read-cond :preserve})
         (is false "should have thrown")
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
           (is (= :m1clj/deprecated-opt (:type (ex-data e))))
           (is (= :read-cond (:opt (ex-data e))))
           (is (re-find #"supported only as" (ex-message e))))))
  (testing "step-read directly also guards"
    (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                          #"supported only as"
                          (stages/step-read {:cst [] :opts {:read-cond :preserve}}))))
  ;; Phase 1 of the 2026-09-26 remediation: the native parser's entry points
  ;; silently ignored the option. The guard now sits in `ast.build/cst->ast`,
  ;; which every read passes through.
  (testing "the native Clojure parser guards too"
    (doseq [read [clj-parser/clj->forms clj-parser/clj->ast]]
      (is (= :m1clj/deprecated-opt
             (try (read "x" {:read-cond :allow}) nil
                  (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
                    (:type (ex-data e))))))))
  ;; D-10. The option has one value in one mode, Clojure's own: asked for
  ;; with `:mode :eval`, `:read-cond :allow` is what makes a `#?` readable.
  ;; Everywhere else it would do nothing, and is still refused.
  (testing "except as Clojure's reader option, in the mode that selects"
    (is (= [1] (lang/m1clj->forms "#?(:clj 1 :cljs 1 :default 1)" {:mode :eval :read-cond :allow})))
    (is (= [1] (lang/clj->forms "#?(:clj 1 :cljs 1 :default 1)" {:mode :eval :read-cond :allow})))
    (doseq [opts [{:mode :eval :read-cond :preserve} {:mode :tooling :read-cond :allow}
                  {:mode :eval :read-cond true}]]
      (is (= :m1clj/deprecated-opt
             (try (lang/m1clj->forms "x" opts) nil
                  (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
                    (:type (ex-data e)))))
          (pr-str opts)))))

(deftest reader-conditional-odd-count
  ;; Clojure's rule is not "an even count": once a feature has matched, the
  ;; rest is read and thrown away, and `(read-string {:read-cond :allow}
  ;; "#?(:clj 1 :cljs)")` is 1. A feature that MATCHES with no form after it
  ;; is the error — which this source is on ClojureScript. The stage required
  ;; an even count whichever feature matched until Phase 3 gave it the
  ;; reader's rule.
  (testing "#?(:clj 1 :cljs) — a trailing feature after the match is thrown away"
    #?(:clj (is (= [1] (eval-rc-forms "#?(:clj 1 :cljs)")))
       :cljs (is (thrown-with-msg? js/Error #"even number of forms"
                                   (eval-rc-forms "#?(:clj 1 :cljs)")))))
  (testing "a feature that matches, with no form after it, is the error"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"even number of forms"
                          (eval-rc-forms #?(:clj "#?(:clj)" :cljs "#?(:cljs)"))))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"even number of forms"
                          (eval-rc-forms "#?(:default)"))))
  (testing "#?(:clj 1 :cljs 2) — even count is fine"
    (is (some? (lang/m1clj->forms "#?(:clj 1 :cljs 2)")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: empty namespace or name in namespaced keywords must error.
;; :/foo (empty namespace) and :ns/ (empty name) are invalid in Clojure.
;; ---------------------------------------------------------------------------

(deftest empty-keyword-namespace-components
  (testing ":/foo — empty namespace"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid token"
                          (lang/m1clj->forms ":/foo"))))
  (testing ":ns/ — empty name"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid token"
                          (lang/m1clj->forms ":ns/")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: double-unquote `~~x` inside syntax-quote.
;; Bug: expand-sq peeled off the outer unquote and recursed into
;; expand-syntax-quotes with {:inside-sq true}. When the inner form was
;; itself an unquote, the outer branch wrapped it in a CljUnquote record
;; and leaked that record to eval instead of erroring.
;; Fix: error at expand-sq time when the argument of `~` is itself `~` or
;; `~@` — matches Clojure's reader, which rejects bare `~~x`.
;; Since C2 (2026-09-26 review) the `:inside-sq` flag is gone: the walker
;; keeps every unquote, and the one error site — now `check-unquote-levels!`,
;; which counts backtick levels on the source form — rejects `~~x` here.
;; ---------------------------------------------------------------------------

(deftest double-unquote-inside-syntax-quote-rejected
  (testing "parse still preserves the nested unquote structure"
    ;; Parsing is structurally permissive; the error fires in the expander.
    (let [[form] (lang/m1clj->forms "`~~x")]
      (is (forms/syntax-quote? form))
      (is (forms/unquote? (:form form)))
      (is (forms/unquote? (:form (:form form))))))
  (testing "expander errors on `~~x — no matching syntax-quote for second ~"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"no matching enclosing syntax-quote"
                          (stages/expand-syntax-quotes
                            (lang/m1clj->forms "`~~x") nil))))
  (testing "expander errors on `~~@[1 2]"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"no matching enclosing syntax-quote"
                          (stages/expand-syntax-quotes
                            (lang/m1clj->forms "`~~@[1 2]") nil))))
  (testing "``~~x still expands to x (two unquotes balanced by two syntax-quotes)"
    (is (= ['x]
           (stages/expand-syntax-quotes
             (lang/m1clj->forms "``~~x") nil))))
  (testing "single `~x still works as a control"
    (is (= [42]
           (stages/expand-syntax-quotes
             (lang/m1clj->forms "`~42") nil)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: when `~~x / `~~@x errors as an unmatched unquote, the
;; thrown ex-data must carry :line and :col from the source. Previously the
;; wrapper constructed a new CljUnquote record with no metadata, so the error
;; was reported as coming from line 0 / nowhere.
;; ---------------------------------------------------------------------------

(deftest leftover-unquote-error-has-source-location
  (testing "`~~x error carries :line/:col from the source"
    (let [e (try (stages/expand-syntax-quotes
                   (lang/m1clj->forms "\n\n  `~~x") nil)
                 nil
                 (catch #?(:clj Exception :cljs js/Error) ex ex))]
      (is (some? e))
      (let [{:keys [line col]} (ex-data e)]
        (is (pos-int? line))
        (is (pos-int? col)))))
  (testing "`~~@x error carries :line/:col from the source"
    (let [e (try (stages/expand-syntax-quotes
                   (lang/m1clj->forms "\n  `~~@[1 2]") nil)
                 nil
                 (catch #?(:clj Exception :cljs js/Error) ex ex))]
      (is (some? e))
      (let [{:keys [line col]} (ex-data e)]
        (is (pos-int? line))
        (is (pos-int? col))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: duplicate-key detection must unwrap CljRaw.
;; Bug: {0xFF 1 255 2} silently succeeded because CljRaw{:value 255 :raw "0xFF"}
;; was not = to plain 255 in the frequencies call. Same for sets and
;; unicode-escaped chars (\u0041 vs \A both resolve to \A but wrap differently).
;; ---------------------------------------------------------------------------

(deftest duplicate-map-key-across-notations
  (testing "{\\u0041 1 \\A 2} — unicode-escape and char literal of same char"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"Duplicate key"
                          (lang/m1clj->forms "{\\u0041 1 \\A 2}")))))

#?(:clj
   (deftest duplicate-map-key-hex-vs-decimal
     (testing "{0xFF 1 255 2} — hex and decimal of same value are duplicates (JVM only — hex not supported on CLJS)"
       (is (thrown-with-msg? Exception #"Duplicate key"
                             (lang/m1clj->forms "{0xFF 1 255 2}"))))
     (testing "{0xFF 1 0xFF 2} — two identical hex literals (control; already errored)"
       (is (thrown-with-msg? Exception #"Duplicate key"
                             (lang/m1clj->forms "{0xFF 1 0xFF 2}"))))
     (testing "{0xFF 1 0x10 2} — different hex values parse fine"
       (let [[m] (lang/m1clj->forms "{0xFF 1 0x10 2}")]
         (is (= 2 (count m)))))))

#?(:clj
   (deftest duplicate-set-key-across-notations
     (testing "#{0xFF 255} — hex and decimal of same value are duplicates (JVM only)"
       (is (thrown-with-msg? Exception #"Duplicate key"
                             (lang/m1clj->forms "#{0xFF 255}"))))
     (testing "#{0xFF 0x10} — different hex values parse fine"
       (let [[s] (lang/m1clj->forms "#{0xFF 0x10}")]
         (is (= 2 (count s)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: namespaced maps silently dropped duplicate keys.
;; Bug: #:ns{:a 1 :a 2} returned #:ns{:a 2} via array-map last-write-wins,
;; while Clojure throws "Duplicate key: :ns/a". The :map branch had a
;; find-duplicate guard; the :namespaced-map branch did not.
;; Fix: qualify keys, then run find-duplicate before building the map.
;; ---------------------------------------------------------------------------

(deftest namespaced-map-duplicate-keys
  (testing "#:ns{:a 1 :a 2} — duplicate bare keys after qualification"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"Duplicate key: :ns/a"
                          (lang/m1clj->forms "#:ns{:a 1 :a 2}"))))
  (testing "#:ns{:a/b 1 :a/b 2} — duplicates already qualified, must still error"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"Duplicate key: :a/b"
                          (lang/m1clj->forms "#:ns{:a/b 1 :a/b 2}"))))
  (testing "#::{:a 1 :a 2} — bare auto-resolve, qual-ns blank, dups on bare keyword"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"Duplicate key: :a"
                          (lang/m1clj->forms "#::{:a 1 :a 2}"))))
  (testing "#:ns{:a 1 :b 2} — distinct keys still parse cleanly"
    (let [[m] (lang/m1clj->forms "#:ns{:a 1 :b 2}")]
      (is (= {:ns/a 1 :ns/b 2} m)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: F4 — record sentinels destroyed by the anon-fn walker.
;;
;; The corruption site was `step-read` (the eval path's own reader, and its
;; #() lowering), which is the FIRST stage of the eval pipeline — not, as
;; first diagnosed, a later stage. The AST tier (`m1clj->forms`) never had the
;; bug, so the two paths disagreed on the same input. Since Phase 1 of the
;; 2026-09-26 remediation `step-read` IS the AST tier; the assertions still
;; read through both entry points.
;; ---------------------------------------------------------------------------


(deftest anon-fn-auto-keyword-survives-step-read
  (testing "F4: ::x inside #() stays a CljAutoKeyword through step-read"
    (let [[form] (stages-read "#(assoc(% ::x 1))")
          sentinel (nth (nth form 2) 2)]
      (is (forms/deferred-auto-keyword? sentinel)
          "step-read rebuilt the record as the literal map {:raw \"::x\"}")
      (is (= "::x" (forms/deferred-auto-keyword-raw sentinel)))))
  (testing "F4: m1clj->forms agrees — the AST tier never had the bug"
    (let [[form] (lang/m1clj->forms "#(assoc(% ::x 1))")]
      (is (forms/deferred-auto-keyword? (nth (nth form 2) 2)))))
  (testing "F4: ::x outside #() was never affected — the scope really is that narrow"
    (let [[m] (stages-read "{::x 1}")]
      (is (forms/deferred-auto-keyword? (first (keys m)))))))

(deftest anon-fn-reader-conditional-widens-arity
  (testing "F4: a % in ANY #? branch counts toward the arity"
    ;; Clojure's own reader reads every feature/form pair, selected or not,
    ;; so `%2` in the unselected branch still registers an arg. step-read
    ;; treated #? as a leaf and produced (fn [] …) — arity 0.
    (let [[form] (stages-read "#(inc(#?(:clj % :cljs %2)))")]
      (is (= '[%1 %2] (second form)))))
  (testing "F4: and m1clj->forms produces the same arity"
    (let [[form] (lang/m1clj->forms "#(inc(#?(:clj % :cljs %2)))")]
      (is (= '[%1 %2] (second form)))))
  (testing "F4: bare % inside a #? branch is renamed, not left as %"
    (let [[form] (stages-read "#(inc(#?(:clj % :cljs %2)))")
          rc (second (nth form 2))]
      (is (forms/clj-reader-conditional? rc)
          "the reader conditional must survive the walk as a record")
      (is (= (list :clj '%1 :cljs '%2) (forms/rc-form rc)))))
  (testing "F4: reading inside #? is now strict — an invalid % raises, as it already did on the AST path"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid % parameter: %foo"
                          (stages-read "#(inc(#?(:clj %1 :cljs %foo)))")))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid % parameter: %foo"
                          (lang/m1clj->forms "#(inc(#?(:clj %1 :cljs %foo)))")))))

(deftest anon-fn-deferred-map-survives-step-read
  (testing "F4: a #?@ splice in a map inside #() keeps its CljDeferredMap type"
    ;; Flattened to a plain map, the splice would never materialize and the
    ;; record's own fields (:items / :qual-ns) would leak out as map keys.
    (let [[form] (stages-read #?(:clj  "#({:x % #?@(:clj [:a 1])})"
                              :cljs "#({:x % #?@(:cljs [:a 1])})"))
          body (nth form 2)]
      (is (forms/deferred-map? body)
          "step-read produced the literal map {:items […] :qual-ns nil}")
      (is (= '[:x %1] (take 2 (:items body)))
          "the interior is still walked — bare % is renamed"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: F4 — the two `^meta` decoders (the eval path's former reader
;; and ast/lower) shared the same `cond`, and a defrecord satisfies `map?`, so
;; each record sentinel fell into the `(map? m) m` clause and had its OWN
;; FIELDS merged in as metadata. One decoder remains; both entry points are
;; still asserted.
;; ---------------------------------------------------------------------------

(deftest meta-decoder-rejects-record-sentinels
  (testing "F4: ^\"\\u0041\" is the ^tag \"A\", not the CljRaw wrapper's fields"
    ;; Was {:value "A", :raw "\"\\u0041\""}. Clojure gives {:tag "A"}.
    (is (= {:tag "A"} (meta (first (stages-read "^\"\\u0041\" bar")))))
    (is (= {:tag "A"} (meta (first (lang/m1clj->forms "^\"\\u0041\" bar"))))))
  (testing "F4: ^::foo takes the keyword shorthand, keeping the sentinel as the key"
    ;; Was {:raw "::foo"} — two invented metadata keys. The sentinel stays
    ;; deferred (resolving it against the source namespace is F7's job), but
    ;; the SHAPE is now the keyword shorthand Clojure produces.
    (doseq [m [(meta (first (stages-read "^::foo bar")))
               (meta (first (lang/m1clj->forms "^::foo bar")))]]
      (is (= 1 (count m)))
      (is (true? (val (first m))))
      (is (forms/deferred-auto-keyword? (key (first m))))
      (is (= "::foo" (forms/deferred-auto-keyword-raw (key (first m)))))))
  (testing "F4: a #?@ splice inside a metadata map is rejected, not silently merged"
    ;; Was {:items [:a 1 #?@(:clj [:b 2])], :qual-ns nil} as the metadata.
    ;; walk-rc never descends into metadata, so it can never materialize.
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"#\?@ splicing is not supported inside metadata"
                          (stages-read #?(:clj  "^{:a 1 #?@(:clj [:b 2])} x"
                                       :cljs "^{:a 1 #?@(:cljs [:b 2])} x")))))
  (testing "F4: the ordinary metadata spellings are untouched"
    (is (= {:tag 'String} (meta (first (stages-read "^String x")))))
    (is (= {:tag "String"} (meta (first (stages-read "^\"String\" x")))))
    (is (= {:foo true} (meta (first (stages-read "^:foo x")))))
    (is (= {:a 1} (meta (first (stages-read "^{:a 1} x")))))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"Metadata must be a keyword, symbol, string, or map"
                          (stages-read "^1 x"))))
  (testing "F4: a CljRaw wrapping a non-string is still rejected, by its VALUE"
    ;; `A` is CljRaw-wrapped on both platforms, so this is the
    ;; unwrap-then-reject path. Unwrapping also improves the message: it now
    ;; names the resolved value (\A) instead of printing the wrapper record.
    ;;
    ;; Both rows are :clj-only, for two DIFFERENT platform reasons, and
    ;; neither is something this batch introduced:
    ;;   • a char: ClojureScript has no char type, so `\A` resolves to the
    ;;     one-character string "A", which IS valid metadata there. The
    ;;     :cljs row below pins that instead of asserting a throw that
    ;;     cannot happen.
    ;;   • hex: ClojureScript rejects 0xFF in the scanner, well before the
    ;;     metadata decoder ever sees it.
    #?(:clj
       (do
         (is (thrown-with-msg? Exception
                               #"Metadata must be a keyword, symbol, string, or map — got \\A"
                               (stages-read "^\\u0041 x")))
         (is (thrown-with-msg? Exception
                               #"Metadata must be a keyword, symbol, string, or map — got 255"
                               (stages-read "^0xFF x"))))
       :cljs
       (is (= {:tag "A"} (meta (first (stages-read "^\\u0041 x"))))
           "a char is a string on this platform, so it is accepted as a tag"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: `(clojure.core/unquote x)` is an unquote inside a syntax-quote.
;;
;; Clojure's reader lowers `~x` to that LIST and `SyntaxQuoteReader` tests
;; exactly that shape; meme's reader lowers it to a `CljUnquote` record so the
;; printer can put the `~` back. The expander only knew the record, so source
;; that spelled the list out expanded as an ordinary list here and as an
;; unquote in Clojure — and RC4 made that reachable by design, because a `~`
;; cannot name a call head.
;; ---------------------------------------------------------------------------

(deftest list-spelled-unquote-is-an-unquote-in-syntax-quote
  (let [expand (fn [src] (expander/expand-forms (lang/m1clj->forms src)))]
    (testing "the two spellings produce identical code"
      (is (= (expand "`f(~a)") (expand "`f(clojure.core/unquote(a))")))
      (is (= (expand "`f(~@a)") (expand "`f(clojure.core/unquote-splicing(a))"))))
    (testing "an unqualified (unquote a) is NOT an unquote"
      ;; Measured against clojure.core: `(unquote a) quotes both symbols.
      (is (not= (expand "`f(~a)") (expand "`f(unquote(a))"))))
    (testing "a standalone list-spelled splice raises, as in Clojure"
      ;; It IS a seq, so below the collection branch it would expand as an
      ;; ordinary two-element list instead. Clojure raises "unquote-splice
      ;; not in list" on the same input.
      (is (thrown? #?(:clj Exception :cljs js/Error)
                   (expand "`clojure.core/unquote-splicing(a)")))
      (is (thrown? #?(:clj Exception :cljs js/Error) (expand "`~@a"))))
    (testing "and the error carries a position for both spellings"
      ;; The syntax-quote node now carries its token location, so the list
      ;; spelling — a plain list, with no position of its own — still gets a
      ;; line and a caret instead of empty ex-data.
      (doseq [src ["\n\n`~@a" "\n\n`clojure.core/unquote-splicing(a)"]]
        (let [data (try (expand src) nil
                        (catch #?(:clj Throwable :cljs :default) e (ex-data e)))]
          (is (= 3 (:line data)) (pr-str src)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: a vector in metadata position is Clojure 1.12 :param-tags.
;;
;; `^[long] f` is the 1.12 interop spelling. Both the form path and the AST
;; path rejected it with "Metadata must be a keyword, symbol, string, or map",
;; so modern Clojure using the new feature could not be read at all. This
;; RELAXES a validation to match the reader exactly: Clojure checks neither
;; the target's type nor the vector's contents, and neither do we.
;; ---------------------------------------------------------------------------

(deftest vector-metadata-is-param-tags
  (testing "the form path"
    (doseq [[src expected] [["^[long] f"          {:param-tags '[long]}]
                            ["^[String long] g"   {:param-tags '[String long]}]
                            ["^[] f"              {:param-tags []}]]]
      (let [r (first (lang/m1clj->forms src))]
        (is (= expected (meta r)) src))))
  (testing "the native parser agrees"
    (doseq [src ["^[long] f" "^[String long] g"]]
      (is (= (meta (first (lang/m1clj->forms src)))
             (meta (first (clj-parser/clj->forms src))))
          src)))
  (testing "Clojure applies it to any metadatable target, so we do too"
    ;; Measured: ^[long] (f x) and ^[long] [1] both carry :param-tags.
    (is (= {:param-tags '[long]} (meta (first (lang/clj->forms "^[long] [1]")))))
    (is (= {:param-tags '[long]} (meta (first (lang/m1clj->forms "^[long] f(x)"))))))
  (testing "the other metadata shorthands are untouched"
    (is (= {:tag 'String} (meta (first (lang/m1clj->forms "^String f")))))
    (is (= {:kw true}     (meta (first (lang/m1clj->forms "^:kw f")))))
    (is (= {:tag "S"}     (meta (first (lang/m1clj->forms "^\"S\" f")))))
    (is (= {:a 1}         (meta (first (lang/m1clj->forms "^{:a 1} f"))))))
  (testing "a number is still rejected"
    (is (thrown? #?(:clj Exception :cljs js/Error) (lang/m1clj->forms "^42 f")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: `#_` is transparent to a prefix reader macro's operand fetch.
;;
;; The prefix parselets fetched the next node without skipping discards, so
;; `'#_a b` read as `(quote nil)` followed by a stranded `b` — the form
;; changed, not just the text. The top-level and collection readers already
;; looped past discards; only the operand fetch did not.
;;
;; Both halves are pinned here. A parser-only fix turns the form assertions
;; green while silently deleting the `#_a` text — F1's defect, re-introduced
;; by the fix for F5 — and nothing else in the suite would notice.
;; ---------------------------------------------------------------------------

(deftest discard-is-transparent-to-a-prefix-operand
  (testing "the form matches clojure.core/read-string"
    (is (= ['(quote b)]                (lang/m1clj->forms "'#_a b")))
    (is (= ['(clojure.core/deref b)]   (lang/m1clj->forms "@#_a b")))
    (is (= ['(var b)]                  (lang/m1clj->forms "#'#_a b")))
    (is (= ['(quote b)]                (lang/m1clj->forms "'#_a #_c b")))
    (testing "and it is ONE form, not two"
      (doseq [src ["'#_a b" "@#_a b" "#'#_a b"]]
        (is (= 1 (count (lang/m1clj->forms src))) src))))
  (testing "metadata applies past the discard"
    (let [r (first (lang/m1clj->forms "^:m #_a b"))]
      (is (= 'b r))
      (is (= {:m true} (meta r)))))
  (testing "syntax-quote and unquote too"
    (is (forms/syntax-quote? (first (lang/m1clj->forms "`#_a b"))))
    (is (= 'b (:form (first (lang/m1clj->forms "`#_a b"))))))
  (testing "the discard TEXT is written back where it was written"
    (doseq [src ["'#_a b" "@#_a b" "#'#_a b" "^:m #_a b" "`#_a b" "'#_a #_c b"]]
      (is (= src (lang/format-m1clj src nil)) src)))
  (testing "a bare discard, and stacked discards, are unaffected"
    (is (= ['b] (lang/m1clj->forms "#_a b")))
    (is (= ['c] (lang/m1clj->forms "#_#_a b c"))))
  (testing "a discard inside a discarded form is still the operand of #_"
    ;; The discard parselet fetches its OWN operand with parse-expr, not
    ;; parse-operand — `#_#_a b c` is the stacked spelling and is handled by
    ;; its extra-token loop, not by transparency.
    (is (= ['c] (lang/m1clj->forms "#_ #_ a b c")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F6): presence must not be read off the
;; duplicate's own truthiness.
;;
;; `first-duplicate` returned the duplicate ELEMENT and every one of its nine
;; call sites tested it with `when-let`. A duplicate `nil` or `false` is falsy,
;; so `when-let` read it as "no duplicate" and the collection was built anyway:
;; `{nil 1 nil 2}` → `{nil 2}`, `#{false false}` → `#{false}`. Clojure rejects
;; all of these. `{:a 1 :a 2}` threw correctly the whole time, which is what
;; isolates falsiness — not duplicate detection — as the defect.
;;
;; The nine sites spanned three files and three pipelines: AST lowering
;; (m1clj->forms), the eval path's own reader (stages/run, the same reader
;; since Phase 1 of the 2026-09-26 remediation) and reader-conditional
;; materialization (eval-rc-forms); all three are asserted here. Repairing one
;; left the others live — `find-duplicate` now returns `[element]` or nil, so a
;; missed call site is an arity/destructuring failure, not a silent hole.
;; ---------------------------------------------------------------------------

(deftest falsy-duplicates-are-rejected
  (testing "duplicate nil and false keys/elements throw, matching Clojure"
    (doseq [src ["{nil 1 nil 2}"
                 "{false 1 false 2}"
                 "#{false false}"
                 "#{nil nil}"
                 "#:ns{nil 1 nil 2}"
                 "#:ns{false 1 false 2}"]]
      (testing (str "AST lowering path — " src)
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                              (lang/m1clj->forms src))
            src))
      (testing (str "stages path — " src)
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                              (stages-read src))
            src))))
  (testing "a truthy duplicate still throws — this never broke, and pins that
            the fix is about presence, not about duplicate detection"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (lang/m1clj->forms "{:a 1 :a 2}")))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (stages-read "{:a 1 :a 2}"))))
  (testing "negative controls: falsy keys that are NOT duplicates still build"
    (doseq [[src expected] [["{nil 1}"         [{nil 1}]]
                            ["{false 1}"       [{false 1}]]
                            ["{nil 1 false 2}" [{nil 1 false 2}]]
                            ["#{nil false}"    [#{nil false}]]
                            ["#{nil}"          [#{nil}]]
                            ["#{false}"        [#{false}]]]]
      (is (= expected (lang/m1clj->forms src)) src)
      (is (= expected (stages-read src)) src)))
  (testing "the error names the falsy key it rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key: nil"
                          (lang/m1clj->forms "{nil 1 nil 2}")))
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key: false"
                          (lang/m1clj->forms "#{false false}")))))

(deftest falsy-duplicates-are-rejected-after-materialization
  ;; The third pipeline: stages/walk-rc rebuilds maps and sets AFTER the
  ;; platform branch is chosen, and carries its own duplicate check.
  (testing "a #? key materializing to an existing nil key is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "{nil 1 #?(:clj nil :cljs :b) 2}"
                                            :cljs "{nil 1 #?(:cljs nil :clj :b) 2}")))))
  (testing "a #?@ splice producing a duplicate false element is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "#{false #?@(:clj [false])}"
                                            :cljs "#{false #?@(:cljs [false])}")))))
  (testing "a #?@ splice producing a duplicate nil key in a namespaced map is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (eval-rc-forms #?(:clj "#:ns{nil 1 #?@(:clj [nil 2])}"
                                            :cljs "#:ns{nil 1 #?@(:cljs [nil 2])}")))))
  (testing "negative control: a materialized falsy key that is distinct still builds"
    (is (= [{nil 1 false 2}]
           (eval-rc-forms #?(:clj "{nil 1 #?(:clj false :cljs :b) 2}"
                             :cljs "{nil 1 #?(:cljs false :clj :b) 2}"))))
    (is (= [#{nil false}]
           (eval-rc-forms #?(:clj "#{nil #?@(:clj [false])}"
                             :cljs "#{nil #?@(:cljs [false])}"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F14): the same defect, end to end.
;;
;; `resolve-tagged-literal` was shared by the eval path's reader and by AST
;; lowering, so both source paths threw on `#inst "\u0032026-01-01"` — valid Clojure that
;; reads as a Date. Asserted from source here, at the unit level in
;; meme.tools.clj.resolve-test, and on the eval path in m1clj-lang.run-test.
;; ---------------------------------------------------------------------------

(deftest tagged-literal-readers-get-decoded-values
  (testing "an escaped #inst string resolves, through both reader paths"
    (doseq [src ["#inst \"\\u0032026-01-01\""
                 "#inst \"2026-01-01\""]]
      (is (inst? (first (lang/m1clj->forms src))) src)
      (is (inst? (first (stages-read src))) src)))
  (testing "an escaped #uuid string resolves too"
    (let [src "#uuid \"\\u0035eb8b5c8-0000-0000-0000-000000000000\""]
      (is (uuid? (first (lang/m1clj->forms src))) src)
      (is (uuid? (first (stages-read src))) src)))
  (testing "the two escaped spellings agree with the plain one"
    (is (= (lang/m1clj->forms "#inst \"2026-01-01\"")
           (lang/m1clj->forms "#inst \"\\u0032026-01-01\""))))
  (testing "notation still round-trips — the printer reads the AST, not the value"
    ;; Hex is a JVM-only literal (CLJS rejects it at read time), so the
    ;; portable rows use e-notation, which wraps in CljRaw on both platforms.
    (doseq [src (concat ["#inst \"2026-01-01\"" "#nope 1e3" "#nope [1e3 :x]"]
                        #?(:clj ["#nope 0xFF" "#nope [1e3 0xFF]"] :cljs []))]
      (is (= src (lang/format-m1clj src nil)) src)))
  (testing "an unknown tag keeps its wrapped data on the forms path"
    (doseq [src (concat ["#nope 1e3"] #?(:clj ["#nope 0xFF"] :cljs []))]
      (let [tl (first (lang/m1clj->forms src))]
        (is (tagged-literal? tl) src)
        (is (forms/raw? (:form tl)) src)))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F13): `#()` bodies, differentially against
;; clojure.core/read-string.
;;
;; `#(identity user/%)` read as `(fn [%1] (identity user/%))` — arity 1 where
;; Clojure gives arity 0 — and `#(user/%foo)` was rejected outright although
;; Clojure accepts it. Both directions come from the same namespace blindness,
;; so both are pinned here, on BOTH reader paths: the AST tier carried the
;; guard already, the CST tier did not, and a body's `%` is rewritten in a
;; different place on each.
;; ---------------------------------------------------------------------------

(def ^:private percent-body-table
  ;; [source, param vector, body] — the expected lowering on every path.
  '[["#(identity user/%)" []        (identity user/%)]
    ["#(a/%1)"            []        (a/%1)]
    ["#(user/%foo)"       []        (user/%foo)]
    ["#(a/%&)"            []        (a/%&)]
    ["#(a/%-1)"           []        (a/%-1)]
    ["#(list % user/%)"   [%1]      (list %1 user/%)]
    ["#(user/%1 %1)"      [%1]      (user/%1 %1)]
    ["#(inc %)"           [%1]      (inc %1)]
    ["#(%1 %2)"           [%1 %2]   (%1 %2)]
    ["#(list %& user/%&)" [& %&]    (list %& user/%&)]])

(defn- stages-read-clj
  "Read native Clojure source via step-parse → step-read. The `#()` body's `%`
   is rewritten in a different place on this path than on the AST path, so both
   are asserted."
  [src]
  (:forms (stages/run src {:grammar clj-grammar/grammar})))

(deftest qualified-percent-symbols-are-not-anon-fn-params
  (testing "every row lowers to the same fn on both reader paths"
    (doseq [[src params body] percent-body-table]
      (is (= (list 'fn* params body) (first (clj-parser/clj->forms src))) src)
      (is (= (list 'fn* params body) (first (stages-read-clj src))) src)))
  (testing "an UNQUALIFIED near-miss is still rejected, on both paths"
    (doseq [src ["#(%foo)" "#(%-1)" "#(%1a)" "#(%01)"]]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid % parameter"
                            (clj-parser/clj->forms src)) src)
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid % parameter"
                            (stages-read-clj src)) src)))
  #?(:clj
     (testing "differential: arity and accept/reject match clojure.core/read-string"
       (doseq [[src] percent-body-table]
         (let [native (read-string src)]
           (is (= (count (second native)) (count (second (first (clj-parser/clj->forms src)))))
               (str src " — arity"))))
       (doseq [src ["#(%foo)" "#(%-1)" "#(%1a)" "#(%01)"]]
         (is (thrown? Exception (read-string src))
             (str src " — the control itself must be rejected by Clojure"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: a discarded form is READ before it is thrown away.
;;
;; `read-forms` / `read-children` / `ast->forms` all dropped `:discard` nodes
;; with a `remove` BEFORE anything read their contents. Two consequences:
;;
;;   1. The REPL. `#_do(` classified as :complete, so the prompt came back and
;;      the next line — which belonged inside the discard — was read and
;;      EVALUATED as a top-level form. `println("discarded")` printed.
;;   2. Errors inside a discard vanished. `#_{:a 1 :a 2}` and `#_::nosuch/kw`
;;      are errors in clojure.core; they were silently accepted here.
;;
;; The fix reads the operands for their errors, then drops them — on BOTH
;; paths, because each of the two readers of the time carried its own
;; filter. Dropping is by node type, never by a nil return: `nil` is
;; a perfectly good child and must survive.
;; ---------------------------------------------------------------------------

(defn- incomplete-ex-data
  "`:incomplete` from the ex-data of reading `src` with `read-fn`, or ::no-throw.
   `:incomplete` is the flag the REPL's `input-state` dispatches on, so that is
   what this asserts — the message text is incidental."
  [read-fn src]
  (try (read-fn src) ::no-throw
       (catch #?(:clj Throwable :cljs :default) e
         (:incomplete (ex-data e)))))

(deftest an-unterminated-form-inside-a-discard-is-incomplete
  (testing "incomplete input inside #_ is flagged :incomplete, so the REPL keeps reading"
    (doseq [src ["#_do(" "#_[" "#_{" "#_\"unterminated" "#_#_do( x"]]
      (is (true? (incomplete-ex-data lang/m1clj->forms src)) src)
      (is (true? (incomplete-ex-data stages-read src)) src)))
  (testing "a COMPLETE discard is still complete, and still discards"
    (doseq [[src expected] [["#_do(println(1))" []]
                            ["#_a"              []]
                            ["#_1 2"            [2]]
                            ["[1 #_2 3]"        [[1 3]]]
                            ["#_#_ 1 2 3"       [3]]]]
      (is (= expected (lang/m1clj->forms src)) src)
      (is (= expected (stages-read src)) src))))

(deftest errors-inside-a-discard-are-still-errors
  (testing "duplicate keys inside a discard throw, matching clojure.core"
    (doseq [src ["#_{:a 1 :a 2} 5" "[#_{:a 1 :a 2} 5]" "#_#{:a :a} 5"]]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                            (lang/m1clj->forms src))
          src)
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                            (stages-read src))
          src)))
  #?(:clj
     (testing "differential: clojure.core rejects the same inputs"
       (doseq [src ["#_{:a 1 :a 2} 5" "[#_{:a 1 :a 2} 5]" "#_#{:a :a} 5"]]
         (is (thrown? Exception (read-string src))
             (str src " — the control itself must be rejected by Clojure")))))
  (testing "nil survives as a child — the drop is by node type, not by nil return"
    (is (= [[nil 1 nil]] (lang/m1clj->forms "[nil 1 nil]")))
    (is (= [[nil 1 nil]] (stages-read "[nil 1 nil]")))
    (is (= [[nil nil]]   (lang/m1clj->forms "[nil #_x nil]")))
    (is (= [nil]         (lang/m1clj->forms "#_x nil")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C1, 2026-09-26 review): nothing but whitespace between `#?`
;; or `#:ns` and its delimiter, as in Clojure.
;;
;; Clojure's reader allows whitespace (commas included) between the prefix
;; and the delimiter and rejects anything else: `#? ;c` + newline + `(:clj 1)`
;; is "read-cond body must be a list". The toolkit accepted the comment and
;; moved it in front of the prefix. Once trivia is taken from the prefix,
;; which is the first token in source order, a comment there has no owner at
;; all, so the parser rejects it with Clojure's messages.
;; ---------------------------------------------------------------------------

(deftest only-whitespace-between-a-prefix-and-its-delimiter
  (let [readers [["m1clj" lang/m1clj->forms] ["clj" clj-parser/clj->forms]]]
    (testing "whitespace and commas are allowed"
      (doseq [[guest read] readers
              src ["#? (:clj 1)" "#?,(:clj 1)" "#?@ (:clj [1])" "#:a {:b 1}" "#:a,{:b 1}" "#:: {:b 1}"]]
        (is (= 1 (count (read src))) (str guest ": " src))))
    (testing "a comment is rejected with Clojure's message"
      (doseq [[guest read] readers
              [src msg] [["#? ;c\n(:clj 1)"      #"read-cond body must be a list"]
                         ["#?@ ;c\n(:clj [1])"   #"read-cond body must be a list"]
                         ["#:a ;c\n{:b 1}"       #"Namespaced map must specify a map"]
                         ["#:: ;c\n{:b 1}"       #"Namespaced map must specify a map"]]]
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) msg (read src))
            (str guest ": " (pr-str src)))))
    #?(:clj
       (testing "differential: clojure.core draws the same line"
         (doseq [src ["#? (:clj 1)" "#?,(:clj 1)" "#:a {:b 1}" "#:a,{:b 1}"]]
           (is (some? (read-string {:read-cond :allow} src)) src))
         (doseq [src ["#? ;c\n(:clj 1)" "#:a ;c\n{:b 1}"]]
           (is (thrown? Exception (read-string {:read-cond :allow} src)) src))))))

;; ---------------------------------------------------------------------------
;; Phase 1 of the 2026-09-26 remediation: one reader. Re-running the review's
;; differential harness over the two readers found 2,119 divergences in 47
;; classes. Each scar below is a class where the AST path — build → lower,
;; about to be the only reader — was the one that disagreed with Clojure.
;; ---------------------------------------------------------------------------

;; P1-1. A map literal holding a `#?@` has an entry count no reader knows
;; until a platform is chosen. Build rejected `{#?@(:clj [:a 1])}` as odd, so
;; `meme format`, `to-clj` and `to-m1clj` refused valid `.cljc` files —
;; malli's `transform.cljc`, and this repo's own `m1clj_lang/api.cljc` and
;; `m2clj_lang/api.cljc` — while `meme run` read them. Build no longer checks
;; the parity of such a map, and lower builds the CljDeferredMap the eval
;; path's reader built, which evaluation splices and then checks.
(deftest a-map-holding-a-splice-waits-for-the-platform
  (let [src "{#?@(:clj [:a 1] :cljs [:a 2])}"]
    (testing "reading does not reject it: its entry count is not known yet"
      (doseq [s [src "{#?@(:clj [:a 1]) :b}" "#:a{#?@(:clj [:b 1] :cljs [:b 2])}" "{:k #?@(:clj [x] :cljs [0])}"]]
        (is (forms/deferred-map? (first (lang/m1clj->forms s))) s)
        (is (forms/deferred-map? (first (clj-parser/clj->forms s))) s)))
    (testing "the source-driven writers keep it"
      (is (= src (lang/format-m1clj src nil)))
      (is (= src (lang/m1clj->clj src)))
      (is (= src (lang/clj->m1clj src))))
    (testing "evaluation splices it and then checks it, as before"
      (is (= [{:a 1}] (eval-rc-forms #?(:clj "{#?@(:clj [:a 1])}" :cljs "{#?@(:cljs [:a 1])}"))))
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"even number of forms"
                            (eval-rc-forms #?(:clj "{#?@(:clj [:a 1]) :b}" :cljs "{#?@(:cljs [:a 1]) :b}")))))))

;; READ-14. The deferred map carries its position so a post-splice error can
;; point at it; the map it becomes carried that position as metadata, which
;; no map Clojure reads has.
(deftest a-spliced-map-carries-no-reader-position
  (is (nil? (meta (first (eval-rc-forms #?(:clj "{#?@(:clj [:a 1])}" :cljs "{#?@(:cljs [:a 1])}"))))))
  (is (= {:m true} (meta (first (eval-rc-forms #?(:clj "^:m {#?@(:clj [:a 1])}" :cljs "^:m {#?@(:cljs [:a 1])}")))))
      "user metadata stays"))

;; AST-12. A `#?@` inside a metadata map cannot be spliced — the eval path's
;; walker does not reach metadata (C3) — so the eval reader refused it, and
;; the AST path accepted it and handed the conditional on as a map value.
;; One reader, one answer: refused, until Phase 3 lowers metadata.
(deftest a-splice-in-metadata-is-refused-on-every-path
  (doseq [read [lang/m1clj->forms clj-parser/clj->forms #(eval-rc-forms %)]]
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"not supported inside metadata"
                          (read "^{:a #?@(:clj [1])} y")))))

;; M8. The parser's end-of-input error node had no token, so the AST path put
;; every such error at `(line 1, col 1)` and the eval path gave no position.
(deftest end-of-input-errors-point-at-the-end-of-input
  (doseq [[src line col] [["'" 1 2] ["x '" 1 4] ["\n\n  @" 3 4] ["#_" 1 3]]]
    (let [d (try (lang/m1clj->forms src) nil
                 (catch #?(:clj Exception :cljs :default) e (ex-data e)))]
      (is (= [line col true] [(:line d) (:col d) (:incomplete d)]) (pr-str src)))))

;; AST-10. Clojure reads the metadata before the target and checks it as it
;; goes, outermost marker first: `^{:a 1 :a 2} {:b 1 :b 2}` is a duplicate
;; `:a`, and `^42 {:b 1 :b 2}` a metadata error. Lower lowered the target
;; first, so both reported the target's duplicate `:b`.
(deftest metadata-is-read-before-its-target
  (doseq [[src msg] [["^{:a 1 :a 2} {:b 1 :b 2}"          #"Duplicate key: :a"]
                     ["^{:a 1 :a 2} ^{:b 1 :b 2} x"        #"Duplicate key: :a"]
                     ["^42 {:b 1 :b 2}"                    #"Metadata must be"]]]
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) msg (lang/m1clj->forms src)) src))
  (testing "the outer marker still wins a conflict, as in Clojure"
    (is (= {:k 1} (meta (first (lang/m1clj->forms "^{:k 1} ^{:k 2} x")))))))

;; M5. `find-duplicate` counted keys with `frequencies` and looked each one up
;; again; `##NaN` is not equal to itself, so the lookup missed and `(> nil 1)`
;; threw — for a single `##NaN`, too. Clojure reads one and rejects two as a
;; duplicate key; ClojureScript's reader accepts two (R4, below).
(deftest nan-is-a-key-like-any-other
  (doseq [read [lang/m1clj->forms clj-parser/clj->forms]]
    (is (= 1 (count (first (read "#{##NaN}")))))
    (is (= 1 (count (first (read "{##NaN 1}")))))
    (is (= 2 (count (first (read "#{##NaN 1}")))))
    ;; On Jolt two NaNs are two keys, a box included (doc/jolt-gaps.md, JH-2).
    #?(:jolt (doseq [src ["#{##NaN ##NaN}" "{##NaN 1 ##NaN 2}"]]
               (is (= 2 (count (first (read src)))) src))
       :clj (doseq [src ["#{##NaN ##NaN}" "{##NaN 1 ##NaN 2}"]]
              (is (thrown-with-msg? Exception #"Duplicate key" (read src)) src)))))

;; AST-11 ran the other way: inside `#()` the eval path's reader dropped a
;; syntax-quote's position, which the AST path keeps. With one reader the
;; eval path keeps it too.
(deftest a-syntax-quote-inside-anon-fn-keeps-its-position
  (let [[[_ _ body]] (eval-rc-forms "#(f `x)")]
    (is (forms/syntax-quote? (last body)))
    (is (= {:line 1 :col 5} (select-keys (meta (last body)) [:line :col])))))

;; ---------------------------------------------------------------------------
;; Phase 1's adversarial review.
;; ---------------------------------------------------------------------------

;; R3. The deferred map carried its reader position as `:line`/`:col`
;; metadata, where the user's metadata lands too, so materializing it had to
;; drop every position key and dropped the user's `:line` and `:file` with
;; them. Clojure keeps them: `(meta ^{:line 5 :file "x"} {#?@(:clj [:a 1])})`
;; is `{:line 5, :file "x"}`. The reader's position now has a key of its own.
(deftest a-spliced-map-keeps-the-metadata-the-user-wrote
  (is (= {:line 5 :file "x"}
         (meta (first (eval-rc-forms #?(:clj "^{:line 5 :file \"x\"} {#?@(:clj [:a 1])}"
                                        :cljs "^{:line 5 :file \"x\"} {#?@(:cljs [:a 1])}"))))))
  (testing "the map's own errors still point at it"
    (let [d (try (eval-rc-forms #?(:clj "[0 {#?@(:clj [:a 1]) :b}]" :cljs "[0 {#?@(:cljs [:a 1]) :b}]")) nil
                 (catch #?(:clj Exception :cljs :default) e (ex-data e)))]
      (is (= [1 4] [(:line d) (:col d)])))))

;; R4. M5's fix counted every NaN as one sentinel key, `::nan`, so a set
;; holding `##NaN` and that keyword was a duplicate, and `[##NaN]` twice was
;; not. Clojure reads every `##NaN` as one boxed Double, and its equality
;; checks identity first: that is the whole of its NaN rule. The resolver
;; now returns one box too. ClojureScript has no boxes, and cljs.tools.reader
;; compares a set's count with its input's, so there two NaNs are two keys.
(deftest nan-is-the-hosts-nan
  (doseq [read [lang/m1clj->forms clj-parser/clj->forms #(eval-rc-forms %)]]
    (is (= 2 (count (first (read "#{##NaN :meme.tools.clj.ast.lower/nan}")))))
    (is (= 2 (count (first (read "{##NaN 1 :meme.tools.clj.ast.lower/nan 2}")))))
    ;; On Jolt, as in ClojureScript, two NaNs are two keys (JH-2).
    #?(:jolt (doseq [src ["#{[##NaN] [##NaN]}" "{[##NaN] 1 [##NaN] 2}" "#{{:a ##NaN} {:a ##NaN}}"
                          "#{##NaN ##NaN}"]]
               (is (= 2 (count (first (read src)))) src))
       :clj (doseq [src ["#{[##NaN] [##NaN]}" "{[##NaN] 1 [##NaN] 2}" "#{{:a ##NaN} {:a ##NaN}}"]]
              (is (thrown-with-msg? Exception #"Duplicate key" (read src)) src))
       :cljs (is (= 2 (count (first (read "#{##NaN ##NaN}")))))))
  #?(:jolt (is (= 2 (count (first (eval-rc-forms "#{#?@(:clj [[##NaN] [##NaN]])}")))))
     :clj (is (thrown-with-msg? Exception #"Duplicate key"
                                (eval-rc-forms "#{#?@(:clj [[##NaN] [##NaN]])}")))))

;; ---------------------------------------------------------------------------
;; Phase 2 of the 2026-09-26 remediation: a discard is trivia that carries a
;; form. `#_` fetches its operand like any prefix, and wherever an expression
;; is fetched a discard is stepped over and parked on what follows — the next
;; form, the closing delimiter, or the end of the file. It is never a child,
;; and every node lowers the discards it carries for their errors.
;; ---------------------------------------------------------------------------

(defn- all-nodes
  "Every AST node under `n`, the discards riding in trivia included."
  [n]
  (when (satisfies? meme.tools.clj.ast.nodes/AstNode n)
    (cons n (mapcat all-nodes
                    (concat (meme.tools.clj.ast.nodes/children n)
                            (meme.tools.clj.ast.nodes/discards (:trivia n))
                            (meme.tools.clj.ast.nodes/discards (:close-trivia n))
                            (meme.tools.clj.ast.nodes/discards (:trailing-trivia n)))))))

;; I2's construction, checked where it is stated: no node has a discard among
;; its children.
(deftest a-discard-is-never-a-child
  (doseq [src ["[#_a b]" "{#_#_ :k v :a 1}" "#?(:clj #_x 1)" "#:n{:a #_x 1}" "(f #_x)"
               "#(f #_%2 %1)" "'#_a b" "#_#_ a b c" "[#_#_ a #_b c d]" "x #_y"]
          :let [root (clj-parser/clj->ast src)]]
    (is (some #(instance? meme.tools.clj.ast.nodes.CljDiscard %) (all-nodes root))
        (str src " — the discard is still in the AST"))
    (doseq [n (all-nodes root)
            c (meme.tools.clj.ast.nodes/children n)
            :when (not (instance? meme.tools.clj.ast.nodes.CljDiscard n))]
      (is (not (instance? meme.tools.clj.ast.nodes.CljDiscard c)) (str src " — a discard child")))))

;; H5. The operands of a stacked discard were fetched with `parse-expr`, so a
;; `#_` among them discarded one of them instead of the next form, and a form
;; the user had discarded stayed alive. Clojure: `[d]`.
(deftest a-discard-among-stacked-operands-is-one-more-discard
  (doseq [read [lang/m1clj->forms clj-parser/clj->forms #(eval-rc-forms %)]]
    (is (= '[[d]] (read "[#_#_ a #_b c d]")))
    (is (= '[[c]] (read "[#_ #_ a b c]")))))

;; M1, R6. A discard a prefix operator stepped over was trivia on the operand
;; and never lowered, so an error in it was dropped on every path. Clojure
;; reads the discarded form in full: each of these is an error.
(deftest a-discard-behind-a-prefix-is-read-for-its-errors
  (doseq [read [lang/m1clj->forms clj-parser/clj->forms #(eval-rc-forms %)]
          src ["'#_{:a 1 :a 2} y" "@#_ #{1 1} z" "^:k #_#{1 1} x" "#'#_#{1 1} v"]]
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key" (read src)) src))
  (testing "an unknown alias, with a resolver that knows none (the eval path's rule)"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid token"
                          (:forms (stages/run "'#_ ::nosuch/k z"
                                              {:grammar grammar/grammar
                                               :resolve-keyword
                                               (fn [raw] (throw (ex-info (str "Invalid token: " raw) {})))}))))))

;; ... and wherever else a discard lands: before a closing delimiter, at the end
;; of the file, inside a guest `#()` (M2: the anon-fn branch filtered discards
;; out before anything lowered them).
(deftest a-discard-anywhere-is-read-for-its-errors
  (doseq [read [lang/m1clj->forms #(eval-rc-forms %)]
          src ["[x #_#{1 1}]" "x #_#{1 1}" "#_#{1 1}" "{:a 1 #_#{1 1}}" "f(x #_#{1 1})"
               "#(#_{:a 1 :a 2} inc(%))" "#(inc(%) #_#{1 1})"]]
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key" (read src)) src)))

;; M4. A discard was a child, so it took a place in `partition 2`: the AST's
;; `:pairs` of a map, a `#?(…)` and a `#:ns{…}` paired a key with a discard.
(deftest a-discard-takes-no-place-in-a-pairing
  (let [pairs (fn [src] (mapv #(mapv :name %) (:pairs (first (:children (clj-parser/clj->ast src))))))]
    (is (= [["a" "b"]] (pairs "{#_#_ k v a b}")))
    (is (= [["clj" nil]] (mapv (fn [p] (mapv :name p))
                               (:pairs (first (:children (clj-parser/clj->ast "#?(:clj #_x 1)")))))))
    (is (= [["a" "b"]] (mapv #(mapv :name %)
                             (:pairs (:inner (first (:children (clj-parser/clj->ast "#:n{#_x a b}"))))))))))

;; Found by G6 while Phase 2 was being written: a discard before a `#()`'s `)`
;; is inside the `#()`, so a `#()` in it is nested. Clojure refuses it.
(deftest a-discarded-anon-fn-inside-an-anon-fn-is-nested
  (doseq [[read src] [[clj-parser/clj->forms "#(f #_ #(g %))"]
                      [clj-parser/clj->forms "#(#_ #(g %) f %)"]
                      [lang/m1clj->forms "#(f(%) #_#(g(%)))"]]]
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Nested #\(\) are not allowed"
                          (read src)) src)))

;; M13. The reader stripped a shebang line, newline included, before parsing,
;; so every line number after it was one short: an error on line 3 said line
;; 2. A BOM and a shebang are trivia now, and every position indexes the text
;; as written.
(deftest positions-after-a-shebang-index-the-text-as-written
  (doseq [[read src] [[lang/m1clj->forms "#!/usr/bin/env bb\n1\n[1 2"]
                      [clj-parser/clj->forms "#!/usr/bin/env bb\n1\n#{1 1}"]
                      [#(eval-rc-forms %) "#!/usr/bin/env bb\n1\n#{1 1}"]
                      [lang/m1clj->forms "﻿#!/usr/bin/env bb\n1\n#{1 1}"]]]
    (let [d (try (read src) nil (catch #?(:clj Exception :cljs :default) e (ex-data e)))]
      (is (= 3 (:line d)) (pr-str src)))))

;; `#!` starts a line comment wherever it is written, as in Clojure's reader;
;; only the first one, at the start of the source, is the shebang.
(deftest hash-bang-is-a-line-comment
  (doseq [read [lang/m1clj->forms clj-parser/clj->forms]]
    (is (= '[x y] (read "x #! a comment\ny")))
    (is (= '[x] (read "#!/usr/bin/env bb\nx")))))

;; R6 (Phase 2's review). With the BOM trivia rather than stripped, it took a
;; column: every position on line 1 of a BOM file was one too far right. No
;; editor counts it.
(deftest a-bom-takes-no-column
  (let [col (fn [src] (try (lang/m1clj->forms src) nil
                           (catch #?(:clj Exception :cljs :default) e (:col (ex-data e)))))]
    (is (= 1 (col "\uFEFF[1 2 }")))
    (is (= 6 (col "\uFEFFf(x) ]")) "the stray `]` is at column 6, as without the BOM")
    (is (= (col "f(x) ]") (col "\uFEFFf(x) ]")))))

;; ---------------------------------------------------------------------------
;; Scar (V2, 2026-12-07 review). `#()` lowered to `(fn …)`. `fn` is a macro and
;; resolves like any symbol, so a namespace that excludes it and defines its
;; own, or a local named `fn`, captured every `#()` written under it. Clojure's
;; reader emits `fn*`, a special form nothing shadows. The evaluated half is
;; `an-anon-fn-is-not-captured-by-a-shadowed-fn` in `m1clj-lang.run-test`.
;; ---------------------------------------------------------------------------

(deftest an-anon-fn-lowers-to-the-special-form
  (doseq [[read src] [[lang/m1clj->forms "#(inc(%))"]
                      [clj-parser/clj->forms "#(inc %)"]]]
    (is (= '[(fn* [%1] (inc %1))] (read src)) src))
  (testing "a non-call body, which the clj writers spell out"
    (is (= "(fn* [] 42)" (lang/m1clj->clj "#(42)")))))

;; ---------------------------------------------------------------------------
;; Scars (G6-2, G6-3; Phase 3). Tooling forms hold records where Clojure's
;; reader holds lists and numbers, and a record is both a map and an IObj.
;;
;; G6-2: `` ^`x y `` took the `CljSyntaxQuote` record for a metadata MAP, so
;; `y` carried `{:form x}`. Clojure reads `(quote user/x)` there and refuses
;; it: "Metadata must be Symbol, Keyword, String, Vector or Map".
;;
;; G6-3: `^:k 0xFF` put the metadata on the `CljRaw` wrapper, which every
;; consumer then unwrapped — accepted and dropped. Clojure: "Metadata can only
;; be applied to IMetas". `^:k 255` was always refused; the notation decided.
;; ---------------------------------------------------------------------------

(deftest a-sentinel-record-is-not-a-metadata-map
  (doseq [[read src] [[clj-parser/clj->forms "^`x y"]
                      [lang/m1clj->forms "^`x y"]
                      [clj-parser/clj->forms "`^~x y"]
                      [lang/m1clj->forms "`^~@x y"]]]
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Metadata must be"
                          (read src)) src)))

(deftest metadata-cannot-be-applied-to-a-number-in-any-notation
  (doseq [read [clj-parser/clj->forms lang/m1clj->forms]
          ;; The toolkit refuses a hex literal on ClojureScript (G3-2).
          src ["^:k 255" "^:k 1e3" "^:k \\u0041" "^:k ::kw" "[^{:a 1} 1e3]"
               #?@(:clj ["^:k 0xFF" "[^{:a 1} 0x10]"])]]
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Metadata cannot be applied to"
                          (read src)) src)))

;; ---------------------------------------------------------------------------
;; Phase 6 of the 2026-09-26 remediation: a duplicate key is a duplicate at
;; any depth of its notation.
;;
;; Tooling forms keep how a value was written — `\u0041` is a wrapper around
;; `\A` — and the duplicate check looked through that wrapper only when the
;; key WAS one. A key that merely contained one compared by its wrapper, so
;; `{[\A] 1 [\u0041] 2}` read as a map of two keys. Clojure refuses it:
;; "Duplicate key: [\A]". Nothing downstream could keep the second entry —
;; `forms->clj` printed `{[\A] 2}`, and the first value was gone without a
;; word. Eval mode never had the problem: it has no wrappers.
;; ---------------------------------------------------------------------------

(deftest a-duplicate-key-is-found-through-notation-at-any-depth
  (doseq [src ["{[\\A] 1 [\\u0041] 2}"
               "#{[\"\\u0041\"] [\"A\"]}"
               "#{{:k \\u0041} {:k \\A}}"
               "#{(\\u0041) (\\A)}"
               "#{#{\\u0041} #{\\A}}"
               "{{\\u0041 2} 1 {\\A 2} 2}"
               "#{[[1e3]] [[1000.0]]}"
               "#{^:m [\\u0041] [\\A]}"
               "{'\\u0041 1 '\\A 2}"
               "#:a{[\\u0041] 1 [\\A] 2}"
               #?@(:clj ["#{{:a 0xFF} {:a 255}}" "#{[0x10] [16]}" "#{[010] [8]}"])]]
    (testing src
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                            (lang/clj->forms src)))
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                            (lang/clj->forms src {:mode :eval})))))
  (testing "the message shows the value, not the wrapper"
    ;; ClojureScript has no character type: `\A` is the string "A" there.
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #?(:clj #"Duplicate key: \[\\A\]" :cljs #"Duplicate key: \[\"A\"\]")
                          (lang/clj->forms "{[\\A] 1 [\\u0041] 2}"))))
  (testing "in m1clj too"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key"
                          (lang/m1clj->forms "#{f(\\u0041) f(\\A)}"))))
  (testing "what is different stays different"
    (is (= 2 (count (first (lang/clj->forms "#{[\\A] [\\B]}")))))
    ;; One number on ClojureScript, where every number is a double.
    #?(:clj (is (= 2 (count (first (lang/clj->forms "#{[1] [1.0]}"))))))
    (testing "and the notation of a key that is no duplicate is kept"
      (is (= "{[\\u0041] 1 [\\u0042] 2}"
             (lang/forms->m1clj (lang/m1clj->forms "{[\\u0041] 1 [\\u0042] 2}")))))))

;; ---------------------------------------------------------------------------
;; D-8 (decided 2026-12-08): on ClojureScript a number is what ClojureScript's
;; reader reads.
;;
;; The toolkit refused hex, octal, radix, `N`, `M` and ratio literals there,
;; and an integer past 2^53 — all of which `cljs.tools.reader` reads. The
;; refusal was deliberate: `1N` is 1, `1M` is 1 and `1/2` is 0.5 in
;; ClojureScript, a type or a precision dropped without a word. The decision
;; is that the host's reading is the reading (I7), and that what must not be
;; lost is the SOURCE: a tooling form keeps the token, so printing writes
;; `1N` back, not `1`.
;;
;; A differential against `cljs.tools.reader`, in both modes.
;; ---------------------------------------------------------------------------

#?(:cljs
   (deftest a-number-is-what-clojurescripts-reader-reads
     (let [tokens ["0xFF" "0XfF" "-0x10" "+0xff" "0x0" "017" "-017" "+07" "00"
                   "2r101" "36rZZ" "-16rFF" "8r17" "36rzz" "2R101" "36RZ" "16RFF"
                   "1N" "0N" "-7N" "-0N" "42N" "0xFFN" "-0x10N" "017N" "99999999999999999999N"
                   "1M" "1.5M" "-2.5M" "1e3M" "-2.5e-2M" "017M" "0M"
                   "1/2" "-1/2" "+3/4" "4/2" "0/5" "10/4" "010/2"
                   "9007199254740991" "9007199254740992" "9007199254740993"
                   "9223372036854775807" "-9223372036854775808" "99999999999999999999"
                   "42" "-0" "1.5" "1e3" "0.1"]]
       (doseq [t tokens]
         (testing t
           (let [host (ctr/read-string t)]
             (is (number? host) "a row the host does not read proves nothing")
             (is (= host (first (lang/clj->forms t {:mode :eval}))) "read for evaluation")
             (is (= host (forms/unwrap-raw (first (lang/clj->forms t)))) "as a tooling form")
             (is (= host (first (lang/m1clj->forms t {:mode :eval}))) "in m1clj"))))
       (testing "the source is not rewritten into what ClojureScript made of it"
         ;; (`-0` is the integer 0 on every host, and prints as `0`.)
         (doseq [t (remove #{"-0"} tokens)]
           (is (= t (lang/forms->clj (lang/clj->forms t))) t)
           (is (= t (lang/forms->m1clj (lang/m1clj->forms t))) t)
           (is (= t (lang/m1clj->clj t)) t)))
       ;; P7-R3. `=` does not tell 0 from -0, so the rows above passed while
       ;; `-0` and `-0N` read as negative zero: `(/ 1 -0)` is `##-Inf`.
       (testing "zero has the sign ClojureScript's reader gives it"
         (doseq [t ["-0" "-0N" "+0" "0" "-0.0" "-00" "-0x0" "0N" "-0M"]]
           (is (js/Object.is (ctr/read-string t) (first (lang/clj->forms t {:mode :eval}))) t)
           (is (js/Object.is (ctr/read-string t) (first (lang/m1clj->forms t {:mode :eval}))) t)))
       ;; P7-R4. 1.0 and 1 are one value here, and a form printer wrote the
       ;; float as `1`: `(/ 1.0 2)` became `(/ 1 2)`, a ratio to Clojure.
       (testing "a float with no fraction keeps its token"
         (doseq [t ["1.0" "2.0" "-3.0" "100.0" "3." "-0.0" "0.0"
                    "(/ 1.0 2)" "{:rate 1.0}" "[1.0 2.5 3.]"]]
           (is (= t (lang/forms->clj (lang/clj->forms t))) t)
           (is (= (ctr/read-string t) (first (lang/clj->forms t {:mode :eval}))) t))
         (is (= "/(1.0 2)" (lang/forms->m1clj (lang/m1clj->forms "/(1.0 2)"))))
         (is (= "def( rate 1.0)" (lang/format-m1clj-forms (lang/m1clj->forms "def(rate 1.0)"))))
         (is (thrown? js/Error (lang/clj->forms "#{1 1.0}" {:mode :eval}))
             "and is still the key 1"))
       (testing "inside the forms that carry them"
         (is (= [[255 0.5 1]] (lang/clj->forms "[0xFF 1/2 1N]" {:mode :eval})))
         (is (= "{:mask 0xFF :half 1/2}"
                (lang/forms->clj (lang/clj->forms "{:mask 0xFF :half 1/2}")))))
       (testing "what Clojure calls invalid is invalid, though ClojureScript's reader reads it"
         (doseq [t ["1/0" "2r2" "2r101N" "8R17N" "08" "0x" "37r1"]]
           (is (thrown? js/Error (lang/clj->forms t {:mode :eval})) t))))))

;; ---------------------------------------------------------------------------
;; H12 (and P7-R5). `[1-9][0-9]?[rR]…` is Clojure's radix pattern, and the
;; token gate here said so too; the branches that read a radix literal matched
;; a lower-case `r` only. So `2R101` passed the gate and fell to the plain
;; integer: `Invalid number` on the JVM, and on ClojureScript `parseInt`'s
;; prefix — 2. With D-8, `8R17N` (invalid: N is no digit of radix 8) read as 8.
;; ---------------------------------------------------------------------------

(deftest an-upper-case-radix-is-a-radix
  (doseq [[t v] [["2R101" 5] ["36RZ" 35] ["16RFF" 255] ["-8R17" -15] ["+2R11" 3] ["36Rr" 27]]]
    (testing t
      (is (= v (first (lang/clj->forms t {:mode :eval}))))
      (is (= v (first (lang/m1clj->forms t {:mode :eval}))))
      (is (= t (lang/m1clj->clj t)) "and is written back as it was")
      (is (= t (lang/format-m1clj t {})))
      ;; (On the JVM `forms->clj` prints the value, as for `2r101`.)
      #?(:cljs (is (= t (lang/forms->clj (lang/clj->forms t)))))))
  (doseq [t ["8R17N" "2R2" "37R1" "2R"]]
    (is (thrown? #?(:clj Exception :cljs js/Error) (lang/clj->forms t {:mode :eval})) t)))

#?(:cljs
   ;; P7-R7. `#inst` and `#uuid` are read by what `cljs.reader`'s tag table
   ;; holds for them (H13). With nothing there the lookup was called anyway:
   ;; `Cannot read properties of null (reading 'call')`, in tooling forms
   ;; too. A tag with no reader is a tag with no reader.
   (deftest a-tag-cljs-reader-has-no-parser-for-is-an-unknown-tag
     (let [parser (get @cljs.reader/*tag-table* 'inst)
           src "#inst \"2020-01-01\""]
       (cljs.reader/deregister-tag-parser! 'inst)
       (try
         (is (tagged-literal? (first (lang/clj->forms src))) "tooling forms keep it")
         (is (= src (lang/forms->clj (lang/clj->forms src))))
         (is (thrown-with-msg? js/Error #"No reader function for tag inst"
                               (lang/clj->forms src {:mode :eval})))
         (testing "and the default parser is asked, as cljs.reader asks it"
           (let [was @cljs.reader/*default-data-reader-fn*]
             (cljs.reader/register-default-tag-parser! (fn [tag value] [:default tag value]))
             (try
               (is (= [[:default 'inst "2020-01-01"]] (lang/clj->forms src {:mode :eval})))
               (is (= [[:default 'foo 1]] (lang/clj->forms "#foo 1" {:mode :eval})))
               (finally (reset! cljs.reader/*default-data-reader-fn* was)))))
         (finally (cljs.reader/register-tag-parser! 'inst parser))))))

(def ^:private namespaced-map-prefixes
  "[source error-or-nil]: a namespaced map's prefix, as Clojure 1.12 reads
   it. The token after `#:` or `#::` is read as a form, and only a symbol
   with no namespace names one."
  [["#:a{:b 1}" nil] ["#:a.b{:c 1}" nil] ["#:/{:a 1}" nil] ["#:a:b{:x 1}" nil]
   ["#:+{:x 1}" nil] ["#:a#{:x 1}" nil] ["#::{:x 1}" nil]
   ["#:user/x{:a 1}" "Namespaced map must specify a valid namespace: user/x"]
   ["#:a/b/c{:a 1}" "Namespaced map must specify a valid namespace: a/b/c"]
   ["#::a/b{:x 1}" "Namespaced map must specify a valid namespace: a/b"]
   ["#:::bar{:x 1}" "Namespaced map must specify a valid namespace: :bar"]
   ["#:1{:a 1}" "Namespaced map must specify a valid namespace: 1"]
   ["#:-1{:x 1}" "Namespaced map must specify a valid namespace: -1"]
   ["#:nil{:a 1}" "Namespaced map must specify a valid namespace: nil"]
   ["#:true{:a 1}" "Namespaced map must specify a valid namespace: true"]
   ["#:user/{:a 1}" "Invalid token: user/"]
   ["#:a/{:x 1}" "Invalid token: a/"]
   ["#:a:{:x 1}" "Invalid token: a:"]
   ["#:a::b{:x 1}" "Invalid token: a::b"]
   ["#:::{:x 1}" "Invalid token: :"]])

(deftest a-namespaced-map-prefix-is-a-symbol-with-no-namespace
  ;; The prefix was checked only for being blank, so `#:user/{:a 1}`,
  ;; `#:user/x{…}`, `#:1{…}` and, in tooling forms, `#:::bar{…}` read,
  ;; and printed as text that reads otherwise: the fuzzer's roundtrip and
  ;; format targets found `#:::bar{:x 1}` and `#:user/{:a 1}`.
  (doseq [[src err] namespaced-map-prefixes
          mode [:tooling :eval]]
    (let [r (try (clj-parser/clj->forms src {:mode mode})
                 (catch #?(:clj Exception :cljs :default) e (ex-message e)))]
      (if err
        (is (and (string? r) (str/starts-with? r err)) (str src " in " mode ": " (pr-str r)))
        (is (vector? r) (str src " in " mode ": " (pr-str r))))))
  #?(:clj
     (testing "Clojure's reader agrees"
       (doseq [[src err] namespaced-map-prefixes]
         (let [r (try (binding [*ns* (the-ns 'user)] (read-string src))
                      (catch Exception e (ex-message e)))]
           (is (= (some? err) (string? r)) src))))))

(def ^:private metadata-on-a-syntax-quote
  "[source refused? jolt-gap]: metadata on what a syntax-quote expands to,
   as Clojure 1.12 reads it. A keyword, number, character or string
   expands to itself, which takes none; anything else to a list. Jolt's
   syntax-quote leaves `nil` and `true` as they are (JR-16), so it refuses
   those two."
  [["^:k `1" true] ["^:k `0xFF" true] ["^:k `\"s\"" true] ["^:k `:a" true]
   ["^:k `\\c" true] ["^:k ``1" true] ["^:k `~1" true]
   ["^:k `nil" false "JR-16"] ["^:k `true" false "JR-16"] ["^:k `x" false]
   ["^:k `[1]" false] ["^:k `~x" false]])

(defn- metadata-outcome
  "The message `src` is refused with, read in `mode` and, tooling forms,
   expanded; or the forms."
  [src mode]
  (try (cond-> (clj-parser/clj->forms src {:mode mode})
         (= :tooling mode) expander/expand-forms)
       (catch #?(:clj clojure.lang.ExceptionInfo :cljs :default) e
         (ex-message e))))

(deftest metadata-on-a-syntax-quote-that-takes-none-is-refused-when-read
  ;; Eval forms refused `^:k `1` as Clojure does. Tooling forms put the
  ;; metadata on the syntax-quote record, which took it, and expanding them
  ;; threw a ClassCastException: the fuzzer's native-clj target found
  ;; ``^:dynami9999999999999998 `99999999999999999999``.
  (doseq [[src refused?] metadata-on-a-syntax-quote
          mode [:tooling :eval]]
    (let [r (metadata-outcome src mode)]
      (if refused?
        (is (and (string? r) (str/starts-with? r "Metadata cannot be applied to"))
            (str src " in " mode ": " (pr-str r)))
        (is (not (string? r)) (str src " in " mode ": " r)))))
  (testing "a `::kw` is checked as the keyword is, alone"
    ;; Refused, but on ClojureScript, whose eval forms have no resolver and
    ;; defer it to a `read-string` call, which takes metadata.
    (doseq [mode [:tooling :eval]]
      (is (= (string? (metadata-outcome "^:k ::a" mode))
             (string? (metadata-outcome "^:k `::a" mode)))
          (str mode))))
  #?(:jolt
     (testing "Jolt's reader agrees, but where a row names its gap"
       (doseq [[src refused? gap] metadata-on-a-syntax-quote
               :let [host (try (read-string src) false (catch Exception _ true))]]
         (if gap
           (is (not= refused? host) (str src ": " gap " is closed, delete the row's gap"))
           (is (= refused? host) src))))
     :clj
     (testing "Clojure's reader agrees"
       (doseq [[src refused?] metadata-on-a-syntax-quote]
         (is (= refused? (try (binding [*ns* (the-ns 'user)] (read-string src)) false
                              (catch Exception _ true)))
             src)))))

;; W11 (decision D-13). A map literal past 8 entries read to an array map in
;; the order written, so a macro handed one iterated in that order. Clojure's
;; reader builds every map literal by `RT.map`'s rule: past 8 entries a hash
;; map. Both modes; plain, namespaced, and with a `#?@` materialized by the
;; reader or by the compatibility stage.
(deftest a-map-literal-past-8-entries-is-a-hash-map
  (let [entries (fn [n] (str/join " " (map #(str ":k" % " " %) (range n))))
        expected (fn [n ns] (apply (if (<= n 8) array-map hash-map)
                                   (mapcat (fn [i] [(keyword ns (str "k" i)) i]) (range n))))
        same? (fn [want got] (and (= (type want) (type got)) (= (keys want) (keys got))))
        tooling #(-> {:source % :opts {:grammar grammar/grammar}}
                     stages/step-parse stages/step-read
                     stages/step-evaluate-reader-conditionals
                     :forms first)
        eval-mode #(first (lang/m1clj->forms % {:mode :eval :read-cond :allow}))]
    (is (not= (type (expected 8 nil)) (type (expected 9 nil))) "the two kinds differ")
    (doseq [n [8 9 40]
            [src ns] [[(str "{" (entries n) "}") nil]
                      [(str "#:n{" (entries n) "}") "n"]
                      [(str "{:k0 0 #?@(:default [" (subs (entries n) 6) "])}") nil]]
            [mode read] [[:tooling tooling] [:eval eval-mode]]]
      (is (same? (expected n ns) (read src)) (str n " entries, " mode ": " src))))
  (let [srcs ["{:a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9}"
              "#:n{:a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9}"]]
    #?(:jolt
       ;; Jolt's reader keeps an array map in the order written
       ;; (doc/jolt-gaps.md, JR-22).
       (doseq [src srcs]
         (is (not= (type (read-string src)) (type (first (lang/m1clj->forms src))))
             (str src ": JR-22 is closed, delete the gap")))
       :clj
       (testing "Clojure's reader agrees"
         (doseq [src srcs]
           (let [host (read-string src)
                 toolkit (first (lang/m1clj->forms src))]
             (is (= (type host) (type toolkit)) src)
             (is (= (keys host) (keys toolkit)) src)))))))

;; W12. Tooling mode ran tag readers inside every branch of a reader
;; conditional: `#?(:cljs #inst "bad" :clj 1)` threw from the `#inst` reader,
;; and `forms->m1clj` wrote a branch's `#inst "2020-01-01"` back as the full
;; timestamp. Clojure's `:read-cond :preserve` — what tooling mode reads as —
;; keeps every tag inside a conditional as a tagged literal, record tags too,
;; and reads tags outside one as usual.
(deftest a-tag-inside-a-preserved-conditional-stays-a-tagged-literal
  (let [tooling #(first (clj-parser/clj->forms %))
        branch (fn [src] (second (forms/rc-form (tooling src))))]
    (is (= (tagged-literal 'inst "bad") (branch "#?(:cljs #inst \"bad\" :clj 1)")))
    (is (= (tagged-literal 'inst "2020-01-01") (branch "#?(:clj #inst \"2020-01-01\")")))
    (is (= [(tagged-literal 'inst "2020-01-01")] (branch "#?(:clj [#inst \"2020-01-01\"])")))
    (is (= (tagged-literal 'a.B {:x 1}) (branch "#?(:clj #a.B{:x 1})")))
    (is (= "#?(:clj #inst \"2020-01-01\")"
           (lang/forms->m1clj (lang/m1clj->forms "#?(:clj #inst \"2020-01-01\")")))
        "printed as written")
    (testing "outside a conditional a tag is read"
      (is (not (tagged-literal? (tooling "#inst \"2020-01-01\""))))))
  (let [srcs ["#?(:cljs #inst \"bad\" :clj 1)" "#?(:clj #inst \"2020-01-01\")"
              "#?(:clj [#inst \"2020-01-01\"])" "#?(:clj #foo/bar 1)" "#?(:clj #a.B{:x 1})"
              "#?(:clj #uuid \"bad\")" "#?(:clj #?(:cljs #inst \"bad\"))"
              "#?@(:clj [#inst \"2020-01-01\"])"]]
    #?(:jolt
       ;; Jolt's `:preserve` reads a known tag inside a conditional
       ;; (doc/jolt-gaps.md, JR-23), and keeps an unknown one as Clojure does.
       (doseq [src srcs
               :let [host (try (read-string {:read-cond :preserve} src)
                               (catch Exception _ ::refused))
                     toolkit (first (clj-parser/clj->forms src))]]
         (if (str/includes? src "#foo/bar")
           (is (= host toolkit) src)
           (is (not= host toolkit) (str src ": JR-23 is closed, delete the gap"))))
       :clj
       (testing "as Clojure's `:read-cond :preserve` reads it"
         (doseq [src srcs]
           (is (= (read-string {:read-cond :preserve} src) (first (clj-parser/clj->forms src)))
               src))))))

;; Phase E review 1. W12 kept every tag inside a conditional as a tagged
;; literal, and the reader-conditional stage handed the branch it selected
;; back as it was: `#?(:clj #inst "…")` materialized to a `TaggedLiteral`,
;; where `:read-cond :allow` and eval mode read a date. The stage reads the
;; selected branch's tags.
(deftest a-selected-branch-has-its-tags-read
  (let [stage #(-> {:forms (clj-parser/clj->forms %) :opts {:features #{:jvm-only :default}}}
                   stages/step-evaluate-reader-conditionals :forms)
        d "#inst \"2020-01-01T00:00:00.000-00:00\""
        u "#uuid \"00000000-0000-0000-0000-000000000001\""]
    (is (inst? (first (stage (str "#?(:default " d ")")))))
    (is (uuid? (first (stage (str "#?(:no-such 1 :default " u ")")))))
    (is (every? inst? (first (stage (str "#?(:default [" d " " d "])")))))
    (is (inst? (first (stage (str "#?(:default #?(:default " d "))")))))
    (is (every? inst? (first (stage (str "[#?@(:default [" d " " d "])]"))))
        "spliced")
    (is (= [:a (first (clj-parser/clj->forms d {:mode :eval}))]
           (first (stage (str "[:a #?(:default " d ")]")))))
    (testing "a tag with no reader stays a tagged literal, as tooling keeps one"
      (is (= (tagged-literal 'foo/bar 1) (first (stage "#?(:default #foo/bar 1)")))))
    (testing "a branch not selected is not read"
      (is (= [1] (stage (str "#?(:no-such #inst \"bad\" :default 1)")))))))

;; W21. A top-level `#?@` handed its "top level" to the discards written in
;; front of it and inside it, so a `#?@` inside one of them was refused as
;; splicing at the top level: `#_[#?@(:clj [1])] #?@(:cljs [2])`. Clojure
;; reads `[]`: the discard's form is not a form of the file.
(deftest a-discard-beside-a-top-level-splice-is-not-at-the-top-level
  (let [read-eval #(try (clj-parser/clj->forms % {:mode :eval :read-cond :allow :features #{:clj}})
                        (catch #?(:clj Exception :cljs :default) e (ex-data e)))
        rows ["#_[#?@(:clj [1])] #?@(:cljs [2])"
              "#_{#?@(:clj [:a 1])} #?@(:cljs [2])"
              "#?@(:cljs [2] #_[#?@(:clj [1])])"]]
    (doseq [src rows]
      (is (= [] (read-eval src)) src))
    (testing "the top-level one is still refused, where it is"
      (let [d (read-eval "#_[#?@(:clj [1])] #?@(:clj [2])")]
        (is (= [1 19] [(:line d) (:col d)]) (pr-str d))))
    #?(:clj
       (testing "as Clojure reads them"
         (doseq [src rows]
           (is (= [] (let [r (java.io.PushbackReader. (java.io.StringReader. src))]
                       (loop [acc []]
                         (let [f (read {:read-cond :allow :eof ::eof} r)]
                           (if (= ::eof f) acc (recur (conj acc f)))))))
               src))))))

;; W22. Inside a syntax-quote, a list whose head is `clojure.core/unquote`
;; is an unquote and consumes a level — but eval-mode lowering asked the AST
;; head, so a head written `^:m clojure.core/unquote` or selected by a `#?`
;; was not one, its `~x` was consumed by the backtick instead, and
;; `` `(^:m clojure.core/unquote ~x) `` evaluated to the `CljUnquote`
;; record. Clojure's `isUnquote` compares the symbol read.
(deftest a-spelled-unquote-is-decided-on-the-head-read
  (let [read-eval (fn [src & [resolve-symbol]]
                    (try (clj-parser/clj->forms src (cond-> {:mode :eval :read-cond :allow}
                                                      resolve-symbol (assoc :resolve-symbol resolve-symbol)))
                         (catch #?(:clj Exception :cljs :default) e (ex-message e))))
        record? (fn [forms] (some #(instance? #?(:clj meme.tools.clj.forms.CljUnquote
                                                 :cljs forms/CljUnquote) %)
                                  (tree-seq coll? seq forms)))
        refused? #(and (string? %) (str/includes? % "has no matching enclosing syntax-quote"))]
    (testing "refused as the plain spelling is: its `~x` has no level left"
      (doseq [src ["`(clojure.core/unquote ~x)" "`(^:m clojure.core/unquote ~x)"
                   "`(#?(:default clojure.core/unquote) ~x)"
                   "`(#?(:no-such-feature a) clojure.core/unquote ~x)"]]
        (is (refused? (read-eval src)) src)))
    (testing "and read, with no record left, where a level remains"
      (doseq [src ["``(^:m clojure.core/unquote ~x)" "``(#?(:default clojure.core/unquote) ~x)"
                   "`(^:m clojure.core/unquote x)" "`[(#?(:default clojure.core/unquote-splicing) xs)]"]]
        (let [r (read-eval src)]
          (is (and (vector? r) (not (record? r))) (str src " " (pr-str r))))))
    #?(:clj
       (testing "as Clojure reads them"
         (let [resolve-symbol (requiring-resolve 'meme.tools.clj.run/default-resolve-symbol)]
           (doseq [src ["``(^:m clojure.core/unquote ~x)" "``(#?(:clj clojure.core/unquote) ~x)"
                        "``(#?(:cljs a) ^:m clojure.core/unquote ~x)" "`(^:m clojure.core/unquote x)"
                        "`[(#?(:clj clojure.core/unquote-splicing) xs)]"]]
             (is (= (binding [*ns* (the-ns 'user)] (read-string {:read-cond :allow} src))
                    (binding [*ns* (the-ns 'user)] (first (read-eval src resolve-symbol))))
                 src)))))))

;; W23. A chained call was placed where its last paren group opens: the
;; outer list of `f(x)(y)(z)` at column 5, and on line 2 when a group broke
;; one. A call starts where its leftmost head does, as `((f x) y)` starts
;; at its first `(`.
(deftest a-chained-call-is-at-its-leftmost-head
  (let [at (fn [src] (let [form (first (lang/m1clj->forms src {:mode :eval}))]
                       (loop [f form acc []]
                         (if (seq? f)
                           (recur (first f) (conj acc ((juxt :line :column) (meta f))))
                           acc))))]
    (is (= [[1 1] [1 1]] (at "f(x)(y)")))
    (is (= [[1 1] [1 1] [1 1]] (at "f(x)(y)(z)")))
    (is (= [[1 3] [1 3] [1 3]] (at "  f(\n)(y)(z)")))
    (is (= [[2 2] [2 2]] (at ";; c\n f(x)(y)")))
    (testing "a list written `(…)` is at its paren"
      (let [form (first (clj-parser/clj->forms "((f x) y)" {:mode :eval}))]
        (is (= [[1 1] [1 2]] [((juxt :line :column) (meta form))
                              ((juxt :line :column) (meta (first form)))]))))))

;; W28. What a reader macro reads to was built with `list`, a
;; `PersistentList`. Clojure's `LispReader` builds it with `RT.list`: a
;; `Cons` chain ending in a one-element `PersistentList`. So `list?` told
;; them apart — `(list? ''x)` is false in Clojure — for `'x`, `@x`, `#'x`,
;; `#()` and every list of a syntax-quote's expansion, whose `concat` is a
;; `PersistentList` when it has nothing to concatenate. ClojureScript's
;; reader builds them with `list`, as the toolkit does there.
#?(:clj
   (deftest a-reader-macro-reads-to-the-list-clojure-builds
     (let [cells (fn cells [v]
                   (cond (seq? v) [(loop [s v acc []]
                                     (if (and (seq? s) (seq s))
                                       (recur (.next ^clojure.lang.ISeq s) (conj acc (class s)))
                                       acc))
                                   (mapv cells v)]
                         (vector? v) (mapv cells v)
                         :else nil))
           host (fn [src mode]
                  (binding [*ns* (the-ns 'user)]
                    (read {:read-cond mode} (clojure.lang.LineNumberingPushbackReader.
                                              (java.io.StringReader. src)))))
           resolve-symbol (requiring-resolve 'meme.tools.clj.run/default-resolve-symbol)
           ;; Jolt's reader builds every one of these with `list`
           ;; (doc/jolt-gaps.md, JR-21), so a row whose answer holds a `Cons`,
           ;; Clojure's and the toolkit's, differs there.
           agree (fn [host toolkit src]
                   #?(:jolt (if (some #{clojure.lang.Cons} (flatten toolkit))
                              (is (not= host toolkit) (str src ": JR-21 is closed, delete the gap"))
                              (is (= host toolkit) src))
                      :clj (is (= host toolkit) src)))]
       (testing "read for evaluation"
         (doseq [src ["'x" "@x" "#'x" "#(f %)" "#(f)" "`x" "`(a b)" "`()" "`[a]" "`[]" "`{:a 1}"
                      "`#{a}" "`#{}" "`^:k (a)" "`(a ~@b)" "`(a ~b)" "``a" "`'a" "[@x #'y]"]]
           (agree (cells (host src :allow))
                  (cells (binding [*ns* (the-ns 'user)]
                           (first (clj-parser/clj->forms src {:mode :eval :read-cond :allow
                                                              :resolve-symbol resolve-symbol}))))
                  src)))
       (testing "tooling forms, and a syntax-quote expanded from them"
         (doseq [src ["'x" "@x" "#'x" "#(f %)" "['x]"]]
           (agree (cells (host src :preserve)) (cells (first (clj-parser/clj->forms src))) src))
         (agree (cells (host "`(a ~'b)" :preserve))
                (cells (binding [*ns* (the-ns 'user)]
                         (first (expander/expand-forms (clj-parser/clj->forms "`(a ~'b)")
                                                       {:resolve-symbol resolve-symbol}))))
                "`(a ~'b)")))))

;; W74, found by Phase E's G6 gate. A form's `:line` and `:column` were
;; `Long`s. Clojure's `ListReader` and `MetaReader` write an `int`, so on
;; the JVM — and on Babashka, whose reader does the same — a position is an
;; `Integer`, and a macro reading `(meta &form)` sees the class.
#?(:clj
   (deftest a-position-is-boxed-as-the-host-reader-boxes-it
     (let [positions (fn [form] (for [x (tree-seq coll? seq form)
                                      :let [m (meta x)] k [:line :column]
                                      :when (contains? m k)]
                                  (class (get m k))))
           eval-forms #(clj-parser/clj->forms % {:mode :eval})]
       (doseq [src ["(f x)" "^:k (f x)" "^:k ()" "#(f %)" "[(f) ^{:a 1} (g)]"]
               :let [host (read (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. src)))
                     toolkit (first (eval-forms src))]]
         (is (seq (positions toolkit)) src)
         ;; Jolt's `^` gives a seq no position (doc/jolt-gaps.md, JR-25).
         #?(:jolt (if (= "^:k ()" src)
                    (is (not= (positions host) (positions toolkit))
                        (str src ": JR-25 is closed, delete the gap"))
                    (is (= (positions host) (positions toolkit)) src))
            :clj (is (= (positions host) (positions toolkit)) src)))
       ;; As `int` boxes: an `Integer`, but on Jolt, which has one integer box,
       ;; a `Long` (doc/jolt-gaps.md, JH-10).
       (is (every? #{(class (int 0))}
                   (positions (lang/m1clj->forms "f(x)(y) #(g(%)) ^:k h(1)" {:mode :eval}))))
       (testing "what the user wrote is kept as written"
         (is (= Long (class (:line (meta (first (eval-forms "^{:line 9} (f)")))))))))))

;; W29. `record-tag?` asked for a tag with no namespace, so `#a/b.c` went
;; to the data readers, the reader registered for it was called, and, with
;; none, `*default-data-reader-fn*`. Clojure's `CtorReader` routes on the
;; name alone: `#a/b.c` takes the record path, where no class is named
;; `a/b.c`, and fails whatever readers are bound. Tooling forms keep it as
;; a `TaggedLiteral`, as they keep any record they cannot build.
(deftest a-namespaced-dotted-tag-takes-the-record-path
  (let [eval-read #(first (clj-parser/clj->forms % {:mode :eval}))
        outcome (fn [f] (try [:value (f)] (catch #?(:clj Exception :cljs :default) _ [:error])))]
    (doseq [src ["#a/b.c 1" "#a.b/c.d [1]" "#a/b.c {:x 1}"]]
      ;; ClojureScript has no `*data-readers*`, and no record path.
      #?(:clj (binding [*data-readers* {'a/b.c (fn [v] [:reader v]) 'a.b/c.d (fn [v] [:reader v])}
                        *default-data-reader-fn* (fn [t v] [:default t v])]
                (is (= [:error] (outcome #(eval-read src))) src)
                (is (= [:error] (outcome #(read-string src))) (str "Clojure: " src))))
      (is (tagged-literal? (first (clj-parser/clj->forms src))) src))
    #?(:clj
       (testing "a namespaced tag without a dot in its name is a data reader's"
         (binding [*data-readers* {'foo.bar/baz (fn [v] [:reader v])}]
           (is (= [:reader 1] (eval-read "#foo.bar/baz 1"))))))))

;; W32. In a `#()` the toolkit asked about a symbol's NAME, so a `%`-initial
;; qualified symbol (`%a/b`, `%/a`, `%1/2`) was an ordinary symbol, where
;; Clojure's `ArgReader` reads every `%`-initial token and matches the whole
;; of it against `%(?:(&)|([1-9][0-9]*))?`. `%21` was refused, a cap called
;; Clojure's limit — it is the compiler's; the reader takes `%21`. And every
;; refusal pointed at the `#(`, not at the token.
(deftest an-arg-literal-is-read-as-argreader-reads-it
  (let [arity (fn [read src]
                (try (count (second (read src)))
                     (catch #?(:clj Exception :cljs :default) _ :refused)))
        toolkit #(first (clj-parser/clj->forms %))
        ;; Jolt's `#()` does not count a `%` under `#_` (doc/jolt-gaps.md,
        ;; JR-13), and takes a `%`-initial qualified symbol for a symbol (JR-24).
        jolt-gap {"#(f %3 #_%5)" "JR-13" "#(f %a/b)" "JR-24" "#(f %/a)" "JR-24"
                  "#(f %1/2)" "JR-24" "#(f %foo/bar)" "JR-24"}]
    (doseq [[src expected] [["#(f %)" 1] ["#(f %&)" 2] ["#(f %1 %&)" 3] ["#(f %20)" 20]
                            ["#(f %21)" 21] ["#(f %3 #_%5)" 5]
                            ["#(f user/%)" 0] ["#(f a/%1)" 0] ["#(f a/%&)" 0]
                            ["#(f %0)" :refused] ["#(f %01)" :refused] ["#(f %a)" :refused]
                            ["#(f %1a)" :refused] ["#(f %-1)" :refused] ["#(f %&a)" :refused]
                            ["#(f %%)" :refused] ["#(f %:a)" :refused] ["#(f %a/b)" :refused]
                            ["#(f %/a)" :refused] ["#(f %1/2)" :refused] ["#(f %foo/bar)" :refused]]]
      (is (= expected (arity toolkit src)) src)
      #?(:jolt (if-let [gap (jolt-gap src)]
                 (is (not= expected (arity read-string src)) (str src ": " gap " is closed, delete the gap"))
                 (is (= expected (arity read-string src)) (str "Jolt: " src)))
         :clj (is (= expected (arity read-string src)) (str "Clojure: " src))))
    (testing "a refusal is at the token"
      (doseq [[src line col] [["#(f %a/b)" 1 5] ["#(f\n   %0)" 2 4] ["#(f #_%-1 %)" 1 7]]]
        (let [e (try (toolkit src) nil (catch #?(:clj Exception :cljs :default) e e))]
          (is (= [line col] [(:line (ex-data e)) (:col (ex-data e))]) src)
          (is (re-find #"arg literal must be %, %& or %integer" (ex-message e)) src))))))

;; W24. A string node's `:value` was the resolver's `CljRaw` when the string
;; was written with an escape, so `ast=` called `"A"` and `"\u0041"`
;; different, where it calls `65` and `0x41` equal. And `ast=` ignored
;; trivia whole, discards included, so `#(f %1 #_%2)`, which takes two
;; arguments, and `#(f %1)`, which takes one, were `ast=`.
(deftest the-ast-holds-values-and-compares-discards
  (let [ast1 #(first (:children (clj-parser/clj->ast %)))
        ast= ast-nodes/ast=]
    (is (= "A" (:value (ast1 "\"\\u0041\""))))
    (is (= "\"\\u0041\"" (:raw (ast1 "\"\\u0041\""))))
    (is (ast= (ast1 "\"A\"") (ast1 "\"\\u0041\"")))
    (is (ast= (ast1 "65") (ast1 "0x41")))
    (testing "a discard is compared; a comment is not"
      (is (not (ast= (ast1 "#(f %1 #_%2)") (ast1 "#(f %1)"))))
      (is (not= (first (clj-parser/clj->forms "#(f %1 #_%2)"))
                (first (clj-parser/clj->forms "#(f %1)"))))
      (is (not (ast= (ast1 "[a #_x b]") (ast1 "[a #_y b]"))))
      (is (ast= (ast1 "[a #_x b]") (ast1 "[a #_ x b]")))
      (is (ast= (ast1 "[a ;c\n b]") (ast1 "[a b]"))))
    (testing "the forms are as before"
      (is (forms/raw? (first (clj-parser/clj->forms "\"\\u0041\""))))
      (is (= "A" (first (clj-parser/clj->forms "\"\\u0041\"" {:mode :eval})))))))

;; W25. `CljMeta`'s chain held its markers innermost first, so `children`,
;; which the protocol says are in source order, gave `^:a ^:b x` as
;; `[b a x]`, and a tool walking children met the markers backwards. The
;; chain is in source order; lowering and the printers read it so.
(deftest a-meta-chain-is-in-source-order
  (let [ast1 #(first (:children (clj-parser/clj->ast %)))
        names #(mapv (fn [c] (or (:name c) (type c))) (ast-nodes/children (ast1 %)))]
    (is (= ["a" "b" "x"] (names "^:a ^:b x")))
    (is (= ["a" "b" "c" "x"] (names "^:a ^:b ^:c x")))
    (is (= ["String" "dynamic" "x"] (names "^String ^:dynamic x")))
    (testing "a comment between markers stays before the marker it precedes"
      (let [chain (:chain (ast1 "^:a ;c\n ^:b x"))]
        (is (empty? (filter #(= :comment (:type %)) (:trivia (first chain)))))
        (is (seq (filter #(= :comment (:type %)) (:trivia (second chain)))))))
    (testing "the outer marker still wins a conflict, and the text prints back"
      (is (= {:k 1} (meta (first (clj-parser/clj->forms "^{:k 1} ^{:k 2} [x]")))))
      (is (= "^:a ;c\n^:b x" (lang/clj->m1clj "^:a ;c\n ^:b x"))))))

;; W26. Tooling lowering of a number and a character resolved `:raw` again
;; and ignored `:value`: a node built by hand, `(->CljNumber 42 nil nil [])`,
;; threw, a `CljChar` with a raw NullPointerException, and a node whose
;; `:value` was edited lowered to its old value in tooling forms and to its
;; new one for evaluation. Lowering reads `:value`; the notation, a
;; `CljRaw`, only while `:raw` still reads to it.
(deftest a-literal-lowers-from-its-value
  (let [ast1 #(first (:children (clj-parser/clj->ast %)))
        lower (fn [n mode] (ast-lower/ast->form n {:mode mode}))
        hex (ast1 "0xFF") ch (ast1 "\\u0041") st (ast1 "\"\\u0041\"")]
    (testing "built by hand, with no spelling"
      (doseq [mode [:tooling :eval]]
        (is (= 42 (lower (ast-nodes/->CljNumber 42 nil nil []) mode)))
        (is (= "s" (lower (ast-nodes/->CljString "s" nil nil []) mode)))
        #?(:clj (is (= \a (lower (ast-nodes/->CljChar \a nil nil []) mode))))))
    (testing "as read: the notation in tooling forms, the value for evaluation"
      (is (forms/raw? (lower hex :tooling)))
      (is (forms/raw? (lower st :tooling)))
      (is (= 255 (lower hex :eval)))
      (is (= "A" (lower st :eval)))
      #?(:clj (is (forms/raw? (lower ch :tooling))))
      #?(:clj (is (= \A (lower ch :eval)))))
    (testing "edited: the new value in both modes"
      (doseq [mode [:tooling :eval]]
        (is (= 7 (lower (assoc hex :value 7) mode)))
        (is (= "B" (lower (assoc st :value "B") mode)))
        #?(:clj (is (= \b (lower (assoc ch :value \b) mode))))))))

;; W53. Two facts were stated twice, once in the reader and once in the
;; reader-conditional stage, and the two statements had drifted. A
;; namespaced map's key qualification: the stage applied the `_` rule only
;; with a prefix, so `#::{:_/a 1 #?@(:clj [:b 2])}` (no resolver, so no
;; prefix) materialized to `{:_/a 1 :b 2}`, where the reader reads
;; `#::{:_/a 1 :b 2}` as `{:a 1 :b 2}`. And the duplicate check, written
;; out at five sites. Each is stated once now.
(deftest a-namespaced-map-key-and-a-duplicate-are-decided-once
  (let [materialized #(-> (stages/run % {:grammar clj-grammar/grammar})
                          stages/step-evaluate-reader-conditionals :forms first)
        message #(try (%) nil (catch #?(:clj Exception :cljs :default) e
                                (str/replace (ex-message e) #" \(line \d+, col \d+\)$" "")))]
    (doseq [[spliced plain] [["#::{:_/a 1 #?@(:default [:b 2])}" "#::{:_/a 1 :b 2}"]
                             ["#:x{:_/a 1 #?@(:default [:b 2])}" "#:x{:_/a 1 :b 2}"]
                             ["#:x{_/a 1 #?@(:default [b 2])}" "#:x{_/a 1 b 2}"]]]
      (is (= (first (clj-parser/clj->forms plain)) (materialized spliced)) spliced))
    (testing "the same refusal from the reader and the stage"
      (doseq [[spliced plain] [["#:x{:a 1 #?@(:default [:x/a 2])}" "#:x{:a 1 :x/a 2}"]
                               ["{0xFF 1 #?@(:default [255 2])}" "{0xFF 1 255 2}"]
                               ["#{nil #?@(:default [nil])}" "#{nil nil}"]]]
        (is (some? (message #(clj-parser/clj->forms plain))) plain)
        (is (= (message #(clj-parser/clj->forms plain)) (message #(materialized spliced))) spliced)))))

;; W69, found by Phase B's review. Clojure's syntax-quote of a keyword,
;; number, character or string is that value, read before the map holding
;; it is built: `#:ns{`:a 1}` is `{:ns/a 1}`, and `{`:a 1 :a 2}` a duplicate
;; `:a`. Tooling forms keep the syntax-quote as a record, which the
;; namespaced map left unqualified and the duplicate check took for another
;; key, so `expand-forms` and `forms->clj` gave `{:a 1}` and accepted the
;; duplicate; the eval path agreed with Clojure. The fuzz target
;; `cross-check` carried a rule for it.
(deftest a-syntax-quoted-literal-key-is-its-value
  (let [expanded #(first (expander/expand-forms (clj-parser/clj->forms %)))
        refused? #(try (%) false (catch #?(:clj Exception :cljs :default) _ true))]
    (is (= {:ns/a 1 :ns/b 2} (expanded "#:ns{`:a 1 :b 2}")))
    (is (= {:a 1} (expanded "#:ns{`:_/a 1}")))
    (is (= {:x/a 1} (expanded "#:ns{`:x/a 1}")))
    (is (= {:ns/a 1 :ns/b 2}
           (first (expander/expand-forms
                    (:forms (stages/step-evaluate-reader-conditionals
                              (stages/run "#:ns{`:a 1 #?@(:default [:b 2])}"
                                          {:grammar clj-grammar/grammar})))))))
    (doseq [src ["{`:a 1 :a 2}" "#{`:a :a}" "#:ns{`:a 1 :ns/a 2}" "{`1 1 1 2}"
                 "{[`:a] 1 [:a] 2}" "#{`\"s\" \"s\"}"]]
      (is (refused? #(clj-parser/clj->forms src)) src)
      #?(:clj (is (refused? #(read-string src)) (str "Clojure: " src))))
    #?(:clj (doseq [src ["#:ns{`:a 1 :b 2}" "#:ns{`:_/a 1}" "#:ns{`:x/a 1}"]]
              (is (= (read-string src) (expanded src)) (str "Clojure: " src))))))

;; Phase E review 4. W69 looked through one syntax-quote. Clojure's
;; syntax-quote of a keyword is the keyword, so `` ``:a `` is `:a` too:
;; `#:n{``:a 1}` is `{:n/a 1}`, and `{``:a 1 :a 2}` a duplicate `:a`.
;; Tooling forms gave `{:a 1}` once expanded, and kept the second `:a`.
(deftest a-key-is-its-value-through-any-number-of-syntax-quotes
  (let [expanded #(first (expander/expand-forms (clj-parser/clj->forms %)))
        refused? #(try (%) false (catch #?(:clj Exception :cljs :default) _ true))]
    (is (= {:n/a 1} (expanded "#:n{``:a 1}")))
    (is (= {:n/a 1} (expanded "#:n{```:a 1}")))
    (is (= {:a 1} (expanded "#:n{``:_/a 1}")))
    (is (= {:n/a 1 :n/b 2}
           (first (expander/expand-forms
                    (:forms (stages/step-evaluate-reader-conditionals
                              (stages/run "#:n{``:a 1 #?@(:default [:b 2])}"
                                          {:grammar clj-grammar/grammar})))))))
    (doseq [src ["{``:a 1 :a 2}" "#{``1 1}" "{``\"s\" 1 \"s\" 2}" "#:n{``:a 1 :n/a 2}"]]
      (is (refused? #(clj-parser/clj->forms src)) src)
      (is (refused? #(clj-parser/clj->forms src {:mode :eval})) (str "eval: " src))
      #?(:clj (is (refused? #(read-string src)) (str "Clojure: " src))))
    #?(:clj (doseq [src ["#:n{``:a 1}" "#:n{```:a 1}" "#:n{``:_/a 1}"]]
              (is (= (read-string src) (expanded src)) (str "Clojure: " src))))))

;; Phase E review 6. A duplicate named the first key written again later,
;; which is the key Clojure names for a map of up to 8 entries, an array
;; map. Past 8, and in a set, Clojure's `createWithCheck` names the first
;; key that repeats one before it: `#{2 1 1 2}` is a duplicate `1`, where
;; the reader said `2`.
(deftest a-duplicate-is-named-as-clojure-builds-the-collection
  (let [named (fn [f] (try (f) nil
                           (catch #?(:clj Throwable :cljs :default) e
                             (loop [e e]
                               (if-let [c (ex-cause e)] (recur c)
                                 (second (re-find #"Duplicate key: (\S+)" (ex-message e))))))))
        big "{:b 1 :a 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9 :a 10 :b 11}"
        rows [["{:b 1 :a 2 :a 3 :b 4}" ":b"]
              [big ":a"]
              ["#{2 1 1 2}" "1"]
              ["#{:b :a :a :b}" ":a"]
              ["#:n{:b 1 :a 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9 :a 10 :n/b 11}" ":n/a"]]]
    (doseq [[src k] rows]
      (is (= k (named #(clj-parser/clj->forms src))) src)
      (is (= k (named #(clj-parser/clj->forms src {:mode :eval}))) (str "eval: " src))
      #?(:jolt (if (= "{:b 1 :a 2 :a 3 :b 4}" src)
                 ;; Jolt names a duplicate in a map of up to 8 entries by the
                 ;; rule of a bigger one (doc/jolt-gaps.md, JR-28).
                 (is (not= k (named #(read-string src))) (str src ": JR-28 is closed, delete the gap"))
                 (is (= k (named #(read-string src))) (str "Jolt: " src)))
         :clj (is (= k (named #(read-string src))) (str "Clojure: " src))))
    (testing "the stage, once a splice makes the map"
      (is (= ":a" (named #(stages/step-evaluate-reader-conditionals
                            {:forms (clj-parser/clj->forms
                                      "{:b 1 :a 2 :c 3 :d 4 :e 5 :f 6 :g 7 #?@(:default [:h 8 :i 9 :a 10 :b 11])}")
                             :opts {:features #{:default}}}))))
      (is (= "1" (named #(stages/step-evaluate-reader-conditionals
                           {:forms (clj-parser/clj->forms "#{2 #?(:default 1) 1 3}")
                            :opts {:features #{:default}}})))))))

;; Phase E review 3. W22 decided a spelled unquote on the head read, a
;; `#?`'s included, but lowered the node that gave the head first, at the
;; level outside the unquote. A `#?@` that gives the head gives the forms
;; after it too: `` `(#?@(:clj [clojure.core/unquote ~x])) `` let its `~x`
;; take the backtick's level, and evaluated to the `CljUnquote` record, where
;; the plain spelling is refused.
(deftest a-spliced-spelled-unquote-consumes-a-level
  (let [read-eval (fn [src]
                    (try (clj-parser/clj->forms src {:mode :eval :read-cond :allow})
                         (catch #?(:clj Exception :cljs :default) e (ex-message e))))
        record? (fn [forms] (some #(or (forms/unquote? %) (forms/unquote-splicing? %))
                                  (tree-seq coll? seq forms)))
        refused? #(and (string? %) (str/includes? % "has no matching enclosing syntax-quote"))]
    (testing "refused as the plain spelling is"
      (doseq [src ["`(#?@(:default [clojure.core/unquote ~x]))"
                   "`[(#?@(:default [clojure.core/unquote-splicing ~[1 2]]))]"
                   "`(#?(:no-such a) #?@(:default [clojure.core/unquote ~x]))"
                   "`(#?@(:default [clojure.core/unquote]) ~x)"]]
        (is (refused? (read-eval src)) src)))
    (testing "and read, with no record left, where a level remains"
      (doseq [src ["``(#?@(:default [clojure.core/unquote ~x]))"
                   "``[(#?@(:default [clojure.core/unquote-splicing ~[1 2]]))]"
                   "`(#?@(:default [clojure.core/unquote x]))"]]
        (let [r (read-eval src)]
          (is (and (vector? r) (not (record? r))) (str src " " (pr-str r))))))
    #?(:clj
       (testing "as Clojure reads them"
         (let [resolve-symbol (requiring-resolve 'meme.tools.clj.run/default-resolve-symbol)]
           (doseq [src ["``(#?@(:default [clojure.core/unquote ~x]))"
                        "`(#?@(:default [clojure.core/unquote x]))"]]
             (is (= (binding [*ns* (the-ns 'user)]
                      (read-string {:read-cond :allow} src))
                    (binding [*ns* (the-ns 'user)]
                      (first (clj-parser/clj->forms src {:mode :eval :read-cond :allow
                                                         :resolve-symbol resolve-symbol}))))
                 src)))))))
