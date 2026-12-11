(ns m1clj-lang.repl-test
  "Tests for m1clj-lang.repl input-state logic and for the live REPL loop.
   input-state determines when the REPL has received complete, incomplete, or
   invalid input; the session tests below drive the real harness with a mocked
   line reader and assert what it prints."
  (:require [clojure.test :refer [deftest is testing]]
            [m1clj-lang.api :as lang]
            [m1clj-lang.repl]
            [m1clj-lang.grammar :as grammar]
            [meme.tools.clj.repl :as clj-repl]
            [meme.tools.clj.run :as clj-run]
            [meme.tools.clj.stages :as stages]
            [clojure.string :as str]))

;; Access private fns via var.
(def ^:private input-state m1clj-lang.repl/input-state)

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
;; The live loop — multi-line accumulation, EOF, and edge cases.
;;
;; These drove a private `read-input` helper until the loop was rebuilt around
;; the runner's split-units/prepare-unit pair (2026-09-17 review, F8). They now
;; drive the real harness and assert what a user would see, which is what they
;; were always about.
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

(defn- session
  "Run the real REPL over `lines`, returning what it wrote to out and err."
  ([lines] (session lines nil))
  ([lines extra]
   (let [out (java.io.StringWriter.)
         err (java.io.StringWriter.)]
     (binding [*out* out *err* err]
       (clj-repl/start (merge {:grammar grammar/grammar
                               :banner nil
                               :install-loader? false
                               :read-line (mock-read-line lines)}
                              extra)))
     {:out (str out) :err (str err)})))

(deftest session-single-line
  (testing "balanced single-line input evaluates and prints its result"
    (let [{:keys [out err]} (session ["+(1 2)"])]
      (is (str/includes? out "3"))
      (is (= "" err)))))

(deftest session-multi-line
  (testing "unbalanced input accumulates until balanced, showing the continuation prompt"
    (let [{:keys [out err]} (session ["vector(1" "  2)"])]
      (is (str/includes? out "  .. "))
      (is (str/includes? out "[1 2]"))
      (is (= "" err)))))

