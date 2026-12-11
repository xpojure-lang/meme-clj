(ns m2clj-lang.api
  "m2clj lang composition: lossless pipeline with Pratt parser and AST tier.

   m2clj is m1clj plus one rule: parens with no adjacency to a head are
   list literals (lower to (quote ...)) instead of parse errors. Calls
   still require adjacency, so call vs data is structural at the reader
   layer — visible without resolving symbols or knowing macro context.

   Pipeline: source → parser → cst→ast → ast→form
   The parser produces a lossless CST; cst→ast lifts it into the Clj* AST
   tier (position, trivia, and notation as fields); ast→form lowers AST
   to plain Clojure values for eval. Tooling consumers stop at the AST."
  (:require [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.parser :as parser]
            [m2clj-lang.grammar :as grammar]
            [m2clj-lang.form-shape :as form-shape]
            [m2clj-lang.formatter.flat :as fmt-flat]
            [m2clj-lang.formatter.canon :as fmt-canon]
            [meme.tools.clj.expander :as expander]
            #?(:clj [meme.registry :as registry])))

;; ---------------------------------------------------------------------------
;; Lang API — delegates to composable stages
;; ---------------------------------------------------------------------------

(defn- guard-deprecated-opts!
  "Reject opts that were valid in pre-AST stages but no longer apply."
  [opts]
  (when (and (contains? opts :read-cond)
             ;; Clojure's reader option, with Clojure's meaning, in the one
             ;; mode that selects a branch (D-10).
             (not (and (= :eval (:mode opts)) (= :allow (:read-cond opts)))))
    (throw (ex-info
             (str "The :read-cond option is supported only as "
                  "{:mode :eval :read-cond :allow}. The m2clj reader preserves "
                  "reader conditionals as CljReaderConditional records "
                  "unless asked for the forms eval takes: pass {:mode :eval "
                  ":read-cond :allow} (and :features, a set, for another "
                  "platform), or use m2clj-lang.run/run-string / run-file.")
             {:type    :m2clj/deprecated-opt
              :opt     :read-cond
              :value   (:read-cond opts)}))))

(defn m2clj->ast
  "Read m2clj source string. Returns a `CljRoot` AST node whose `:children`
  vec contains one AST node per top-level form.

  Bare-paren list literals `(x y z)` lift to `CljQuote{form: CljList,
  notation: :bare}` — semantically equivalent to tick-quoted `'(x y z)`,
  distinguished only by source notation.

  Tooling that needs round-trip fidelity, scoped refactoring, or
  position-attributed warnings should consume the AST directly.
  Callers that just want eval-ready Clojure forms should use
  `m2clj->forms`, which composes lowering on top.

  opts keys:
    :resolve-keyword  — fn applied at lowering for `::kw`; not used at
                        AST build time
    :grammar          — custom Pratt grammar spec (advanced)"
  ([s] (m2clj->ast s nil))
  ([s opts]
   {:pre [(string? s)]}
   (guard-deprecated-opts! opts)
   (let [cst (parser/parse s (or (:grammar opts) grammar/grammar))]
     (ast-build/cst->ast cst opts))))

(defn m2clj->forms
  "Read m2clj source string. Returns a vector of Clojure forms.
   Composes `m2clj->ast` followed by AST → form lowering.

   By default these are TOOLING forms: reader conditionals (`#?`, `#?@`) are
   `CljReaderConditional` records, a syntax-quote is a record, and a number
   written in a notation keeps it. Pass `:mode :eval` for the forms `eval`
   takes — the branch for the host's features selected, syntax-quotes
   expanded, no records — which is what `run-string` / `run-file` read.
   A reader conditional is then refused, as `read` refuses one, unless
   `:read-cond :allow` is passed too.

   opts keys:
     :mode             — :tooling (default) or :eval
     :read-cond        — with :mode :eval, :allow reads `#?` / `#?@`
     :features         — with :mode :eval, the set of features to select
                         for. Default: the host's (`#{:bb :clj}` on Babashka)
     :resolve-keyword  — fn to resolve auto-resolve keywords (::kw)
     :resolve-symbol   — fn to resolve symbols in syntax-quote expansion
     :grammar          — custom Pratt grammar spec (advanced)"
  ([s] (m2clj->forms s nil))
  ([s opts]
   {:pre [(string? s)]}
   (ast-lower/ast->forms (m2clj->ast s opts) opts)))

(defn read-m2clj
  "Read one m2clj form of `s`, from offset `pos`, as `clojure.core/read` reads
   one from a stream. Returns `[form end]`, `end` the offset just past the
   form, or nil when only trivia and discards are left. A node that reads
   as no form (a `#?` with no branch for the features, in `:mode :eval`) is
   read past. opts are `m2clj->forms`'s.

   Host-neutral. It is the shape Jolt's raw reader macros take, `(fn [src
   i] [form end])` (doc/jolt-plan-2026-12-11.md, J3, J4)."
  ([s pos] (read-m2clj s pos nil))
  ([s pos opts]
   (guard-deprecated-opts! opts)
   (clj-parser/read-one s pos (assoc opts :grammar (or (:grammar opts) grammar/grammar)))))

(defn forms->m2clj
  "Print Clojure forms as m2clj source string (single-line per form).
   Takes a SEQUENCE of forms (vector or seq), not a single form.

   Quoted lists `(quote (x y z))` render as bare-paren `(x y z)`; quoted
   symbols/keywords/numbers render as `'x`; quoted empty list renders as
   `'()`."
  [forms]
  {:pre [(sequential? forms)]}
  (fmt-flat/format-forms forms))

