(ns meme.tools.clj.expander
  "Syntax-quote expansion: CljSyntaxQuote AST nodes → plain Clojure forms.
   Called by runtime paths (run, repl) before eval. Not needed for tooling
   (tooling works with AST nodes directly)."
  (:require [clojure.string :as str]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.forms :as forms]))

(declare ^:private expand)

;; ---------------------------------------------------------------------------
;; Symbol resolution for syntax-quote
;; ---------------------------------------------------------------------------

(defn- sq-resolve-symbol
  "Resolve a symbol for syntax-quote. Uses the resolver from opts
   if available, otherwise returns the symbol as-is.
   Note: without a resolver, symbols are not namespace-qualified — this
   differs from Clojure where `foo resolves to current-ns/foo."
  [sym opts]
  (if-let [resolver (:resolve-symbol opts)]
    (resolver sym)
    sym))

(def ^:private ^:dynamic *gensym-env* nil)

(defn- sq-gensym
  "Auto-gensym: foo# → foo__NNN__auto__. Same foo# in one syntax-quote
   resolves to the same gensym. Namespace-qualified symbols (ns/x#) are
   preserved literally — Clojure only auto-gensyms unqualified symbols."
  [sym]
  (let [n (name sym)]
    (if (and (str/ends-with? n "#")
             (nil? (namespace sym)))
      (let [base (subs n 0 (dec (count n)))]
        (if-let [existing (get @*gensym-env* sym)]
          existing
          ;; `(gensym (str base "__"))`, not `base "__" (gensym)`: the latter
          ;; is `x__G__12__auto__` where Clojure names it `x__12__auto__`.
          (let [gs (symbol (str (gensym (str base "__")) "__auto__"))]
            (vswap! *gensym-env* assoc sym gs)
            gs)))
      sym)))

;; ---------------------------------------------------------------------------
;; Anonymous-function parameters inside syntax-quote
;;
;; Clojure's reader lowers `#(inc %)` to `(fn* [p1__3299#] (inc p1__3299#))` —
;; an AUTO-GENSYM token — so `SyntaxQuoteReader` gensyms it and the result
;; compiles. Every guest here deliberately lowers to `(fn* [%1] (inc %1))` with
;; `%1` a PLAIN symbol, so the printer can reconstruct `#()`. The expander's
;; symbol branch then resolved it like any other symbol and emitted `user/%1`,
;; an illegal parameter name — so a syntax-quoted `#()` produced a form that
;; would not compile (F6). That lands on macro writing, the headline capability.
;;
;; The scope is PER ANON-FN FORM, not per syntax-quote. Two `#()` in one
;; syntax-quote must get different parameters, which Clojure does and a
;; per-syntax-quote scope would not; a bare `%1` outside any `#()` must still
;; resolve to `user/%1`, which a per-syntax-quote scope would sweep up; and a
;; nested fn shadows only what its own vector binds.
;;
;; **The rule keys on SHAPE, and that is a divergence worth stating.** The
;; forms tier carries no marker: measured, `#(inc(%))` and a hand-written
;; `fn*([%1] inc(%1))` produce byte-identical forms with nil metadata, so the
;; expander cannot tell them apart. A hand-written `(fn* [%1] …)` inside a
;; syntax-quote therefore gets a gensym where Clojure gives `user/%1`.
;; `anon-fn-param-vector` is as narrow as a shape test can be — it matches only
;; the vector meme's own lowering produces, under the one head it produces —
;; and the divergence is recorded in doc/design-decisions.md.
;; ---------------------------------------------------------------------------

(def ^:private ^:dynamic *percent-env*
  "Map of anon-fn parameter symbol to its gensym, for the innermost enclosing
   anon-fn form. nil outside one."
  nil)

(defn- percent-gensym-base
  "The base Clojure uses for an anon-fn parameter: `%`/`%1` to `p1`, `%N` to
   `pN`, `%&` to `rest`. Classification is delegated to the shared
   `forms/percent-param-type` so the reader and the expander cannot drift."
  [sym]
  (let [t (forms/percent-param-type sym)]
    (case t
      nil   nil
      :bare "p1"
      :rest "rest"
      (str "p" t))))

(defn- anon-fn-param-vector
  "If `v` is exactly the parameter vector meme's own `#()` lowering produces —
   `[%1 %2 … %N]`, optionally followed by `& %&` — return the parameter symbols
   it binds. Otherwise nil.

   Narrow on purpose: the narrower the shape, the smaller the set of
   hand-written forms the rule can misfire on. `(fn* [x %1] …)` and
   `(fn* [%2] …)` are not this shape. `forms/build-anon-fn-params` is what
   defines it."
  [v]
  (when (vector? v)
    (let [[fixed rest-part] (split-with #(not= (quote &) %) v)
          types (mapv forms/percent-param-type fixed)]
      (when (and (every? number? types)
                 (= types (vec (range 1 (inc (count fixed)))))
                 (or (empty? rest-part)
                     (and (= 2 (count rest-part))
                          (= :rest (forms/percent-param-type (second rest-part))))))
        (vec (concat fixed (when (seq rest-part) [(second rest-part)])))))))

(defn- anon-fn-params
  "The parameters `form` binds if it is an anon-fn-shaped `(fn* …)`, else nil.
   `fn*` only: it is the head `#()` lowers to. A hand-written `(fn [%1] …)` is
   an ordinary form, and its `%1` is qualified as Clojure qualifies it."
  [form]
  (when (and (seq? form) (= 'fn* (first form)))
    (anon-fn-param-vector (second form))))

(defn- extend-percent-scope
  "Merge fresh gensyms for `params` onto the enclosing scope, so a nested fn
   shadows only what its OWN vector binds and an outer parameter stays visible
   to anything the nested vector does not rebind.

   The name SHAPE is load-bearing, not cosmetic. The vendor parity oracle
   `meme.test-util/normalize-symbol` matches a pN base followed by digits, so
   building the name as base + (gensym) + __auto__ yields p1__G__3735__auto__,
   whose letter after p1__ misses the pattern and normalizes differently from
   the read-string side — measured, that breaks the malli, clj-http and hiccup
   parity gates. Passing the base to gensym gives p1__1234__auto__, which
   matches. Pinned against normalize-form, not against a regex loose enough to
   accept both."
  [env params]
  (reduce (fn [m sym]
            (if-let [base (percent-gensym-base sym)]
              (assoc m sym (symbol (str (gensym (str base "__")) "__auto__")))
              m))
          (or env {})
          params))

;; ---------------------------------------------------------------------------
;; expand-sq — core syntax-quote expansion
;; ---------------------------------------------------------------------------

(declare ^:private expand-sq)

(defn- unwrap-raw
  "The plain value of a `CljRaw`.

   Except, on ClojureScript, a NUMBER's, when the caller says the forms are
   only being expanded to be printed (`:print-only`, which `forms->clj`
   passes). There the value is what ClojureScript made of the token — `1N`
   is 1, `1/2` is 0.5, an integer past 2^53 is the nearest double — and the
   token is the only record of what Clojure would read. Unwrapped,
   `forms->clj` wrote a `.cljc` file's `1N` back as `1` (D-8). The JVM's
   values print as Clojure reads them, and are unwrapped as before."
  [form opts]
  #?(:cljs (if (and (:print-only opts) (number? (:value form)))
             form
             (:value form))
     :default (:value form)))

(defn- expand-unquoted-form
  "Process the form inside `~`/`~@` (which lives in NORMAL evaluation
  context, not surrounded by ` `).  Calls back to the outer walker so any
  nested ``` ` ``` AST nodes inside it get their own expansion — without
  this recursion, a nested syntax-quote would stay a record. An unquote
  inside it is kept, for an enclosing backtick to consume: that is `~~v`
  inside a nested backtick."
  [form opts]
  ;; Eval-mode lowering hands over an interior that is already lowered: every
  ;; nested syntax-quote in it was expanded when its own node was, bottom-up.
  (if (::lowered opts)
    form
    (expand form opts)))

(defn- expand-sq-meta
  "The expansion of a form's metadata, for `(with-meta expansion meta)`, or
   nil when there is none to add. As in Clojure's `SyntaxQuoteReader`: a
   form is wrapped when its metadata less `:line` and `:column` is not
   empty, and then the whole map is quoted — the position the reader gave
   the form, and a `:file`, `:line` or `:col` the user wrote. A deferred
   map's own position is the toolkit's, not metadata anyone wrote."
  [form opts loc]
  (when-let [m (let [m (dissoc (meta form) ::forms/position)]
                 (when (seq (dissoc m :line :column)) m))]
    (let [items (into [] (mapcat (fn [[k v]]
                                   [(forms/reader-list 'clojure.core/list (expand-sq k opts loc))
                                    (forms/reader-list 'clojure.core/list (expand-sq v opts loc))]))
                      m)]
      (forms/reader-list 'clojure.core/apply 'clojure.core/hash-map
            (forms/reader-list 'clojure.core/seq (cons 'clojure.core/concat (seq items)))))))

(defn- maybe-with-meta
  "Wrap expansion in (with-meta expansion meta-expansion) when user metadata is present."
  [expansion form opts loc]
  (if-let [meta-expr (expand-sq-meta form opts loc)]
    (forms/reader-list 'clojure.core/with-meta expansion meta-expr)
    expansion))

(defn- expand-sq
  "Walk a form parsed inside syntax-quote and produce the expansion.
   Mirrors Clojure's SyntaxQuoteReader behavior.
   Used by `expand` to expand CljSyntaxQuote AST nodes at eval time."
  [form opts loc]
  (cond
    ;; Unquote: ~x → x (the value, not quoted)
    ;; RT6-F2: process inner form through the outer walker so that
    ;; CljRaw values (e.g. 0xFF → {:value 255 :raw "0xFF"}) are unwrapped
    ;; and nested CljSyntaxQuote nodes (e.g. `~`x) are properly expanded.
    ;; Nested `~~x` (two unquotes that would overshoot the enclosing ``` ` ```
    ;; levels) is validated once expansion is complete, by checking for
    ;; leftover CljUnquote / CljUnquoteSplicing records in the final forms.
    (forms/sq-unquote? form)
    (expand-unquoted-form (forms/sq-unquote-target form) opts)

    ;; UnquoteSplicing standing alone — error. Clojure's SyntaxQuoteReader
    ;; tests isUnquote then isUnquoteSplicing before it looks at collections,
    ;; and this branch must keep that order: the list spelling
    ;; `(clojure.core/unquote-splicing f)` IS a seq, so below the seq? branch
    ;; it would expand as an ordinary list instead of raising "splice not in
    ;; list". It also has to precede map?, since defrecords satisfy map?.
    (forms/sq-unquote-splicing? form)
    (errors/meme-error "Unquote-splicing (~@) must be inside a collection in syntax-quote"
                       (let [form-loc (select-keys (meta form) [:line :col])]
                         (if (seq form-loc) form-loc loc)))

    ;; Symbol — gensym first, then resolve, then quote (matches Clojure order).
    ;; Gensym: foo# → foo__NNN__auto__ (only unqualified).
    ;; Resolve: sym → ns-qualified sym (via :resolve-symbol opt).
    ;; A symbol gensymmed HERE skips resolution: in SyntaxQuoteReader the
    ;; `foo#` arm and the resolving arm are alternatives. That is a fact
    ;; about this step, not about the name — a symbol that merely ends in
    ;; `__auto__`, written by hand or made by an inner syntax-quote, is
    ;; resolved like any other (SQ-7).
    (symbol? form)
    ;; An anon-fn parameter in scope resolves to its gensym instead of being
    ;; namespace-qualified — a parameter symbol may not be qualified, and
    ;; `user/%1` is why a syntax-quoted `#()` would not compile (F6).
    (let [gs (or (get *percent-env* form) (sq-gensym form))
          resolved (if (= gs form)
                     (sq-resolve-symbol gs opts)
                     gs)
          quoted (forms/reader-list 'quote resolved)]
      (maybe-with-meta quoted form opts loc))

    ;; List — expand to (seq (concat ...))
    ;; mapv (eager) is critical: lazy map would defer gensym resolution
    ;; past the binding scope of nested syntax-quotes, causing inner x#
    ;; to resolve with the wrong *gensym-env*.
    (seq? form)
    (if (empty? form)
      ;; `()` carries metadata like any other collection (G6-5).
      (maybe-with-meta (forms/reader-list 'clojure.core/list) form opts loc)
      ;; The anon-fn scope covers the ITEMS only. `maybe-with-meta` below
      ;; expands the form's own metadata — `^{:once true} (fn* [%1] …)` — which
      ;; is outside the parameters' scope, so it must not see them.
      (let [items (binding [*percent-env* (if-let [ps (anon-fn-params form)]
                                            (extend-percent-scope *percent-env* ps)
                                            *percent-env*)]
                    (mapv (fn [item]
                            (cond
                              (forms/sq-unquote-splicing? item)
                              (expand-unquoted-form (forms/sq-unquote-target item) opts)
                              (forms/sq-unquote? item)
                              (forms/reader-list 'clojure.core/list
                                    (expand-unquoted-form (forms/sq-unquote-target item) opts))
                              :else
                              (forms/reader-list 'clojure.core/list (expand-sq item opts loc))))
                          form))
            expansion (forms/reader-list 'clojure.core/seq (cons 'clojure.core/concat (seq items)))]
        (maybe-with-meta expansion form opts loc)))

    ;; Vector — expand to (vec (concat ...))
    ;; RT3-F3: wrap in with-meta when user metadata is present
    (vector? form)
    (let [items (mapv (fn [item]
                        (cond
                          (forms/sq-unquote-splicing? item)
                          (expand-unquoted-form (forms/sq-unquote-target item) opts)
                          (forms/sq-unquote? item)
                          (forms/reader-list 'clojure.core/list
                                (expand-unquoted-form (forms/sq-unquote-target item) opts))
                          :else
                          (forms/reader-list 'clojure.core/list (expand-sq item opts loc))))
                      form)
          expansion (forms/reader-list 'clojure.core/apply 'clojure.core/vector
                         (forms/reader-list 'clojure.core/seq (cons 'clojure.core/concat (seq items))))]
      (maybe-with-meta expansion form opts loc))

    ;; CljRaw — unwrap to plain value for expansion
    ;; Must be before map? because defrecords satisfy (map? x)
    (forms/raw? form) (unwrap-raw form opts)

    ;; CljAutoKeyword — pass through unchanged in syntax-quote context.
    ;; Must be before map? because defrecords satisfy (map? x).
    ;; Expansion to (read-string ...) happens in step-expand-syntax-quotes.
    (forms/deferred-auto-keyword? form)
    (forms/deferred-auto-keyword->form form)

    ;; Nested syntax-quote — expand inner, then quote the expansion.
    ;; Mirrors Clojure: ``x produces code that generates `x's expansion.
    ;; First expand the inner form with a fresh gensym-env, then treat
    ;; the result as a regular form to be quoted by the current level.
    ;; Must be before map? because defrecords satisfy (map? x)
    ;; A `^` written on the inner syntax-quote is on the form it reads to,
    ;; merged as `MetaReader` merges it, and quoted with that form:
    ;; `` `^:a `x `` is `(with-meta … {:a true})`. The record carried it,
    ;; and the expansion dropped it.
    (forms/syntax-quote? form)
    (let [inner (binding [*gensym-env* (volatile! {})
                         ;; A fresh syntax-quote level starts a fresh
                         ;; anon-fn scope too.
                         *percent-env* nil]
                  (expand-sq (:form form) opts loc))
          user-meta (not-empty (forms/strip-internal-meta (meta form)))]
      (expand-sq (cond-> inner user-meta (vary-meta merge user-meta)) opts loc))

    ;; CljReaderConditional — under `:read-cond :preserve` the value at
    ;; runtime is the record itself, so syntax-quote treats it as a
    ;; literal: emit `(quote <rc>)` (matches Clojure's SyntaxQuoteReader).
    ;; Must be before map? since CLJS defrecords satisfy map?.
    (forms/clj-reader-conditional? form)
    (forms/reader-list 'quote form)

    ;; CljDeferredMap — a map holding a `#?@`, in tooling mode, where no
    ;; platform has been chosen to splice it. It is quoted whole like the
    ;; conditional it holds; as a record it would reach the map branch below,
    ;; which expanded its fields, `:items` and `:qual-ns`, as entries (R2).
    (forms/deferred-map? form)
    (forms/reader-list 'quote form)

    ;; Map — expand to (apply hash-map (concat ...))
    ;; RT3-F3: wrap in with-meta when user metadata is present
    ;; Handles ~@ in value position: `{:a ~@xs} → (apply hash-map (concat (list :a) xs))
    ;; A record reaches here too — records satisfy map?, and the expansion
    ;; below returns a plain hash-map, so a `#user.R{…}` written inside a
    ;; syntax quote came back as `{…}` with its type and protocols gone.
    ;; `record-template` (nil below) pours the expanded pairs back onto the
    ;; record instead.
    ;;
    ;; DELIBERATE DIVERGENCE from Clojure, and the only one in this function.
    ;; Clojure treats a record literal inside `` ` `` as fully opaque —
    ;; measured, `` `#user.R{:a ~x} `` expands to `#user.R{:a
    ;; (clojure.core/unquote x)}`, leaving the `~` unhonoured. Matching that
    ;; would mean quoting our CljUnquote SENTINEL into user data, or dropping
    ;; the unquote support this expander has always had inside record
    ;; literals. Expanding the interior and keeping the type is strictly more
    ;; useful than either, and is what every other collection here does.
    (map? form)
    (let [record-template
          (when (record? form)
            ;; All values nil'd: a record with the same basis, carrying no
            ;; unexpanded sentinels of ours. `into` overwrites every key.
            ;; A primitive field has no nil and keeps its value — a `long`
            ;; cannot hold a sentinel (P6-R4: `(assoc r :a nil)` threw).
            (reduce-kv (fn [acc k _]
                         (try (assoc acc k nil)
                              (catch #?(:clj Exception :cljs :default) _ acc)))
                       form form))
          items (into [] (mapcat (fn [[k v]]
                                   (cond
                                     ;; Both key and value are ~@ spliced
                                     (and (forms/sq-unquote-splicing? k)
                                          (forms/sq-unquote-splicing? v))
                                     [(expand-unquoted-form (forms/sq-unquote-target k) opts)
                                      (expand-unquoted-form (forms/sq-unquote-target v) opts)]
                                     (forms/sq-unquote-splicing? v)
                                     [(forms/reader-list 'clojure.core/list (expand-sq k opts loc))
                                      (expand-unquoted-form (forms/sq-unquote-target v) opts)]
                                     (forms/sq-unquote-splicing? k)
                                     [(expand-unquoted-form (forms/sq-unquote-target k) opts)
                                      (forms/reader-list 'clojure.core/list (expand-sq v opts loc))]
                                     :else
                                     [(forms/reader-list 'clojure.core/list (expand-sq k opts loc))
                                      (forms/reader-list 'clojure.core/list (expand-sq v opts loc))])))
                      form)
          pairs (forms/reader-list 'clojure.core/apply 'clojure.core/hash-map
                      (forms/reader-list 'clojure.core/seq (cons 'clojure.core/concat (seq items))))
          expansion (if record-template
                      (list 'clojure.core/into (list 'quote record-template) pairs)
                      pairs)]
      (maybe-with-meta expansion form opts loc))

    ;; Set — expand to (apply hash-set (concat ...))
    ;; RT3-F3: wrap in with-meta when user metadata is present
    ;; RT7: allow ~@ in sets (Clojure allows `#{~@xs})
    (set? form)
    (let [items (mapv (fn [item]
                        (cond
                          (forms/sq-unquote-splicing? item)
                          (expand-unquoted-form (forms/sq-unquote-target item) opts)
                          :else
                          (forms/reader-list 'clojure.core/list (expand-sq item opts loc))))
                      form)
          expansion (forms/reader-list 'clojure.core/apply 'clojure.core/hash-set
                         (forms/reader-list 'clojure.core/seq (cons 'clojure.core/concat (seq items))))]
      (maybe-with-meta expansion form opts loc))

    ;; Keyword, number, string, char — as written. On ClojureScript a
    ;; character is a one-character string.
    (or (keyword? form) (number? form) (string? form) (char? form))
    form

    ;; Everything else is quoted, as in Clojure's SyntaxQuoteReader: nil, a
    ;; boolean, a regex, and whatever a tag read to — a Date, a UUID, a
    ;; TaggedLiteral (G6-8).
    :else (forms/reader-list 'quote form)))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn- expand
  "Walk a form tree and expand all AST nodes into plain Clojure forms:
   CljSyntaxQuote into seq/concat/list, CljRaw to its plain value.

   An unquote is KEPT, its interior expanded. Whether it is legal is not a
   local question for this walker: `~~v` inside a nested backtick is an item
   of the inner level that the outer level consumes. The public entry points
   answer it once, from the source form, with `check-unquote-levels!`. An
   `:inside-sq` flag used to answer it locally instead; the call sites that
   forgot to pass it made macro-writing macros throw (C2)."
  ([form] (expand form nil))
  ([form opts]
   (cond
     (forms/raw? form)
     (unwrap-raw form opts)

     ;; CljAutoKeyword — expand to (read-string "::foo") when :expand-auto-keywords
     ;; is set in opts (eval path), otherwise pass through (text-to-text path).
     ;; Must be before map? because defrecords satisfy (map? x).
     (forms/deferred-auto-keyword? form)
     (if (:expand-auto-keywords opts)
       (forms/deferred-auto-keyword->form form)
       form)

     (forms/syntax-quote? form)
     (let [loc (select-keys (meta form) [:line :col])
           expanded (binding [*gensym-env* (volatile! {})
                              *percent-env* nil]
                      (expand-sq (:form form) opts loc))
           user-meta (not-empty (forms/strip-internal-meta (meta form)))]
       (if user-meta
         (with-meta expanded user-meta)
         expanded))

     ;; Kept, with its source :line/:col, for an enclosing syntax-quote level
     ;; to consume.
     (forms/unquote? form)
     (with-meta (forms/->CljUnquote (expand (:form form) opts))
                (select-keys (meta form) [:line :col]))

     (forms/unquote-splicing? form)
     (with-meta (forms/->CljUnquoteSplicing (expand (:form form) opts))
                (select-keys (meta form) [:line :col]))

     ;; CljReaderConditional (CLJS defrecord) — recurse into :form while
     ;; preserving the record type. Must be before map? since defrecords satisfy map?.
     (forms/clj-reader-conditional? form)
     (forms/make-reader-conditional
       (apply list (map #(expand % opts) (forms/rc-form form)))
       (forms/rc-splicing? form))

     (seq? form)
     (with-meta (forms/rebuild-seq form (map #(expand % opts) form)) (meta form))

     (vector? form)
     (with-meta (mapv #(expand % opts) form) (meta form))

     ;; A user record — below every sentinel above, above the generic map
     ;; rebuild below. Clojure's reader expands a syntax quote written inside
     ;; a record literal and keeps the record, so this walker must too.
     (record? form)
     (forms/rebuild-record form
                           #(expand % opts)
                           #(expand % opts)
                           (select-keys (meta form) [:line :col]))

     (map? form)
     (with-meta (into {} (map (fn [[k v]] [(expand k opts)
                                           (expand v opts)]) form))
       (meta form))

     (set? form)
     (with-meta (into #{} (map #(expand % opts)) form)
                (meta form))

     ;; Tagged literals — recurse into the interior. Portable :tag/:form
     ;; access (no host .-tag/.-form interop, which crashes on bb).
     (tagged-literal? form)
     (tagged-literal (:tag form) (expand (:form form) opts))

     :else form)))

(defn expand-syntax-quote
  "Expand ONE syntax-quote, for eval-mode lowering (`ast.lower`). `form` is
   the interior, already lowered for evaluation: plain values, branches
   selected, and every syntax-quote nested in it expanded. Its unquotes are
   still `CljUnquote` / `CljUnquoteSplicing` records, which this consumes.

   `percent-params` are the parameters of the `#()` the syntax-quote is
   written in, if any. Clojure reads a `%` there as the `#()`'s auto-gensym
   parameter name, which the syntax-quote then gensyms again:
   ``#(f `%)`` is `(fn* [p1__1#] (f (quote p1__1__2__auto__)))` — a symbol
   bound to nothing, and not `ns/%1` (G6-4)."
  [form opts loc percent-params]
  (binding [*gensym-env* (volatile! {})
            *percent-env* (when (seq percent-params)
                            (extend-percent-scope nil percent-params))]
    (expand-sq form (assoc opts ::lowered true) loc)))

(defn- check-unquote-levels!
  "Reject a `~`/`~@` that no syntax-quote level consumes.

   Answered from the SOURCE form, by counting, because that is the whole
   rule: each backtick opens a level, each unquote consumes one, and an
   unquote with no level left — `~x` at top level, the inner `~` of
   `` `~~x `` — is the error. Clojure pairs them the same way.

   It used to be answered from the finished expansion, by looking for
   unquote records that survived it. That mistakes 'kept verbatim' for
   'consumed by nothing': in tooling mode a reader conditional inside a
   backtick is quoted whole, `(quote #?(:clj ~x))` as Clojure's `:preserve`
   does, and its `~x` does have a backtick.

   - A reader conditional's branches sit at its own level: the eval path
     selects a branch before it expands, as Clojure's reader does.
   - A tagged literal starts again at level 0. Neither syntax-quote looks
     inside one — Clojure's quotes it whole and `expand-sq` passes it
     through — so a `~` in it is consumed by nothing.
   - Metadata is not walked (C3).

   `level` > 0 lets the list spelling `(clojure.core/unquote x)` consume a
   level too, as `expand-sq` does; at level 0 it is an ordinary call."
  [form level]
  (cond
    (forms/syntax-quote? form)
    (recur (:form form) (inc level))

    (and (pos? level) (or (forms/sq-unquote? form) (forms/sq-unquote-splicing? form)))
    (recur (forms/sq-unquote-target form) (dec level))

    (forms/unquote? form)
    (errors/meme-error
      "Unquote (~) has no matching enclosing syntax-quote"
      (select-keys (meta form) [:line :col]))

    (forms/unquote-splicing? form)
    (errors/meme-error
      "Unquote-splicing (~@) has no matching enclosing syntax-quote"
      (select-keys (meta form) [:line :col]))

    ;; Before map?: the ClojureScript polyfill is a defrecord. The JVM's
    ;; native ReaderConditional is neither a map nor a seq.
    (forms/clj-reader-conditional? form)
    (run! #(check-unquote-levels! % level) (forms/rc-form form))

    ;; Before map? too: a deferred map is a record; its items, not its fields.
    (forms/deferred-map? form)
    (run! #(check-unquote-levels! % level) (:items form))

    (tagged-literal? form)
    (recur (:form form) 0)

    (or (seq? form) (vector? form) (set? form))
    (run! #(check-unquote-levels! % level) form)

    (map? form)
    (run! (fn [[k v]]
            (check-unquote-levels! k level)
            (check-unquote-levels! v level))
          form)

    :else nil))

(defn expand-syntax-quotes
  "Expand every syntax-quote in one form into plain Clojure forms, unwrap
   CljRaw values, and reject any unquote that no enclosing backtick
   consumes. Called by runtime paths (run, repl) before eval.

   The unquote check reads the source form, after the expansion so that an
   expansion error still reports first."
  ([form] (expand-syntax-quotes form nil))
  ([form opts]
   (let [expanded (expand form opts)]
     (check-unquote-levels! form 0)
     expanded)))

(defn expand-forms
  "Expand all syntax-quote nodes in a vector of forms. For eval pipelines."
  ([forms] (expand-forms forms nil))
  ([forms opts]
   (mapv #(expand-syntax-quotes % opts) forms)))
