(ns meme.tools.clj.ast.lower
  "Lower an AST to plain Clojure forms. With `ast.build`, this is the reader:
   every path from source to forms — `m1clj->forms`, `clj->forms`,
   `stages/step-read`, and so the runner, the REPL and the loader — goes
   source → CST → AST → here.

   Produces eval-ready forms — no notation metadata. Sugar, comments,
   set source order, and namespaced-map prefixes live only in the AST
   tier; tooling that needs them should consume the AST directly via
   `m1clj-lang.api/m1clj->ast`. The form path is intentionally lossy.

   Resolved here, not in build:
   - `::keyword` resolution via `:resolve-keyword` opt
   - tagged literal resolution via host data-readers
   - anon-fn percent-param normalization
   - namespaced-map key qualification
   - duplicate-key / odd-count map validation"
  (:require [clojure.string :as str]
            [meme.tools.clj.ast.nodes :as nodes
             #?@(:cljs [:refer [CljSymbol CljAnonFn]])]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.resolve :as resolve])
  #?(:clj (:import [meme.tools.clj.ast.nodes
                    CljSymbol CljAnonFn])))

(defprotocol Lowerable
  (-lower [node opts] "Lower this AST node to a Clojure form."))

(declare ast->form)

(defn- lower-discards!
  "Lower the discards riding in `trivia` for their ERRORS, then drop them.

   Clojure's reader reads the form behind `#_` with the full reader and only
   then throws it away, so `#_{:a 1 :a 2}` is a duplicate-key error wherever
   it is written — between a prefix and its operand, before a closing
   delimiter, at the end of the file — and `#_do(` is incomplete to the
   REPL. A discard is trivia, so every node lowers the ones it carries."
  [trivia opts]
  (run! #(ast->form % opts) (nodes/discards trivia)))

(defn ast->form
  "Lower a single AST node to a Clojure form."
  ([node] (ast->form node nil))
  ([node opts]
   (lower-discards! (:trivia node) opts)
   (lower-discards! (:close-trivia node) opts)
   (-lower node opts)))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- metadatable? [v]
  #?(:clj (instance? clojure.lang.IObj v)
     :cljs (satisfies? IWithMeta v)))

