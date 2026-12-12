(ns meme.regression.errors-test
  "Scar tissue: error infrastructure and resolve error-wrapping regression tests.
   Every test here prevents a specific bug from recurring."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [meme.tools.clj.errors]
            [meme.tools.clj.resolve :as resolve]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.parser.api :as clj-parser]
            [m1clj-lang.api :as lang]))

;; ---------------------------------------------------------------------------
;; B5/B6: source-context nil/empty guards.
;; Bug: source-context threw NPE on nil source, returned truthy "" on empty.
;; ---------------------------------------------------------------------------

(deftest source-context-edge-cases
  (testing "nil source returns nil"
    (is (nil? (meme.tools.clj.errors/source-context nil 1))))
  (testing "empty source returns nil"
    (is (nil? (meme.tools.clj.errors/source-context "" 1))))
  (testing "blank source returns nil"
    (is (nil? (meme.tools.clj.errors/source-context "   " 1)))))

;; ---------------------------------------------------------------------------
;; Bug: error gutter misalignment when secondary line has more digits.
;; ---------------------------------------------------------------------------

(deftest error-gutter-width-spans-all-lines
  (testing "gutter width accommodates secondary line numbers wider than primary"
    (let [source (str/join "\n" (concat (repeat 999 "x") ["error-line"]))
          e (ex-info "test error"
                     {:line 5 :col 1
                      :secondary [{:line 1000 :col 1 :label "related"}]})
          result (meme.tools.clj.errors/format-error e source)]
      (is (re-find #"   5 \|" result) "primary line padded to 4-wide gutter")
      (is (re-find #"1000 \|" result) "secondary line fits in gutter"))))

;; ---------------------------------------------------------------------------
;; read-string errors include source location context.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest read-string-errors-include-location
     (testing "malformed number includes location"
       (let [e (try (lang/m1clj->forms "1/")
                    nil
                    (catch Exception e e))]
         (is (some? e))
         (is (= 1 (:line (ex-data e))))
         (is (= 1 (:col (ex-data e))))
         (is (re-find #"Invalid number" (ex-message e)))))
     (testing "malformed regex includes location"
       (let [e (try (lang/m1clj->forms "#\"[unclosed\"")
                    nil
                    (catch Exception e e))]
         (is (some? e))
         (is (= 1 (:line (ex-data e))))
         (is (re-find #"Invalid regex" (ex-message e)))))))

;; ---------------------------------------------------------------------------
;; Opaque-form read-string errors must include meme source location.
;; ---------------------------------------------------------------------------

(deftest namespaced-map-errors-include-location
  (testing "malformed namespaced map has :line/:col in ex-data"
    (let [ex (try (lang/m1clj->forms "#:ns{:a}")
                  (catch #?(:clj Exception :cljs :default) e e))]
      (is (some? ex))
      (is (:line (ex-data ex)))
      (is (:col (ex-data ex))))))

;; ---------------------------------------------------------------------------
;; B1: tagged-literal CLJS guard.
;; Bug: tagged-literal function called unconditionally on CLJS, producing a
;; raw ReferenceError instead of a helpful meme error.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; B10: #=() read-eval blocked in all contexts.
;; Bug: originally, opaque-region functions called clojure.core/read-string
;; without binding *read-eval* to false, allowing #=() to execute at read time.
;; Fix: all forms are now parsed natively by the recursive-descent parser,
;; which does not recognize #= as a dispatch form — it is rejected at scan time.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest read-eval-blocked-in-opaque-forms
     (testing "#=() blocked in syntax-quote"
       (is (thrown? Exception (lang/m1clj->forms "`(#=(+ 1 2))"))))
     (testing "#=() blocked in namespaced map"
       (is (thrown? Exception (lang/m1clj->forms "#:ns{:k #=(+ 1 2)}"))))
     (testing "#=() blocked in reader conditional"
       (is (thrown? Exception (lang/m1clj->forms "#?(:clj #=(+ 1 2))"))))))

;; ---------------------------------------------------------------------------
;; S1: clj->forms executed #=() at read time — no *read-eval* binding.
;; Every other host-reader call bound *read-eval* false, but clj->forms
;; and dogfood_test/read-clj-forms did not.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest read-eval-blocked-in-clj->forms
     (testing "#=() blocked in clj->forms"
       (is (thrown? Exception (lang/clj->forms "#=(+ 1 2)"))))
     (testing "normal Clojure still reads fine"
       (is (= '[(+ 1 2)] (lang/clj->forms "(+ 1 2)"))))))

;; ---------------------------------------------------------------------------
;; Scanner vs display line model: CRLF bridge in format-error.
;; The scanner line model (line-col->offset) treats \r as a regular column.
;; The display model (source-context via str/split-lines) strips \r from
;; \r\n pairs. format-error bridges these — caret must not overrun the
;; displayed line when scanner col exceeds display line length.
;; ---------------------------------------------------------------------------

(deftest format-error-crlf-caret-clamp
  (testing "caret clamped to display line length on CRLF source"
    ;; Scanner sees line 1 as [f o o \r] (4 cols), but display shows "foo" (3 chars).
    ;; A col pointing at \r (col 4) should not produce a caret past "foo".
    (let [e (ex-info "bad" {:line 1 :col 4})
          source "foo\r\nbar"
          result (meme.tools.clj.errors/format-error e source)]
      (is (re-find #"foo" result))
      ;; Caret at col 4 is clamped to col 4 (inc display-len=3+1=4), which is
      ;; one past "foo" — acceptable for exclusive end position
      (is (re-find #"\^" result))))
  (testing "span underline clamped on CRLF source"
    ;; end-col 5 would overrun "foo" (3 chars) — should be clamped
    (let [e (ex-info "bad" {:line 1 :col 3 :end-col 5})
          source "foo\r\nbar"
          result (meme.tools.clj.errors/format-error e source)]
      (is (re-find #"foo" result))
      ;; Span from col 3 to clamped end-col 4: single ~ or ^
      (is (re-find #"\| +[~^]" result))))
  (testing "normal LF source unaffected by clamp"
    (let [e (ex-info "bad" {:line 1 :col 1 :end-col 4})
          source "foo\nbar"
          result (meme.tools.clj.errors/format-error e source)]
      (is (re-find #"~~~" result)))))

#?(:cljs
   (deftest tagged-literal-cljs-defaults-resolve
     (testing "#uuid resolves to a cljs.core/UUID on CLJS"
       (let [v (first (lang/m1clj->forms
                        "#uuid \"550e8400-e29b-41d4-a716-446655440000\""))]
         (is (uuid? v))))
     (testing "#inst resolves to a js/Date on CLJS"
       (let [v (first (lang/m1clj->forms "#inst \"2024-01-15T10:30:00.000-00:00\""))]
         (is (instance? js/Date v))))
     (testing "unknown tags fall back to a TaggedLiteral"
       (let [v (first (lang/m1clj->forms "#mytag \"data\""))]
         (is (tagged-literal? v))
         (is (= 'mytag (:tag v)))
         (is (= "data" (:form v)))))
     (testing "malformed #inst surfaces a meme error with line/col"
       (let [e (try (lang/m1clj->forms "#inst \"not-a-date\"")
                    nil
                    (catch :default e e))]
         (is (some? e))
         (is (re-find #"#inst" (.-message e)))))))

;; ---------------------------------------------------------------------------
;; CLJS-only: a number format ClojureScript has no value for must never be
;; silently truncated. Read for evaluation it is an error that names the
;; format. A tooling form keeps the token and holds no number (H11): the
;; literal may sit in a `:clj` branch of a file that is only being formatted.
;; ---------------------------------------------------------------------------

;; D-8 (2026-12-08) reversed this: each is read, with the value
;; ClojureScript's own reader gives it and its notation kept.
#?(:cljs
   (deftest cljs-number-formats-are-read-not-refused
     (doseq [[src value] [["42N" 42] ["42M" 42] ["1/2" 0.5] ["0xFF" 255] ["2r1010" 10] ["010" 8]]]
       (testing src
         (is (= [value] (lang/m1clj->forms src {:mode :eval})))
         (let [[form] (lang/m1clj->forms src)]
           (is (= src (:raw form)) "the token is kept")
           (is (= value (:value form)) "beside its value"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: error message quality improvements
;; ---------------------------------------------------------------------------

;; NOTE: The pipeline now validates duplicate map keys and set elements
;; at read time, matching Clojure's behavior.

(deftest unclosed-reader-conditional-has-context
  (testing "unclosed #?( is :incomplete"
    (let [e (try (lang/m1clj->forms "#?(:clj 1")
                 nil
                 (catch #?(:clj Exception :cljs js/Error) e e))]
      (is (:incomplete (ex-data e)))
      (is (re-find #"[Uu]nclosed|end of input" (ex-message e))))))

;; NOTE: The experimental pipeline's #_ handling inside syntax-quote differs.
;; `[~#_ x] — #_ consumes x, ~ gets nil. This produces a CljSyntaxQuote
;; wrapping [CljUnquote{nil}] which is valid at parse time.
(deftest unquote-discard-in-syntax-quote
  ;; F5. This used to read as "#_ consumes x, ~ unquotes nil", which was the
  ;; defect: `#_` is not a value, so `~` binds PAST it. With nothing left in
  ;; the vector for `~` to take, the read runs to the closing bracket.
  ;; Measured, `clojure.core/read-string` raises "EOF while reading, expected
  ;; ] to match [" on the same input — so this is parity, not a new refusal.
  (testing "`[~#_ x] leaves ~ with no operand and the vector unclosed"
    (let [e (try (lang/m1clj->forms "`[~#_ x]") nil
                 (catch #?(:clj Throwable :cljs :default) ex ex))]
      (is (some? e))
      (is (true? (:incomplete (ex-data e)))
          "the REPL keeps reading rather than reporting a syntax error")))
  (testing "and with a real operand after the discard it unquotes that"
    ;; Oracle: `[~#_x y] is the unquote of y.
    (is (= ['y] (mapv :form (filter forms/unquote?
                                    (:form (first (lang/m1clj->forms "`[~#_x y]")))))))))

;; NOTE: The experimental pipeline wraps multiple #() body forms in (do ...)
;; rather than rejecting. This matches Clojure's behavior where #(a b) =
;; (fn [] (do a b)), but it differs from the classic pipeline which rejected.
(deftest anon-fn-multi-body-wraps-in-do
  (testing "#() with two expressions wraps in do"
    (is (= '[(fn* [] (do 1 2))] (lang/m1clj->forms "#(1 2)")))))

#?(:clj
   (deftest unicode-escape-in-string-reports-count
     (testing "truncated \\u in string includes digit count"
       (let [e (try (lang/m1clj->forms "\"\\u41\"")
                    nil
                    (catch Exception e e))]
         ;; In Clojure's words since W13.
         (is (re-find #"Invalid character length: 2, should be: 4" (ex-message e))
             "should report how many hex digits were found")))))

;; ---------------------------------------------------------------------------
;; RT6-F: Surrogates now accepted in strings (matches Clojure's reader).
;; Clojure's read-string accepts "\uD800" without error.
;; ---------------------------------------------------------------------------

(deftest surrogate-unicode-escape-accepted
  (testing "\\uD800 (surrogate) is accepted to match Clojure"
    (is (some? (lang/m1clj->forms "\"\\uD800\""))))
  (testing "\\uDFFF (surrogate) is accepted to match Clojure"
    (is (some? (lang/m1clj->forms "\"\\uDFFF\""))))
  (testing "valid unicode escapes still work"
    (is (some? (lang/m1clj->forms "\"\\u0041\"")))
    (is (some? (lang/m1clj->forms "\"\\uFFFF\"")))))

;; Scar tissue (review B10f): the duplicate-key error message must show the
;; resolved/canonical value, not the CljRaw wrapper record.
(deftest duplicate-key-message-unwraps-raw-notation
  (testing "unicode-escaped char key collision shows the char, not CljRaw (portable)"
    (let [e (try (lang/m1clj->forms "{\\u0041 :a \\A :b}")
                 (catch #?(:clj Exception :cljs js/Error) ex ex))]
      (is (re-find #"Duplicate key" (ex-message e)))
      (is (not (str/includes? (ex-message e) "CljRaw")))))
  #?(:clj
     (testing "hex key collision shows the resolved number (JVM)"
       (let [e (try (lang/m1clj->forms "{0x1 :a 1 :b}")
                    (catch Exception ex ex))]
         (is (re-find #"Duplicate key: 1\b" (ex-message e)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC2b / Q1): a strict `:resolve-keyword` throws a reader-shaped
;; diagnostic — `Invalid token: ::nosuch/kw`, clojure.core's own wording. The
;; one thing it cannot know is WHERE in the source it happened.
;;
;; `resolve-auto-keyword` therefore re-throws it with line/col attached and its
;; data carried through, instead of wrapping it in the generic "Failed to
;; resolve keyword … — …" sentence. That sentence is still right for an
;; arbitrary resolver blowing up, and both arms are pinned here: the wrapping
;; one is what the structured arm must not regress into.
;;
;; Portable on purpose. The resolver that produces these lives in a `.clj`
;; (`meme.tools.clj.run`), but the re-throw is `.cljc` and any lang embedding
;; the toolkit can supply its own strict resolver on either platform.
;; ---------------------------------------------------------------------------

(defn- strict-stub
  "Stand-in for meme.tools.clj.run/default-resolve-keyword's failure arm."
  [raw]
  (throw (ex-info (str "Invalid token: " raw)
                  {:type :m1clj/resolver-error :token raw :alias "nosuch"})))

(deftest resolver-error-keeps-its-message-and-gains-a-location
  (let [e (try (resolve/resolve-auto-keyword "::nosuch/kw" {:line 3 :col 7} strict-stub)
               (catch #?(:clj Exception :cljs js/Error) ex ex))]
    (testing "the resolver's own wording survives, with the position appended"
      (is (= "Invalid token: ::nosuch/kw (line 3, col 7)" (ex-message e))))
    (testing "and is not buried under a second sentence"
      (is (not (str/includes? (ex-message e) "Failed to resolve"))))
    (testing "ex-data carries both the location and the resolver's own keys"
      ;; And the reader's mark, which `meme run` positions an error by (W36).
      (is (= {:type :m1clj/resolver-error :token "::nosuch/kw" :alias "nosuch"
              :line 3 :col 7 :meme.tools.clj.errors/reader-error true}
             (ex-data e))))))

(deftest a-resolver-that-is-not-reader-shaped-still-gets-the-context-sentence
  (testing "an arbitrary resolver failure is not a reader diagnostic"
    (let [boom (fn [_] (throw (ex-info "database is on fire" {:type :unrelated})))
          e (try (resolve/resolve-auto-keyword "::x" {:line 1 :col 1} boom)
                 (catch #?(:clj Exception :cljs js/Error) ex ex))]
      (is (= "Failed to resolve keyword ::x — database is on fire (line 1, col 1)"
             (ex-message e))))))

(deftest namespaced-map-alias-error-does-not-name-the-synthetic-probe
  ;; `#::alias{…}` is resolved by probing with the keyword `::alias/_`, which
  ;; the user never wrote. Reporting `Invalid token: ::nosuch/_` would leak an
  ;; implementation detail into a diagnostic. Clojure has its own message for
  ;; this position — `Unknown auto-resolved namespace alias: nosuch` — and it
  ;; is what we emit.
  (let [e (try (resolve/resolve-namespaced-map-alias "nosuch" strict-stub {:line 2 :col 5})
               (catch #?(:clj Exception :cljs js/Error) ex ex))]
    (is (= "Unknown auto-resolved namespace alias: nosuch (line 2, col 5)" (ex-message e)))
    (is (not (str/includes? (ex-message e) "::nosuch/_")))
    (is (= "nosuch" (:alias (ex-data e)))))
  (testing "a resolver that succeeds is untouched"
    (is (= "clojure.string"
           (resolve/resolve-namespaced-map-alias
             "s" (fn [_] :clojure.string/_) {:line 1 :col 1}))))
  (testing "and with no resolver at all the alias is still returned verbatim"
    (is (= "nosuch" (resolve/resolve-namespaced-map-alias "nosuch" nil {:line 1 :col 1})))))

;; ---------------------------------------------------------------------------
;; W14. An escape error in a string or a regex was reported at the token's
;; start: `\d` on the fourth line of a docstring was at its opening quote.
;; It is at the escape, newline-aware, and in a regex at the index the
;; JVM's pattern compiler names. Clojure reports the line the escape is on
;; (its column is after the bad character).
;; ---------------------------------------------------------------------------

(deftest an-escape-error-is-at-the-escape
  (let [where (fn [src]
                (try (lang/m1clj->forms src) nil
                     (catch #?(:clj Exception :cljs :default) e
                       [(:line (ex-data e)) (:col (ex-data e))])))]
    (doseq [[src at no-oracle] [["\"x\n  \\q\"" [2 3]]
                                ["\"x\n  \\u-1\"" [2 3]]
                                ["f(\n \"ab\ncd \\400\")" [3 4]]
                                ["\"a\r\nb\\18\"" [2 2]]
                                ["\"a\rb\\q\"" [2 2]]
                                ;; Not Clojure's line: U+2028 is a line break to the
                                ;; toolkit (design-decisions), and `read` reads one form.
                                ["\"a\u2028b \\uZZ\"" [2 3] :toolkit-lines]
                                ["\"\\u0041\" \"q\\z\"" [1 12] :two-forms]
                                ["defn(f\n  \"Doc.\n   More.\n   A \\d here.\"\n  [] 1)" [4 6]]]]
      (is (= at (where src)) src)
      #?(:clj (when-not no-oracle
                 (is (= (first at)
                       (try (read (clojure.lang.LineNumberingPushbackReader.
                                    (java.io.StringReader. (str/replace src #"^defn\(f|^f\(" "(f"))))
                            nil
                            (catch Exception e (-> e ex-data :clojure.error/line))
                            (catch Throwable _ :no-line)))
                    (str "Clojure's line: " src)))))
    #?(:clj
       (testing "a regex: at the pattern compiler's index"
         (is (= [2 5] (where "#\"a\n  b\\q\"")))
         (is (= [2 7] (where "x\n  #\"\\u-1\"")))))))

;; ---------------------------------------------------------------------------
;; W27. Some lowering errors were placed at the enclosing node, not at the
;; child they are about: a bad marker in a chain at the outermost `^`, a bad
;; feature at the `#?` (and a `%01` at the `#(`, placed at its token by
;; W32). Each is at the child, on the line Clojure reports (its column is
;; after the form).
;;
;; A duplicate key was at the map or set's start too. W27 put it at the key
;; written again, which agreed with Clojure only where the collection closed
;; on that key's line: Clojure builds the collection once it has read the
;; closing delimiter, and reports a duplicate there (Phase E review 5). It
;; is at the closing delimiter, a spliced key's included.
;; ---------------------------------------------------------------------------

(deftest a-lowering-error-is-at-the-child
  (let [where (fn [src mode]
                (try (clj-parser/clj->forms src (cond-> {:mode mode}
                                                  (= :eval mode) (assoc :read-cond :allow)))
                     nil
                     (catch #?(:clj Exception :cljs :default) e
                       [(:line (ex-data e)) (:col (ex-data e))])))]
    (doseq [[src mode at] [["^:a\n ^1 x" :tooling [2 3]]
                           ["[a\n ^1 x]" :tooling [2 3]]
                           ["#?(:no-such 1\n  \"bad\" 2)" :eval [2 3]]
                           ["#?(:no-such 1\n  :else 2)" :eval [2 3]]
                           ["{:a 1\n :a 2}" :tooling [2 6]]
                           ["#{1\n 1}" :tooling [2 3]]
                           ["^{:a 1\n :a 2} x" :tooling [2 6]]
                           ["#:a{:b 1\n :b 2}" :tooling [2 6]]
                           ["{:a 1 :b 2\n :b 3 :a 4}" :tooling [2 11]]
                           ["{0xFF 1\n 255 2}" :eval [2 7]]
                           ["{:a 1 #?(:no-such :q)\n :a 2}" :eval [2 6]]
                           ["{:a 1\n :a 2\n :b 3}" :tooling [3 6]]
                           ["#{1\n 1\n 2}" :tooling [3 3]]
                           ["{:a 1 :a 2\n}" :tooling [2 1]]
                           ["^{:a 1\n :a 2\n} x" :eval [3 1]]
                           ["#:a{:b 1\n :b 2\n}" :eval [3 1]]
                           ["{:a 1\n #?@(:no-such [] :default [:b 2\n :a 3])}" :eval [3 8]]]]
      (is (= at (where src mode)) src)
      #?(:clj (let [host-line (try (read {:read-cond :allow}
                                         (clojure.lang.LineNumberingPushbackReader.
                                           (java.io.StringReader. src)))
                                   nil
                                   (catch Exception e (-> e ex-data :clojure.error/line)))]
                ;; Jolt reports an error inside a form at the form's first line
                ;; (doc/jolt-gaps.md, JR-26), and reads past a string feature
                ;; to the end of input (JR-27).
                #?(:jolt (is (not= (first at) host-line)
                             (str src ": " (if (str/includes? src "\"bad\"") "JR-27" "JR-26")
                                  " is closed, delete the gap"))
                   :clj (is (= (first at) host-line) (str "Clojure's line: " src))))))))
