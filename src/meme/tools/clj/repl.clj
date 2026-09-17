(ns meme.tools.clj.repl
  "Clojure-surface REPL. Wires commons stages, error formatting, keyword
   resolution, and syntax-quote resolution into the generic REPL
   infrastructure.

   Grammar-agnostic — callers pass `:grammar` in opts. Each lang provides
   a thin wrapper that injects its grammar and banner text, then delegates
   here.

   Installs `meme.loader` by default so `require`/`load-file` of
   user-source files work from the REPL. Pass `:install-loader? false`
   to skip. JVM/Babashka only."
  (:require [meme.tools.repl :as repl]
            [meme.loader :as loader]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.run :as clj-run]))

(defn input-state
  "Returns :complete, :incomplete, or :invalid for the given input.
   Runs the eval pipeline (parse, read, evaluate reader conditionals) so the
   predicate agrees with the live REPL loop — e.g. a malformed reader
   conditional is :invalid, not :complete. Requires `:grammar` in opts.

   Call with `run-fn` if you need to inject a wrapped pipeline (e.g.
   pre-opts grammar injection)."
  ([s opts]
   (input-state s opts (fn [s opts]
                         (-> {:source s :opts opts}
                             stages/step-parse
                             stages/step-read
                             stages/step-evaluate-reader-conditionals))))
  ([s opts run-fn]
   (repl/input-state s run-fn opts)))

(defn- repl-pipeline
  "Whole-buffer eval pipeline: parse, read, evaluate reader conditionals.
   Syntax-quote expansion runs separately via expand-fn in the harness.
   Caller-provided opts must include :grammar.

   Retained for `input-state`, the public completeness predicate. The live
   loop no longer uses it — it drives `clj-run/split-units` and
   `clj-run/read-unit` instead, the same pair the file runner uses, so that a
   `ns` or `require` typed at the prompt is in effect for the forms typed
   after it on the same line."
  [source opts]
  (-> {:source source :opts opts}
      stages/step-parse
      stages/step-read
      stages/step-evaluate-reader-conditionals))

(defn start
  "Start a Clojure-surface REPL.

   Required opts:
     :grammar  — Grammar spec for step-parse.

   Optional opts:
     :banner          — string shown at REPL start.
     :install-loader? — default true; pass false to skip `meme.loader`.
     :resolve-keyword — override for `::kw` resolution.
     :resolve-symbol  — override for syntax-quote symbol resolution.
     :parser, :eval, :read-line, :prelude — passed to the generic harness."
  [opts]
  (clj-run/reject-stages-opt! opts)
  (when-not (false? (:install-loader? opts)) (loader/install!))
  (let [grammar (or (:grammar opts)
                    (throw (ex-info "meme.tools.clj.repl/start requires :grammar"
                                    {:type :m1clj/missing-grammar})))
        ;; Inject :grammar into every opts the REPL hands to the injected pair.
        with-grammar (fn [ropts] (assoc (or ropts {}) :grammar grammar))
        split-units (fn [source ropts] (clj-run/split-units source (with-grammar ropts)))
        prepare-unit (fn [unit ropts] (clj-run/read-unit unit (with-grammar ropts)))
        expand-fn stages/expand-syntax-quotes
        reader-opts (let [rk (or (:resolve-keyword opts) clj-run/default-resolve-keyword)
                          base (cond-> {:resolve-keyword rk}
                                 (:parser opts) (assoc :parser (:parser opts)))]
                      ;; `or`, not `when-not`: the documented `:resolve-symbol`
                      ;; override used to DISABLE the default without ever
                      ;; installing the supplied resolver, so a caller's
                      ;; resolver was called zero times and `` `x `` printed
                      ;; bare `x`.
                      (assoc base :resolve-symbol
                             (or (:resolve-symbol opts)
                                 clj-run/default-resolve-symbol)))]
    (repl/start {:split-units split-units
                 :prepare-unit prepare-unit
                 :expand-forms expand-fn
                 :format-error (fn [e input] (errors/format-error e input))
                 :eval (:eval opts)
                 :read-line (:read-line opts)
                 :banner (:banner opts)
                 :reader-opts reader-opts
                 :prelude (:prelude opts)})))
