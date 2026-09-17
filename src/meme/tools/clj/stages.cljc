(ns meme.tools.clj.stages
  "Composable pipeline stages for the lossless reader.

   Tooling pipeline: step-parse → step-read
   Eval pipeline:    step-parse → step-read → step-evaluate-reader-conditionals → step-expand-syntax-quotes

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
            [meme.tools.clj.cst-reader :as cst-reader]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.expander :as expander]
            [meme.tools.clj.forms :as forms]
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
  "Lower CST to Clojure forms via the CST reader.
   Reads :cst, writes :forms.

   Reader conditionals are always preserved as CljReaderConditional records;
   the historical :read-cond opt is no longer accepted and throws
   :m1clj/deprecated-opt. To evaluate #?/#?@ for a target platform,
   compose step-evaluate-reader-conditionals after this stage."
  [ctx]
  (check-contract! :step-read ctx)
  (when (contains? (:opts ctx) :read-cond)
    (throw (ex-info
             (str "The :read-cond option is no longer supported. The toolkit "
                  "reader always preserves reader conditionals as "
                  "CljReaderConditional records. To evaluate them for a platform, compose "
                  "meme.tools.clj.stages/step-evaluate-reader-conditionals after "
                  "step-read, or use m1clj-lang.run/run-string / run-file.")
             {:type    :m1clj/deprecated-opt
              :opt     :read-cond
              :value   (get-in ctx [:opts :read-cond])
              :stage   :step-read})))
  (assoc ctx :forms (cst-reader/read-forms (:cst ctx) (:opts ctx))))

;; ---------------------------------------------------------------------------
;; step-evaluate-reader-conditionals — pick the platform branch of #?, splice #?@
;; ---------------------------------------------------------------------------
;;
;; The reader unconditionally produces CljReaderConditional records (preserve
;; semantics). This stage materializes the platform branch: #? is replaced by
;; the matched form (or removed); #?@ splices its matched sequence into the
;; parent collection. Composed by eval paths; skipped by tooling paths.
;;
;; Native Clojure evaluates `#?` at reader time, *before* syntax-quote is
;; processed. We match that order by running this step before
;; `step-expand-syntax-quotes`. The walker therefore recurses into
;; CljSyntaxQuote / CljUnquote / CljUnquoteSplicing interiors so that
;; `` `#?(:clj x :cljs y) `` collapses to `` `x `` on JVM just as Clojure would.
;; ---------------------------------------------------------------------------

(declare ^:private walk-rc)

