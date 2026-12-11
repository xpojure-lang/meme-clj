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
  (:require [clojure.java.io :as io]
            [meme.tools.host :as host]))

;; ---------------------------------------------------------------------------
;; The load context
;; ---------------------------------------------------------------------------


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
  (let [binds (host/fact :load-binds)]
    (with-bindings*
      (cond-> {#'*ns* *ns*
               #'*warn-on-reflection* *warn-on-reflection*
               #'*unchecked-math* *unchecked-math*
               #'*data-readers* *data-readers*}
        (binds :read-eval)   (assoc #'*read-eval* true)
        (binds :file)        (assoc #'*file* (:file source))
        (binds :source-path) (assoc #'*source-path* (or (:source-name source) "NO_SOURCE_FILE"))
        (and (binds :given-file) (:file source))
        (assoc #'*file* (:file source)))
      f)))

(defn- naming-the-source
  "Call `f`, the reading of a piece of this source. A reader's error —
   marked `:meme.tools.clj.errors/reader-error` — that says nothing of a file
   is rethrown saying which source it is in: `:file`, nil for a string. A
   line number means nothing without it once one source loads another, and
   `meme run` showed a loaded file's error over the script's own line of that
   number (P4-R6). Only the reader's errors are named: what a data reader fn
   of the program raises while reading is the program's, and is left as it
   was thrown, and what evaluation raises `executing` says where."
  [file f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (let [d (ex-data e)]
           (throw (if (and (:meme.tools.clj.errors/reader-error d)
                           (:line d) (not (contains? d :file)))
                    (cond-> (ex-info (ex-message e) (assoc d :file file) (ex-cause e))
                      (host/fact :set-stack-trace?)
                      (doto (.setStackTrace (.getStackTrace e))))
                    e))))))

;; ---------------------------------------------------------------------------
;; What a failed load throws (D-9)
;; ---------------------------------------------------------------------------
;;
;; `Compiler.load` lets nothing out but a `CompilerException`. One raised by
;; the compiler passes as it is. An error of the reader becomes one with
;; phase `:read-source`, at the reader's position. Anything else — whatever
;; a form raised when it ran — becomes one with phase `:execution`, at the
;; position where the form BEFORE it ended, and with the source's path. The
;; error itself is the cause. That is where a `.clj` file's runtime error
;; gets a file and a line from; a guest file's had neither.
;;
;; The JVM only. Babashka's loads do not wrap, and SCI has no such class.

(def ^:private compiler-exception-class
  (when (host/fact :compiler-exception?)
    (Class/forName "clojure.lang.Compiler$CompilerException")))

(def ^:private compiler-exception-ctor
  ;; Reached by reflection because this file is read by Babashka too, where
  ;; the class does not resolve.
  (when compiler-exception-class
    (.getConstructor ^Class compiler-exception-class
                     (into-array Class [String Integer/TYPE Integer/TYPE
                                        (Class/forName "clojure.lang.Symbol")
                                        (Class/forName "clojure.lang.Keyword")
                                        Throwable]))))

(def ^:private reader-exception-class
  (when (host/fact :compiler-exception?)
    (Class/forName "clojure.lang.LispReader$ReaderException")))

(defn- compiler-exception [file line col phase cause]
  (.newInstance ^java.lang.reflect.Constructor compiler-exception-ctor
                (object-array [file (int (or line 0)) (int (or col 0)) nil phase cause])))

(defn- the-programs-own
  "The exception `e` stands for: its cause, when it is the carrier
   `with-the-programs-reader-fn` throws; else `e`."
  [^Throwable e]
  (if (::thrown-by-the-program (ex-data e)) (ex-cause e) e))

(defn- with-the-programs-reader-fn
  "Call `f`, a reading, with `*default-data-reader-fn*` — when the program
   bound one — marking what it throws as the program's.

   A reader's error and the program's reach `reading` by one road, and an
   `ex-info` does not say who made it. The reader's has `:line` and `:col`
   in its ex-data and is positioned by them; so was the program's own, when
   it happened to have a `:line` — `Syntax error reading source at
   (999:5)`, the object itself replaced by a copy that named a `:file`
   (P7-R8). `load` reports the very object, at the reader's position. JVM
   only: nothing is wrapped under Babashka."
  [f]
  (let [reader-fn (when compiler-exception-ctor *default-data-reader-fn*)]
    (if-not reader-fn
      (f)
      (binding [*default-data-reader-fn*
                (fn [tag value]
                  (try (reader-fn tag value)
                       (catch Throwable t
                         (throw (ex-info "thrown by *default-data-reader-fn*"
                                         {::thrown-by-the-program true} t)))))]
        (f)))))

(defn- as-load-throws
  "Call `f`; rethrow what it throws as `Compiler.load` would have thrown it:
   wrapped, unless it is a CompilerException already. `pos-of` gives the
   `{:line :col}` to report for an exception.

   `load` has two catch clauses, and the first is not about what was being
   done when the exception was raised: a `LispReader$ReaderException` is a
   read failure wherever it comes from — the source's own text, or text a
   form of the source read with `read` — and is reported at the position
   it carries, with ITS cause as the cause (P7-R2)."
  [phase file pos-of f]
  (if-not compiler-exception-ctor
    (f)
    (try (f)
         (catch Throwable thrown
           (let [e (the-programs-own thrown)]
             (throw (cond
                      (instance? compiler-exception-class e) e

                      (instance? reader-exception-class e)
                      (let [field #(.get (.getField ^Class reader-exception-class %) e)]
                        (compiler-exception file (field "line") (field "column")
                                            :read-source (.getCause ^Throwable e)))

                      :else
                      (let [pos (pos-of thrown)]
                        (compiler-exception file (:line pos) (:col pos) phase e)))))))))

(defn- reading
  "Call `f`, the reading of a piece of the source that begins at `pos`. What
   it throws says which source it is in (`naming-the-source`) and is thrown
   as `load` throws a reader's error: phase `:read-source`, at the error's
   own position when it has one."
  [file pos f]
  (as-load-throws :read-source file
                  (fn [e] (let [d (ex-data e)] (if (:line d) d pos)))
                  #(naming-the-source file f)))

(defn- executing
  "Call `f`, the evaluation of a form of the source. What it throws is thrown
   as `load` throws it: phase `:execution`, at `pos`."
  [file pos f]
  (as-load-throws :execution file (constantly pos) f))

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
     :source-name   — its name. See `with-load-context`.
     :unit-position — (fn [unit] → {:line :col}), where a unit begins in
                      the source, counting what is written before it that
                      is not whitespace. Optional; 1:1 without it.

   On the JVM, what a failed load throws is what `Compiler.load` throws: a
   `CompilerException` whose cause is the error. `:clojure.error/phase` is
   `:read-source` for an error of the reader and `:execution` for one a form
   raised; `:clojure.error/source` is `:file`. See `as-load-throws`. The
   prelude is the caller's code and is not wrapped."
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
       (let [last-result (volatile! nil)
             file (:file opts)
             start {:line 1 :col 1}
             unit-position (or (:unit-position opts) (constantly nil))
             ;; Where the form now being read began: where the one before it
             ;; ended, whitespace skipped. That, and not the form's own
             ;; position, is what `Compiler.load` reports when the form
             ;; throws — `LINE_BEFORE`. A unit that reads to no form (a
             ;; discard, a conditional with no branch) does not move it, as
             ;; the host's reader goes on to the next form in the same call.
             before (volatile! nil)]
         (doseq [unit (reading file start #(doall (split-units s reader-opts)))]
           (when-not @before
             (vreset! before (or (unit-position unit) start)))
           (let [pos @before
                 forms (reading file pos (fn [] (with-the-programs-reader-fn
                                              #(doall (prepare-unit unit reader-opts)))))]
             (when (seq forms)
               (vreset! before nil)
               (doseq [form forms]
                 (vreset! last-result (executing file pos #(eval-fn form)))))))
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
