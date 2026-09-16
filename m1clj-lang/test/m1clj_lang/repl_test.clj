(ns m1clj-lang.repl-test
  "Tests for m1clj-lang.repl input-state logic and read-input multi-line accumulation.
   input-state determines when the REPL has received complete, incomplete, or invalid input."
  (:require [clojure.test :refer [deftest is testing]]
            [m1clj-lang.api :as lang]
            [m1clj-lang.repl]
            [m1clj-lang.grammar :as grammar]
            [meme.tools.clj.repl :as clj-repl]
            [meme.tools.clj.run :as clj-run]
            [meme.tools.clj.stages :as stages]
            [meme.tools.repl]))

;; Access private fns via var.
(def ^:private input-state m1clj-lang.repl/input-state)
(def ^:private read-input* @#'meme.tools.repl/read-input)
(defn- stages-with-m1clj-grammar
  "Wrapper that passes meme's grammar to the commons stages pipeline."
  [s opts]
  (stages/run s (assoc (or opts {}) :grammar grammar/grammar)))
(defn- read-input
  "Wrapper that injects meme stages/run as the run-fn."
  [prompt read-line-fn reader-opts]
  (read-input* prompt read-line-fn reader-opts stages-with-m1clj-grammar))

(deftest input-state-complete
  (testing "simple balanced call"
    (is (= :complete (input-state "+(1 2)"))))
  (testing "nested calls balanced"
    (is (= :complete (input-state "map(inc filter(even? [1 2 3]))"))))
  (testing "vector balanced"
    (is (= :complete (input-state "[1 2 3]"))))
  (testing "nested vectors"
    (is (= :complete (input-state "[[1 2] [3 4]]"))))
  (testing "map balanced"
    (is (= :complete (input-state "{:a 1 :b 2}"))))
  (testing "set literal balanced"
    (is (= :complete (input-state "#{1 2 3}"))))
  (testing "def call balanced"
    (is (= :complete (input-state "def(x 42)"))))
  (testing "nested call balanced"
    (is (= :complete (input-state "defn(f [x] +(x 1))"))))
  (testing "empty input is complete"
    (is (= :complete (input-state ""))))
  (testing "simple symbol"
    (is (= :complete (input-state "foo"))))
  (testing "string with parens inside"
    (is (= :complete (input-state "\"hello (world)\""))))
  (testing "comment containing unbalanced paren"
    (is (= :complete (input-state "foo(1) ; unclosed ("))))
  (testing "#() is complete"
    (is (= :complete (input-state "#(inc(%))"))))
  (testing "#_ discard-only input is complete"
    (is (= :complete (input-state "#_foo"))))
  (testing "#_ #_ double discard is complete"
    (is (= :complete (input-state "#_ #_ a b")))))

(deftest input-state-incomplete
  (testing "unbalanced open paren"
    (is (= :incomplete (input-state "+(1 2"))))
  (testing "unbalanced open bracket"
    (is (= :incomplete (input-state "[1 2 3"))))
  (testing "unbalanced open brace"
    (is (= :incomplete (input-state "{:a 1"))))
  (testing "unclosed call"
    (is (= :incomplete (input-state "defn(f [x] +(x 1)"))))
  ;; G2: bare # / lone \ at EOF — the dispatch target / char body is still to
  ;; come, so the REPL keeps reading instead of rejecting.
  (testing "bare # at EOF is incomplete"
    (is (= :incomplete (input-state "#"))))
  (testing "lone \\ at EOF is incomplete"
    (is (= :incomplete (input-state "\\")))))

(deftest input-state-incomplete-strings
  (testing "unterminated string is :incomplete"
    (is (= :incomplete (input-state "\"unterminated"))))
  (testing "unterminated string with content is :incomplete"
    (is (= :incomplete (input-state "\"hello world"))))
  (testing "unterminated regex is :incomplete"
    (is (= :incomplete (input-state "#\"pattern")))))

(deftest input-state-invalid
  (testing "1/ is invalid, not incomplete — malformed number"
    (is (= :invalid (input-state "1/"))))
  (testing "unbalanced close paren is invalid"
    (is (= :invalid (input-state "+(1 2))"))))
  (testing ") alone is invalid"
    (is (= :invalid (input-state ")"))))
  ;; G2 half-fix-trap guard: a genuinely-invalid dispatch / char literal must
  ;; stay :invalid — only the bare-EOF cases promote to :incomplete.
  (testing "#=foo (read-eval dispatch) stays invalid"
    (is (= :invalid (input-state "#=foo"))))
  (testing "malformed char literal stays invalid"
    (is (= :invalid (input-state "\\xx")))))

(deftest incomplete-errors-carry-ex-data-key
  (testing "EOF errors have :incomplete true in ex-data"
    (doseq [input ["+(1 2" "[1 2 3" "{:a 1" "#" "\\"]]
      (let [e (try (lang/m1clj->forms input)
                   nil
                   (catch Exception e e))]
        (is (some? e) (str "expected error for: " input))
        (is (true? (:incomplete (ex-data e)))
            (str "expected :incomplete in ex-data for: " input)))))
  (testing ") alone produces error"
    (let [e (try (lang/m1clj->forms ")")
                 nil
                 (catch Exception e e))]
      (is (some? e) "expected error for: )")
      (is (not (:incomplete (ex-data e)))
          "expected no :incomplete for: )"))))

;; ---------------------------------------------------------------------------
;; read-input — multi-line accumulation, EOF, and edge cases
;; ---------------------------------------------------------------------------

(defn- mock-read-line
  "Returns a read-line-fn that yields successive strings from `lines`,
   then `nil` (EOF) for all subsequent calls."
  [lines]
  (let [remaining (atom lines)]
    (fn []
      (let [xs @remaining]
        (if (seq xs)
          (do (swap! remaining rest)
              (first xs))
          nil)))))

(deftest read-input-single-line
  (testing "balanced single-line input returns immediately with cached forms"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line ["+(1 2)"]) nil))]
      (is (= "+(1 2)" (:input result)))
      (is (= '[(+ 1 2)] (:forms result))))))

(deftest read-input-multi-line
  (testing "unbalanced input accumulates until balanced"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line ["defn(f [x]"
                                                      "  +(x 1))"]) nil))]
      (is (= "defn(f [x]\n  +(x 1))" (:input result)))
      (is (some? (:forms result))))))

