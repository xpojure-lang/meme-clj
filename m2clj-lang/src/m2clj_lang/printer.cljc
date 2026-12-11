(ns m2clj-lang.printer
  "m2clj printer: Clj* AST or plain Clojure forms → Doc trees.
   Builds Wadler-Lindig Doc trees handling m2clj syntax (call notation,
   bare-paren list literals, sugar, metadata, comments) and Clojure
   output mode.

   The lossless path is AST: the AST tier captures notation (sugar form,
   namespace prefix, raw spelling, leading trivia) as record fields, so
   `format-m2clj` reconstructs the user's original syntax. Plain forms
   (the `forms->m2clj` / `forms->clj` path) are printed structurally —
   sugar collapses, comments are dropped, and sets render in hash order.
   Tooling that wants round-trip fidelity must consume AST.

   In `:m2clj` mode the printer canonicalises CljQuote nodes whose form
   is a non-empty list to bare-paren rendering `(x y z)` regardless of
   the source's :notation field — `'(x y z)` in m2clj reads as a
   double-quote, so the canonical form is bare paren.

   The printer is parameterized by a *style map* that controls layout
   policy (head-line-args, definition-form spacing, pair grouping,
   binding layout). Formatters own style: canon passes a full style,
   flat passes nil for true pass-through. See `to-doc` for the public
   entry point."
  (:require [clojure.string :as str]
            [meme.tools.render :as render]
            [meme.tools.clj.values :as values]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.ast.nodes :as nodes
             #?@(:cljs [:refer [CljSymbol CljKeyword CljNumber CljString
                                CljChar CljRegex CljNil CljBool
                                CljList CljVector CljMap CljSet
                                CljQuote CljDeref CljVar
                                CljSyntaxQuote CljUnquote CljUnquoteSplicing
                                CljAnonFn CljDiscard
                                CljTagged CljReaderCond CljMeta CljNamespacedMap]])]
            [meme.tools.clj.ast.lower :as ast-lower]
            [m2clj-lang.form-shape :as form-shape])
  #?(:clj (:import [meme.tools.clj.ast.nodes
                    CljSymbol CljKeyword CljNumber CljString
                    CljChar CljRegex CljNil CljBool
                    CljList CljVector CljMap CljSet
                    CljQuote CljDeref CljVar
                    CljSyntaxQuote CljUnquote CljUnquoteSplicing
                    CljAnonFn CljDiscard
                    CljTagged CljReaderCond CljMeta CljNamespacedMap])))

;; ---------------------------------------------------------------------------
;; Comment extraction
;;
;; Comments live on AST node `:trivia` in the lossless path; plain forms
;; carry no comment information. `join-with-trailing-comments` is reused by
;; canon for the trailing-comment hand-off from `format-m1clj`, which
;; threads trailing trivia from the AST root onto the children vec as
;; `:trailing-ws` metadata.
;; ---------------------------------------------------------------------------

(defn- comment-lines-from-ws
  "Pull trimmed comment lines out of a raw whitespace/comment string."
  [ws]
  (when ws
    (let [lines (str/split ws #"\r?\n|\r")]
      (not-empty (mapv str/triml (filterv #(re-find #"^\s*;" %) lines))))))

;; Forward reference: the call-head refusal scope is defined with the rest of
;; the seam, next to `call-doc`, but `join-with-trailing-comments` opens it.
(declare collect-head-refusals)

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
        ;; One refusal scope per call, so a file with three unrepresentable
        ;; call heads reports three lines instead of failing on the first.
        ;; str/join realises the map inside the scope.
        body (collect-head-refusals
              (fn [] (str/join "\n\n" (map format-fn forms))))]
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

(defn- inside
  "The children written between a node's delimiters, when it is printed in
   its own notation. An M-expression call's head sits outside its parens:
   `f(#_a)` has nothing inside before `#_a`. A list printed as a bare paren
   (m2clj) has its head inside, and its callers say so."
  [node ctx]
  (if (and (instance? CljList node) (not= :clj (:mode ctx)))
    (rest (:children node))
    (nodes/children node)))

(defn- close-comment-doc
  "Doc placed inside a collection's nest immediately before its closing
   delimiter, for what was written there: comments, each on its own line,
   and discards, in the order they were written. After a comment a hardline
   lands the delimiter on its own line (aligned with the children); after a
   discard the delimiter hugs it. Returns nil when there is none — callers
   keep their original hugging / line0 close geometry.

   The hardlines force the enclosing group to break, so a close comment is
   never silently dropped (mirrors leading-comment behaviour)."
  ([node ctx] (close-comment-doc node ctx (inside node ctx)))
  ([node ctx inside-children]
   (when-let [entries (written-trivia node :close-trivia)]
    (let [[doc last-type]
          (reduce (fn [[acc prev] t]
                    (if (= :comment (:type t))
                      [(render/doc-cat acc render/hardline (render/text (comment-text t))) :comment]
                      [(render/doc-cat acc
                                       (cond (= :comment prev) render/hardline
                                             (or acc (seq inside-children)) render/line)
                                       (to-doc-inner (:node t) ctx))
                       :discard]))
                  [nil nil] entries)]
      (render/doc-cat doc (when (= :comment last-type) render/hardline))))))

;; ---------------------------------------------------------------------------
;; Style — layout policy owned by formatters, threaded through ctx
;; ---------------------------------------------------------------------------
;; The printer is notation; the formatter is layout.  Style maps opine on
;; semantic slot names (emitted by `m2clj-lang.form-shape/decompose`), not
;; on form names — so `defn`, `defn-`, `defmacro`, and any user macro that
;; decomposes to the same slots all get identical layout for free.
;;
;; Style keys:
;;   :head-line-slots       set of slot names that stay on the head line
;;   :force-open-space-for  set of slot names whose presence forces `head( `
;;                          (open-paren followed by space even when flat)
;;
;; A nil style means "no layout opinions" — all slots collapse into the
;; body and nothing is force-spaced: true pass-through (flat formatter).

(defn- ctx-style
  "Get the resolved style from a ctx, defaulting nil to an empty map."
  [ctx]
  (or (:style ctx) {}))

;; ---------------------------------------------------------------------------
;; Doc constants — avoid per-form allocation of common Doc nodes (P6)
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
        ;; RT6-F1: use seq not (some? (first ...)) — (first (drop ...)) returns nil
        ;; both when the sequence is exhausted AND when the next element IS nil,
        ;; causing silent truncation loss for sequences with nil at limit+1.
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

;; Internal recursive entry point: (to-doc-inner form ctx).
;; Public entry point: (to-doc form mode style) builds ctx and delegates.
(declare to-doc-inner to-doc-form call-doc record-tag user-record? leading-discards trivia-doc with-trivia)

(defn- last-line-width
  "Width of the last line of a Doc's ##Inf (flat) layout. Used for columnar key
   alignment: measuring the LAST line excludes any leading comment a key carries
   (comment-doc terminates each comment line with a hardline, which renders even
   at ##Inf), so a commented key no longer inflates the alignment width and
   over-pads its siblings."
  [doc]
  (count (last (str/split (render/layout doc ##Inf) #"\n" -1))))

(declare spine-trivia)

(defn- columnar-pairs-doc
  "Format pairs with columnar alignment: keys padded to max key width.
   Padding only visible when the enclosing group breaks (flat = no padding).
   pairs is a seq of [key-form value-form] or [key-form] (odd tail)."
  [pairs ctx]
  (let [;; What was written before a key is taken off it first, its head's
        ;; included, and the key built bare and measured from that Doc: a
        ;; discard or a comment takes no place in the column. Where a `#_`
        ;; before a call key sits depends on the parser — on the key
        ;; (`{#_d (g x) …}`, clj) or on its head (`{#_d g(x) …}`, m1clj),
        ;; where the call hoisted it into the measure — so one text had two
        ;; layouts, and a converter's output was not canon. Each key is
        ;; built once: building it again to measure it doubled the cost
        ;; with each level of nested key.
        split      (mapv #(spine-trivia (first %) ctx) pairs)
        form-docs  (mapv (fn [[_ k]] (to-doc-form k ctx)) split)
        key-docs   (mapv (fn [[t k] doc] (if (seq t) (with-trivia (assoc k :trivia t) doc ctx) doc))
                         split form-docs)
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
                    ;; Nest value at key column so multiline values indent correctly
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
   L12: returns Doc (not string) so metadata maps participate in width-aware layout."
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
;; Each renderer is (fn [value ctx] → Doc).  The defaults implement the
;; structural meaning of each slot (a :clause value is a pair; a :bindings
;; value is a columnar-laid-out binding vector).  A style may override any
;; slot via its :slot-renderers map — the printer merges style overrides
;; over these defaults, so partial overrides compose.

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
   `m2clj-lang.form-shape` for the vocabulary).  Each renderer is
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
  "Render a sequence of arg-docs as a parenthesized body with all args
   on separate lines when broken: `(` line0 d1 line d2 ... line0 `)`.
   `close-cmt` (or nil) carries comments before the closing paren; when
   present it ends in a hardline so `)` lands on its own line and the
   trailing line0 is suppressed."
  [head-doc arg-docs close-cmt]
  (if (and (empty? arg-docs) (nil? close-cmt))
    (render/group (render/doc-cat head-doc doc-open-paren doc-close-paren))
    (render/group
     (render/doc-cat
      head-doc doc-open-paren
      (render/nest 2 (render/doc-cat
                       (when (seq arg-docs)
                         (render/doc-cat render/line0 (intersperse render/line arg-docs)))
                       close-cmt))
      (if close-cmt nil render/line0)
      doc-close-paren))))

(defn- head-body-split-doc
  "Render head-line args + body args: `head( [ensure-space] h1 h2 nl b1 nl b2 nl0 )`.
   after-paren is `doc-space` to force open-space, or DocIfBreak for break-only.
   `close-cmt` (or nil) carries comments before the closing paren; when present
   it ends in a hardline and the trailing line0 is suppressed."
  [head-doc head-docs body-docs after-paren close-cmt]
  (render/group
   (render/doc-cat
    head-doc doc-open-paren after-paren
    (render/nest 2
                 (render/doc-cat
                  (render/group (intersperse render/line head-docs))
                  (reduce (fn [acc d] (render/doc-cat acc render/line d)) nil body-docs)
                  close-cmt))
    (if close-cmt nil render/line0)
    doc-close-paren)))

(defn- body-sequence-doc-clj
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

(defn- head-body-split-doc-clj
  "Clojure mode head-line / body split: `(head h1 h2\\n  b1\\n  b2)`.
   Head-line slots stay inline with the head (forced space, not a
   breakable line) — `(let [bindings]\\n  body)` not `(let\\n  [bindings]\\n  body)`.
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

(defn- bare-paren-quote?
  "Would this CljQuote render as m2clj's self-delimiting bare paren?
   Mirrors the `list-quote?` test in `to-doc-ast-node`."
  [node ctx]
  (and (= :m2clj (:mode ctx))
       (instance? CljList (:form node))
       (seq (:children (:form node)))))

(defn- tick-quote-call-arg
  "For a head that is an explicit two-element `quote` call — the `CljList`
   spelling from the AST path or the plain seq from the form path — return
   its argument when m2clj would canonicalise it to a tick, else nil.
   A quoted non-empty list renders as a bare paren instead and is sound.
   A call with something written before its `)` is left to the list
   rendering, which keeps it: rebuilt from its argument alone, the head
   lost it."
  [head ctx]
  (when (= :m2clj (:mode ctx))
    (cond
      (instance? CljList head)
      (let [children (:children head)
            h (first children)]
        (when (and (= 2 (count children))
                   (nil? (written-trivia head :close-trivia))
                   (instance? CljSymbol h)
                   (= "quote" (:name h))
                   (nil? (:ns h)))
          (let [arg (second children)]
            (when-not (and (instance? CljList arg) (seq (:children arg)))
              [arg]))))

      (and (seq? head) (= 'quote (first head)) (= 2 (count head)))
      (let [arg (second head)]
        (when-not (and (seq? arg) (seq arg))
          [arg])))))

;; ---------------------------------------------------------------------------
;; Call heads — soundness over syntactic transparency (F3, F20)
;;
;; In m2clj a call is written HEAD(args), and a prefix notation binds to the
;; next complete form *including* its call suffix — a documented reader rule
;; (doc/design-decisions.md). Honouring syntactic transparency for a
;; prefix-notation node in head position therefore emits text whose documented
;; reading is a DIFFERENT form: `@f(x)` re-reads as `@(f x)`, and a conversion
;; the project advertises as lossless silently changes what the program does.
;;
;; The rule this seam enforces: a notation may be preserved only when
;; re-reading the emitted text yields the same form. Transparency is a
;; convenience for whoever reads the output; soundness is a correctness
;; property of the conversion. Where they conflict, soundness wins.
;;
;; Self-delimiting notations are untouched — #(), #{}, #:ns{}, #::{}, #?(),
;; #?@(), #"", [], {} and nested calls all end themselves, so no call suffix
;; can be swallowed. Only the prefix notations are unsound in head position.
;; ---------------------------------------------------------------------------

(def ^:private ^:dynamic *head-refusals*
  "Atom collecting refused call-head sites, or nil when no collection scope
   is open. See `collect-head-refusals`."
  nil)

(defn- head-loc
  "Source position of a call head as {:line :col}, or nil. AST nodes carry
   :pos as a field; plain forms carry position in metadata."
  [head]
  (let [p (if (record? head)
            (:pos head)
            (when #?(:clj (instance? clojure.lang.IObj head)
                     :cljs (satisfies? IWithMeta head))
              (meta head)))]
    (when (:line p)
      {:line (:line p) :col (or (:col p) (:column p))})))

(defn- refuse-head!
  "Record a call head that has no sound m2clj spelling. Sites are collected
   during the walk rather than thrown on the spot, so one error can name
   every offending site in the input; `collect-head-refusals` raises them.

   Returns nil so the caller falls through to the ordinary — unsound —
   rendering. That text is never emitted, because the scope throws before
   returning it, but building it keeps the walk going so the remaining sites
   are found."
  [notation head]
  (when-let [acc *head-refusals*]
    (swap! acc conj (merge {:notation notation} (head-loc head))))
  nil)

(defn- throw-head-refusals!
  "Raise one :m1clj/unrepresentable-head error naming every refused site.
   The first site supplies :line/:col; the rest ride as :secondary, which
   `meme.tools.clj.errors/format-error` already renders."
  [sites]
  (let [sites (vec sites)]
   (when (seq sites)
    (let [[{:keys [line col notation]} & more] sites]
      (errors/meme-error
       (str "Cannot write " notation " as a call head in m2clj — the notation "
            "binds to the whole call and changes the form"
            (when (seq more) (str " (" (inc (count more)) " sites)")))
       (cond-> {:type :m1clj/unrepresentable-head
                :notation notation
                :sites (vec sites)
                :hint (str "Move the notation off the call's head — bind it to a name "
                           "first, or write the head as a call of its own. No "
                           "converter flag changes this; `--style clj` belongs to "
                           "`meme format`, not to the converters that raise it.")}
         line       (assoc :line line)
         col        (assoc :col col)
         (seq more) (assoc :secondary
                           (vec (for [{s-line :line s-col :col s-not :notation} more
                                      :when s-line]
                                  {:line s-line :col s-col :label s-not})))))))))

(defn collect-head-refusals
  "Run `f` inside one call-head refusal scope, raising at the end if any head
   was refused. Nested scopes defer to the outermost, so `format-forms`
   reports every site in a file at once while a bare `to-doc` reports per
   form."
  [f]
  (if *head-refusals*
    (f)
    (let [acc (atom [])]
      (binding [*head-refusals* acc]
        (let [result (f)]
          (throw-head-refusals! @acc)
          result)))))

(defn- explicit-head-doc
  "Doc for `sym(inner)` — the explicit call spelling of a prefix notation."
  [sym-name sym-ns inner ctx]
  (call-doc (nodes/->CljSymbol sym-name sym-ns nil []) [inner] ctx))

(defn- tagged-head-notation
  "If this head renders with a `#tag` prefix, the notation to report; nil if
   it does not.

   A tag is a PREFIX like any other. Measured: `#foo/bar {:a 1}(x)` re-reads
   as `#foo/bar ({:a 1} x)` — the tag swallows the call whatever delimiters
   its data happens to have, so a self-delimiting argument does not make a
   tagged head safe.

   `tagged-literal?` is the explicit case. The rest carry no marker saying
   they came from a tag: a value a data reader already produced — `#inst`
   into a Date, `#uuid` into a UUID — or anything with a custom print
   method reaches the printer's `pr-str` fallback and renders `#tag …`
   there. So the rendering is what has to be asked, not the type."
  [head]
  (cond
    (tagged-literal? head) (str "#" (:tag head))

    ;; A user record renders as its own tagged literal (F12), so it is
    ;; tag-prefixed exactly like a TaggedLiteral: measured,
    ;; `#user.Rec {:a 1}(x)` re-reads as `#user.Rec ({:a 1} x)`. The
    ;; toolkit's own sentinel records are matched by branches above this
    ;; function and never arrive here.
    (user-record? head)
    (when-let [tag (record-tag head)] (str "#" tag))

    ;; Shapes the printer renders through a branch of its own: every other
    ;; collection (including #{}, #:ns{} and #?()), every atom, nil and
    ;; booleans. None can reach the `pr-str` fallback.
    (or (nil? head) (boolean? head) (symbol? head) (keyword? head)
        (string? head) (number? head) (coll? head)
        (instance? #?(:clj java.util.regex.Pattern :cljs js/RegExp) head)
        #?(:clj (char? head) :cljs false))
    nil

    :else
    (let [s (pr-str head)]
      ;; `#` alone is not a tag. The self-delimiting dispatches all put a
      ;; non-symbol character straight after it — `#{`, `#"`, `#(`, `#:`,
      ;; `#::`, `#?`, `#?@`, `#'`, `#_` — and a tag is a symbol, so the
      ;; second character is what tells them apart. Getting this wrong in
      ;; the permissive direction would refuse `#"re"(x)`, which is sound.
      (when (and (> (count s) 1)
                 (= \# (nth s 0))
                 (not (contains? #{\{ \" \( \: \? \' \_ \#} (nth s 1))))
        (re-find #"^#[^\s\[\{\(\"]+" s)))))

(defn- call-head-doc
  "Doc for a call's head, with the soundness rule applied (F3, F20).

   `:clj` mode passes straight through: an S-expression delimits its own
   head, so every notation is already sound there.

   In m2clj mode:
     (a) three prefixes have an exact explicit-call spelling and are
         rewritten — 'f → quote(f), @f → clojure.core/deref(f),
         #'f → var(f);
     (b) two more are rewritten to the spelling Clojure's OWN reader
         produces for them — ~f → clojure.core/unquote(f), and
         ~@f → clojure.core/unquote-splicing(f). `LispReader` lowers `~f`
         to the list (clojure.core/unquote f) and `SyntaxQuoteReader`
         recognises exactly that shape, so this is Clojure's canonical
         spelling rather than an invention;
         `meme.tools.clj.forms/sq-unquote?` teaches the expander the same
         equivalence, so the rewritten text expands identically;
     (c) the rest — `f, #tag f and ^meta f — have no sound spelling in an
         M-expression surface and are refused.

   `^meta` is the case that most needs refusing: the metadata silently
   relocates from the head to the enclosing list, `pr-str` hides it, and
   `=` returns true — so it survives every assertion built on printed
   output."
  [head ctx]
  (if (= :clj (:mode ctx))
    (to-doc-form head ctx)
    (or
     ;; --- (c) metadata, checked FIRST -------------------------------------
     ;; Any head at all may carry metadata, including one this seam would
     ;; otherwise re-spell — and re-spelling drops it, because the rewrite is
     ;; built from the head's inner form. There is no spelling that binds
     ;; `^{…}` to a head alone, so the answer is the same whatever the head
     ;; is: refuse. On the plain-form path metadata rides in the form's own
     ;; metadata map; on the AST path it is a `CljMeta` wrapper, below.
     (when (and (some? head)
                #?(:clj (instance? clojure.lang.IObj head)
                   :cljs (satisfies? IWithMeta head))
                (seq (forms/strip-internal-meta (meta head))))
       (refuse-head! "^meta" head))

     ;; --- (a) prefixes with an exact explicit spelling --------------------
     ;; A CljQuote whose inner form is a non-empty CljList renders as m2clj's
     ;; bare paren `(a b)`, which is self-delimiting and re-reads correctly in
     ;; head position — measured. Every other CljQuote renders as a tick and
     ;; must be spelled out.
     (when (and (instance? CljQuote head)
                (not (bare-paren-quote? head ctx)))
       (explicit-head-doc "quote" nil (:form head) ctx))
     ;; F20: m2clj canonicalises an explicit (quote f) back to `'f`, so the
     ;; tick swallows the call — a case m1clj passes and m2clj failed. The
     ;; list-arg spelling stays, for the same reason as above.
     ;; A VECTOR wrapper, not the argument itself: `((quote nil) x)` and
     ;; `((quote false) x)` are real forms, and `when-let` on a falsy
     ;; argument would read as "not a tick-quote head" and fall straight
     ;; through to the `'nil(x)` spelling F20 exists to remove.
     (when-let [[arg] (tick-quote-call-arg head ctx)]
       (explicit-head-doc "quote" nil arg ctx))
     (when (instance? CljDeref head)
       (explicit-head-doc "deref" "clojure.core" (:form head) ctx))
     (when (instance? CljVar head)
       (explicit-head-doc "var" nil (:form head) ctx))

     ;; --- (b) Clojure's own list spelling for the unquotes -----------------
     (when (instance? CljUnquote head)
       (explicit-head-doc "unquote" "clojure.core" (:form head) ctx))
     (when (instance? CljUnquoteSplicing head)
       (explicit-head-doc "unquote-splicing" "clojure.core" (:form head) ctx))
     ;; The forms tier keeps its own unquote records
     ;; (meme.tools.clj.forms), which reach this seam via the plain-form path.
     (when (forms/unquote? head)
       (explicit-head-doc "unquote" "clojure.core" (:form head) ctx))
     (when (forms/unquote-splicing? head)
       (explicit-head-doc "unquote-splicing" "clojure.core" (:form head) ctx))

     ;; --- (c) no sound spelling exists ------------------------------------
     (when (or (instance? CljSyntaxQuote head) (forms/syntax-quote? head))
       (refuse-head! "`" head))
     (when (instance? CljTagged head)
       (refuse-head! (str "#" (:tag head)) head))
     (when (instance? CljMeta head)
       (refuse-head! "^meta" head))
     ;; Plain-form path: a tag leaves no AST node behind, so the rendering is
     ;; what says whether the head is tag-prefixed. See `tagged-head-notation`.
     (when-let [tag (tagged-head-notation head)]
       (refuse-head! tag head))
     ;; --- self-delimiting: keep the notation ------------------------------
     (to-doc-form head ctx))))

(defn- spine-trivia
  "[trivia head]: what was written before a call, and its head without it. A
   call has no token before its head, so that trivia rides on the head — and
   when the head is itself a call, `f(x)(y)`, on that call's head, down the
   spine. Hoisted from every head on the way, outermost first, it is
   written once, in front of the whole call, instead of breaking the layout
   from inside it. A list head's own trivia is among it: `(;; c\n(g x) y)`
   lost the comment when only the innermost head's was taken. So is the
   trivia of the list a bare-paren quote head spells: the bare paren writes
   it before itself, inside the call, where its hardline broke the call."
  [head ctx]
  (cond
    (and (instance? CljList head) (seq (:children head)))
    (let [[t inner] (spine-trivia (first (:children head)) ctx)]
      [(into (vec (:trivia head)) t)
       (-> head (assoc :trivia []) (assoc-in [:children 0] inner))])

    (and (instance? CljQuote head) (bare-paren-quote? head ctx))
    [(into (vec (:trivia head)) (:trivia (:form head)))
     (-> head (assoc :trivia []) (assoc-in [:form :trivia] []))]

    (ast-node? head) [(:trivia head) (assoc head :trivia [])]
    :else [nil head]))

(defn- call-doc
  "Build Doc for a call form.

   Slot decomposition is mode-independent: `form-shape/decompose` runs
   in both `:m2clj` and `:clj` mode and the resulting head/body slot
   split is the same. Only the *geometry* differs by mode — m2clj writes
   `head( body )` with optional after-paren spacing, Clojure writes
   `(head body)` with the closing paren hugging the last arg. The style
   key `:force-open-space-for` is m2clj-specific and is ignored under
   `:clj` mode.

   `close-cmt` (or nil) is a Doc carrying comments that sat before the
   list's closing paren (from the AST node's :close-trivia); it is threaded
   to whichever geometry builder emits the close paren.

   The head's *leading* comments are hoisted out of the geometry group and
   the head itself is built comment-free via `to-doc-form`. `comment-doc`
   terminates each comment with a hardline, so a head comment left inside
   the group made the group unconditionally break and exploded a call that
   fits (F19) — the same class as the B9 columnar-width fix, which measured
   key widths on the comment-free key."
  ([head args ctx] (call-doc head args ctx nil))
  ([head args ctx close-cmt]
   (let [mode      (:mode ctx)
         [head-trivia head] (spine-trivia head ctx)
         head-cmts (some written? head-trivia)
         head-doc  (call-head-doc head ctx)
         clj?      (= mode :clj)
         body-doc
         (if-let [slots (form-shape/decompose (:form-shape ctx) head args)]
           ;; Slot-aware rendering
           (let [style        (ctx-style ctx)
                 head-set     (:head-line-slots style #{})
                 ;; An ORDER-PRESERVING split, not `group-by`: the head set
                 ;; selects which slots may share the head's line, never which
                 ;; arguments come first. `group-by` emitted every selected slot
                 ;; before every remaining one, so a custom
                 ;; `:head-line-slots #{:params}` turned `defn(f [x] x)` into
                 ;; `defn([x] f x)`, which re-reads as a different form. Taking
                 ;; the leading contiguous run is behaviour-preserving for every
                 ;; shipped style — all sixteen registered forms have their
                 ;; head-set slots as a contiguous prefix under canon/style.
                 head-slots   (vec (take-while #(contains? head-set (first %)) slots))
                 body-slots   (vec (drop-while #(contains? head-set (first %)) slots))
                 head-docs    (mapv #(slot->doc % ctx) head-slots)
                 body-docs    (mapv #(slot->doc % ctx) body-slots)]
             (cond
               ;; Both head and body non-empty — split layout applies.
               (and (seq head-docs) (seq body-docs))
               (if clj?
                 (head-body-split-doc-clj head-doc head-docs body-docs close-cmt)
                 (let [force-set    (:force-open-space-for style #{})
                       force-space? (boolean (some #(contains? force-set (first %)) head-slots))
                       after-paren  (if force-space?
                                      doc-space
                                      (render/->DocIfBreak doc-space nil))]
                   (head-body-split-doc head-doc head-docs body-docs after-paren close-cmt)))

               ;; Only one side has entries — single body sequence.
               ;; Preserves prior flat shape for forms like `defn(foo)`.
               :else
               (if clj?
                 (body-sequence-doc-clj head-doc (into head-docs body-docs) close-cmt)
                 (body-sequence-doc head-doc (into head-docs body-docs) close-cmt))))
           ;; No form-shape registered — plain call, all args in body.
           (let [arg-docs (mapv #(to-doc-inner % ctx) args)]
             (if clj?
               (body-sequence-doc-clj head-doc arg-docs close-cmt)
               (body-sequence-doc head-doc arg-docs close-cmt))))]
     (if head-cmts
       (render/doc-cat (trivia-doc head-trivia ctx) body-doc)
       body-doc))))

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
  (let [mode (:mode ctx)]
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
      ;; AST may not always carry :raw (programmatic construction); fall back
      ;; to pr-str to produce a valid string literal.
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
      ;; m2clj canonicalises CljQuote{form: non-empty CljList} to bare-paren
      ;; rendering regardless of the source's :notation field. The user-written
      ;; `'(x y z)` reads to (quote (quote (x y z))) — a double-quote that's
      ;; almost certainly unintended; the canonical form is bare paren `(x y z)`.
      ;; Empty list inside a quote stays `'()` because m2clj's `()` is the empty
      ;; list (no quote applied).
      (let [inner (:form node)
            list-quote? (and (= :m2clj (:mode ctx))
                             (instance? CljList inner)
                             (seq (:children inner)))]
        (if list-quote?
          ;; Bare-paren rendering bypasses the inner CljList node, so its
          ;; :close-trivia (where the `:bare-list` build attached the close
          ;; `)` comments) must be threaded in explicitly.
          ;;
          ;; The children go through RAW, discards included. A bare paren is
          ;; already quoted in m2clj, so `(#_a #_b)` re-reads to `(quote ())`
          ;; — the same form, with the discard text kept. This is the m2clj
          ;; half of the discrimination: a node that is ALREADY a bare-paren
          ;; quote keeps its discards, while a plain CljList whose children
          ;; are all discards must still collapse to `()` below, because
          ;; re-spelling THAT as a bare paren would turn `()` into
          ;; `(quote ())`.
          ;; What was written before the list goes before the bare paren
          ;; that spells it (R3), and the list's head is inside the paren
          ;; (R2).
          (render/doc-cat
            (when (written-trivia inner :trivia) (trivia-doc (:trivia inner) ctx))
            (collection-doc "(" ")" (:children inner) ctx true
                            (close-comment-doc inner ctx (:children inner))))
          (render/doc-cat doc-quote (to-doc-inner inner ctx))))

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
      (let [body (:body node)
            cc   (close-comment-doc node ctx)]
        (cond
          ;; :clj mode + non-list body: #(42) means (fn [] (42)) in Clojure,
          ;; which calls 42 — different semantics. Fall through to (fn* ...).
          (and (= mode :clj) (not (instance? CljList body)))
          ;; The reader's own signature: its parameters count a `%` in a
          ;; discard, and its body has a bare `%` renamed, since `%` is only
          ;; special inside #(). The body keeps its trivia, and what was
          ;; written before the `#()`'s `)` goes before the fn's (R5).
          (let [{:keys [params body]} (ast-lower/anon-fn-signature node)]
            (call-doc 'fn* [params body] ctx cc))
          ;; :clj mode + list body: unwrap to #(body...) to avoid double parens.
          (and (= mode :clj) (instance? CljList body))
          ;; The body's `)` and the `#(`'s are one delimiter here, so
          ;; what was written before either goes before it (G1-1).
          (collection-doc "#(" ")" (unwrapped-children body) ctx false
                          (close-comment-doc (update body :close-trivia #(into (vec %) (:close-trivia node))) ctx))
          ;; :m2clj mode: keep #(body) wrapping intact.
          :else
          (collection-doc "#(" ")" [body] ctx false cc)))

      (instance? CljDiscard node)
      ;; `#_` and its form. A discard reaches the printer only as trivia —
      ;; `trivia-doc` and the close-trivia doc render it where it was
      ;; written; a stacked `#_#_ a b` is `#_` over `b`, which carries `#_a`.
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
      (render/doc-cat (render/text (str "#" (:tag node) " "))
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
      (let [children (:children node)
            cc       (close-comment-doc node ctx)
            ;; A discard is never a child: `quote(#_a)` is a quote call with
            ;; no argument and stays a call, and in `(quote #_a x)` the
            ;; discard rides on `x`, so `'#_a x` keeps it (C4).
            quote-call? (and (= :m2clj mode)
                             ;; A close comment sat before the outer `)`, which
                             ;; the collapsed notation has nowhere to put: `'x`
                             ;; and `(f x)` have no outer delimiter left. Same
                             ;; seam as the raw-children count below and as
                             ;; `call-head-doc`'s refusals — collapse a notation
                             ;; only when re-emitting it loses nothing. The
                             ;; explicit `quote( … )` call is still valid m2clj.
                             (nil? cc)
                             (= 2 (count children))
                             (let [h (first children)]
                               (and (instance? CljSymbol h)
                                    (= "quote" (:name h))
                                    (nil? (:ns h))
                                    ;; Nor anything written before `quote`
                                    ;; itself: `'x` has no place for it.
                                    (nil? (written-trivia h :trivia)))))]
        (cond
          (empty? children)
          ;; `()` — but a bare empty list may still carry a close comment.
          (if cc
            (render/group (render/doc-cat doc-open-paren (render/nest 1 cc) doc-close-paren))
            (render/text "()"))

          ;; (quote x) call form in :m2clj mode — canonicalise to bare-paren
          ;; (when x is a non-empty list) or tick (otherwise). Mirrors the
          ;; plain-form path so clj source's explicit (quote ...) renders
          ;; idiomatically when converted to m2clj. The visible close `)` is
          ;; the outer node's, so its close-trivia threads in here.
          quote-call?
          (let [arg (second children)]
            (if (and (instance? CljList arg)
                     (seq (:children arg)))
              ;; Raw children: the bare paren supplies the quote, so
              ;; `(quote (#_a #_b))` renders `(#_a #_b)` and re-reads to
              ;; `(quote ())` — the text kept, the form unchanged.
              ;;
              ;; The `)` emitted here is the ARGUMENT list's, so it carries the
              ;; argument's close comments. Threading the outer node's `cc`
              ;; substituted the outer comment for the inner one and deleted
              ;; the inner; the guard above means the outer has none to thread.
              ;; What was written before the argument goes before the bare
              ;; paren that now spells it: `#_a (x y)` is `(x y)`.
              (render/doc-cat
                (when (written-trivia arg :trivia) (trivia-doc (:trivia arg) ctx))
                (collection-doc "(" ")" (:children arg) ctx true
                                (close-comment-doc arg ctx (:children arg))))
              (render/doc-cat doc-quote (to-doc-inner arg ctx))))

          ;; A call. A discard is never a child, so the head is the first
          ;; child; a discard written before it rides on it, and `call-doc`
          ;; hoists it in front of the call with the head's comments.
          :else
          (call-doc (first children) (vec (rest children)) ctx cc)))

      (instance? CljVector node)
      (collection-doc "[" "]" (:children node) ctx true
                      (close-comment-doc node ctx))

      (instance? CljMap node)
      (pairs-doc "{" "}" (mapv vec (:pairs node)) ctx (close-comment-doc node ctx))

      (instance? CljSet node)
      ;; CljSet `:children` is already source-ordered — no :insertion-order
      ;; metadata lookup needed.
      (collection-doc "#{" "}" (:children node) ctx true
                      (close-comment-doc node ctx))

      :else nil)))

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
  hash order. ctx is {:mode :m2clj|:clj, :style style-map-or-nil}."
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

        ;; (quote x) → notation depends on mode:
        ;;   :m2clj + non-empty LIST x       → bare-paren `(elements...)`
        ;;   :m2clj + anything else          → tick `'x`
        ;;   :clj   + anything               → tick `'x`  (Clojure idiom)
        ;; List-only (seq?), NOT sequential?: a bare paren re-reads as a quoted
        ;; list, so canonicalising a quoted vector to `(…)` would corrupt its
        ;; type. Mirrors the AST path's `(instance? CljList …)` guard.
        ;; Routes around the general call-form path, which would emit
        ;; `quote(x)` (m2clj) or `(quote x)` (clj) and round-trip correctly
        ;; but un-idiomatically.
        (and (#{:m2clj :clj} (:mode ctx))
             (seq? form) (= 'quote (first form))
             (= 2 (count form)))
        (let [arg (second form)]
          (if (and (= :m2clj (:mode ctx)) (seq? arg) (seq arg))
            (collection-doc "(" ")" (vec arg) ctx true)
            (render/doc-cat doc-quote (to-doc-inner arg ctx))))

        ;; Sequences — print as a call.  All sugars (`'`, `@`, `#'`, `#()`)
        ;; are AST-only: the form path lost the user's notation choice when
        ;; we dropped the metadata vocabulary, so it falls back to the
        ;; explicit call form (matching Clojure's own `pr-str` behavior).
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

        ;; Map — render structurally; namespaced-map prefixes live on AST.
        (map? form)
        (pairs-doc "{" "}" (vec form) ctx)

        ;; Set — hash order; source order lives on AST.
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
        (render/doc-cat (render/text (str "#" (:tag form) " ")) (to-doc-inner (:form form) ctx))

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

   mode        :m2clj (default) or :clj.
   style       layout policy map (nil = pass-through, no opinions).
               Keyed by semantic slot names, not form names.
   form-shape  registry map (head-symbol → decomposer fn).  When nil,
               no form is decomposed — every call renders as a plain
               body sequence.  The lang owns this registry; formatters
               pass it in.

   Formatters own style — see canon and flat formatter modules."
  ([form] (to-doc form :m2clj))
  ([form mode] (to-doc form mode nil))
  ([form mode style] (to-doc form mode style nil))
  ([form mode style form-shape]
   ;; Opens a call-head refusal scope when none is already open, so a bare
   ;; `to-doc` still raises for an unrepresentable head. Inside
   ;; `join-with-trailing-comments` the outer per-file scope wins.
   (collect-head-refusals
    (fn [] (to-doc-inner form {:mode mode, :style style, :form-shape form-shape})))))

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