(defn canonical-key
  "Unwrap CljRaw (hex numbers, unicode-escaped chars, etc.) to its :value so
   duplicate-key detection compares resolved Clojure values, not notation.
   Plain values pass through unchanged. Public so duplicate-key error
   messages (here and in the reader-conditional stage) show the resolved
   value rather than the CljRaw wrapper record."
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

   Keys compare as in a hash set, which is how Clojure's reader compares them:
   identity first, then equality. NaN is not equal to itself, so counting keys
   and looking each count up again missed it — `(> nil 1)` threw for a single
   `##NaN` (M5) — and an array map's lookup never tests identity at all. Two
   `##NaN` are one key on the JVM because the resolver reads every `##NaN` as
   one box, as Clojure's reader does; on ClojureScript they are two.

   Preserves the original element (with notation) for error reporting. Public
   so the reader-conditional stage (`meme.tools.clj.stages`) checks the maps
   and sets it materializes the same way, cross-notation dups (0xFF vs 255)
   included."
  [coll]
  (let [[_ dup-ks] (reduce (fn [[seen dups] k]
                             (if (contains? seen k) [seen (conj dups k)] [(conj seen k) dups]))
                           [#{} #{}] (map canonical-key coll))]
    (when (seq dup-ks)
      (some #(when (contains? dup-ks (canonical-key %)) [%]) coll))))

(defn- lower-children
  "Lower a vec of AST children to forms. A discard is never a child."
  [children opts]
  (mapv #(ast->form % opts) children))

;; ---------------------------------------------------------------------------
;; Per-record lowering bodies — kept as plain defns so the dispatch stays
;; small. extend-protocol below wires them in.
;; ---------------------------------------------------------------------------

(defn- lower-symbol [n]
  (if (:ns n) (symbol (:ns n) (:name n)) (symbol (:name n))))

(defn- lower-keyword [n opts]
  (let [{:keys [name ns auto-resolve?]} n]
    (if auto-resolve?
      (let [raw (str "::" (when ns (str ns "/")) name)]
        (resolve/resolve-auto-keyword raw (:pos n) (:resolve-keyword opts)))
      (if ns (keyword ns name) (keyword name)))))

(defn- lower-number [n]
  (let [v (resolve/resolve-number (:raw n) (:pos n))]
    (if (forms/raw? v) v (:value n))))

(defn- lower-string [n] (:value n))

(defn- lower-char [n]
  (let [v (resolve/resolve-char (:raw n) (:pos n))]
    (if (forms/raw? v) v (:value n))))

(defn- lower-regex [n]
  (let [raw (str "#\"" (:pattern n) "\"")]
    (resolve/resolve-regex raw (:pos n))))

(defn- lower-nil [_] nil)

(defn- lower-bool [n] (:value n))

(defn- lower-list [n opts]
  (let [items (lower-children (:children n) opts)]
    (if (empty? items) (list) (apply list items))))

(defn- lower-vector [n opts]
  (vec (lower-children (:children n) opts)))

(defn- lower-map [n opts]
  (let [items (vec (mapcat (fn [pair] (lower-children pair opts)) (:pairs n)))]
    (if (some forms/splice? items)
      (forms/deferred-map items nil (:pos n))
      (do
        (when (odd? (count items))
          (errors/meme-error "Map must contain an even number of forms" (:pos n)))
        (let [ks (take-nth 2 items)]
          (when-let [[dup] (find-duplicate ks)]
            (errors/meme-error (str "Duplicate key: " (pr-str (canonical-key dup))) (:pos n))))
        (apply array-map items)))))

(defn- lower-set [n opts]
  (let [items (lower-children (:children n) opts)]
    (when-let [[dup] (find-duplicate items)]
      (errors/meme-error (str "Duplicate key: " (pr-str (canonical-key dup))) (:pos n)))
    (set items)))

(defn- lower-quote [n opts]
  (list 'quote (ast->form (:form n) opts)))

(defn- lower-deref [n opts]
  (list 'clojure.core/deref (ast->form (:form n) opts)))

(defn- lower-var [n opts]
  (let [inner (ast->form (:form n) opts)]
    (when-not (symbol? inner)
      (errors/meme-error
        (str "#' (var-quote) requires a symbol — got " (pr-str inner))
        (:pos n)))
    (list 'var inner)))

(defn- lower-syntax-quote [n opts]
  ;; Carries its position, like the two unquote lowerings below, so the
  ;; expander has a fallback `loc` for anything inside the syntax-quote that
  ;; has no position of its own.
  (with-meta (forms/->CljSyntaxQuote (ast->form (:form n) opts))
    (or (:pos n) {})))

(defn- lower-unquote [n opts]
  (with-meta (forms/->CljUnquote (ast->form (:form n) opts))
    (or (:pos n) {})))

(defn- lower-unquote-splicing [n opts]
  (with-meta (forms/->CljUnquoteSplicing (ast->form (:form n) opts))
    (or (:pos n) {})))

(defn- ast-symbol-type
  "If `node` is a CljSymbol naming a `%` placeholder, return its type
   (:bare, :rest, or the integer N). Otherwise nil."
  [node]
  (when (instance? CljSymbol node)
    (forms/percent-param-type
      (if (:ns node)
        (symbol (:ns node) (:name node))
        (symbol (:name node))))))

(defn- ast-invalid-percent
  "If `node` is a CljSymbol whose name looks like a `%` param but isn't
   a valid one (`%-1`, `%foo`, `%1a`, …), return the string. Otherwise nil."
  [node]
  (when (instance? CljSymbol node)
    (let [s (if (:ns node)
              (symbol (:ns node) (:name node))
              (symbol (:name node)))]
      (when (forms/invalid-percent-symbol? s) (:name node)))))

(defn- walk-anon-fn-body-ast
  "Recurse through the AST under an `#()` body, calling `visit` on every
   non-collection node. Stops at nested `CljAnonFn` boundaries — those
   percent params and bare `%`s belong to the inner `#()`, not us.

   `visit` is called for its side effects only; this helper does not
   rebuild the tree. Use the AST tier when scoping matters: the form
   tier (`walk-anon-fn-body`) uses `(fn …)` as a boundary, which can't
   distinguish a user-written `(fn …)` from a nested `#()` lowering."
  [visit body]
  ((fn walk [node]
     (cond
       (instance? CljAnonFn node) nil
       (satisfies? nodes/AstNode node)
       (do (visit node)
           (run! walk (nodes/children node))
           ;; Clojure reads a discarded form in full, so a `%` in it is an
           ;; argument: `#(f #_%2 %1)` takes two.
           (run! walk (nodes/discards (:trivia node)))
           (run! walk (nodes/discards (:close-trivia node))))
       :else (visit node)))
   body))

(defn- collect-ast-percent-params
  "Collect `%` types from an AST body — see `walk-anon-fn-body-ast` for
   scoping. Real-world repro of why the AST tier is needed:
   `#(reduce (fn [_ p] (parser %)) … xs)` (malli core.cljc) — the inner
   user-written `(fn …)`'s body's `%` belongs to the OUTER `#()`."
  [body]
  (let [result (volatile! #{})]
    (walk-anon-fn-body-ast
      (fn [node]
        (when-let [p (ast-symbol-type node)] (vswap! result conj p)))
      body)
    @result))

(defn- find-invalid-ast-percent
  "First invalid `%`-shaped symbol encountered in `body` (within the
   outer `#()`'s scope). Returns the string name or nil."
  [body]
  (let [result (volatile! nil)]
    (walk-anon-fn-body-ast
      (fn [node]
        (when (and (nil? @result) (ast-invalid-percent node))
          (vreset! result (ast-invalid-percent node))))
      body)
    @result))

(defn- normalize-bare-percent-ast
  "Rewrite the AST so every CljSymbol named `%` (in this `#()`'s scope)
   becomes `%1`. Returns a new AST with the same shape. Stops at nested
   `CljAnonFn` boundaries."
  [body]
  ((fn walk [node]
     (cond
       (instance? CljAnonFn node) node

       (and (instance? CljSymbol node)
            (= "%" (:name node))
            (nil? (:ns node)))
       (assoc node :name "%1")

       (satisfies? nodes/AstNode node)
       (let [cs (nodes/children node)]
         (if (seq cs)
           (nodes/rebuild node (mapv walk cs))
           node))

       :else node))
   body))

(defn anon-fn-signature
  "{:params [...] :body <AST>} of a `CljAnonFn`: the parameter vector, and the
   body with a bare `%` renamed `%1`. The `#()`'s scope is its body and the
   discards written before its `)`; Clojure reads a discarded form in full,
   so a `%` in one is a parameter. Public so a printer that writes a `#()` as
   `(fn* …)` builds the same function the reader does."
  [n]
  (let [close-discards (nodes/discards (:close-trivia n))
        _ (when-let [bad (some find-invalid-ast-percent (cons (:body n) close-discards))]
            (errors/meme-error (str "Invalid % parameter: " bad) (:pos n)))
        normalized-body (normalize-bare-percent-ast (:body n))
        params (reduce into (collect-ast-percent-params normalized-body)
                       (map collect-ast-percent-params close-discards))]
    {:params (forms/build-anon-fn-params params) :body normalized-body}))

(defn- lower-anon-fn
  "`fn*`, the special form Clojure's own reader emits — not `fn`. `fn` is a
   macro and resolves like any symbol, so a namespace that excludes it and
   defines its own, or a local named `fn`, captured every `#()` written under
   it. The parameters are plain symbols, so nothing `fn` adds is used."
  [n opts]
  (let [{:keys [params body]} (anon-fn-signature n)]
    (list 'fn* params (ast->form body opts))))

(defn- lower-tagged [n opts]
  (let [tag (symbol (:tag n))
        form (ast->form (:form n) opts)]
    (resolve/resolve-tagged-literal tag form (:pos n))))

(defn- lower-reader-cond [n opts]
  (let [items (vec (mapcat (fn [pair] (lower-children pair opts)) (:pairs n)))]
    (forms/make-reader-conditional (apply list items) (:splicing? n))))

(defn- meta-entry
  "The metadata map one `^` marker's lowered value `m` contributes."
  [m pos]
  ;; CljRaw only preserves source notation for the printer; in metadata
  ;; position what matters is the value it wraps, so `^"A" x` is the
  ;; ^tag "A" and `^0xFF x` is still rejected.
  (let [m (if (forms/raw? m) (:value m) m)]
    (cond
      (keyword? m) {m true}
      (symbol? m) {:tag m}
      (string? m) {:tag m}
      ;; Clojure 1.12: `^[long] f` is {:param-tags [long]}. Relaxes a
      ;; validation to match the reader; Clojure checks neither the target's
      ;; type nor the vector's contents.
      (vector? m) {:param-tags m}
      ;; Record sentinels satisfy map?, so every sentinel clause MUST sit
      ;; above the (map? m) clause — otherwise the record's own fields are
      ;; merged in as metadata. A deferred auto-keyword is still a keyword, so
      ;; it takes the keyword shorthand and stays a sentinel for the printer
      ;; and the expander.
      (forms/deferred-auto-keyword? m) {m true}
      ;; In tooling forms a syntax-quote, an unquote and (on ClojureScript) a
      ;; reader conditional are records too. Clojure reads a list there, or
      ;; under `:preserve` a ReaderConditional, and refuses each (G6-2).
      (or (forms/syntax-quote? m) (forms/unquote? m) (forms/unquote-splicing? m)
          (forms/clj-reader-conditional? m))
      (errors/meme-error
        (str "Metadata must be a keyword, symbol, string, or map — got "
             (cond (forms/syntax-quote? m) "a syntax-quote"
                   (forms/clj-reader-conditional? m) (pr-str m)
                   :else "an unquote"))
        pos)
      ;; A `#?@` inside a metadata map cannot be spliced: the stage that
      ;; splices does not walk metadata (C3). Refused rather than merged as
      ;; the record's own fields (AST-12).
      (forms/deferred-map? m)
      (errors/meme-error "#?@ splicing is not supported inside metadata" pos)
      (map? m)    m
      :else
      (errors/meme-error
        (str "Metadata must be a keyword, symbol, string, or map — got " (pr-str m))
        pos))))

(defn- lower-meta [n opts]
  ;; Clojure's reader reads each marker's metadata and checks it before it
  ;; reads what follows, outermost marker first, and reads the target last
  ;; (AST-10): `^{:a 1 :a 2} {:b 1 :b 2}` is a duplicate `:a`. `:chain` runs
  ;; innermost first, so it is lowered in reverse. The entries still merge in
  ;; chain order: on a conflict the outer marker wins, as in Clojure.
  (let [entries (reverse (map #(meta-entry (ast->form % opts) (:pos n))
                              (reverse (:chain n))))
        target (ast->form (:target n) opts)]
    ;; A number or a character written in a notation is a `CljRaw` in tooling
    ;; forms, and a `::kw` read without a resolver a `CljAutoKeyword`: records,
    ;; so they would take metadata that the value they stand for cannot
    ;; (G6-3). `^:k 255` and `^:k 0xFF` are refused alike.
    (when (or (forms/raw? target) (forms/deferred-auto-keyword? target)
              (not (metadatable? target)))
      (errors/meme-error
        (str "Metadata cannot be applied to "
             (cond (forms/raw? target) (:raw target)
                   (forms/deferred-auto-keyword? target) (forms/deferred-auto-keyword-raw target)
                   :else (pr-str target)))
        (:pos n)))
    (vary-meta target merge (reduce merge entries))))

(defn- lower-qualified-map
  "`items` of a `#:ns{…}` with no `#?@` among them, as a map whose bare keys
   carry `qual-ns`."
  [items qual-ns pos]
  (let [_ (when (odd? (count items))
            (errors/meme-error "Namespaced map must contain even number of forms" pos))
        pairs (partition 2 items)
        qualify-key (fn [k]
                      (cond
                        ;; `_` namespace = explicit unqualify directive:
                        ;; #:foo{:_/a 1} → {:a 1}. Clojure-compatible.
                        ;; Symbol keys qualify/unqualify symmetrically with
                        ;; keyword keys, matching Clojure's reader.
                        (and (keyword? k) (= "_" (namespace k)))
                        (keyword (clojure.core/name k))
                        (and (symbol? k) (= "_" (namespace k)))
                        (symbol (clojure.core/name k))
                        (and (keyword? k) (nil? (namespace k))
                             (not (str/blank? qual-ns)))
                        (keyword qual-ns (clojure.core/name k))
                        (and (symbol? k) (nil? (namespace k))
                             (not (str/blank? qual-ns)))
                        (symbol qual-ns (clojure.core/name k))
                        :else k))
        qualified-ks (mapv (comp qualify-key first) pairs)
        _ (when-let [[dup] (find-duplicate qualified-ks)]
            (errors/meme-error (str "Duplicate key: " (pr-str (canonical-key dup))) pos))]
    (into (array-map)
          (map (fn [k [_ v]] [k v]) qualified-ks pairs))))

(defn- lower-namespaced-map [n opts]
  (let [{:keys [ns auto-resolve? inner]} n
        ;; #::alias resolves the alias to its target namespace; bare #::{}
        ;; resolves to the current ns — both only when a live :resolve-keyword
        ;; is present. #:ns uses the literal namespace. Without a resolver the
        ;; prefix stays unqualified.
        qual-ns (cond
                  (and auto-resolve? (not (str/blank? ns)))
                  (resolve/resolve-namespaced-map-alias ns (:resolve-keyword opts) (:pos n))
                  (and auto-resolve? (:resolve-keyword opts))
                  (resolve/resolve-namespaced-map-alias ns (:resolve-keyword opts) (:pos n))
                  :else ns)
        items (vec (mapcat (fn [pair] (lower-children pair opts)) (:pairs inner)))]
    (if (some forms/splice? items)
      (forms/deferred-map items qual-ns (:pos n))
      (lower-qualified-map items qual-ns (:pos n)))))

;; ---------------------------------------------------------------------------
;; Protocol wiring — single extend-protocol form using reader-conditional
;; class refs (FQN on JVM, ns-aliased on CLJS).
;; ---------------------------------------------------------------------------

(extend-protocol Lowerable
  #?(:clj meme.tools.clj.ast.nodes.CljSymbol :cljs nodes/CljSymbol)
  (-lower [n _] (lower-symbol n))

  #?(:clj meme.tools.clj.ast.nodes.CljKeyword :cljs nodes/CljKeyword)
  (-lower [n opts] (lower-keyword n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljNumber :cljs nodes/CljNumber)
  (-lower [n _] (lower-number n))

  #?(:clj meme.tools.clj.ast.nodes.CljString :cljs nodes/CljString)
  (-lower [n _] (lower-string n))

  #?(:clj meme.tools.clj.ast.nodes.CljChar :cljs nodes/CljChar)
  (-lower [n _] (lower-char n))

  #?(:clj meme.tools.clj.ast.nodes.CljRegex :cljs nodes/CljRegex)
  (-lower [n _] (lower-regex n))

  #?(:clj meme.tools.clj.ast.nodes.CljNil :cljs nodes/CljNil)
  (-lower [n _] (lower-nil n))

  #?(:clj meme.tools.clj.ast.nodes.CljBool :cljs nodes/CljBool)
  (-lower [n _] (lower-bool n))

  #?(:clj meme.tools.clj.ast.nodes.CljList :cljs nodes/CljList)
  (-lower [n opts] (lower-list n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljVector :cljs nodes/CljVector)
  (-lower [n opts] (lower-vector n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljMap :cljs nodes/CljMap)
  (-lower [n opts] (lower-map n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljSet :cljs nodes/CljSet)
  (-lower [n opts] (lower-set n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljQuote :cljs nodes/CljQuote)
  (-lower [n opts] (lower-quote n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljDeref :cljs nodes/CljDeref)
  (-lower [n opts] (lower-deref n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljVar :cljs nodes/CljVar)
  (-lower [n opts] (lower-var n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljSyntaxQuote :cljs nodes/CljSyntaxQuote)
  (-lower [n opts] (lower-syntax-quote n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljUnquote :cljs nodes/CljUnquote)
  (-lower [n opts] (lower-unquote n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljUnquoteSplicing :cljs nodes/CljUnquoteSplicing)
  (-lower [n opts] (lower-unquote-splicing n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljAnonFn :cljs nodes/CljAnonFn)
  (-lower [n opts] (lower-anon-fn n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljDiscard :cljs nodes/CljDiscard)
  ;; Reached from `lower-discards!`: the form is lowered for its errors.
  (-lower [n opts] (ast->form (:form n) opts) nil)

  #?(:clj meme.tools.clj.ast.nodes.CljTagged :cljs nodes/CljTagged)
  (-lower [n opts] (lower-tagged n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljReaderCond :cljs nodes/CljReaderCond)
  (-lower [n opts] (lower-reader-cond n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljMeta :cljs nodes/CljMeta)
  (-lower [n opts] (lower-meta n opts))

  #?(:clj meme.tools.clj.ast.nodes.CljNamespacedMap :cljs nodes/CljNamespacedMap)
  (-lower [n opts] (lower-namespaced-map n opts))

  ;; CljRoot is a multi-form container, not a form. ast->form on a root
  ;; is a category error; the caller wanted ast->forms.
  #?(:clj meme.tools.clj.ast.nodes.CljRoot :cljs nodes/CljRoot)
  (-lower [_ _]
    (throw (ex-info "ast->form on CljRoot — use ast->forms for the multi-form container"
                    {:type ::root-lowered-as-form}))))

;; ---------------------------------------------------------------------------
;; Top-level
;; ---------------------------------------------------------------------------

(defn ast->forms
  "Lower a CljRoot to a vector of Clojure forms.

  The discards after the last form are lowered for their errors and then
  dropped, and :trailing-ws metadata is attached when the root carries
  trailing trivia."
  ([root] (ast->forms root nil))
  ([root opts]
   (let [children (:children root)
         forms (lower-children children opts)]
     (lower-discards! (:trailing-trivia root) opts)
     (if-let [trailing (seq (remove #(= :discard (:type %)) (:trailing-trivia root)))]
       (let [ws (apply str (map :raw trailing))]
         (with-meta forms {:trailing-ws ws}))
       forms))))
