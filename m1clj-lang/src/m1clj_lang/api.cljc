(ns m1clj-lang.api
  "m1clj lang composition: lossless pipeline with Pratt parser and AST tier.

   Pipeline: source → parser → cst→ast → ast→form
   The parser produces a lossless CST; cst→ast lifts it into the Clj* AST
   tier (position, trivia, and notation as fields); ast→form lowers AST
   to plain Clojure values for eval. Tooling consumers stop at the AST."
  (:require [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.parser :as parser]
            [m1clj-lang.grammar :as grammar]
            [m1clj-lang.form-shape :as form-shape]
            [m1clj-lang.formatter.flat :as fmt-flat]
            [m1clj-lang.formatter.canon :as fmt-canon]
            [meme.tools.clj.expander :as expander]
            #?(:clj [meme.registry :as registry])))

;; ---------------------------------------------------------------------------
;; Lang API — delegates to composable stages
;; ---------------------------------------------------------------------------

(defn- guard-deprecated-opts!
  "Reject opts that were valid in pre-AST stages but no longer apply.
  Mirrors the guard previously living in `meme.tools.clj.stages/step-read`."
  [opts]
  (when (and (contains? opts :read-cond)
             ;; Clojure's reader option, with Clojure's meaning, in the one
             ;; mode that selects a branch (D-10).
             (not (and (= :eval (:mode opts)) (= :allow (:read-cond opts)))))
    (throw (ex-info
             (str "The :read-cond option is supported only as "
                  "{:mode :eval :read-cond :allow}. The m1clj reader preserves "
                  "reader conditionals as CljReaderConditional records "
                  "unless asked for the forms eval takes: pass {:mode :eval "
                  ":read-cond :allow} (and :features, a set, for another "
                  "platform), or use m1clj-lang.run/run-string / run-file.")
             {:type    :m1clj/deprecated-opt
              :opt     :read-cond
              :value   (:read-cond opts)}))))

(defn m1clj->ast
  "Read m1clj source string. Returns a `CljRoot` AST node whose `:children`
  vec contains one AST node per top-level form.

  The AST tier captures position, leading/close trivia, and notation
  (sugar form, namespace prefix, raw spelling) as record fields rather
  than metadata — survives any walker, even ones that don't know about
  m1clj's metadata vocabulary. See `meme.tools.clj.ast.nodes` for the
  25 node types.

  Tooling that needs round-trip fidelity, scoped refactoring, or
  position-attributed warnings should consume the AST directly.
  Callers that just want eval-ready Clojure forms should use
  `m1clj->forms`, which composes lowering on top.

  opts keys:
    :resolve-keyword  — fn applied at lowering for `::kw`; not used at
                        AST build time (the AST captures source structure)
    :grammar          — custom Pratt grammar spec (advanced)"
  ([s] (m1clj->ast s nil))
  ([s opts]
   {:pre [(string? s)]}
   (guard-deprecated-opts! opts)
   (let [cst (parser/parse s (or (:grammar opts) grammar/grammar))]
     (ast-build/cst->ast cst opts))))

(defn m1clj->forms
  "Read m1clj source string. Returns a vector of Clojure forms.
   Composes `m1clj->ast` followed by AST → form lowering.

   By default these are TOOLING forms: reader conditionals (`#?`, `#?@`) are
   `CljReaderConditional` records, a syntax-quote is a record, and a number
   written in a notation keeps it. Pass `:mode :eval` for the forms `eval`
   takes — the branch for the host's features selected, syntax-quotes
   expanded, no records — which is what `run-string` / `run-file` read.
   A reader conditional is then refused, as `read` refuses one, unless
   `:read-cond :allow` is passed too. Any other `:read-cond` throws
   `:m1clj/deprecated-opt`.

   opts keys:
     :mode             — :tooling (default) or :eval
     :read-cond        — with :mode :eval, :allow reads `#?` / `#?@`
     :features         — with :mode :eval, the set of features to select
                         for. Default: the host's (`#{:bb :clj}` on Babashka)
     :resolve-keyword  — fn to resolve auto-resolve keywords (::kw)
     :resolve-symbol   — fn to resolve symbols in syntax-quote expansion
     :grammar          — custom Pratt grammar spec (advanced)"
  ([s] (m1clj->forms s nil))
  ([s opts]
   {:pre [(string? s)]}
   (ast-lower/ast->forms (m1clj->ast s opts) opts)))

(defn read-m1clj
  "Read one m1clj form of `s`, from offset `pos`, as `clojure.core/read` reads
   one from a stream. Returns `[form end]`, `end` the offset just past the
   form, or nil when only trivia and discards are left. A node that reads
   as no form (a `#?` with no branch for the features, in `:mode :eval`) is
   read past. opts are `m1clj->forms`'s.

   Host-neutral. It is the shape Jolt's raw reader macros take, `(fn [src
   i] [form end])` (doc/jolt-plan-2026-12-11.md, J3, J4)."
  ([s pos] (read-m1clj s pos nil))
  ([s pos opts]
   (guard-deprecated-opts! opts)
   (clj-parser/read-one s pos (assoc opts :grammar (or (:grammar opts) grammar/grammar)))))

(defn forms->m1clj
  "Print Clojure forms as m1clj source string (single-line per form).
   Takes a SEQUENCE of forms (vector or seq), not a single form."
  [forms]
  {:pre [(sequential? forms)]}
  (fmt-flat/format-forms forms))

(declare ^:private format-by-style)

(defn format-m1clj-forms
  "Format Clojure forms as canonical m1clj source string (multi-line, indented).

   opts keys:
     :width  — target line width (int, default 80)
     :style  — as `format-m1clj` takes it: \"canon\" or unset, \"flat\",
               \"clj\", or a style map for canon"
  ([forms] (format-m1clj-forms forms nil))
  ([forms opts]
   {:pre [(sequential? forms)]}
   (format-by-style forms opts)))

(defn forms->clj
  "Print Clojure forms as Clojure source string. Plain forms carry no
  notation, so this path is lossy: `(quote x)` prints as `(quote x)` (not
  `'x`), and `@x`, `#'x`, `#()`, set source order, and namespaced-map
  prefixes are all lost. For lossless / sugar-preserving m1clj→clj, use
  `m1clj->clj`, which goes through the AST tier."
  [forms]
  (fmt-flat/format-clj (expander/expand-forms forms {:print-only true})))

