(ns meme.tools.clj.cst-reader
  "CST reader: walks CST nodes from the Pratt parser and produces plain
   Clojure forms suitable for eval. No notation metadata is attached —
   sugar (`'x`, `@x`, `#'x`, `#()`), comments, set source order, and
   namespaced-map prefixes are preserved only by the AST tier
   (`meme.tools.clj.ast.*`). Stages eval pipeline uses this reader; tooling
   that needs round-trip fidelity should consume the AST directly."
  (:require [clojure.string :as str]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.resolve :as resolve]))

;; ---------------------------------------------------------------------------
;; Top-level shebang sentinel
;; ---------------------------------------------------------------------------

(def ^:private no-match
  "Sentinel returned for top-level shebang atoms so that read-forms drops
   them from the forms vector. Historically used for reader-conditional
   no-match too; since the reader now always preserves #? as records, only
   shebang still produces this sentinel."
  ::no-match)

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- tok-loc
  "Extract {:line :col} from a token."
  [tok]
  (select-keys tok [:line :col]))

(defn- node-loc
  "Extract location from a CST node (from its first token)."
  [node]
  (or (tok-loc (or (:token node) (:open node) (:ns node)))
      {:line 1 :col 1}))

(defn canonical-key
  "Unwrap CljRaw (hex numbers, unicode-escaped chars, etc.) to its :value so
   duplicate-key detection compares resolved Clojure values, not notation.
   Plain values pass through unchanged. Public so duplicate-key error messages
   (here and in the reader-conditional stage) show the resolved value rather
   than the CljRaw wrapper record."
  [k]
  (if (forms/raw? k) (:value k) k))