(deftest session-eof
  (testing "EOF on the first call ends the REPL with nothing evaluated"
    (let [{:keys [out err]} (session [])]
      (is (= "" err))
      (is (not (str/includes? out "  .. ")))))
  ;; This asserted silence until P4-R11. Both hosts report input that ends
  ;; inside a form; see `input-that-ends-inside-a-form-is-reported`.
  (testing "EOF after partial unbalanced input reports the unfinished form, once"
    (let [{:keys [err]} (session ["+(1 2"])]
      (is (= 1 (count (re-seq #"Error:" err))))
      (is (str/includes? err "Unclosed call")))))

(deftest session-discard-only
  (testing "discard-only input yields no forms, so nothing is printed"
    (let [{:keys [out err]} (session ["#_foo"])]
      (is (= "" err))
      (is (not (str/includes? out "foo"))))))

(deftest session-does-not-evaluate-inside-an-unfinished-discard
  ;; Scar tissue. `#_do(` used to classify as :complete, because `read-forms`
  ;; dropped `:discard` CST nodes before anything read their contents. The
  ;; prompt came back and the NEXT line — which the user wrote inside the
  ;; discard — was read as a top-level form of its own and evaluated.
  ;; "discarded" was printed by a REPL that had been told not to run it.
  (testing "an unfinished discard continues; the next line does not execute"
    (let [{:keys [out err]} (session ["#_do(" "println(\"discarded\")"])]
      (is (not (str/includes? out "discarded"))
          "the line inside the discard must not be evaluated")
      (is (str/includes? out "  .. ") "it is a continuation, not a complete unit")
      ;; The session ends inside the discard, which is reported (P4-R11).
      (is (str/includes? err "Unclosed call"))
      (is (not (str/includes? err "discarded")))))
  (testing "closing the discard discards it — still nothing evaluated"
    (let [{:keys [out err]} (session ["#_do(" "println(\"discarded\"))"])]
      (is (not (str/includes? out "discarded")))
      (is (= "" err))))
  (testing "the same code OUTSIDE a discard does run — the control"
    (let [{:keys [out]} (session ["do(" "println(\"live\"))"])]
      (is (str/includes? out "live"))))
  (testing "other unfinished shapes inside a discard continue too"
    (doseq [src ["#_[" "#_{" "#_#_do("]]
      (let [{:keys [out err]} (session [src])]
        ;; Unfinished when the session ends, and reported as that (P4-R11).
        (is (re-find #"Unclosed|Unexpected end of input" err) src)
        (is (str/includes? out "  .. ") src)))))

(deftest session-malformed-reports-immediately
  (testing "a malformed token is an error, not a continuation"
    (doseq [src ["1/" ")"]]
      (let [{:keys [out err]} (session [src])]
        (is (not= "" err) src)
        (is (not (str/includes? out "  .. ")) src)))))

(deftest session-blank-first-line
  (testing "a blank first line re-prompts rather than starting a continuation"
    (let [{:keys [out err]} (session ["" "+(1 2)"])]
      (is (= "" err))
      (is (str/includes? out "3"))
      (is (not (str/includes? out "  .. "))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F8): the REPL reads ONE unit, evaluates it,
;; then reads the next — the same split-units/prepare-unit pair the file runner
;; uses. It used to lower the whole input buffer first, so an `ns` or `require`
;; typed at the prompt could not affect anything typed after it on the same
;; line: `ns(probe) ::x` printed `:user/x` while moving the prompt to `probe`.
;; ---------------------------------------------------------------------------

(deftest ns-on-one-line-is-in-effect-for-what-follows-it
  (testing "an ns form affects the ::kw typed after it on the same line"
    (let [{:keys [out err]} (session ["ns(scar.f8.one) ::x"])]
      (is (= "" err))
      (is (str/includes? out ":scar.f8.one/x"))
      (is (not (str/includes? out ":user/x")))))
  (testing "a require in the same ns form establishes the alias for ::alias/x"
    (let [{:keys [out err]}
          (session ["ns(scar.f8.two :require([clojure.string :as s])) ::s/x"])]
      (is (= "" err))
      (is (str/includes? out ":clojure.string/x"))))
  (testing "two ordinary forms on one line both evaluate, in order"
    (let [{:keys [out]} (session ["+(1 2) +(3 4)"])]
      (is (str/includes? out "3"))
      (is (str/includes? out "7"))
      (is (< (str/index-of out "3") (str/index-of out "7"))))))

(deftest an-error-does-not-end-the-line
  ;; What `clojure.main/repl` does, measured: `(/ 1 0) (println :after)` on
  ;; one line prints the error and then `:after`, and so does a line whose
  ;; first form does not read (`#nosuch 1 (println :after)`). The hand-rolled
  ;; loop abandoned the rest of the input after the first error, and this
  ;; test said that was parity with the host. It was not; since Phase 4 the
  ;; loop IS the host's.
  (testing "after an evaluation error the rest of the line still runs"
    (let [{:keys [out err]} (session ["println(\"ran-first\") no-such-symbol-xyz println(\"after\")"])]
      (is (str/includes? out "ran-first"))
      (is (str/includes? out "after"))
      (is (< (str/index-of out "ran-first") (str/index-of out "after")))
      (is (not= "" err))))
  (testing "and after a form that does not read"
    (let [{:keys [out err]} (session ["#nosuch-tag-xyz 1 println(\"after\")"])]
      (is (str/includes? out "after"))
      (is (str/includes? err "No reader function for tag nosuch-tag-xyz")))))

(deftest prepare-unit-runs-once-per-unit
  ;; The old loop re-read the whole growing buffer on every line, so a data
  ;; reader in the first unit fired once per line. The skip counter makes it
  ;; exactly once, however many lines the input spans.
  (testing "a data reader in the first unit is invoked once across three lines"
    (let [n (atom 0)]
      (binding [*data-readers* (assoc *data-readers* 'scar/count
                                      (fn [x] (swap! n inc) x))]
        (let [{:keys [out]} (session ["#scar/count [1] vector(1" "2" "3)"])]
          (is (= 1 @n))
          (is (str/includes? out "[1 2 3]")))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F9): a supplied :resolve-symbol is INSTALLED,
;; not merely allowed to displace the default. The option is documented on
;; `start`; passing it used to switch the default off and install nothing, so
;; the resolver was called zero times and `` `x `` printed bare `x`.
;; ---------------------------------------------------------------------------

(deftest supplied-resolve-symbol-is-used
  (testing "the supplied resolver is called, and its result is what appears"
    (let [calls (atom 0)
          {:keys [out err]} (session ["`x"] {:resolve-symbol
                                             (fn [_] (swap! calls inc)
                                               'custom.ns/rewritten)})]
      (is (= "" err))
      (is (= 1 @calls))
      (is (str/includes? out "custom.ns/rewritten"))))
  (testing "with no override the default resolver still qualifies against *ns*"
    (let [{:keys [out]} (session ["`x"])]
      (is (str/includes? out "/x"))
      (is (not (str/includes? out "custom.ns"))))))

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
;; never classifies it `:incomplete` and the live loop prints the error and
;; re-prompts — rather than printing "  .. " forever, waiting for input that
;; can never complete something already known to be wrong.
;;
;; It was `:invalid` until Phase 3's review (R-F3). It is `:complete` now: an
;; alias can be one an earlier form of the same input creates, which the
;; predicate cannot know and the loop finds out. See
;; `input-state-leaves-resolution-to-the-loop`.
;; ---------------------------------------------------------------------------

(deftest input-state-unknown-auto-keyword-alias-is-never-incomplete
  (let [opts {:grammar grammar/grammar
              :resolve-keyword clj-run/default-resolve-keyword}]
    (testing "an unregistered alias is :complete — the loop reports it — never :incomplete"
      (is (= :complete (clj-repl/input-state "::nosuch-alias-xyz/kw" opts))))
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

;; Phase 3 review, R-F3. `input-state` reads the whole input before any of it
;; is evaluated. Read in eval mode, it called input `:invalid` that the live
;; loop evaluates: a tag, a record or an alias that an EARLIER form of the same
;; input defines is not resolvable yet. Whether those resolve is the loop's to
;; find out, form by form; the input is complete.
(deftest input-state-leaves-resolution-to-the-loop
  (is (= :complete (input-state "def(^::private x 1) x")))
  (is (= :complete (input-state "meta(^::tag [])")))
  (is (= :complete (input-state "ns(f1.a) defrecord(R [a]) #f1.a.R{:a 1}")))
  (is (= :complete (input-state "set!(*data-readers* assoc(*data-readers* 'my/t inc)) #my/t 1")))
  (is (= :complete (input-state "require('[clojure.string :as s]) ::s/x")))
  (testing "a tag nothing defines is the loop's error to print, not a reason to wait or to refuse"
    (is (= :complete (input-state "#nosuch/tag 1"))))
  (testing "what is wrong whatever is evaluated stays :invalid"
    (is (= :invalid (input-state "#?(:clj)")))
    (is (= :invalid (input-state "{:a 1 :a 2}"))))
  (testing "and unfinished input stays :incomplete, resolution or not"
    (is (= :incomplete (input-state "#nosuch/tag [")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (Phase 4 — M25, H7, L11): the REPL is `clojure.main/repl` with
;; a guest `:read`.
;;
;; The loop was hand-rolled, and had none of what the host's loop keeps:
;; `*1`/`*2`/`*3`/`*e` were never set, so `inc(*1)` was a NullPointerException
;; (M25); the only binding frame was `*ns*`, so `set!(*warn-on-reflection* …)`
;; at the prompt changed the CALLER's value. The prompt printed `user` for a
;; namespace named `user-<uuid>` — Babashka's task namespace — which hid that
;; the REPL was evaluating there (H7).
;; ---------------------------------------------------------------------------

(defn- user-session-with [lines extra]
  (binding [*ns* (the-ns 'user)]
    (session lines extra)))

(defn- user-session
  "`session`, started in `user` whatever namespace the test runs in."
  [lines]
  (user-session-with lines nil))

(deftest the-repl-keeps-the-hosts-result-vars
  (testing "*1 *2 *3 hold the last three results"
    (let [{:keys [out err]} (user-session ["+(1 2)" "inc(*1)" "[*1 *2 *3]"])]
      (is (= "" err))
      (is (str/includes? out "[4 3 nil]"))))
  (testing "*e holds the last error — raised by evaluation, or by reading"
    (let [{:keys [out]} (user-session ["/(1 0)" "ex-message(*e)"])]
      (is (str/includes? out "\"Divide by zero\"")))
    (let [{:keys [out]} (user-session ["1/" "some?(*e)"])]
      (is (str/includes? out "true")))))

(deftest a-session-ends-with-its-own-bindings
  (binding [*ns* (the-ns 'user) *warn-on-reflection* false *unchecked-math* false]
    (let [{:keys [out err]} (session ["set!(*warn-on-reflection* true)"
                                      "set!(*unchecked-math* true)"
                                      "ns(scar.p4.session)"
                                      "[*warn-on-reflection* *unchecked-math* str(*ns*)]"])]
      (is (= "" err))
      (is (str/includes? out "[true true \"scar.p4.session\"]")
          "inside the session they hold")
      (is (false? *warn-on-reflection*))
      (is (false? *unchecked-math*))
      (is (= 'user (ns-name *ns*)))))
  (remove-ns 'scar.p4.session))

(deftest the-transcript-is-the-hosts
  ;; Exact, because the two ways this went wrong are both about counting: a
  ;; prompt printed twice after the last form of a line, and none printed
  ;; after an input that yields no form.
  (testing "one prompt per input; none between two forms of one line"
    (is (= (str "user=> 3\n"
                "user=> 1\n2\n"
                "user=> "            ; #_x — nothing to evaluate
                "user=> "            ; a blank line
                "user=> nil\n"
                "scar.p4.transcript=> :scar.p4.transcript/k\n"
                "scar.p4.transcript=> ")
           (:out (user-session ["+(1 2)" "1 2" "#_x" "" "ns(scar.p4.transcript)" "::k"]))))
    (remove-ns 'scar.p4.transcript))
  (testing "a continuation prompt per extra line, then the result"
    (is (= "user=>   ..   .. [1 2 3]\nuser=> "
           (:out (user-session ["vector(1" "2" "3)"])))))
  (testing "a form before an unfinished one is evaluated before more is asked for"
    (is (= "user=> 1\n  .. [2]\nuser=> "
           (:out (user-session ["1 vector(" "2)"])))))
  (testing "the prompt is the namespace, as it is"
    (let [n (create-ns 'user-12345678-9abc)]
      (try
        (is (str/starts-with? (:out (binding [*ns* n] (session ["1"]))) "user-12345678-9abc=> "))
        (finally (remove-ns 'user-12345678-9abc))))))

(deftest errors-are-printed-by-whoever-raised-them
  (testing "a reader error: against the input, with a caret"
    (let [{:keys [err]} (user-session ["+(1 1/)"])]
      (is (str/includes? err "Invalid number: 1/"))
      (is (str/includes? err "1 | +(1 1/)"))
      (is (str/includes? err "^"))))
  (testing "an evaluation error: by the host, as in any clojure.main REPL"
    (let [{:keys [err]} (user-session ["/(1 0)"])]
      (is (str/includes? err "Divide by zero"))
      (is (str/includes? err "Execution error (ArithmeticException)"))
      (is (not (str/includes? err " | "))))))

(deftest the-embedders-knobs-still-turn
  (testing ":eval is the caller's evaluator"
    (let [seen (atom [])
          {:keys [out]} (user-session-with ["+(1 2)" "3"] {:eval (fn [form] (swap! seen conj form) :evaluated)})]
      (is (= '[(+ 1 2) 3] @seen))
      (is (= "user=> :evaluated\nuser=> :evaluated\nuser=> " out))))
  (testing ":prelude runs before the first prompt, inside the session"
    (let [{:keys [out err]} (user-session-with ["prelude-var"] {:prelude '[(def prelude-var 41)]})]
      (is (= "" err))
      (is (= "user=> 41\nuser=> " out))
      (ns-unmap 'user 'prelude-var)))
  (testing ":banner is printed once, first"
    (is (str/starts-with? (:out (user-session-with ["1"] {:banner "hello"})) "hello\nuser=> 1\n"))))

;; ---------------------------------------------------------------------------
;; Phase 4 adversarial review
;; ---------------------------------------------------------------------------

(deftest a-discard-that-spans-lines-does-not-cost-the-form-after-it
  ;; P4-R1. The reader counted the units it had finished and re-split the
  ;; input when a line was added. A discard written after the last form was
  ;; a unit of its own; once the next line put a form after it, it rode on
  ;; that form instead, the count pointed one unit too far, and the form was
  ;; never evaluated. Every top-level discard is a unit now, wherever it is.
  (testing "the form after two discards, the second finished on the next line"
    (let [{:keys [out err]} (user-session ["#_println(\"a\") #_println(" "  \"b\") println(\"c\")"])]
      (is (= "" err))
      (is (str/includes? out "c\nnil"))
      (is (not (str/includes? out "a")))
      (is (not (str/includes? out "b")))))
  (testing "1 #_2 #_⏎3 4 5 is 1 4 5, as in Clojure"
    (is (= "user=> 1\n  .. 4\n5\nuser=> "
           (:out (user-session ["1 #_2 #_" "3 4 5"])))))
  (testing "a discard is read once: its error is reported once, and the form after it still runs"
    (let [{:keys [out err]} (user-session ["#_{:a 1 :a 2} println(\"after\")"])]
      (is (= 1 (count (re-seq #"Duplicate key" err))))
      (is (str/includes? out "after")))))

(deftest the-legacy-run-fn-still-has-its-forms-expanded-at-the-prompt
  ;; P4-R2, the REPL half: `meme.tools.repl/start` with `:run-fn`.
  (let [lines (atom ["x"])
        out (with-out-str
              (binding [*ns* (the-ns 'user)]
                (meme.tools.repl/start
                 {:run-fn (fn [_ _] {:forms [:raw]})
                  :expand-forms (fn [forms _] (map #(if (= :raw %) :expanded %) forms))
                  :read-line (fn [] (let [l (first @lines)] (swap! lines rest) l))})))]
    (is (str/includes? out ":expanded"))
    (is (not (str/includes? out ":raw")))))

(deftest input-that-ends-inside-a-form-is-reported
  ;; P4-R11. Both hosts say so — "EOF while reading" — and then leave. The
  ;; guest left without a word, and a piped script that ended mid-form
  ;; looked like one that had run.
  (let [{:keys [out err]} (user-session ["1" "+(1"])]
    (is (str/starts-with? out "user=> 1\nuser=>   .. "))
    (is (re-find #"(?i)unclosed|expected|EOF" err) err)
    (is (str/includes? err "+(1") "shown against the input")))

(deftest a-read-error-thrown-again-is-shown-against-its-own-input
  ;; P4-R11. `throw(*e)` after a read error raised the same exception, and
  ;; it was formatted against the line that threw it again.
  (let [{:keys [err]} (user-session ["+(1 1/)" "throw(*e)"])]
    (is (= 2 (count (re-seq #"1 \| \+\(1 1/\)" err))) err)
    (is (not (str/includes? err "1 | throw(*e)")))))

;; ---------------------------------------------------------------------------
;; W35: the REPL re-split the whole input and prepared its unfinished last
;; unit again on every line, so a form of n lines cost n² — 500 lines took
;; 28.7 s on Babashka, 0.27 s as a file. It tracks open delimiters and
;; strings line by line now, and splits and prepares again only when the form
;; may be complete. Counted, not timed.
;; ---------------------------------------------------------------------------

(deftest a-long-form-is-prepared-a-bounded-number-of-times
  (let [splits (atom 0)
        prepares (atom 0)
        real-split clj-run/split-units
        real-read clj-run/read-unit
        lines (concat ["count([" ] (repeat 498 "1 \"a(\" \\( ;; ]")
                      ["])"])]
    (with-redefs [clj-run/split-units (fn [& args] (swap! splits inc) (apply real-split args))
                  clj-run/read-unit (fn [& args] (swap! prepares inc) (apply real-read args))]
      (let [{:keys [out err]} (session lines)]
        (is (str/includes? out "1494") (str out err))
        (is (= "" err))))
    (is (<= @prepares 3) (str @prepares " preparations for 500 lines"))
    (is (<= @splits 3) (str @splits " splits for 500 lines"))))

(deftest an-error-in-the-first-line-of-a-form-is-still-shown-at-once
  ;; The unfinished unit is prepared once, when it first appears, so an error
  ;; on that line is reported before another line is read, as the host's
  ;; REPL reports it.
  (let [{:keys [out err]} (session ["[1 2 ::]" "+(1 2)"])]
    (is (str/includes? err "Invalid") err)
    (is (str/includes? out "3") out))
  (let [read (atom 0)
        lines ["[1 2 #<" "3]" "+(1 1)"]
        rl (let [remaining (atom lines)]
             (fn [] (swap! read inc) (let [x (first @remaining)] (swap! remaining rest) x)))
        out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (binding [*out* out *err* err]
      (clj-repl/start {:grammar grammar/grammar :banner nil :install-loader? false
                       :read-line rl}))
    (is (not (str/blank? (str err))) "an error was reported")
    (is (str/includes? (str out) "2") (str out))))

;; ---------------------------------------------------------------------------
;; Phase D review 2-4. The line scan that spares the REPL a re-split had
;; three ways to keep waiting on a unit the reader would have finished.
;; - It looked only at the end of the line, so a line that closed the
;;   pending form and opened another left it "open": the closed form was
;;   held back, never ran at EOF, and the EOF error named it.
;; - It took every `#!` for a comment, while `#` is a constituent of a
;;   symbol or keyword: `:a#!b]` hid the `]`.
;; - It ended a comment only at LF, while the lexer ends one at CR, U+2028
;;   and U+2029.
;; ---------------------------------------------------------------------------

(deftest a-line-that-closes-the-pending-form-hands-it-over
  (testing "closed and another opened on one line"
    (let [{:keys [out err]} (session ["def(x" "  1) def(y"])]
      (is (str/includes? out "#'user/x") out)
      (is (str/includes? err "line 2") err)))
  (testing "a string closed and a vector opened"
    (let [{:keys [out]} (session ["println(\"a\"" ") [1"])]
      (is (str/includes? out "a\n") out)))
  (testing "a later form is still read and evaluated"
    (let [{:keys [out err]} (session ["[1" "] [2" "3]" "+(1 2)"])]
      (is (str/includes? out "[1]") out)
      (is (str/includes? out "[2 3]") out)
      (is (str/includes? out "3") out)
      (is (= "" err) err))))

(deftest a-hash-bang-inside-a-token-hides-nothing
  (let [{:keys [out err]} (session ["'[1" "a#!b :k#!x]" "+(1 2)"])]
    (is (str/includes? out "[1 a#!b :k#!x]") (str out err))
    (is (str/includes? out "3") out)
    (is (= "" err) err)))

(deftest a-comment-ends-where-the-lexer-ends-it
  (doseq [[label nl] [["U+2028" " "] ["U+2029" " "] ["CR" "\r"]]]
    (let [{:keys [out err]} (session ["[1" (str "; c" nl " 2]") "+(1 2)"])]
      (is (str/includes? out "[1 2]") (str label ": " out err))
      (is (str/includes? out "3") (str label ": " out)))))