(declare ^:private ast-root->children-with-trailing)

(defn m1clj->clj
  "Convert m1clj source to Clojure source string (lossless via AST).

   Reader conditionals are preserved as `#?(...)` rather than evaluated for
   the current platform — faithful for `.cljc` conversion. For the eval-time
   value, use `run-string` instead.

   opts: same as `m1clj->ast` (`:resolve-keyword`, `:grammar`)."
  ([meme-src] (m1clj->clj meme-src nil))
  ([meme-src opts]
   {:pre [(string? meme-src)]}
   (let [ast (m1clj->ast meme-src opts)
         children (ast-root->children-with-trailing ast)]
     (fmt-flat/format-clj children))))

(defn clj->ast
  "Read Clojure source string. Returns a `CljRoot` AST node whose
  `:children` vec contains one AST node per top-level form.

  Uses the native Clojure parser — works on JVM, Babashka, and
  ClojureScript without depending on host `read-string`. Reader
  conditionals (`#?`, `#?@`) are preserved as `CljReaderCond` AST
  records.

  See `m1clj->ast` for the AST shape; both routines produce the same
  `Clj*` node taxonomy. The only difference is which parser surface
  read the source.

  opts keys:
    :resolve-keyword  — fn applied at lowering for `::kw`
    :grammar          — alternate Pratt grammar spec (advanced)"
  ([clj-src] (clj->ast clj-src nil))
  ([clj-src opts]
   {:pre [(string? clj-src)]}
   (clj-parser/clj->ast clj-src opts)))

(defn clj->forms
  "Read Clojure source string, return a vector of plain Clojure forms.

  Composes `clj->ast` followed by AST → form lowering. Cross-platform —
  no longer depends on `clojure.core/read-string`. Reader conditionals
  are returned as `CljReaderConditional` records; pass `:mode :eval` for
  the forms `eval` takes, with a branch selected (see `m1clj->forms`).

  opts keys:
    :resolve-keyword  — fn to resolve auto-resolve keywords (`::kw`)
    :grammar          — alternate Pratt grammar spec"
  ([clj-src] (clj->forms clj-src nil))
  ([clj-src opts]
   {:pre [(string? clj-src)]}
   (clj-parser/clj->forms clj-src opts)))

