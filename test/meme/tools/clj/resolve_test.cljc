(ns meme.tools.clj.resolve-test
  "Unit tests for meme.tools.clj.resolve: value resolution from raw token text."
  (:require [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.resolve :as resolve]
            [meme.tools.clj.values :as values]
            #?(:cljs [cljs.reader :as cljs-reader])))

;; ---------------------------------------------------------------------------
;; Numbers
;; ---------------------------------------------------------------------------

(deftest resolve-number-basic
  (is (= 42 (resolve/resolve-number "42" {:line 1 :col 1})))
  (is (= -1 (resolve/resolve-number "-1" {:line 1 :col 1})))
  (is (= 3.14 (resolve/resolve-number "3.14" {:line 1 :col 1}))))

#?(:clj
   (deftest resolve-number-formats
     (testing "hex wraps in CljRaw"
       (let [r (resolve/resolve-number "0xFF" {:line 1 :col 1})]
         (is (forms/raw? r))
         (is (= 255 (:value r)))
         (is (= "0xFF" (:raw r)))))
     (is (= 42N (resolve/resolve-number "42N" {:line 1 :col 1})))
     (is (= 42N (resolve/resolve-number "+42N" {:line 1 :col 1})))
     (is (= -42N (resolve/resolve-number "-42N" {:line 1 :col 1})))
     (is (= 1.5M (resolve/resolve-number "1.5M" {:line 1 :col 1})))
     (is (= 1/2 (resolve/resolve-number "1/2" {:line 1 :col 1})))
     (is (= 3/4 (resolve/resolve-number "+3/4" {:line 1 :col 1})))
     (is (= -3/4 (resolve/resolve-number "-3/4" {:line 1 :col 1})))))

(deftest resolve-number-invalid
  (is (thrown? #?(:clj Exception :cljs :default)
               (resolve/resolve-number "1/" {:line 1 :col 1}))))

;; D-8 (2026-12-08): ClojureScript reads every number its own reader reads,
;; with the value that reader gives. Until then `resolve-number` refused
;; `42N`, `1.5M`, `1/2`, `0xFF`, `2r1010` and `010` there by name, and an
;; integer past 2^53 as beyond the "safe integer range". The differential is
;; `a-number-is-what-clojurescripts-reader-reads` in `regression/reader-test`;
;; this pins the resolver's own contract: a value, with its notation.
#?(:cljs
   (deftest resolve-number-cljs-notations
     (doseq [[raw value] [["42N" 42] ["1.5M" 1.5] ["1/2" 0.5] ["0xFF" 255] ["2r1010" 10]
                          ["010" 8] ["-0x10" -16] ["0xFFN" 255] ["017N" 15] ["36rZZ" 1295]
                          ["9007199254740993" 9007199254740992]]]
       (let [v (resolve/resolve-number raw {:line 1 :col 1})]
         (is (forms/raw? v) raw)
         (is (= value (:value v)) raw)
         (is (= raw (:raw v)) raw)))
     (testing "a plain integer a double holds exactly is itself"
       (is (= 42 (resolve/resolve-number "42" {:line 1 :col 1})))
       (is (= 9007199254740991 (resolve/resolve-number "9007199254740991" {:line 1 :col 1}))))
     (testing "what Clojure calls invalid stays invalid"
       (is (thrown-with-msg? js/Error #"Invalid number"
                             (resolve/resolve-number "08" {:line 1 :col 1}))))))

;; ---------------------------------------------------------------------------
;; Strings
;; ---------------------------------------------------------------------------

(deftest resolve-string-basic
  (is (= "hello" (resolve/resolve-string "\"hello\"" {:line 1 :col 1})))
  (is (= "a\nb" (resolve/resolve-string "\"a\\nb\"" {:line 1 :col 1}))))

(deftest resolve-string-fast-path
  (testing "escape-free strings use fast path — result identical"
    (is (= "hello world" (resolve/resolve-string "\"hello world\"" {:line 1 :col 1})))
    (is (= "" (resolve/resolve-string "\"\"" {:line 1 :col 1})))
    (is (= "no escapes here" (resolve/resolve-string "\"no escapes here\"" {:line 1 :col 1}))))
  (testing "strings with escapes still resolve correctly"
    (is (= "a\tb" (resolve/resolve-string "\"a\\tb\"" {:line 1 :col 1})))
    (is (= "a\"b" (resolve/resolve-string "\"a\\\"b\"" {:line 1 :col 1})))
    (is (= "a\\b" (resolve/resolve-string "\"a\\\\b\"" {:line 1 :col 1})))))

;; ---------------------------------------------------------------------------
;; Characters
;; ---------------------------------------------------------------------------

(deftest resolve-char-basic
  (is (= \a (resolve/resolve-char "\\a" {:line 1 :col 1})))
  (is (= \newline (resolve/resolve-char "\\newline" {:line 1 :col 1})))
  (is (= \space (resolve/resolve-char "\\space" {:line 1 :col 1}))))

;; ---------------------------------------------------------------------------
;; Regex
;; ---------------------------------------------------------------------------

