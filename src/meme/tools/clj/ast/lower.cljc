(ns meme.tools.clj.ast.lower
  "Lower an AST to plain Clojure forms. With `ast.build`, this is the reader:
   every path from source to forms — `m1clj->forms`, `clj->forms`,
   `stages/step-read`, and so the runner, the REPL and the loader — goes
   source → CST → AST → here.

   Produces eval-ready forms — no notation metadata. Sugar, comments,
   set source order, and namespaced-map prefixes live only in the AST
   tier; tooling that needs them should consume the AST directly via
   `m1clj-lang.api/m1clj->ast`. The form path is intentionally lossy.

   Two modes, `:mode` in opts. They differ where Clojure's reader takes an
   option, and nowhere else:

   |                 | `:tooling` (the default)          | `:eval`                              |
   |-----------------|-----------------------------------|--------------------------------------|
   | `#?` / `#?@`    | a reader-conditional record       | the branch for `:features`, selected |
   |                 |                                   | here; `#?@` splices into its parent  |
   | syntax-quote    | a `CljSyntaxQuote` record         | expanded here, bottom-up             |
   | numbers, chars  | `CljRaw` where notation is kept   | plain host values                    |

   Evaluation is a mode of this one recursion, not a pass over its output,
   because of what a pass cannot see. Metadata is a child node here and a
   side channel on a form, so a pass that walked forms left a reader
   conditional, a `CljRaw` or a syntax-quote written in metadata for `eval`
   to find (C3). And a branch that is not selected is lowered here knowing
   so, which is where Clojure's `*suppress-read*` applies (H11).

   Resolved here, not in build:
   - `::keyword` resolution via `:resolve-keyword` opt
   - tagged literal resolution via host data-readers
   - anon-fn percent-param normalization
   - namespaced-map key qualification
   - duplicate-key / odd-count map validation"
  (:require [clojure.string :as str]
            [meme.tools.clj.ast.nodes :as nodes
             #?@(:cljs [:refer [CljSymbol CljAnonFn CljReaderCond]])]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.expander :as expander]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.resolve :as resolve])
  #?(:clj (:import [meme.tools.clj.ast.nodes
                    CljSymbol CljAnonFn CljReaderCond])))

(defprotocol Lowerable
  (-lower [node opts] "Lower this AST node to a Clojure form."))

(declare ast->form lower-seq)

;; ---------------------------------------------------------------------------
;; Modes
;; ---------------------------------------------------------------------------

(defn- eval-mode? [opts] (= :eval (:mode opts)))

(defn- prepare
  "Check the reader's opts once, at the door, and give `:mode :eval` its
   defaults. A mode that is not a mode, or features that are not a set, are
   refused: `{:mode :evaluate}` read as tooling and `{:features [:clj]}`
   selected by index, both silently.

   In eval mode on the JVM and Babashka, a `::kw` and a syntax-quoted symbol
   resolve against `*ns*` when the caller names no resolver, as Clojure's
   reader resolves them. Deferring `::a` to a `(read-string \"::a\")` call
   is right only where a keyword is evaluated: quoted, in a `case`, as a map
   namespace or as metadata it is a different program."
  [opts]
  (if (::prepared opts)
    opts
    (let [{:keys [mode features]} opts]
      (when-not (contains? #{nil :tooling :eval} mode)
        (errors/meme-error (str "Unknown reader :mode " (pr-str mode)
                                " — it is :tooling (the default) or :eval")
                           {}))
      (when-not (or (nil? features) (set? features))
        (errors/meme-error (str "Reader :features must be a set of keywords — got "
                                (pr-str features))
                           {}))
      (cond-> (assoc opts ::prepared true)
        #?@(:clj [(and (= :eval mode) (not (:resolve-keyword opts)))
                  (assoc :resolve-keyword resolve/host-resolve-keyword)
                  (and (= :eval mode) (not (:resolve-symbol opts)))
                  (assoc :resolve-symbol resolve/host-resolve-symbol)])))))

(defn- selecting?
  "Does lowering `node` select a branch — that is, may it yield no form, or
   several?"
  [node opts]
  (and (eval-mode? opts) (instance? CljReaderCond node)))

(defn- lower-discards!
  "Lower the discards riding in `trivia` for their ERRORS, then drop them.

   Clojure's reader reads the form behind `#_` with the full reader and only
   then throws it away, so `#_{:a 1 :a 2}` is a duplicate-key error wherever
   it is written — between a prefix and its operand, before a closing
   delimiter, at the end of the file — and `#_do(` is incomplete to the
   REPL. A discard is trivia, so every node lowers the ones it carries."
  [trivia opts]
  ;; A tag is resolved here too: Clojure reads `[#_#foo 1 2]` as an error.
  (run! #(ast->form % opts) (nodes/discards trivia)))

(defn- one-form
  "The one form a reader conditional yields where exactly one is required:
   as the operand of a prefix (`'`, `` ` ``, `~`, `@`, `#'`, `^`, `#_`, a
   tag), or as a whole `#()` body.

   Clojure does not require it. Its prefix readers fetch 'the next form', a
   conditional with no branch for the platform is not one, and so
   `'#?(:cljs a) b` reads as `(quote b)` on the JVM and `[#_#?(:cljs a) b c]`
   as `[c]`; a `#?@` there hands its first form to the prefix and the rest to
   whatever encloses it. Emulating that makes structure depend on the
   platform, so it is an error here, and says so (M17, decision D-3)."
  [node fs opts]
  (cond
    (:splicing? node)
    (errors/meme-error
      (str "A splicing reader conditional (#?@) needs a collection to splice into. "
           "Here exactly one form is required: the operand of a prefix or tag, "
           "or a whole #() body")
      (:pos node))

    (not= 1 (count fs))
    (errors/meme-error
      (str "Reader conditional has no branch for " (pr-str (forms/features-for opts))
           " where exactly one form is required: the operand of a prefix or tag, "
           "or a whole #() body. Clojure would take the next form in its place; "
           "add a :default branch")
      (:pos node))

    :else (first fs)))

(defn ast->form
  "Lower a single AST node to a Clojure form.

   In `:eval` mode a reader conditional lowers to its selected branch. It
   must yield exactly one form here; where it may yield none or several — an
   element of a collection, a top-level form — the collection lowers its
   children with `lower-seq`."
  ([node] (ast->form node nil))
  ([node opts]
   (let [opts (prepare opts)]
     (if (selecting? node opts)
       (one-form node (lower-seq node opts) opts)
       (do (lower-discards! (:trivia node) opts)
           (lower-discards! (:close-trivia node) opts)
           (-lower node opts))))))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- metadatable? [v]
  #?(:clj (instance? clojure.lang.IObj v)
     :cljs (satisfies? IWithMeta v)))

