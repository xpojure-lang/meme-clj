(ns meme.tools.clj.forms
  "Clojure-surface AST records and cross-stage form-level predicates.

   Contains the deferred-evaluation wrappers (CljSyntaxQuote, CljUnquote,
   CljUnquoteSplicing, CljRaw, CljAutoKeyword, CljReaderConditional)
   that the reader produces for forms that don't round-trip through plain
   Clojure data, plus anonymous-function helpers."
  (:require [clojure.string :as str]
            [meme.tools.clj.errors :as errors]
            [meme.tools.host :as host]))

;; ---------------------------------------------------------------------------
;; Deferred auto-resolve keyword encoding
;;
;; When no :resolve-keyword fn is provided (the default on JVM), :: keywords
;; are emitted as (clojure.core/read-string "::foo") — a form that resolves
;; at eval time in the user's namespace. The printer must recognize this
;; encoding to round-trip :: keywords back to "::foo" text.
;; ---------------------------------------------------------------------------

(defrecord CljAutoKeyword [raw])

(defn deferred-auto-keyword
  "Wrap a :: keyword string as a deferred eval form.
   Returns a CljAutoKeyword record that the printer can recognize
   unambiguously and the expander converts to (clojure.core/read-string \"::foo\")
   before eval."
  [raw]
  (->CljAutoKeyword raw))

(defn deferred-auto-keyword?
  "Is form a deferred auto-resolve keyword produced by the reader?"
  [form]
  (instance? CljAutoKeyword form))

(defn deferred-auto-keyword-raw
  "Extract the raw :: keyword string from a deferred form.
   Caller must check deferred-auto-keyword? first."
  [form]
  (:raw form))

(defn deferred-auto-keyword->form
  "Convert a CljAutoKeyword to an eval-able list form.
   C65: use platform-appropriate read-string (clojure.core on JVM, cljs.reader on CLJS)."
  [^CljAutoKeyword ak]
  (list #?(:clj 'clojure.core/read-string
           :cljs 'cljs.reader/read-string)
        (:raw ak)))

;; ---------------------------------------------------------------------------
;; Portable reader conditional support
;;
;; JVM has clojure.lang.ReaderConditional (created by reader-conditional,
;; tested by reader-conditional?). CLJS has no equivalent, so we provide
;; a defrecord polyfill and portable constructor/predicate/accessors.
;; On JVM we use the native type so forms from m1clj->forms and clj->forms
;; are the same type — critical for roundtrip equality.
;; ---------------------------------------------------------------------------

#?(:cljs
   (defrecord CljReaderConditional [form splicing]))

(defn make-reader-conditional
  "Construct a reader conditional. Portable: uses native type on JVM,
   CljReaderConditional on CLJS."
  [form splicing?]
  #?(:clj  (reader-conditional form splicing?)
     :cljs (->CljReaderConditional form splicing?)))

(defn clj-reader-conditional?
  "Is x a reader conditional? Portable across JVM and CLJS."
  [x]
  #?(:clj  (reader-conditional? x)
     :cljs (instance? CljReaderConditional x)))

(defn rc-form
  "Get the form list from a reader conditional.
   Keyword access is portable across the JVM/Babashka native ReaderConditional
   and the CLJS CljReaderConditional polyfill — host `.-form` field interop
   throws MissingReflectionRegistrationError under Babashka's GraalVM image."
  [rc]
  (:form rc))

