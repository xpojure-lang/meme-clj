(ns meme.structural-differential-test
  "G6 — structural differential (the 2026-09-26 remediation plan, invariant I8).

   One generated table of small sources — fragments in contexts, alone and in
   pairs — read the way the eval path reads them (parse → read → reader
   conditionals → syntax-quote expansion, with the runner's own resolvers)
   and by `clojure.core/read` with `:read-cond :allow`. G3 compares tokens;
   this compares structure: nesting, discards, metadata, `#?`/`#?@`,
   syntax-quote, `#()`.

   Until Phase 1 the eval path had a reader of its own, and the two readers
   disagreeing is how reviews found bugs — a weak check, since agreeing
   readers could both be wrong and a disagreement still needed Clojure to
   settle it. This gate asks Clojure directly.

   Two columns. The clj grammar reads each source as written; the m1clj
   grammar reads the same template with calls written `f(x)`, against
   Clojure reading the clj spelling. The m1clj fragment and context are the
   same text except where a call is spelled differently.

   Agreement is the same value — type, structure and the metadata the user
   wrote — or an error on both sides; messages are not compared. Positions
   are not compared (G4 owns them), nor the spelling of what Clojure writes
   as auto-gensyms: `#()` is `(fn* [p1__N#] …)` in Clojure and
   `(fn [%1] …)` here by design (design-decisions: anon-fn parameters).

   CHARACTERIZATION. Each rule in `known-bad` names a finding and pins how
   many rows it explains. A disagreement no rule explains fails; so does a
   count that moves — down when a fix lands (lower the count, or delete the
   rule), up when a new divergence falls under an old rule. Rules may read
   the row's outcomes: some findings are only visible there. JVM only: the
   host oracle is Clojure's reader."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [m1clj-lang.grammar :as m1-grammar]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.run :as clj-run]))

;; ---------------------------------------------------------------------------
;; The table
;; ---------------------------------------------------------------------------

(def ^:private fragments
  "[clj m1clj]; a string is the same text in both."
  (mapv #(if (string? %) [% %] %)
        ["%" "%1" "%&" "%2" "x" "1" ":a" "::a" "nil" "\"s\"" "\\a" "0xFF" "1/2" "##NaN" "a#"
         "#_" "#_x" "#_#_" "#_%2" "#_#{1 1}" "#_::nosuch/k" "; c\n"
         "^:k" "^{:a 1}" "^String" "'" "`" "~" "~@" "@" "#'"
         "#{}" "{}" "[]" "()" "#{1}" "{:a 1}" "#:a{:b 1}" "#::{:b 1}"
         "#?(:clj 1)" "#?(:cljs 1)" "#?@(:clj [1 2])" "#?@(:clj [:a 1])" "#?@(:cljs [:a 1])"
         "#?(:clj #_x)" "#:a{#?@(:clj [:b 1])}" "{#?@(:clj [:a 1])}"
         "#inst \"2020-01-01\"" ["#(g %)" "#(g(%))"]]))

(def ^:private contexts
  "[clj m1clj] `format` templates."
  [["%s" "%s"] ["%s z" "%s z"] ["[%s]" "[%s]"] ["[%s c d]" "[%s c d]"] ["{%s}" "{%s}"]
   ["{:k %s}" "{:k %s}"] ["#{%s}" "#{%s}"] ["(f %s)" "f(%s)"] ["#(f %s)" "#(f(%s))"]
   ["#(%s f %%1)" "#(%s f(%%1))"] ["`(f %s)" "`f(%s)"] ["`[%s]" "`[%s]"] ["'(f %s)" "'f(%s)"]
   ["^%s x" "^%s x"] ["#?(:clj [%s])" "#?(:clj [%s])"] ["#:n{%s}" "#:n{%s}"]])

(defn- whole-trivia?
  "A discard with its operand, or a comment. A bare `#_` or `#_#_` takes the
   form after it — in m1clj the whole call `f(%1)`, in clj only `f` — so
   only whole trivia goes before the head in `#(%s f(%1))`."
  [[a]]
  (or (and (str/starts-with? a "#_") (not (#{"#_" "#_#_"} a)))
      (str/starts-with? a ";")))

(defn- fits? [[c] frags]
  (or (not= c "#(%s f %%1)") (every? whole-trivia? frags)))

(def ^:private written
  "Rows the generator cannot reach: stacked discards over several forms, and
   discards next to the delimiters and trivia they meet (Phase 2)."
  [["[#_#_ a #_b c d]" "[#_#_ a #_b c d]"] ["[#_ #_ a b c]" "[#_ #_ a b c]"]
   ["[#_#_ ; c\n a b c]" "[#_#_ ; c\n a b c]"] ["[#_ ; c\n x y]" "[#_ ; c\n x y]"]
   ["[#_ #_ a]" "[#_ #_ a]"] ["[a #_b]" "[a #_b]"] ["[#_]" "[#_]"] ["#_" "#_"]
   ["{:a 1 #_#_ :b 2}" "{:a 1 #_#_ :b 2}"] ["{#_#_ :k v :a 1}" "{#_#_ :k v :a 1}"]
   ["(f #_x)" "f(#_x)"] ["(f #_#_ x y z)" "f(#_#_ x y z)"]
   ["'#_ ::nosuch/k z" "'#_ ::nosuch/k z"] ["@#_ #{1 1} z" "@#_ #{1 1} z"]
   ["#(#_#_ a b f %1)" "#(#_#_ a b f(%1))"] ["#(f #_#_ %2 %3 %1)" "#(f(#_#_ %2 %3 %1))"]])

(def ^:private rows
  (vec (distinct
         (concat
           (for [[c m :as ctx] contexts [a am :as fa] fragments :when (fits? ctx [fa])]
             [(format c a) (format m am)])
           (for [[c m :as ctx] contexts [a am :as fa] fragments [b bm :as fb] fragments
                 :when (fits? ctx [fa fb])]
             [(format c (str a " " b)) (format m (str am " " bm))])
           written))))

;; ---------------------------------------------------------------------------
;; Readers
;; ---------------------------------------------------------------------------

(def ^:private reading-ns
  (binding [*ns* (create-ns 'meme.structural-differential-test.reading)]
    (refer-clojure)
    *ns*))

(def ^:private position-keys #{:line :col :column :file ::forms/position})

(defn- symbol-desc [s]
  (if (#{'fn* 'clojure.core/fn} s)
    ;; `#()`: Clojure's fn*, the toolkit's fn, and fn as a syntax-quote
    ;; qualifies it — one design choice, three spellings.
    [:symbol nil "fn"]
    [:symbol (namespace s)
     (-> (name s)
         (str/replace #"(__(G__)?\d+)+__auto__$" "__auto__")
         (str/replace #"^p(\d+)__\d+#$" "%$1")
         (str/replace #"^rest__\d+#$" "%&"))]))

(defn- describe
  "A value with its type and the metadata the user wrote, recursively."
  [v]
  (let [m (when (instance? clojure.lang.IMeta v)
            (not-empty (apply dissoc (meta v) position-keys)))
        d (cond
            (instance? java.util.regex.Pattern v) [:regex (str v)]
            (and (number? v) (Double/isNaN (double v))) [:NaN]
            (symbol? v) (symbol-desc v)
            (seq? v) [:seq (mapv describe v)]
            (vector? v) [:vector (mapv describe v)]
            (map? v) [(if (record? v) (type v) :map)
                      (into {} (map (fn [[k x]] [(describe k) (describe x)])) v)]
            (set? v) [:set (into #{} (map describe) v)]
            :else [(type v) v])]
    (if m [d :meta (describe m)] d)))

(defn- outcome [read-all]
  (try [:ok (describe (read-all))]
       (catch Throwable e [:error (str (ex-message e) " " (some-> e ex-cause ex-message))])))

(defn- host [s]
  (outcome #(binding [*read-eval* false *ns* reading-ns]
              (let [r (java.io.PushbackReader. (java.io.StringReader. s))]
                (loop [acc []]
                  (let [f (read {:read-cond :allow :eof ::eof} r)]
                    (if (= ::eof f) acc (recur (conj acc f)))))))))

(defn- toolkit [grammar s]
  (outcome #(binding [*ns* reading-ns]
              (-> {:source s :opts {:grammar grammar
                                    :resolve-symbol clj-run/default-resolve-symbol
                                    :resolve-keyword clj-run/default-resolve-keyword}}
                  stages/step-parse
                  stages/step-read
                  stages/step-evaluate-reader-conditionals
                  stages/step-expand-syntax-quotes
                  :forms forms/unwrap-raw vec))))

(defn- agree? [h t]
  (if (= :error (first h)) (= :error (first t)) (= h t)))

;; ---------------------------------------------------------------------------
;; Known-bad
;; ---------------------------------------------------------------------------

(defn- has [re s] (boolean (and s (re-find re s))))
(defn- host-error [r] (when (= :error (first (:host r))) (second (:host r))))
(defn- toolkit-error [r] (when (= :error (first (:toolkit r))) (second (:toolkit r))))

(def ^:private known-bad
  "finding → [rows phase claims?]. First match wins, in this order."
  [[:unquote-outside-syntax-quote
    ;; By design, not a finding: a `~` no backtick consumes is refused when
    ;; read. Clojure reads it as a call to the unbound `clojure.core/unquote`
    ;; and fails at eval.
    [1592 :by-design #(has #"no matching enclosing syntax-quote" (toolkit-error %))]]
   [:M17  ; a conditional as the operand of a prefix, or as metadata
    [888 3 #(or (has #"(['`~@]|#'|#_) ?#\?(@|\(:cljs)" (:src %))
                (has #"\^(\{[^}]*\} |[^\s{]+ )?#\?(@|\(:cljs)" (:src %))
                (has #"Metadata (cannot be applied to|must be .* got) #\?" (toolkit-error %)))]]
   [:DIFF-6  ; #' on a non-symbol is a read error; Clojure reads (var x)
    [550 6 #(has #"var-quote\) requires a symbol" (toolkit-error %))]]
   [:G6-1  ; a top-level #?@ splices; Clojure refuses it
    [584 4 #(has #"splicing not allowed at the top level" (host-error %))]]
   [:G6-8  ; a syntax-quote leaves a tagged value unquoted; Clojure quotes it
    [312 3 #(has #"\[:symbol nil \"quote\"\] \[java.util.Date" (pr-str (:host %)))]]
   [:G6-2  ; a syntax-quote or unquote as metadata is taken for a map
    [174 3 #(has #"\^[`~]" (:src %))]]
   [:M1  ; a discard stepped over by a prefix is never read for its errors
    [190 2 #(and (host-error %) (= :ok (first (:toolkit %)))
                 (has #"#_ ?(#\{1 1\}|::nosuch/k)" (:src %)))]]
   [:AST-12  ; #?@ inside metadata is refused until Phase 3 lowers metadata
    [148 3 #(has #"splicing is not supported inside metadata" (toolkit-error %))]]
   [:G6-6  ; a conditional is counted as a collection element before selection
    [144 3 #(and (has #"#\?@?\(:cljs" (:src %))
                 (has #"even number of forms|Duplicate key: #\?" (toolkit-error %)))]]
   [:G6-3  ; metadata on a number written in a notation (0xFF) is accepted
    [100 3 #(and (has #"can only be applied to IMetas" (host-error %)) (= :ok (first (:toolkit %))))]]
   [:G6-4  ; a syntax-quoted % inside #() is qualified: `ns/%1`
    [8 3 #(has #"\[:symbol \"meme.structural-differential-test.reading\" \"%[0-9&]*\"\]"
                (pr-str (:toolkit %)))]]
   [:M16  ; a conditional's odd form list is not an error when read
    [30 3 #(has #"read-cond requires an even number of forms" (host-error %))]]
   [:G6-5  ; metadata on () inside a syntax-quote is dropped
    [12 3 #(let [p #"with-meta\"\] \[:seq \[\[:symbol \"clojure.core\" \"list\"\]\]\]"]
             (and (has p (pr-str (:host %))) (not (has p (pr-str (:toolkit %))))))]]
   [:SQ-7  ; a gensym from an inner syntax-quote is not qualified by the outer
    [8 6 #(has #"\[:symbol \"meme.structural-differential-test.reading\" \"[^\"]*__auto__\"\]"
               (pr-str (:host %)))]]
   [:H5  ; a #_ among a stacked discard's operands leaves a form alive
    [2 2 #(has #"#_#_ \S+ #_" (:src %))]]
   [:D4  ; m1clj: a discard before the #() body's call is dropped unread
    [6 2 #(and (= :m1clj (:guest %)) (has #"^#\((; c\n )?#_" (:src %)))]]
   [:G6-7  ; two identical #() are one key: `(fn [%1] …)` has no gensym
    [2 3 #(and (has #"Duplicate key: \(fn \[" (toolkit-error %)) (not (host-error %)))]]])

(defn- claim [row]
  (some (fn [[id [_ _ claims?]]] (when (claims? row) id)) known-bad))

;; ---------------------------------------------------------------------------
;; The gate
;; ---------------------------------------------------------------------------

(deftest the-eval-path-reads-structure-as-clojure-does
  (let [disagreements
        (vec (for [[c m] rows
                   :let [h (host c)]
                   [guest src grammar] [[:clj c clj-grammar/grammar] [:m1clj m m1-grammar/grammar]]
                   :let [t (toolkit grammar src)]
                   :when (not (agree? h t))]
               {:guest guest :src src :clj c :host h :toolkit t}))
        by-rule (group-by claim disagreements)]
    (testing "the table is not empty (G5: no vacuous pass)"
      (is (< 30000 (count rows))))
    (testing "every disagreement is explained by a known-bad rule"
      (doseq [{:keys [guest src host toolkit]} (take 20 (get by-rule nil))]
        (is false (str guest " " (pr-str src) "\n  host    " (pr-str host)
                       "\n  toolkit " (pr-str toolkit)))))
    (testing "each rule explains the rows it pins — a fix lowers the count"
      (doseq [[id [n]] known-bad]
        (is (= n (count (get by-rule id)))
            (str id " explains " (count (get by-rule id)) " rows, pinned at " n))))))