(declare ^:private format-by-style)

(defn format-m2clj-forms
  "Format Clojure forms as canonical m2clj source string (multi-line, indented).

   opts keys:
     :width  — target line width (int, default 80)
     :style  — as `format-m2clj` takes it: \"canon\" or unset, \"flat\",
               \"clj\", or a style map for canon"
  ([forms] (format-m2clj-forms forms nil))
  ([forms opts]
   {:pre [(sequential? forms)]}
   (format-by-style forms opts)))

(defn forms->clj
  "Print Clojure forms as Clojure source string. Plain forms carry no
  notation — sugar collapses (`(quote x)` renders as `'x` because
  that is canonical Clojure), but `@x`, `#'x`, `#()`, set source order,
  and namespaced-map prefixes are all lost. For lossless m2clj→clj, use
  `m2clj->clj` which goes through the AST tier."
  [forms]
  (fmt-flat/format-clj (expander/expand-forms forms {:print-only true})))

(declare ^:private ast-root->children-with-trailing)

(defn m2clj->clj
  "Convert m2clj source to Clojure source string (lossless via AST).

   Reader conditionals are preserved as `#?(...)` rather than evaluated for
   the current platform — faithful for `.cljc` conversion. For the eval-time
   value, use `run-string` instead.

   opts: same as `m2clj->ast` (`:resolve-keyword`, `:grammar`)."
  ([m2clj-src] (m2clj->clj m2clj-src nil))
  ([m2clj-src opts]
   {:pre [(string? m2clj-src)]}
   (let [ast (m2clj->ast m2clj-src opts)
         children (ast-root->children-with-trailing ast)]
     (fmt-flat/format-clj children))))

(defn clj->ast
  "Read Clojure source string. Returns a `CljRoot` AST node.

  Uses the native Clojure parser — works on JVM, Babashka, and
  ClojureScript without depending on host `read-string`.

  opts keys:
    :resolve-keyword  — fn applied at lowering for `::kw`
    :grammar          — alternate Pratt grammar spec (advanced)"
  ([clj-src] (clj->ast clj-src nil))
  ([clj-src opts]
   {:pre [(string? clj-src)]}
   (clj-parser/clj->ast clj-src opts)))

(defn clj->forms
  "Read Clojure source string, return a vector of plain Clojure forms.
   Composes `clj->ast` followed by AST → form lowering.

   opts keys:
     :resolve-keyword  — fn to resolve auto-resolve keywords (`::kw`)
     :grammar          — alternate Pratt grammar spec"
  ([clj-src] (clj->forms clj-src nil))
  ([clj-src opts]
   {:pre [(string? clj-src)]}
   (clj-parser/clj->forms clj-src opts)))