(defn rc-splicing?
  "Is this a splicing reader conditional (#?@)?
   Native ReaderConditional (JVM/bb) exposes `:splicing?`; the CLJS
   CljReaderConditional defrecord field is `splicing`. Both avoid the
   bb-illegal `.-splicing` host field interop."
  [rc]
  (boolean #?(:clj (:splicing? rc) :cljs (:splicing rc))))

(defn splice?
  "Is x a splicing reader conditional (`#?@`)? The forms counterpart of
   `meme.tools.clj.ast.nodes/splice?`."
  [x]
  (and (clj-reader-conditional? x) (rc-splicing? x)))

;; ---------------------------------------------------------------------------
;; Selecting a reader conditional's branch
;;
;; Stated once, for the two places that select: eval-mode lowering
;; (`ast.lower`), which pulls forms from AST nodes, and the form-level
;; `stages/step-evaluate-reader-conditionals`, which pulls them from a
;; preserved conditional's form list.
;; ---------------------------------------------------------------------------

(def host-features
  "The features a reader conditional is read for on this host when the caller
   names none: the host's own reader's (`meme.tools.host`). Babashka's are
   `#{:bb :clj}`: a file's `:bb` branch is taken there, and a `:clj` branch
   where there is none or where `:clj` is written first (H6). Jolt's are
   `#{:jolt :clj}`."
  (host/fact :features))

(defn features-for
  "The features a reader conditional is read for under `opts`: `:features`, a
   set; else the retired single `:platform`; else the host's."
  [opts]
  (or (:features opts)
      (some-> (:platform opts) hash-set)
      host-features))

(def reserved-features
  "Feature names Clojure's reader refuses."
  #{:else :none})

(defn select-branch
  "Select a reader conditional's branch as `LispReader/readCondDelimited`
   does. Returns `[value]`, or nil when no feature matches.

   `next-form` is `(fn [suppress?])`: the conditional's next form as `[form]`,
   or `[form loc]` to place an error about it there (W27), or nil at its
   `)`. It is called once per form, in source order, and
   `suppress?` is true for a form whose value is thrown away — Clojure reads
   those with `*suppress-read*`, which leaves a tagged literal unresolved.

   The rule is positional, and it is Clojure's, measured:
   - Features are tried in order and `:default` is one of them, so
     `#?(:default 1 :clj 2)` is 1.
   - A feature is checked only until one matches: it must be a keyword and
     not a reserved name. `[#?(:cljs 1 :else 2)]` is an error on the JVM and
     `#?(:clj 1 :else 2)` is 1 (M16).
   - A matching feature with no form after it is an error; a feature that
     does not match may be last, so `[#?(:cljs)]` is `[]`.
   - The forms are whatever `next-form` yields, so a nested conditional that
     yields no form, or a nested `#?@` that yields several, shifts the
     pairing exactly as it does in Clojure's reader."
  [next-form features loc]
  (loop []
    (when-let [[k k-loc] (next-form false)]
      (when-not (keyword? k)
        (errors/meme-error (str "Feature should be a keyword: " (pr-str k)) (or k-loc loc)))
      (when (contains? reserved-features k)
        (errors/meme-error (str "Feature name " k " is reserved") (or k-loc loc)))
      (if (or (= :default k) (contains? features k))
        (if-let [hit (next-form false)]
          (do (while (next-form true))
              hit)
          (errors/meme-error "Reader conditional must contain an even number of forms" loc))
        (when (next-form true)
          (recur))))))

(defn literal-map
  "The map a map literal's keys and values, `kvs`, read to: `RT.map`'s rule,
   which Clojure's reader builds every map literal by. Up to 8 entries an
   array map in the order written; past 8 a hash map, whose order is its
   hash order — what a macro handed the literal iterates in. The AST keeps
   the order written, and the formatter and converters print from it.
   Duplicate keys are the caller's to refuse first."
  [kvs]
  (if (<= (count kvs) 16) (apply array-map kvs) (apply hash-map kvs)))

(defn reader-list
  "A list built as Clojure's reader builds what its reader macros read to:
   `'x`, `@x`, `#'x`, `#()`, and every list in a syntax-quote's expansion.
   `LispReader` builds them with `RT.list` — a `Cons` chain ending in a
   one-element `PersistentList` — so `(list? ''x)` is false, and a macro
   can tell. That is the shape on the JVM, Babashka and Jolt, whose own
   readers build a `PersistentList` there: a guest source is read by
   Clojure's rules wherever it runs (D-11; Jolt's is `doc/jolt-gaps.md`'s
   JR-20). On ClojureScript it is `list`, as its reader builds them. A
   list the reader reads from `(…)` is a `PersistentList` everywhere."
  [& xs]
  #?(:cljs (apply list xs)
     :default (if (next xs)
                (reduce (fn [acc x] (cons x acc)) (list (last xs)) (rest (reverse xs)))
                (apply list xs))))

(defn rebuild-seq
  "`items` as a seq of the kind `form` is: a `PersistentList` for a list,
   `reader-list`'s shape for any other seq. A walker that rebuilt every seq
   as a list turned the `Cons` `'x` reads to into a list."
  [form items]
  (if (list? form) (apply list items) (apply reader-list items)))

;; ---------------------------------------------------------------------------
;; Deferred map — a map literal whose entry count can't be known until a
;; splicing reader conditional (#?@) materializes.
;;
;; `{:x 1 #?@(:clj [:a 1 :b 2])}` has an odd item count at read time (the
;; unmaterialized CljReaderConditional is one item), so it can't be built
;; as a Clojure map yet. `ast.lower` builds this record for any map literal
;; holding a `#?@`; the eval path's step-evaluate-reader-conditionals
;; splices the conditional, re-checks parity, qualifies keys (for
;; namespaced maps), and builds the final map. Mirrors Clojure's
;; `:read-cond :allow`, which materializes during read then validates.
;; `qual-ns` is the namespace string for `#:ns{…}` / `#::alias{…}` maps
;; (nil/blank for plain maps).
;;
;; Tooling-mode forms (`m1clj->forms`, `clj->forms`) hold it too, and the
;; form printers write it back as `{…}` / `#:ns{…}`. Clojure's
;; `:read-cond :preserve` rejects `{#?@(:clj [:a 1])}` as odd instead; with
;; one reader for tooling and eval alike, that would make the formatter
;; refuse files `meme run` reads (P1-1).
;; ---------------------------------------------------------------------------

(defrecord CljDeferredMap [items qual-ns])

(defn deferred-map
  "A CljDeferredMap read at `pos`. The position is for the errors its
   materialization raises, and rides in metadata under a key of its own, not
   as `:line`/`:col`: metadata the user writes on the map lands there too,
   and reaches the materialized map whole — `:line` and `:file` included, as
   in Clojure (R3). The map it becomes carries no reader position (READ-14)."
  [items qual-ns pos]
  (cond-> (->CljDeferredMap items qual-ns) pos (with-meta {::position pos})))

(defn deferred-map-position
  "Where a deferred map was read."
  [dm]
  (::position (meta dm)))

(defn deferred-map-meta
  "The metadata of the map a deferred map becomes: the user's, all of it."
  [dm]
  (not-empty (dissoc (meta dm) ::position)))

(defn deferred-map?
  "Is x a deferred map awaiting reader-conditional materialization?"
  [x]
  (instance? CljDeferredMap x))

;; ---------------------------------------------------------------------------
;; Syntax-quote / unquote / unquote-splicing AST nodes
;;
;; These preserve syntax-quote structure through the pipeline instead of
;; eagerly expanding into seq/concat/list. The printer reconstructs
;; backtick/tilde syntax from these nodes. Runtime paths (run, repl)
;; expand them before eval.
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Raw value wrapper — preserves source notation for types without metadata
;;
;; Numbers (0xFF, 010, 1e2), characters (\u0041, \o101), and strings
;; ("hello \u0041") are primitive types that can't carry metadata.
;; CljRaw wraps the resolved value alongside the raw source text so the
;; printer can reproduce the original notation. Runtime paths unwrap
;; before eval.
;; ---------------------------------------------------------------------------

(defrecord CljRaw [value raw])

(defn raw?
  "True if x is a CljRaw wrapper (preserves alternate notation for roundtrip)."
  [x] (instance? CljRaw x))

(defrecord CljSyntaxQuote [form])
(defrecord CljUnquote [form])
(defrecord CljUnquoteSplicing [form])

(defn syntax-quote?
  "Is x a syntax-quote AST node?"
  [x]
  (instance? CljSyntaxQuote x))

(defn unquote?
  "Is x an unquote AST node?"
  [x]
  (instance? CljUnquote x))

(defn unquote-splicing?
  "Is x an unquote-splicing AST node?"
  [x]
  (instance? CljUnquoteSplicing x))

(defn syntax-quoted-literal
  "The form inside `x`, a syntax-quote, when it reads to a keyword, a number,
   a character or a string, through any number of syntax-quotes:
   `SyntaxQuoteReader` returns such a value as it is, so `` ``:a `` is `:a`.
   A number or a character may be its `CljRaw`. Otherwise nil."
  [x]
  (when (syntax-quote? x)
    (loop [f (:form x)]
      (if (syntax-quote? f)
        (recur (:form f))
        (let [v (if (raw? f) (:value f) f)]
          (when (or (keyword? v) (number? v) (string? v) (char? v)) f))))))

(defn qualify-map-key
  "A key of a `#:ns{…}` map as the reader gives it: one in the `_`
   namespace loses it (`#:foo{:_/a 1}` is `{:a 1}`), a bare keyword or
   symbol takes `qual-ns`, any other is kept. With no `qual-ns` (`#::{}`
   read with no resolver) only the `_` rule applies. The one statement of
   the rule: the reader and the reader-conditional stage both call it
   (W53).

   A syntax-quoted keyword is qualified too. Clojure's syntax-quote of a
   keyword is the keyword, read before the map qualifies it, so
   `#:ns{`:a 1}` is `{:ns/a 1}`; tooling forms keep the syntax-quote, and
   it is the keyword inside that takes the namespace (W69)."
  [qual-ns k]
  (cond
    ;; Through any number of syntax-quotes: `` ``:a `` is `:a` too.
    (and (syntax-quote? k) (keyword? (syntax-quoted-literal k)))
    (assoc k :form (qualify-map-key qual-ns (:form k)))
    (and (keyword? k) (= "_" (namespace k))) (keyword (name k))
    (and (symbol? k) (= "_" (namespace k))) (symbol (name k))
    (str/blank? qual-ns) k
    (and (keyword? k) (nil? (namespace k))) (keyword qual-ns (name k))
    (and (symbol? k) (nil? (namespace k))) (symbol qual-ns (name k))
    :else k))

;; --- The two spellings of an unquote ---------------------------------------
;;
;; Clojure's reader lowers `~x` to the LIST `(clojure.core/unquote x)`, and
;; `SyntaxQuoteReader` decides what is an unquote with `isUnquote` — a seq
;; whose first element is that interned symbol. meme's reader lowers `~x` to
;; a `CljUnquote` record instead, so the notation survives for the printer.
;;
;; Both spellings must expand identically, for two reasons. Source that
;; writes the list out by hand is an unquote in Clojure and has to be one
;; here. And an unquote in call-head position cannot keep its prefix in an
;; M-expression surface — `~f(x)` re-reads as `~(f x)` — so the printer
;; emits `clojure.core/unquote(f)(x)` instead (RC4/F3), which re-reads as
;; the list spelling.
;;
;; `sq-*` names mark the syntax-quote-expansion sense. `unquote?` above
;; stays the record test: the printers use it to decide whether to emit `~`
;; notation, and a plain list must keep printing as a plain list, exactly
;; as `pr-str` does in Clojure.

(def ^:private unquote-sym 'clojure.core/unquote)
(def ^:private unquote-splicing-sym 'clojure.core/unquote-splicing)

(defn sq-unquote?
  "Does x count as an unquote during syntax-quote expansion?
   Matches Clojure's `LispReader/isUnquote`: the record spelling, or a seq
   headed by `clojure.core/unquote`. Like Clojure, the seq's length is not
   checked — `(clojure.core/unquote f g)` unquotes `f`."
  [x]
  (or (instance? CljUnquote x)
      (and (seq? x) (= unquote-sym (first x)))))

(defn sq-unquote-splicing?
  "Does x count as an unquote-splicing during syntax-quote expansion?
   Matches Clojure's `LispReader/isUnquoteSplicing`."
  [x]
  (or (instance? CljUnquoteSplicing x)
      (and (seq? x) (= unquote-splicing-sym (first x)))))

(defn sq-unquote-target
  "The form an unquote / unquote-splicing wraps, for either spelling.
   Clojure reads the list spelling's target with `RT/second`."
  [x]
  (if (seq? x) (second x) (:form x)))

;; ---------------------------------------------------------------------------
;; Shared metadata keys — internal keys used by the meme pipeline
;;
;; The form path doesn't reproduce notation; sugar, comments, set order, and
;; namespaced-map prefixes live in the AST tier. Only position keys appear
;; on forms here, and `strip-internal-meta` exists to peel them off when
;; comparing user-visible metadata (e.g. inside syntax-quote expansion).
;; ---------------------------------------------------------------------------

(def ^:const max-parse-depth
  "Maximum nesting depth for both the recursive-descent parser and the
   rewrite tree builder. Guards against stack overflow on deeply nested input."
  512)

(def internal-meta-keys
  "Position metadata keys attached by readers that should be hidden from
   user-visible metadata views. Includes both `:col` (meme tokenizer) and
   `:column` (Clojure reader), a deferred map's position, and the keys a
   user wrote over a record's own (`mark-written`)."
  #{:line :col :column :file ::position ::written})

(defn strip-internal-meta
  "Remove internal position metadata keys, returning only user-visible metadata."
  [m]
  (apply dissoc m internal-meta-keys))

(defn mark-written
  "`m`, the metadata of a syntax-quote or unquote record in tooling forms,
   noting which of `ks`, the keys a `^` wrote, are ones the toolkit uses for
   a position. Such a record carries its own `:line` and `:col`, and a user
   may write `:file`, `:line` or `:col` on it too
   (`` `^{:file \"gen.clj\"} `x ``)."
  [m ks]
  (let [written (filter internal-meta-keys ks)]
    (cond-> m (seq written) (update ::written (fnil into #{}) written))))

(defn user-meta
  "The metadata of `x` a user wrote: `strip-internal-meta`'s, and the
   position keys `mark-written` noted as the user's."
  [x]
  (let [m (meta x)]
    ;; Taken out of `m`, not merged back in: the keys keep the order they
    ;; were written in, which a quoted map shows.
    (apply dissoc m (remove (or (::written m) #{}) internal-meta-keys))))


;; ---------------------------------------------------------------------------
;; Records under a walker
;;
;; A defrecord satisfies `map?`, so a walker's generic map branch (`into {}`,
;; `apply array-map`) silently returns a plain map — the value loses its
;; runtime type and every protocol implementation it carried. Measured
;; against Clojure's own reader, which preserves the type through all three
;; constructs our walkers handle:
;;
;;   (read-string "#user.R{:a `(x)}")             -> #user.R{:a (seq (concat ...))}
;;   (read-string "#(identity #user.R{:a %})")    -> (fn* [p1__1#] (identity #user.R{:a p1__1#}))
;;   (read-string {:read-cond :allow}
;;                "#user.R{:a #?(:clj 1 :cljs 2)}") -> #user.R{:a 1}
;;
;; So a walker over user forms recurses into a record's VALUES and keeps the
;; record. Inside a syntax quote a record is instead an opaque literal —
;; natively `` `#user.R{:a ~x} `` leaves the `~x` unexpanded — which is the
;; `expand-sq` case, handled there, not here.
;; ---------------------------------------------------------------------------

(defn rebuild-record
  "Rebuild defrecord `rec`, applying `walk-k` to each key and `walk-v` to each
   value, preserving the record type.

   Every walker needs this branch placed BELOW its sentinel-record branches
   (CljRaw, CljAutoKeyword, CljSyntaxQuote, the reader-conditional polyfill
   and friends are records too) and ABOVE its `map?` branch. A sentinel added
   later belongs above this one.

   A key that walks to a different key is refused rather than honoured:
   `dissoc` of a basis key degrades a record to a plain map, which is exactly
   the silent type loss this function exists to prevent. Detected by trying
   it, which is portable and exact about which keys are basis keys."
  [rec walk-k walk-v loc]
  (reduce-kv
    (fn [acc k v]
      (let [k' (walk-k k)
            v' (walk-v v)]
        (if (= k' k)
          (assoc acc k v')
          (let [acc' (assoc (dissoc acc k) k' v')]
            (if (record? acc')
              acc'
              (errors/meme-error
                (str "Cannot rewrite the key " (pr-str k) " of a "
                     (pr-str (type rec)) " record literal - it is a basis key, "
                     "and removing it would turn the record into a plain map")
                loc))))))
    rec
    rec))

(defn unwrap-raw
  "Deep-unwrap every CljRaw notation wrapper in `form` to its plain value.

   CljRaw exists so the printer can write `0xFF` back as `0xFF` rather than
   `255`; it is a tooling-tier wrapper and must never escape into a runtime
   callback. A data reader registered for `#foo` is handed the value Clojure
   would hand it, so `#inst \"2026-01-01\"` written with any escape, and
   `#foo 0xFF` / `#foo 1e3`, reach the reader as a String and a Long/Double —
   not as a record the callback cannot cast.

   Deep, because the wrapper can sit at any depth of the reader's argument:
   `#foo [1e3]` and `#foo {:k 0xFF}` both carry one. Records are rebuilt as
   records (see `rebuild-record`), so a record literal's factory receives
   decoded field values too."
  [form]
  (cond
    (raw? form) (:value form)
    (seq? form) (with-meta (rebuild-seq form (map unwrap-raw form)) (meta form))
    (vector? form) (with-meta (mapv unwrap-raw form) (meta form))
    ;; Records — below the CljRaw branch above, above the map? branch below,
    ;; which would flatten them. Same placement rule as every other walker.
    (record? form) (rebuild-record form unwrap-raw unwrap-raw
                                   (select-keys (meta form) [:line :col]))
    (map? form) (with-meta (into {} (map (fn [[k v]] [(unwrap-raw k) (unwrap-raw v)])) form)
                           (meta form))
    (set? form) (with-meta (into #{} (map unwrap-raw) form) (meta form))
    ;; Portable keyword access (:tag / :form), never host .-tag / .-form —
    ;; that interop throws under Babashka's GraalVM image.
    (tagged-literal? form) (tagged-literal (:tag form) (unwrap-raw (:form form)))
    :else form))

;; ---------------------------------------------------------------------------
;; Shared % parameter utilities
;;
;; Both the reader (#() → fn) and printer (fn → #()) need to identify
;; % parameter symbols. Centralizing here prevents logic drift.
;; ---------------------------------------------------------------------------

(def max-arg-literal
  "The highest `%N` the reader takes in a `#()`. Clojure's `ArgReader` takes
   any `int` and builds that many parameters: `#(f %2147483647)` asks for two
   billion symbols, and a few bytes of input exhaust the heap (a fuzzer found
   `%99999999999`). Past this bound the toolkit refuses the literal, at its
   token. No function compiles with more than 20 positional parameters; the
   reader takes `%21` and above, as Clojure's does, for tooling (W32)."
  1000)

(defn- arg-literal-text
  "The text of a symbol written with a leading `%`, or nil. Inside a `#()`
   Clojure's `ArgReader` reads every such token, a qualified one included
   (`%a/b`), and only those: `user/%` does not start with `%`."
  [sym]
  (when (symbol? sym)
    (let [s (str sym)]
      (when (str/starts-with? s "%") s))))

(defn percent-param-type
  "If sym is a % parameter symbol, return its type: :bare, :rest, or the integer N.
   Returns nil otherwise.

   The rule is `ArgReader`'s: the whole token must match
   `%(?:(&)|([1-9][0-9]*))?`, up to `max-arg-literal`. A qualified symbol is
   never a parameter: `#(identity user/%)` reads as a zero-argument function
   referring to the var `user/%`, and `#(a/%1)` and `#(a/%&)` likewise."
  [sym]
  (when-let [s (arg-literal-text sym)]
    (cond
      (= s "%") :bare
      (= s "%&") :rest
      :else
      (when-let [[_ digits] (re-matches #"%([1-9][0-9]*)" s)]
        ;; The length first: no digit string reaches a parse that overflows.
        (when (<= (count digits) (count (str max-arg-literal)))
          (let [v #?(:clj (Long/parseLong digits)
                     :cljs (js/parseInt digits 10))]
            (when (<= v max-arg-literal) v)))))))

(defn invalid-percent-symbol?
  "Return true if sym is written with a leading `%` and is no parameter:
   `%-1`, `%foo`, `%1a`, `%01`, `%a/b`, `%1001`. Clojure refuses each in a
   `#()` (\"arg literal must be %, %& or %integer\"); `max-arg-literal` is
   the toolkit's own bound."
  [sym]
  (boolean (and (arg-literal-text sym) (nil? (percent-param-type sym)))))

(defn percent-problem
  "Why `sym`, a symbol for which `invalid-percent-symbol?` holds, is refused."
  [sym]
  (if (re-matches #"%[1-9][0-9]*" (str sym))
    (str "the reader takes at most %" max-arg-literal)
    "arg literal must be %, %& or %integer"))

;; ---------------------------------------------------------------------------
;; Shared anonymous function parameter utilities
;;
;; find-percent-params, normalize-bare-percent, and build-anon-fn-params are
;; used by both the parser (#() → fn) and the rewrite engine (tree → forms).
;; Centralizing here prevents behavioral divergence between the two paths.
;; ---------------------------------------------------------------------------

(defn- walk-anon-fn-body*
  "Core walker over anonymous-function body forms. When `skip-fn?` is true a
   nested (fn ...) form is a boundary — `f` is called on it without recursing
   (used when collecting % for the immediate #() only). When false, seqs always
   recurse, so a % inside a user (fn ...) nested in an #() is reached — matching
   Clojure's #() scoping and the AST tier (which boundaries only on CljAnonFn).
   Handles AST node types, maps, sets, tagged literals, seqs, and vectors."
  [skip-fn? f form]
  (cond
    ;; Nested fn boundary — only when skipping
    ;; `fn*` is what a lowered `#()` is; `fn` is what it was before, and what
    ;; a hand-built form may still hold.
    (and skip-fn? (seq? form) (contains? '#{fn fn*} (first form))) (f form)
    ;; Sequential containers
    (seq? form) (with-meta (rebuild-seq form (map #(walk-anon-fn-body* skip-fn? f %) form)) (meta form))
    (vector? form) (with-meta (mapv #(walk-anon-fn-body* skip-fn? f %) form) (meta form))
    ;; AST nodes — before map? since defrecords satisfy map?
    (raw? form) (f form)
    (syntax-quote? form) (->CljSyntaxQuote (walk-anon-fn-body* skip-fn? f (:form form)))
    (unquote? form) (->CljUnquote (walk-anon-fn-body* skip-fn? f (:form form)))
    (unquote-splicing? form) (->CljUnquoteSplicing (walk-anon-fn-body* skip-fn? f (:form form)))
    ;; Deferred auto-keyword — an opaque leaf. It is a defrecord, so without
    ;; this clause the generic (map? form) rebuild below flattens `::x` into
    ;; the literal map {:raw "::x"} and every later stage stops recognizing
    ;; it (the printer, walk-rc, and the expander all key off the record
    ;; type). Mirrors meme.tools.clj.stages/walk-rc, which already special-
    ;; cases the same three sentinels ahead of its own map? clause.
    (deferred-auto-keyword? form) (f form)
    ;; Deferred map (a `#?@` splice inside a map / namespaced-map literal).
    ;; Also a defrecord, and unlike the auto-keyword it has an interior that
    ;; can hold `%`, so recurse through :items and rebuild the RECORD — a
    ;; plain-map rebuild would strand the splice unmaterialized.
    (deferred-map? form)
    (with-meta
      (->CljDeferredMap (mapv #(walk-anon-fn-body* skip-fn? f %) (:items form))
                        (:qual-ns form))
      (meta form))
    ;; Reader conditionals are containers, not leaves. Clojure's `#()` reader
    ;; reads every feature/form pair — selected or not — so a `%` in ANY
    ;; branch registers an arg and widens the arity. Treating `#?` as a leaf
    ;; (JVM: the native type matches no clause above and falls through to
    ;; :else) silently under-counts params; on ClojureScript the polyfill is
    ;; a defrecord, so this clause must also precede (map? form).
    (clj-reader-conditional? form)
    (make-reader-conditional
      (apply list (map #(walk-anon-fn-body* skip-fn? f %) (rc-form form)))
      (rc-splicing? form))
    ;; A user record — below every sentinel above, above the generic map
    ;; rebuild below, which would flatten it. Clojure finds and substitutes a
    ;; `%` inside a record literal and keeps the record:
    ;; `#(identity #user.R{:a %})` reads as `(fn* [p1#] (identity #user.R{:a p1#}))`.
    (record? form) (rebuild-record form
                                   #(walk-anon-fn-body* skip-fn? f %)
                                   #(walk-anon-fn-body* skip-fn? f %)
                                   (select-keys (meta form) [:line :col]))
    ;; Maps and sets
    (map? form) (with-meta
                  (into {} (map (fn [[k v]] [(walk-anon-fn-body* skip-fn? f k) (walk-anon-fn-body* skip-fn? f v)]) form))
                  (meta form))
    (set? form) (with-meta
                  (into #{} (map #(walk-anon-fn-body* skip-fn? f %)) form)
                  (meta form))
    ;; Tagged literals. Portable keyword access (:tag / :form) instead of host
    ;; .-tag / .-form field interop, which throws under Babashka's GraalVM image.
    ;; Unguarded (no #?(:clj ...)) so CLJS also walks the literal's interior —
    ;; the old :clj-only gate silently skipped nested %-params on ClojureScript.
    (tagged-literal? form)
    (tagged-literal (:tag form) (walk-anon-fn-body* skip-fn? f (:form form)))
    ;; Leaf
    :else (f form)))

(defn walk-anon-fn-body
  "Generic walker over anonymous function body forms. Skips nested (fn ...) bodies.
   Handles AST node types (raw, syntax-quote, unquote, unquote-splicing), maps,
   sets, tagged literals, seqs, and vectors.

   `f` is called on every non-container form and returns the walked result.
   For containers, the walker recurses and rebuilds the structure.
   Use this to avoid duplicating the form-type dispatch across multiple walkers."
  [f form]
  (walk-anon-fn-body* true f form))

(defn walk-anon-fn-body-deep
  "Like walk-anon-fn-body but does NOT treat a nested (fn ...) as a boundary —
   seqs always recurse. Written for the form-level #() lowering: nested #() is already
   rejected, so any (fn ...) inside an #() body is a USER fn whose % belongs to
   the enclosing #() (Clojure's #() scoping), matching the AST tier. Keep this
   distinct from walk-anon-fn-body, which the printer's restore/arity paths rely
   on to skip nested (fn ...)."
  [f form]
  (walk-anon-fn-body* false f form))

(defn find-percent-params
  "Walk form collecting % param types. Skips nested (fn ...) bodies."
  [form]
  (let [result (volatile! #{})]
    (walk-anon-fn-body
     (fn [f]
       (when-let [p (percent-param-type f)] (vswap! result conj p))
       f)
     form)
    @result))

(defn find-percent-params-deep
  "Like find-percent-params but recurses into nested (fn ...) bodies — collects
   every %/%N/%& anywhere in the body, matching Clojure's #() reader."
  [form]
  (let [result (volatile! #{})]
    (walk-anon-fn-body-deep
     (fn [f]
       (when-let [p (percent-param-type f)] (vswap! result conj p))
       f)
     form)
    @result))

(defn find-invalid-percent-symbols
  "Walk form finding first symbol that looks like a % param but isn't valid.
   RT3-F13: %-1, %foo, etc. Returns first found or nil."
  [form]
  (let [found (volatile! nil)]
    (walk-anon-fn-body
     (fn [f]
       (when (and (nil? @found) (invalid-percent-symbol? f))
         (vreset! found f))
       f)
     form)
    @found))

(defn find-invalid-percent-symbols-deep
  "Like find-invalid-percent-symbols but recurses into nested (fn ...) bodies."
  [form]
  (let [found (volatile! nil)]
    (walk-anon-fn-body-deep
     (fn [f]
       (when (and (nil? @found) (invalid-percent-symbol? f))
         (vreset! found f))
       f)
     form)
    @found))

(defn- rename-bare-percent
  "Rename a bare `%` symbol to `%1`, carrying its metadata across.

   `(symbol \"%1\")` alone drops the metadata, so `#(.length ^String %)`
   loses its type hint and reflects while the `%1` spelling — which never
   reaches this rename — does not. The AST tier has never had the bug: it
   renames in place with `(assoc node :name \"%1\")`, which keeps the
   enclosing CljMeta chain.

   Namespace-guarded, like `percent-param-type` and `invalid-percent-symbol?`.
   Without it `#(identity user/%)` renamed the QUALIFIED symbol to `%1` and the
   function grew a parameter — the same defect as those two predicates, at the
   one site that rewrites rather than classifies. The AST twin
   (`normalize-bare-percent-ast`) has always carried the guard, which is why
   only the CST/eval path diverged once the predicates were fixed."
  [f]
  (if (and (symbol? f) (= "%" (name f)) (nil? (namespace f)))
    (with-meta (symbol "%1") (meta f))
    f))

(defn normalize-bare-percent
  "Replace bare % with %1 in form, preserving each symbol's metadata.
   Skips nested (fn ...) bodies."
  [form]
  (walk-anon-fn-body rename-bare-percent form))

(defn normalize-bare-percent-deep
  "Like normalize-bare-percent but recurses into nested (fn ...) bodies."
  [form]
  (walk-anon-fn-body-deep rename-bare-percent form))

(defn build-anon-fn-params
  "Build [%1 %2 ...] or [%1 & %&] param vector from collected param types."
  [param-set]
  (let [has-bare? (contains? param-set :bare)
        has-rest? (contains? param-set :rest)
        nums (filter number? param-set)
        max-n (if (seq nums) (apply max nums) (if has-bare? 1 0))]
    (cond-> (mapv #(symbol (str "%" %)) (range 1 (inc max-n)))
      has-rest? (into ['& (symbol "%&")]))))