(defn- eval-rc
  "Evaluate a CljReaderConditional for `platform`.
   Returns a vector of 0-or-more forms (splicing produces many, no-match zero).
   Follows Clojure's precedence: named platform key first, then :default."
  [rc platform]
  (let [branches (seq (forms/rc-form rc))
        splicing? (forms/rc-splicing? rc)]
    (when (odd? (count branches))
      (errors/meme-error "Reader conditional must contain an even number of forms"
                         (select-keys (meta rc) [:line :col])))
    (let [pairs (partition 2 branches)
          ;; Select by key PRESENCE, never by the branch value's truthiness.
          ;; `(some (fn [[k v]] (when (= k platform) v)) pairs)` returns nil
          ;; for a branch whose value IS nil or false, so `#?(:clj nil
          ;; :default 99)` fell through to :default and yielded 99, and
          ;; `#?(:clj false :cljs true)` yielded nil. Clojure yields nil and
          ;; false. `has-match?` below already keyed on presence — the two
          ;; lines disagreed, and the one that decided the VALUE was the
          ;; wrong one. `find-branch` returns the [k v] pair or nil, so a
          ;; falsy value is carried without being mistaken for "no branch".
          ;; Clojure scans the pairs IN ORDER and takes the first whose key
          ;; is an active feature, with :default counting as one — so
          ;; `#?(:default 1 :clj 2)` reads as 1, not 2. Preferring the
          ;; platform key regardless of position is the plausible-but-wrong
          ;; model; `read-string` is the oracle and it is positional.
          branch (first (filter (fn [[k _]] (or (= k platform) (= k :default)))
                                pairs))
          has-match? (some? branch)
          matched (second branch)]
      (cond
        (not has-match?) []
        splicing?
        (if (sequential? matched)
          (vec (mapcat #(walk-rc % platform) matched))
          (errors/meme-error
            "Splicing reader conditional (#?@) matched a non-sequential value"
            (select-keys (meta rc) [:line :col])))
        :else (walk-rc matched platform)))))

(defn- walk-rc
  "Walk a form, evaluating any CljReaderConditional records for `platform`.
   Returns a vector of 0-or-more forms (splicing support).
   Recurses into all collections and into CljSyntaxQuote / CljUnquote /
   CljUnquoteSplicing interiors so that #? inside ` is evaluated just like
   native Clojure does at reader time."
  [form platform]
  (cond
    (forms/clj-reader-conditional? form)
    (eval-rc form platform)

    ;; AST wrappers — recurse into :form; each expects a single result.
    (forms/syntax-quote? form)
    (let [inner (walk-rc (:form form) platform)]
      (case (count inner)
        0 []
        1 [(with-meta (forms/->CljSyntaxQuote (first inner)) (meta form))]
        (errors/meme-error
          "Splicing reader conditional produced multiple forms inside syntax-quote"
          (select-keys (meta form) [:line :col]))))

    (forms/unquote? form)
    (let [inner (walk-rc (:form form) platform)]
      (case (count inner)
        0 []
        1 [(with-meta (forms/->CljUnquote (first inner)) (meta form))]
        (errors/meme-error
          "Splicing reader conditional produced multiple forms inside unquote"
          (select-keys (meta form) [:line :col]))))

    (forms/unquote-splicing? form)
    (let [inner (walk-rc (:form form) platform)]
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
    ;; keys (namespaced maps), then build the real map.
    (forms/deferred-map? form)
    (let [walked (vec (mapcat #(walk-rc % platform) (:items form)))
          qual-ns (:qual-ns form)]
      (when (odd? (count walked))
        (errors/meme-error "Map must contain an even number of forms"
                           (select-keys (meta form) [:line :col])))
      (let [kvs (if (str/blank? qual-ns)
                  walked
                  ;; #:ns{…} / #::alias{…}: qualify bare keys with qual-ns,
                  ;; `_`-namespaced keys are explicitly unqualified, and
                  ;; already-namespaced keys are left untouched (cst-reader parity).
                  (mapcat (fn [[k v]]
                            [(cond
                               (and (keyword? k) (= "_" (namespace k))) (keyword (name k))
                               (and (symbol? k) (= "_" (namespace k))) (symbol (name k))
                               (and (keyword? k) (nil? (namespace k))) (keyword qual-ns (name k))
                               (and (symbol? k) (nil? (namespace k))) (symbol qual-ns (name k))
                               :else k)
                             v])
                          (partition 2 walked)))]
        ;; Reject duplicate keys post-materialization: array-map is
        ;; last-write-wins (it does NOT throw on collisions), so we mirror the
        ;; literal-map path (cst-reader/find-duplicate) and Clojure's
        ;; :read-cond :allow, which both reject duplicate keys.
        (when-let [[dup] (cst-reader/find-duplicate (take-nth 2 kvs))]
          (errors/meme-error (str "Duplicate key: " (pr-str (cst-reader/canonical-key dup)))
                             (select-keys (meta form) [:line :col])))
        [(with-meta (apply array-map kvs) (meta form))]))

    ;; Collections — rebuild via mapcat so splicing flows naturally.
    (seq? form)
    [(with-meta (apply list (mapcat #(walk-rc % platform) form)) (meta form))]

    (vector? form)
    [(with-meta (vec (mapcat #(walk-rc % platform) form)) (meta form))]

    ;; A user record — below every sentinel above, above the generic map
    ;; rebuild below, which returns an array-map and drops the type. Clojure
    ;; materialises a `#?` written inside a record literal and keeps the
    ;; record: `#user.R{:a #?(:clj 1 :cljs 2)}` reads as `#user.R{:a 1}`.
    ;;
    ;; This walker is multi-out (a `#?@` may splice 0-N), but a record's
    ;; key/value slots are fixed — a splice there cannot be honoured, so it is
    ;; refused rather than silently dropped or flattened.
    (record? form)
    (let [loc (select-keys (meta form) [:line :col])
          one (fn [x]
                (let [out (walk-rc x platform)]
                  (when-not (= 1 (count out))
                    (errors/meme-error
                      "Splicing reader conditional cannot change a record literal's fields"
                      loc))
                  (first out)))]
      [(forms/rebuild-record form one one loc)])

    (map? form)
    (let [flat (mapcat identity form)
          walked (vec (mapcat #(walk-rc % platform) flat))]
      (when (odd? (count walked))
        (errors/meme-error
          "Reader conditional in map produced odd-count key-value sequence"
          (select-keys (meta form) [:line :col])))
      ;; Reject duplicate keys after a non-splicing #? key materializes into an
      ;; existing key (array-map is last-write-wins, not throwing).
      (when-let [[dup] (cst-reader/find-duplicate (take-nth 2 walked))]
        (errors/meme-error (str "Duplicate key: " (pr-str (cst-reader/canonical-key dup)))
                           (select-keys (meta form) [:line :col])))
      [(with-meta (apply array-map walked) (meta form))])

    (set? form)
    ;; Multi-out walker (#?@ splice may produce 0-N elements per source
    ;; element). Iterate the set as-is — sets carry no source-order
    ;; metadata in the form path; lossless ordering lives on AST nodes.
    (let [walked (vec (mapcat #(walk-rc % platform) form))]
      ;; Reject duplicate elements post-materialization ((set …) silently
      ;; dedups), matching cst-reader's literal :set path and Clojure.
      (when-let [[dup] (cst-reader/find-duplicate walked)]
        (errors/meme-error (str "Duplicate key: " (pr-str (cst-reader/canonical-key dup)))
                           (select-keys (meta form) [:line :col])))
      [(with-meta (set walked) (meta form))])

    ;; Tagged literals. Portable keyword access (:tag / :form) instead of host
    ;; .-tag / .-form field interop, which throws under Babashka's GraalVM image;
    ;; unguarded so CLJS walks the interior too.
    (tagged-literal? form)
    [(tagged-literal (:tag form)
                     (let [inner (walk-rc (:form form) platform)]
                       (case (count inner)
                         0 nil
                         1 (first inner)
                         (errors/meme-error
                           "Splicing reader conditional produced multiple forms inside tagged literal"
                           {}))))]

    ;; Atom — return unchanged.
    :else [form]))

(def ^:private current-platform
  "Compile-time platform tag used as the default :platform opt."
  #?(:clj :clj :cljs :cljs))

(defn step-evaluate-reader-conditionals
  "Evaluate CljReaderConditional records in :forms for the target platform.

   Replaces each #? with its matched branch value (or removes it if no branch
   matches). Splices each #?@ match into its containing collection.
   Recurses into syntax-quote / unquote / unquote-splicing interiors, matching
   native Clojure's order where the reader evaluates #? before ` is processed.

   opts (from ctx's :opts):
     :platform — :clj, :cljs, or any platform keyword. Default: current
                 compile-time platform. Pass explicitly to materialize forms
                 for a different target (e.g. generating .cljs output on JVM).

   Reads :forms, writes :forms."
  [ctx]
  (check-contract! :step-evaluate-reader-conditionals ctx)
  (let [platform (or (get-in ctx [:opts :platform]) current-platform)]
    (assoc ctx :forms (into [] (mapcat #(walk-rc % platform)) (:forms ctx)))))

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

(defn strip-source-preamble
  "Strip a leading UTF-8 BOM (U+FEFF) followed by an optional #! shebang
   line. BOM comes first: a UTF-8 file may legally begin with a BOM before
   any shebang. Callers that want only one or the other should call the
   narrower helpers directly."
  [source]
  (-> source strip-bom strip-shebang))

(defn split-source-preamble
  "Split the leading preamble (UTF-8 BOM + optional #! shebang) off `source`,
   returning [preamble body]. `body` is exactly what strip-source-preamble
   returns; `preamble` is the removed prefix, so (str preamble body) equals
   the original source. Non-strings yield [\"\" source]. Used by callers
   (e.g. `meme format`) that parse the body but must re-emit the preamble so
   executable scripts keep their shebang/BOM."
  [source]
  (if (string? source)
    (let [body (strip-source-preamble source)]
      [(subs source 0 (- (count source) (count body))) body])
    ["" source]))

(defn run
  "Run the full pipeline: source → CST → forms."
  ([source] (run source nil))
  ([source opts]
   (-> {:source (strip-source-preamble source) :opts opts}
       step-parse
       step-read)))