(defn clj->m2clj
  "Convert Clojure source to m2clj source string (lossless via AST).

  Routes through the AST tier and the printer's default `:m2clj` mode —
  comments, namespaced-map prefixes, set source order, multi-tier
  metadata, and bare `%` notation all survive the conversion. Quoted
  list literals `'(x y z)` become m2clj's bare-paren `(x y z)`. Reader
  conditionals are preserved as `#?(...)` rather than evaluated.

  opts: same as `clj->ast` (`:resolve-keyword`, `:grammar`)."
  ([clj-src] (clj->m2clj clj-src nil))
  ([clj-src opts]
   {:pre [(string? clj-src)]}
   (let [ast (clj->ast clj-src opts)
         children (ast-root->children-with-trailing ast)]
     (fmt-flat/format-forms children))))

;; ---------------------------------------------------------------------------
;; Lang commands (for CLI dispatch)
;; ---------------------------------------------------------------------------

(defn- ^:no-doc ast-root->children-with-trailing
  "Bridge: extract CljRoot's children as a vec, with its :trailing-trivia
  threaded as `:trailing-ws` metadata on the vec — matching the shape
  the formatter's join-with-trailing-comments expects."
  [root]
  (let [children (vec (:children root))
        trailing (seq (:trailing-trivia root))]
    (if trailing
      (with-meta children
        ;; The entries too: a discard after the last form has no raw text
        ;; of its own, so the string alone would lose it.
        {:trailing-ws (apply str (keep :raw trailing))
         :trailing-trivia (vec trailing)})
      children)))

(defn- canon-opts
  "`opts` as canon takes them. To canon `:style` is a style map; to the CLI
   it is a style's name, and `\"canon\"` names canon itself. Handed on, the
   name replaced canon's style map, and canon then kept no slot on the head
   line; so did a `:style nil` that was present, since canon reads
   `(:style opts style)`. A style map is canon's; nil and `\"canon\"` are
   canon's own. Anything else is refused, with `names`, the style names the
   entry point takes."
  [opts names]
  (let [s (:style opts)]
    (cond (map? s)                   opts
          (or (nil? s) (= "canon" s)) (dissoc opts :style)
          :else (throw (ex-info (str "Unknown :style " (pr-str s) " — expected "
                                     (apply str (interpose ", " (map pr-str names)))
                                     " or a style map")
                                {:style s})))))

(defn- format-by-style
  "Lay `children` — AST nodes or forms — out by `opts`'s `:style`:
   `\"flat\"`, one line per form; `\"clj\"`, Clojure, which is canon in
   its `:clj` mode, so `:width` holds; otherwise canon (`canon-opts`)."
  [children opts]
  (case (:style opts)
    "flat" (fmt-flat/format-forms children)
    "clj"  (fmt-canon/format-forms children (assoc (dissoc opts :style) :mode :clj))
    (fmt-canon/format-forms children (canon-opts opts ["canon" "flat" "clj"]))))

(defn format-m2clj
  "Format m2clj source text. Reads source, formats via canonical formatter.
  Source-driven path goes through AST without intermediate lowering — the
  printer dispatches on AST nodes directly, preserving notation that
  forms-with-metadata would have collapsed."
  [source opts]
  (let [ast (m2clj->ast source opts)
        children (ast-root->children-with-trailing ast)]
    (if (empty? children)
      ;; Nothing but trivia — comments, discards, a shebang, a BOM — so
      ;; nothing to format: the text comes back as written.
      source
      (format-by-style children opts))))

(defn ^:no-doc to-clj
  "CLI-dispatch adapter: m2clj source → Clojure text, laid out by canon at
   `:width` (default 80). With `:style \"flat\"` each top-level form is one
   line, as `m2clj->clj` writes it. Library callers should use
   `m2clj->clj`; both are lossless."
  ([source] (to-clj source nil))
  ([source opts]
   (if (= "flat" (:style opts))
     (m2clj->clj source opts)
     (fmt-canon/format-forms (ast-root->children-with-trailing (m2clj->ast source opts))
                             (assoc (canon-opts opts ["canon" "flat"]) :mode :clj)))))

#?(:clj
   (defn ^:no-doc to-m2clj
     "CLI-dispatch adapter: Clojure source → m2clj, laid out by canon at
      `:width` (default 80). With `:style \"flat\"` each top-level form is
      one line, as `clj->m2clj` writes it. JVM only. Library callers should
      use `clj->m2clj`; both are lossless."
     ([source] (to-m2clj source nil))
     ([source opts]
      (if (= "flat" (:style opts))
        (clj->m2clj source opts)
        (fmt-canon/format-forms (ast-root->children-with-trailing (clj->ast source opts))
                                (canon-opts opts ["canon" "flat"]))))))