(defn clj->m1clj
  "Convert Clojure source to m1clj source string (lossless via AST).

  Routes through the AST tier and the printer's default `:m1clj` mode
  — comments, namespaced-map prefixes, set source order, multi-tier
  metadata, and bare `%` notation all survive the conversion. Reader
  conditionals are preserved as `#?(...)` rather than evaluated.

  opts: same as `clj->ast` (`:resolve-keyword`, `:grammar`)."
  ([clj-src] (clj->m1clj clj-src nil))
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
  the formatter's join-with-trailing-comments expects from
  `ast.lower/ast->forms`."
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

(defn format-m1clj
  "Format m1clj source text. Reads source, formats via canonical formatter.
  Source-driven path goes through AST without intermediate lowering — the
  printer dispatches on AST nodes directly, preserving notation that
  forms-with-metadata would have collapsed."
  [source opts]
  (let [ast (m1clj->ast source opts)
        children (ast-root->children-with-trailing ast)]
    (if (empty? children)
      ;; Nothing but trivia — comments, discards, a shebang, a BOM — so
      ;; nothing to format: the text comes back as written.
      source
      (format-by-style children opts))))

(defn ^:no-doc to-clj
  "CLI-dispatch adapter: m1clj source → Clojure text, laid out by canon at
   `:width` (default 80). With `:style \"flat\"` each top-level form is one
   line, as `m1clj->clj` writes it. Library callers should use
   `m1clj->clj`; both are lossless."
  ([source] (to-clj source nil))
  ([source opts]
   (if (= "flat" (:style opts))
     (m1clj->clj source opts)
     (fmt-canon/format-forms (ast-root->children-with-trailing (m1clj->ast source opts))
                             (assoc (canon-opts opts ["canon" "flat"]) :mode :clj)))))

#?(:clj
   (defn ^:no-doc to-m1clj
     "CLI-dispatch adapter: Clojure source → m1clj, laid out by canon at
      `:width` (default 80). With `:style \"flat\"` each top-level form is
      one line, as `clj->m1clj` writes it. JVM only. Library callers should
      use `clj->m1clj`; both are lossless."
     ([source] (to-m1clj source nil))
     ([source opts]
      (if (= "flat" (:style opts))
        (clj->m1clj source opts)
        (fmt-canon/format-forms (ast-root->children-with-trailing (clj->ast source opts))
                                (canon-opts opts ["canon" "flat"]))))))

;; ---------------------------------------------------------------------------
;; Entry points, resolved late
;;
;; The `api → run/repl` edge is INVERTED (F16): `m1clj-lang.run` and
;; `m1clj-lang.repl` require THIS namespace, so an embedder who requires only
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
;; than its value, so `with-redefs` on `m1clj-lang.run/run-string` still takes
;; effect through the lang map.
;;
;; Sovereignty: this shape is duplicated in the other M-expression guest on
;; purpose. Do not lift it into `meme.registry` — see the Direction note in
;; the root CLAUDE.md.
;; ---------------------------------------------------------------------------

#?(:clj (defn- run-string-var [] (requiring-resolve 'm1clj-lang.run/run-string)))

#?(:clj (defn- repl-start-var [] (requiring-resolve 'm1clj-lang.repl/start)))

(def lang-map
  "Command map for the m1clj lang.
   :form-shape is the lang-owned semantic vocabulary — tools (formatter,
   future LSP/lint) consume it to know how this lang decomposes its
   special forms."
  ;; .m1clj is the primary extension. .meme / .memec / .memej / .memejs are
  ;; soft-deprecated for one release: still recognized so existing files load,
  ;; but emit a one-time warning per process. Removal is planned in the next
  ;; major. See `meme.tools.clj.run` for the warning hook.
  {:extension ".m1clj"
   :extensions [".m1cljc" ".m1cljj" ".m1cljs"
                ".meme" ".memec" ".memej" ".memejs"]
   ;; Everything else compiles to .clj.
   :host-extensions {".m1cljc" ".cljc" ".m1cljs" ".cljs"
                     ".memec" ".cljc" ".memejs" ".cljs"}
   :format     format-m1clj
   :to-clj     to-clj
   :form-shape form-shape/registry
   #?@(:clj [:to-m1clj to-m1clj
              :run     (fn [source opts] ((run-string-var) source opts))
              :repl    (fn [opts] ((repl-start-var) opts))])})

;; Self-register as a built-in when this ns is loaded on JVM/Babashka.
;; The registry imports no langs; langs register themselves — this keeps
;; the registry pure infrastructure and avoids the old circular dep.
#?(:clj (registry/register-builtin! :m1clj lang-map))

;; Install m1clj's string handler for :run — a string value is the path of a
;; prelude that runs before user source, both read by the lang the prelude's
;; extension names. Keeps this convention inside the lang's own namespace
;; rather than hardcoded in the registry.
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
