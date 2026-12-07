(ns m1clj-lang.stages-test
  "Integration tests for meme's composition of commons pipeline stages:
   step-parse (with meme grammar) → step-read → step-evaluate-reader-conditionals
   → step-expand-syntax-quotes, plus expand-forms."
  (:require [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.forms :as forms]
            [m1clj-lang.grammar :as grammar]))

(defn- run-stages
  "Run the tooling pipeline with meme's grammar explicitly injected."
  ([s] (run-stages s nil))
  ([s opts] (stages/run s (assoc (or opts {}) :grammar grammar/grammar))))

;; ---------------------------------------------------------------------------
;; Full pipeline: scan → trivia → parse → read
;; ---------------------------------------------------------------------------

(deftest full-pipeline-basic
  (testing "simple call"
    (let [ctx (run-stages "+(1 2)")]
      (is (= '[(+ 1 2)] (:forms ctx)))))
  (testing "empty string"
    (let [ctx (run-stages "")]
      (is (= [] (:forms ctx)))))
  (testing "multiple forms"
    (let [ctx (run-stages "def(x 42)\nx")]
      (is (= '[(def x 42) x] (:forms ctx))))))

(deftest full-pipeline-context-keys
  (testing "context contains expected keys"
    (let [ctx (run-stages "+(1 2)")]
      (is (string? (:source ctx)))
      (is (vector? (:cst ctx)))
      (is (vector? (:forms ctx))))))

;; ---------------------------------------------------------------------------
;; step-expand-syntax-quotes
;; ---------------------------------------------------------------------------

(deftest step-expand-syntax-quotes-basic
  (testing "expands syntax-quote AST nodes"
    (let [ctx (-> (run-stages "`foo")
                  stages/step-expand-syntax-quotes)
          form (first (:forms ctx))]
      ;; `foo expands to (quote foo) — no longer a CljSyntaxQuote record
      (is (seq? form))
      (is (= 'quote (first form)))
      (is (not (forms/syntax-quote? form)))))
  #?(:clj
     (testing "unwraps CljRaw values"
       (let [ctx (-> (run-stages "0xFF")
                     stages/step-expand-syntax-quotes)]
         (is (= 255 (first (:forms ctx))))
         (is (not (forms/raw? (first (:forms ctx))))))))
  (testing "passes through plain forms unchanged"
    (let [ctx (-> (run-stages "+(1 2)")
                  stages/step-expand-syntax-quotes)]
      (is (= '[(+ 1 2)] (:forms ctx))))))

;; ---------------------------------------------------------------------------
;; expand-forms convenience
;; ---------------------------------------------------------------------------

(deftest expand-forms-test
  #?(:clj
     (testing "expands a vector of forms"
       (let [forms (:forms (run-stages "0xFF"))
             expanded (stages/expand-syntax-quotes forms {})]
         (is (= [255] expanded)))))
  (testing "empty forms"
    (is (= [] (stages/expand-syntax-quotes [] {})))))

;; ---------------------------------------------------------------------------
;; Pipeline with expansion — full eval path
;; ---------------------------------------------------------------------------

(deftest pipeline-with-expansion
  (testing "full pipeline + expansion produces eval-ready forms"
    (let [ctx (-> (run-stages "`map")
                  stages/step-expand-syntax-quotes)
          form (first (:forms ctx))]
      ;; After expansion, `map becomes (quote map) — plain Clojure, no AST records
      (is (seq? form))
      (is (= 'quote (first form)))
      (is (not (forms/syntax-quote? form))))))

;; ---------------------------------------------------------------------------
;; Incomplete error detection
;; ---------------------------------------------------------------------------

(deftest incomplete-errors
  (testing "unclosed paren produces :incomplete error"
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                 (run-stages "+(1 2")))
    (try (run-stages "+(1 2")
         (catch #?(:clj Exception :cljs :default) e
           (is (:incomplete (ex-data e))))))
  (testing "unclosed bracket produces :incomplete error"
    (try (run-stages "[1 2 3")
         (catch #?(:clj Exception :cljs :default) e
           (is (:incomplete (ex-data e))))))
  (testing "unclosed brace produces :incomplete error"
    (try (run-stages "{:a 1")
         (catch #?(:clj Exception :cljs :default) e
           (is (:incomplete (ex-data e))))))
  (testing "valid input does not produce :incomplete"
    (is (vector? (:forms (run-stages "+(1 2)"))))))

;; ---------------------------------------------------------------------------
;; Pipeline contract — miscomposed stages throw clear errors
;; ---------------------------------------------------------------------------

(deftest stage-contracts-are-exposed
  (testing "stage-contracts is public data, one entry per stage"
    (is (= #{:step-parse :step-read :step-evaluate-reader-conditionals :step-expand-syntax-quotes}
           (set (keys stages/stage-contracts))))
    (is (= #{:source}   (get-in stages/stage-contracts [:step-parse :requires])))
    (is (= #{:grammar}  (get-in stages/stage-contracts [:step-parse :requires-opts])))
    (is (= #{:cst}      (get-in stages/stage-contracts [:step-read :requires])))
    (is (= #{:forms}    (get-in stages/stage-contracts [:step-evaluate-reader-conditionals :requires])))
    (is (= #{:forms}    (get-in stages/stage-contracts [:step-expand-syntax-quotes :requires])))))

(deftest step-read-without-parse-throws-pipeline-error
  (testing "calling step-read without :cst in ctx fails with pipeline-error"
    (try (stages/step-read {:source "+(1 2)"})
         (is false "step-read should have thrown")
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
           (let [data (ex-data e)]
             (is (= :m1clj/pipeline-error (:type data)))
             (is (= :step-read (:stage data)))
             (is (contains? (set (:missing-ctx data)) :cst))
             (is (re-find #"missing required ctx key" (ex-message e))))))))

(deftest step-expand-without-read-throws-pipeline-error
  (testing "calling step-expand-syntax-quotes without :forms fails with pipeline-error"
    (try (stages/step-expand-syntax-quotes {:source "x" :cst []})
         (is false "step-expand should have thrown")
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
           (let [data (ex-data e)]
             (is (= :m1clj/pipeline-error (:type data)))
             (is (= :step-expand-syntax-quotes (:stage data)))
             (is (contains? (set (:missing-ctx data)) :forms)))))))

(deftest step-parse-without-source-throws-pipeline-error
  (testing "calling step-parse without :source fails with pipeline-error"
    (try (stages/step-parse {})
         (is false "step-parse should have thrown")
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
           (let [data (ex-data e)]
             (is (= :m1clj/pipeline-error (:type data)))
             (is (= :step-parse (:stage data)))
             (is (contains? (set (:missing-ctx data)) :source)))))))

(deftest step-parse-with-non-string-source-still-type-checks
  (testing "type check on :source value runs after presence check"
    (try (stages/step-parse {:source 42 :opts {:grammar grammar/grammar}})
         (is false "step-parse should have thrown")
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
           (let [data (ex-data e)]
             (is (= :m1clj/pipeline-error (:type data)))
             (is (= :step-parse (:stage data)))
             (is (re-find #"must be a string" (ex-message e))))))))

(deftest step-parse-without-grammar-throws-pipeline-error
  (testing "missing :grammar opt fails with pipeline-error"
    (try (stages/step-parse {:source "x" :opts nil})
         (is false "step-parse should have thrown")
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
           (let [data (ex-data e)]
             (is (= :m1clj/pipeline-error (:type data)))
             (is (contains? (set (:missing-opts data)) :grammar))
             (is (re-find #":grammar" (ex-message e))))))))

;; ---------------------------------------------------------------------------
;; step-evaluate-reader-conditionals
;; ---------------------------------------------------------------------------

(defn- eval-rc
  "Helper: read src, run eval-rc step, return the resulting :forms vector.
   Opts may set :platform to override the default compile-time platform."
  ([src] (eval-rc src nil))
  ([src opts]
   (:forms (stages/step-evaluate-reader-conditionals
             (assoc (run-stages src) :opts opts)))))

(deftest eval-rc-basic
  (testing "#? with matching platform returns the branch value"
    (is (= [1] (eval-rc "#?(:clj 1 :cljs 2)" {:platform :clj})))
    (is (= [2] (eval-rc "#?(:clj 1 :cljs 2)" {:platform :cljs}))))
  (testing "#? with no matching platform removes the form"
    (is (= [] (eval-rc "#?(:cljs 1)" {:platform :clj}))))
  (testing "#? with :default fallback"
    (is (= [99] (eval-rc "#?(:cljs 1 :default 99)" {:platform :clj}))))
  (testing "named platform wins over :default"
    (is (= [1] (eval-rc "#?(:clj 1 :default 99)" {:platform :clj})))))

(deftest eval-rc-recurses-into-collections
  (testing "#? nested inside a list"
    (is (= '[(f 1)] (eval-rc "f(#?(:clj 1 :cljs 2))" {:platform :clj}))))
  (testing "#? nested inside a vector"
    (is (= [[:a 1 :b]] (eval-rc "[:a #?(:clj 1 :cljs 2) :b]" {:platform :clj}))))
  (testing "#? as a map value"
    (is (= [{:a 1}] (eval-rc "{:a #?(:clj 1 :cljs 2)}" {:platform :clj}))))
  (testing "#? as a map key"
    (is (= [{:a 1}] (eval-rc "{#?(:clj :a :cljs :b) 1}" {:platform :clj}))))
  (testing "#? inside a set"
    (is (= [#{:a 1}] (eval-rc "#{:a #?(:clj 1 :cljs 2)}" {:platform :clj})))))

(deftest eval-rc-splicing
  (testing "#?@ inside a vector splices items in"
    (is (= [[:a 1 2 :b]] (eval-rc "[:a #?@(:clj [1 2] :cljs [3]) :b]" {:platform :clj}))))
  (testing "#?@ inside a list splices"
    (is (= '[(f x y)] (eval-rc "f(#?@(:clj [x y] :cljs [z]))" {:platform :clj}))))
  (testing "#?@ inside a set splices"
    (is (= [#{:a 1 2}] (eval-rc "#{:a #?@(:clj [1 2] :cljs [3])}" {:platform :clj}))))
  (testing "#?@ at top level splices into :forms"
    (is (= [1 2] (eval-rc "#?@(:clj [1 2])" {:platform :clj}))))
  (testing "#?@ with no match contributes zero forms"
    (is (= [[:a :b]] (eval-rc "[:a #?@(:cljs [1 2]) :b]" {:platform :clj})))))

(deftest eval-rc-errors
  ;; A feature that MATCHES with no form after it. One that does not match
  ;; needs none, as in Clojure — so the source names the feature it is read for.
  (testing "a matched feature with no form throws"
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                 (eval-rc "#?(:clj)" {:platform :clj})))
    (is (= [] (eval-rc "#?(:clj)" {:platform :cljs}))))
  (testing "#?@ matched value must be sequential"
    (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                          #"non-sequential"
                          (eval-rc "[:a #?@(:clj 42) :b]" {:platform :clj})))))

(deftest eval-rc-platform-opt
  (testing ":platform opt overrides the compile-time default"
    (is (= [:cljs-thing]
           (eval-rc "#?(:clj :jvm-thing :cljs :cljs-thing)" {:platform :cljs})))))

(deftest eval-rc-passthrough-for-non-rc
  (testing "plain atoms pass through unchanged"
    (is (= '[x] (eval-rc "x")))
    (is (= [42] (eval-rc "42")))
    (is (= [:k] (eval-rc ":k")))
    (is (= ["s"] (eval-rc "\"s\""))))
  (testing "plain collections with no RC pass through"
    (is (= '[(f x y)] (eval-rc "f(x y)")))
    (is (= [[:a :b]] (eval-rc "[:a :b]")))
    (is (= [{:a 1 :b 2}] (eval-rc "{:a 1 :b 2}")))))

(deftest eval-rc-deeply-nested
  (testing "nested #? evaluates inside-out"
    (is (= [[1]] (eval-rc "[#?(:clj #?(:clj 1 :cljs 2) :cljs 3)]" {:platform :clj}))))
  (testing "#? deep inside nested collections"
    (is (= '[(f [:a {:k 1}])]
           (eval-rc "f([:a {:k #?(:clj 1 :cljs 2)}])" {:platform :clj})))))

(deftest eval-rc-inside-syntax-quote
  (testing "#? inside ` is evaluated (matches native Clojure read-time semantics)"
    (let [[form] (eval-rc "`#?(:clj x :cljs y)" {:platform :clj})]
      ;; After eval-rc, the SQ wraps just `x (the CljReaderConditional is gone)
      (is (forms/syntax-quote? form))
      (is (= 'x (:form form)))))
  (testing "#? inside ` with no match drops the whole syntax-quote form"
    (is (= [] (eval-rc "`#?(:cljs y)" {:platform :clj}))))
  (testing "#? inside ~ (unquote)"
    ;; `f(~#?(:clj a :cljs b)) — syntax-quote around a call whose single arg is ~#?
    (let [[outer] (eval-rc "`f(~#?(:clj a :cljs b))" {:platform :clj})
          call (:form outer)
          arg  (second call)]
      (is (forms/syntax-quote? outer))
      (is (= 'f (first call)))
      (is (forms/unquote? arg))
      (is (= 'a (:form arg))))))

(deftest eval-rc-contract-check
  (testing "missing :forms fails with pipeline-error"
    (try (stages/step-evaluate-reader-conditionals {:source "" :cst []})
         (is false "should have thrown")
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
           (let [data (ex-data e)]
             (is (= :m1clj/pipeline-error (:type data)))
             (is (= :step-evaluate-reader-conditionals (:stage data)))
             (is (contains? (set (:missing-ctx data)) :forms)))))))

(deftest eval-rc-is-idempotent-on-plain-forms
  (testing "running the step twice is a no-op (idempotent on already-evaluated forms)"
    (let [after-first  (stages/step-evaluate-reader-conditionals (run-stages "#?(:clj 1 :cljs 2)"))
          after-second (stages/step-evaluate-reader-conditionals after-first)]
      (is (= (:forms after-first) (:forms after-second))))))

;; ---------------------------------------------------------------------------
;; Pipeline composition — tooling vs. eval paths
;; ---------------------------------------------------------------------------

(deftest tooling-path-preserves-reader-conditionals
  (testing "run-stages keeps reader conditionals as records"
    (let [forms (:forms (run-stages "#?(:clj 1 :cljs 2)"))]
      (is (forms/clj-reader-conditional? (first forms))))))

;; ---------------------------------------------------------------------------
;; A shebang is trivia
;; ---------------------------------------------------------------------------

(deftest shebang-is-trivia
  (testing "a shebang line reads to no form"
    (let [ctx (run-stages "#!/usr/bin/env bb\n+(1 2)")]
      (is (= '[(+ 1 2)] (:forms ctx)))))
  (testing "shebang with \\r\\n line ending"
    (let [ctx (run-stages "#!/usr/bin/env bb\r\n+(1 2)")]
      (is (= '[(+ 1 2)] (:forms ctx)))))
  (testing "shebang with bare \\r line ending"
    (let [ctx (run-stages "#!/usr/bin/env bb\r+(1 2)")]
      (is (= '[(+ 1 2)] (:forms ctx)))))
  (testing "shebang-only file with no newline"
    (let [ctx (run-stages "#!/usr/bin/env bb")]
      (is (= [] (:forms ctx)))))
  (testing "no shebang — normal parsing"
    (let [ctx (run-stages "+(1 2)")]
      (is (= '[(+ 1 2)] (:forms ctx))))))

(deftest bom-stripping
  (testing "leading UTF-8 BOM is stripped"
    (let [ctx (run-stages "\uFEFF+(1 2)")]
      (is (= '[(+ 1 2)] (:forms ctx)))))
  (testing "BOM before shebang before content"
    (let [ctx (run-stages "\uFEFF#!/usr/bin/env bb\n+(1 2)")]
      (is (= '[(+ 1 2)] (:forms ctx)))))
  (testing "BOM-only file"
    (let [ctx (run-stages "\uFEFF")]
      (is (= [] (:forms ctx)))))
  (testing "internal FEFF is not stripped"
    ;; Only a BOM in position 0 is stripped; a U+FEFF inside a string literal
    ;; must survive through to the reader unchanged.
    (let [ctx (run-stages "\"a\uFEFFb\"")]
      (is (= ["a\uFEFFb"] (:forms ctx))))))

(deftest strip-bom-and-strip-shebang
  ;; The reader no longer strips anything (M13); a writer dropping a
  ;; preamble from its output — `meme`'s converters — uses these.
  (testing "strip-bom / strip-shebang are safe to call individually"
    (is (= "x" (stages/strip-bom "\uFEFFx")))
    (is (= "x" (stages/strip-bom "x")))
    (is (= "x" (stages/strip-shebang "#!foo\nx")))
    (is (= "x" (stages/strip-shebang "x")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F9, RC5-rc): branch selection is by key PRESENCE and by
;; POSITION, never by the branch value's truthiness.
;;
;; `eval-rc` derived the matched value with
;;   (or (some (fn [[k v]] (when (= k platform) v)) pairs)
;;       (some (fn [[k v]] (when (= k :default) v)) pairs))
;; which returns nil for a branch whose value IS nil or false — so the
;; :default branch ran instead, silently. `has-match?` right below it already
;; keyed on presence; the two lines disagreed and the one deciding the VALUE
;; was the wrong one. `clojure.core/read-string` with :read-cond :allow is the
;; oracle for every row here.
;; ---------------------------------------------------------------------------

(deftest eval-rc-selects-by-presence-and-position-not-truthiness
  (testing "a nil branch value is selected, not skipped"
    (is (= [nil] (eval-rc "#?(:clj nil :default 99)" {:platform :clj})))
    (is (= [nil] (eval-rc "#?(:clj nil)" {:platform :clj}))))
  (testing "a false branch value is selected, not skipped"
    (is (= [false] (eval-rc "#?(:clj false :cljs true)" {:platform :clj})))
    (is (= [false] (eval-rc "#?(:clj false :default 99)" {:platform :clj}))))
  (testing "truthy branches are unaffected — the control"
    (is (= [1] (eval-rc "#?(:clj 1 :default 99)" {:platform :clj})))
    (is (= [99] (eval-rc "#?(:cljs 1 :default 99)" {:platform :clj}))))
  (testing "selection is POSITIONAL: :default before the platform key wins"
    ;; Clojure scans pairs in order and takes the first whose key is an
    ;; active feature, with :default counting as one. Preferring the platform
    ;; key regardless of position is the plausible-but-wrong model.
    (is (= [1] (eval-rc "#?(:default 1 :clj 2)" {:platform :clj})))
    (is (= [2] (eval-rc "#?(:clj 2 :default 1)" {:platform :clj}))))
  (testing "no matching branch and no :default still yields nothing"
    (is (= [] (eval-rc "#?(:cljs 1)" {:platform :clj}))))
  (testing "splicing carries falsy items through"
    (is (= [[nil false]] (eval-rc "[#?@(:clj [nil false] :default [3])]" {:platform :clj})))))