(deftest resolve-regex-basic
  (let [r (resolve/resolve-regex "#\"abc\"" {:line 1 :col 1})]
    (is (instance? #?(:clj java.util.regex.Pattern :cljs js/RegExp) r))
    (is (= "abc" #?(:clj (.pattern ^java.util.regex.Pattern r) :cljs (.-source r))))))

(deftest resolve-regex-invalid
  (is (thrown? #?(:clj Exception :cljs :default)
               (resolve/resolve-regex "#\"[unclosed\"" {:line 1 :col 1}))))

;; ---------------------------------------------------------------------------
;; Auto-resolve keywords
;; ---------------------------------------------------------------------------

(deftest resolve-auto-keyword-deferred
  #?(:clj
     (testing "without resolver, emits CljAutoKeyword on JVM"
       (let [form (resolve/resolve-auto-keyword "::foo" {:line 1 :col 1} nil)]
         (is (forms/deferred-auto-keyword? form))
         (is (= "::foo" (forms/deferred-auto-keyword-raw form)))))
     :cljs
     (testing "without resolver, defers on CLJS (same as JVM)"
       (let [form (resolve/resolve-auto-keyword "::foo" {:line 1 :col 1} nil)]
         (is (forms/deferred-auto-keyword? form))
         (is (= "::foo" (forms/deferred-auto-keyword-raw form)))))))

#?(:clj
   (deftest resolve-auto-keyword-with-resolver
     (testing "with resolver, resolves at read time"
       ;; Deterministic, *ns*-independent resolver: "::foo" -> :user/foo. A
       ;; read-string-based resolver would resolve ::foo against the ambient
       ;; *ns*, which is `user` under the JVM test runner but a gensym'd ns
       ;; under `bb test-portable` (SCI) — making the assertion platform-fragile.
       ;; What this test pins is that resolve-auto-keyword invokes the resolver
       ;; with the raw text and returns its result, not the resolver's impl.
       (let [kw (resolve/resolve-auto-keyword "::foo" {:line 1 :col 1}
                                              (fn [raw] (keyword "user" (subs raw 2))))]
         (is (keyword? kw))
         (is (= :user/foo kw))))))

;; ---------------------------------------------------------------------------
;; Tagged literals
;; ---------------------------------------------------------------------------

(deftest resolve-tagged-literal-unknown-tag-falls-back
  ;; Unknown tags (no entry in *data-readers* or default-data-readers) produce
  ;; a TaggedLiteral on both JVM and CLJS so consumer code can decide.
  (let [tl (resolve/resolve-tagged-literal 'mytag "data" {:line 1 :col 1})]
    (is (tagged-literal? tl))
    (is (= 'mytag (:tag tl)))
    (is (= "data" (:form tl)))))

(deftest resolve-tagged-literal-inst
  ;; #inst is recognised by default on both platforms.
  (let [v (resolve/resolve-tagged-literal 'inst "2024-01-15T10:30:00.000-00:00"
                                          {:line 1 :col 1})]
    (is (instance? #?(:clj java.util.Date :cljs js/Date) v))))

(deftest resolve-tagged-literal-inst-invalid
  ;; Garbage-in-#inst surfaces as a meme error with location preserved.
  (let [e (try (resolve/resolve-tagged-literal 'inst "not-a-date" {:line 4 :col 9})
               nil
               (catch #?(:clj Exception :cljs :default) e e))]
    (is (some? e))
    (is (= 4 (:line (ex-data e))))
    (is (= 9 (:col (ex-data e))))))

(deftest resolve-tagged-literal-uuid
  ;; #uuid is recognised by default on both platforms.
  (let [v (resolve/resolve-tagged-literal 'uuid "550e8400-e29b-41d4-a716-446655440000"
                                          {:line 1 :col 1})]
    (is (instance? #?(:clj java.util.UUID :cljs cljs.core/UUID) v))))

;; ---------------------------------------------------------------------------
;; Error location wrapping
;; ---------------------------------------------------------------------------

(deftest resolve-errors-include-location
  (testing "invalid number error includes line/col"
    (let [e (try (resolve/resolve-number "1/" {:line 5 :col 10})
                 nil
                 (catch #?(:clj Exception :cljs :default) e e))]
      (is (some? e))
      (is (= 5 (:line (ex-data e))))
      (is (= 10 (:col (ex-data e))))))
  #?(:clj
     (testing "invalid char literal error includes line/col"
       (let [e (try (resolve/resolve-char "\\zzz" {:line 3 :col 7})
                    nil
                    (catch Exception e e))]
         (is (some? e))
         (is (= 3 (:line (ex-data e))))
         (is (= 7 (:col (ex-data e)))))))
  (testing "invalid regex error includes line/col"
    (let [e (try (resolve/resolve-regex "#\"[unclosed\"" {:line 2 :col 4})
                 nil
                 (catch #?(:clj Exception :cljs :default) e e))]
      (is (some? e))
      (is (= 2 (:line (ex-data e))))
      ;; On the JVM at the pattern compiler's index, the end of `[unclosed`
      ;; (W14); ClojureScript's names none, so the token's start.
      (is (= #?(:clj 14 :cljs 4) (:col (ex-data e)))))))

;; ---------------------------------------------------------------------------
;; RT2-M10: Surrogate char literals (\uD800-\uDFFF) were accepted.
;; Clojure rejects them. Fix: surrogate range check in resolve-char.
;; ---------------------------------------------------------------------------

(deftest surrogate-char-literals-rejected
  (testing "\\uD800 (low surrogate start) is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"(?i)surrogate"
                          (resolve/resolve-char "\\uD800" {:line 1 :col 1}))))
  (testing "\\uDFFF (high surrogate end) is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"(?i)surrogate"
                          (resolve/resolve-char "\\uDFFF" {:line 1 :col 1}))))
  (testing "\\uD900 (mid-surrogate) is rejected"
    (is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                          #"(?i)surrogate"
                          (resolve/resolve-char "\\uD900" {:line 1 :col 1}))))
  (testing "\\u0041 (A) still works"
    (is (some? (resolve/resolve-char "\\u0041" {:line 1 :col 1}))))
  (testing "\\uE000 (just above surrogate range) still works"
    (is (some? (resolve/resolve-char "\\uE000" {:line 1 :col 1})))))

;; ---------------------------------------------------------------------------
;; Record literals (F12)
;;
;; Clojure's `TaggedReader` routes on the tag symbol's NAME containing a dot —
;; measured, `#foo.bar/baz 1` goes to the data readers and errors, while
;; `#my.ns.Rec{…}` constructs. A map calls the map factory, a vector the
;; positional one.
;; ---------------------------------------------------------------------------

#?(:clj (defrecord ResolveTestRec [a b]))

#?(:clj
   (deftest resolve-tagged-literal-builds-records
     ;; The tag is the CLASS name, as `pr-str` writes it: this namespace is
     ;; hyphenated, so `resolve_test`. Until H10 this test spelled it
     ;; `resolve-test`, which Clojure does not read and which was the only
     ;; spelling that worked here.
     (let [loc {:line 1 :col 1}
           tag 'meme.tools.clj.resolve_test.ResolveTestRec]
       (testing "the namespace's own spelling names no class"
         (let [r (resolve/resolve-tagged-literal 'meme.tools.clj.resolve-test.ResolveTestRec {:a 1} loc)]
           ;; Babashka's records are not classes, and it reads both spellings.
           ;; Jolt finds a class by either spelling too (JR-11).
           #?(:bb (is (record? r))
              :jolt (is (record? r))
              :clj (is (tagged-literal? r)))))
       (testing "a map calls the map factory"
         (let [r (resolve/resolve-tagged-literal tag {:a 1 :b 2} loc)]
           (is (record? r))
           (is (= 1 (:a r)))
           (is (= 2 (:b r)))))
       (testing "a vector calls the positional factory"
         (let [r (resolve/resolve-tagged-literal tag [1 2] loc)]
           (is (record? r))
           (is (= 1 (:a r)))
           (is (= 2 (:b r)))))
       (testing "a missing key is nil, as in Clojure"
         (is (nil? (:b (resolve/resolve-tagged-literal tag {:a 1} loc)))))
       (testing "an unknown record FALLS BACK, it does not throw"
         ;; Deliberate divergence: Clojure raises ClassNotFoundException.
         ;; test/vendor/malli/test/malli/parser_test.cljc carries a dozen
         ;; `#malli.core.Tag{…}` literals, and the parity gate skips that file
         ;; today only because read-string errors on it first — so a throwing
         ;; resolver here would be an unexploded charge.
         (let [r (resolve/resolve-tagged-literal 'no.Such {:a 1} loc)]
           (is (tagged-literal? r))
           (is (= 'no.Such (:tag r)))))
       (testing "data that is neither a map nor a vector falls back too"
         (is (tagged-literal? (resolve/resolve-tagged-literal tag "x" loc))))
       (testing "a NAMESPACED tag is not a record tag, however many dots"
         ;; `#foo.bar/baz` has name `baz` — no dot — so Clojure sends it to
         ;; the data readers. So do we.
         (is (tagged-literal? (resolve/resolve-tagged-literal 'foo.bar/baz 1 loc))))
       (testing "an undotted tag still reaches the data readers"
         (is (inst? (resolve/resolve-tagged-literal 'inst "2020-01-01" loc)))
         (is (tagged-literal? (resolve/resolve-tagged-literal 'unknown 1 loc)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F14): a data reader is a runtime callback
;; and must be handed decoded values, never CljRaw notation wrappers.
;;
;; `#inst "\u0032026-01-01"` reads as a Date in Clojure and threw
;; "CljRaw cannot be cast to CharSequence" here. CljRaw is how the tooling tier
;; remembers that `255` was written `0xFF` — it is for the printer, and it has
;; no business inside a callback. The trigger is every token type the resolver
;; wraps: escaped strings, e-notation, hex/octal/radix numbers, escaped chars.
;;
;; The unresolved TaggedLiteral fallback deliberately keeps the WRAPPED data:
;; there is no callback to confuse, and the notation still has to reach the
;; printer so `#nope 0xFF` writes back as `#nope 0xFF`.
;; ---------------------------------------------------------------------------

(def ^:private tl-loc {:line 1 :col 1})

(deftest resolve-tagged-literal-unwraps-notation-before-the-reader
  (testing "#inst gets a String, not the wrapper"
    (let [v (resolve/resolve-tagged-literal
              'inst (forms/->CljRaw "2026-01-01" "\"\\u0032026-01-01\"") tl-loc)]
      (is (instance? #?(:clj java.util.Date :cljs js/Date) v))))
  (testing "#uuid gets a String, not the wrapper"
    (let [v (resolve/resolve-tagged-literal
              'uuid (forms/->CljRaw "5eb8b5c8-0000-0000-0000-000000000000"
                                    "\"\\u0035eb8b5c8-0000-0000-0000-000000000000\"")
              tl-loc)]
      (is (instance? #?(:clj java.util.UUID :cljs cljs.core/UUID) v))))
  (testing "the unwrap is DEEP — the wrapper can sit at any depth of the argument"
    (let [seen (atom nil)
          capture (fn [x] (reset! seen x) :ok)]
      (doseq [[label data expected]
              [["a bare wrapper"  (forms/->CljRaw 255 "0xFF")                 255]
               ["inside a vector" [(forms/->CljRaw 1000.0 "1e3") :x]           [1000.0 :x]]
               ["inside a map"    {:k (forms/->CljRaw 255 "0xFF")}             {:k 255}]
               ["inside a set"    #{(forms/->CljRaw 255 "0xFF")}               #{255}]
               ["inside a list"   (list (forms/->CljRaw 255 "0xFF"))           (list 255)]
               ["nested twice"    [{:k [(forms/->CljRaw 8 "010")]}]            [{:k [8]}]]]]
        (reset! seen ::never)
        #?(:clj (binding [*data-readers* (assoc *data-readers* 'probe capture)]
                  (resolve/resolve-tagged-literal 'probe data tl-loc))
           :cljs (reset! seen (forms/unwrap-raw data)))
        (is (= expected @seen) label)
        (is (not (forms/raw? @seen)) label)))))

(deftest resolve-tagged-literal-fallback-keeps-the-notation
  (testing "an unknown tag keeps its wrapped data — the printer still needs it"
    (let [raw (forms/->CljRaw 255 "0xFF")
          tl  (resolve/resolve-tagged-literal 'nope raw tl-loc)]
      (is (tagged-literal? tl))
      (is (forms/raw? (:form tl)))
      (is (= "0xFF" (:raw (:form tl)))))))

#?(:clj
   (deftest resolve-tagged-literal-record-factory-gets-decoded-fields
     ;; The record branch is a callback too — `map->Rec` is a var invocation.
     (let [tag (symbol (str (ns-name *ns*) ".DecodedFieldRec"))
           loc tl-loc]
       (eval `(defrecord ~'DecodedFieldRec [~'a ~'b]))
       (testing "map factory"
         (let [r (resolve/resolve-tagged-literal
                   tag {:a (forms/->CljRaw 255 "0xFF")
                        :b (forms/->CljRaw 1000.0 "1e3")} loc)]
           (is (record? r))
           (is (= 255 (:a r)))
           (is (= 1000.0 (:b r)))))
       (testing "positional factory"
         (let [r (resolve/resolve-tagged-literal
                   tag [(forms/->CljRaw 255 "0xFF") (forms/->CljRaw 1000.0 "1e3")] loc)]
           (is (record? r))
           (is (= 255 (:a r)))
           (is (= 1000.0 (:b r))))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F5): the whole numeric token is validated,
;; on both platforms.
;;
;; The JVM validated the token only as a side effect of `Long/parseLong`
;; refusing trailing garbage. `js/parseInt` and `js/parseFloat` consume a valid
;; PREFIX and return, so the compiled ClojureScript reader answered `1x` → 1,
;; `1.5.5` → 1.5, `0b101` → 0 and `123abc` → 123. Invalid source became a
;; successful value instead of a reader error, silently, on one platform only.
;;
;; This is the tier that would have caught it and did not exist: a differential
;; against clojure.core/read-string on JVM, and the same table asserted on
;; ClojureScript, where the oracle is "every JVM rejection, plus the literal
;; kinds ClojureScript does not carry".
;; ---------------------------------------------------------------------------

(defn- read1-num
  "Read a single token through the real reader and unwrap the CljRaw notation
   wrapper that hex/octal/radix/e-notation carry."
  [src]
  (let [v (first (clj-parser/clj->forms src))]
    (if (forms/raw? v) (:value v) v)))

(def ^:private rejected-number-tokens
  ;; Rejected by clojure.core/read-string, and so by every platform here.
  ;; The first four are F5 itself — each read as a truncated value on CLJS.
  ["1x" "1.5.5" "0b101" "123abc"
   "1e" "1e+" "1..2" "1/2/3" "1_000" "0o17" "12abc" "1e3x"
   "0x" "0X" "+0x" "0xZZ" "08" "09" "0189" "1r1" "99rZZ" "8r77N" "1/-2"])

(def ^:private portable-number-tokens
  ;; Accepted on both platforms, with the same value.
  [["0" 0] ["-0" 0] ["+0" 0] ["42" 42] ["-7" -7] ["+123" 123]
   ["3.14" 3.14] ["-3.14" -3.14] ["1." 1.0] ["0e3" 0.0] ["08.5" 8.5]
   ["1e3" 1000.0] ["1E3" 1000.0] ["1e+3" 1000.0] ["1e-3" 0.001] ["1.5e3" 1500.0]])

#?(:clj
   (def ^:private clj-only-number-tokens
     ;; Valid Clojure; ClojureScript carries no such literal and rejects them.
     [["0xFF" 255] ["0XFF" 255] ["-0xFF" -255] ["077" 63] ["-077" -63]
      ["36rZZ" 1295] ["2r1010" 10] ["8r77" 63]
      ["42N" 42N] ["-42N" -42N] ["0xFFN" 255N] ["077N" 63N]
      ["1/2" 1/2] ["-1/2" -1/2] ["+1/2" 1/2] ["3/6" 1/2]
      ["1M" 1M] ["1.M" 1M] ["1.5M" 1.5M] ["1N" 1N]]))

(deftest invalid-number-tokens-are-rejected-everywhere
  (doseq [t rejected-number-tokens]
    (is (thrown? #?(:clj Exception :cljs js/Error) (read1-num t))
        (str t " must not read as a number"))))

(deftest valid-number-tokens-read-the-same-on-every-platform
  (doseq [[t expected] portable-number-tokens]
    (is (= expected (read1-num t)) t)))

(def ^:private jolt-reads
  "Tokens Clojure rejects and Jolt's reader reads (doc/jolt-gaps.md)."
  #?(:jolt {"1_000" :JX-1 "8r77N" :JR-4} :default {}))

#?(:clj
   (deftest number-tokens-match-clojure-core-read-string
     (testing "accept/reject and value agree token for token"
       (doseq [t (concat rejected-number-tokens
                         (map first portable-number-tokens)
                         (map first clj-only-number-tokens))
               :when (not (jolt-reads t))]
         (let [native (try [:ok (read-string t)] (catch Throwable _ [:reject]))
               ours   (try [:ok (read1-num t)]   (catch Throwable _ [:reject]))]
           (is (= (first native) (first ours))
               (str t " — accept/reject parity"))
           (when (= :ok (first native))
             (is (= (second native) (second ours)) (str t " — value parity"))))))
     (testing "the rejection list is a real oracle — Clojure rejects every one"
       (doseq [t rejected-number-tokens
               :when (not (jolt-reads t))]
         (is (thrown? Throwable (read-string t))
             (str t " — the control itself must be rejected by Clojure"))))
     #?(:jolt
        (testing "Jolt's reader reads these, and the toolkit, following Clojure, does not"
          (doseq [[t gap] jolt-reads]
            (is (some? (read-string t)) (str t " — " gap))
            (is (thrown? Throwable (read1-num t)) (str t " — " gap)))))))

#?(:clj
   (deftest clj-only-number-tokens-read-on-the-jvm
     (doseq [[t expected] clj-only-number-tokens]
       (is (= expected (read1-num t)) t))))

#?(:cljs
   (deftest clj-only-number-literals-are-read-on-cljs
     ;; Not F5. Until D-8 these were refused by name; they are read as
     ;; ClojureScript's reader reads them. Pinned here so the whole-token
     ;; gate cannot start swallowing them, or what follows.
     (doseq [[t v] [["0xFF" 255] ["077" 63] ["36rZZ" 1295] ["42N" 42] ["1/2" 0.5] ["1.5M" 1.5]]]
       (is (= v (first (clj-parser/clj->forms t {:mode :eval}))) t)
       (is (= v (:value (first (clj-parser/clj->forms t)))) t))
     (testing "what Clojure calls invalid is invalid here too, though ClojureScript's reader reads it"
       (doseq [t ["37r1" "1r0" "2r2" "2r1N" "1/0"]]
         (is (thrown-with-msg? js/Error #"Invalid number" (clj-parser/clj->forms t))
             t)))))

;; ---------------------------------------------------------------------------
;; Phase 6 of the 2026-09-26 remediation: syntax-quote resolves a symbol as
;; `SyntaxQuoteReader` and `Compiler.resolveSymbol` do (M18, SQ-7).
;;
;; A differential, not a list of expectations: each symbol is read behind a
;; backtick by `clojure.core/read-string` and by the eval reader, in one
;; namespace with an alias, a renamed refer and an import. The rules are
;; Clojure's and are easy to get subtly wrong from memory — three of them
;; were: a constructor (`Foo.`) or a method (`.foo`) is one only when it has
;; NO namespace; a name with an interior dot is left alone, alias or not; and
;; only a symbol the reader itself gensymmed is exempt from qualification,
;; not any symbol that happens to end in `__auto__`.
;;
;; JVM only: under Babashka `read-string` is not Clojure's reader.
;; ---------------------------------------------------------------------------

#?(:bb nil
   :clj
   (def ^:private jolt-sq-gaps
     "Symbols whose syntax-quote Jolt's reader resolves otherwise than
      Clojure's: one with a dot, qualified by an alias or by nothing
      (doc/jolt-gaps.md, JR-8)."
     #?(:jolt #{"s/String." "s/a.b" "foo.bar" "java.util.Map/Entry."} :default #{})))

#?(:bb nil
   :clj
   (deftest syntax-quote-resolves-a-symbol-as-clojure-does
     (let [n (create-ns 'meme.scar.sq-resolve)]
       (try
         (binding [*ns* n]
           (clojure.core/refer-clojure)
           (require '[clojure.string :as s :refer [join] :rename {join combine}])
           (import '[java.util Date])
           (intern n 'local-var 1)
           ;; Strings, not quoted symbols: ClojureScript's reader checks the
           ;; tokens of a branch it does not select, and `String/1` is not a
           ;; symbol there.
           (doseq [sym (clojure.string/split
                        (str ;; M18: a namespace changes what a leading or trailing dot means
                             "Date/.getTime Date/.-field s/.foo s/String. Date/String. s/a.b Date/a.b "
                             ;; SQ-7: the reader's own gensym is exempt, a look-alike is not
                             "a__auto__ x__1__auto__ s/a__auto__ "
                             ;; the rest of the table, so a fix to one row cannot move another
                             "String. Foo. foo.bar. java.util.Date. Date. .method .-field .. . "
                             "s/join s/nosuch clojure.string/join nosuch/x Date/parse java.util.Date/parse "
                             "combine x local-var foo.bar foo.bar/baz.qux String Date String/1 long/1 "
                             "java.lang.String/1 def & catch finally clojure.core/import* ns in-ns s/x# "
                             "meme.scar.sq-resolve/local-var meme.scar.sq-resolve/zzz clojure.core/map map "
                             "Foo$Bar. java.util.Map$Entry Thread$State Thread$State/NEW user/x")
                        #" ")]
             (let [src (str "`" sym)
                   host (second (read-string src))
                   ours (second (first (clj-parser/clj->forms src {:mode :eval})))]
               (if (jolt-sq-gaps sym)
                 (is (not= host ours) (str src " — JR-8, now as Clojure reads it"))
                 (is (= host ours) src))))
           (testing "the reader's own gensym is still left unqualified"
             (let [[_quote sym] (first (clj-parser/clj->forms "`x#" {:mode :eval}))]
               (is (nil? (namespace sym)))
               (is (re-matches #"x__\d+__auto__" (name sym)))))
           (testing "an inner syntax-quote's gensym is qualified by the outer, as in Clojure"
             ;; ``x# reads (quote <ns>/x__N__auto__) nested in the outer's
             ;; expansion; compare shapes with the gensym number masked.
             (let [mask #(clojure.string/replace (pr-str %) #"__\d+__auto__" "__N__auto__")]
               (is (= (mask (read-string "``x#"))
                      (mask (first (clj-parser/clj->forms "``x#" {:mode :eval}))))))))
         (finally (remove-ns 'meme.scar.sq-resolve))))))

;; From the adversarial review of Phase 6 (P6-R1). The resolver asked
;; `ns-resolve`, and `Compiler.resolveSymbol` asks the namespace's MAPPINGS.
;; `ns-resolve` is the compiler's lookup: it loads and initialises a class
;; named in full, knows `ns` and `in-ns` in a namespace that refers nothing,
;; and takes `java.util.Map/x` for a member of the class when `java.util.Map`
;; is an alias here. And a var was named from its metadata, where Clojure
;; reads the var's own namespace and symbol — so a var whose metadata was
;; copied from another (how potemkin's `import-vars` leaves them) was named
;; as the other var, one that may not exist.
#?(:bb nil
   :clj
   (deftest syntax-quote-names-what-the-namespace-maps
     (let [rd (fn [src] (second (first (clj-parser/clj->forms src {:mode :eval}))))
           same (fn [src]
                  (if (jolt-sq-gaps (subs src 1))
                    (is (not= (second (read-string src)) (rd src))
                        (str src " — JR-8, now as Clojure reads it"))
                    (is (= (second (read-string src)) (rd src)) src)))]
       (testing "a var is named by its namespace and symbol, not its metadata"
         (let [n (create-ns 'meme.scar.sq-map)
               impl (create-ns 'meme.scar.sq-impl)]
           (try
             (binding [*ns* n]
               (clojure.core/refer-clojure)
               (require '[clojure.pprint :as java.util.Map])
               (let [orig (intern impl 'orig 1)]
                 (alter-meta! (intern n 'renamed 1) merge (dissoc (meta orig) :name))
                 (alter-meta! (intern n 'copied 1) merge (meta orig))
                 (reset-meta! (intern n 'wiped 1) {}))
               (doseq [src ["`renamed" "`copied" "`wiped"
                            ;; an alias, though it is spelled like a class
                            "`java.util.Map/entry" "`java.util.Map/Entry." "`java.util.Map"]]
                 (same src)))
             (finally (remove-ns 'meme.scar.sq-map) (remove-ns 'meme.scar.sq-impl)))))
       (testing "a namespace that refers nothing maps nothing"
         (let [n (create-ns 'meme.scar.sq-bare)]
           (try
             (binding [*ns* n]
               (doseq [src ["`ns" "`in-ns" "`map" "`String" "`def" "`clojure.core/map"]]
                 (same src)))
             (finally (remove-ns 'meme.scar.sq-bare)))))
       ;; Jolt defines no JVM class, so there is no initialiser to run (JH-6).
       #?(:jolt nil :clj
       (testing "reading a class's name does not initialise the class"
         ;; A class whose static initialiser sets a system property, defined
         ;; in memory and not yet initialised.
         (let [prop "meme.scar.sq-init"
               cw (clojure.asm.ClassWriter. clojure.asm.ClassWriter/COMPUTE_MAXS)]
           (.visit cw clojure.asm.Opcodes/V1_8 clojure.asm.Opcodes/ACC_PUBLIC
                   "meme/scar/SqInit" nil "java/lang/Object" nil)
           (doto (.visitMethod cw clojure.asm.Opcodes/ACC_STATIC "<clinit>" "()V" nil nil)
             (.visitCode)
             (.visitLdcInsn prop)
             (.visitLdcInsn "ran")
             (.visitMethodInsn clojure.asm.Opcodes/INVOKESTATIC "java/lang/System" "setProperty"
                               "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;" false)
             (.visitInsn clojure.asm.Opcodes/POP)
             (.visitInsn clojure.asm.Opcodes/RETURN)
             (.visitMaxs 0 0)
             (.visitEnd))
           (.visitEnd cw)
           (let [loader (clojure.lang.DynamicClassLoader.)]
             (.defineClass loader "meme.scar.SqInit" (.toByteArray cw) nil)
             (System/clearProperty prop)
             ;; The loader the compiler would look the class up with.
             (with-bindings {clojure.lang.Compiler/LOADER loader}
               (doseq [src ["`meme.scar.SqInit" "`meme.scar.SqInit." "`meme.scar.SqInit/x"]]
                 (same src))
               (is (nil? (System/getProperty prop)))
               (testing "and the probe can tell: resolving the name does"
                 (ns-resolve *ns* 'meme.scar.SqInit)
                 (is (= "ran" (System/getProperty prop)))))
             (System/clearProperty prop))))))))

;; ---------------------------------------------------------------------------
;; Phase 6, H10: a record literal names a CLASS.
;;
;; `(pr-str (->Rec 1 2))` in the namespace `my-app.core` is
;; `#my_app.core.Rec{:a 1, :b 2}` — the class name, munged. The reader looked
;; for the factory var `my_app.core/map->Rec`, in a namespace that does not
;; exist, so a record from any hyphenated namespace did not read back: a
;; `TaggedLiteral` in tooling forms, an error in eval mode. This namespace is
;; itself hyphenated, which is all the fixture the test needs.
;;
;; On the JVM the reader now does what `LispReader`'s `CtorReader` does:
;; finds the class and calls its `create` (map) or its constructor (vector).
;; Babashka's records are not classes; there the var is looked up under the
;; demunged namespace too.
;; ---------------------------------------------------------------------------

#?(:clj (defrecord P6Rec [a b]))
#?(:clj (deftype P6Type [a]))

#?(:clj
   (deftest a-record-literal-reads-back-as-pr-str-wrote-it
     (let [printed (pr-str (->P6Rec 1 2))
           rd (fn [src opts] (first (clj-parser/clj->forms src opts)))]
       (is (= "#meme.tools.clj.resolve_test.P6Rec{:a 1, :b 2}" printed))
       (testing "for evaluation"
         (is (= (->P6Rec 1 2) (rd printed {:mode :eval})))
         (is (= (->P6Rec 1 2) (rd "#meme.tools.clj.resolve_test.P6Rec[1 2]" {:mode :eval})))
         (is (= (->P6Rec 1 (->P6Rec 2 nil))
                (rd "#meme.tools.clj.resolve_test.P6Rec{:a 1 :b #meme.tools.clj.resolve_test.P6Rec{:a 2}}"
                    {:mode :eval}))))
       (testing "and as a tooling form"
         (is (= (->P6Rec 1 2) (rd printed nil)))))))

#?(:bb nil
   :clj
   (def ^:private jolt-ctor-gaps
     "Constructor and record literals Jolt's reader reads otherwise than
      Clojure's (doc/jolt-gaps.md): it refuses a class's constructor (JR-9)
      and takes a record's map with a key that is no keyword (JR-10)."
     #?(:jolt {"#java.util.Date[0]" :JR-9 "#java.lang.StringBuilder[\"abc\"]" :JR-9
               "#meme.tools.clj.resolve_test.P6Rec{\"a\" 1}" :JR-10}
        :default {})))

#?(:bb nil
   :clj
   (deftest a-record-literal-is-clojures-ctor-reader
     ;; Differential against `clojure.core/read-string`, row by row.
     (let [rd (fn [src] (first (clj-parser/clj->forms src {:mode :eval})))
           outcome (fn [f] (try (let [v (f)]
                                  [:value (class v) (cond (record? v) v
                                                          (instance? P6Type v) (.-a ^P6Type v)
                                                          :else (str v))])
                                (catch Throwable _ [:error])))
           R "#meme.tools.clj.resolve_test.P6Rec"]
       (doseq [src [(str R "{:a 1}") (str R "[1 2]") (str R " {:a 1}") (str R "{:a 1 :z 9}")
                    (str "[" R "{:a 1}]") (str "'" R "{:a 1}")
                    ;; any class with a constructor of that arity, as in Clojure
                    "#java.util.Date[0]" "#java.lang.StringBuilder[\"abc\"]"
                    "#meme.tools.clj.resolve_test.P6Type[1]"
                    ;; refused
                    (str R "[1]") (str R "[]") (str R "{\"a\" 1}") (str R " 5")
                    ;; a record's other constructors: fields + metadata + extmap
                    (str R "[1 2 nil nil]") (str R "[1 2 {:m 1} {:x 9}]") (str R "[1 2 3 4]")
                    "#meme.tools.clj.resolve_test.P6Type{:a 1}"
                    "#meme.tools.clj.resolve_test.Nope{:a 1}"
                    ;; the namespace's own spelling is not a class name
                    "#meme.tools.clj.resolve-test.P6Rec{:a 1}"]]
         (testing src
           (let [host (outcome #(let [v (read-string src)]
                                  (if (and (seq? v) (= 'quote (first v))) (second v) (if (vector? v) (first v) v))))
                 ours (outcome #(let [v (rd src)]
                                  (if (and (seq? v) (= 'quote (first v))) (second v) (if (vector? v) (first v) v))))]
             (if-let [gap (jolt-ctor-gaps src)]
               (is (not= host ours) (str gap ", now as Clojure reads it"))
               (is (= host ours))))))
       (testing "with *read-eval* false Clojure refuses the syntax, and so does eval mode"
         (binding [*read-eval* false]
           (is (thrown? Exception (read-string (str R "{:a 1}"))))
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"\*read-eval\*" (rd (str R "{:a 1}"))))))
       (testing "an error says what the host said, and where"
         (let [e (try (rd (str "[1\n " R "[1]]")) (catch clojure.lang.ExceptionInfo e e))]
           (is (re-find #"Unexpected number of constructor arguments" (ex-message e)))
           (is (= {:line 2 :col 2} (select-keys (ex-data e) [:line :col])))))
       (testing "tooling never runs a constructor that is not a record's"
         ;; `meme format` reads source it was only asked to lay out.
         (doseq [src ["#java.lang.StringBuilder[\"abc\"]" "#java.util.Date[0]"
                      "#meme.tools.clj.resolve_test.P6Type[1]" "#meme.tools.clj.resolve_test.Nope{:a 1}"
                      (str R "[1]") (str R "{\"a\" 1}")]]
           (is (tagged-literal? (first (clj-parser/clj->forms src))) src))
         (binding [*read-eval* false]
           (is (tagged-literal? (first (clj-parser/clj->forms (str R "{:a 1}"))))))))))

;; ---------------------------------------------------------------------------
;; Phase 6, M23: on ClojureScript a regex literal is `re-pattern`'s.
;;
;; `#"(?i)a"` is how Clojure writes a case-insensitive regex, and JavaScript
;; has no such group: `(js/RegExp. "(?i)a")` throws. ClojureScript's own
;; reader goes through `re-pattern`, which lifts a leading `(?flags)` into
;; the RegExp's flags. The resolver called the constructor, so the literal
;; was a read error; and the printer wrote `.-source` alone, so a RegExp
;; that did carry flags printed as one that did not — case-insensitive in,
;; case-sensitive out.
;; ---------------------------------------------------------------------------

#?(:cljs
   (deftest a-regex-literal-is-re-patterns
     (let [rd (fn [pattern] (first (clj-parser/clj->forms (str "#\"" pattern "\""))))
           outcome (fn [f] (try (let [re (f)] [:ok (.-source re) (.-flags re)])
                                (catch :default _ [:error])))]
       (doseq [pattern ["a" "(?i)a" "(?m)^a$" "(?s)a.b" "(?im)a" "(?u)a" "(?i)" "\\d+" "a|b"
                        "(?i" "a(?i)b" "(?q)a" "[" "(?x)a b"]]
         (testing pattern
           (is (= (outcome #(re-pattern pattern)) (outcome #(rd pattern))))))
       (testing "and it matches as written"
         (is (= "A" (re-find (rd "(?i)a") "A")))
         (is (nil? (re-find (rd "a") "A"))))
       (testing "in eval mode too"
         (is (= "i" (.-flags (first (clj-parser/clj->forms "#\"(?i)a\"" {:mode :eval})))))))))

#?(:cljs
   (deftest a-regex-prints-with-its-flags
     (doseq [pattern ["a" "(?i)a" "(?im)^a$" "(?s)a.b" "\\d+"]]
       (testing pattern
         (let [re (re-pattern pattern)
               printed (values/emit-regex-str re)
               back (first (clj-parser/clj->forms printed))]
           (is (= [(.-source re) (.-flags re)] [(.-source back) (.-flags back)]) printed))))
     (is (= "#\"(?i)a\"" (values/emit-regex-str (re-pattern "(?i)a"))))
     (is (= "#\"a\"" (values/emit-regex-str (re-pattern "a"))))
     (testing "a flag Clojure cannot write is not written"
       (is (= "#\"(?i)a\"" (values/emit-regex-str (js/RegExp. "a" "gi")))))))

;; ---------------------------------------------------------------------------
;; Phase 6, H13: on ClojureScript `#inst` is `cljs.reader`'s.
;;
;; The resolver built the instant with `(js/Date. s)`, which is JavaScript's
;; date parser and not the reader's: a timestamp with no offset is LOCAL
;; time there (UTC in Clojure and in `cljs.reader`), the 30th of February
;; is the 1st of March, `"1"` is the year 2001, and `#inst 0` is the epoch.
;; One source, two instants, depending on the machine's time zone.
;; `cljs.reader/read-date` validates every field and is what ClojureScript
;; itself reads `#inst` with.
;; ---------------------------------------------------------------------------

#?(:cljs
   (deftest an-inst-literal-is-cljs-readers
     (let [rd (fn [mode src] (first (clj-parser/clj->forms src {:mode mode})))
           ;; The reader ClojureScript has registered for the tag. The
           ;; function itself, `cljs.reader/read-date`, is private.
           read-date (get @cljs-reader/*tag-table* 'inst)
           outcome (fn [f] (try [:ok (.getTime (f))] (catch :default _ [:error])))]
       (doseq [s ["2020-01-01" "2020-01-01T00:00:00" "2020-01-01T00:00:00Z" "2020-01-01T12:30:00.123+02:00"
                  "2020" "2020-06" "2020-02-29" "2019-02-29" "2020-02-30" "2020-13-01" "2020-01-01T24:00:00"
                  "1" "" "x" "2020-01-01 00:00:00" "2020-1-1"]
               mode [:tooling :eval]]
         (testing (str mode " " (pr-str s))
           (is (= (outcome #(read-date s))
                  (outcome #(rd mode (str "#inst " (pr-str s))))))))
       (testing "a timestamp with no offset is UTC, whatever the machine's zone"
         (is (= 1577836800000 (.getTime (rd :tooling "#inst \"2020-01-01T00:00:00\"")))))
       (testing "only a string"
         (doseq [src ["#inst 0" "#inst :a" "#inst [2020]" "#inst nil"]]
           (is (thrown? js/Error (rd :tooling src)) src)
           (is (thrown? js/Error (rd :eval src)) src)))
       (testing "the error names its place once"
         (let [msg (try (rd :tooling "[1\n #inst \"2020-02-30\"]") (catch :default e (ex-message e)))]
           (is (re-find #"2020-02-30" msg))
           (is (= 1 (count (re-seq #"line 2" msg))) msg))))))

#?(:cljs
   (deftest a-uuid-literal-is-cljs-readers
     (let [rd (fn [src] (first (clj-parser/clj->forms src)))]
       (is (= ((get @cljs-reader/*tag-table* 'uuid) "ABCDEF00-0000-0000-0000-000000000000")
              (rd "#uuid \"ABCDEF00-0000-0000-0000-000000000000\"")))
       (is (thrown? js/Error (rd "#uuid 1"))))))

;; ---------------------------------------------------------------------------
;; From the adversarial review of Phase 6 (P6-R2, P6-R3, P6-R4, P6-R5): what
;; tooling builds, and what it must leave alone.
;; ---------------------------------------------------------------------------

#?(:clj (defn ->P6Fire [x] (throw (ex-info "a function that is no record's factory was called" {:x x}))))
#?(:clj (defrecord P6Prim [^long a ^double b]))

#?(:clj
   (deftest tooling-builds-a-record-only-from-whole-data
     (let [R "#meme.tools.clj.resolve_test.P6Rec"
           rd (fn [src] (first (clj-parser/clj->forms src)))]
       (testing "a splice or a conditional leaves the field count to the platform"
         ;; A deferred map is a record of the reader's own: it satisfies
         ;; `map?`, has keyword keys, and was poured into `create` — the
         ;; result was `P6Rec{:a nil, :items […], :qual-ns nil}` (P6-R2).
         (doseq [src [(str R "{#?@(:clj [:a 1])}") (str R "[#?@(:clj [1 2])]") (str R "[#?(:clj 1) 2]")]]
           (is (tagged-literal? (rd src)) src)))
       (testing "only the positional constructor: one argument a field"
         ;; A record class has constructors of more arities (metadata and
         ;; extension map), and they take anything. `P6Rec[1 2 3 4]` built a
         ;; record that threw ClassCastException when printed, or when read
         ;; under `^:m` (P6-R3).
         (doseq [src [(str R "[1 2 3 4]") (str R "[1 2 nil nil]") (str R "[1]")]]
           (is (tagged-literal? (rd src)) src)
           (is (string? (pr-str (rd src))) src)
           (is (map? (first (clj-parser/clj->forms (str "{" src " 1}")))) src)))
       (testing "what is whole is still built"
         (is (= (->P6Rec 1 2) (rd (str R "[1 2]"))))
         (is (= (->P6Rec 1 nil) (rd (str R "{:a 1}"))))
         (is (record? (rd (str R "{:a #?(:clj 1)}")))))
       (testing "a function named like a factory is not one"
         ;; Babashka's records are not classes, and the var `ns/->X` was
         ;; called for any tag `ns.X` (P6-R5).
         (is (tagged-literal? (rd "#meme.tools.clj.resolve_test.P6Fire[1]")))))))

#?(:bb nil
   :clj
   (deftest a-constructor-literal-inside-a-syntax-quote
     (let [ev (fn [src] (eval (first (clj-parser/clj->forms src {:mode :eval}))))]
       (testing "a record with primitive fields"
         ;; The expansion pours the fields onto a copy of the record with
         ;; every field nil — and a `long` field has no nil (P6-R4).
         (let [src "`#meme.tools.clj.resolve_test.P6Prim{:a 1 :b 2.0}"]
           (is (= (eval (read-string src)) (ev src)))))
       (testing "a class that is no record gets no sentinel of the reader's"
         ;; Only a record's fields are expanded (the documented divergence).
         ;; Any other class reads its data as a tag's is read: outside the
         ;; syntax-quote, where `~` is refused.
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?i)unquote"
                               (ev "(let [x 1] `#meme.tools.clj.resolve_test.P6Type[~x])")))
         ;; Jolt cannot evaluate a form that holds an object (JH-5).
         #?(:jolt (is (thrown? Throwable (ev "`#java.util.ArrayList[[a b]]")) "JH-5, now evaluated")
            :clj (let [v (ev "`#java.util.ArrayList[[a b]]")]
                   (is (= '[a b] (vec v)))))))))
