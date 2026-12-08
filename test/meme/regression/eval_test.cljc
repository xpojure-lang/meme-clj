(ns meme.regression.eval-test
  "Scar tissue: the reader in `:eval` mode (Phase 3 of the 2026-09-26
   remediation). Evaluation used to be two passes over tooling forms —
   `step-evaluate-reader-conditionals`, then `step-expand-syntax-quotes` — and
   a pass over forms cannot see what the reader knew: metadata is a side
   channel on a form, and a branch that will be thrown away looks like any
   other. Each test here is a case one of those passes got wrong, with what
   `clojure.core/read` under `:read-cond :allow` does stated beside it.

   Portable: every source selects for an explicit `:features #{:clj}`, so the
   ClojureScript build reads the same branches. The evaluated halves live in
   `meme.metadata-conservation-test` (G2) and the guests' `run_test`s."
  (:require [clojure.test :refer [deftest is testing]]
            [m1clj-lang.api :as lang]
            [m1clj-lang.grammar :as m1-grammar]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [meme.tools.clj.stages :as stages]))

(defn- read-with [grammar src opts]
  ;; `:resolve-symbol identity`: on the JVM eval mode qualifies a
  ;; syntax-quoted symbol against `*ns*` unless told otherwise, and these
  ;; expectations are the same on every host.
  (:forms (-> {:source src
               ;; `:read-cond :allow`: these read `#?` for evaluation, which
               ;; the reader does only when asked, as `read` does (D-10).
               :opts (merge {:grammar grammar :mode :eval :read-cond :allow
                             :features #{:clj} :resolve-symbol identity}
                            opts)}
              stages/step-parse
              stages/step-read)))

(defn- rd
  "`src`, native Clojure syntax, as the forms `eval` takes."
  ([src] (rd src nil))
  ([src opts] (read-with clj-grammar/grammar src opts)))

(defn- rd-m1
  "`src`, m1clj syntax, as the forms `eval` takes."
  [src]
  (read-with m1-grammar/grammar src nil))

(defn- error-message [f]
  (try (f) nil (catch #?(:clj Exception :cljs :default) e (ex-message e))))

;; ---------------------------------------------------------------------------
;; C3. The two passes walked forms and never their metadata, so a reader
;; conditional, a `CljRaw` and a `CljSyntaxQuote` written in metadata reached
;; `eval` as records. `def(^{:private #?(:clj false :cljs true)} v 1)` made a
;; PRIVATE var: the record is truthy. In the AST metadata is a child node,
;; lowered by the same recursion as everything else.
;; ---------------------------------------------------------------------------

(deftest metadata-is-lowered-like-any-other-child
  (doseq [read [rd rd-m1]]
    (let [m (meta (first (read "^{:k #?(:clj 1 :cljs 2) :n 1e3 :s `x :v [#?@(:clj [1 2])]} [1]")))]
      (is (= {:k 1 :n 1000.0 :s '(quote x) :v [1 2]} m))
      (is (not (forms/raw? (:n m))))))
  (testing "a conditional as the metadata itself, and under a var-quote (M17a)"
    (is (= {:tag 'String} (meta (first (rd "^#?(:clj String :cljs js/String) s")))))
    (is (= '[(var v)] (rd "#'#?(:clj v)"))))
  (testing "a #?@ in a metadata map is spliced; tooling forms cannot (AST-12)"
    (is (= {:a 1} (meta (first (rd "^{#?@(:clj [:a 1])} x")))))
    (is (re-find #"not supported inside metadata"
                 (error-message #(clj-parser/clj->forms "^{#?@(:clj [:a 1])} x")))))
  (testing "a syntax-quote as metadata is checked after it expands (G6-2)"
    (is (= {:a true} (meta (first (rd "^`:a x")))))
    (is (re-find #"Metadata must be" (error-message #(rd "^`x y"))))))

;; ---------------------------------------------------------------------------
;; Eval forms are host values. `CljRaw` keeps `0xFF` printable as `0xFF`; it
;; is a tooling record and nothing downstream of `eval` can use one.
;; ---------------------------------------------------------------------------

(deftest eval-forms-hold-no-notation-wrapper
  (let [[v] (rd "[\\u0041 1e3 {:k 1e2} #{1E1} \"\\u0041\"]")]
    (is (= [\A 1000.0 {:k 100.0} #{10.0} "A"] v))
    (is (not-any? forms/raw? (tree-seq coll? seq v))))
  ;; Hex and octal, which the toolkit refuses on ClojureScript (G3-2).
  #?(:clj
     (let [[v] (rd "[0xFF {:k 0x10} #{010} \"\\101\"]")]
       (is (= [255 {:k 16} #{8} "A"] v))
       (is (not-any? forms/raw? (tree-seq coll? seq v)))))
  (testing "so metadata on a notated number is refused as on any number (G6-3)"
    (is (re-find #"Metadata cannot be applied to" (error-message #(rd "^:k 1e3"))))))

;; ---------------------------------------------------------------------------
;; M16. The branch was chosen by looking the platform key up among the pairs.
;; Clojure scans them in order, checks each feature until one matches, and
;; stops checking there. A typo'd feature silently dropped code:
;; `[#?(:cljs 1 :else 2)]` read as `[]`.
;; ---------------------------------------------------------------------------

(deftest features-are-checked-in-order-until-one-matches
  (testing "a reserved or non-keyword feature before the match is an error"
    (is (re-find #":else is reserved" (error-message #(rd "[#?(:cljs 1 :else 2)]"))))
    (is (re-find #":none is reserved" (error-message #(rd "[#?(:none 1)]"))))
    (is (re-find #"Feature should be a keyword" (error-message #(rd "[#?(\"x\" 2 :clj 1)]"))))
    (is (re-find #"Feature should be a keyword" (error-message #(rd "#?(clj 1)")))))
  (testing "after the match nothing is checked, as in Clojure"
    (is (= [1] (rd "#?(:clj 1 :else 2)")))
    (is (= [1] (rd "#?(:clj 1 \"x\" 2)")))
    (is (= [1] (rd "#?(:clj 1 :cljs)"))))
  (testing "a matching feature needs a form; one that does not match may be last"
    (is (re-find #"even number of forms" (error-message #(rd "#?(:clj)"))))
    (is (re-find #"even number of forms" (error-message #(rd "[#?(:cljs 1 :default)]"))))
    (is (= [[]] (rd "[#?(:cljs)]"))))
  (testing ":default is a feature like any other, in its place"
    (is (= [1] (rd "#?(:default 1 :clj 2)")))
    (is (= [nil] (rd "#?(:clj nil :default 99)")))))

;; ---------------------------------------------------------------------------
;; H11. Every branch was lowered in full, so a data reader ran in a branch
;; that was then thrown away: `#?(:cljs #inst "bad" :clj 2)` threw. Clojure
;; reads such a branch under `*suppress-read*`: everything is still checked,
;; but a tagged literal is not resolved.
;; ---------------------------------------------------------------------------

(deftest a-branch-not-selected-is-read-with-its-tags-unresolved
  (is (= [2] (rd "#?(:cljs #inst \"bad\" :clj 2)")))
  (is (= [2] (rd "#?(:clj 2 :cljs #inst \"bad\")")))
  (is (= [2] (rd-m1 "#?(:cljs #nosuch.Rec{:a 1} :clj 2)")))
  (testing "the selected branch still resolves its own"
    (is (re-find #"#inst" (error-message #(rd "#?(:clj #inst \"bad\" :cljs 2)")))))
  (testing "and everything else in the other branch is still an error"
    (doseq [src ["#?(:cljs {:a} :clj 1)" "#?(:clj 1 :cljs {:a})" "#?(:cljs #{1 1} :clj 1)"
                 "#?(:cljs #?(:else 1) :clj 1)" "#?(:cljs ^1 x :clj 1)"]]
      (is (some? (error-message #(rd src))) src))))

;; ---------------------------------------------------------------------------
;; G6-6. A conditional was counted as an element before it was selected:
;; `{#?(:cljs 1)}` was an odd map and `#{#?(:cljs 1) #?(:cljs 1)}` a
;; duplicate key, where Clojure reads `{}` and `#{}`.
;; ---------------------------------------------------------------------------

(deftest a-collection-counts-what-its-conditionals-yield
  (is (= [{}] (rd "{#?(:cljs 1)}")))
  (is (= [#{}] (rd "#{#?(:cljs 1) #?(:cljs 1)}")))
  (is (= [{:a 1}] (rd "{:a #?(:clj 1) #?(:cljs 2)}")))
  (is (= [{:a 1}] (rd "{#?@(:clj [:a 1])}")))
  (is (= [{:n/a 1}] (rd "#:n{#?@(:clj [:a 1])}")))
  (is (= ['(1)] (rd "(#?(:cljs f) 1)")))
  (is (re-find #"even number of forms" (error-message #(rd "{:a #?(:cljs 1)}"))))
  (testing "a conditional's own body is such a collection too"
    (is (= [[1]] (rd "[#?(:cljs 1 :clj #?@(:clj [1 2]))]")))
    (is (re-find #"Feature should be a keyword: 2"
                 (error-message #(rd "#?(:cljs #?@(:clj [1 2]) :clj 2)"))))
    (is (re-find #"even number of forms" (error-message #(rd "#?(:clj #?(:cljs 1))")))))
  (testing "the lossless tier builds a map whose parity a platform decides"
    (is (some? (clj-parser/clj->ast "{:a #?(:clj 1) #?(:cljs 2)}")))
    (is (= "{:a #?(:clj 1) #?(:cljs 2)}" (lang/clj->m1clj "{:a #?(:clj 1) #?(:cljs 2)}")))))

;; ---------------------------------------------------------------------------
;; M17b, decision D-3. Clojure's prefix readers fetch "the next form", and a
;; conditional with no branch for the platform is not one: `'#?(:cljs a) b`
;; reads as `(quote b)` on the JVM, `[#_#?(:cljs 1) 2 3]` as `[3]`. The two
;; passes left `(quote)` and `[2 3]`. Structure that depends on the platform
;; is refused, and the message says what Clojure would have done.
;; ---------------------------------------------------------------------------

(deftest a-conditional-that-yields-no-form-cannot-be-a-prefix-operand
  (doseq [src ["'#?(:cljs a) b" "[`#?(:cljs a) b]" "[@#?(:cljs a) b]" "[#'#?(:cljs a) b]"
               "^#?(:cljs String) s t" "[^:k #?(:cljs a) b]" "[#_#?(:cljs 1) 2 3]"
               "[#foo #?(:cljs 1) 2]"]]
    (is (re-find #"no branch for #\{:clj\} where exactly one form is required"
                 (or (error-message #(rd src)) ""))
        src))
  (testing "nor one that yields several"
    (doseq [src ["['#?@(:clj [a b]) c]" "[^:k #?@(:clj [a b]) c]" "[#_#?@(:clj [a b]) c]"]]
      (is (re-find #"needs a collection to splice into" (or (error-message #(rd src)) ""))
          src)))
  (testing "with a branch it is the operand"
    (is (= '[(quote a) b] (rd "'#?(:clj a) b")))
    (is (= '[[2 3]] (rd "[#_#?(:clj 1) 2 3]")))))

;; ---------------------------------------------------------------------------
;; Syntax-quote is expanded as its node is lowered, bottom-up, so the
;; conditional inside it is already selected and the level of every unquote
;; is known where it is written.
;; ---------------------------------------------------------------------------

(deftest a-syntax-quote-expands-over-selected-branches
  (is (= '[(quote a)] (rd "`#?(:clj a :cljs b)")))
  (is (= '[(clojure.core/seq (clojure.core/concat (clojure.core/list (quote a))
                                                  (clojure.core/list (quote b))
                                                  (clojure.core/list (quote c))))]
         (rd "`(a #?@(:clj [b c]))")))
  (is (= '[(clojure.core/apply clojure.core/hash-map
             (clojure.core/seq (clojure.core/concat (clojure.core/list :n/a)
                                                    (clojure.core/list 1))))]
         (rd "`#:n{#?@(:clj [:a 1])}")))
  (testing "no record survives, at any nesting"
    (doseq [src ["`(a ~b ~@c)" "``(a ~~b)" "`(a `(b ~~c ~d))" "#(f `(g % ~%2))"]]
      (is (not-any? record? (tree-seq coll? seq (rd src))) src))))

(deftest an-unquote-needs-a-syntax-quote-level
  (doseq [[src re] [["~x" #"Unquote \(~\) has no matching"]
                    ["[~@x]" #"Unquote-splicing \(~@\) has no matching"]
                    ["`~~x" #"Unquote \(~\) has no matching"]
                    ["`#foo ~x" #"Unquote \(~\) has no matching"]
                    ["^{:k ~x} y" #"Unquote \(~\) has no matching"]]]
    (is (re-find re (or (error-message #(rd src)) "")) src)))

;; ---------------------------------------------------------------------------
;; G6-4. Clojure reads a `%` inside `#()` as the parameter's auto-gensym name,
;; and a syntax-quote written there gensyms it AGAIN: ``#(f `%)`` quotes a
;; symbol bound to nothing. The expansion pass saw a plain `%1` and qualified
;; it to `ns/%1`.
;; ---------------------------------------------------------------------------

(deftest a-syntax-quoted-percent-inside-an-anon-fn-is-a-gensym
  (let [qualify (fn [s] (if (namespace s) s (symbol "user" (name s))))
        [[_ params [_ [_ sym1] in-vector]]] (rd "#(f `% `[%])" {:resolve-symbol qualify})
        sym2 (first (filter #(re-find #"^p1__" (name %))
                            (filter symbol? (tree-seq coll? seq in-vector))))]
    (is (= '[%1] params))
    (is (nil? (namespace sym1)) (pr-str sym1))
    (is (re-find #"^p1__\d+__auto__$" (name sym1)))
    (testing "each syntax-quote gensyms on its own"
      (is (some? sym2))
      (is (not= sym1 sym2)))))

;; ---------------------------------------------------------------------------
;; M22. A tag with no reader lowered to a `TaggedLiteral`, which then reached
;; `eval`: `run-string "#foo 1"` returned the literal where Clojure throws "No
;; reader function for tag foo", and `*default-data-reader-fn*` was never
;; asked. Tooling forms keep the `TaggedLiteral`: a printer has to write the
;; tag back, and there is nothing to evaluate.
;; ---------------------------------------------------------------------------

(deftest an-unknown-tag-is-an-error-when-read-for-evaluation
  (doseq [src ["#foo 1" "#foo/bar 1" "[#foo #bar 1]" "[#_#foo 1 2]"]]
    (is (re-find #"No reader function for tag (foo|bar)" (or (error-message #(rd src)) ""))
        src))
  (testing "tooling forms keep it"
    (is (tagged-literal? (first (clj-parser/clj->forms "#foo 1")))))
  (testing "and so does a branch that is not selected (H11)"
    (is (= [2] (rd "#?(:cljs #foo 1 :clj 2)")))))

#?(:clj
   (deftest the-default-data-reader-fn-is-asked
     (binding [*default-data-reader-fn* (fn [tag value] [:default tag value])]
       (is (= '[[[:default foo 255] [:default a/b {:k 1}]]] (rd "[#foo 0xFF #a/b {:k 1}]")))
       (testing "after *data-readers* and the built-in readers, as in Clojure"
         (binding [*data-readers* {'foo (fn [v] [:mine v])}]
           (is (= [[:mine 1]] (rd "#foo 1"))))
         (is (inst? (first (rd "#inst \"2020-01-01\""))))))
     (testing "a record class that does not exist is an error, not a TaggedLiteral"
       (is (re-find #"nosuch\.Rec" (or (error-message #(rd "#nosuch.Rec{:a 1}")) "")))
       (is (tagged-literal? (first (clj-parser/clj->forms "#nosuch.Rec{:a 1}")))))))

;; ---------------------------------------------------------------------------
;; H3 (the forms half). Evaluated lists carried no position, so the compiler
;; used whatever line it was already on: a `defn` on line 1 of a file gave its
;; var the CALLER's line, and a compile error was reported at `0:0`. Clojure's
;; reader puts `{:line :column}` on every non-empty list it reads, and that is
;; what `Compiler` looks at.
;; ---------------------------------------------------------------------------

(deftest an-evaluated-list-carries-its-line-and-column
  (is (= {:line 3 :column 3} (meta (first (rd "\n\n  (f x)")))))
  (is (= {:line 2 :column 1} (meta (first (rd-m1 "\nf(x)")))) "a call is at its head")
  (let [[[_ inner]] (rd "(f\n  (g))")]
    (is (= {:line 2 :column 3} (meta inner))))
  (testing "beside the metadata the user wrote — at the marker, as in Clojure"
    (is (= {:k true :line 1 :column 1} (meta (first (rd "^:k (f)"))))))
  (testing "the empty list carries none, as in Clojure, and nor does a vector"
    (is (nil? (meta (first (rd "()")))))
    (is (nil? (meta (first (rd "[f]"))))))
  (testing "a syntax-quote does not copy it into the expansion"
    (is (= '[(clojure.core/seq (clojure.core/concat (clojure.core/list (quote f))))]
           (rd "`(f)"))))
  (testing "tooling forms carry none: they are compared, printed and diffed"
    (is (nil? (meta (first (clj-parser/clj->forms "(f x)")))))
    (is (nil? (meta (first (lang/m1clj->forms "f(x)")))))))

;; ---------------------------------------------------------------------------
;; D-4. `step-evaluate-reader-conditionals` is kept, for callers that hold
;; tooling forms and want one platform's reading of them. It had its own
;; selection rule beside the reader's: one `:platform` keyword, so never
;; Babashka's `:bb`; no check that a feature is a keyword or not reserved
;; (M16); and a count that had to be even whichever feature matched. It
;; selects with the reader's rule now — one function, `forms/select-branch`.
;; What it cannot do stays undone and is documented on it: it walks forms, so
;; it does not see metadata (C3).
;; ---------------------------------------------------------------------------

(deftest the-forms-stage-selects-as-the-reader-does
  (let [stage (fn [src opts]
                (:forms (stages/step-evaluate-reader-conditionals
                          {:forms (clj-parser/clj->forms src) :opts opts})))]
    (testing ":features, a set"
      (is (= [1] (stage "#?(:bb 1 :clj 2)" {:features #{:bb :clj}})))
      (is (= [[1 2 3]] (stage "[#?@(:mine [1 2]) 3]" {:features #{:mine}}))))
    (testing ":platform is still read"
      (is (= [2] (stage "#?(:bb 1 :clj 2)" {:platform :clj})))
      (is (= [] (stage "#?(:cljs 1)" {:platform :clj}))))
    (testing "the checks Clojure makes (M16)"
      (is (re-find #"reserved" (or (error-message #(stage "#?(:else 1)" {:platform :clj})) "")))
      (is (re-find #"should be a keyword" (or (error-message #(stage "#?(1 2)" {:platform :clj})) ""))))
    (testing "a feature that does not match needs no form after it, one that does, does"
      (is (= [] (stage "#?(:cljs)" {:platform :clj})))
      (is (re-find #"even number" (or (error-message #(stage "#?(:clj)" {:platform :clj})) ""))))))

;; ---------------------------------------------------------------------------
;; H11, the ClojureScript half. `1N`, `1.5M`, a ratio, hex, octal and radix
;; were refused on ClojureScript when the AST was BUILT, so one of them
;; anywhere in a file made the file unreadable: `#?(:clj 0xFF :cljs 255)`
;; could be neither formatted nor read for `:cljs`. The first fix deferred
;; the refusal to where the value is asked for. D-8 (2026-12-08) removed it:
;; ClojureScript's own reader reads every one of them, and so does this.
;; What the scar still guards is the file — readable, and written back as it
;; was written.
;; ---------------------------------------------------------------------------

#?(:cljs
   (deftest a-clojure-number-notation-does-not-make-a-file-unreadable
     (doseq [[lit value] [["1/2" 0.5] ["1N" 1] ["1.5M" 1.5] ["0xFF" 255] ["017" 15] ["2r101" 5]]
             :let [src (str "[#?(:clj " lit " :cljs 2)]")]]
       (testing lit
         (is (= [[2]] (rd src {:features #{:cljs}})) "in a branch not selected")
         (is (= [value] (rd lit {:features #{:cljs}})) "selected, it is the value ClojureScript reads")
         (is (= src (lang/clj->m1clj src)) "tooling writes it back as it was written")
         (let [[form] (clj-parser/clj->forms lit)]
           (is (forms/raw? form) "and a tooling form keeps the notation beside the value")
           (is (= lit (:raw form)))
           (is (= value (:value form))))))
     (testing "two of them are two keys, and one twice is a duplicate"
       (is (= 2 (count (first (clj-parser/clj->forms "#{1N 2N}")))))
       (is (re-find #"Duplicate key" (or (error-message #(clj-parser/clj->forms "#{1N 1}")) ""))))))

;; An octal escape is arithmetic, not a JVM feature: `cljs.tools.reader` reads
;; `\o101` and `"\101"`, and the toolkit refused both on ClojureScript.
(deftest an-octal-escape-reads-on-every-host
  (is (= [["A" "A\n" (str (char 0))]] (rd "[\"\\101\" \"\\101\\n\" \"\\0\"]")))
  (is (= [(char 65)] (rd "\\o101")))
  (is (re-find #"out of range" (or (error-message #(rd "\"\\400\"")) "")))
  (is (re-find #"Invalid digit" (or (error-message #(rd "\"\\18\"")) "")))
  (is (some? (error-message #(rd "\\o400")))))

;; ===========================================================================
;; Phase 3's adversarial review. Each test below is a defect it reproduced.
;; ===========================================================================

;; R-F1. With `:mode :eval` and no `:resolve-keyword`, `::a` lowered to the
;; CALL `(clojure.core/read-string "::a")` — right only where a keyword is
;; evaluated. `(case :user/a ::a 1 2)` evaluated to 2, `'[::a]` held a list,
;; `#::{:a 1}` lost its namespace, `^::a []` was refused. The runner always
;; passed a resolver, so only a direct caller met it. Eval mode on the JVM and
;; Babashka now resolves against `*ns*` when the caller names no resolver, as
;; Clojure's reader does, and qualifies syntax-quoted symbols the same way.
#?(:clj
   (deftest eval-mode-resolves-against-the-current-namespace-by-default
     (let [rd (fn [src] (binding [*ns* (the-ns 'user)]
                          (clj-parser/clj->forms src {:mode :eval})))]
       (is (= '[(case :user/a :user/a 1 2)] (rd "(case :user/a ::a 1 2)")))
       (is (= '[(quote [:user/a])] (rd "'[::a]")))
       (is (= [{:user/a 1}] (rd "#::{:a 1}")))
       (is (= {:user/a true} (meta (first (rd "^::a []")))))
       (is (= '[(quote user/x)] (rd "`x")) "and a syntax-quoted symbol")
       (is (= '[(quote clojure.core/inc)] (rd "`inc")))
       (testing "an alias the namespace does not have is Clojure's error"
         (is (re-find #"Invalid token: ::nosuch/a"
                      (or (error-message #(rd "::nosuch/a")) ""))))
       (testing "a resolver the caller names is the one used"
         (is (= [:mine/a] (clj-parser/clj->forms "::a" {:mode :eval
                                                        :resolve-keyword (fn [_] :mine/a)})))))
     (testing "tooling forms still defer"
       (is (forms/deferred-auto-keyword? (first (clj-parser/clj->forms "::a")))))))

;; R-F8. `{:mode :evaluate}` silently returned tooling forms, and a `:features`
;; that is not a set selected by index — `[:clj]` took the `:default` branch.
(deftest reader-opts-are-checked-at-the-door
  (is (re-find #":mode" (or (error-message #(clj-parser/clj->forms "1" {:mode :evaluate})) "")))
  (is (re-find #":features" (or (error-message #(rd "#?(:clj 1 :default 2)" {:features [:clj]})) "")))
  (is (= [1] (clj-parser/clj->forms "1" {:mode :tooling})))
  (is (= [1] (rd "#?(:clj 1 :default 2)" {:features #{:clj}}))))

;; R-F5. An unquote spelled as a list consumes a syntax-quote level, in
;; Clojure and in `expand-sq`; lowering counted only `~` nodes. So the `~x` of
;; `` `(clojure.core/unquote ~x) `` was let through as if a backtick remained
;; for it, and `run-string` returned the internal record
;; `#meme.tools.clj.forms.CljUnquote{:form x}` as the program's value.
(deftest a-list-spelled-unquote-consumes-a-level
  (doseq [src ["`(clojure.core/unquote ~x)" "`[(clojure.core/unquote-splicing ~[1 2])]"]]
    (is (re-find #"no matching enclosing syntax-quote" (or (error-message #(rd src)) "")) src))
  (testing "with a second backtick there is a level for it"
    (is (not-any? forms/unquote?
                  (tree-seq coll? seq (rd "``(clojure.core/unquote ~x)")))))
  (testing "outside a syntax-quote it is an ordinary call"
    (is (= '[(clojure.core/unquote x)] (rd "(clojure.core/unquote x)")))))

;; R-F7. Where a list is, to Clojure's reader. `^:m (a)` is at its `^`, the
;; outermost one — that is the `:column` of a var defined `^:private (def …)`
;; and what `(meta &form)` shows a macro — and so are `^:m ()` and `^:m #(…)`,
;; which carry a position only because a marker gave them one. The body of
;; `#(f %)` is at its paren, one column after the `#`.
(deftest positions-follow-clojures-reader
  (is (= {:m true :line 1 :column 3} (meta (first (rd "  ^:m (a)")))))
  (is (= {:a true :b true :line 1 :column 1} (meta (first (rd "^:a   ^:b (x)")))))
  (is (= {:m true :line 1 :column 1} (meta (first (rd "^:m ()")))))
  (is (= {:m true} (meta (first (rd "^:m [a]")))) "a vector has none")
  (is (= {:line 99 :column 7} (meta (first (rd "^{:line 99 :column 7} (a)"))))
      "what the user wrote wins")
  (let [[[_ _ body]] (rd " #(f %)")]
    (is (= {:line 1 :column 3} (meta body))))
  (let [[f] (rd "^:m #(f %)")]
    (is (= {:m true :line 1 :column 1} (meta f)))
    (is (= {:line 1 :column 6} (meta (nth f 2)))))
  (testing "an m1clj body is at its head"
    (let [[[_ _ body]] (rd-m1 "#(inc(%))")]
      (is (= {:line 1 :column 3} (meta body))))))

#?(:cljs
   (deftest review-findings-on-clojurescript
     ;; R-F2, R-F4, R-F6 were about literals ClojureScript had no value for.
     ;; Since D-8 it has one for each; what is left of them is that nothing
     ;; here is refused, and the text survives.
     (testing "an integer a double cannot hold exactly, selected or not"
       (let [src "[#?(:clj 9223372036854775807 :cljs 1)]"]
         (is (= [[1]] (rd src {:features #{:cljs}})))
         (is (= src (lang/clj->m1clj src)))
         (is (= [9223372036854775807] (rd "9223372036854775807" {:features #{:cljs}})))))
     (testing "discarded"
       (is (= [[2]] (rd "[#_1N 2]" {:features #{:cljs}})))
       (is (= [[2]] (rd "[#_(mask 0xFF) 2]" {:features #{:cljs}}))))
     (testing "the token is written back by forms->clj and forms->m1clj"
       (is (= "f(1N 0xFF 1/2 9223372036854775807)"
              (lang/forms->m1clj (lang/m1clj->forms "f(1N 0xFF 1/2 9223372036854775807)")))))
     (testing "the form-level expander gives the values"
       (is (= [[1 255]] (stages/expand-syntax-quotes (clj-parser/clj->forms "[1 0xFF]") {}))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (Phase 4 — G6-1): a `#?@` at the top level.
;;
;; `load` reads a file form by form, and a splice has nothing to splice into
;; there: Clojure refuses it, "Reader conditional splicing not allowed at the
;; top level", when a branch is selected — even an empty one — and reads
;; nothing when none is. The eval reader spliced the branch's elements in as
;; top-level forms, so a guest file ran where its Clojure twin does not
;; load. Decided with Phase 4: evaluation is `load`.
;; ---------------------------------------------------------------------------

(deftest a-top-level-splice-is-refused-as-load-refuses-it
  (testing "a selected branch is an error, located at the conditional"
    (doseq [src ["#?@(:clj [1 2])" "#?@(:clj [])" "1 #?@(:clj [2]) 3" "#?@(:default [1])"]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                            #"Reader conditional splicing not allowed at the top level"
                            (rd src))
          src))
    (is (= {:line 2 :col 1}
           (try (rd "1\n#?@(:clj [2])") (catch #?(:clj Exception :cljs :default) e
                                          (select-keys (ex-data e) [:line :col]))))))
  (testing "no branch for the platform: nothing is read, and nothing is wrong"
    (is (= [] (rd "#?@(:cljs [1 2])")))
    (is (= [1 3] (rd "1 #?@(:cljs [2]) 3"))))
  (testing "inside a collection it splices, as before"
    (is (= [[1 2]] (rd "[#?@(:clj [1 2])]")))
    (is (= '[(do 1 2)] (rd "(do #?@(:clj [1 2]))")))
    (is (= '[(do 1 2)] (rd-m1 "do(#?@(:clj [1 2]))"))))
  (testing "a conditional that is not a splice is a form like any other"
    (is (= [[1 2]] (rd "#?(:clj [1 2])"))))
  (testing "tooling keeps the conditional, top level or not"
    (is (= 1 (count (lang/m1clj->forms "#?@(:clj [1 2])"))))))

;; ---------------------------------------------------------------------------
;; Phase 6 — where the host has the semantic, it is the host's
;; ---------------------------------------------------------------------------

(deftest var-quote-takes-any-form-as-clojures-does
  ;; DIFF-6. `` `#'~v `` is how a macro names the var its argument names:
  ;; (defmacro bump [v] `(alter-var-root #'~v inc)). The reader refused `#'`
  ;; before anything but a symbol, so that macro could not be written.
  (testing "the operand is an unquote: the expansion is Clojure's"
    (is (= '[(clojure.core/seq
              (clojure.core/concat (clojure.core/list (quote var)) (clojure.core/list v)))]
           (rd "`#'~v")
           (rd-m1 "`#'~v"))))
  (testing "inside a call"
    (is (= (rd "`(alter-var-root #'~v inc)") (rd-m1 "`alter-var-root(#'~v inc)"))))
  (testing "any form at all — the compiler judges it, not the reader"
    (is (= '[(var (a b))] (rd "#'(a b)") (rd-m1 "#'a(b)")))
    (is (= '[(var [a])] (rd "#'[a]")))
    (is (= '[[(var x) 2]] (rd "[#_#'(a b) #'x 2]")) "and in a discard")))

;; ---------------------------------------------------------------------------
;; D-10 (decided 2026-12-08). Eval mode is Clojure's reader, and Clojure's
;; reader takes a `#?` only when asked: `(read-string "#?(:clj 1)")` is
;; `Conditional read not allowed`, `(read-string {:read-cond :allow} …)` is 1.
;; Eval mode took every one. It asks for the same option now, under the same
;; name; the tooling reader, which keeps a conditional as a record, does not.
;; ---------------------------------------------------------------------------

(deftest eval-mode-reads-a-conditional-only-when-asked
  (let [ev (fn [src opts] (clj-parser/clj->forms src (merge {:mode :eval :resolve-symbol identity} opts)))]
    (testing "refused, wherever it is written"
      (doseq [src ["#?(:clj 1)" "#?@(:clj [1])" "[1 #?(:clj 2)]" "(f #?@(:clj [1 2]))"
                   "{:a #?(:clj 1 :cljs 2)}" "#{#?(:clj 1)}" "^#?(:clj :k) x" "'#?(:clj x)"
                   "`#?(:clj x)" "#_#?(:clj 1) 2" "[1 #_#?(:clj 1)]" "#?(:nosuch 1)"
                   "#(inc #?(:clj %))" "#:a{:b #?(:clj 1)}" "#?(:clj #?(:clj 1))"]]
        (is (re-find #"^Conditional read not allowed"
                     (or (error-message #(ev src nil)) "read"))
            src)))
    (testing "the error says where, and what to do"
      (let [d (try (ev "[1\n  #?(:clj 2)]" nil) nil
                   (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e (ex-data e)))]
        (is (= {:line 2 :col 3} (select-keys d [:line :col])))
        (is (re-find #"\.cljc" (:hint d)))))
    (testing "read, with Clojure's option"
      (is (= [[1 2]] (ev "[1 #?(:clj 2 :cljs 2 :default 2)]" {:read-cond :allow})))
      (is (= [2] (ev "#_#?(:clj 1 :cljs 1 :default 1) 2" {:read-cond :allow}))))
    (testing "the tooling reader keeps the record, as before, and is not asked"
      (is (forms/clj-reader-conditional? (first (clj-parser/clj->forms "#?(:clj 1)")))))
    (testing "a source with no conditional reads the same either way"
      (is (= (ev "[1 `(a ~b) #_c {:k 2}]" nil)
             (ev "[1 `(a ~b) #_c {:k 2}]" {:read-cond :allow}))))))
