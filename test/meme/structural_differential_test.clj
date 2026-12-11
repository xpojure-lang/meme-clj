(ns meme.structural-differential-test
  "G6 — structural differential (the 2026-09-26 remediation plan, invariant I8).

   One generated table of small sources — fragments in contexts, alone and in
   pairs — read the way the eval path reads them (parse, then the reader in
   `:eval` mode, with the runner's own resolvers) and by `clojure.core/read`
   with `:read-cond :allow`. G3 compares tokens;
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

   Agreement is the same value — type, structure, metadata, and where the
   reader placed each list — or an error on both sides; messages are not
   compared. A collection's type is its class: `list?` tells a
   `PersistentList` from the `Cons` `'x` reads to, and past 8 entries a map
   is a hash map. Clojure reads through a `LineNumberingPushbackReader`, as
   `load` does, so its lists carry `:line`/`:column`. Not compared: the
   spelling of what Clojure writes as auto-gensyms: `#()` is
   `(fn* [p1__N#] …)` in Clojure and `(fn* [%1] …)` here by design
   (design-decisions: anon-fn parameters). The head is compared: both sides
   write `fn*`.

   The m1clj spelling of a call, `f( x)`, takes the columns of `(f x)`, so
   positions are compared there too, with two exceptions. A row holding
   `#(` compares none: the body of `#(f(x))` is one explicit call, which
   starts at `f` where Clojure's starts at the `(`. A chained call,
   `f(x)(y)`, compares lines: its two lists start at one `f`.

   CHARACTERIZATION. Each rule in `known-bad` names a finding and pins how
   many rows it explains. A disagreement no rule explains fails; so does a
   count that moves — down when a fix lands (lower the count, or delete the
   rule), up when a new divergence falls under an old rule. Rules may read
   the row's outcomes: some findings are only visible there. JVM only: the
   host oracle is Clojure's reader."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [m1clj-lang.grammar :as m1-grammar]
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
  "[clj m1clj] `format` templates. A call is spelled `f( x)`, in the columns
   of `(f x)`."
  [["%s" "%s"] ["%s z" "%s z"] ["[%s]" "[%s]"] ["[%s c d]" "[%s c d]"] ["{%s}" "{%s}"]
   ["{:k %s}" "{:k %s}"] ["#{%s}" "#{%s}"] ["(f %s)" "f( %s)"] ["#(f %s)" "#(f(%s))"]
   ["#(%s f %%1)" "#(%s f(%%1))"] ["`(f %s)" "`f( %s)"] ["`[%s]" "`[%s]"] ["'(f %s)" "'f( %s)"]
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
   discards next to the delimiters and trivia they meet (Phase 2); chained
   calls; a map past 8 entries; syntax-quoted metadata naming positions. A
   third element says what the m1clj column compares of positions."
  [["[#_#_ a #_b c d]" "[#_#_ a #_b c d]"] ["[#_ #_ a b c]" "[#_ #_ a b c]"]
   ["[#_#_ ; c\n a b c]" "[#_#_ ; c\n a b c]"] ["[#_ ; c\n x y]" "[#_ ; c\n x y]"]
   ["[#_ #_ a]" "[#_ #_ a]"] ["[a #_b]" "[a #_b]"] ["[#_]" "[#_]"] ["#_" "#_"]
   ["{:a 1 #_#_ :b 2}" "{:a 1 #_#_ :b 2}"] ["{#_#_ :k v :a 1}" "{#_#_ :k v :a 1}"]
   ["(f #_x)" "f( #_x)"] ["(f #_#_ x y z)" "f( #_#_ x y z)"]
   ["'#_ ::nosuch/k z" "'#_ ::nosuch/k z"] ["@#_ #{1 1} z" "@#_ #{1 1} z"]
   ["#(#_#_ a b f %1)" "#(#_#_ a b f(%1))"] ["#(f #_#_ %2 %3 %1)" "#(f(#_#_ %2 %3 %1))"]
   ["((f x) y)" "f(x)(y)" :lines] ["((f\n x) y)" "f(\n x)(y)" :lines]
   ["(((f\n) y) z)" "f(\n)(y)(z)" :lines]
   ["{:a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9}" "{:a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9}"]
   ["`^{:file \"gen.clj\" :line 10} (inc 1)" "`^{:file \"gen.clj\" :line 10} inc( 1)"]
   ["`^{:col 3} [a]" "`^{:col 3} [a]"]])

(def ^:private rows
  (vec (distinct
         (concat
           (for [[c m :as ctx] contexts [a am :as fa] fragments :when (fits? ctx [fa])]
             [(format c a) (format m am)])
           (for [[c m :as ctx] contexts [a am :as fa] fragments [b bm :as fb] fragments
                 :when (fits? ctx [fa fb])]
             [(format c (str a " " b)) (format m (str am " " bm))])
           written))))

(defn- m1clj-positions
  "What the m1clj column compares of a row's positions: `:all`, `:lines`
   or `:none`."
  [[_ m mode]]
  (or mode (if (str/includes? m "#(") :none :all)))

;; ---------------------------------------------------------------------------
;; Readers
;; ---------------------------------------------------------------------------

(def ^:private reading-ns
  (binding [*ns* (create-ns 'meme.structural-differential-test.reading)]
    (refer-clojure)
    *ns*))

(defn- symbol-desc [s]
  [:symbol (namespace s)
   (-> (name s)
       (str/replace #"(__(G__)?\d+)+__auto__$" "__auto__")
       (str/replace #"^p(\d+)__\d+#$" "%$1")
       (str/replace #"^rest__\d+#$" "%&"))])

(defn- class-name [v] (.getSimpleName (class v)))

(defn- describe
  "A value with its class and metadata, recursively. `positions` says which
   of `:line` and `:column` the metadata keeps: `:all`, `:lines` or
   `:none`."
  [positions v]
  (let [d (partial describe positions)
        m (when (instance? clojure.lang.IMeta v)
            (not-empty (case positions
                         :all (meta v)
                         :lines (dissoc (meta v) :column)
                         :none (dissoc (meta v) :line :column))))
        x (cond
            (instance? java.util.regex.Pattern v) [:regex (str v)]
            (and (number? v) (Double/isNaN (double v))) [:NaN]
            (symbol? v) (symbol-desc v)
            (seq? v) [(class-name v) (mapv d v)]
            (vector? v) [(class-name v) (mapv d v)]
            (map? v) [(if (record? v) (type v) (class-name v))
                      (into {} (map (fn [[k x]] [(d k) (d x)])) v)]
            (set? v) [(class-name v) (into #{} (map d) v)]
            :else [(type v) v])]
    (if m [x :meta (d m)] x)))

(defn- outcome [positions read-all]
  (try [:ok (describe positions (read-all))]
       (catch Throwable e [:error (str (ex-message e) " " (some-> e ex-cause ex-message))])))

(defn- host [positions s]
  (outcome positions
           #(binding [*read-eval* false *ns* reading-ns]
              (let [r (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. s))]
                (loop [acc []]
                  (let [f (read {:read-cond :allow :eof ::eof} r)]
                    (if (= ::eof f) acc (recur (conj acc f)))))))))

(defn- toolkit [positions grammar s]
  (outcome positions
           #(binding [*ns* reading-ns]
              (-> {:source s :opts {:grammar grammar
                                    :resolve-symbol clj-run/default-resolve-symbol
                                    :resolve-keyword clj-run/default-resolve-keyword}}
                  ;; The oracle reads with `:read-cond :allow`; so does this.
                  (update :opts assoc :mode :eval :read-cond :allow)
                  stages/step-parse
                  stages/step-read
                  :forms vec))))

(defn- agree? [h t]
  (if (= :error (first h)) (= :error (first t)) (= h t)))

;; ---------------------------------------------------------------------------
;; Known-bad
;; ---------------------------------------------------------------------------

(defn- has [re s] (boolean (and s (re-find re s))))
(defn- host-error [r] (when (= :error (first (:host r))) (second (:host r))))
(defn- toolkit-error [r] (when (= :error (first (:toolkit r))) (second (:toolkit r))))

;; A finding that shows in a value, not an error, is erased from both
;; descriptions by a function of its own. Each rule erases its finding and
;; those above it, so a row is claimed by the first finding whose erasure
;; makes it agree; when a finding is fixed, its rows go to the next one
;; they hold, or agree.

(defn- erasing [& fs]
  (let [f (apply comp (reverse fs))]
    #(agree? (f (:host %)) (f (:toolkit %)))))

(defn- positions-as-longs
  "W74: Clojure boxes a list's `:line` and `:column` as `Integer`."
  [d]
  (walk/postwalk #(if (= Integer %) Long %) d))

(defn- without-quoted-positions
  "W10: a syntax-quoted form's metadata less the keys the expander takes for
   its own (`:line`, `:col`, `:column`, `:file`); a `with-meta` left with
   nothing to add is unwrapped. Clojure quotes the whole map."
  [d]
  (let [core #(vector :symbol "clojure.core" %)
        position? #{[clojure.lang.Keyword :line] [clojure.lang.Keyword :col]
                    [clojure.lang.Keyword :column] [clojure.lang.Keyword :file]}
        listed (fn [a] (let [items (second a)]
                         (when (and (vector? items) (= (core "list") (first items)))
                           (second items))))
        strip (fn [args] (loop [out [] [a :as as] args]
                           (cond (empty? as) out
                                 (position? (listed a)) (recur out (drop 2 as))
                                 :else (recur (conj out a) (rest as)))))]
    (walk/postwalk
      (fn [x]
        (if (and (vector? x) (string? (first x)) (vector? (second x))
                 (= (core "with-meta") (first (second x))))
          (let [[c1 [wm form [c2 [ap hm [c3 [sq [c4 [cc & args]]]]]]]] x
                kept (strip args)]
            (if (empty? kept)
              form
              [c1 [wm form [c2 [ap hm [c3 [sq [c4 (into [cc] kept)]]]]]]]))
          x))
      d)))

(defn- hash-maps-as-array-maps
  "W11: past 8 entries Clojure's map is a hash map."
  [d]
  (walk/postwalk #(if (= "PersistentHashMap" %) "PersistentArrayMap" %) d))

(defn- conses-as-lists
  "W28: Clojure's reader macros build their forms with `RT.list`, a
   `Cons`."
  [d]
  (walk/postwalk #(if (= "Cons" %) "PersistentList" %) d))

(def ^:private known-bad
  "finding → [rows phase claims?]. First match wins, in this order."
  [[:unquote-outside-syntax-quote
    ;; By design, not a finding: a `~` no backtick consumes is refused when
    ;; read. Clojure reads it as a call to the unbound `clojure.core/unquote`
    ;; and fails at eval.
    [1708 :by-design #(has #"no matching enclosing syntax-quote" (toolkit-error %))]]
   [:M17
    ;; By design (decision D-3). A conditional that yields no form for the
    ;; platform, or a `#?@`, as the operand of a prefix: Clojure's prefix
    ;; readers take the next form in its place, so the structure depends on
    ;; the platform. Refused when read, with a message that says so.
    ;; A stacked `#_#_` or a prefix inside a map meets the same refusal
    ;; earlier, as a missing operand or an odd map.
    [536 :by-design #(and (toolkit-error %)
                        (or (has #"where exactly one form is required|needs a collection to splice into"
                                 (toolkit-error %))
                            (has #"(['`~@]|#'|#_) ?#\?(@|\(:cljs)" (:src %))
                            (has #"\^(\{[^}]*\} |[^\s{]+ )?#\?(@|\(:cljs)" (:src %))))]]



   [:G6-7
    ;; By design (design-decisions: anon-fn parameters). `#()` lowers to
    ;; `(fn* [%1] …)` with plain parameters, where Clojure gensyms them, so
    ;; two `#()` with the same text are one set element or map key and are
    ;; refused as a duplicate. Clojure reads two distinct functions.
    [2 :by-design #(and (has #"Duplicate key: \(fn\* \[" (toolkit-error %)) (not (host-error %)))]]
   [:W23
    ;; A chained call `f(x)(y)(z)` is placed where its head's last paren
    ;; group opens, not at `f`.
    [1 :E #(and (= :m1clj (:guest %)) (has #"\)\(" (:src %))
                (not ((erasing positions-as-longs conses-as-lists) %)))]]
   [:W28 [10251 :E (erasing conses-as-lists)]]
   [:W74 [7907 :E (erasing conses-as-lists positions-as-longs)]]
   [:W11 [2 :E (erasing conses-as-lists positions-as-longs hash-maps-as-array-maps)]]
   [:W10 [28 :E (erasing conses-as-lists positions-as-longs hash-maps-as-array-maps
                        without-quoted-positions)]]])

(defn- claim [row]
  (some (fn [[id [_ _ claims?]]] (when (claims? row) id)) known-bad))

;; ---------------------------------------------------------------------------
;; The gate
;; ---------------------------------------------------------------------------

(deftest the-eval-path-reads-structure-as-clojure-does
  (let [disagreements
        (vec (for [[c m :as row] rows
                   [guest src grammar positions]
                   [[:clj c clj-grammar/grammar :all]
                    [:m1clj m m1-grammar/grammar (m1clj-positions row)]]
                   :let [h (host positions c)
                         t (toolkit positions grammar src)]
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
