(ns jolt-lang.printer
  "jolt-lang printer: Clj* AST or plain Clojure forms → Doc trees.

   A copy of `clj-lang.printer`, sovereign as each guest's printer is. One
   difference: a dispatch macro's character is written against a form that
   begins with a delimiter, `#$\"a ~{x}\"`, where Clojure writes a tagged
   literal with a space (`tagged-separator`).

   Builds Wadler-Lindig Doc trees handling native Clojure S-expression
   syntax (call notation, sugar, metadata, comments).

   The lossless path is AST: the AST tier captures notation (sugar form,
   namespace prefix, raw spelling, leading trivia) as record fields, so
   `format-clj` reconstructs the user's original syntax. Plain forms
   (the `forms->clj` path) are printed structurally — sugar collapses,
   comments are dropped, and sets render in hash order.
   Tooling that wants round-trip fidelity must consume AST.

   The printer is parameterized by a *style map* that controls layout
   policy (head-line-args, definition-form spacing, pair grouping,
   binding layout). Formatters own style: canon passes a full style,
   flat passes nil for true pass-through. See `to-doc` for the public
   entry point."
  (:require [clojure.string :as str]
            [meme.tools.render :as render]
            [meme.tools.clj.values :as values]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.ast.nodes :as nodes
             #?@(:cljs [:refer [CljSymbol CljKeyword CljNumber CljString
                                CljChar CljRegex CljNil CljBool
                                CljList CljVector CljMap CljSet
                                CljQuote CljDeref CljVar
                                CljSyntaxQuote CljUnquote CljUnquoteSplicing
                                CljAnonFn CljDiscard
                                CljTagged CljReaderCond CljMeta CljNamespacedMap]])]
            [meme.tools.clj.ast.lower :as ast-lower]
            [jolt-lang.form-shape :as form-shape])
  #?(:clj (:import [meme.tools.clj.ast.nodes
                    CljSymbol CljKeyword CljNumber CljString
                    CljChar CljRegex CljNil CljBool
                    CljList CljVector CljMap CljSet
                    CljQuote CljDeref CljVar
                    CljSyntaxQuote CljUnquote CljUnquoteSplicing
                    CljAnonFn CljDiscard
                    CljTagged CljReaderCond CljMeta CljNamespacedMap])))

