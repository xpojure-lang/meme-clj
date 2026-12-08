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
  (:require [meme.tools.run :as run]
            [meme.loader :as loader]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.resolve :as resolve]
            [meme.tools.parser :as pratt]))

;; ---------------------------------------------------------------------------
;; The host's resolvers
;; ---------------------------------------------------------------------------
;;
;; Both live in `meme.tools.clj.resolve`, where the reader itself can reach
;; them: read in `:mode :eval` with no resolver named, it resolves as
;; Clojure's reader does, against `*ns*`. These are the names the runner, the
;; REPL and embedders have always used.

(def default-resolve-symbol
  "Resolve a symbol for syntax-quote, matching Clojure's SyntaxQuoteReader.
   See `meme.tools.clj.resolve/host-resolve-symbol`."
  resolve/host-resolve-symbol)

(def default-resolve-keyword
  "Clojure-surface `::kw` resolver, matching `clojure.core/read-string`.
   See `meme.tools.clj.resolve/host-resolve-keyword`."
  resolve/host-resolve-keyword)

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

(defn- conditional-read?
  "Does `load` read reader conditionals in this source? Only when its name
   ends in `.cljc` (`Compiler.readerOpts`) — for a guest source, when the
   host extension it stands for is `.cljc`: `.m1cljc`, not `.m1clj`. A
   string has no name, and `load-string` refuses a `#?` (D-10)."
  [opts]
  (let [source (or (:source-name opts) (:file opts))]
    (and (string? source)
         (= ".cljc" (or (loader/host-extension source)
                        (re-find #"\.[^./\\]+$" source))))))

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
  (let [base (dissoc opts :eval :prelude :file :source-name)]
    (cond-> base
      ;; An explicit `:read-cond` is the caller's; otherwise the source's
      ;; name decides, as in `Compiler.load`.
      (and (not (contains? base :read-cond)) (conditional-read? opts))
      (assoc :read-cond :allow)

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
    ;; Every top-level discard is a unit of its own, in source order, and
    ;; reads to no form — `#_do(` at the end of the input is unfinished, and
    ;; `#_{:a 1 :a 2}` an error. The parser parks a discard on the node that
    ;; follows it, or on the root when none does; taking them all off is what
    ;; makes the unit sequence a prefix-stable function of the text. The REPL
    ;; re-splits a growing input and counts the units it has finished: with
    ;; a trailing discard a unit and a leading one a passenger, the count
    ;; pointed past the form typed after `#_x #_(…` + newline (P4-R1).
    (-> []
        (into (mapcat (fn [node]
                        (conj (vec (get node pratt/skipped-key))
                              (dissoc node pratt/skipped-key))))
              cst)
        (into (get (meta cst) pratt/skipped-key)))))

(defn- leftmost-token
  "The token a CST node begins with. A node's tokens are its direct values;
   its children are nodes or vectors of them, and only the first of a vector
   can come first."
  [node]
  (let [candidates (keep (fn [v]
                           (cond
                             (and (map? v) (:offset v)) v
                             (and (map? v) (:node v)) (leftmost-token v)
                             (and (vector? v) (map? (first v)) (:node (first v)))
                             (leftmost-token (first v))))
                         (vals node))]
    (when (seq candidates)
      (apply min-key :offset candidates))))

(defn unit-position
  "`{:line :col}` of where a unit begins, as `Compiler.load` counts it: the
   first thing written after the form before it that is not whitespace — a
   comment, a `#_`, or the unit's own first token. `load` reports a form's
   runtime error there (D-9)."
  [node]
  (when-let [tok (leftmost-token node)]
    (select-keys (or (first (remove #(#{:whitespace :newline} (:type %))
                                    (:trivia/before tok)))
                     tok)
                 [:line :col])))

(defn read-unit
  "Lower one top-level CST node to the forms `eval` takes: the reader in
   `:eval` mode, which selects reader-conditional branches and expands
   syntax-quotes as it lowers (`meme.tools.clj.ast.lower`).

   This is the half that runs INSIDE the eval loop, so `*ns*`, `ns-aliases`
   and `*data-readers*` reflect every unit already evaluated — which is what
   `clojure.core/load` does.

   A unit yields one form, or none: a discard after the last form, a `#?`
   or `#?@` with no matching branch. A `#?@` that selects a branch is
   refused here, as `load` refuses it at the top level (G6-1) — or, under
   Babashka, read as Babashka reads it: the branch, as one form (P4-R4).

   Public, with `split-units` above, because the REPL drives the same two
   operations over a growing input buffer. A second implementation there is
   precisely the twin-path divergence that made the REPL and the file runner
   disagree about when `ns` takes effect."
  [node opts]
  (:forms (stages/step-read {:cst [node] :opts (assoc opts :mode :eval)})))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn- maybe-install-loader! [opts]
  (when-not (false? (:install-loader? opts)) (loader/install!)))

(defn- generic-opts
  "The operation pair handed to the generic tier, plus the shared knobs."
  [opts reader-opts]
  {:split-units split-units
   :prepare-unit read-unit
   :unit-position unit-position
   ;; For the prelude, which is given as forms and may hold tooling records.
   :expand-forms stages/expand-syntax-quotes
   :reader-opts reader-opts
   :eval (:eval opts)
   :prelude (:prelude opts)
   ;; The source's identity, when it has one: `run-file` names it, and so do
   ;; the loader and the CLI, which reach `run-string` through a lang's
   ;; `:run` with the text already in hand.
   :file (:file opts)
   :source-name (:source-name opts)})

(defn run-string
  "Read Clojure-surface source string, eval each top-level form in order, and
   return the last result. Requires `:grammar` in opts. Installs `meme.loader`
   unless `:install-loader? false` is passed.

   Evaluation is incremental: each top-level form is read, materialized and
   expanded immediately before it is evaluated, so an `ns`, `in-ns`, `require`
   or `alias` near the top of the source is in effect for everything below it.

   It is `load-string` with a different reader: the source's `ns` and its
   `set!` of a compiler var end with it, and `*file*` is nil. Pass `:file`
   and `:source-name` when the text came from a file (`run-file` does)."
  ([s] (run-string s {}))
  ([s eval-fn-or-opts]
   {:pre [(string? s)]}
   (let [opts (if (map? eval-fn-or-opts) eval-fn-or-opts {:eval eval-fn-or-opts})
         reader-opts (default-reader-opts opts)]
     (reject-stages-opt! opts)
     (maybe-install-loader! opts)
     (loader/warn-deprecated-extension! (:file opts))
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
         ;; With the file's identity: its name says whether `load` reads
         ;; reader conditionals in it (D-10).
         reader-opts (default-reader-opts (cond-> opts
                                            path (merge (run/source-identity path))))
         resolve-lang (:resolve-lang-for-path opts)]
     (reject-stages-opt! opts)
     (maybe-install-loader! opts)
     (run/run-file path (generic-opts opts reader-opts)
                   (when resolve-lang
                     (fn [p _generic-opts] (resolve-lang p opts)))))))
