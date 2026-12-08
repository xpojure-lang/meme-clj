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
   already-prepared unit. JVM/Babashka only.

   `with-load-context` is the one statement of what a load binds. Every path
   that evaluates a source goes through it: `run-string` and `run-file`
   here, and `meme.loader` for `require` and `load-file`."
  (:require [clojure.java.io :as io]))

;; ---------------------------------------------------------------------------
;; The load context
;; ---------------------------------------------------------------------------

(def ^:private babashka? (some? (System/getProperty "babashka.version")))

(defn source-identity
  "`{:file :source-name}` for a file on disk, as `Compiler.loadFile` names
   it: the absolute path, and the last segment."
  [path]
  (let [f (io/file (str path))]
    {:file (.getAbsolutePath f) :source-name (.getName f)}))

(defn with-load-context
  "Call `f` inside the thread bindings `Compiler.load` pushes around a source
   it loads, so that a guest source behaves as its Clojure twin does under
   `load`, `load-file` and `load-string`.

   `source` is `{:file :source-name}` — both absent for a string.

   - `*ns*`, `*warn-on-reflection*`, `*unchecked-math*` and `*data-readers*`
     are rebound to their current values. A source's `ns`, or its `set!` of
     any of them, ends with the source; and there is a binding for `set!` to
     change when the calling thread has none (a raw `Thread`).
   - `*file*` is the source's path, which is where a var's `:file` and a
     compile error's location come from; `*source-path*` is its name, which
     is what a stack frame of its code shows. A string has neither: `nil`
     and `NO_SOURCE_FILE`, as under `load-string`.
   - `*read-eval*` is true, whatever the caller has.

   This is the only binding list. There were four, each a different subset:
   `*ns*` alone in `run-string` and in the REPL, `*ns*` and `*file*` in each
   of the loader's two branches (C6, M24, L12).

   Babashka binds less around its own loads, and this follows the host: SCI
   leaves `*read-eval*` and `*source-path*` alone, and its `load-string`
   keeps the caller's `*file*`."
  [source f]
  (with-bindings*
    (cond-> {#'*ns* *ns*
             #'*warn-on-reflection* *warn-on-reflection*
             #'*unchecked-math* *unchecked-math*
             #'*data-readers* *data-readers*}
      (not babashka?)
      (assoc #'*read-eval* true
             #'*file* (:file source)
             #'*source-path* (or (:source-name source) "NO_SOURCE_FILE"))

      (and babashka? (:file source))
      (assoc #'*file* (:file source)))
    f))

(defn- naming-the-source
  "Call `f`, the reading of a piece of this source. An error that locates
   itself — `:line` in its ex-data — and says nothing of a file is rethrown
   saying which source it is in: `:file`, nil for a string. A line number
   means nothing without it once one source loads another, and `meme run`
   showed a loaded file's error over the script's own line of that number
   (P4-R6). Only reading is wrapped: what evaluation raises is the
   program's."
  [file f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (let [d (ex-data e)]
           (throw (if (and (:line d) (not (contains? d :file)))
                    (doto (ex-info (ex-message e) (assoc d :file file) (ex-cause e))
                      (.setStackTrace (.getStackTrace e)))
                    e))))))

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
     :prelude       — vector of forms to eval before user code
     :file          — the source's path, when it has one. Bound to `*file*`.
     :source-name   — its name. See `with-load-context`."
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
         ;; `:expand-forms` belongs to this arm (P4-R2): a `:run-fn` returns
         ;; what a reader makes, and expanding it was always the loop's part.
         ;; The pair's units are prepared for `eval` already.
         prepare-unit (or (:prepare-unit opts)
                          (fn [unit ropts] (expand-fn (:forms (run-fn unit ropts)) ropts)))]
     ;; A source's own `ns` form must not escape into the caller. Without a
     ;; frame, `(run-file "app.m1clj")` left *ns* pointing at app's namespace
     ;; and every later unqualified resolve in the CALLER resolved there —
     ;; and `bb meme run` exited 1 after any `ns` form. Nor must its `set!`
     ;; of a compiler var: see `with-load-context`. The prelude is inside the
     ;; frame too: it is part of this run, not the caller's environment.
     (with-load-context (select-keys opts [:file :source-name])
       (fn []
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
         (doseq [unit (naming-the-source (:file opts) #(doall (split-units s reader-opts)))
                 form (naming-the-source (:file opts) #(doall (prepare-unit unit reader-opts)))]
           (vreset! last-result (eval-fn form)))
         @last-result))))))

(defn run-file
  "Read and eval a file, as `load-file` does: `*file*` is its absolute path.
   Returns the last result.
   resolve-run-fn: optional (fn [path opts] → run-fn-or-nil) for lang dispatch.
   Falls back to run-string with the provided opts."
  ([path opts]
   (run-file path opts nil))
  ([path opts resolve-run-fn]
   ;; `slurp` stays OUTSIDE the binding frame so a missing file still throws
   ;; the same FileNotFoundException from the same place it always did.
   (let [lang-run (when resolve-run-fn (resolve-run-fn path opts))
         src (slurp path)
         opts (merge opts (source-identity path))]
     (if lang-run
       ;; A lang-supplied runner is told which file this is, and owns its own
       ;; frame — it reaches `run-string` above, or is an embedder's function
       ;; whose discipline is its own business.
       (lang-run src opts)
       (run-string src opts)))))