(defn- read-literals
  "`k` as Clojure's reader reads it into a map or a set: a syntax-quote of a
   keyword, number, character or string is that value — `SyntaxQuoteReader`
   returns it as it is — at any depth, and through any number of
   syntax-quotes. Tooling forms keep the record, which expanding turns into
   the value afterwards; a key is decided before that, so `{`:a 1 :a 2}` is
   a duplicate `:a` there too (W69)."
  [k]
  (cond
    (forms/syntax-quote? k) (or (forms/syntax-quoted-literal k) k)
    (record? k) k
    (seq? k) (forms/rebuild-seq k (map read-literals k))
    (vector? k) (mapv read-literals k)
    (map? k) (into {} (map (fn [[a b]] [(read-literals a) (read-literals b)])) k)
    (set? k) (into #{} (map read-literals) k)
    :else k))

(defn canonical-key
  "The value a key stands for: every CljRaw in it (hex numbers,
   unicode-escaped chars, etc.) unwrapped to its :value, so duplicate-key
   detection compares resolved Clojure values, not notation. Plain values
   pass through unchanged. Public so duplicate-key error messages (here and
   in the reader-conditional stage) show the resolved value rather than the
   CljRaw wrapper record.

   At every depth, not only when the key itself is a wrapper: `[\\A]` and
   `[\\u0041]` are one key in Clojure, and compared by their wrappers they
   were two — `{[\\A] 1 [\\u0041] 2}` read as a two-entry map whose first
   value every later stage then dropped, silently."
  [k]
  (forms/unwrap-raw (read-literals k)))

(defn find-duplicate
  "Return `[element]` for the first element of coll whose canonical-key form
   appears more than once, or nil when there is none. That is the key
   Clojure's reader names for a map literal of up to 8 entries, which
   `PersistentArrayMap.createWithCheck` builds: `{:a 1 :b 2 :b 3 :a 4}` is a
   duplicate `:a`. A bigger map and a set name another (`refuse-duplicate!`).

   The vector wrapper is the whole point: presence must not be read off the
   duplicate's own truthiness. A bare return made `(when-let [dup ...])` treat
   a duplicate `nil` or `false` as absence, so `{nil 1 nil 2}` and
   `#{false false}` were silently accepted where Clojure rejects them.
   Call sites destructure — `(when-let [[dup] (find-duplicate ks)] ...)`.

   Keys compare as in a hash set, which is how Clojure's reader compares them:
   identity first, then equality. NaN is not equal to itself, so counting keys
   and looking each count up again missed it — `(> nil 1)` threw for a single
   `##NaN` (M5) — and an array map's lookup never tests identity at all. Two
   `##NaN` are one key on the JVM because the resolver reads every `##NaN` as
   one box, as Clojure's reader does; on ClojureScript they are two.

   Preserves the original element (with notation) for error reporting."
  [coll]
  (let [[_ dup-ks] (reduce (fn [[seen dups] k]
                             (if (contains? seen k) [seen (conj dups k)] [(conj seen k) dups]))
                           [#{} #{}] (map canonical-key coll))]
    (when (seq dup-ks)
      (some #(when (contains? dup-ks (canonical-key %)) [%]) coll))))

(defn refuse-duplicate!
  "Throw \"Duplicate key: k\" when two of `ks`, a map's keys or a set's
   elements, are one key, shown resolved (cross-notation duplicates, 0xFF
   and 255, included), at `loc`. The reader passes where the collection
   closes, where Clojure's reader reports it, having built the collection.
   The one duplicate check: the reader's maps, sets and namespaced maps
   call it, and so does the reader-conditional stage for those it
   materializes (W53), at the collection's start: forms keep no closing
   position.

   `kind`, `:map` or `:set`, is how Clojure builds the collection, which
   decides the key it names. A map goes through `RT.map`: up to 8 entries
   `PersistentArrayMap.createWithCheck` names the first key written again
   later (`find-duplicate`); past 8, `PersistentHashMap.createWithCheck`
   names the first key that repeats one before it, as
   `PersistentHashSet.createWithCheck` does for every set.
   `{:b 1 :a 2 … :i 9 :a 10 :b 11}` is a duplicate `:a`, `#{2 1 1 2}` a
   duplicate `1`."
  [ks loc kind]
  (let [ks (vec ks)
        cks (mapv canonical-key ks)
        again (if (and (= :map kind) (<= (count ks) 8))
                (when-let [[dup] (find-duplicate ks)]
                  (let [k #{(canonical-key dup)}]
                    (second (filter #(contains? k (nth cks %)) (range (count ks))))))
                (loop [i 0 seen #{}]
                  (when (< i (count cks))
                    (if (contains? seen (nth cks i)) i (recur (inc i) (conj seen (nth cks i)))))))]
    (when again
      (errors/meme-error (str "Duplicate key: " (pr-str (nth cks again))) loc))))

(defn- conditional-read!
  "Refuse the reader conditional `n` unless the caller asked for conditional
   reading, as Clojure's reader does (D-10). `read` takes a `#?` only under
   `:read-cond :allow`, and `load` passes that only for a source whose name
   ends in `.cljc` — in a `.clj`, in `load-string`, in a plain `read-string`
   it is `Conditional read not allowed`, inside a discard and under a quote
   as anywhere else. Eval mode is that reader. It took every `#?`, so a
   `.m1clj` ran that its `.clj` twin could not load."
  [n opts]
  (when-not (= :allow (:read-cond opts))
    (errors/meme-error
      "Conditional read not allowed"
      (assoc (:pos n)
             :hint (str "Clojure reads #? and #?@ only in a .cljc source and at the "
                        "REPL. Name the file for a .cljc host (.m1cljc, .m2cljc, .cljc), "
                        "or read with {:mode :eval :read-cond :allow}.")))))

(defn- select-branch
  "The forms an eval-mode reader conditional yields: none when no feature
   matches, the branch's form, or for `#?@` the branch's elements.

   Its body is a sequence of forms like any collection's, each child lowered
   with `lower-seq`, so a conditional nested in it that yields no form or
   several shifts the pairing as it does in Clojure. A form whose value is
   thrown away is lowered all the same, for its errors, with `::suppress`
   set: Clojure reads it under `*suppress-read*`, where everything is still
   checked but a tagged literal is not resolved (H11).

   At the top level a `#?@` that selects a branch — even an empty one — is
   refused, as `load` refuses it: a file is read form by form, and there is
   nothing there to splice into (G6-1). `top-level?` says so, for this node
   alone: an argument, not an opt, so nothing lowered below it or beside it
   can take it for its own. As an opt it reached the discards written in
   front of the node, and `#_[#?@(:clj [1])] #?@(:cljs [2])` was refused
   for the `#?@` inside the vector.

   That is Clojure's rule, and it is the rule on every host. Babashka reads
   a top-level `#?@` as `#?`, and for a while a source run by Babashka was
   read that way too (P4-R4); it is not, by decision (D-11): a guest file
   is read by Clojure's rules wherever it runs."
  [n opts top-level?]
  (conditional-read! n opts)
  (let [pending (volatile! [])
        remaining (volatile! (seq (nodes/children n)))
        ;; Each form with the position of the node it came from, where an
        ;; error about it is placed (W27).
        next-form (fn [suppress?]
                    (loop []
                      (if-let [fs (seq @pending)]
                        (do (vreset! pending (vec (rest fs)))
                            (first fs))
                        (when-let [nodes @remaining]
                          (vreset! remaining (next nodes))
                          (vreset! pending
                                   (mapv #(vector % (:pos (first nodes)))
                                         (lower-seq (first nodes)
                                                    (cond-> opts suppress? (assoc ::suppress true)))))
                          (recur)))))
        hit (forms/select-branch next-form (forms/features-for opts) (:pos n))
        v (first hit)]
    (cond
      (nil? hit) []
      (not (:splicing? n)) [v]
      top-level? (errors/meme-error
                   "Reader conditional splicing not allowed at the top level."
                   (:pos n))
      (sequential? v) (vec v)
      :else (errors/meme-error
              "Splicing reader conditional (#?@) matched a non-sequential value"
              (:pos n)))))

(defn- lower-seq
  "Lower `node` to the vector of forms it stands for: one, except for an
   eval-mode reader conditional, which yields its selected branch — no form,
   one, or for `#?@` any number. `top-level?`: the node is a form of the
   file, not inside one."
  ([node opts] (lower-seq node opts false))
  ([node opts top-level?]
   (if (selecting? node opts)
     (do (lower-discards! (:trivia node) opts)
         (lower-discards! (:close-trivia node) opts)
         (select-branch node opts top-level?))
     [(ast->form node opts)])))

(defn- lower-children
  "Lower a vec of AST children to forms. A discard is never a child. In eval
   mode a reader conditional among them contributes its selected forms."
  [children opts]
  (into [] (mapcat #(lower-seq % opts)) children))

;; ---------------------------------------------------------------------------
;; Per-record lowering bodies — kept as plain defns so the dispatch stays
;; small. extend-protocol below wires them in.
;; ---------------------------------------------------------------------------

(defn- lower-symbol [n]
  (if (:ns n) (symbol (:ns n) (:name n)) (symbol (:name n))))

(defn- lower-keyword [n opts]
  (let [{:keys [name ns auto-resolve?]} n]
    (if auto-resolve?
      (let [raw (str "::" (when ns (str ns "/")) name)
            k (resolve/resolve-auto-keyword raw (:pos n) (:resolve-keyword opts))]
        ;; Eval mode with no `:resolve-keyword`: the keyword resolves when the
        ;; form is evaluated. Inside a syntax-quote the record is kept, for
        ;; `expand-sq` to write the same call unquoted.
        (if (and (eval-mode? opts) (forms/deferred-auto-keyword? k)
                 (not (pos? (::sq-depth opts 0))))
          (forms/deferred-auto-keyword->form k)
          k))
      (if ns (keyword ns name) (keyword name)))))

(defn- with-notation
  "A literal node's value as a form. In a tooling form, written in a
   notation the value does not show (`0xFF`, `1e3`, `\\u0041`, and on
   ClojureScript `1N`, `1/2`…), the `CljRaw` carrying that spelling,
   which reads it again — but only while it still reads to the node's
   `:value` (W26). A node built by hand has no `:raw`; one whose `:value`
   was edited has a `:raw` that names another value, or none at all:
   either lowers to its `:value`, in both modes."
  [n resolve-fn opts]
  (let [value (:value n)
        raw (:raw n)]
    (if (or (eval-mode? opts) (nil? raw))
      value
      (let [v (try (resolve-fn raw (:pos n))
                   (catch #?(:clj Exception :cljs :default) _ nil))]
        (if (and (forms/raw? v) (= (:value v) value)) v value)))))

(defn- lower-number
  "Only the notation reads the spelling again, so only tooling lowering
   needs the reader that built the node: the guest's `:resolve-number`, if
   it has one. Eval forms take the value."
  [n opts]
  (with-notation n (or (:resolve-number opts) resolve/resolve-number) opts))

(defn- lower-string [n opts]
  (with-notation n resolve/resolve-string opts))

(defn- lower-char [n opts]
  (with-notation n resolve/resolve-char opts))

(defn- lower-regex [n]
  (let [raw (str "#\"" (:pattern n) "\"")]
    (resolve/resolve-regex raw (:pos n))))

(defn- lower-nil [_] nil)

(defn- lower-bool [n] (:value n))

(defn- position
  "A line or a column as the host's reader writes it into a form's
   metadata. `ListReader` and `MetaReader` write an `int`, so on the JVM
   and on Babashka a position is an `Integer`, and a macro reading
   `(meta &form)` can see the class."
  [n]
  #?(:cljs n :default (int n)))

(defn- lower-list
  "In eval mode a non-empty list carries `{:line :column}`, as a list
   Clojure's reader reads does: it is where `Compiler` takes a `def`'s `:line`
   and a compile error's location from (H3). A call written `f(x)` is at its
   head. Tooling forms carry no position: they are compared and printed."
  [n opts]
  (let [children (:children n)
        ;; Inside a syntax-quote, an unquote spelled as a list —
        ;; `(clojure.core/unquote x)` — is an unquote to Clojure's
        ;; `SyntaxQuoteReader` and to `expand-sq`, and consumes a level like
        ;; one. Counting only `~` nodes let the `~x` of
        ;; `` `(clojure.core/unquote ~x) `` through with no backtick left for
        ;; it, and the program's value was the `CljUnquote` record.
        ;;
        ;; Decided as they decide it: on the list's first form, read, by the
        ;; expander's own predicates. `isUnquote` compares symbols, so a head
        ;; written `^:m clojure.core/unquote`, or selected by a `#?`, is one
        ;; too. So the children are lowered until the first form appears, and
        ;; the rest with the level that form says.
        [lead lead-node more] (loop [lead [] node nil nodes (seq children)]
                                (if (or (seq lead) (empty? nodes))
                                  [lead node nodes]
                                  (recur (into lead (lower-seq (first nodes) opts))
                                         (first nodes) (next nodes))))
        spelled-unquote? (and (eval-mode? opts)
                              (pos? (::sq-depth opts 0))
                              (or (forms/sq-unquote? (seq lead))
                                  (forms/sq-unquote-splicing? (seq lead))))
        rest-opts (cond-> opts spelled-unquote? (update ::sq-depth dec))
        ;; A `#?@` that gave the head gave the forms after it too, at the
        ;; level outside the unquote: `` `(#?@(:clj [clojure.core/unquote ~x])) ``
        ;; let its `~x` take the backtick's level, and the record through.
        ;; They are lowered again, with the level the unquote leaves.
        lead (if (and spelled-unquote? (next lead))
               (into [(first lead)] (rest (lower-seq lead-node rest-opts)))
               lead)
        items (into lead (lower-children more rest-opts))
        ;; Where the list's text starts: its `(` when written `(f x)`, its
        ;; head when written `f(x)` (the AST places a call there).
        {:keys [line col]} (:pos n)]
    (cond
      (empty? items) (list)
      (and line (eval-mode? opts)) (with-meta (apply list items)
                                     {:line (position line) :column (position col)})
      :else (apply list items))))

(defn- lower-vector [n opts]
  (vec (lower-children (:children n) opts)))

(defn- closed-at
  "Where `n`, a map, set or namespaced map, closes: where Clojure's reader
   reports a duplicate key in it."
  [n]
  (or (:close-pos n) (:pos n)))

(defn- lower-map [n opts]
  (let [items (lower-children (apply concat (:pairs n)) opts)]
    (if (some forms/splice? items)
      (forms/deferred-map items nil (:pos n))
      (do
        (when (odd? (count items))
          (errors/meme-error "Map must contain an even number of forms" (:pos n)))
        (refuse-duplicate! (take-nth 2 items) (closed-at n) :map)
        (forms/literal-map items)))))

(defn- lower-set [n opts]
  (let [items (lower-children (:children n) opts)]
    (refuse-duplicate! items (closed-at n) :set)
    (set items)))

(defn- lower-quote [n opts]
  (forms/reader-list 'quote (ast->form (:form n) opts)))

(defn- lower-deref [n opts]
  (forms/reader-list 'clojure.core/deref (ast->form (:form n) opts)))

(defn- lower-var
  "`#'x` is `(var x)` whatever `x` is, as in `LispReader`'s `VarReader`. That
   a `var` wants a symbol is the compiler's rule, and it is the compiler that
   says so. Checked here, it also refused `` `#'~v `` — the operand is an
   unquote until the syntax-quote around it is expanded (DIFF-6)."
  [n opts]
  (forms/reader-list 'var (ast->form (:form n) opts)))

(defn- lower-syntax-quote [n opts]
  (if (eval-mode? opts)
    ;; Expanded here, bottom-up: the interior is lowered first, so a
    ;; syntax-quote nested in it is already its expansion and the unquotes at
    ;; this level are records for `expand-sq` to consume.
    (expander/expand-syntax-quote
      (ast->form (:form n) (update opts ::sq-depth (fnil inc 0)))
      opts (:pos n) (::anon-params opts))
    ;; Carries its position, like the two unquote lowerings below, so the
    ;; expander has a fallback `loc` for anything inside the syntax-quote that
    ;; has no position of its own.
    (with-meta (forms/->CljSyntaxQuote (ast->form (:form n) opts))
      (or (:pos n) {}))))

(defn- unquote-operand
  "Lower the operand of a `~` or `~@`. In eval mode each backtick opens a
   level and each unquote consumes one: an unquote with no level left — `~x`
   at top level, the inner `~` of `` `~~x `` — is refused here. Clojure
   reads it as a call to the unbound `clojure.core/unquote` and fails when
   it is evaluated."
  [n opts what]
  (if (eval-mode? opts)
    (do (when-not (pos? (::sq-depth opts 0))
          (errors/meme-error (str what " has no matching enclosing syntax-quote")
                             (:pos n)))
        (ast->form (:form n) (update opts ::sq-depth dec)))
    (ast->form (:form n) opts)))

(defn- lower-unquote [n opts]
  (with-meta (forms/->CljUnquote (unquote-operand n opts "Unquote (~)"))
    (or (:pos n) {})))

(defn- lower-unquote-splicing [n opts]
  (with-meta (forms/->CljUnquoteSplicing
               (unquote-operand n opts "Unquote-splicing (~@)"))
    (or (:pos n) {})))

(defn- ast-symbol-type
  "If `node` is a CljSymbol naming a `%` placeholder, return its type
   (:bare, :rest, or the integer N). Otherwise nil."
  [node]
  (when (instance? CljSymbol node)
    (forms/percent-param-type
      (if (:ns node)
        (symbol (:ns node) (:name node))
        (symbol (:name node))))))

(defn- ast-invalid-percent
  "If `node` is a CljSymbol written with a leading `%` that is no parameter
   (`%-1`, `%foo`, `%1a`, `%a/b`, …), return the node. Otherwise nil."
  [node]
  (when (instance? CljSymbol node)
    (let [s (if (:ns node)
              (symbol (:ns node) (:name node))
              (symbol (:name node)))]
      (when (forms/invalid-percent-symbol? s) node))))

(defn- walk-anon-fn-body-ast
  "Recurse through the AST under an `#()` body, calling `visit` on every
   non-collection node. Stops at nested `CljAnonFn` boundaries — those
   percent params and bare `%`s belong to the inner `#()`, not us.

   `visit` is called for its side effects only; this helper does not
   rebuild the tree. Use the AST tier when scoping matters: the form
   tier (`walk-anon-fn-body`) uses `(fn …)` as a boundary, which can't
   distinguish a user-written `(fn …)` from a nested `#()` lowering."
  [visit body]
  ((fn walk [node]
     (cond
       (instance? CljAnonFn node) nil
       (satisfies? nodes/AstNode node)
       (do (visit node)
           (run! walk (nodes/children node))
           ;; Clojure reads a discarded form in full, so a `%` in it is an
           ;; argument: `#(f #_%2 %1)` takes two.
           (run! walk (nodes/discards (:trivia node)))
           (run! walk (nodes/discards (:close-trivia node))))
       :else (visit node)))
   body))

(defn- collect-ast-percent-params
  "Collect `%` types from an AST body — see `walk-anon-fn-body-ast` for
   scoping. Real-world repro of why the AST tier is needed:
   `#(reduce (fn [_ p] (parser %)) … xs)` (malli core.cljc) — the inner
   user-written `(fn …)`'s body's `%` belongs to the OUTER `#()`."
  [body]
  (let [result (volatile! #{})]
    (walk-anon-fn-body-ast
      (fn [node]
        (when-let [p (ast-symbol-type node)] (vswap! result conj p)))
      body)
    @result))

(defn- find-invalid-ast-percent
  "First invalid `%`-shaped symbol encountered in `body` (within the
   outer `#()`'s scope). Returns its node or nil."
  [body]
  (let [result (volatile! nil)]
    (walk-anon-fn-body-ast
      (fn [node]
        (when (and (nil? @result) (ast-invalid-percent node))
          (vreset! result (ast-invalid-percent node))))
      body)
    @result))

(defn- normalize-bare-percent-ast
  "Rewrite the AST so every CljSymbol named `%` (in this `#()`'s scope)
   becomes `%1`. Returns a new AST with the same shape. Stops at nested
   `CljAnonFn` boundaries."
  [body]
  ((fn walk [node]
     (cond
       (instance? CljAnonFn node) node

       (and (instance? CljSymbol node)
            (= "%" (:name node))
            (nil? (:ns node)))
       (assoc node :name "%1")

       (satisfies? nodes/AstNode node)
       (let [cs (nodes/children node)]
         (if (seq cs)
           (nodes/rebuild node (mapv walk cs))
           node))

       :else node))
   body))

(defn anon-fn-signature
  "{:params [...] :body <AST>} of a `CljAnonFn`: the parameter vector, and the
   body with a bare `%` renamed `%1`. The `#()`'s scope is its body and the
   discards written before its `)`; Clojure reads a discarded form in full,
   so a `%` in one is a parameter. Public so a printer that writes a `#()` as
   `(fn* …)` builds the same function the reader does."
  [n]
  (let [close-discards (nodes/discards (:close-trivia n))
        ;; At the token, as `ArgReader` refuses it when it reads it (W32).
        _ (when-let [bad (some find-invalid-ast-percent (cons (:body n) close-discards))]
            (let [sym (if (:ns bad) (symbol (:ns bad) (:name bad)) (symbol (:name bad)))]
              (errors/meme-error (str "Invalid % parameter: " sym " — "
                                      (forms/percent-problem sym))
                                 (or (:pos bad) (:pos n)))))
        normalized-body (normalize-bare-percent-ast (:body n))
        params (reduce into (collect-ast-percent-params normalized-body)
                       (map collect-ast-percent-params close-discards))]
    {:params (forms/build-anon-fn-params params) :body normalized-body}))

(defn- lower-anon-fn
  "`fn*`, the special form Clojure's own reader emits — not `fn`. `fn` is a
   macro and resolves like any symbol, so a namespace that excludes it and
   defines its own, or a local named `fn`, captured every `#()` written under
   it. The parameters are plain symbols, so nothing `fn` adds is used."
  [n opts]
  (let [{:keys [params body]} (anon-fn-signature n)
        ;; `::anon-params` reaches a syntax-quote written in the body (G6-4).
        form (ast->form body (assoc opts ::anon-params params))
        {:keys [line col]} (:pos n)
        ;; The body of `#(f %)` shares the `#()`'s own parens, which open
        ;; one column after the `#`: that is where Clojure's reader puts it.
        form (if (and (seq? form) (= {:line line :column col} (meta form)))
               (vary-meta form update :column (comp position inc))
               form)]
    (forms/reader-list 'fn* params form)))

(defn- lower-tagged [n opts]
  (let [tag (let [[tag-ns tag-name] (resolve/symbol-token (:tag n) (:pos n))]
              (symbol tag-ns tag-name))
        ;; Neither Clojure's syntax-quote nor this one looks inside a tagged
        ;; literal, so an unquote written in one is consumed by nothing. A
        ;; record literal is the exception this expander has always made: it
        ;; expands the fields and keeps the type (see `expander/expand-sq`).
        ;; A RECORD — not every dotted tag. Since Phase 6 such a tag builds
        ;; any class, and the expander cannot walk a deftype or an
        ;; `ArrayList`: an unquote inside one stayed there as a `CljUnquote`,
        ;; the reader's own record in the user's data (P6-R4).
        form (ast->form (:form n) (cond-> opts
                                    (and (eval-mode? opts)
                                         (not #?(:clj (resolve/record-class? tag)
                                                 :cljs (resolve/record-tag? tag))))
                                    (assoc ::sq-depth 0)))]
    (if (::suppress opts)
      ;; In a branch that is not selected: `*suppress-read*` (H11).
      (tagged-literal tag form)
      (resolve/resolve-tagged-literal tag form (:pos n) {:strict? (eval-mode? opts)}))))

(defn- lower-reader-cond
  "A reader conditional kept whole, as `:read-cond :preserve` keeps it. That
   reader reads every branch with no tag reader run: inside a conditional a
   tag, a record's included, is a tagged literal (`#?(:cljs #inst \"x\")`
   is not a date that failed), and outside one tags are read as ever."
  [n opts]
  (when (eval-mode? opts) (conditional-read! n opts))
  (let [opts (cond-> opts (not (eval-mode? opts)) (assoc ::suppress true))
        items (vec (mapcat (fn [pair] (lower-children pair opts)) (:pairs n)))]
    (forms/make-reader-conditional (apply list items) (:splicing? n))))

(defn- meta-entry
  "The metadata map one `^` marker's lowered value `m` contributes."
  [m pos]
  ;; CljRaw only preserves source notation for the printer; in metadata
  ;; position what matters is the value it wraps, so `^"A" x` is the
  ;; ^tag "A" and `^0xFF x` is still rejected.
  (let [m (if (forms/raw? m) (:value m) m)]
    (cond
      (keyword? m) {m true}
      (symbol? m) {:tag m}
      (string? m) {:tag m}
      ;; Clojure 1.12: `^[long] f` is {:param-tags [long]}. Relaxes a
      ;; validation to match the reader; Clojure checks neither the target's
      ;; type nor the vector's contents.
      (vector? m) {:param-tags m}
      ;; Record sentinels satisfy map?, so every sentinel clause MUST sit
      ;; above the (map? m) clause — otherwise the record's own fields are
      ;; merged in as metadata. A deferred auto-keyword is still a keyword, so
      ;; it takes the keyword shorthand and stays a sentinel for the printer
      ;; and the expander.
      (forms/deferred-auto-keyword? m) {m true}
      ;; In tooling forms a syntax-quote, an unquote and (on ClojureScript) a
      ;; reader conditional are records too. Clojure reads a list there, or
      ;; under `:preserve` a ReaderConditional, and refuses each (G6-2).
      (or (forms/syntax-quote? m) (forms/unquote? m) (forms/unquote-splicing? m)
          (forms/clj-reader-conditional? m))
      (errors/meme-error
        (str "Metadata must be a keyword, symbol, string, or map — got "
             (cond (forms/syntax-quote? m) "a syntax-quote"
                   (forms/clj-reader-conditional? m) (pr-str m)
                   :else "an unquote"))
        pos)
      ;; A `#?@` inside a metadata map cannot be spliced: the stage that
      ;; splices does not walk metadata (C3). Refused rather than merged as
      ;; the record's own fields (AST-12).
      (forms/deferred-map? m)
      (errors/meme-error "#?@ splicing is not supported inside metadata" pos)
      (map? m)    m
      :else
      (errors/meme-error
        (str "Metadata must be a keyword, symbol, string, or map — got " (pr-str m))
        pos))))

(defn- syntax-quoted-value
  "What a syntax-quote in tooling forms expands to, for the metadata check:
   eval forms expand it before they meet the metadata, tooling forms keep
   the record, which takes any. A `::kw` read with no resolver is still
   the keyword it stands for."
  [sq opts]
  (if (forms/deferred-auto-keyword? (:form sq))
    (:form sq)
    (expander/expand-syntax-quotes sq opts)))

(defn- lower-meta [n opts]
  ;; Clojure's reader reads each marker's metadata and checks it before it
  ;; reads what follows, outermost marker first, and reads the target last
  ;; (AST-10): `^{:a 1 :a 2} {:b 1 :b 2}` is a duplicate `:a`. `:chain` is
  ;; in that order, the source's. The entries merge innermost first: on a
  ;; conflict the outer marker wins, as in Clojure.
  ;; An error about a marker is at the marker (W27).
  (let [entries (mapv #(meta-entry (ast->form % opts) (or (:pos %) (:pos n))) (:chain n))
        target (ast->form (:target n) opts)
        ;; A syntax-quote of a keyword, number, character or string expands
        ;; to it, as Clojure's does, and that takes no metadata either:
        ;; `^:k `1` is refused when read, in tooling forms too.
        shown (if (and (forms/syntax-quote? target) (not (eval-mode? opts)))
                (syntax-quoted-value target opts)
                target)]
    ;; A number or a character written in a notation is a `CljRaw` in tooling
    ;; forms, and a `::kw` read without a resolver a `CljAutoKeyword`: records,
    ;; so they would take metadata that the value they stand for cannot
    ;; (G6-3). `^:k 255` and `^:k 0xFF` are refused alike.
    (when (or (forms/raw? shown) (forms/deferred-auto-keyword? shown)
              (not (metadatable? shown)))
      (errors/meme-error
        (str "Metadata cannot be applied to "
             (cond (forms/raw? shown) (:raw shown)
                   (forms/deferred-auto-keyword? shown) (forms/deferred-auto-keyword-raw shown)
                   :else (pr-str shown)))
        (:pos n)))
    ;; Clojure's `MetaReader` gives a seq it annotates the position of the
    ;; marker — the outermost one — in place of the seq's own: `^:m (a)` is
    ;; at its `^`, and so are `^:m ()` and `^:m #(…)`, which have a position
    ;; only because a marker gave them one. What the user wrote wins.
    ;;
    ;; Built as `MetaReader` builds it, innermost marker first: each map,
    ;; with the position added where it names none, is assoc'd entry by entry
    ;; into the metadata the form already has. The keys come out in its
    ;; order, which a syntax-quote's expansion shows: `^:k ()` is
    ;; `{:k true :line … :column …}`, `^:k (a)` `{:line … :column … :k true}`.
    (let [{:keys [line col]} (:pos n)
          positioned (fn [m]
                       (if (and line (eval-mode? opts) (seq? target))
                         (assoc m :line (get m :line (position line))
                                  :column (get m :column (position col)))
                         m))]
      ;; A syntax-quote or unquote record in tooling forms carries its own
      ;; position under `:line` and `:col`, which a user may write too: which
      ;; of those keys the user wrote is kept, so the expander tells the two
      ;; apart.
      (with-meta target
        (cond-> (reduce (fn [acc m] (reduce-kv assoc acc (positioned m)))
                        (or (meta target) {})
                        (rseq entries))
          (and (not (eval-mode? opts))
               (or (forms/syntax-quote? target) (forms/unquote? target)
                   (forms/unquote-splicing? target)))
          (forms/mark-written (mapcat keys entries)))))))

(defn- lower-qualified-map
  "`items` of a `#:ns{…}` with no `#?@` among them, as a map whose bare keys
   carry `qual-ns`."
  [items qual-ns pos close]
  (let [_ (when (odd? (count items))
            (errors/meme-error "Namespaced map must contain even number of forms" pos))
        pairs (partition 2 items)
        qualified-ks (mapv #(forms/qualify-map-key qual-ns (first %)) pairs)
        _ (refuse-duplicate! qualified-ks close :map)]
    (forms/literal-map (mapcat (fn [k [_ v]] [k v]) qualified-ks pairs))))

(defn- lower-namespaced-map [n opts]
  (let [{:keys [ns auto-resolve? inner]} n
        ;; #::alias resolves the alias to its target namespace; bare #::{}
        ;; resolves to the current ns — both only when a live :resolve-keyword
        ;; is present. #:ns uses the literal namespace. Without a resolver the
        ;; prefix stays unqualified.
        qual-ns (cond
                  (and auto-resolve? (not (str/blank? ns)))
                  (resolve/resolve-namespaced-map-alias ns (:resolve-keyword opts) (:pos n))
                  (and auto-resolve? (:resolve-keyword opts))
                  (resolve/resolve-namespaced-map-alias ns (:resolve-keyword opts) (:pos n))
                  :else ns)
        items (lower-children (apply concat (:pairs inner)) opts)]
    (if (some forms/splice? items)
      (forms/deferred-map items qual-ns (:pos n))
      (lower-qualified-map items qual-ns (:pos n) (closed-at n)))))

;; ---------------------------------------------------------------------------
;; Protocol wiring — single extend-protocol form using reader-conditional
;; class refs (FQN on JVM, ns-aliased on CLJS).
;; ---------------------------------------------------------------------------

(extend-protocol Lowerable
  #?(:clj meme.tools.clj.ast.nodes.CljSymbol :cljs nodes/CljSymbol)
  (-lower [n _] (lower-symbol n))

  #?(:clj meme.tools.clj.ast.nodes.CljKeyword :cljs nodes/CljKeyword)
  (-lower [n opts] (lower-keyword n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljNumber :cljs nodes/CljNumber)
  (-lower [n opts] (lower-number n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljString :cljs nodes/CljString)
  (-lower [n opts] (lower-string n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljChar :cljs nodes/CljChar)
  (-lower [n opts] (lower-char n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljRegex :cljs nodes/CljRegex)
  (-lower [n _] (lower-regex n))

  #?(:clj meme.tools.clj.ast.nodes.CljNil :cljs nodes/CljNil)
  (-lower [n _] (lower-nil n))

  #?(:clj meme.tools.clj.ast.nodes.CljBool :cljs nodes/CljBool)
  (-lower [n _] (lower-bool n))

  #?(:clj meme.tools.clj.ast.nodes.CljList :cljs nodes/CljList)
  (-lower [n opts] (lower-list n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljVector :cljs nodes/CljVector)
  (-lower [n opts] (lower-vector n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljMap :cljs nodes/CljMap)
  (-lower [n opts] (lower-map n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljSet :cljs nodes/CljSet)
  (-lower [n opts] (lower-set n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljQuote :cljs nodes/CljQuote)
  (-lower [n opts] (lower-quote n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljDeref :cljs nodes/CljDeref)
  (-lower [n opts] (lower-deref n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljVar :cljs nodes/CljVar)
  (-lower [n opts] (lower-var n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljSyntaxQuote :cljs nodes/CljSyntaxQuote)
  (-lower [n opts] (lower-syntax-quote n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljUnquote :cljs nodes/CljUnquote)
  (-lower [n opts] (lower-unquote n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljUnquoteSplicing :cljs nodes/CljUnquoteSplicing)
  (-lower [n opts] (lower-unquote-splicing n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljAnonFn :cljs nodes/CljAnonFn)
  (-lower [n opts] (lower-anon-fn n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljDiscard :cljs nodes/CljDiscard)
  ;; Reached from `lower-discards!`: the form is lowered for its errors.
  (-lower [n opts] (ast->form (:form n) opts) nil)

  #?(:clj meme.tools.clj.ast.nodes.CljTagged :cljs nodes/CljTagged)
  (-lower [n opts] (lower-tagged n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljReaderCond :cljs nodes/CljReaderCond)
  (-lower [n opts] (lower-reader-cond n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljMeta :cljs nodes/CljMeta)
  (-lower [n opts] (lower-meta n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljNamespacedMap :cljs nodes/CljNamespacedMap)
  (-lower [n opts] (lower-namespaced-map n opts))

  ;; CljRoot is a multi-form container, not a form. ast->form on a root
  ;; is a category error; the caller wanted ast->forms.
  #?(:clj meme.tools.clj.ast.nodes.CljRoot :cljs nodes/CljRoot)
  (-lower [_ _]
    (throw (ex-info "ast->form on CljRoot — use ast->forms for the multi-form container"
                    {:type ::root-lowered-as-form}))))

;; ---------------------------------------------------------------------------
;; Top-level
;; ---------------------------------------------------------------------------

(defn ast->forms
  "Lower a CljRoot to a vector of Clojure forms.

  The discards after the last form are lowered for their errors and then
  dropped, and :trailing-ws metadata is attached when the root carries
  trailing trivia.

  Tooling forms keep a number's notation, read again from its spelling: an
  AST read with a guest's `:resolve-number` (the Jolt guest's digit
  separators) lowers to them only with the same in `opts`. Eval forms take
  the value."
  ([root] (ast->forms root nil))
  ([root opts]
   (let [opts (prepare opts)
         children (:children root)
         forms (into [] (mapcat #(lower-seq % opts true)) children)]
     (lower-discards! (:trailing-trivia root) opts)
     (if-let [trailing (seq (remove #(= :discard (:type %)) (:trailing-trivia root)))]
       (let [ws (apply str (map :raw trailing))]
         (with-meta forms {:trailing-ws ws}))
       forms))))
