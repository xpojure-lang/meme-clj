(ns meme.tools.clj.run
  "Clojure-surface eval pipeline. Wires commons stages, syntax-quote
   resolution, and BOM/shebang stripping into the generic run infrastructure.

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
            [meme.tools.clj.stages :as stages]))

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
          (var? resolved)
          (symbol (name (ns-name (.-ns ^clojure.lang.Var resolved))) (name sym))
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
;; Pipeline
;; ---------------------------------------------------------------------------

(defn- default-reader-opts
  "Build reader opts with Clojure-surface defaults (resolve-symbol)."
  [opts]
  (let [base (dissoc opts :eval :stages :prelude)]
    (cond-> base
      (not (:resolve-symbol base))
      (assoc :resolve-symbol default-resolve-symbol))))

(defn- clj-run-fn
  "The Clojure-surface pipeline: strip BOM + shebang, parse, read,
   evaluate reader conditionals, expand syntax quotes. Caller must have
   injected `:grammar` into opts."
  [source opts]
  (-> {:source (stages/strip-source-preamble source) :opts opts}
      stages/step-parse
      stages/step-read
      stages/step-evaluate-reader-conditionals
      stages/step-expand-syntax-quotes))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn- maybe-install-loader! [opts]
  (when-not (false? (:install-loader? opts)) (loader/install!)))

(defn run-string
  "Read Clojure-surface source string, eval each form, return the last
   result. Requires `:grammar` in opts. Installs `meme.loader` unless
   `:install-loader? false` is passed."
  ([s] (run-string s {}))
  ([s eval-fn-or-opts]
   {:pre [(string? s)]}
   (let [opts (if (map? eval-fn-or-opts) eval-fn-or-opts {:eval eval-fn-or-opts})
         stages-impl (:stages opts)
         reader-opts (default-reader-opts opts)]
     (maybe-install-loader! opts)
     (run/run-string s {:run-fn (or (:run-fn stages-impl) clj-run-fn)
                        :expand-forms (or (:expand-forms stages-impl) stages/expand-syntax-quotes)
                        :reader-opts reader-opts
                        :eval (:eval opts)
                        :prelude (:prelude opts)}))))

(defn run-file
  "Read and eval a file of Clojure-surface source. Returns the last result.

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
         stages-impl (:stages opts)
         reader-opts (default-reader-opts opts)
         generic-opts {:run-fn (or (:run-fn stages-impl) clj-run-fn)
                       :expand-forms (or (:expand-forms stages-impl) stages/expand-syntax-quotes)
                       :reader-opts reader-opts
                       :eval (:eval opts)
                       :prelude (:prelude opts)}
         resolve-lang (:resolve-lang-for-path opts)]
     (maybe-install-loader! opts)
     (run/run-file path generic-opts
                   (when resolve-lang
                     (fn [p _generic-opts] (resolve-lang p opts)))))))
