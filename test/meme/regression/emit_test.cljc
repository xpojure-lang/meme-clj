(ns meme.regression.emit-test
  "Scar tissue: printer and formatter regression tests.
   Every test here prevents a specific bug from recurring."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [m1clj-lang.api :as lang]
            [m2clj-lang.api :as m2]
            [clj-lang.api :as clj-lang]
            [clj-lang.formatter.flat :as clj-flat]
            [clj-lang.formatter.canon :as clj-canon]
            [meme.tools.clj.parser.api :as clj-parser]
            [m1clj-lang.formatter.flat :as fmt-flat]
            [m1clj-lang.formatter.canon :as fmt-canon]
            [meme.tools.clj.values :as values]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.stages :as stages]
            [m1clj-lang.grammar :as grammar]))

;; ---------------------------------------------------------------------------
;; Scar tissue: quoted lists print correctly in both sugar and call modes.
;; Sugar mode (:m1clj/sugar true) emits 'f(x y).
;; Call mode (no tag) emits quote(f(x y)).
;; Both roundtrip through the reader.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Empty list prints as (): not "nil()".
;; Bug: print-form on empty list produced "nil()" which re-reads as (nil).
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; B4: #() printer drops surplus % params.
;; Bug: (fn [%1 %2] (inc %1)) printed as #(inc(%1)) — silent arity change.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; C3: a comment immediately before a CLOSING delimiter was silently dropped
;; by the lossless formatter (the AST carried it nowhere). Fix: the build pass
;; copies the close token's trivia to a :close-trivia record field, and the
;; printer emits it on its own line before the delimiter (forcing a break).
;; Scar: the comment survives a source-driven format round-trip and the forms
;; are unchanged. Per-guest emission scars live in each guest's test tree.
;; ---------------------------------------------------------------------------

