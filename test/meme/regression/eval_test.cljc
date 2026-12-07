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
  (:forms (-> {:source src
               :opts (merge {:grammar grammar :mode :eval :features #{:clj}} opts)}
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
  (testing "beside the metadata the user wrote"
    (is (= {:k true :line 1 :column 5} (meta (first (rd "^:k (f)"))))))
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
;; H11, the ClojureScript half. A literal ClojureScript has no value for —
;; `1N`, `1.5M`, a ratio, and (until D-8 is decided) hex, octal and radix —
;; was refused when the AST was BUILT, so one of them anywhere in a file made
;; the file unreadable: `#?(:clj 0xFF :cljs 255)` could be neither formatted
;; nor read for `:cljs`, the branch that never asks for it. medley's and
;; malli's `.cljc` tests are such files. The refusal belongs where a value is
;; asked for: reading the literal for evaluation, in a branch that is selected.
;; ---------------------------------------------------------------------------

#?(:cljs
   (deftest a-literal-this-host-cannot-hold-is-refused-only-where-it-is-read
     (doseq [lit ["1/2" "1N" "1.5M" "0xFF" "017" "2r101"]
             :let [src (str "[#?(:clj " lit " :cljs 2)]")]]
       (testing lit
         (is (= [[2]] (rd src {:features #{:cljs}})) "in a branch not selected it is not read")
         (is (re-find #"not supported in ClojureScript"
                      (or (error-message #(rd lit {:features #{:cljs}})) ""))
             "selected, it is refused by name")
         (is (= src (lang/clj->m1clj src)) "tooling writes it back as it was written")
         (let [[form] (clj-parser/clj->forms lit)]
           (is (forms/raw? form) "and a tooling form keeps the notation, with no value")
           (is (= lit (:raw form))))))
     (testing "two of them are two keys"
       (is (= 2 (count (first (clj-parser/clj->forms "#{1N 2N}"))))))))

;; An octal escape is arithmetic, not a JVM feature: `cljs.tools.reader` reads
;; `\o101` and `"\101"`, and the toolkit refused both on ClojureScript.
(deftest an-octal-escape-reads-on-every-host
  (is (= [["A" "A\n" (str (char 0))]] (rd "[\"\\101\" \"\\101\\n\" \"\\0\"]")))
  (is (= [(char 65)] (rd "\\o101")))
  (is (re-find #"out of range" (or (error-message #(rd "\"\\400\"")) "")))
  (is (re-find #"Invalid digit" (or (error-message #(rd "\"\\18\"")) "")))
  (is (some? (error-message #(rd "\\o400")))))
