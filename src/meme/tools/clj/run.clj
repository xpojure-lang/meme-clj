(ns meme.tools.clj.run
  "Clojure-surface eval pipeline. Wires commons stages and syntax-quote
   resolution into the generic run infrastructure. A BOM and a shebang line
   are trivia to the reader, so nothing is stripped before parsing.

   Grammar-agnostic — callers must pass `:grammar` in opts. Each language
   provides a thin wrapper that injects its grammar and delegates here.

   Installs `meme.loader` by default so that `require` and `load-file`
   of `.m1clj` namespaces work from within the evaluated code. Callers
   embedding meme in a host that owns its own `clojure.core/load`
   interception can pass `:install-loader? false` to skip.

   Extension-based lang dispatch (running `.implj` or other sibling-lang
   files) is opt-in via `:resolve-lang-for-path` — programmatic callers
   that pass a real `.m1clj` path don't need it; the CLI wires it.
   JVM/Babashka only."
  (:require [clojure.string :as str]
            [meme.tools.run :as run]
            [meme.loader :as loader]
            [meme.tools.clj.stages :as stages]
            [meme.tools.parser :as pratt]))

;; ---------------------------------------------------------------------------
;; Syntax-quote symbol resolution (Clojure's SyntaxQuoteReader)
;; ---------------------------------------------------------------------------

(def ^:private sq-special-forms
  "Clojure compiler special forms — must stay unqualified in syntax-quote."
  #{'def 'if 'do 'let* 'fn* 'loop* 'try 'catch 'finally 'recur
    'quote 'var 'throw 'new 'set! 'monitor-enter 'monitor-exit
    'deftype* 'reify* 'letfn* 'case* 'clojure.core/import* '& '.})

(defn default-resolve-symbol
  "Resolve a symbol for syntax-quote, matching Clojure's SyntaxQuoteReader.

  Cases (in order):
    `.method`        →  passthrough (interop call)
    `Foo.`           →  `pkg.Foo.`     (constructor — resolve class, keep dot)
    `Class/member`   →  `pkg.Class/member` (static call — resolve namespace
                                            as class)
    `alias/var`      →  `full.ns/var`  (namespace alias → aliased ns name)
    `ns/var`         →  passthrough    (already fully-qualified, not an alias)
    special form    →  passthrough    (compiler primitives)
    `name`           →  resolve via `*ns*`'s mappings (var → defining ns,
                       class → fully-qualified, otherwise current ns)"
  [sym]
  (let [n (name sym)
        ns-str (namespace sym)
        ctor? (and (> (count n) 1)
                   (str/ends-with? n ".")
                   (not= n "."))]
    (cond
      (str/starts-with? n ".") sym

      ctor?
      (let [base (subs n 0 (dec (count n)))
            base-sym (symbol base)
            resolved (ns-resolve *ns* base-sym)]
        (if (class? resolved)
          (symbol (str (.getName ^Class resolved) "."))
          sym))

      ;; Namespace-prefixed. Resolution order matches SyntaxQuoteReader:
      ;;   1. ns component resolves to a class → Class/member static call,
      ;;      rewrite ns to the fully-qualified class name (class wins, so a
      ;;      name that is both a class and an alias resolves to the class);
      ;;   2. ns component is a namespace alias → rewrite to the aliased ns's
      ;;      full name (applies whether or not `n` names a var there);
      ;;   3. otherwise passthrough (already fully-qualified).
      ns-str
      (let [ns-sym   (symbol ns-str)
            resolved (try (ns-resolve *ns* ns-sym)
                          (catch Exception _ nil))]
        (cond
          (class? resolved)
          (symbol (.getName ^Class resolved) n)

          :else
          (if-let [alias-ns (get (ns-aliases *ns*) ns-sym)]
            (symbol (name (ns-name alias-ns)) n)
            sym)))

      (contains? sq-special-forms sym) sym

      :else
      (if-let [resolved (ns-resolve *ns* sym)]
        (cond
          ;; Name the var that was RESOLVED, not the local spelling that found
          ;; it. `:refer [join] :rename {join combine}` makes `combine` resolve
          ;; to `clojure.string/join`; taking the namespace from the var and the
          ;; name from the symbol produced `clojure.string/combine`, which does
          ;; not exist, and a macro using it failed with "No such var".
          ;; `meta` rather than `.-ns` interop: Var meta carries both :ns and
          ;; :name, is portable, and keeps this file clean of the host-field
          ;; access that host_interop_guard_test polices for Babashka.
          (var? resolved)
          (let [m (meta resolved)]
            (symbol (name (ns-name (:ns m))) (name (:name m))))
          (class? resolved)
          (symbol (.getName ^Class resolved))
          :else sym)
        ;; Unresolved unqualified symbol. Two cases:
        ;;   • Contains a `.` — treat as already-qualified class name
        ;;     (e.g. `cljs.core.async.impl.protocols.Channel`). RS does
        ;;     the same — adding *ns*/ would mis-attribute it.
        ;;   • Otherwise — assume it's a var defined later or in a
        ;;     CLJS-only branch; qualify with *ns*.
        (if (str/includes? n ".")
          sym
          (symbol (name (ns-name *ns*)) n))))))

;; ---------------------------------------------------------------------------
;; Auto-resolve keyword resolution (Clojure's LispReader)
;; ---------------------------------------------------------------------------

(defn default-resolve-keyword
  "Clojure-surface `::kw` resolver, matching `clojure.core/read-string`:

    `::name`        →  `:<current-ns>/name`
    `::alias/name`  →  `:<aliased-ns>/name`
    `::nosuch/name` →  throws `Invalid token: ::nosuch/name`

  The third case is the one worth stating. It used to fall back to
  `(keyword \"nosuch\" \"name\")`, which is lenient where Clojure is strict, and
  the leniency is not symmetric between paths: on a tooling path it produces a
  keyword nobody asked for, but on the EVAL path it would replace a currently
  correct throw with a silently wrong value baked into compiled code. Measured
  against the oracle, Clojure resolves through `ns-aliases` ONLY — a loaded
  namespace with no alias (`::clojure.string/x`) throws too — and it throws
  even for a `::alias/kw` sitting in a reader-conditional branch that is not
  selected. Both of those are parity, not regressions.

  The throw carries no `:incomplete` key, so `meme.tools.repl/input-state`
  classifies it `:invalid` and the REPL re-prompts instead of hanging. The
  `:m1clj/resolver-error` type is what `resolve/resolve-auto-keyword` keys on
  to re-throw with the source location attached and no second message wrapped
  around this one."
  [raw]
  (let [s (subs raw 2)]
    (if-let [idx (str/index-of s "/")]
      (let [alias-str (subs s 0 idx)
            kw-name (subs s (inc idx))
            alias-ns (get (ns-aliases *ns*) (symbol alias-str))]
        (if alias-ns
          (keyword (str alias-ns) kw-name)
          (throw (ex-info (str "Invalid token: " raw)
                          {:type :m1clj/resolver-error
                           :token raw
                           :alias alias-str}))))
      (keyword (str (ns-name *ns*)) s))))

;; ---------------------------------------------------------------------------
;; Pipeline
;; ---------------------------------------------------------------------------

(defn reject-stages-opt!
  "The `:stages {:run-fn …}` escape hatch is gone. It re-exposed the generic
   tier's injection seam one layer up, and its only remaining effect would be
   to restore pre-RC1 batch semantics — i.e. to re-enable F7, F8 and F10 in a
   caller that passed it. Downgrading silently is worse than refusing, and
   documenting the switch would convert an accident into a supported
   configuration owed tests and a deprecation cycle.

   The generic `meme.tools.run` / `meme.tools.repl` injection contract is
   untouched: it is a different, deliberate, `:pre`-enforced seam at the
   language-agnostic tier, and embedders that want their own pipeline should
   use it directly."
  [opts]
  (when (contains? opts :stages)
    (throw (ex-info
             (str "The :stages option is no longer supported. It bypassed the "
                  "incremental read-eval loop and restored batch semantics, in "
                  "which a file's own ns/require/alias are invisible to the "
                  "forms that follow them. Call meme.tools.run/run-string "
                  "directly with :split-units + :prepare-unit (or :run-fn) if "
                  "you need to own the pipeline.")
             {:type  :m1clj/deprecated-opt
              :opt   :stages
              :value (:stages opts)}))))

(defn- default-reader-opts
  "Build reader opts with Clojure-surface defaults (resolve-symbol,
   resolve-keyword).

   `:resolve-keyword` is supplied HERE and nowhere below the `.clj` line:
   `resolve.cljc` defers `::kw` when no resolver is present so a keyword in a
   non-matching reader-conditional branch cannot error on ClojureScript, and
   resolver-less tooling paths keep that deferral. This namespace is JVM and
   Babashka only, so supplying a resolver on the eval path cannot reach the
   CLJS tier."
  [opts]
  (let [base (dissoc opts :eval :prelude)]
    (cond-> base
      (not (:resolve-symbol base))
      (assoc :resolve-symbol default-resolve-symbol)

      (not (:resolve-keyword base))
      (assoc :resolve-keyword default-resolve-keyword))))

(defn split-units
  "Split Clojure-surface source into top-level units — one CST node each.
   Parses the whole source once; a BOM and a shebang line are trivia, so
   every position indexes the text as written.

   Parsing up front is deliberate, not a leftover. Nothing in
   `meme.tools.parser` or either grammar consults `*ns*`, `*data-readers*` or
   the resolver opts — every namespace-sensitive lookup happens at `step-read`
   or later — so splitting is purely syntactic and costs nothing in
   correctness. A resumable form-at-a-time reader would mean a second scanner
   entry point and a new class of position bugs, and would buy nothing this
   loop needs.

   What it does NOT buy is fail-fast on malformed source, and the remediation
   plan is wrong to say it does. Measured: this parser is error-tolerant, so
   the only thing `parse` itself throws is `Maximum nesting depth exceeded`.
   An unclosed delimiter, a bad char literal, an invalid keyword, an
   unterminated regex and a stray `)` all become CST nodes here and raise in
   `step-read` — which now runs per unit, so they fire after the units above
   them have already run their side effects. That is exactly what
   `clojure.core/load` does — measured against it: a source that prints and
   then ends mid-form prints first and throws second, on both sides. The
   ordering change is parity, and it is pinned as such."
  [source opts]
  (let [cst (:cst (stages/step-parse {:source source :opts opts}))]
    ;; The discards written after the last form ride on the root, not on a
    ;; node. Each is a unit of its own, so it is read — `#_do(` at the end of
    ;; the input is unfinished, and `#_{:a 1 :a 2}` an error — and reads to
    ;; no form.
    (into (vec cst) (get (meta cst) pratt/skipped-key))))

(defn read-unit
  "Lower one top-level CST node to forms: read, then materialize reader
   conditionals. Syntax quotes are NOT expanded — that is the caller's step,
   because the REPL harness owns its own `:expand-forms` and would otherwise
   run the expansion twice.

   This is the half that runs INSIDE the eval loop, so `*ns*`, `ns-aliases`
   and `*data-readers*` reflect every unit already evaluated — which is what
   `clojure.core/load` does.

   A unit may yield zero forms (a discard after the last form, a `#?` with no
   matching branch) or several (a top-level `#?@` splice).

   Public, with `split-units` above, because the REPL drives the same two
   operations over a growing input buffer. A second implementation there is
   precisely the twin-path divergence that made the REPL and the file runner
   disagree about when `ns` takes effect."
  [node opts]
  (:forms (-> {:cst [node] :opts opts}
              stages/step-read
              stages/step-evaluate-reader-conditionals)))

(defn- clj-prepare-unit
  "`read-unit`, then syntax-quote expansion — the file runner's whole
   per-unit step, since its generic tier applies `:expand-forms` only to the
   prelude."
  [node opts]
  (stages/expand-syntax-quotes (read-unit node opts) opts))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn- maybe-install-loader! [opts]
  (when-not (false? (:install-loader? opts)) (loader/install!)))

