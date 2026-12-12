(ns meme.tools.clj.stages
  "Composable pipeline stages for the lossless reader.

   Tooling pipeline: step-parse → step-read
   Eval pipeline:    step-parse → step-read with `:mode :eval` in opts

   `step-evaluate-reader-conditionals` and `step-expand-syntax-quotes` are
   form-level functions for a caller that already holds tooling forms. The
   runner, the REPL and the loader do not use them: a pass over forms cannot
   reach what is written in metadata, and reads eval mode instead.

   Each stage is a ctx → ctx function operating on a shared context map:

   | Key          | Type           | Written by  | Read by                |
   |--------------|----------------|-------------|------------------------|
   | :source      | String         | caller      | parse                  |
   | :opts        | Map or nil     | caller      | parse, read, eval-rc   |
   | :cst         | Vector         | parse       | read, (tooling)        |
   | :forms       | Vector         | read        | caller, eval-rc, expand|

   The table above is mirrored as machine-readable data in `stage-contracts`.
   Each stage calls `check-contract!` at entry, so miscomposed pipelines
   (e.g. calling step-read before step-parse) throw a clear pipeline-error
   with the missing key(s) and the actual ctx-keys present, instead of
   surfacing deep-inside NPEs.

   `step-parse` requires `:grammar` in opts (no implicit default) — each
   lang's api/run/repl knows its grammar and passes it explicitly.

   Stages are independent.  Compose in any order respecting dependencies.
   Skip step-read for tooling that works with CST directly."
  (:require [clojure.string :as str]
            [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.expander :as expander]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.resolve :as resolve]
            [meme.tools.parser :as pratt]))

;; ---------------------------------------------------------------------------
;; Stage contracts — machine-readable required/produced ctx keys
;; ---------------------------------------------------------------------------