(defn find-duplicate
  "Return `[element]` for the first element of coll whose canonical-key form
   appears more than once, or nil when there is none.

   The vector wrapper is the whole point: presence must not be read off the
   duplicate's own truthiness. A bare return made `(when-let [dup ...])` treat
   a duplicate `nil` or `false` as absence, so `{nil 1 nil 2}` and
   `#{false false}` were silently accepted where Clojure rejects them.
   Call sites destructure — `(when-let [[dup] (find-duplicate ks)] ...)`.

   Preserves the original element (with notation) for error reporting. Public
   so the reader-conditional materialization stage
   (meme.tools.clj.stages/walk-rc) can reuse the same duplicate detection the
   literal map/set paths use, keeping cross-notation dups (0xFF vs 255) caught."
  [coll]
  (let [freqs (frequencies (map canonical-key coll))
        dups  (filter #(> (get freqs (canonical-key %)) 1) coll)]
    (when (seq dups) [(first dups)])))

(defn- splicing-rc?
  "Is x an unmaterialized splicing reader conditional (#?@)? Only #?@ can
   change a collection's element count, so only its presence forces a map
   literal to be deferred until step-evaluate-reader-conditionals runs."
  [x]
  (and (forms/clj-reader-conditional? x) (forms/rc-splicing? x)))

(defn- check-closed!
  "Throw with :incomplete true if a delimited node has no closing token.
   The REPL uses :incomplete to distinguish multi-line continuation from errors."
  [node ctx-name]
  (when-not (:close node)
    (errors/meme-error
      (str "Unclosed " ctx-name " — expected closing delimiter")
      (assoc (node-loc node) :incomplete true))))

;; ---------------------------------------------------------------------------
;; Forward declaration
;; ---------------------------------------------------------------------------

(declare read-node)

;; ---------------------------------------------------------------------------
;; Atom resolution
;; ---------------------------------------------------------------------------

(defn- read-atom
  "Resolve an atom CST node to a Clojure value."
  [node opts]
  (let [tok (:token node)
        raw (:raw tok)
        loc (tok-loc tok)]
    (case (:type tok)
      :symbol
      (case raw
        "nil" nil
        "true" true
        "false" false
        ;; Symbol validity, matching Clojure's LispReader:
        ;;  - leading `/` is invalid except the bare `/` division symbol
        ;;    (`//`, `//a`, `/foo` are rejected).
        ;;  - a trailing `:` is never valid (`a:` → error; `a:b` is fine).
        ;;  - a trailing `/` is invalid except `/` itself and the `ns//`
        ;;    division form (`foo//`, `clojure.core//` stay valid).
        (do
          (when (or (and (str/starts-with? raw "/") (not= raw "/"))
                    (str/ends-with? raw ":")
                    (and (str/ends-with? raw "/") (not= raw "/")
                         (not (str/ends-with? raw "//"))))
            (errors/meme-error (str "Invalid token: " raw) loc))
          (symbol raw)))

      :keyword
      (if (str/starts-with? raw ":::")
        ;; Triple+ colons: always invalid
        (errors/meme-error (str "Invalid token: " raw) loc)
        (if (str/starts-with? raw "::")
          (let [body (subs raw 2)]
            (when (or (= body "") (str/starts-with? body "/") (str/ends-with? body "/"))
              (errors/meme-error (str "Invalid token: " raw) loc))
            (resolve/resolve-auto-keyword raw loc (:resolve-keyword opts)))
          (let [s (subs raw 1)]
            (cond
              ;; :/ — bare slash keyword, valid in Clojure as (keyword "/")
              (= s "/") (keyword "/")
              ;; :ns// — division keyword (ns + name "/"), e.g. :a//,
              ;; :clojure.core//. Must precede the trailing-`/` rejection.
              (and (str/ends-with? s "//")
                   (> (count s) 2)
                   (not (str/includes? (subs s 0 (- (count s) 2)) "/")))
              (keyword (subs s 0 (- (count s) 2)) "/")
              (or (= s "")                        ;; bare :
                  (str/starts-with? s "/")         ;; :/foo
                  (str/ends-with? s ":")           ;; :foo:
                  (str/ends-with? s "/")           ;; :foo/
                  (str/includes? s "::"))          ;; :a::b
              (errors/meme-error (str "Invalid token: " raw) loc)
              :else
              (let [i (str/index-of s "/")]
                (if (some? i)
                  (let [ns-part (subs s 0 i)
                        name-part (subs s (inc i))]
                    (when (or (= ns-part "") (= name-part ""))
                      (errors/meme-error (str "Invalid token: " raw) loc))
                    (keyword ns-part name-part))
                  (keyword s)))))))

      :number
      (resolve/resolve-number raw loc)

      :string
      (resolve/resolve-string raw loc)

      :char-literal
      (resolve/resolve-char raw loc)

      :regex
      (resolve/resolve-regex raw loc)

      ;; fallback
      (errors/meme-error (str "Unknown atom type: " (:type tok)) loc))))

;; ---------------------------------------------------------------------------
;; Collection reading
;; ---------------------------------------------------------------------------

(defn- splice-and-filter
  "Remove shebang sentinels from read children. Reader conditionals are
   preserved as records; no splicing happens at read time — the pipeline
   stage `step-evaluate-reader-conditionals` materializes them later."
  [items]
  (persistent!
    (reduce (fn [acc item]
              (if (identical? item no-match)
                acc
                (conj! acc item)))
            (transient []) items)))

(defn- metadatable?
  "Can metadata be attached to this value?"
  [v]
  #?(:clj (instance? clojure.lang.IObj v)
     :cljs (satisfies? IWithMeta v)))

(defn- read-children
  "Read a vector of CST child nodes into Clojure forms. Discards are read for
  their errors and then dropped by the `no-match` sentinel their branch
  returns. Splices #?@ results and filters no-match sentinels."
  [children opts]
  (splice-and-filter
    (into [] (map #(read-node % opts)) children)))

;; ---------------------------------------------------------------------------
;; Node reading
;; ---------------------------------------------------------------------------

(defn read-node
  "Read a single CST node into a Clojure form."
  [node opts]
  (let [depth (or (::depth opts) 0)]
    (when (>= depth forms/max-parse-depth)
      (errors/meme-error "Maximum nesting depth exceeded" (node-loc node))))
  (let [opts (update opts ::depth (fnil inc 0))]
  (case (:node node)
    :atom
    (let [tok (:token node)]
      (if (= :shebang (:type tok))
        no-match  ;; shebang lines are informational, produce no form
        (read-atom node opts)))

    :call
    (let [_ (check-closed! node "call")
          head (read-node (:head node) opts)
          args (read-children (:args node) opts)]
      (apply list head args))

    :list
    ;; Every sibling delimited branch reads its children and checks for a
    ;; closing delimiter. This one did neither, and `(list)` looked right for
    ;; as long as m1clj was the only consumer: `nud-empty-or-error` emits
    ;; `:list` only once it has already found the `)`, so the node is always
    ;; empty AND always closed there. Under the native Clojure grammar `:list`
    ;; is EVERY list, so the children were dropped — `(+ 1 2)` read as `()` —
    ;; and an unclosed `(` classified as complete instead of incomplete,
    ;; which is what made the m2clj REPL evaluate a lone `(`.
    (let [_ (check-closed! node "list")
          items (read-children (:children node) opts)]
      (apply list items))

    :vector
    (let [_ (check-closed! node "vector")
          items (read-children (:children node) opts)]
      (vec items))

    :bare-list
    ;; m2clj's bare-paren-as-list-literal: (x y z) at no-adjacency reads to
    ;; this CST node. Lifts to (quote (x y z)) at the form layer — semantically
    ;; equivalent to '(x y z). The parser only emits :bare-list for non-empty
    ;; bare parens; empty () still reads as :list (no quote applied).
    (let [_ (check-closed! node "list")
          items (read-children (:children node) opts)]
      (list 'quote (apply list items)))

    :map
    (let [_ (check-closed! node "map")
          items (read-children (:children node) opts)]
      (if (some splicing-rc? items)
        ;; A #?@ splice can change the entry count — defer until the eval
        ;; pipeline materializes it (step-evaluate-reader-conditionals).
        ;; Parity and duplicate-key checks happen post-materialization.
        (with-meta (forms/->CljDeferredMap (vec items) nil) (node-loc node))
        (do
          (when (odd? (count items))
            (errors/meme-error "Map must contain an even number of forms"
                               (node-loc node)))
          (let [ks (take-nth 2 items)]
            (when-let [[dup] (find-duplicate ks)]
              (errors/meme-error (str "Duplicate key: " (pr-str (canonical-key dup))) (node-loc node))))
          (apply array-map items))))

    :set
    (let [_ (check-closed! node "set")
          items (read-children (:children node) opts)]
      (when-let [[dup] (find-duplicate items)]
        (errors/meme-error (str "Duplicate key: " (pr-str (canonical-key dup))) (node-loc node)))
      (set items))

    :quote
    (list 'quote (read-node (:form node) opts))

    :deref
    (list 'clojure.core/deref (read-node (:form node) opts))

    :syntax-quote
    ;; Carries its token location, like its two siblings below. The expander
    ;; uses it as the fallback `loc` for anything inside the syntax-quote
    ;; that has no position of its own — Clojure's list spelling
    ;; `(clojure.core/unquote-splicing f)` is a plain list and carries none,
    ;; so without this its "splice not in list" error prints with no line,
    ;; no column and no caret.
    (let [form (read-node (:form node) opts)]
      (with-meta (forms/->CljSyntaxQuote form)
        (tok-loc (:token node))))

    :unquote
    (let [form (read-node (:form node) opts)]
      (with-meta (forms/->CljUnquote form)
        (tok-loc (:token node))))

    :unquote-splicing
    (let [form (read-node (:form node) opts)]
      (with-meta (forms/->CljUnquoteSplicing form)
        (tok-loc (:token node))))

    :meta
    (let [m (read-node (:meta node) opts)
          target (read-node (:target node) opts)
          ;; CljRaw only preserves source notation for the printer; in
          ;; metadata position what matters is the value it wraps, so
          ;; `^"A" x` is the ^tag "A" and `^0xFF x` is still rejected.
          m (if (forms/raw? m) (:value m) m)
          entry (cond
                  (keyword? m) {m true}
                  (symbol? m)  {:tag m}
                  (string? m)  {:tag m}
                  ;; Clojure 1.12: `^[long] f` is {:param-tags [long]}. This
                  ;; RELAXES a validation to match the reader exactly — the
                  ;; target need not be a symbol and the vector's contents are
                  ;; not checked, because Clojure checks neither. Resist adding
                  ;; validation Clojure does not have.
                  (vector? m)  {:param-tags m}
                  ;; Record sentinels satisfy map?, so every sentinel clause
                  ;; MUST sit above the (map? m) clause — otherwise the
                  ;; record's own fields are merged in as metadata. A
                  ;; deferred auto-keyword is still a keyword, so it takes
                  ;; the keyword shorthand and stays a sentinel for the
                  ;; printer and the expander.
                  (forms/deferred-auto-keyword? m) {m true}
                  ;; A `#?@` splice inside a metadata map cannot be
                  ;; materialized here: step-evaluate-reader-conditionals
                  ;; runs later and walk-rc does not descend into metadata.
                  ;; Rejecting beats silently emitting {:items […] :qual-ns …}.
                  (forms/deferred-map? m)
                  (errors/meme-error
                    "#?@ splicing is not supported inside metadata"
                    (node-loc node))
                  (map? m)     m
                  :else
                  (errors/meme-error
                    (str "Metadata must be a keyword, symbol, string, or map — got " (pr-str m))
                    (node-loc node)))]
      (when-not (metadatable? target)
        (errors/meme-error
          (str "Metadata cannot be applied to " (pr-str target))
          (node-loc node)))
      (vary-meta target merge entry))

    :var-quote
    (let [form (read-node (:form node) opts)]
      (when-not (symbol? form)
        (errors/meme-error
          (str "#' (var-quote) requires a symbol — got " (pr-str form))
          (node-loc node)))
      (list 'var form))

    :discard
    ;; Clojure's reader READS the form behind `#_` with the full reader and
    ;; only then throws it away, so an error inside a discard is still an
    ;; error. Filtering the node out BEFORE reading it made `#_do(` look like
    ;; a complete top-level unit: the REPL returned to the prompt and then
    ;; evaluated the following line, although that line was inside the
    ;; discard. Read for effect, then yield the sentinel so
    ;; `splice-and-filter` drops it — the discard still produces no form.
    ;; `:discarded-forms` are the operands of a stacked `#_#_ a b`; they are
    ;; discarded too, and they are validated for the same reason.
    (do (run! #(read-node % opts) (:discarded-forms node))
        (read-node (:form node) opts)
        no-match)

    :tagged
    (let [tag-raw (:raw (:token node))
          tag-sym (symbol (subs tag-raw 1))  ;; strip leading #
          form (read-node (:form node) opts)]
      (resolve/resolve-tagged-literal tag-sym form (node-loc node)))

    :anon-fn
    (let [_ (check-closed! node "anonymous function")
          _ (when (::in-anon-fn opts)
              (errors/meme-error "Nested #() are not allowed" (node-loc node)))
          body (read-children (:children node) (assoc opts ::in-anon-fn true))]
      (when (empty? body)
        (errors/meme-error "#() requires a body" (node-loc node)))
      (let [body-form (if (= 1 (count body))
                        (first body)
                        (apply list 'do body))
            ;; Deep walkers: nested #() is rejected above, so any (fn …) inside
            ;; this body is a user fn whose % belongs to THIS #() (Clojure's
            ;; #() scoping). The skipping variants would mis-scope such a %.
            invalid (forms/find-invalid-percent-symbols-deep body-form)
            _ (when (some? invalid)
                (errors/meme-error
                  (str "Invalid % parameter: " invalid)
                  (node-loc node)))
            normalized (forms/normalize-bare-percent-deep body-form)
            params (forms/find-percent-params-deep normalized)
            fn-params (forms/build-anon-fn-params params)]
        (list 'fn fn-params normalized)))

    :namespaced-map
    (let [_ (check-closed! node "namespaced map")
          ns-raw (:raw (:ns node))
          auto-resolve? (str/starts-with? ns-raw "#::")
          ;; #:ns → "ns", #::alias → "alias" (used for key qualification only;
          ;; the user's prefix choice is captured in the AST, not here).
          ns-name (if auto-resolve? (subs ns-raw 3) (subs ns-raw 2))
          _ (when (and (str/blank? ns-name) (not auto-resolve?))
              (errors/meme-error "Namespaced map must specify a namespace"
                                 (node-loc node)))
          ;; #::alias resolves the alias to its target namespace; bare #::{}
          ;; resolves to the current ns — both only when a live :resolve-keyword
          ;; is present, which every eval path now supplies. #:ns uses the
          ;; literal namespace. With no resolver — resolver-less tooling, which
          ;; has no namespace to resolve against — the prefix stays unqualified,
          ;; the same asymmetry #::alias already had.
          qual-ns (cond
                    (and auto-resolve? (not (str/blank? ns-name)))
                    (resolve/resolve-namespaced-map-alias
                      ns-name (:resolve-keyword opts) (node-loc node))
                    (and auto-resolve? (:resolve-keyword opts))
                    (resolve/resolve-namespaced-map-alias
                      ns-name (:resolve-keyword opts) (node-loc node))
                    :else ns-name)
          items (read-children (:children node) opts)]
      (if (some splicing-rc? items)
        ;; Defer #?@-completed namespaced maps; walk-rc materializes, then
        ;; qualifies keys with qual-ns and checks parity post-splice.
        (with-meta (forms/->CljDeferredMap (vec items) qual-ns) (node-loc node))
        (let [_ (when (odd? (count items))
                  (errors/meme-error "Namespaced map must contain even number of forms"
                                     (node-loc node)))
              pairs (partition 2 items)
              qualify-key (fn [k]
                            (cond
                              ;; `_` namespace = explicit unqualify directive:
                              ;; #:foo{:_/a 1} → {:a 1}. Clojure-compatible.
                              ;; Symbol keys qualify/unqualify symmetrically
                              ;; with keyword keys, matching Clojure's reader.
                              (and (keyword? k) (= "_" (namespace k)))
                              (keyword (name k))
                              (and (symbol? k) (= "_" (namespace k)))
                              (symbol (name k))
                              (and (keyword? k) (nil? (namespace k))
                                   (not (str/blank? qual-ns)))
                              (keyword qual-ns (name k))
                              (and (symbol? k) (nil? (namespace k))
                                   (not (str/blank? qual-ns)))
                              (symbol qual-ns (name k))
                              :else k))
              qualified-ks (mapv (comp qualify-key first) pairs)
              _ (when-let [[dup] (find-duplicate qualified-ks)]
                  (errors/meme-error (str "Duplicate key: " (pr-str (canonical-key dup))) (node-loc node)))
              resolved (into (array-map)
                             (map (fn [k [_ v]] [k v]) qualified-ks pairs))]
          resolved)))

    :reader-cond
    ;; The reader always preserves #?/#?@ as CljReaderConditional records.
    ;; Platform materialization happens in step-evaluate-reader-conditionals.
    ;; Odd-count validation also lives there — the reader emits the record
    ;; shape faithfully regardless of whether the branches are well-formed.
    (let [_ (check-closed! node "reader conditional")
          items (read-children (:children node) opts)
          splicing? (:splicing? node)]
      (forms/make-reader-conditional (apply list items) splicing?))

    :error
    (let [msg (or (:message node) "Parse error")
          loc (node-loc node)
          eof? (or (str/includes? msg "end of input")
                   (str/includes? msg "Unexpected end"))]
      (errors/meme-error msg (cond-> loc eof? (assoc :incomplete true))))

    ;; Unknown node type
    (errors/meme-error (str "Unknown CST node: " (:node node)) (node-loc node)))))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn read-forms
  "Read a vector of CST nodes into a vector of Clojure forms.
   Discards are read (so an error inside one is still an error) and then
   dropped along with the no-match sentinels, and #?@ results are spliced."
  ([cst] (read-forms cst nil))
  ([cst opts]
   (let [forms (splice-and-filter
                 (into [] (map #(read-node % opts)) cst))]
     (if-let [trailing (:trivia/after (meta cst))]
       (let [ws (apply str (map :raw trailing))]
         (with-meta forms {:trailing-ws ws}))
       forms))))