;; ---------------------------------------------------------------------------
;; Entry points, resolved late
;;
;; The `api → run/repl` edge is INVERTED (F16): `m2clj-lang.run` and
;; `m2clj-lang.repl` require THIS namespace, so an embedder who requires only
;; an entry point still gets the lang registered. That matters because
;; `meme.loader` is registry-driven — with an empty registry it installs and
;; then matches no extension, so `require` of a guest namespace fails while the
;; README promises it works.
;;
;; Resolving at call time is what breaks the cycle the inversion creates, and
;; it is done on every call. A `delay` here deadlocked: realising it held
;; the delay's lock while `requiring-resolve` waited for `RT/REQUIRE_LOCK`, and
;; a thread already holding that lock — inside `requiring-resolve` of a native
;; namespace that requires a guest one — then waited for the delay.
;; `requiring-resolve` takes the lock only while the namespace is not loaded,
;; so there is one lock, taken in the host's order. It yields the VAR rather
;; than its value, so `with-redefs` on `m2clj-lang.run/run-string` still takes
;; effect through the lang map.
;;
;; Sovereignty: this shape is duplicated in the other M-expression guest on
;; purpose. Do not lift it into `meme.registry` — see the Direction note in
;; the root CLAUDE.md.
;; ---------------------------------------------------------------------------

#?(:clj (defn- run-string-var [] (requiring-resolve 'm2clj-lang.run/run-string)))

#?(:clj (defn- repl-start-var [] (requiring-resolve 'm2clj-lang.repl/start)))

(def lang-map
  "Command map for the m2clj lang.
   :form-shape is the lang-owned semantic vocabulary — tools (formatter,
   future LSP/lint) consume it to know how this lang decomposes its
   special forms."
  {:extension  ".m2clj"
   :extensions [".m2cljc" ".m2cljj" ".m2cljs"]
   ;; Everything else compiles to .clj.
   :host-extensions {".m2cljc" ".cljc" ".m2cljs" ".cljs"}
   :format     format-m2clj
   :to-clj     to-clj
   :form-shape form-shape/registry
   #?@(:clj [:to-m2clj to-m2clj
              :run     (fn [source opts] ((run-string-var) source opts))
              :repl    (fn [opts] ((repl-start-var) opts))])})

;; Self-register as a built-in when this ns is loaded on JVM/Babashka.
#?(:clj (registry/register-builtin! :m2clj lang-map))

;; Install m2clj's string handler for :run — mirrors m1clj's convention:
;; a string value is the path of a prelude that runs before user source, both
;; read by the lang the prelude's extension names. register-string-handler!
;; is first-wins, so when m1clj loads first this is a no-op; the call is kept
;; so m2clj is self-sufficient when loaded standalone.
#?(:clj
   (registry/register-string-handler! :run
     (fn [prelude-path]
       ;; The prelude, and the source run after it, are read by the lang the
       ;; prelude's extension names. The handler is global and the first
       ;; guest to load installs it, so running both through this guest read
       ;; an m2clj prelude as m1clj whenever m1clj loaded first.
       (let [[lang-name l] (registry/resolve-by-extension (str prelude-path))
             run-fn (:run l)]
         (when-not run-fn
           ;; A prelude in the extension of the lang it defines is one no
           ;; lang claims: that lang is registered after its prelude is
           ;; resolved. The refusal says which extensions a prelude may have.
           (throw (ex-info (str "Cannot run the prelude " prelude-path
                                (if lang-name
                                  (str ": lang " (pr-str lang-name) " has no :run")
                                  ": no lang claims its extension")
                                ". A prelude is read by a lang already registered,"
                                " the one its extension names: "
                                (apply str (interpose ", " (sort (distinct (map first (registry/registered-extensions)))))))
                           {:prelude prelude-path :lang lang-name})))
         (fn [source opts]
           ;; The prelude is a file of its own: its vars name it, not the
           ;; source it is run before — and whether a reader conditional is
           ;; read in it is decided by ITS name, not the script's (P7-R6).
           (let [f (java.io.File. (str prelude-path))]
             (run-fn (slurp prelude-path)
                     (assoc (dissoc opts :prelude :lang :read-cond)
                            :file (.getAbsolutePath f)
                            :source-name (.getName f))))
           (run-fn source opts))))))