(def stage-contracts
  "Machine-readable pipeline contract.  Each entry is
   `{:requires #{ctx-keys} :requires-opts #{opt-keys} :produces #{ctx-keys}}`.

   `:requires` (ctx keys) and `:requires-opts` (opts keys) are enforced
   at runtime by `check-contract!`; `:produces` is documentation — if a
   stage fails to produce what it claims, the next stage's `:requires`
   check catches the mistake, so post-condition runtime checks would be
   redundant."
  {:step-parse                         {:requires #{:source}
                                        :requires-opts #{:grammar}
                                        :produces #{:cst}}
   :step-read                          {:requires #{:cst}    :produces #{:forms}}
   :step-evaluate-reader-conditionals  {:requires #{:forms}  :produces #{:forms}}
   :step-expand-syntax-quotes          {:requires #{:forms}  :produces #{:forms}}})

(defn- check-contract!
  "Throw a clear pipeline-error if `ctx` is missing any of `stage-name`'s
   required ctx keys or opts keys.  Keeps miscomposition errors near the
   actual mistake."
  [stage-name ctx]
  (let [contract (get stage-contracts stage-name)
        missing-ctx (remove #(contains? ctx %) (:requires contract))
        missing-opts (remove #(contains? (:opts ctx) %) (:requires-opts contract))]
    (when (or (seq missing-ctx) (seq missing-opts))
      (throw (ex-info
               (str "Pipeline stage " stage-name " missing required "
                    (cond
                      (and (seq missing-ctx) (seq missing-opts))
                      (str "ctx key(s): " (str/join ", " (map pr-str missing-ctx))
                           " and opts key(s): " (str/join ", " (map pr-str missing-opts)))
                      (seq missing-ctx)
                      (str "ctx key(s): " (str/join ", " (map pr-str missing-ctx)))
                      :else
                      (str "opts key(s): " (str/join ", " (map pr-str missing-opts))))
                    ". Did you skip an earlier stage or forget to pass :grammar?")
               {:type :m1clj/pipeline-error
                :stage stage-name
                :missing-ctx (vec missing-ctx)
                :missing-opts (vec missing-opts)
                :ctx-keys (vec (keys ctx))})))))

;; ---------------------------------------------------------------------------
;; Pipeline stages
;; ---------------------------------------------------------------------------

(defn step-parse
  "Parse source string into CST using the unified Pratt parser.
   Requires `:grammar` in opts — caller supplies the language's grammar spec.
   Reads :source, writes :cst."
  [ctx]
  (check-contract! :step-parse ctx)
  (let [source (:source ctx)]
    (when-not (string? source)
      (throw (ex-info (str "Pipeline :source must be a string, got "
                           (if (nil? source) "nil"
                               #?(:clj (.getName (class source))
                                  :cljs (pr-str (type source)))))
                      {:type :m1clj/pipeline-error :stage :step-parse})))
    (let [spec (get-in ctx [:opts :grammar])]
      (assoc ctx :cst (pratt/parse source spec)))))

(defn step-read
  "Lower CST to Clojure forms: CST → AST (`ast.build`) → forms (`ast.lower`),
   the one reader every path uses. Reads :cst, writes :forms.

   `:mode` in opts chooses what the forms are for (see `ast.lower`):
   - `:tooling`, the default. Reader conditionals are records, syntax-quotes
     are records, and a number keeps its notation in a `CljRaw`.
   - `:eval`. The forms `eval` takes: the branch for `:features` (a set;
     default the host's) is selected, `#?@` spliced, syntax-quotes expanded
     with `:resolve-symbol`, and values plain. The runner, the REPL and the
     loader read this way.

   With `:mode :eval`, `:read-cond :allow` reads reader conditionals;
   without it one is refused, as `clojure.core/read` refuses it. Any other
   `:read-cond` throws :m1clj/deprecated-opt."
  [ctx]
  (check-contract! :step-read ctx)
  (let [opts (:opts ctx)]
    (assoc ctx :forms (ast-lower/ast->forms (ast-build/cst->ast (:cst ctx) opts) opts))))

;; ---------------------------------------------------------------------------
;; step-evaluate-reader-conditionals — pick the platform branch of #?, splice #?@
;; ---------------------------------------------------------------------------
;;
;; In tooling mode the reader produces CljReaderConditional records (preserve
;; semantics). This stage materializes a branch of each: #? is replaced by
;; the matched form (or removed); #?@ splices its matched sequence into the
;; parent collection. No path in this repository composes it since Phase 3 of
;; the 2026-09-26 remediation — the runner, the loader and the REPL read with
;; `:mode :eval` — and it is kept for callers that hold tooling forms (D-4).
;;
;; Native Clojure evaluates `#?` at reader time, *before* syntax-quote is
;; processed. We match that order by running this step before
;; `step-expand-syntax-quotes`. The walker therefore recurses into
;; CljSyntaxQuote / CljUnquote / CljUnquoteSplicing interiors so that
;; `` `#?(:clj x :cljs y) `` collapses to `` `x `` on JVM just as Clojure would.
;; ---------------------------------------------------------------------------

(declare ^:private walk-rc)

(defn- read-tags
  "`form`, a selected branch, with its tags read. Tooling forms keep a tag
   inside a conditional as a tagged literal, as `:read-cond :preserve` does
   (W12); a branch this stage selects is read as `:read-cond :allow` reads
   it, so its tags are read as tooling forms read one outside a conditional:
   by its reader, and kept as a tagged literal when it has none. Inner
   tags first, as the reader reads them."
  [form loc]
  (let [walk #(read-tags % loc)]
    (cond
      (tagged-literal? form)
      (resolve/resolve-tagged-literal (:tag form) (walk (:form form)) loc {:strict? false})

      (forms/syntax-quote? form) (with-meta (forms/->CljSyntaxQuote (walk (:form form))) (meta form))
      (forms/unquote? form) (with-meta (forms/->CljUnquote (walk (:form form))) (meta form))
      (forms/unquote-splicing? form)
      (with-meta (forms/->CljUnquoteSplicing (walk (:form form))) (meta form))
      (or (forms/raw? form) (forms/deferred-auto-keyword? form)
          (forms/clj-reader-conditional? form) (forms/deferred-map? form)) form
      (record? form) (forms/rebuild-record form walk walk (select-keys (meta form) [:line :col]))
      (seq? form) (with-meta (forms/rebuild-seq form (map walk form)) (meta form))
      (vector? form) (with-meta (mapv walk form) (meta form))
      (map? form) (with-meta (forms/literal-map (mapcat (fn [[k v]] [(walk k) (walk v)]) form))
                    (meta form))
      (set? form) (with-meta (set (map walk form)) (meta form))
      :else form)))

(defn- eval-rc
  "Evaluate a CljReaderConditional for `features`, a set.
   Returns a vector of 0-or-more forms (splicing produces many, no-match zero).

   The branch is chosen by `forms/select-branch`, the rule the reader itself
   selects with in `:mode :eval`: features are checked in the order written,
   `:default` is one of them, a feature must be a keyword and not a reserved
   one, and a feature that matches must have a form after it. One rule, so
   this stage cannot drift from the reader again (M16, H6)."
  [rc features]
  (let [loc (select-keys (meta rc) [:line :col])
        items (volatile! (seq (forms/rc-form rc)))
        next-form (fn [_suppressed?]
                    (when-let [s @items]
                      (vswap! items next)
                      [(first s)]))
        hit (forms/select-branch next-form features loc)]
    (cond
      (nil? hit) []
      (forms/rc-splicing? rc)
      (let [matched (first hit)]
        (if (sequential? matched)
          (mapv #(read-tags % loc) (mapcat #(walk-rc % features) matched))
          (errors/meme-error
            "Splicing reader conditional (#?@) matched a non-sequential value"
            loc)))
      :else (mapv #(read-tags % loc) (walk-rc (first hit) features)))))

(defn- walk-rc
  "Walk a form, evaluating any CljReaderConditional records for `features`.
   Returns a vector of 0-or-more forms (splicing support).
   Recurses into all collections and into CljSyntaxQuote / CljUnquote /
   CljUnquoteSplicing interiors so that #? inside ` is evaluated just like
   native Clojure does at reader time."
  [form features]
  (cond
    (forms/clj-reader-conditional? form)
    (eval-rc form features)

    ;; AST wrappers — recurse into :form; each expects a single result.
    (forms/syntax-quote? form)
    (let [inner (walk-rc (:form form) features)]
      (case (count inner)
        0 []
        1 [(with-meta (forms/->CljSyntaxQuote (first inner)) (meta form))]
        (errors/meme-error
          "Splicing reader conditional produced multiple forms inside syntax-quote"
          (select-keys (meta form) [:line :col]))))

    (forms/unquote? form)
    (let [inner (walk-rc (:form form) features)]
      (case (count inner)
        0 []
        1 [(with-meta (forms/->CljUnquote (first inner)) (meta form))]
        (errors/meme-error
          "Splicing reader conditional produced multiple forms inside unquote"
          (select-keys (meta form) [:line :col]))))

    (forms/unquote-splicing? form)
    (let [inner (walk-rc (:form form) features)]
      (case (count inner)
        0 []
        1 [(with-meta (forms/->CljUnquoteSplicing (first inner)) (meta form))]
        (errors/meme-error
          "Splicing reader conditional produced multiple forms inside unquote-splicing"
          (select-keys (meta form) [:line :col]))))

    ;; Atomic wrappers — leaves, do not recurse.
    (forms/raw? form) [form]
    (forms/deferred-auto-keyword? form) [form]

    ;; Deferred map (#?@ splice in a map / namespaced-map literal) — must be
    ;; tested BEFORE map?, since a defrecord satisfies map?. Materialize the
    ;; splice, re-check parity now that the entry count is known, qualify
    ;; keys (namespaced maps), then build the real map. The deferred map's
    ;; position is for these errors; the map keeps the user's metadata and
    ;; nothing else, as any map Clojure reads does (READ-14, R3).
    (forms/deferred-map? form)
    (let [walked (vec (mapcat #(walk-rc % features) (:items form)))
          qual-ns (:qual-ns form)]
      (when (odd? (count walked))
        (errors/meme-error "Map must contain an even number of forms"
                           (forms/deferred-map-position form)))
      (let [kvs (mapcat (fn [[k v]] [(forms/qualify-map-key qual-ns k) v])
                        (partition 2 walked))]
        ;; Reject duplicate keys post-materialization: building the map is
        ;; last-write-wins (it does NOT throw on collisions), so the stage
        ;; asks the reader's own check, as Clojure's :read-cond :allow
        ;; rejects them.
        (ast-lower/refuse-duplicate! (take-nth 2 kvs)
                                     (constantly (forms/deferred-map-position form)) :map)
        [(with-meta (forms/literal-map kvs) (forms/deferred-map-meta form))]))

    ;; Collections — rebuild via mapcat so splicing flows naturally.
    (seq? form)
    [(with-meta (forms/rebuild-seq form (mapcat #(walk-rc % features) form)) (meta form))]

    (vector? form)
    [(with-meta (vec (mapcat #(walk-rc % features) form)) (meta form))]

    ;; A user record — below every sentinel above, above the generic map
    ;; rebuild below, which returns a plain map and drops the type. Clojure
    ;; materialises a `#?` written inside a record literal and keeps the
    ;; record: `#user.R{:a #?(:clj 1 :cljs 2)}` reads as `#user.R{:a 1}`.
    ;;
    ;; This walker is multi-out (a `#?@` may splice 0-N), but a record's
    ;; key/value slots are fixed — a splice there cannot be honoured, so it is
    ;; refused rather than silently dropped or flattened.
    (record? form)
    (let [loc (select-keys (meta form) [:line :col])
          one (fn [x]
                (let [out (walk-rc x features)]
                  (when-not (= 1 (count out))
                    (errors/meme-error
                      "Splicing reader conditional cannot change a record literal's fields"
                      loc))
                  (first out)))]
      [(forms/rebuild-record form one one loc)])

    (map? form)
    (let [flat (mapcat identity form)
          walked (vec (mapcat #(walk-rc % features) flat))]
      (when (odd? (count walked))
        (errors/meme-error
          "Reader conditional in map produced odd-count key-value sequence"
          (select-keys (meta form) [:line :col])))
      ;; Reject duplicate keys after a non-splicing #? key materializes into an
      ;; existing key (building the map is last-write-wins, not throwing).
      (ast-lower/refuse-duplicate! (take-nth 2 walked)
                                   (constantly (select-keys (meta form) [:line :col])) :map)
      [(with-meta (forms/literal-map walked) (meta form))])

    (set? form)
    ;; Multi-out walker (#?@ splice may produce 0-N elements per source
    ;; element). Iterate the set as-is — sets carry no source-order
    ;; metadata in the form path; lossless ordering lives on AST nodes.
    (let [walked (vec (mapcat #(walk-rc % features) form))]
      ;; Reject duplicate elements post-materialization ((set …) silently
      ;; dedups), matching the literal set path and Clojure.
      (ast-lower/refuse-duplicate! walked (constantly (select-keys (meta form) [:line :col])) :set)
      [(with-meta (set walked) (meta form))])

    ;; Tagged literals. Portable keyword access (:tag / :form) instead of host
    ;; .-tag / .-form field interop, which throws under Babashka's GraalVM image;
    ;; unguarded so CLJS walks the interior too.
    (tagged-literal? form)
    [(tagged-literal (:tag form)
                     (let [inner (walk-rc (:form form) features)]
                       (case (count inner)
                         0 nil
                         1 (first inner)
                         (errors/meme-error
                           "Splicing reader conditional produced multiple forms inside tagged literal"
                           {}))))]

    ;; Atom — return unchanged.
    :else [form]))

(defn step-evaluate-reader-conditionals
  "Evaluate CljReaderConditional records in :forms for a set of features.

   **Kept for callers that already hold tooling forms.** To read source for
   evaluation, read it with `:mode :eval` (see `step-read`): the reader then
   selects as it lowers, and this stage has nothing to do. It walks forms, and
   a pass over forms cannot see everything the reader knew:
   - a conditional written in METADATA is not reached, and stays a record;
   - a conditional that yields no form is dropped where it stands, where
     Clojure and `:mode :eval` let it shift the pairing of an enclosing
     conditional, and refuse it as a prefix operand.
   A tag inside a conditional is a tagged literal in tooling forms, as
   `:read-cond :preserve` keeps it; the branch this stage selects has its
   tags read, as `:read-cond :allow` reads them.

   Replaces each #? with its matched branch value (or removes it if no branch
   matches). Splices each #?@ match into its containing collection.
   Recurses into syntax-quote / unquote / unquote-splicing interiors, matching
   native Clojure's order where the reader evaluates #? before ` is processed.
   Branch selection is the reader's own rule, `forms/select-branch`.

   opts (from ctx's :opts):
     :features — a set of feature keywords, e.g. `#{:cljs}` to materialize
                 forms for another target. Default: the host's —
                 `#{:clj}`, `#{:bb :clj}` on Babashka, `#{:cljs}`.
     :platform — one keyword, read when :features is absent. Retired name.

   Reads :forms, writes :forms."
  [ctx]
  (check-contract! :step-evaluate-reader-conditionals ctx)
  (let [features (forms/features-for (:opts ctx))]
    (assoc ctx :forms (into [] (mapcat #(walk-rc % features)) (:forms ctx)))))

(defn step-expand-syntax-quotes
  "Expand syntax-quote AST nodes, unwrap CljRaw values, and convert
   CljAutoKeyword records to eval-able forms in :forms.
   Produces plain Clojure forms ready for eval."
  [ctx]
  (check-contract! :step-expand-syntax-quotes ctx)
  (let [opts (cond-> (or (:opts ctx) {})
               (not (contains? (:opts ctx) :expand-auto-keywords))
               (assoc :expand-auto-keywords true))]
    (assoc ctx :forms (expander/expand-forms (:forms ctx) opts))))

(defn expand-syntax-quotes
  "Expand syntax-quote AST nodes in a seq of forms. Convenience wrapper
   around step-expand-syntax-quotes for callers that don't need the
   full pipeline context map."
  [forms opts]
  (:forms (step-expand-syntax-quotes
            {:source "" :cst [] :forms (vec forms) :opts opts})))

;; ---------------------------------------------------------------------------
;; Convenience: full pipeline
;; ---------------------------------------------------------------------------

;; The reader never strips these: a BOM and a `#!` line are trivia, so every
;; position indexes the text as written (M13). A writer that drops them from
;; its OUTPUT — `meme`'s converters, whose new extension makes an interpreter
;; line wrong — uses these two.

(defn strip-bom
  "Strip a leading UTF-8 BOM (U+FEFF) from source, if present."
  [source]
  (if (and (string? source) (str/starts-with? source "\uFEFF"))
    (subs source 1)
    source))

(defn strip-shebang
  "Strip a leading #! shebang line from source."
  [source]
  (if (and (string? source) (str/starts-with? source "#!"))
    (let [lf (str/index-of source "\n")
          cr (str/index-of source "\r")
          nl (cond
               (and lf cr) (min lf cr)
               lf lf
               cr cr
               :else nil)]
      (if nl
        (let [next (inc nl)]
          ;; Skip full \r\n pair when present
          (if (and (= (.charAt ^String source nl) \return)
                   (< next (count source))
                   (= (.charAt ^String source next) \newline))
            (subs source (inc next))
            (subs source next)))
        ""))
    source))

(defn run
  "Run the full pipeline: source → CST → forms."
  ([source] (run source nil))
  ([source opts]
   (-> {:source source :opts opts}
       step-parse
       step-read)))