(deftest close-comment-before-delimiter-not-dropped
  (testing "comment before a closing delimiter survives format-m1clj"
    (doseq [src ["[1 2 3\n ;; tail\n]"
                 "f(a b\n ;; tail\n)"
                 "{:a 1\n ;; tail\n}"
                 "#?(:clj 1\n ;; tail\n)"]]
      (let [out (lang/format-m1clj src nil)]
        (is (re-find #";; tail" out) (str "comment dropped: " src))
        (is (= (lang/m1clj->forms src) (lang/m1clj->forms out))
            (str "forms changed: " src))))))

(deftest anon-fn-surplus-params-not-dropped
  (testing "fn with surplus % params in the form path prints as fn(...)"
    (let [form '(fn [%1 %2] (inc %1))
          printed (fmt-flat/format-form form)]
      (is (not (str/starts-with? printed "#("))
          "surplus params must not emit #() shorthand")
      (is (= form (first (lang/m1clj->forms printed)))
          "roundtrip must preserve arity")))
  (testing "form path always emits (fn ...) — #() sugar requires AST"
    (let [form '(fn [%1] (inc %1))
          printed (fmt-flat/format-form form)]
      (is (not (str/starts-with? printed "#("))
          "without an AST node, fn always emits fn() form")
      (is (= form (first (lang/m1clj->forms printed)))
          "roundtrip must preserve form"))))

;; ---------------------------------------------------------------------------
;; Bug: max-percent-n recursed into nested fn bodies, so
;; (fn [%1] (fn [%1] %1)) was printed as #(#(%1)) — the outer fn
;; incorrectly detected %1 from the inner fn's body and used #() shorthand.
;; Reader re-read this as (fn [] (fn [%1] %1)) — arity lost.
;; Fix: skip (fn ...) forms in max-percent-n, mirroring find-percent-params.
;; ---------------------------------------------------------------------------

(deftest anon-fn-nested-fn-not-counted
  (testing "(fn [%1] (fn [%1] %1)) — form path emits fn()"
    (let [form '(fn [%1] (fn [%1] %1))
          printed (fmt-flat/format-form form)]
      (is (not (str/starts-with? printed "#("))
          "form path always emits fn() form")
      (is (= form (first (lang/m1clj->forms printed)))
          "roundtrip must preserve outer arity")))
  (testing "source-driven format-m1clj reproduces #() from #() input"
    (is (= "#(inc(%1))" (lang/format-m1clj "#(inc(%1))" nil)))))

;; ---------------------------------------------------------------------------
;; Quote roundtrips — both sugar and call paths.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: canon formatter head-line args must respect width.
;; Bug: pp-call-smart always printed head-line args flat.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest canon-head-line-args-respect-width
     (testing "long if-condition falls back to body when it exceeds width"
       (let [form '(if (and (> x 100) (< y 200) (not= z 0) (pos? w)) (body1) (body2))
             result (fmt-canon/format-form form {:width 40})]
         (is (not (re-find #"if\(and" result))
             "long condition should not stay on head line")
         (doseq [line (str/split-lines result)]
           (is (<= (count line) 42)
               (str "line exceeds width: " (pr-str line))))))
     (testing "short if-condition stays on head line when multi-line needed"
       (let [form '(if (> x 0) (do-something-with x) (do-something-else y))
             result (fmt-canon/format-form form {:width 40})]
         (is (re-find #"if\( >" result)
             "short condition should stay on head line")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: canon formatter map value column must use actual key width.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest canon-map-value-column-uses-actual-key-width
     (testing "map value indentation based on actual key width, not flat width"
       (let [form {:k '(some-long-function arg1 arg2 arg3 arg4 arg5)}
             result (fmt-canon/format-form form {:width 40})
             lines (str/split-lines result)]
         (is (some? result))
         (is (> (count lines) 1) "should be multi-line")))))

;; ---------------------------------------------------------------------------
;; Bug: pp-map underestimated val-col for single-line keys.
;; val-col omitted inner-col, so values got more horizontal space than
;; they actually had, printing flat when they should break.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest canon-map-value-column-includes-indent
     (testing "map value breaks when key + indent + value exceed width"
       (let [form (sorted-map :k '(fff arg1 arg2 arg3 arg4 a) :z 1)
             result (fmt-canon/format-form form {:width 30})
             lines (str/split-lines result)]
         (is (> (count lines) 1) "map should be multi-line")
         (doseq [line lines]
           (is (<= (count line) 34)
               (str "line exceeds width: " (pr-str line))))))))

;; ---------------------------------------------------------------------------
;; Bug: canon formatter silently dropped metadata on multi-line call forms.
;; ---------------------------------------------------------------------------

(deftest canon-metadata-on-multi-line-forms
  (testing "^:private preserved on multi-line call"
    (let [form (with-meta '(defn foo [x] x) {:private true})
          result (fmt-canon/format-form form {:width 10})]
      (is (re-find #"^\^:private" result))))
  (testing "^:private preserved on flat call"
    (let [form (with-meta '(defn foo [x] x) {:private true})
          result (fmt-canon/format-form form {:width 200})]
      (is (re-find #"^\^:private" result))))
  (testing "^String type tag preserved"
    (let [form (with-meta '(defn foo [x] x) {:tag 'String})
          result (fmt-canon/format-form form {:width 10})]
      (is (re-find #"^\^String" result))))
  (testing "^{:doc ...} map metadata preserved"
    (let [form (with-meta '(defn foo [x] x) {:doc "hello"})
          result (fmt-canon/format-form form {:width 10})]
      ;; L12: metadata maps now participate in width-aware layout, so at narrow
      ;; widths the map may break across lines. The key assertion: ^{ is present.
      (is (re-find #"^\^" result))
      (is (re-find #":doc" result))))
  (testing "^{:doc ...} map metadata flat at wide width"
    (let [form (with-meta '(defn foo [x] x) {:doc "hello"})
          result (fmt-canon/format-form form {:width 200})]
      (is (re-find #"^\^\{:doc" result))))
  (testing "metadata on non-call forms (vector)"
    (let [form (with-meta [1 2 3] {:tag 'ints})
          result (fmt-canon/format-form form {:width 10})]
      (is (re-find #"^\^ints" result)))))

;; ---------------------------------------------------------------------------
;; Bug: comment lines from :m1clj/leading-trivia metadata emitted at column 0 inside nested
;; multi-line blocks.
;; ---------------------------------------------------------------------------

(deftest canon-comment-indentation-in-nested-blocks
  (testing "single comment indented to match body"
    (let [src "foo(bar()\n  ; single\n  baz())"
          result (lang/format-m1clj src {:width 10})
          lines (str/split-lines result)]
      (is (= "  ; single" (nth lines 2)))))
  (testing "multiple comment lines all indented"
    (let [src "foo(bar()\n  ; line 1\n  ; line 2\n  baz())"
          result (lang/format-m1clj src {:width 10})
          lines (str/split-lines result)]
      (is (= "  ; line 1" (nth lines 2)))
      (is (= "  ; line 2" (nth lines 3)))))
  (testing "original whitespace stripped and re-indented"
    (let [src "foo(bar()\n    ; deep\n  baz())"
          result (lang/format-m1clj src {:width 10})
          lines (str/split-lines result)]
      (is (= "  ; deep" (nth lines 2)))))
  (testing "top-level comments unchanged"
    (let [src "; top\nfoo(x)"
          result (lang/format-m1clj src nil)]
      (is (str/starts-with? result "; top\n")))))

;; ---------------------------------------------------------------------------
;; Bug: canon formatter rendered deferred :: keywords as clojure.core/read-string(...)
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest canon-deferred-auto-keyword-not-corrupted
     (testing "::foo preserved at narrow width"
       (is (= "::foo"
              (fmt-canon/format-form (forms/deferred-auto-keyword "::foo") {:width 4}))))
     (testing "::keyword preserved when nested deeply"
       (let [result (fmt-canon/format-form
                     (list 'def 'x (forms/deferred-auto-keyword "::long-keyword"))
                     {:width 20})]
         (is (re-find #"::long-keyword" result))
         (is (not (re-find #"clojure.core/read-string" result)))))
     (testing ":: keyword roundtrips through canon formatter"
       (let [src "def(x ::my-key)"
             forms (lang/m1clj->forms src)
             formatted (fmt-canon/format-forms forms {:width 10})
             re-read (lang/m1clj->forms formatted)]
         (is (= forms re-read))))))

;; ---------------------------------------------------------------------------
;; Bug: canon formatter lost reader-sugar notation (@, #', ')
;; ---------------------------------------------------------------------------

;; Syntactic-lens transparency: reader sugar must survive source-driven canon
;; formatting. format-m1clj is portable (.cljc), so these run on JVM, bb, and
;; CLJS — the lens claim is verified on every tier, not just the JVM.
(deftest canon-preserves-deref-sugar
  (testing "@atom sugar preserved through source-driven canon (AST path)"
    (let [result (lang/format-m1clj "@my-very-long-atom-name" {:width 10})]
      (is (str/starts-with? result "@"))
      (is (not (str/includes? result "clojure.core/deref")))))
  (testing "clojure.core/deref(x) call form prints structurally in form path"
    (let [form (list 'clojure.core/deref 'my-atom)
          result (fmt-canon/format-form form {:width 10})]
      (is (str/includes? result "clojure.core/deref(")))))

(deftest canon-preserves-var-sugar
  (testing "#'sym sugar preserved through source-driven canon (AST path)"
    (let [result (lang/format-m1clj "#'some.ns/my-var" {:width 5})]
      (is (str/starts-with? result "#'"))
      (is (not (str/includes? result "var(")))))
  (testing "var(x) call form prints structurally in form path"
    (let [form (list 'var 'some.ns/my-var)
          result (fmt-canon/format-form form {:width 5})]
      (is (str/includes? result "var(")))))

(deftest canon-preserves-quote-sugar
  (testing "'sym sugar preserved through source-driven canon (AST path)"
    (let [result (lang/format-m1clj "'my-long-symbol-name" {:width 5})]
      (is (str/starts-with? result "'"))
      (is (not (str/includes? result "quote(")))))
  (testing "(quote x) form-path renders structurally as a call"
    (let [form (list 'quote 'my-long-symbol-name)
          result (fmt-canon/format-form form {:width 5})]
      (is (str/starts-with? result "quote(")))))

;; ---------------------------------------------------------------------------
;; Bug: reader-conditional printer emitted S-expressions via pr-str.
;; Fix: walk inner forms with print-form to emit meme syntax.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest reader-conditional-prints-meme-syntax
     (testing "reader conditional inner forms use meme syntax"
       (let [rc (read-string {:read-cond :preserve} "#?(:clj (+ 1 2) :cljs (- 3 4))")
             printed (fmt-flat/format-form rc)]
         (is (= "#?(:clj +(1 2) :cljs -(3 4))" printed))))
     (testing "#?@ splicing variant"
       (let [rc (read-string {:read-cond :preserve} "#?@(:clj [1 2] :cljs [3 4])")
             printed (fmt-flat/format-form rc)]
         (is (= "#?@(:clj [1 2] :cljs [3 4])" printed))))
     (testing "reader conditional with nested calls"
       (let [rc (read-string {:read-cond :preserve} "#?(:clj (defn foo [x] x))")
             printed (fmt-flat/format-form rc)]
         (is (re-find #"defn\(" printed))))))

;; ---------------------------------------------------------------------------
;; Bug: nil/true/false as call heads produced unparseable meme output.
;; nil/true/false as list heads — the rule is purely syntactic.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: ' prefix sugar roundtrips for all inner form types.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: CljRaw in canon formatter was rendered as {:value N :raw "..."}.
;; ---------------------------------------------------------------------------

(deftest canon-meme-raw-renders-source-notation
  #?(:clj
     (testing "hex literal in canon formatter renders as 0xFF, not {:value 255 :raw ...}"
       (let [forms (lang/m1clj->forms "let([x 0xFF] x)")
             pp (lang/format-m1clj-forms forms)]
         (is (str/includes? pp "0xFF") "formatter must preserve hex notation")
         (is (not (str/includes? pp ":value")) "formatter must not leak CljRaw fields"))))
  (testing "scientific notation in canon formatter"
    (let [forms (lang/m1clj->forms "def(y 1e5)")
          pp (lang/format-m1clj-forms forms)]
      (is (str/includes? pp "1e5") "formatter must preserve scientific notation"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: canon formatter multi-line paths lost notation-preserving metadata.
;; ---------------------------------------------------------------------------

(deftest canon-preserves-anon-fn-sugar
  (testing "#() sugar preserved through source-driven canon (AST path)"
    (let [result (lang/format-m1clj "#(long-function(a b c d e f))" {:width 20})]
      (is (str/starts-with? result "#("))
      (is (not (str/includes? result "fn(")))))
  (testing "#() with short body stays flat — bare % preserved through AST"
    (let [result (lang/format-m1clj "#(inc(%))" {:width 80})]
      (is (= "#(inc(%))" result)))))

(deftest canon-preserves-namespaced-map
  (testing "#:ns{} prefix preserved through source-driven canon"
    (let [result (lang/format-m1clj "#:user{:name \"x\" :age 42 :email \"long@example.com\"}"
                                    {:width 20})]
      (is (str/starts-with? result "#:user{"))
      (is (not (re-find #"^\{" result)))))
  (testing "#::ns{} auto-resolve preserved through source-driven canon"
    (let [result (lang/format-m1clj "#::foo{:a 1 :b 2 :c \"a-very-long-value-here\"}"
                                    {:width 20})]
      (is (str/starts-with? result "#::foo{")))))

(deftest canon-preserves-meta-chain
  (testing "^:a ^:b chain preserved through source-driven canon (AST path)"
    (let [result (lang/format-m1clj "^:private ^:deprecated defn(foo [x] x)" {:width 30})]
      (is (str/starts-with? result "^:private ^:deprecated"))
      (is (not (str/includes? result "^{")))))
  (testing "single ^:key still works"
    (let [result (lang/format-m1clj "^:private defn(foo [x] x)" {:width 20})]
      (is (str/starts-with? result "^:private")))))

;; ---------------------------------------------------------------------------
;; Bug: regex patterns containing " printed unescaped.
;; ---------------------------------------------------------------------------

(deftest regex-quote-in-pattern-escaped
  (testing "regex from meme source with \\\" roundtrips"
    (let [forms (lang/m1clj->forms "#\"a\\\"b\"")
          printed (fmt-flat/format-forms forms)
          forms2 (lang/m1clj->forms printed)]
      (is (= #?(:clj (.pattern ^java.util.regex.Pattern (first forms))
                :cljs (.-source (first forms)))
             #?(:clj (.pattern ^java.util.regex.Pattern (first forms2))
                :cljs (.-source (first forms2)))))))
  #?(:clj
     (testing "programmatic regex with bare \" produces parseable output"
       (let [r (re-pattern "a\"b")
             printed (fmt-flat/format-form r)]
         (is (re-find #"^#\"" printed))
         (is (some? (lang/m1clj->forms printed)))
         (is (= (re-find r "a\"b")
                (re-find (first (lang/m1clj->forms printed)) "a\"b"))))))
  (testing "no double-escaping of already-escaped quotes"
    (let [forms (lang/m1clj->forms "#\"x\\\"y\"")
          printed (fmt-flat/format-forms forms)
          forms2 (lang/m1clj->forms printed)]
      (is (= #?(:clj (.pattern ^java.util.regex.Pattern (first forms))
                :cljs (.-source (first forms)))
             #?(:clj (.pattern ^java.util.regex.Pattern (first forms2))
                :cljs (.-source (first forms2)))))))
  #?(:clj
     (testing "even backslashes before quote: \\\\ + \" not misidentified as escaped quote"
       (let [r (re-pattern "a\\\\\"b")
             printed (fmt-flat/format-form r)
             forms (lang/m1clj->forms printed)]
         (is (some? forms) "printed regex should parse without error")
         (is (= (re-find r "a\\\"b")
                (re-find (first forms) "a\\\"b"))
             "regex behavior should be preserved")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: regex roundtrip matrix — an external audit suggested
;; emit-regex-str was mis-escaping backslashes.  It was not; the existing
;; code correctly roundtrips the full range of real-world regex shapes
;; (escapes, character classes, alternation, anchors, unicode).  This
;; test locks the matrix in so a future refactor of emit-regex-str
;; cannot silently break any of these cases.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest regex-roundtrip-matrix
     (doseq [[label p] [["escape: \\n (newline)"      #"\n"]
                        ["escape: \\d (digit class)"  #"\d+"]
                        ["literal: \\\\n (bs + n)"    #"\\n"]
                        ["four backslashes"           #"\\\\"]
                        ["escaped quote: \\\""        #"a\"b"]
                        ["char class"                 #"[a-z]+"]
                        ["alternation"                #"a|b"]
                        ["anchors"                    #"^foo$"]
                        ["empty pattern"              #""]
                        ["unicode escape"             #"\u00A0"]
                        ["named group"                #"(?<name>\w+)"]
                        ["non-capturing group"        #"(?:a|b)"]]]
       (testing label
         (let [printed (fmt-flat/format-form p)
               forms (lang/m1clj->forms printed)
               reparsed (first forms)]
           (is (some? reparsed) (str "printed output must parse: " printed))
           (is (instance? java.util.regex.Pattern reparsed)
               "reparsed form must be a Pattern")
           (is (= (.pattern ^java.util.regex.Pattern p)
                  (.pattern ^java.util.regex.Pattern reparsed))
               "pattern source must be identical after roundtrip"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: #() shorthand in :clj mode wrapped the body in extra parens.
;; (fn [%1] (+ %1 1)) with :m1clj/sugar printed as #((+ %1 1)) instead of
;; #(+ %1 1). In Clojure, #((f)) calls the result of (f) — different semantics.
;; Fix: unwrap the body list in :clj mode.
;; ---------------------------------------------------------------------------

(deftest anon-fn-clj-mode-no-double-parens
  (testing "single-arg #() through m1clj->clj (lossless via AST)"
    (is (= "#(+ %1 1)" (lang/m1clj->clj "#(+(%1 1))"))
        "#() body must not get extra parens in :clj mode"))
  (testing "multi-arg #() through m1clj->clj"
    (is (= "#(+ %1 %2)" (lang/m1clj->clj "#(+(%1 %2))"))
        "#() with multiple args must not get extra parens")))

;; ---------------------------------------------------------------------------
;; Scar tissue: #() with non-list body in :clj mode
;; ---------------------------------------------------------------------------
;; (fn [] 42) was emitted as #(42) in :clj mode, but in Clojure #(42) means
;; (fn [] (42)) — calling 42 as a function. Semantic corruption during
;; m1clj->clj conversion. Fix: reject #() shorthand for non-list bodies in
;; :clj mode; fall through to (fn ...) form.
;; ---------------------------------------------------------------------------

(deftest anon-fn-clj-mode-non-list-body
  (testing "m1clj->clj for #(42) — non-list body falls through to (fn ...)"
    (is (= "(fn* [] 42)" (lang/m1clj->clj "#(42)"))))
  (testing "m1clj->clj for #(identity) — non-list body falls through to (fn ...)"
    (is (= "(fn* [] identity)" (lang/m1clj->clj "#(identity)"))))
  (testing "m1clj->clj for #(:foo) — non-list body falls through to (fn ...)"
    (is (= "(fn* [] :foo)" (lang/m1clj->clj "#(:foo)"))))
  (testing "m1clj->clj preserves #() shorthand for list body"
    (is (= "#(+ %1 1)" (lang/m1clj->clj "#(+(%1 1))")))))

;; ---------------------------------------------------------------------------
;; Scar tissue: metadata stripping loses notation metadata
;; ---------------------------------------------------------------------------
;; When a form has both user metadata (^:foo) and internal notation metadata
;; (:m1clj/namespace-prefix, :m1clj/insertion-order, :m1clj/sugar), the printer stripped ALL metadata
;; via (with-meta form nil). This lost the notation keys, causing #:ns{} maps
;; to print with fully-qualified keys, sets to lose insertion order, and
;; quote sugar to be lost.
;; Fix: preserve forms/notation-meta-keys when stripping user metadata.
;; ---------------------------------------------------------------------------

(deftest metadata-stripping-preserves-notation
  (testing "^:validated #:user{} preserves namespaced-map notation through AST formatter"
    (let [printed (lang/format-m1clj "^:validated #:user{:name \"x\"}" nil)]
      (is (str/includes? printed "#:user{")
          "namespaced-map notation must survive metadata stripping")))
  (testing "quote sugar preserved with user metadata through AST formatter"
    (let [printed (lang/format-m1clj "^:foo 'x" nil)]
      (is (str/includes? printed "'x")
          "quote sugar must survive metadata stripping"))))

;; ---------------------------------------------------------------------------
;; F7: bare % was normalized to %1, losing the user's notation choice.
;; Bug: normalize-bare-percent converted % to %1 in the body for eval
;; correctness, but the printer always emitted %1 even when the user wrote %.
;; Fix: reader tags :m1clj/bare-percent in metadata; printer restores % from %1.
;; ---------------------------------------------------------------------------

;; The AST tier preserves bare `%` as written (sugar on the AST node).
;; Normalization to `%1` happens only in the eval-form path (where it's
;; needed for arity correctness). format-m1clj is the source-faithful
;; printer and therefore reproduces `%`.
(deftest bare-percent-notation-preserved
  (testing "#(inc(%)) round-trips preserving the user's bare %"
    (is (= "#(inc(%))" (lang/format-m1clj "#(inc(%))" nil))))
  (testing "#(+(%1 %2)) roundtrips preserving explicit %1"
    (is (= "#(+(%1 %2))" (lang/format-m1clj "#(+(%1 %2))" nil))))
  (testing "#(+(% %2)) preserves the mixed % / %2 spelling"
    (is (= "#(+(% %2))" (lang/format-m1clj "#(+(% %2))" nil)))))

;; ---------------------------------------------------------------------------
;; Bare % inside a #() body is uniformly normalized to %1 on roundtrip, in
;; agreement with bare-percent-notation-normalized and roundtrip-anon-fn-
;; sugar-preserved.
;;
;; Historical note: this test previously asserted that #(#{%}) round-tripped
;; verbatim while maps and syntax-quote bodies degraded to %1. That asymmetry
;; was accidental — walk-anon-fn-body's set branch rebuilt the set with stale
;; :m1clj/insertion-order metadata still pointing at the source `%`, which the
;; printer then emitted instead of the normalized `%1`. Once the walker began
;; refreshing set order via walk-meme-set, the set case aligned with the
;; map/syntax-quote behavior.
;; ---------------------------------------------------------------------------

(deftest bare-percent-in-nested-containers-preserved
  (testing "#({:a %}) preserves bare % through AST formatter"
    (is (= "#({:a %})" (lang/format-m1clj "#({:a %})" nil))))
  (testing "#(#{%}) preserves bare %"
    (is (= "#(#{%})" (lang/format-m1clj "#(#{%})" nil))))
  (testing "#(`~%) preserves bare %"
    (is (= "#(`~%)" (lang/format-m1clj "#(`~%)" nil)))))

;; ---------------------------------------------------------------------------
;; RT2-L13: flat/format-forms dropped trailing file comments.
;; canon/format-forms preserved them. Fix: flat now mirrors canon behavior.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: printer must not hang on infinite or very large lazy sequences.
;; RT3-F1: flat/format-form on (range) previously caused OOM.
;; ---------------------------------------------------------------------------

(deftest printer-handles-infinite-seq
  (testing "infinite lazy seq does not hang — produces bounded output"
    (let [result (fmt-flat/format-form (list 'foo (range)))]
      (is (string? result) "should produce a string, not hang")
      (is (str/starts-with? result "foo(") "should start with call head")))
  (testing "large lazy seq is bounded by *print-length*"
    (binding [*print-length* 5]
      (let [result (fmt-flat/format-form (cons '+ (range 1000)))]
        (is (string? result))
        (is (str/includes? result "...") "should contain truncation marker"))))
  (testing "small seq within bounds is not truncated"
    (let [result (fmt-flat/format-form '(+ 1 2 3))]
      (is (= "+(1 2 3)" result))
      (is (not (str/includes? result "...")) "should not be truncated"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: letfn uses n-head=0 formatting like let (RT3-F25)
;; ---------------------------------------------------------------------------

(deftest letfn-formatting-matches-let
  (testing "letfn flat output is correct"
    (let [form '(letfn [(f [x] (+ x 1)) (g [y] y)] (f (g 1)))
          result (fmt-flat/format-form form)]
      (is (str/starts-with? result "letfn("))
      (is (str/includes? result "f([x]") "should use vector-as-head for arity clauses")))
  (testing "letfn breaks at narrow width like let"
    (let [form '(letfn [(process [data] (map inc data)) (validate [x] (pos? x))] (validate (first (process items))))
          result (fmt-canon/format-form form 30)]
      (is (str/starts-with? result "letfn("))
      (is (str/includes? result "\n") "should break at narrow width"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: restore-bare-percent must skip nested fn bodies (D53)
;; Previously: inner fn's %1 was incorrectly restored to % by the outer #().
;; ---------------------------------------------------------------------------

;; Note: bare-% restoration was tied to the deleted :m1clj/bare-percent
;; metadata.  The AST tier captures % vs %1 in the source-driven path; the
;; eval-form path normalizes everything to %1 (correct for eval).

;; ---------------------------------------------------------------------------
;; Scar tissue: rewrite/emit preserves hex/octal notation via :raw (D65)
;; Previously: used (:value form) which lost notation (0xFF → 255).
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: layout at ##Inf must be O(n) not O(n²) (P1)
;; Previously: fits? traversed entire remaining work-list for every DocGroup.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: non-printable chars must emit as \uXXXX, not raw bytes
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest non-printable-chars-emit-as-unicode
     (testing "NUL emits as \\u0000"
       (is (= "\\u0000" (values/emit-char-str (char 0)))))
     (testing "BEL emits as \\u0007"
       (is (= "\\u0007" (values/emit-char-str (char 7)))))
     (testing "DEL emits as \\u007F"
       (is (= "\\u007F" (values/emit-char-str (char 127)))))
     (testing "regular chars still emit normally"
       (is (= "\\a" (values/emit-char-str \a)))
       (is (= "\\newline" (values/emit-char-str \newline))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: forms->m1clj must not crash on Var objects.
;; Bug: Vars implement IMeta but not IObj; with-meta threw ClassCastException.
;; Fix: changed IMeta check to IObj in printer's metadata branch.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest var-object-does-not-crash-printer
     (testing "forms->m1clj handles Var without crashing"
       (is (string? (lang/forms->m1clj [#'clojure.core/inc]))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: format-clj must preserve trailing comments
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: format-forms nil must throw consistently
;; ---------------------------------------------------------------------------

;; Known limitation: CLJS cannot distinguish 1.0 from 1 at the value level
;; (JavaScript has no integer/float type distinction). The emitter produces "1"
;; for both. A full fix requires parser-level notation preservation via CljRaw.
;; This test documents the JVM behavior as correct and CLJS as a known limitation.
;; ---------------------------------------------------------------------------
;; Scar tissue: format-m1clj drops reader-conditional branches (P0)
;; format-m1clj did not forward opts to m1clj->forms, so reader conditionals were
;; evaluated (losing the non-matching branch) during formatting.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Known limitation: symbols with whitespace/parens in name (C1)
;; Clojure has no escape syntax for symbols — pr-str returns the same as str.
;; Programmatically constructed symbols like (symbol "foo bar") cannot be
;; faithfully printed in any Clojure-based syntax. This test documents the
;; limitation rather than attempting to fix it.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Scar tissue: canon format-forms bare integer arg silently ignored (C3)
;; Passing integer instead of {:width n} produced default-width output.
;; ---------------------------------------------------------------------------

(deftest canon-format-width-as-integer
  (testing "integer arg treated as width"
    (let [forms ['(defn foo [a b c d e f] (+ a b c d e f))]
          narrow (fmt-canon/format-forms forms 20)
          wide (fmt-canon/format-forms forms 200)]
      (is (re-find #"\n" narrow) "narrow width should break")
      (is (not (re-find #"\n" wide)) "wide width should not break")))
  (testing "format-form also accepts integer"
    (let [narrow (fmt-canon/format-form '(defn foo [a b c d e f] (+ a b c d e f)) 20)]
      (is (re-find #"\n" narrow) "narrow width should break"))))

(deftest float-decimal-point-preserved
  #?(:clj
     (testing "JVM preserves .0 on integer-valued floats"
       (is (= "1.0" (values/emit-number-str 1.0)))
       (is (= "1.5" (values/emit-number-str 1.5))))))

;; ---------------------------------------------------------------------------
;; RT6-F1: bounded-vec must detect truncation even when element at limit+1 is nil.
;; Bug: (some? (first (drop limit s))) returned false when that element was nil,
;; silently dropping the truncation marker "..." from printed output.
;; Fix: use (seq (drop limit s)) which is truthy regardless of element value.
;; ---------------------------------------------------------------------------

(deftest bounded-vec-nil-truncation
  (testing "truncation detected when element at limit+1 is nil"
    (binding [*print-length* 3]
      (let [form (list 'head 'a 'b 'c nil 'extra)
            printed (fmt-flat/format-form form)]
        (is (str/includes? printed "...")
            "must show ... even when 4th arg is nil"))))
  (testing "no truncation when exactly at limit"
    (binding [*print-length* 3]
      (let [form (list 'head 'a 'b 'c)
            printed (fmt-flat/format-form form)]
        (is (not (str/includes? printed "...")))))))

;; ---------------------------------------------------------------------------
;; RT6-F: canon/format-forms rejects map/set inputs
;; Bug: flat/format-forms had the guard, canon/format-forms didn't.
;; Passing a map produced "[:a 1]" silently.
;; Fix: copied guard from flat to canon.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; RT6-F21: Comment-only files don't get leading newlines
;; Bug: formatting ";; comment" produced "\n\n;; comment".
;; Fix: format-m1clj returns source unchanged when forms is empty.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Fuzzer finding: control char roundtrip — bare control char prints as
;; \uHHHH unicode escape, which re-parses as CljRaw-wrapped char.
;; The semantic value is preserved; the notation change is accepted.
;; This test documents the behavior: print→re-parse produces the same value.
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest control-char-semantic-roundtrip
     (testing "control char U+0001 prints as unicode escape, value preserved"
       (let [form (char 1)
             printed (fmt-flat/format-form form)
             reparsed (first (lang/m1clj->forms printed))]
         (is (= "\\u0001" printed))
         (is (forms/raw? reparsed) "re-parsed control char is CljRaw-wrapped")
         (is (= form (:value reparsed)) "semantic value preserved through roundtrip")))))

;; ---------------------------------------------------------------------------
;; Fuzzer finding: ~,@J printed as ~@J (unquote-splicing) instead of
;; ~clojure.core/deref(J). The comma (whitespace) between ~ and @ was lost,
;; merging unquote + deref-sugar into unquote-splicing.
;; Fix: suppress @deref sugar inside ~ to prevent ~@ ambiguity.
;; ---------------------------------------------------------------------------

(deftest unquote-deref-sugar-no-ambiguity
  (testing "`~,@x` (unquote separated by whitespace from @-deref) preserves
            the comma in the AST path so output isn't parsed as ~@"
    (let [printed (lang/format-m1clj "`~,@x" nil)]
      (is (not (str/includes? printed "~@x"))
          "must not collapse to ~@x which re-parses as unquote-splicing"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: :ws metadata key collision — user :ws was silently interpreted
;; as trivia/comments. Fix: renamed internal key to :m1clj/leading-trivia.
;; ---------------------------------------------------------------------------

(deftest user-ws-metadata-not-silently-consumed
  (testing "user :ws metadata is preserved in output (no longer an internal key)"
    (let [form (with-meta '(foo) {:ws "user-value"})
          printed (fmt-flat/format-form form)]
      (is (str/includes? printed "^") "user :ws should produce a metadata prefix"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: stale :m1clj/insertion-order on set — printer trusted (:m1clj/insertion-order) blindly.
;; Fix: validate :m1clj/insertion-order count matches set size; fall back to (vec form).
;; ---------------------------------------------------------------------------

;; Note: set source-order tracking was tied to :m1clj/insertion-order, which
;; only existed on forms.  After A5 it lives on `CljSet` AST nodes via the
;; ordered `:children` vec; tooling that needs source order consumes the AST.
;; The form path renders sets in hash order — acceptable lossy behavior.

(deftest source-driven-set-preserves-source-order
  (testing "format-m1clj reproduces written set order via the AST tier"
    (is (= "#{:a :b :c :d}" (lang/format-m1clj "#{:a :b :c :d}" nil)))))

(deftest rc-splice-into-set-evaluates-correctly
  (testing "#?@ splice produces the right set elements (order via AST path)"
    (let [[form] (:forms (stages/step-evaluate-reader-conditionals
                           (assoc (stages/run "#{:a #?@(:clj [:b :c] :cljs []) :d}"
                                              {:grammar grammar/grammar})
                                  :opts {:platform :clj})))]
      (is (= #{:a :b :c :d} form))))
  (testing "#?@ that contributes zero items leaves the surrounding set intact"
    (let [[form] (:forms (stages/step-evaluate-reader-conditionals
                           (assoc (stages/run "#{:a #?@(:cljs [:x]) :b}"
                                              {:grammar grammar/grammar})
                                  :opts {:platform :clj})))]
      (is (= #{:a :b} form)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: outer expand-syntax-quotes walker rebuilt sets without
;; refreshing :m1clj/insertion-order. After walking, set contents and the
;; stale order vector diverged, and the printer iterated the order vector,
;; so a syntax-quote inside a set printed as the unexpanded `\`x` instead
;; of the expanded (quote x). Sibling of 5f7d0fb (which fixed walk-rc).
;; Fix: walk in :m1clj/insertion-order when present, then rebuild it from
;; walked elements so it stays consistent with the new set's contents.
;; ---------------------------------------------------------------------------

(deftest sq-inside-set-expands-on-forms->clj
  (testing "syntax-quote inside container expands to (quote ...) in forms->clj
            output (the form path renders structurally — no ' sugar)"
    (is (= "(quote x)" (lang/forms->clj (lang/m1clj->forms "`x"))))
    (is (= "[(quote x) 2]" (lang/forms->clj (lang/m1clj->forms "[`x 2]"))))
    (is (re-find #"#\{.*\(quote x\).*\}"
                 (lang/forms->clj (lang/m1clj->forms "#{`x 2}")))))
  #?(:clj
     (testing "CljRaw inside a set unwraps to its value, matching every other container"
       ;; Set hash order is not deterministic in the form path; just check
       ;; semantic equality of the contained ints.
       (let [out (lang/forms->clj (lang/m1clj->forms "#{0xFF 2 3}"))]
         (is (re-find #"#\{[0-9 ]*255[0-9 ]*\}" out))
         (is (re-find #"\b2\b" out))
         (is (re-find #"\b3\b" out)))
       (is (= "[255 2 3]"  (lang/forms->clj (lang/m1clj->forms "[0xFF 2 3]")))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: interior comments in maps, sets, call args, anon-fn bodies,
;; and reader conditionals must survive to the formatter output.
;; Bug: `read-children` in cst-reader stripped leading trivia on children,
;; so only vectors (which used `read-children-with-ws`) preserved comments.
;; Fix: merged the two — `read-children` now always preserves trivia on
;; metadatable children. Non-metadatable atoms (keywords/numbers/strings as
;; map keys) still lose their trivia; they cannot carry Clojure metadata.
;; ---------------------------------------------------------------------------

(deftest interior-comments-preserved-in-collections
  (testing "comment inside a map (before a symbol key) survives via AST formatter"
    (let [out (lang/format-m1clj "{;; section\n 'a 1}" {:width 80})]
      (is (re-find #";; section" out)
          (str "expected comment in output, got: " (pr-str out)))))
  (testing "comment inside a set (before a symbol) survives via AST formatter"
    (let [out (lang/format-m1clj "#{;; odds\n 'a 'b}" {:width 80})]
      (is (re-find #";; odds" out)
          (str "expected comment in output, got: " (pr-str out)))))
  (testing "comment inside a call (before an arg) survives via AST formatter"
    (let [out (lang/format-m1clj "f(;; head\n 'x)" {:width 80})]
      (is (re-find #";; head" out)
          (str "expected comment in output, got: " (pr-str out))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: string-tag metadata `^"java.lang.String"` was rewritten to
;; `^{:tag "java.lang.String"}`. The printer now keeps the string spelling.
;; The AST path preserves the distinction: a `^"X"` (CljString meta) lowers
;; to a plain {:tag "X"} map handled by the string-tag branch, while an
;; explicit `^{:tag "X"}` stays a CljMap record and renders as a map.
;; ---------------------------------------------------------------------------

(deftest string-tag-metadata-preserved
  (testing "single string tag keeps its string spelling on the AST path"
    (is (= "^\"java.lang.String\" x" (lang/format-m1clj "^\"java.lang.String\" x" nil)))
    (is (= "^\"[B\" x" (lang/format-m1clj "^\"[B\" x" nil))))
  (testing "explicit ^{:tag \"X\"} map stays a map (distinct notation preserved)"
    (is (= "^{:tag \"X\"} x" (lang/format-m1clj "^{:tag \"X\"} x" nil))))
  (testing "symbol tag still renders bare"
    (is (= "^String x" (lang/format-m1clj "^String x" nil))))
  (testing "plain-form path renders a string tag as ^\"X\""
    (is (= "^\"java.lang.String\" x"
           (fmt-flat/format-form (with-meta 'x {:tag "java.lang.String"}))))))

;; Scar tissue (review B7): the :clj-mode non-list anon-fn body branch lowered
;; the body without normalizing bare %, emitting the uncompilable (fn [%1] %).
;; % is only special inside #(); the eval path normalizes, so the textual :clj
;; output must too.
(deftest anon-fn-clj-mode-bare-percent-normalized
  (testing "#(%) :clj output emits compilable (fn* [%1] %1), not bare %"
    (is (= "(fn* [%1] %1)" (lang/m1clj->clj "#(%)")))
    (is (= "(fn* [%1] [%1])" (lang/m1clj->clj "#([%])")))
    (is (= "(fn* [%1 %2] %2)" (lang/m1clj->clj "#(%2)"))))
  #?(:clj
     ;; m1clj's #(%) is identity (body is the bare symbol %); note this differs
     ;; from native Clojure's #(%) = (fn [x] (x)). Pre-fix the emitted "(fn [%1] %)"
     ;; would not even compile (% unresolvable outside #()).
     (testing "emitted Clojure compiles and is the identity fn"
       (let [f (eval (read-string (lang/m1clj->clj "#(%)")))]
         (is (fn? f))
         (is (= 42 (f 42)))))))

;; Scar tissue (review B5 item 1): the CljMeta chain rebuilt each keyword into a
;; plain {kw true} map, dropping :auto-resolve?, so ^::foo printed as ^:foo — a
;; transparency violation AND a semantic change (::foo is namespace-qualified).
;; Routing chain keywords through the leaf renderer preserves the :: marker.
(deftest meta-chain-auto-resolve-keyword-preserved
  (testing "^::foo / ^::ns/name keep their :: through format-m1clj (portable path)"
    (is (re-find #"\^::foo\b" (lang/format-m1clj "^::foo x" nil)))
    (is (re-find #"\^::ns/name\b" (lang/format-m1clj "^::ns/name x" nil))))
  (testing "stacked auto-resolve markers both keep ::"
    (let [out (lang/format-m1clj "^::a ^::b foo" nil)]
      (is (str/includes? out "^::a"))
      (is (str/includes? out "^::b"))))
  (testing "plain ^:foo is unchanged (no over-correction)"
    (is (= "^:foo x" (lang/format-m1clj "^:foo x" nil))))
  (testing "idempotent"
    (let [out (lang/format-m1clj "^::foo x" nil)]
      (is (= out (lang/format-m1clj out nil)))))
  #?(:clj
     (testing "m1clj->clj and clj->m1clj keep :: too"
       (is (str/includes? (lang/m1clj->clj "^::foo x") "::"))
       (is (str/includes? (lang/clj->m1clj "^::foo x") "::")))))

;; Scar tissue (review B5 item 2): the lossless AST tier dropped a comment
;; sitting BETWEEN stacked metadata markers (build flattened the chained CljMeta
;; but discarded its :trivia). build now folds that trivia onto the chain
;; element it precedes; the printer emits it.
(deftest meta-chain-inner-comment-not-dropped
  (testing "a comment between stacked markers survives the round-trip"
    (let [out (lang/format-m1clj "^:a ;;c\n^:b foo" nil)]
      (is (re-find #";;c" out) "inner comment survives")
      (is (str/includes? out "^:a"))
      (is (str/includes? out "^:b"))
      (is (= (lang/m1clj->forms "^:a ;;c\n^:b foo") (lang/m1clj->forms out)))))
  (testing "outer comment control still survives"
    (is (re-find #";; outer" (lang/format-m1clj ";; outer\n^:a ^:b foo" nil))))
  (testing "both fixes coexist: inner comment + auto-resolve markers"
    (let [out (lang/format-m1clj "^::a ;;c\n^::b foo" nil)]
      (is (re-find #";;c" out))
      (is (str/includes? out "^::a"))
      (is (str/includes? out "^::b")))))

;; Scar tissue (review B9): a leading comment on a binding key inflated the
;; columnar key width (comment-doc's hardline counted as horizontal width),
;; over-padding sibling keys. Measure the comment-free key width instead.
(deftest canon-binding-key-width-excludes-leading-comment
  (let [out (lang/format-m1clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})]
    (testing "the comment-free key keeps a single space before its value"
      (is (re-find #"\[x 1\n" out))
      (is (not (re-find #"x {2,}1" out))))
    (testing "the comment is still emitted"
      (is (re-find #";; comment about y" out)))))

;; Scar tissue (review B10i): forms->clj (plain-form path) does NOT collapse
;; (quote x) to 'x — pins the behavior the corrected docstring now describes.
(deftest forms->clj-quote-not-collapsed
  (is (= "(quote x)" (lang/forms->clj [(list 'quote 'x)]))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F18, M13): the reader stripped a BOM and a shebang before
;; parsing, and `meme format` put them back — twice, on a form-less file,
;; whose no-forms branch had handed them back already; and again on the next
;; run, until the file no longer parsed. Since Phase 2 of the 2026-09-26
;; remediation they are trivia the writer keeps like any other. The invariant
;; asserted here: format is a fixed point on anything it has no forms for.
;; The sovereign twins live in the guests' api tests; the CLI-level bytes in
;; `e2e.write-path-test`.
;; ---------------------------------------------------------------------------

(deftest format-is-idempotent-on-form-less-source
  (testing "no-forms source is a fixed point of format-m1clj"
    (doseq [src ["" "\n" "   \n\t\n" "; just a comment\n" ";; two\n;; lines\n"]]
      (is (= src (lang/format-m1clj src nil))
          (str "format changed form-less source " (pr-str src)))))
  (testing "a preamble is written back exactly once"
    ;; Since Phase 2 of the 2026-09-26 remediation a BOM and a shebang are
    ;; trivia: format keeps them and nobody prepends them (M13).
    (doseq [src ["#!/usr/bin/env bb\n" "#!/usr/bin/env bb\n; note\n" "\uFEFF"
                 "\uFEFF#!/usr/bin/env bb\n"]]
      (is (= src (lang/format-m1clj src nil)) (pr-str src)))
    (is (= "#!/usr/bin/env bb\nprintln(1)" (lang/format-m1clj "#!/usr/bin/env bb\nprintln(1)\n" nil))))
  (testing "and format converges: a second pass changes nothing"
    (doseq [src ["#!/usr/bin/env bb\n" "\uFEFF" "#!/usr/bin/env bb\n; note\n"
                 "#!/usr/bin/env bb\nprintln(1)\n" "; one\n" ""]]
      (let [once (lang/format-m1clj src nil)]
        (is (= once (lang/format-m1clj once nil))
            (str "second pass changed the bytes for " (pr-str src)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F1, RC3a; G1-2): a `#_` discard is source text the printer must
;; write back, and it is not a child. While discards were children, a list of
;; nothing but discards had no head, so the M-expression printers collapsed it
;; to `()` and dropped the text, and re-seated a discard written before the
;; head as an argument. Since Phase 2 of the 2026-09-26 remediation a discard
;; is trivia: `(#_a)` is the empty list with `#_a` before its `)`, which m1clj
;; reads too, and a discard before the head rides on the head and is printed
;; in front of the call — where it was written, and where it cannot swallow it.
;; ---------------------------------------------------------------------------

(deftest a-discard-in-a-list-is-written-back-where-it-was
  (testing "a list of discards is the empty list, and keeps them"
    (is (= "(#_a #_b)" (lang/clj->m1clj "(#_a #_b)")))
    (is (= "(#_a)" (lang/clj->m1clj "(#_a)")))
    (is (= [()] (lang/m1clj->forms (lang/clj->m1clj "(#_a #_b)")))))
  (testing "a discard before the head goes in front of the call, in order"
    (is (= "#_a f(x)" (lang/clj->m1clj "(#_a f x)")))
    (is (= "#_a #_b f(#_c x)" (lang/clj->m1clj "(#_a #_b f #_c x)")))
    (is (= [(list 'f 'x)] (lang/m1clj->forms (lang/clj->m1clj "(#_a #_b f #_c x)")))))
  (testing "a head that IS a list of discards still works"
    (is (= [(list () 'x)] (lang/m1clj->forms (lang/clj->m1clj "((#_a #_b) x)")))))
  (testing "nor does it corrupt an enclosing map"
    (is (= [{:k ()}] (lang/m1clj->forms (lang/clj->m1clj "{:k (#_a #_b)}")))))
  (testing "a call with no argument keeps its discards"
    (is (= "f(#_a #_b)" (lang/format-m1clj "f(#_a #_b)" nil)))
    (is (= [(list 'f)] (lang/m1clj->forms "f(#_a #_b)"))))
  (testing "F1 proper: a discard among real arguments survives formatting"
    (is (str/includes? (lang/format-m1clj "defn(f [x]\n  #_dead-code\n  inc(x))" nil)
                       "#_dead-code"))))

;; ---------------------------------------------------------------------------
;; Scar tissue: a call head's notation is preserved only when the emitted text
;; re-reads to the same form (F3, F20).
;;
;; `@f(x)` re-reads as `@(f x)` — the documented reader rule — so preserving
;; a prefix on a call head emitted text whose meaning differed from the form
;; it was handed, through a conversion advertised as lossless. The three
;; shapes below are the ones that hid longest: a tagged literal that reaches
;; the plain-form path carrying no AST node to test, a metadata-carrying head
;; whose corruption both `=` and `pr-str` report as success, and m2clj's
;; `(quote nil)` head, where a falsy argument looked like "not a quote head".
;; ---------------------------------------------------------------------------

(defn- head-refusal
  "The ex-data of the refusal `f` raises, or nil if it does not raise."
  [f]
  (try (f) nil
       (catch #?(:clj Throwable :cljs :default) e
         (when (= :m1clj/unrepresentable-head (:type (ex-data e))) (ex-data e)))))

(deftest tagged-head-is-refused-on-the-plain-form-path-too
  ;; The AST path tests `CljTagged`; the plain-form path has no such node —
  ;; a `TaggedLiteral` is not a record and not `IObj`, and a value a data
  ;; reader already produced (a Date from `#inst`) is just a Date. Both
  ;; render `#tag …`, and a tag swallows the call: measured,
  ;; `#foo/bar {:a 1}(x)` re-reads as `#foo/bar ({:a 1} x)`.
  (testing "an unregistered tag"
    (is (= "#foo/bar" (:notation (head-refusal
                                  #(fmt-flat/format-forms
                                    [(list (tagged-literal 'foo/bar "s") 'x)]))))))
  #?(:clj
     (testing "a value a data reader already produced"
       (is (some? (head-refusal
                   #(fmt-flat/format-forms [(list (java.util.Date. 0) 'x)]))))))
  (testing "self-delimiting dispatches are NOT refused"
    ;; `#{}` and `#\"\"` also render with a leading `#`. The refusal keys on
    ;; the character after it, because a tag is a symbol and these are not.
    (is (= "#{1}(x)"     (fmt-flat/format-forms [(list #{1} 'x)])))
    (is (= "#\"re\"(x)"  (fmt-flat/format-forms [(list #"re" 'x)])))
    (is (= "[1](x)"      (fmt-flat/format-forms [(list [1] 'x)])))
    (is (= "{:a 1}(x)"   (fmt-flat/format-forms [(list {:a 1} 'x)])))))

(deftest metadata-carrying-head-is-refused-whatever-the-head-is
  ;; Checked before the re-spelling branches, because re-spelling builds the
  ;; new head from the inner form and would drop the metadata silently. The
  ;; earlier guard excluded records, so a metadata-carrying sentinel slipped
  ;; through and lost its metadata with no error at all.
  (testing "a plain symbol head"
    (is (= "^meta" (:notation (head-refusal
                               #(fmt-flat/format-forms
                                 [(list (with-meta 'f {:tag 'String}) 'x)]))))))
  (testing "a record head — a shape the re-spelling branches would have taken"
    (is (= "^meta" (:notation (head-refusal
                               #(fmt-flat/format-forms
                                 [(list (with-meta (forms/->CljUnquote 'f) {:z 1}) 'x)]))))))
  (testing "metadata outside head position is untouched"
    (is (= "g(^{:z 1} ~f)"
           (fmt-flat/format-forms
            [(list 'g (with-meta (forms/->CljUnquote 'f) {:z 1}))])))
    (is (= "f(^String y)"
           (fmt-flat/format-forms [(list 'f (with-meta 'y {:tag 'String}))])))))

(deftest one-refused-head-is-reported-once-even-in-key-position
  ;; `columnar-pairs-doc` built every map/binding KEY twice, once to emit and
  ;; once to measure the column width, so a head in key position was
  ;; collected twice and printed with the same caret repeated. A key is
  ;; built once now (W4), and nothing removes duplicates: this holds only
  ;; while that is so.
  (let [data (head-refusal #(lang/clj->m1clj "{(^String f x) 1}"))]
    (is (= 1 (count (:sites data))))
    (is (nil? (:secondary data)))
    (is (not (str/includes? (ex-message (ex-info "" {})) "sites"))))
  (let [data (head-refusal #(lang/clj->m1clj "(let [(^String f x) 1])"))]
    (is (= 1 (count (:sites data)))))
  (testing "two genuinely distinct sites are still reported as two"
    (let [data (head-refusal #(lang/clj->m1clj "(^String f x)\n\n(^long g y)"))]
      (is (= 2 (count (:sites data))))
      (is (= [1 3] (mapv :line (:sites data)))))))

;; ---------------------------------------------------------------------------
;; 2026-09-17 F1: the default formatter deleted `#_` discards written inside a
;; metadata prefix. Build hangs them on the chain marker as `:discard` trivia,
;; but a chain marker renders through `emit-meta-prefix-doc`, not through
;; `to-doc-inner` — so the emission `to-doc-inner` already had never ran. The
;; deletion reached disk through `meme format`, in all three guests.
;; ---------------------------------------------------------------------------

(deftest metadata-chain-keeps-its-discards
  (testing "a discard inside the prefix survives, in position"
    (is (= "^#_dead :m x" (lang/format-m1clj "^#_dead :m x" {})))
    (is (= "^#_dead :m x" (m2/format-m2clj "^#_dead :m x" {})))
    (is (= "(def ^#_dead :m x 1)" (clj-lang/format-clj "(def ^#_dead :m x 1)" {}))))

  (testing "a stacked chain keeps every discard — the middle one was dropped"
    (doseq [[guest fmt] [["m1clj" #(lang/format-m1clj % {})]
                         ["m2clj" #(m2/format-m2clj % {})]
                         ["clj"   #(clj-lang/format-clj % {})]]]
      (let [out (fmt "^:m #_one ^:n #_two x")]
        (is (str/includes? out "#_one") (str guest ": #_one deleted"))
        (is (str/includes? out "#_two") (str guest ": #_two deleted")))))

  (testing "nested positions — vector, call argument, call head"
    (is (= "[^#_a :m x]"   (lang/format-m1clj "[^#_a :m x]" {})))
    (is (= "f(^#_a :m x)"  (lang/format-m1clj "f(^#_a :m x)" {})))
    (is (= "^#_a :m f(x)"  (lang/format-m1clj "^#_a :m f(x)" {}))))

  (testing "formatting is idempotent and form-preserving"
    ;; Emitting the discard BEFORE the `^` also keeps the text, but moves it
    ;; into the enclosing context — where a top-level discard is split onto
    ;; its own line, so a second `meme format` changed the file again.
    (doseq [src ["^#_dead :m x" "^:m #_one ^:n #_two x" "[^#_a :m x]"
                 "f(^#_a :m x)" "^#_a :m f(x)"]]
      (let [once (lang/format-m1clj src {})]
        (is (= once (lang/format-m1clj once {})) (str "not idempotent: " src))
        (is (= (lang/m1clj->forms src) (lang/m1clj->forms once))
            (str "forms changed: " src)))))

  (testing "metadata with no discard is untouched"
    (is (= "^:m x"     (lang/format-m1clj "^:m x" {})))
    (is (= "^{:a 1} x" (lang/format-m1clj "^{:a 1} x" {})))
    (is (= "^::auto x" (lang/format-m1clj "^::auto x" {})))
    (is (= "^String x" (lang/format-m1clj "^String x" {})))))

;; ---------------------------------------------------------------------------
;; Scar tissue: a STACKED discard (`#_#_ a b`) keeps every operand.
;;
;; Clojure reads `#_#_ a b` as `#_a #_b` — two discards, two forms. The
;; parselet consumed the whole run into ONE `:discard` CST node, parking the
;; earlier operands under `:discarded-forms`; `ast/build` then built
;; `CljDiscard` from `:form` alone and the earlier operands were gone. So
;; `[#_#_ 1 2 3]` formatted to `[#_2 3]`: the first discarded form, and any
;; comment written inside it, deleted. `meme format` is in-place by default,
;; so that loss went to disk.
;;
;; The first fix was a `:stacked` field on the node. Since Phase 2 of the
;; 2026-09-26 remediation a discard is trivia and stacking is not a special
;; case: `#_#_ a b` is `#_` over `b`, and `b` carries `#_a`. A discard is
;; followed by what followed it in the source: on one line it stays on one
;; line; after a blank line, a blank line.
;; ---------------------------------------------------------------------------

(deftest stacked-discards-survive-formatting
  (testing "every marker and every operand comes back, in all three guests"
    (doseq [[guest fmt] [["m1clj" #(lang/clj->m1clj %)]
                         ["m2clj" #(m2/clj->m2clj %)]
                         ["clj"   #(clj-lang/format-clj % {:style "flat"})]]]
      (testing guest
        (is (= "[#_#_1 2 3]" (fmt "[#_#_ 1 2 3]")))
        (is (= "[#_#_#_1 2 3 4]" (fmt "[#_#_#_ 1 2 3 4]")))
        (is (= "#_#_a b c" (fmt "#_#_a b c")))
        (is (= "#_#_a b\n\nc" (fmt "#_#_a b\n\nc")))
        (is (= "[1 #_2 3]" (fmt "[1 #_2 3]")) "a lone discard is unchanged"))))

  (testing "a comment on an earlier operand is not deleted"
    ;; The comment leads `1`, the operand HEAD dropped. A comment in front of
    ;; the LAST operand survived even before the fix, so it proves nothing.
    (doseq [[guest fmt] [["m1clj" #(lang/clj->m1clj %)]
                         ["m2clj" #(m2/clj->m2clj %)]
                         ["clj"   #(clj-lang/format-clj % {:style "flat"})]]]
      (is (str/includes? (fmt "[#_#_ ;; keep me\n 1 2 3]") "keep me") guest)))

  (testing "the form is preserved — only the discarded text is at stake"
    (doseq [src ["[#_#_ 1 2 3]" "[#_#_#_ 1 2 3 4]" "#_#_a b c" "{:a 1 #_#_ :b 2 :c 3}"]]
      (is (= (lang/m1clj->forms src) (lang/m1clj->forms (lang/clj->m1clj src)))
          (str "forms changed: " src))))

  (testing "formatting is idempotent"
    (doseq [src ["[#_#_ 1 2 3]" "[#_#_#_ 1 2 3 4]" "#_#_a b c" "{:a 1 #_#_ :b 2 :c 3}"]]
      (let [once (lang/format-m1clj src {})]
        (is (= once (lang/format-m1clj once {})) (str "not idempotent: " src))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C1, 2026-09-26 review): a comment directly before `#?(`,
;; `#?@(`, `#:ns{` or `#::{` was deleted by every writer in every guest.
;;
;; These nodes are spelled with two tokens, a prefix (`#?`, `#:a`) and a
;; delimiter. The comment rides on the prefix, the first token in source
;; order; `ast/build` took the node's trivia from the delimiter instead,
;; because it tried `:open` before `:ns`. 40 comment lines in 13 files of the
;; vendored libraries and this repo were lost that way. The fix takes trivia
;; and position from the first token by source offset, whatever the field.
;; ---------------------------------------------------------------------------

(deftest comment-before-a-prefixed-delimiter-survives
  (doseq [[guest fmt] [["m1clj" #(lang/clj->m1clj %)]
                       ["m2clj" #(m2/clj->m2clj %)]
                       ["clj"   #(clj-lang/format-clj % {})]]
          src ["[1\n ;; why\n #?(:clj 2)]"
               "[1\n ;; why\n #?@(:clj [2])]"
               "[1\n ;; why\n #:user{:a 1}]"
               "[1\n ;; why\n #::{:a 1}]"
               ";; why\n#?(:clj 2)"]]
    (is (str/includes? (fmt src) ";; why") (str guest ": " (pr-str src))))
  (testing "the m1clj formatter keeps it too"
    (is (str/includes? (lang/format-m1clj "[1\n ;; why\n #?(:clj 2)]" {}) ";; why")))
  (testing "the node's position is the prefix, not the delimiter"
    (let [node (-> (lang/clj->ast "[1\n  #?(:clj 2)]") :children first :children second)]
      (is (= {:line 2 :col 3} (:pos node))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (Phase 1 of the 2026-09-26 remediation): a CljDeferredMap — a
;; map literal holding a `#?@` — printed as the record's own fields,
;; `{:items [...] :qual-ns nil}`, in every guest's form printer. Only the eval
;; path's reader built one, and nothing printed its forms; with one reader
;; the tooling path builds it too (P1-1).
;; ---------------------------------------------------------------------------

(deftest a-deferred-map-prints-as-written
  (let [rc        (forms/make-reader-conditional (list :clj [:a 1]) true)
        plain     (forms/->CljDeferredMap [rc] nil)
        qualified (forms/->CljDeferredMap [rc :c 2] "a")]
    (doseq [[guest print] [["m1clj"      lang/forms->m1clj]
                           ["m1clj :clj" lang/forms->clj]
                           ["m2clj"      m2/forms->m2clj]
                           ["m2clj :clj" m2/forms->clj]
                           ["clj"        clj-flat/format-forms]]]
      (is (= "{#?@(:clj [:a 1])}" (print [plain])) guest)
      (is (= "#:a{#?@(:clj [:a 1]) :c 2}" (print [qualified])) guest))))

;; R1 (Phase 1's review). Build paired a map's items two by two straight
;; across a `#?@`, and the printers took each pair's first item as a key, so
;; the splice's width set the value column and every entry after it put its
;; value in the key column. A splice holds a platform-dependent number of
;; items; it is an entry of its own, pairing restarts after it, and only real
;; keys set the column. Both paths: the source-driven formatter reads the
;; AST's pairs, the forms printers the deferred map's items.
(deftest a-splice-is-an-entry-of-its-own
  (let [src      "{:a 1 #?@(:clj [:bb 2]) :ccc 3}"
        expected "{:a   1\n #?@(:clj [:bb 2])\n :ccc 3}"]
    (doseq [[guest fmt] [["m1clj"       #(lang/format-m1clj % {:width 20})]
                         ["m2clj"       #(m2/format-m2clj % {:width 20})]
                         ["clj"         #(clj-lang/format-clj % {:width 20})]
                         ["m1clj forms" #(lang/format-m1clj-forms (lang/m1clj->forms %) {:width 20})]
                         ["m2clj forms" #(m2/format-m2clj-forms (m2/m2clj->forms %) {:width 20})]
                         ["clj forms"   #(clj-canon/format-forms (clj-parser/clj->forms %) {:width 20})]]]
      (is (= expected (fmt src)) guest))
    (testing "a namespaced map groups the same way"
      (is (= "#:n{:a   1\n    #?@(:clj [:bb 2])\n    :ccc 3}"
             (lang/format-m1clj "#:n{:a 1 #?@(:clj [:bb 2]) :ccc 3}" {:width 22}))))))

;; R2 (Phase 1's review). `forms->clj` expands syntax-quotes, and the
;; expander took a deferred map for a plain map: the record's fields came out
;; as the map's entries. In tooling mode a platform-dependent form inside a
;; backtick is quoted whole, as a reader conditional already is there
;; (Clojure's `:read-cond :preserve` quotes one).
(deftest a-syntax-quoted-deferred-map-is-quoted-whole
  ;; m1clj writes a quote as a call, m2clj as `'`.
  (doseq [[guest ->forms ->clj quoted] [["m1clj" lang/m1clj->forms lang/forms->clj #(str "(quote " % ")")]
                                        ["m2clj" m2/m2clj->forms m2/forms->clj #(str "'" %)]]]
    (is (= (quoted "{#?@(:clj [:a ~x])}") (->clj (->forms "`{#?@(:clj [:a ~x])}"))) guest)
    (is (= (quoted "#?(:clj ~x)") (->clj (->forms "`#?(:clj ~x)"))) (str guest ", as a conditional is"))))

;; ---------------------------------------------------------------------------
;; Phase 2 of the 2026-09-26 remediation: a discard is trivia that carries a
;; form, written back where it was written, in the order it was written among
;; the comments around it.
;; ---------------------------------------------------------------------------

;; H4. A comment between stacked `#_` markers rode on a token the builder
;; never read, and the printers wrote the markers as one text: deleted on
;; disk, in all three guests.
(deftest a-comment-between-stacked-discards-is-kept
  (doseq [[guest write] [["clj format" #(clj-lang/format-clj % nil)]
                         ["to-m1clj"   lang/clj->m1clj]
                         ["to-m2clj"   m2/clj->m2clj]]]
    (is (= "[#_;; keep\n #_1 2 3]" (write "[#_ ;; keep\n #_ 1 2 3]")) guest))
  (is (= "[#_;; keep\n #_1 2 3]" (lang/format-m1clj "[#_ ;; keep\n #_ 1 2 3]" nil)) "m1clj format"))

;; M4. A discard was a child, so it took a key's or a value's place when the
;; printer laid out pairs: `#_#_ :k v` put `:b` in the value column. Each line
;; now holds whole pairs.
(deftest a-discard-takes-no-place-in-a-layout
  (is (= "{:aa 1\n #_#_:k v :b  2}" (lang/format-m1clj "{:aa 1 #_#_ :k v :b 2}" {:width 12})))
  (is (= "{:aa 1\n #_#_:k v :b  2}" (clj-lang/format-clj "{:aa 1 #_#_ :k v :b 2}" {:width 12})))
  (is (= "#?(:clj  #_x aaaa\n   :cljs bbbb)" (clj-lang/format-clj "#?(:clj #_x aaaa :cljs bbbb)" {:width 14}))))

;; C4. m2clj's quote collapse counted the discard as `quote`'s argument and
;; wrote `quote(#_ a)` back as `'#_a`, which quotes the NEXT form.
(deftest a-quote-of-nothing-stays-a-call
  (let [out (m2/format-m2clj "quote(#_ a)\nx" nil)]
    (is (= "quote(#_a)\n\nx" out))
    (is (= (m2/m2clj->forms "quote(#_ a)\nx") (m2/m2clj->forms out)))))

;; G1-1. The comment before a guest `#()` body call's `)` was dropped on the
;; way to Clojure, where that paren and the `#(`'s are one.
(deftest a-comment-before-a-guest-anon-fn-body-close-reaches-clojure
  (is (= "#(inc %\n  ;c\n  )" (lang/m1clj->clj "#(inc(% ;c\n))"))))

;; M6. The clj grammar's `#(` body list held the anon-fn's own open and close
;; tokens, so their comments were read twice and written twice.
(deftest a-comment-at-a-clj-anon-fn-is-written-once
  (is (= ";c\n#(f(%))" (lang/clj->m1clj ";c\n#(f %)")))
  (is (= "#(f(%)\n  ;c\n  )" (lang/clj->m1clj "#(f % ;c\n)"))))

;; A discard after the last form rides on the root, not on a node: the
;; top-level writer prints it with the comments there, in order.
(deftest a-discard-after-the-last-form-is-written-back
  (is (= "x\n\n#_y" (lang/format-m1clj "x #_y" nil)))
  (is (= "x\n\n#_y\n;; end" (lang/format-m1clj "x\n#_y\n;; end\n" nil))))

;; A call has no token before its head, so what was written before the call
;; rides on the head — for `f(x)(y)`, on `f`. The printers hoisted only the
;; direct head's trivia, so the inner call hoisted it from inside the outer
;; one's layout and broke it. Hoisted from the whole spine, it is written once,
;; in front of the call.
(deftest trivia-before-a-chained-call-goes-in-front-of-it
  (doseq [src [";c\nf(x)(y)" "#_a\nf(x)(y)"]]
    (is (= src (lang/format-m1clj src nil)) src)
    (is (= src (m2/format-m2clj src nil)) src)))

;; ---------------------------------------------------------------------------
;; Phase 2's adversarial review.
;; ---------------------------------------------------------------------------

;; R1. The line break after a discard was counted only up to the next entry,
;; and a line break written before the next `#_` rides on that discard's own
;; leading trivia: consecutive discards were joined onto one line, and the
;; comment written above the second was pulled onto the first's line.
(deftest consecutive-discards-keep-their-lines
  (doseq [src ["#_a\n#_b\nc" "#_old(1)\n\n;; the new version\n#_newer(2)\nnewest(3)"]]
    (is (= src (lang/format-m1clj src nil)) src))
  (let [src "(defn f []\n  #_(old-a)\n  ;; about b\n  #_(old-b)\n  (c))"]
    (is (= src (clj-lang/format-clj src nil)))))

;; R2. m2clj's close-trivia spacing took every list for a call, whose head
;; sits outside its parens, so a bare paren's only element lost the space
;; before a discard: `(f #_x)` became `(f#_x)`, the symbol `f#_x`.
(deftest a-bare-paren-keeps-the-space-before-a-discard
  (doseq [[src out] [["(f #_x)" "(f #_x)"] ["(:k #_x)" "(:k #_x)"] ["(1 #_x)" "(1 #_x)"]]]
    (is (= out (m2/format-m2clj src nil)) src)
    (is (= (m2/m2clj->forms src) (m2/m2clj->forms (m2/format-m2clj src nil))) src))
  (is (= "(f #_x)" (m2/clj->m2clj "'(f #_x)")))
  (is (= "(f #_x)" (m2/clj->m2clj "(quote (f #_x))"))))

;; R3. m2clj's bare-paren spelling of a quoted list left out what was written
;; before the list: `'#_x (a1)` and `';; c` + `(a1)` lost it (C5's last case).
(deftest a-quoted-list-keeps-what-was-written-before-it
  (doseq [[src out] [["'#_x (a1)" "#_x (a1)"] ["';; c\n(a1)" ";; c\n(a1)"]]]
    (is (= out (m2/clj->m2clj src)) src)
    (is (= (m2/clj->forms src) (m2/m2clj->forms (m2/clj->m2clj src))) src)))

;; R5. `:clj` output of a `#()` whose body is not a call built `(fn …)` from
;; the body alone, so a `%` in a discard was not counted — while the reader
;; counts it, as Clojure does — and the discard and the comments were lost.
(deftest a-non-call-anon-fn-body-converts-with-its-arity-and-trivia
  (is (= "(fn* [%1 %2] %1 #_%2)" (lang/m1clj->clj "#(% #_%2)")))
  (is (= "(fn* [%1 %2] :k #_%2)" (lang/m1clj->clj "#(:k #_%2)")))
  (is (str/includes? (lang/m1clj->clj "#(% ;; c\n)") ";; c"))
  (is (= "(fn* [%1 %2] %1 #_%2)" (m2/m2clj->clj "#(% #_%2)"))))

;; R4. The top-level writer gave a BOM a line of its own, so a form-less
;; BOM-and-shebang file converted to "\uFEFF\n#!…": the converters, which
;; drop a leading BOM and shebang, then found no shebang to drop.
(deftest a-bom-starts-the-line-it-is-on
  (is (= "\uFEFF#!/usr/bin/env bb" (lang/m1clj->clj "\uFEFF#!/usr/bin/env bb\n")))
  (is (= "\uFEFF;; c" (lang/m1clj->clj "\uFEFF;; c\n"))))

;; ---------------------------------------------------------------------------
;; W4: formatting time doubled with each level of nested map key. Every key
;; was built twice per level, once to emit it and again to measure its width,
;; so 22 levels took 83 s under Babashka. Forty levels must format in every
;; guest well inside the budget; exponential cost would not finish.
;; ---------------------------------------------------------------------------

(defn- within
  "`(f)`, or ::timeout after `ms` milliseconds. ClojureScript has no threads
   and just calls it."
  [ms f]
  #?(:clj  (let [fut (future (f))
                 r (deref fut ms ::timeout)]
             (when (= ::timeout r) (future-cancel fut))
             r)
     :cljs (f)))

(deftest nested-map-keys-format-in-linear-time
  (let [depth 40
        ;; {{{:a 1} 1} 1}, `depth` maps deep, each map the key of the next
        src (str (apply str (repeat (dec depth) "{")) "{:a 1}"
                 (apply str (repeat (dec depth) " 1}")))]
    (doseq [[guest fmt] [[:m1clj #(lang/format-m1clj % nil)]
                         [:m2clj #(m2/format-m2clj % nil)]
                         [:clj   #(clj-lang/format-clj % nil)]]]
      (testing guest
        (let [out (within 30000 #(fmt src))]
          (is (string? out) (str "did not finish: " out))
          (is (and (string? out) (str/includes? out ":a 1"))))))))

;; ---------------------------------------------------------------------------
;; W5: `--style canon` laid a file out differently from the default canon.
;; The CLI's style name reached canon as `:style`, where canon takes a style
;; map, and replaced it: no slot stayed on the head line. A file the default
;; `format --check` called canonical got "would reformat".
;; ---------------------------------------------------------------------------

(deftest the-canon-style-name-is-the-default-canon
  (let [m1-src "defn(f [x] when(x let([a 1 b 2] +(a b x))))"
        clj-src "(defn f [x] (when x (let [a 1 b 2] (+ a b x))))"]
    (doseq [[guest fmt src names] [[:m1clj lang/format-m1clj m1-src ["canon"]]
                                   [:m2clj m2/format-m2clj m1-src ["canon"]]
                                   [:clj clj-lang/format-clj clj-src ["canon" "clj"]]]
            style names]
      (testing [guest style]
        (is (= (fmt src {:width 30}) (fmt src {:width 30 :style style})))))
    (testing "an unknown name is an error, not a style"
      (doseq [fmt [#(lang/format-m1clj m1-src %) #(m2/format-m2clj m1-src %)
                   #(clj-lang/format-clj clj-src %)]]
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unknown :style"
                              (fmt {:style "canonical"})))))))

;; ---------------------------------------------------------------------------
;; W20: `--style clj` ignored `--width`. It went to the flat formatter,
;; although canon writes Clojure in its `:mode :clj`.
;; ---------------------------------------------------------------------------

(deftest the-clj-style-name-keeps-the-width
  (let [src "defn(greet [first-name last-name] let([full str(first-name last-name)] println(full)))"]
    (doseq [[guest fmt] [[:m1clj lang/format-m1clj] [:m2clj m2/format-m2clj]]]
      (testing guest
        (let [out (fmt src {:style "clj" :width 40})]
          (is (= out (fmt-canon/format-forms (lang/m1clj->forms src) {:width 40 :mode :clj})))
          (is (every? #(<= (count %) 40) (str/split-lines out)) out)
          (is (= (lang/m1clj->forms src) (clj-parser/clj->forms out))))))))

;; ---------------------------------------------------------------------------
;; W6: m2clj rebuilt a `quote(…)` call head from its argument alone, so what
;; was written before its `)` was deleted: a comment, a `#_`. m1clj kept it.
;; ---------------------------------------------------------------------------

(deftest a-quote-call-head-keeps-what-was-written-before-its-close
  (let [src "quote(x ;; keep me\n)(y)"]
    (is (= (lang/format-m1clj src nil) (m2/format-m2clj src nil))))
  (is (str/includes? (m2/format-m2clj "quote(x #_z)(y)" nil) "#_z"))
  (let [out (m2/clj->m2clj "((quote x ;; keep me\n) y)")]
    (is (str/includes? out ";; keep me") out)
    (is (= '[((quote x) y)] (m2/m2clj->forms out)))))

;; ---------------------------------------------------------------------------
;; W68: a comment or `#_` written before a list head was dropped converting
;; Clojure to m1clj or m2clj: `(;; c\n(g x) y)` became `g(x)(y)`. Before a
;; symbol head it was kept. The head spine's trivia was taken from the
;; innermost head only.
;; ---------------------------------------------------------------------------

(deftest trivia-before-a-list-head-survives-conversion
  (doseq [[guest convert read] [[:m1clj lang/clj->m1clj lang/m1clj->forms]
                                [:m2clj m2/clj->m2clj m2/m2clj->forms]]
          [src kept] [["(;; c\n(g x) y)" [";; c"]]
                      ["(#_zz (quote x) y)" ["#_zz"]]
                      ["(;; a\n(;; b\ng x) y)" [";; a" ";; b"]]]]
    (testing [guest src]
      (let [out (convert src)]
        (is (= kept (re-seq #";; [ab c]|#_zz" out)) out)
        (is (= (clj-parser/clj->forms src) (read out)))))))


;; ---------------------------------------------------------------------------
;; Phase C review, finding 1: the converters lay their output out as canon
;; does (D-14), so what they write is a fixed point of `format` at the same
;; width, and `--style clj` output one of clj-lang's `format`. Two causes broke
;; that, both in printer code the converters newly reached:
;; (a) a columnar key was measured without its own trivia. The clj reader
;;     parks `{#_d (g x) …}`'s `#_d` on the list, the m1clj reader parks
;;     `{#_d g(x) …}`'s on `g`, where the call hoists it into the measure: the
;;     same text measured differently by which parser built it;
;; (b) m2clj's `spine-trivia` stopped at a bare-paren quote head, so a comment
;;     on `(a b)` in `(';; c\n(a b) x)` stayed inside the call and broke it.
;; ---------------------------------------------------------------------------

(deftest a-converters-output-is-canon
  ;; `to-m1clj` and `to-m2clj` are the JVM's only; their rows are too.
  (doseq [[label w out fmt]
          [#?@(:clj
               [["map key, to-m1clj" 10 (lang/to-m1clj "{#_d (g x) (h yyyy zzzz)}" {:width 10})
                 #(lang/format-m1clj % {:width 10})]
                ["map key, to-m2clj" 10 (m2/to-m2clj "{#_d (g x) (h yyyy zzzz)}" {:width 10})
                 #(m2/format-m2clj % {:width 10})]
                ["binding key, to-m1clj" 12 (lang/to-m1clj "(let [#_d (g x) (h yyyy zzzz)] a)" {:width 12})
                 #(lang/format-m1clj % {:width 12})]
                ["binding key, to-m2clj" 12 (m2/to-m2clj "(let [#_d (g x) (h yyyy zzzz)] a)" {:width 12})
                 #(m2/format-m2clj % {:width 12})]
                ["a comment on a bare-paren quote head" 80 (m2/to-m2clj "(';; c\n(a b) x)" {})
                 #(m2/format-m2clj % {})]])
           ["map key, --style clj" 10 (lang/format-m1clj "{#_d g(x) h(yyyy zzzz)}" {:width 10 :style "clj"})
            #(clj-lang/format-clj % {:width 10})]
           ["map key, m1clj to-clj" 10 (lang/to-clj "{#_d g(x) h(yyyy zzzz)}" {:width 10})
            #(clj-lang/format-clj % {:width 10})]]]
    (testing label
      (is (= out (fmt out)) (str label " wrote " (pr-str out))))))

;; ---------------------------------------------------------------------------
;; Phase C review, findings 2-5. Every entry point that takes `:style` takes
;; a style name it knows, a style map, or nothing. Canon read `(:style opts
;; style)`, so a `:style nil` that was present replaced canon's style map,
;; and no slot stayed on the head line — W5's symptom. A keyword or symbol
;; style did the same, and so did every style given to
;; `format-m1clj-forms` / `format-m2clj-forms`, which skipped the check. The
;; refusal named the names the entry point takes: `to-clj` refused "clj"
;; while saying it expected "clj".
;; ---------------------------------------------------------------------------

(def ^:private canon-defn "defn( foo [x]\n  let([a 1 b 2] +(a b x))\n)")

(deftest every-style-entry-point-takes-a-known-style-or-none
  (let [clj-src "(defn foo [x] (let [a 1 b 2] (+ a b x)))"
        m1-src  "defn(foo [x] let([a 1 b 2] +(a b x)))"]
    (testing ":style nil is canon"
      (is (= canon-defn (lang/format-m1clj m1-src {:width 30})) "the default")
      (is (= canon-defn (lang/format-m1clj m1-src {:width 30 :style nil})))
      (is (= canon-defn (m2/format-m2clj m1-src {:width 30 :style nil})))
      #?(:clj (is (= canon-defn (lang/to-m1clj clj-src {:width 30 :style nil}))))
      #?(:clj (is (= canon-defn (m2/to-m2clj clj-src {:width 30 :style nil}))))
      (is (= (clj-lang/format-clj clj-src {:width 30})
             (clj-lang/format-clj clj-src {:width 30 :style nil}))))
    (testing "the forms formatters take the same names as format"
      (let [forms (lang/m1clj->forms m1-src)]
        (is (= canon-defn (lang/format-m1clj-forms forms {:width 30 :style "canon"})))
        (is (= canon-defn (lang/format-m1clj-forms forms {:width 30 :style nil})))
        (is (= (lang/forms->m1clj forms) (lang/format-m1clj-forms forms {:style "flat"})))
        (is (= canon-defn (m2/format-m2clj-forms forms {:width 30 :style "canon"})))
        (is (str/starts-with? (lang/format-m1clj-forms forms {:width 30 :style "clj"}) "(defn"))
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unknown :style"
                              (lang/format-m1clj-forms forms {:style "bogus"})))
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unknown :style"
                              (m2/format-m2clj-forms forms {:style "bogus"})))))
    (testing "a keyword or symbol style is refused"
      (doseq [[label f] [["format-m1clj" #(lang/format-m1clj m1-src {:style %})]
                         ["format-m2clj" #(m2/format-m2clj m1-src {:style %})]
                         ["format-clj"   #(clj-lang/format-clj clj-src {:style %})]
                         ["m1 to-clj"    #(lang/to-clj m1-src {:style %})]
                         #?(:clj ["to-m1clj" #(lang/to-m1clj clj-src {:style %})])]
              s [:canon :flat 'canon]]
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unknown :style"
                              (f s))
            (str label " took " (pr-str s)))))
    (testing "the refusal names what the entry point takes"
      ;; The exception comes out of the `try`, and its message is read
      ;; outside it. ClojureScript types a `try` by its body alone, here
      ;; nil, and `str` then folds the binding to "" unread.
      (let [e (try (lang/to-clj m1-src {:style "clj"}) nil
                   (catch #?(:clj Exception :cljs js/Error) e e))
            msg (ex-message e)]
        (is (some? msg))
        (is (not (str/includes? (str msg) "\"clj\" or")) msg)
        (is (str/includes? (str msg) "\"flat\"") msg)))))