(defn- generic-opts
  "The operation pair handed to the generic tier, plus the shared knobs."
  [opts reader-opts]
  {:split-units split-units
   :prepare-unit clj-prepare-unit
   :expand-forms stages/expand-syntax-quotes
   :reader-opts reader-opts
   :eval (:eval opts)
   :prelude (:prelude opts)})

(defn run-string
  "Read Clojure-surface source string, eval each top-level form in order, and
   return the last result. Requires `:grammar` in opts. Installs `meme.loader`
   unless `:install-loader? false` is passed.

   Evaluation is incremental: each top-level form is read, materialized and
   expanded immediately before it is evaluated, so an `ns`, `in-ns`, `require`
   or `alias` near the top of the source is in effect for everything below it."
  ([s] (run-string s {}))
  ([s eval-fn-or-opts]
   {:pre [(string? s)]}
   (let [opts (if (map? eval-fn-or-opts) eval-fn-or-opts {:eval eval-fn-or-opts})
         reader-opts (default-reader-opts opts)]
     (reject-stages-opt! opts)
     (maybe-install-loader! opts)
     (run/run-string s (generic-opts opts reader-opts)))))

(defn run-file
  "Read and eval a file of Clojure-surface source. Returns the last result.
   Evaluation is incremental — see `run-string`.

   Optional opts:
     :grammar               — REQUIRED. Grammar spec for step-parse.
     :install-loader?       — default true; pass false to skip installing
                              `meme.loader` (e.g. when embedding in a host
                              that owns its own load interception).
     :resolve-lang-for-path — (fn [path opts] → run-fn-or-nil) for extension-
                              based lang dispatch. When provided, its return
                              value (if non-nil) runs the file instead."
  ([path] (run-file path {}))
  ([path eval-fn-or-opts]
   (loader/warn-deprecated-extension! (when path (str path)))
   (let [opts (if (map? eval-fn-or-opts) eval-fn-or-opts {:eval eval-fn-or-opts})
         reader-opts (default-reader-opts opts)
         resolve-lang (:resolve-lang-for-path opts)]
     (reject-stages-opt! opts)
     (maybe-install-loader! opts)
     (run/run-file path (generic-opts opts reader-opts)
                   (when resolve-lang
                     (fn [p _generic-opts] (resolve-lang p opts)))))))
