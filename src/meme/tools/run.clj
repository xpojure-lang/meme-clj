(ns meme.tools.run
  "Generic eval pipeline: source → units → forms → eval, one unit at a time.
   Language-agnostic. All language-specific behavior is injected via opts:
     :split-units  — (fn [source opts] → [unit ...]) — purely syntactic
     :prepare-unit — (fn [unit opts] → [form ...])   — runs inside the loop
     :run-fn       — (fn [source opts] → ctx-with-:forms) — legacy shorthand
     :expand-forms — (fn [forms opts] → expanded-forms)
     :eval         — eval function (default: clojure.core/eval)
     :prelude      — vector of forms to eval before user code

   A caller supplies EITHER the two-operation pair or the single `:run-fn`.
   The pair is what makes a unit's side effects visible to the units that
   follow it; `:run-fn` is the batch shorthand, expressed below as one
   already-prepared unit. JVM/Babashka only."
)

(defn run-string
  "Split source into top-level units, then for each unit in order: prepare it
   into forms and eval them. Returns the last result.

   opts:
     :split-units   — (fn [source opts] → [unit ...]). With :prepare-unit,
                      REQUIRED as a pair.
     :prepare-unit  — (fn [unit opts] → [form ...]). Runs inside the eval
                      loop, so it sees everything already evaluated.
     :run-fn        — (fn [source opts] → {:forms [...]}). Legacy single-unit
                      shorthand; supply this OR the pair above.
     :expand-forms  — (fn [forms opts] → expanded-forms) — REQUIRED
     :reader-opts   — opts map passed to the injected operations
     :eval          — eval fn (default: eval)
     :prelude       — vector of forms to eval before user code"
  ([s opts]
   ;; State the predicate, do not just state the conclusion: relaxing this to
   ;; drop the `:run-fn` arm turns `run-string-requires-run-fn` from a passing
   ;; AssertionError assertion into an NPE deep inside the loop.
   {:pre [(string? s)
          (fn? (:expand-forms opts))
          (or (fn? (:run-fn opts))
              (and (fn? (:split-units opts)) (fn? (:prepare-unit opts))))]}
   (let [eval-fn (or (:eval opts) eval)
         expand-fn (:expand-forms opts)
         reader-opts (or (:reader-opts opts) {})
         run-fn (:run-fn opts)
         ;; The legacy `:run-fn` contract survives as a DERIVED shorthand: the
         ;; whole source is one unit, and preparing it is exactly the old call.
         ;; That keeps precisely one loop below. An `(if incremental? …)` fork
         ;; here would be twin-path divergence — the defect class both reviews
         ;; name as dominant — installed in the one file where every eval path
         ;; in the programme meets.
         split-units (or (:split-units opts) (fn [src _opts] [src]))
         prepare-unit (or (:prepare-unit opts)
                          (fn [unit ropts] (:forms (run-fn unit ropts))))]
     ;; A file's own `ns` form must not escape into the caller. Without this
     ;; frame, `(run-file "app.m1clj")` left *ns* pointing at app's namespace
     ;; and every later unqualified resolve in the CALLER resolved there —
     ;; and `bb meme run` exited 1 after any `ns` form. `binding` restores on
     ;; exit whether the body returns or throws, which matches what
     ;; `clojure.main/repl` does around its own loop. The prelude is inside
     ;; the frame too: it is part of this run, not the caller's environment.
     (binding [*ns* *ns*]
       (when-let [prelude (seq (:prelude opts))]
         (doseq [form (expand-fn prelude reader-opts)]
           (eval-fn form)))
       ;; Split once, up front: whatever `split-units` itself rejects is
       ;; rejected before any form evaluates. Only `prepare-unit` moved inside
       ;; the loop, and it is the only half that may read namespace state — so
       ;; how much of a source's ill-formedness is caught before the first
       ;; side effect is the injected splitter's decision, not this loop's.
       ;;
       ;; `doseq` over a volatile rather than a `reduce` over an accumulator:
       ;; `reduce` stops early when the step fn returns a `Reduced`, and here
       ;; the step fn IS user code. A form (or an embedder's `:eval`) that
       ;; evaluates to `(reduced x)` would silently swallow everything after
       ;; it. `clojure.core/load` has no such trap and neither does this.
       ;; A unit that yields no forms leaves the volatile alone and so carries
       ;; the previous result forward — `(run-string "42 #_a")` is still 42.
       (let [last-result (volatile! nil)]
         (doseq [unit (split-units s reader-opts)
                 form (prepare-unit unit reader-opts)]
           (vreset! last-result (eval-fn form)))
         @last-result)))))

(defn run-file
  "Read and eval a file. Returns the last result.
   resolve-run-fn: optional (fn [path opts] → run-fn-or-nil) for lang dispatch.
   Falls back to run-string with the provided opts."
  ([path opts]
   (run-file path opts nil))
  ([path opts resolve-run-fn]
   ;; `slurp` stays OUTSIDE the binding frame so a missing file still throws
   ;; the same FileNotFoundException from the same place it always did.
   (let [lang-run (when resolve-run-fn (resolve-run-fn path opts))
         src (slurp path)]
     (if lang-run
       ;; A lang-supplied runner owns its own frame — it reaches
       ;; `run-string` above, or is an embedder's function whose namespace
       ;; discipline is its own business.
       (lang-run src opts)
       (run-string src opts)))))