(deftest read-input-eof
  (testing "nil from read-line-fn on first call returns nil"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line []) nil))]
      (is (nil? result))))
  (testing "nil after partial unbalanced input returns nil"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line ["+(1 2"]) nil))]
      (is (nil? result)))))

(deftest read-input-discard-only
  (testing "discard-only input is complete and returns immediately"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line ["#_foo"]) nil))]
      (is (= "#_foo" (:input result)))
      (is (= [] (:forms result))))))

(deftest read-input-malformed-returns-immediately
  (testing "malformed input returns immediately with :error"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line ["1/"]) nil))]
      (is (= "1/" (:input result)))
      (is (some? (:error result)))))
  (testing ") alone returns immediately with :error"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line [")"]) nil))]
      (is (= ")" (:input result)))
      (is (some? (:error result))))))

(deftest read-input-blank-first-line
  (testing "blank first line returns empty string immediately, not continuation"
    (let [result (binding [*out* (java.io.StringWriter.)]
                   (read-input "=> " (mock-read-line [""]) nil))]
      (is (= "" result)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: meme.tools.clj.repl/start without :grammar must fail with a
;; named ex-info, not silently boot a half-configured REPL. Built-in m1clj-lang
;; injects grammar in its shim; user-written sibling langs must do the same.
;; ---------------------------------------------------------------------------

(deftest tools-clj-repl-start-without-grammar-throws
  (testing "missing :grammar surfaces as :m1clj/missing-grammar ex-info"
    (try (clj-repl/start {:install-loader? false})
         (is false "expected :m1clj/missing-grammar but no exception thrown")
         (catch clojure.lang.ExceptionInfo e
           (is (= :m1clj/missing-grammar (:type (ex-data e))))
           (is (re-find #"requires :grammar" (ex-message e)))))))

;; Scar tissue (review B8): EOF-mid-token cases the REPL must treat as
;; continuations (:incomplete), not reject (:invalid) or accept (:complete).
(deftest input-state-incomplete-escaped-quote-string
  (testing "string ending in an escaped quote at EOF is :incomplete"
    (is (= :incomplete (input-state (str \" "abc" \\ \"))))
    (is (= :incomplete (input-state (str \" \\ \"))))))

(deftest input-state-incomplete-discard
  (testing "lone #_ at EOF is :incomplete; #_ with a target is complete"
    (is (= :incomplete (input-state "#_")))
    (is (= :complete (input-state "#_foo")))))

;; Scar tissue (review B10d): input-state must run the RC-eval pipeline like the
;; live loop, so a malformed reader conditional is :invalid, not :complete.
(deftest input-state-malformed-reader-conditional-is-invalid
  (testing "malformed #?(:clj) (odd forms) is :invalid"
    (is (= :invalid (input-state "#?(:clj)"))))
  (testing "well-formed reader conditionals stay :complete"
    (is (= :complete (input-state "#?(:clj 1)")))
    (is (= :complete (input-state "#?(:clj 1 :cljs 2)")))))

;; ---------------------------------------------------------------------------
;; Q5: the `:stages {:run-fn …}` escape hatch is gone from the REPL as well as
;; the runner. Passing it is an error rather than a silent downgrade to the
;; pipeline it used to substitute.
;; ---------------------------------------------------------------------------

(deftest repl-start-rejects-the-stages-escape-hatch
  (testing "the refusal happens before anything is installed or started"
    (try (clj-repl/start {:install-loader? false
                          :grammar grammar/grammar
                          :stages {:run-fn (fn [_ _] {:forms []})}})
         (is false "expected :m1clj/deprecated-opt but no exception thrown")
         (catch clojure.lang.ExceptionInfo e
           (is (= :m1clj/deprecated-opt (:type (ex-data e))))
           (is (= :stages (:opt (ex-data e))))
           (is (re-find #"no longer supported" (ex-message e)))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC2b / Q1): with the strict resolver, an unregistered
;; `::alias/kw` throws. The error carries no `:incomplete` key, so `input-state`
;; classifies it `:invalid` and the live loop prints the error and re-prompts —
;; rather than printing "  .. " forever, waiting for input that can never
;; complete something already known to be wrong.
;; ---------------------------------------------------------------------------

(deftest input-state-unknown-auto-keyword-alias-is-invalid
  (let [opts {:grammar grammar/grammar
              :resolve-keyword clj-run/default-resolve-keyword}]
    (testing "an unregistered alias is :invalid, never :incomplete"
      (is (= :invalid (clj-repl/input-state "::nosuch-alias-xyz/kw" opts))))
    (testing "a bare ::kw is :complete — it resolves against the current ns"
      (is (= :complete (clj-repl/input-state "::plain" opts))))
    (testing "a registered alias is :complete"
      (binding [*ns* (the-ns 'm1clj-lang.repl-test)]
        (try
          (alias 'strq 'clojure.string)
          (is (= :complete (clj-repl/input-state "::strq/kw" opts)))
          (finally (ns-unalias *ns* 'strq)))))
    (testing "genuinely unbalanced input is still :incomplete, not :invalid"
      ;; The control: if the resolver error leaked an :incomplete key, this
      ;; assertion would still pass while the one above silently flipped.
      (is (= :incomplete (clj-repl/input-state "+(1 2" opts))))))