(def ^:private dispatch-chars
  "The characters Jolt's `#` dispatch table is open to
   (`jolt-lang.grammar/dispatch-chars`; not required, so the printer
   depends on no reader)."
  #{"$" "%" "&" "*" "+" "-" "." "/" "<" ">" "@" "[" "`" "|" "~"})

(defn- tagged-separator
  "What goes between `#tag` and its form. A space, as Clojure prints a tagged
   literal, unless the tag is a dispatch macro's character and the form
   begins with a delimiter that ends a symbol: `#$\"…\"`, `#%[1]`, `#%{…}`,
   `#%(…)`. Without the space a tag of one dispatch character still ends
   where it did, so the text reads back the same whether the character was
   declared or not. Before anything else it would not: `#%foo` is a tag
   `%foo`, and so is `#%#{1}` a tag `%#`, since `#` is a symbol character.
   Trivia the form carries (a comment, a `#_`) is written in front of it, so
   a form with any keeps the space too: `#%#_x [1]` is a tag `%#_x`."
  [tag form]
  (if (and (contains? dispatch-chars (str tag))
           (if (record? form)
             ;; An AST node, or a record in a tooling form (a `CljRaw`); a
             ;; record is a map, so this comes first.
             (and (empty? (:trivia form))
                  (or (instance? CljString form) (instance? CljVector form)
                      (instance? CljMap form) (instance? CljList form)))
             (or (string? form) (vector? form) (map? form))))
    ""
    " "))

;; ---------------------------------------------------------------------------
;; Comment extraction
;;
;; Comments live on AST node `:trivia` in the lossless path; plain forms
;; carry no comment information. `join-with-trailing-comments` is reused by
;; canon for the trailing-comment hand-off from `format-clj`, which
;; threads trailing trivia from the AST root onto the children vec as
;; `:trailing-ws` metadata.
;; ---------------------------------------------------------------------------

(defn- comment-lines-from-ws
  "Pull trimmed comment lines out of a raw whitespace/comment string."
  [ws]
  (when ws
    (let [lines (str/split ws #"\r?\n|\r")]
      (not-empty (mapv str/triml (filterv #(re-find #"^\s*;" %) lines))))))

(defn join-with-trailing-comments
  "Join formatted form strings with blank lines. Appends trailing comments
   from :trailing-ws metadata on the forms sequence."
  [format-fn forms]
  (let [entries (:trailing-trivia (meta forms))
        ;; What follows the last form: its comments and discards, in order,
        ;; from the AST path; from the forms path, which carries no discards,
        ;; the comment lines of the trailing whitespace.
        trailing-comments
        (if entries
          ;; A BOM is the first character of the line it is on, not a line.
          (let [bom (when (= :bom (:type (first entries))) (:raw (first entries)))
                lines (into [] (keep (fn [t]
                                       (case (:type t)
                                         :comment (str/triml (str/trim-newline (:raw t)))
                                         :discard (format-fn (:node t))
                                         :shebang (:raw t)
                                         nil)))
                            (cond-> entries bom rest))]
            (not-empty (cond (nil? bom) lines
                             (seq lines) (update lines 0 #(str bom %))
                             :else [bom])))
          (some-> (:trailing-ws (meta forms)) comment-lines-from-ws))
        body (str/join "\n\n" (map format-fn forms))]
    (if trailing-comments
      (let [comment-str (str/join "\n" trailing-comments)]
        (if (str/blank? body)
          comment-str
          (str body "\n\n" comment-str)))
      body)))

(defn- ast-comments
  "Extract trimmed comment lines from an AST node's :trivia, or nil.
   Returns nil for non-AST values."
  [node]
  (when (and (some? node)
             #?(:clj  (instance? meme.tools.clj.ast.nodes.AstNode node)
                :cljs (satisfies? nodes/AstNode node))
             (seq (:trivia node)))
    (let [comments (filterv #(= :comment (:type %)) (:trivia node))]
      (when (seq comments)
        (mapv (fn [t] (str/triml (str/trim-newline (:raw t)))) comments)))))

(defn- comment-doc
  "Build a Doc that emits comment lines followed by a hardline.
   Each comment line is on its own line."
  [comments]
  (reduce (fn [acc c]
            (render/doc-cat acc (render/text c) render/hardline))
          nil
          comments))

(defn- ast-node? [x]
  (and (some? x)
       #?(:clj  (instance? meme.tools.clj.ast.nodes.AstNode x)
          :cljs (satisfies? nodes/AstNode x))))

(defn- written?
  "A trivia entry a writer writes back: a comment, a discard, a shebang or a
   BOM. Whitespace is layout, the writer's own."
  [t]
  (contains? #{:comment :discard :shebang :bom} (:type t)))

(defn- written-trivia
  "The comments, discards, shebang and BOM among an AST node's trivia entries under `k`
   (`:trivia` or `:close-trivia`), in the order they were written, or nil."
  [node k]
  (when (ast-node? node)
    (not-empty (filterv written? (get node k)))))

(defn- comment-text [t] (str/triml (str/trim-newline (:raw t))))

(declare to-doc-inner)

(defn- close-comment-doc
  "Doc placed inside a collection's nest immediately before its closing
   delimiter, for what was written there: comments, each on its own line,
   and discards, in the order they were written. After a comment a hardline
   lands the delimiter on its own line (aligned with the children); after a
   discard the delimiter hugs it. Returns nil when there is none — callers
   keep their original hugging / line0 close geometry.

   The hardlines force the enclosing group to break, so a close comment is
   never silently dropped (mirrors leading-comment behaviour)."
  [node ctx]
  (when-let [entries (written-trivia node :close-trivia)]
    (let [[doc last-type]
          (reduce (fn [[acc prev] t]
                    (if (= :comment (:type t))
                      [(render/doc-cat acc render/hardline (render/text (comment-text t))) :comment]
                      [(render/doc-cat acc
                                       (cond (= :comment prev) render/hardline
                                             (or acc (seq (nodes/children node))) render/line)
                                       (to-doc-inner (:node t) ctx))
                       :discard]))
                  [nil nil] entries)]
      (render/doc-cat doc (when (= :comment last-type) render/hardline)))))

;; ---------------------------------------------------------------------------
;; Style — layout policy owned by formatters, threaded through ctx
;; ---------------------------------------------------------------------------
;; The printer is notation; the formatter is layout.  Style maps opine on
;; semantic slot names (emitted by `jolt-lang.form-shape/decompose`), not
;; on form names — so `defn`, `defn-`, `defmacro`, and any user macro that
;; decomposes to the same slots all get identical layout for free.
;;
;; Style keys:
;;   :head-line-slots       set of slot names that stay on the head line
;;
;; A nil style means "no layout opinions" — all slots collapse into the
;; body: true pass-through (flat formatter).

(defn- ctx-style
  "Get the resolved style from a ctx, defaulting nil to an empty map."
  [ctx]
  (or (:style ctx) {}))

;; ---------------------------------------------------------------------------
;; Doc constants — avoid per-form allocation of common Doc nodes
;; ---------------------------------------------------------------------------

(def ^:private doc-open-paren  (render/text "("))
(def ^:private doc-close-paren (render/text ")"))
(def ^:private doc-space       (render/text " "))
(def ^:private doc-caret       (render/text "^"))
(def ^:private doc-at          (render/text "@"))
(def ^:private doc-quote       (render/text "'"))
(def ^:private doc-var-quote   (render/text "#'"))
(def ^:private doc-backtick    (render/text "`"))
(def ^:private doc-unquote     (render/text "~"))
(def ^:private doc-unquote-splicing (render/text "~@"))

(defn- discard-doc
  "Render a `CljDiscard`: `#_` and its form. A stacked `#_#_ a b` is `#_`
   over `b`, whose leading trivia carries `#_a`. `to-doc-inner` is threaded
   in because it is defined below this point in the mutual-recursion block."
  [node ctx to-doc-inner]
  (render/doc-cat (render/text "#_") (to-doc-inner (:form node) ctx)))

;; ---------------------------------------------------------------------------
;; Sequence realization guard
;; ---------------------------------------------------------------------------

(def ^:private ^:const max-print-elements
  "Hard cap on elements realized from lazy sequences to prevent OOM.
   Overridden by *print-length* when bound."
  10000)

(defn- bounded-vec
  "Realize a sequence into a vector with a bounded element count.
   Uses *print-length* if bound, else max-print-elements.
   Returns [items truncated?]."
  [s]
  (let [limit (or *print-length* max-print-elements)
        items (into [] (take limit) s)
        truncated? (boolean (seq (drop limit s)))]
    [items truncated?]))

;; ---------------------------------------------------------------------------
;; Doc helpers for building common structures
;; ---------------------------------------------------------------------------

(defn- intersperse
  "Interleave docs with separator, returning concatenated Doc."
  [sep docs]
  (when (seq docs)
    (reduce (fn [acc d] (render/doc-cat acc sep d)) (first docs) (rest docs))))

;; ---------------------------------------------------------------------------
;; Form → Doc — notation engine, parameterized by style from formatters
;; ---------------------------------------------------------------------------

(declare to-doc-inner to-doc-form leading-discards trivia-doc with-trivia)

(defn- last-line-width
  "Width of the last line of a Doc's ##Inf (flat) layout. Used for columnar key
   alignment: measuring the LAST line excludes any leading comment a key carries
   (comment-doc terminates each comment line with a hardline, which renders even
   at ##Inf), so a commented key no longer inflates the alignment width and
   over-pads its siblings."
  [doc]
  (count (last (str/split (render/layout doc ##Inf) #"\n" -1))))

(defn- columnar-pairs-doc
  "Format pairs with columnar alignment: keys padded to max key width.
   Padding only visible when the enclosing group breaks (flat = no padding).
   pairs is a seq of [key-form value-form] or [key-form] (odd tail)."
  [pairs ctx]
  (let [;; Each key is built once, without its leading trivia, and measured
        ;; from that Doc, so a leading comment does not inflate the column
        ;; width. Building it again to measure it doubled the cost with each
        ;; level of nested key.
        form-docs  (mapv #(to-doc-form (first %) ctx) pairs)
        key-docs   (mapv (fn [pair doc] (with-trivia (first pair) doc ctx)) pairs form-docs)
        key-widths (mapv last-line-width form-docs)
        ;; Only a key/value pair sets the column. A one-item entry — a
        ;; `#?@` in a map, an odd tail — has no value to align (R1).
        max-key-w (reduce max 0 (map (fn [pair w] (if (= 2 (count pair)) w 0))
                                     pairs key-widths))]
    (mapv (fn [pair key-doc key-w]
            (if (= 2 (count pair))
              (let [pad-n (- max-key-w key-w)
                    pad-doc (when (pos? pad-n)
                              (render/->DocIfBreak
                               (render/text (apply str (repeat pad-n \space)))
                               nil))
                    val-indent (+ max-key-w 1)
                    val-doc (render/nest val-indent (to-doc-inner (second pair) ctx))]
                (render/doc-cat key-doc pad-doc doc-space val-doc))
              key-doc))
          pairs key-docs key-widths)))

(defn- binding-vector-doc
  "Format a binding vector with columnar pair-per-line layout.

   `close-cmt` (or nil) is a Doc carrying comments that sat between the last
   binding and the closing `]` — the CljVector's :close-trivia. `call-doc`
   threads close-trivia through *lists*; a bracket collection reached through
   a slot renderer needs the same thread or the comment is deleted from disk
   (F22)."
  ([children ctx] (binding-vector-doc children ctx nil))
  ([children ctx close-cmt]
   (if (and (empty? children) (nil? close-cmt))
     (render/text "[]")
     (let [pairs (partition-all 2 children)
           pair-docs (columnar-pairs-doc (vec pairs) ctx)]
       (render/group
        (render/doc-cat
         (render/text "[")
         (render/nest 1 (render/doc-cat (intersperse render/line pair-docs) close-cmt))
         (render/text "]")))))))

(defn- emit-meta-prefix-doc
  "Compute metadata prefix as a Doc node: ^:key, ^Type, or ^{map}.
   Returns Doc (not string) so metadata maps participate in width-aware layout."
  ([m ctx] (emit-meta-prefix-doc m ctx nil))
  ([m ctx after-caret]
   ;; `after-caret` is emitted between the `^` and the marker, which is where
   ;; a `#_` written inside the metadata prefix (`^#_dead :m x`) belongs. Every
   ;; branch therefore builds the caret as its own Doc rather than baking it
   ;; into the marker's text — emitting the discard before the `^` instead
   ;; would move it to the enclosing context and cost the formatter its
   ;; one-pass idempotence.
   (let [caret (if after-caret (render/doc-cat doc-caret after-caret) doc-caret)]
     (cond
       (and (= 1 (count m))
            (keyword? (key (first m)))
            (true? (val (first m))))
       (let [kw (key (first m))]
         (render/doc-cat caret (render/text (pr-str kw))))
       (and (= 1 (count m))
            (contains? m :tag)
            (symbol? (:tag m)))
       (render/doc-cat caret (render/text (str (:tag m))))
       ;; ^"java.lang.String" / ^"[B" — single string tag: keep the string
       ;; spelling instead of rewriting to ^{:tag "..."}. On the AST path an
       ;; explicit ^{:tag "X"} stays distinct (it lowers to a CljMap record, not
       ;; a plain {:tag "X"} map, so it renders via :else as ^{...}).
       (and (= 1 (count m))
            (contains? m :tag)
            (string? (:tag m)))
       (render/doc-cat caret (render/text (pr-str (:tag m))))
       :else
       (render/doc-cat caret (to-doc-form m ctx))))))

;; ---------------------------------------------------------------------------
;; Slot renderers — per-slot display logic, style-overridable
;; ---------------------------------------------------------------------------

(defn- bindings-slot-renderer
  "Render a :bindings slot value as a columnar pair-per-line binding vector.
   Polymorphic: accepts a plain vector of forms or a CljVector AST node.

   A slot renderer is reached from `slot->doc`, which calls it directly
   instead of going through `to-doc-inner`. So the CljVector's own leading
   comments and its :close-trivia have to be re-attached here — otherwise
   `meme format` writes the binding vector back to disk without them (F22)."
  [value ctx]
  (if (instance? CljVector value)
    (let [doc (binding-vector-doc (:children value) ctx (close-comment-doc value ctx))]
      (if (written-trivia value :trivia)
        (render/doc-cat (trivia-doc (:trivia value) ctx) doc)
        doc))
    (binding-vector-doc value ctx)))

(defn- clause-slot-renderer
  "Render a :clause slot value (a [test value] pair) as `test value`
   joined by a single space.  Doc algebra handles flat vs broken layout
   via the enclosing group."
  [value ctx]
  (let [[a b] value]
    (render/doc-cat (to-doc-inner a ctx) doc-space (to-doc-inner b ctx))))

(def default-slot-renderers
  "Default per-slot structural renderers, keyed by slot name (see
   `jolt-lang.form-shape` for the vocabulary).  Each renderer is
   `(fn [value ctx] → Doc)`.  Styles extend or override this map via
   their `:slot-renderers` key; the printer merges overrides over these
   defaults, so a style that overrides only one slot keeps the rest."
  {:bindings bindings-slot-renderer
   :clause   clause-slot-renderer})

(defn- slot->doc
  "Render a form-shape slot entry.  Order of resolution:
     1. style's `:slot-renderers` override for this slot name
     2. the printer's `default-slot-renderers`
     3. plain recursive rendering via `to-doc-inner`"
  [[slot-name value] ctx]
  (let [overrides (get-in ctx [:style :slot-renderers])]
    (if-let [renderer (or (get overrides slot-name)
                          (get default-slot-renderers slot-name))]
      (renderer value ctx)
      (to-doc-inner value ctx))))

(defn- body-sequence-doc
  "Clojure mode body sequence: `(head a b c)`. Closing paren hugs the
   last arg per Clojure convention (no line0 before `)`). `close-cmt` (or
   nil) carries comments before `)`; when present it ends in a hardline so
   `)` drops to its own line."
  [head-doc arg-docs close-cmt]
  (if (and (empty? arg-docs) (nil? close-cmt))
    (render/group (render/doc-cat doc-open-paren head-doc doc-close-paren))
    (render/group
     (render/doc-cat
      doc-open-paren head-doc
      (render/nest 2 (render/doc-cat
                       (when (seq arg-docs)
                         (render/doc-cat render/line (intersperse render/line arg-docs)))
                       close-cmt))
      doc-close-paren))))

(defn- head-body-split-doc
  "Clojure mode head-line / body split: `(head h1 h2\n  b1\n  b2)`.
   Head-line slots stay inline with the head (forced space, not a
   breakable line) — `(let [bindings]\n  body)` not `(let\n  [bindings]\n  body)`.
   Body slots break onto subsequent lines indented by 2. Closing paren
   hugs the last body arg per Clojure convention. `close-cmt` (or nil)
   carries comments before `)`; when present it ends in a hardline."
  [head-doc head-docs body-docs close-cmt]
  (render/group
   (render/doc-cat
    doc-open-paren head-doc
    doc-space
    (render/nest 2
                 (render/doc-cat
                  (render/group (intersperse render/line head-docs))
                  (reduce (fn [acc d] (render/doc-cat acc render/line d)) nil body-docs)
                  close-cmt))
    doc-close-paren)))

(defn- call-doc
  "Build Doc for a call form in Clojure S-expression syntax.
   `close-cmt` (or nil) carries comments before the closing paren (from the
   AST node's :close-trivia); threaded to whichever builder emits `)`."
  ([head args ctx] (call-doc head args ctx nil))
  ([head args ctx close-cmt]
   (let [head-doc (to-doc-inner head ctx)]
     (if-let [slots (form-shape/decompose (:form-shape ctx) head args)]
       ;; Slot-aware rendering
       (let [style        (ctx-style ctx)
             head-set     (:head-line-slots style #{})
             ;; An ORDER-PRESERVING split, not `group-by`: the head set
             ;; selects which slots may share the head's line, never which
             ;; arguments come first. `group-by` emitted every selected slot
             ;; before every remaining one, so a custom
             ;; `:head-line-slots #{:params}` turned `(defn f [x] x)` into
             ;; `(defn [x] f x)`, which re-reads as a different form. Taking
             ;; the leading contiguous run is behaviour-preserving for every
             ;; shipped style — all registered forms have their head-set slots
             ;; as a contiguous prefix under canon/style.
             head-slots   (vec (take-while #(contains? head-set (first %)) slots))
             body-slots   (vec (drop-while #(contains? head-set (first %)) slots))
             head-docs    (mapv #(slot->doc % ctx) head-slots)
             body-docs    (mapv #(slot->doc % ctx) body-slots)]
         (cond
           ;; Both head and body non-empty — split layout applies.
           (and (seq head-docs) (seq body-docs))
           (head-body-split-doc head-doc head-docs body-docs close-cmt)

           ;; Only one side has entries — single body sequence.
           :else
           (body-sequence-doc head-doc (into head-docs body-docs) close-cmt)))
       ;; No form-shape registered — plain call, all args in body.
       (let [arg-docs (mapv #(to-doc-inner % ctx) args)]
         (body-sequence-doc head-doc arg-docs close-cmt))))))

(defn- collection-doc
  "Build Doc for a delimited collection: [elems], #{elems}, #(body).
   :inline? true puts first element right after open bracket with
   alignment indent (for vectors); false indents all elements (for sets, #()).
   `close-cmt` (or nil) carries comments before the closing delimiter; placed
   inside the nest, it ends in a hardline so the delimiter lands on its own
   line. When non-nil it also suppresses an otherwise-empty fast path."
  ([open close children ctx] (collection-doc open close children ctx false nil))
  ([open close children ctx inline?] (collection-doc open close children ctx inline? nil))
  ([open close children ctx inline? close-cmt]
   (if (and (empty? children) (nil? close-cmt))
     (render/text (str open close))
     (let [child-docs (mapv #(to-doc-inner % ctx) children)
           open-doc (render/text open)
           close-doc (render/text close)]
       (if inline?
         ;; Inline: [first-elem\n aligned-rest]
         (render/group
          (render/doc-cat
           open-doc
           (render/nest (count open)
                        (render/doc-cat (intersperse render/line child-docs) close-cmt))
           close-doc))
         ;; Block: open\n  indented-elems\n close
         (render/group
          (render/doc-cat
           open-doc
           (render/nest 2 (render/doc-cat render/line0 (intersperse render/line child-docs)
                                          close-cmt))
           (if close-cmt nil render/line0)
           close-doc)))))))

(defn- pairs-doc
  "Build Doc for key-value pairs: {k v ...}, #:ns{k v ...}, #?(k v ...).
   Keys are columnar-aligned when multi-line.
   First pair inline after open delimiter, rest aligned.
   `close-cmt` (or nil) carries comments before the closing delimiter; placed
   inside the nest, it ends in a hardline so the delimiter drops to its own
   line."
  ([open close entries ctx] (pairs-doc open close entries ctx nil))
  ([open close entries ctx close-cmt]
   (if (and (empty? entries) (nil? close-cmt))
     (render/text (str open close))
     (let [pair-docs (columnar-pairs-doc (vec entries) ctx)
           open-doc (render/text open)]
       (render/group
        (render/doc-cat
         open-doc
         (render/nest (count open) (render/doc-cat (intersperse render/line pair-docs) close-cmt))
         (render/text close)))))))

(defn- unwrapped-children
  "The children of an `#()` body list printed without its own parens: what
   was written before the body goes before its first child, inside the `#(`
   — `#(#_a inc(%))` is `#(#_a inc %)` — or it would have nowhere to go."
  [body]
  (let [children (vec (:children body))]
    (if (and (seq children) (seq (:trivia body)))
      (update-in children [0 :trivia] #(into (vec (:trivia body)) %))
      children)))

(defn- to-doc-ast-node
  "Build a Doc for a Clj* AST record. Returns nil for non-AST input so the
   caller can fall through to the form-with-metadata branch."
  [node ctx]
  (cond
    ;; --- Atomic literals -------------------------------------------------

    (instance? CljSymbol node)
    (render/text (if (:ns node)
                   (str (:ns node) "/" (:name node))
                   (:name node)))

    (instance? CljKeyword node)
    (let [{:keys [name ns auto-resolve?]} node
          prefix (if auto-resolve? "::" ":")]
      (render/text (cond
                     (and ns name) (str prefix ns "/" name)
                     ns            (str prefix ns)
                     :else         (str prefix name))))

    (instance? CljNumber node)
    ;; :raw may be nil on programmatically-constructed nodes; fall back to the
    ;; value's serialization so the node never renders as a literal map.
    (render/text (or (:raw node) (values/emit-number-str (:value node))))

    (instance? CljString node)
    (render/text (or (:raw node) (pr-str (:value node))))

    (instance? CljChar node)
    (render/text (or (:raw node)
                     #?(:clj (values/emit-char-str (:value node))
                        :cljs (str \\ (:value node)))))

    (instance? CljRegex node)
    (render/text (str "#\"" (:pattern node) "\""))

    (instance? CljNil node)  (render/text "nil")
    (instance? CljBool node) (render/text (str (:value node)))

    ;; --- Reader-macro / sugar nodes --------------------------------------

    (instance? CljQuote node)
    (render/doc-cat doc-quote (to-doc-inner (:form node) ctx))

    (instance? CljDeref node)
    (render/doc-cat doc-at (to-doc-inner (:form node) ctx))

    (instance? CljVar node)
    (render/doc-cat doc-var-quote (to-doc-inner (:form node) ctx))

    (instance? CljSyntaxQuote node)
    (render/doc-cat doc-backtick (to-doc-inner (:form node) ctx))

    (instance? CljUnquote node)
    ;; Suppress @-deref sugar inside ~ to prevent ~@ ambiguity:
    ;; CljUnquote{form: CljDeref{form: x}} would otherwise render as
    ;; `~@x`, which re-parses as unquote-splicing.  Fall back to the
    ;; explicit `clojure.core/deref(...)` call form.
    (let [inner (:form node)]
      (if (instance? CljDeref inner)
        (render/doc-cat
          doc-unquote
          (call-doc (nodes/->CljSymbol "deref" "clojure.core" nil [])
                    [(:form inner)]
                    ctx))
        (render/doc-cat doc-unquote (to-doc-inner inner ctx))))

    (instance? CljUnquoteSplicing node)
    (render/doc-cat doc-unquote-splicing (to-doc-inner (:form node) ctx))

    (instance? CljAnonFn node)
    ;; AST stores raw body (with `%` or `%1` as written) so no
    ;; bare-percent restoration is needed.
    (let [body (:body node)]
      (if (instance? CljList body)
        ;; List body: unwrap to #(body...) to avoid double parens.
        ;; The body's `)` and the `#(`'s are one delimiter here, so what
        ;; was written before either goes before it (G1-1).
        (collection-doc "#(" ")" (unwrapped-children body) ctx false
                        (close-comment-doc (update body :close-trivia #(into (vec %) (:close-trivia node))) ctx))
        ;; Non-list body: #(42) means (fn [] (42)) in Clojure, which calls
        ;; 42 — different semantics. Written as `(fn* …)` from the reader's
        ;; own signature, which counts a `%` in a discard and renames a bare
        ;; `%`; the body keeps its trivia, and what was written before the
        ;; `#()`'s `)` goes before the fn's.
        (let [{:keys [params body]} (ast-lower/anon-fn-signature node)]
          (collection-doc "(" ")" ['fn* params body] ctx false (close-comment-doc node ctx)))))

    (instance? CljDiscard node)
    ;; `#_` and its form. A discard reaches the printer only as trivia —
    ;; `trivia-doc` and the close-trivia doc render it where it was written;
    ;; a stacked `#_#_ a b` is `#_` over `b`, which carries `#_a`.
    (discard-doc node ctx to-doc-inner)

    ;; --- Compound nodes --------------------------------------------------

    (instance? CljMeta node)
    (let [chain (:chain node)
          target (:target node)
          prefix-docs (mapv (fn [m]
                              (let [;; A `#_` written inside a metadata prefix (`^#_dead :m x`) hangs
                                    ;; on the marker as `:discard` trivia, the same way build hangs one
                                    ;; on a prefix macro's operand. A chain marker renders here, not
                                    ;; through `to-doc-inner`, so it never reached the emission that path
                                    ;; already has — and the default formatter deleted it from disk.
                                    ;; It goes back between the `^` and the marker, where it was written:
                                    ;; emitting it before the `^` would move it into the enclosing context
                                    ;; and cost the formatter its one-pass idempotence.
                                    ds-doc
                                    (when-let [ds (seq (leading-discards m))]
                                      (reduce (fn [acc d] (render/doc-cat acc (to-doc-inner d ctx) doc-space))
                                              nil ds))
                                    marker-doc
                                    (if (instance? CljKeyword m)
                                      ;; Route keyword chain items through the leaf renderer
                                      ;; so `::`-auto-resolve notation survives (rebuilding a
                                      ;; plain {kw true} map dropped :auto-resolve?, turning
                                      ;; ^::foo into ^:foo — a semantic change).
                                      (render/doc-cat doc-caret ds-doc (to-doc-ast-node m ctx))
                                      (let [m-form (cond
                                                     (instance? CljSymbol m)
                                                     {:tag (if (:ns m)
                                                             (symbol (:ns m) (:name m))
                                                             (symbol (:name m)))}
                                                     (instance? CljString m)
                                                     {:tag (:value m)}
                                                     (instance? CljMap m)
                                                     ;; Render the map's pairs as a meta map directly.
                                                     m
                                                     :else m)]
                                        (emit-meta-prefix-doc m-form ctx ds-doc)))
                                    ;; Emit any comment that sat before this marker (e.g. between
                                    ;; stacked markers `^:a ;;c\n ^:b x`); build folds it here.
                                    cs (ast-comments m)]
                            (if (seq cs)
                              (render/doc-cat (comment-doc cs) marker-doc)
                              marker-doc)))
                            (reverse chain))
          prefix-doc (reduce (fn [acc d] (render/doc-cat acc doc-space d))
                             (first prefix-docs)
                             (rest prefix-docs))]
      (render/doc-cat prefix-doc doc-space (to-doc-inner target ctx)))

    (instance? CljTagged node)
    (render/doc-cat (render/text (str "#" (:tag node) (tagged-separator (:tag node) (:form node))))
                    (to-doc-inner (:form node) ctx))

    (instance? CljReaderCond node)
    (let [prefix (if (:splicing? node) "#?@(" "#?(")
          pairs (:pairs node)]
      (pairs-doc prefix ")" (mapv vec pairs) ctx (close-comment-doc node ctx)))

    (instance? CljNamespacedMap node)
    ;; The closing `}` belongs to the outer namespaced-map node, so its
    ;; close-trivia rides on `node`, not the inner CljMap.
    (let [{:keys [ns auto-resolve? inner]} node
          open (if auto-resolve?
                 (if (str/blank? ns) "#::{" (str "#::" ns "{"))
                 (str "#:" ns "{"))]
      (pairs-doc open "}" (mapv vec (:pairs inner)) ctx (close-comment-doc node ctx)))

    ;; --- Collections -----------------------------------------------------

    (instance? CljList node)
    ;; A discard is trivia, never a child: in `(#_a f x)` it rides on `f` and
    ;; is written before it, inside the parens, and `(#_a)` is the empty list
    ;; with `#_a` before its `)`.
    (let [children (:children node)
          cc       (close-comment-doc node ctx)]
      (cond
        (empty? children)
        ;; `()` — but a bare empty list may still carry a close comment.
        (if cc
          (render/group (render/doc-cat doc-open-paren (render/nest 1 cc) doc-close-paren))
          (render/text "()"))

        :else
        (let [head (first children)
              args (vec (rest children))]
          (call-doc head args ctx cc))))

    (instance? CljVector node)
    (collection-doc "[" "]" (:children node) ctx true
                    (close-comment-doc node ctx))

    (instance? CljMap node)
    (pairs-doc "{" "}" (mapv vec (:pairs node)) ctx (close-comment-doc node ctx))

    (instance? CljSet node)
    (collection-doc "#{" "}" (:children node) ctx true
                    (close-comment-doc node ctx))

    :else nil))

(defn- user-record?
  "A record the printer renders as a tagged literal — one the USER defined,
   not one of the toolkit's own.

   Every `Clj*` AST node and every forms-tier sentinel is a record too, and
   each already has its own branch in the printer: an AST node never reaches
   the form path at all, a `CljRaw` head renders its raw source text, a
   `CljAutoKeyword` renders `::foo`, a deferred namespaced map renders
   `#:ns{…}` and a reader conditional `#?(…)`. All of those are sound in head
   position, and rendering any of them as `#ns.Rec{…}` would be nonsense."
  [x]
  (and (record? x)
       (not #?(:clj (instance? meme.tools.clj.ast.nodes.AstNode x)
               :cljs (satisfies? nodes/AstNode x)))
       (not (forms/raw? x))
       (not (forms/deferred-auto-keyword? x))
       (not (forms/deferred-map? x))
       (not (forms/clj-reader-conditional? x))
       (not (forms/syntax-quote? x))
       (not (forms/unquote? x))
       (not (forms/unquote-splicing? x))))

(defn- record-tag
  "The tag Clojure's own printer uses for this record, read off `pr-str`.

   Not derived from the class name: under Babashka every record is a
   `sci.impl.records.SciRecord`, so `(.getName (class r))` returns that
   instead of the record's own name — measured. `pr-str` is implemented the
   same way on every platform this runs on, keeps the record's dashes, and
   needs no demunging (`clojure.lang.Compiler/demunge` is JVM-only)."
  [r]
  (let [s (pr-str r)]
    (when (str/starts-with? s "#")
      (when-let [i (str/index-of s "{")]
        (subs s 1 i)))))

(defn- to-doc-form
  "Convert a Clojure form (or Clj* AST node) to a Doc tree. AST input is
   dispatched first; falls through to a structural form path otherwise.
   Plain forms have no notation metadata — sugar collapses, sets render in
   hash order."
  [form ctx]
  (or (to-doc-ast-node form ctx)
      (cond
        ;; Metadata prefix — checked first, before structural checks.
        (and (some? form)
             #?(:clj (instance? clojure.lang.IObj form)
                :cljs (satisfies? IWithMeta form))
             (some? (meta form))
             (seq (forms/strip-internal-meta (meta form))))
        (let [user-meta (forms/strip-internal-meta (meta form))
              stripped (with-meta form nil)
              prefix-doc (emit-meta-prefix-doc user-meta ctx)]
          (render/doc-cat prefix-doc doc-space (to-doc-form stripped ctx)))

        ;; Raw value wrapper — emit original source text
        (forms/raw? form) (render/text (:raw form))

        ;; nil
        (nil? form) (render/text "nil")

        ;; boolean
        (boolean? form) (render/text (str form))

        ;; Deferred auto-resolve keywords
        (forms/deferred-auto-keyword? form)
        (render/text (forms/deferred-auto-keyword-raw form))

        ;; Empty list
        (and (seq? form) (empty? form))
        (render/text "()")

        ;; Sequences — print as a call.
        (seq? form)
        (let [head (first form)
              [args truncated?] (bounded-vec (rest form))
              args (if truncated? (conj args (symbol "...")) args)]
          (call-doc head args ctx))

        ;; Syntax-quote / unquote / unquote-splicing AST nodes
        ;; Must be before map? (defrecords satisfy map?)
        (forms/syntax-quote? form)
        (render/doc-cat doc-backtick (to-doc-inner (:form form) ctx))

        (forms/unquote? form)
        (render/doc-cat doc-unquote (to-doc-inner (:form form) ctx))

        (forms/unquote-splicing? form)
        (render/doc-cat doc-unquote-splicing (to-doc-inner (:form form) ctx))

        ;; Reader conditional — must be before map?
        (forms/clj-reader-conditional? form)
        (let [prefix (if (forms/rc-splicing? form) "#?@(" "#?(")
              branches (forms/rc-form form)]
          (when (odd? (count branches))
            (throw (ex-info "Reader conditional has odd number of forms (missing value for last platform key)"
                            {:form form})))
          (pairs-doc prefix ")" (vec (partition 2 branches)) ctx))

        ;; A map literal holding a `#?@` — a CljDeferredMap, whose entries
        ;; wait on the platform. Must be before map?: a defrecord satisfies
        ;; it, and the generic branch printed the record's own fields,
        ;; `{:items [...] :qual-ns nil}`. Its items print as written; a
        ;; `qual-ns` is the namespace its keys will take, hence `#:ns{…}`.
        (forms/deferred-map? form)
        (pairs-doc (if (str/blank? (:qual-ns form)) "{" (str "#:" (:qual-ns form) "{"))
                   "}" (nodes/map-entries forms/splice? (:items form)) ctx)

        ;; Vector
        (vector? form)
        (collection-doc "[" "]" (vec form) ctx true)

        ;; Record — render as its tagged literal, the way Clojure's own
        ;; printer does. A record satisfies `map?`, so without this branch it
        ;; renders as a plain `{:a 1}` and the tag is gone: silent, permanent
        ;; loss on a documented round trip, the same class as F1 and
        ;; introduced by the fix for F12, which is what makes record literals
        ;; read back as records in the first place. Every toolkit sentinel
        ;; record is matched by a branch above this one.
        (user-record? form)
        (if-let [tag (record-tag form)]
          (render/doc-cat (render/text (str "#" tag " "))
                          (to-doc-inner (into {} form) ctx))
          (to-doc-inner (into {} form) ctx))

        ;; Map
        (map? form)
        (pairs-doc "{" "}" (vec form) ctx)

        ;; Set
        (set? form)
        (collection-doc "#{" "}" (vec form) ctx true)

        ;; Symbol
        (symbol? form) (render/text (str form))

        ;; Keyword
        (keyword? form)
        (render/text (if (namespace form)
                       (str ":" (namespace form) "/" (name form))
                       (str ":" (name form))))

        ;; Tagged literals need Doc-tree recursion, so handle separately.
        ;; Portable keyword access (:tag / :form) — host .-tag / .-form field
        ;; interop on clojure.lang.TaggedLiteral throws a GraalVM
        ;; MissingReflectionRegistrationError under Babashka native-image.
        ;; Unguarded so CLJS renders via the Doc tree too (it previously fell
        ;; through to a flat values/emit-value-str string).
        (tagged-literal? form)
        (render/doc-cat (render/text (str "#" (:tag form) (tagged-separator (:tag form) (:form form))))
                        (to-doc-inner (:form form) ctx))

        :else
        (if-let [s (values/emit-value-str form pr-str)]
          (render/text s)
          (render/text (pr-str form))))))

(defn- leading-discards
  "The `#_` forms `meme.tools.parser/parse-operand` stepped over on the way to
   this node, as AST nodes in source order, or nil.

   `#_` is not a value, so a prefix reader macro binds past it — `'#_a b` is
   `(quote b)`. The text is still the user's, though, and dropping it here
   would be F1 all over again, introduced by the fix for F5. They ride as
   leading trivia rather than as children so they cannot disturb a map's
   key/value pairing; see `meme.tools.clj.ast.build/attach-skipped-discards`."
  [node]
  (when (and (some? node)
             #?(:clj  (instance? meme.tools.clj.ast.nodes.AstNode node)
                :cljs (satisfies? nodes/AstNode node))
             (seq (:trivia node)))
    (not-empty (into [] (comp (filter #(= :discard (:type %))) (keep :node))
                     (:trivia node)))))

(defn- newlines-after
  "The line breaks written between a discard and the next thing written —
   which may be a comment, or a discard, or sit in the leading trivia of the
   next discard: a `#_` drains the line breaks before it into its own token."
  [ts]
  (loop [n 0 ts (seq ts)]
    (if-let [t (first ts)]
      (case (:type t)
        :newline (recur (inc n) (next ts))
        :discard (recur n (seq (:trivia (:node t))))
        (:comment :shebang :bom) n
        (recur n (next ts)))
      n)))

(defn- trivia-doc
  "A Doc for a node's trivia entries, in the order they were written. A
   comment ends its line. A discard is followed by what followed it in the
   source — a space, a line break, or after a blank line a blank line — so
   `#_(defn old …)` on lines of its own stays there and `#_a b` stays on one
   line."
  [entries ctx]
  (loop [acc nil ts (seq entries)]
    (if-let [t (first ts)]
      (case (:type t)
        :comment (recur (render/doc-cat acc (render/text (comment-text t)) render/hardline)
                        (next ts))
        ;; A shebang and a BOM are the file's first trivia: written as they
        ;; were, the shebang on a line of its own.
        :shebang (recur (render/doc-cat acc (render/text (:raw t)) render/hardline) (next ts))
        :bom (recur (render/doc-cat acc (render/text (:raw t))) (next ts))
        :discard (let [newlines (newlines-after (next ts))]
                   (recur (render/doc-cat acc (to-doc-inner (:node t) ctx)
                                          (case newlines
                                            0 doc-space
                                            1 render/hardline
                                            (render/doc-cat render/hardline render/hardline)))
                          (next ts)))
        (recur acc (next ts)))
      acc)))

(defn- with-trivia
  "`doc`, already built for `form` without its leading trivia, with that
   trivia in front."
  [form doc ctx]
  (if (written-trivia form :trivia)
    (render/doc-cat (trivia-doc (:trivia form) ctx) doc)
    doc))

(defn- to-doc-inner
  "Internal recursive entry point: form/AST + ctx → Doc with its leading
  trivia — comments and discards, in the order they were written. Plain
  forms carry no trivia."
  [form ctx]
  (with-trivia form (to-doc-form form ctx) ctx))

(defn to-doc
  "Convert a Clojure form to a Doc tree, with comment attachment.
   Comments are always emitted — the hardline in comment-doc forces the
   enclosing group to break, so comments are never silently dropped.

   style       layout policy map (nil = pass-through, no opinions).
               Keyed by semantic slot names, not form names.
   form-shape  registry map (head-symbol → decomposer fn).  When nil,
               no form is decomposed — every call renders as a plain
               body sequence.  The lang owns this registry; formatters
               pass it in.

   Formatters own style — see canon and flat formatter modules."
  ([form] (to-doc form nil))
  ([form style] (to-doc form style nil))
  ([form style form-shape]
   (to-doc-inner form {:style style, :form-shape form-shape})))

(defn validate-format-input
  "Guard format-forms input: reject nil, strings, maps, and sets."
  [forms]
  (when (nil? forms)
    (throw (ex-info "format-forms expects a sequence of forms, not nil" {})))
  (when (string? forms)
    (throw (ex-info "format-forms expects a sequence of forms, not a string"
                    {:input (subs forms 0 (min 50 (count forms)))})))
  (when (or (map? forms) (set? forms))
    (throw (ex-info (str "format-forms expects a sequence of forms, not a "
                         #?(:clj (.getName (class forms)) :cljs (pr-str (type forms))))
                    {})))
  (when-not (sequential? forms)
    (throw (ex-info (str "format-forms expects a sequence of forms, not a "
                         #?(:clj (.getName (class forms)) :cljs (pr-str (type forms))))
                    {}))))
