(ns meme.tools.parser
  "Unified scanlet-parselet Pratt parser.

   The engine reads directly from a source string. The grammar spec defines
   everything language-specific: character dispatch (scanlets), trivia
   classification, prefix parselets (nud), and postfix rules (led).

   A scanlet is (fn [engine] → CST node). It consumes characters from the
   source string using engine primitives and produces a CST node.

   Grammar spec shape:
     {:nud         {char → nud-parselet}
      :nud-pred    [[pred nud-parselet] ...]
      :trivia      {char → trivia-consumer}
      :trivia-pred [[pred trivia-consumer] ...]
      :led         [{:char c :bp n :when pred :open-type kw :fn led-parselet} ...]
      :max-depth   int or nil}

   Parselet-author API — functions grammars may call from their scanlets,
   parselets, and `:when` predicates. Staying inside this surface keeps
   grammars decoupled from engine internals (:pos, :depth, :trivia-acc,
   :line-starts, :spec on the engine map) that are not part of the contract.

     Engine state:       peek-char, cursor, advance!, set-pos!, eof?,
                         source-str, source-len, trivia-pending?
     Token production:   make-token!, make-trivia-token!
     Trivia:             skip-trivia!
     Sub-parsing:        parse-expr, parse-until, expect-close!
     CST construction:   cst
     Nud factories:      nud-atom, nud-prefix, nud-prefix-two, nud-delimited,
                         nud-empty-or-error, nud-prefixed-delimited
     Led factories:      led-call, led-infix, led-infix-2char,
                         led-comparison-or-equal, led-compound
     :when predicates:   next-char-is?, next-char-is-not?

   Custom parselets are plain functions (they don't have to use the factories)
   but must call into the API above rather than reaching into the engine map.

   Private — not part of the parselet-author contract:
     build-line-starts, binary-search-line, nud-pred-match, matching-led,
     trivia-pred-match. Use the public API instead.

   Driver entry point is `parse`; custom drivers may call `make-engine` +
   `parse-expr` directly."
)

;; ---------------------------------------------------------------------------
;; CST node constructor
;; ---------------------------------------------------------------------------

(defn cst
  "Create a CST node."
  [type fields]
  (assoc fields :node type))

;; ---------------------------------------------------------------------------
;; Line/col computation
;; ---------------------------------------------------------------------------

(defn- build-line-starts
  "Precompute a vector of character offsets where each line begins.
   Line 1 starts at offset 0. Recognizes \\n, \\r, \\r\\n, and the Unicode
   line separators U+2028 (LS) and U+2029 (PS) as line terminators."
  [^String source]
  (let [len (count source)]
    (loop [i 0
           starts (transient [0])]
      (if (>= i len)
        (persistent! starts)
        (let [ch (.charAt source i)]
          (cond
            (= ch \newline)
            (recur (inc i) (conj! starts (inc i)))

            (= ch \return)
            (if (and (< (inc i) len) (= (.charAt source (inc i)) \newline))
              (recur (+ i 2) (conj! starts (+ i 2)))
              (recur (inc i) (conj! starts (inc i))))

            (or (= ch \u2028) (= ch \u2029))
            (recur (inc i) (conj! starts (inc i)))

            :else
            (recur (inc i) starts)))))))

(defn- binary-search-line
  "Find the line index (0-based) for a given offset using the line-starts vector.
   Returns the index of the largest line-start <= offset."
  [line-starts offset]
  (loop [lo 0
         hi (dec (count line-starts))]
    (if (>= lo hi)
      lo
      (let [mid (+ lo (quot (- hi lo 1) 2) 1)]
        (if (<= (nth line-starts mid) offset)
          (recur mid hi)
          (recur lo (dec mid)))))))

(defn pos-at
  "Compute {:line :col} for a character offset. Line/col are 1-indexed. A
   BOM at the start of the source is trivia but takes no column, as in every
   editor: line 1 counts from after it."
  [engine offset]
  (let [line-starts (:line-starts engine)
        line-idx (binary-search-line line-starts offset)
        start (cond-> (nth line-starts line-idx)
                (and (zero? line-idx) (:bom? engine) (pos? offset)) inc)]
    {:line (inc line-idx)
     :col (inc (- offset start))}))

;; ---------------------------------------------------------------------------
;; Engine state
;; ---------------------------------------------------------------------------

(defn make-engine
  "Build a parser engine state map for `source` driven by grammar `spec`.
   Intended for custom drivers — most callers should use `parse`.
   `line-starts`, when given, is `source`'s, already built."
  ([source spec] (make-engine source spec (build-line-starts source)))
  ([source spec line-starts]
   {:source      source
    :len         (count source)
    :pos         (volatile! 0)
    :depth       (volatile! 0)
    :line-starts line-starts
    :bom?        (and (pos? (count source)) (= \uFEFF (nth source 0)))
    :trivia-acc  (volatile! [])
    :spec        spec}))

;; ---------------------------------------------------------------------------
;; Engine primitives (public — used by grammar scanlets)
;; ---------------------------------------------------------------------------

(defn peek-char
  "Character at cursor, or nil if at EOF."
  ([engine]
   (let [i @(:pos engine)]
     (when (< i (:len engine))
       (.charAt ^String (:source engine) i))))
  ([engine offset]
   (let [i (+ @(:pos engine) offset)]
     (when (< i (:len engine))
       (.charAt ^String (:source engine) i)))))

(defn cursor
  "Current cursor position in source."
  [engine]
  @(:pos engine))

(defn advance!
  "Move cursor forward by n characters."
  [engine n]
  (vswap! (:pos engine) + n)
  nil)

(defn set-pos!
  "Set cursor to an absolute position."
  [engine pos]
  (vreset! (:pos engine) pos)
  nil)

(defn eof?
  "Is cursor at or past end of source?"
  [engine]
  (>= @(:pos engine) (:len engine)))

(defn trivia-pending?
  "True if trivia tokens have accumulated since the last non-trivia token.
   Language grammars use this to implement adjacency predicates (e.g. meme's
   `f(` vs `f (` distinction)."
  [engine]
  (boolean (seq @(:trivia-acc engine))))

(defn source-str
  "The full source string."
  [engine]
  (:source engine))

(defn source-len
  "Length of source string."
  [engine]
  (:len engine))

;; ---------------------------------------------------------------------------
;; Token production
;; ---------------------------------------------------------------------------

(defn make-token!
  "Produce a token map covering [start, cursor). Drains trivia-acc and attaches
   as :trivia/before. Token shape is identical to the legacy tokenizer output."
  [engine type start]
  (let [end @(:pos engine)
        raw (subs (:source engine) start end)
        {:keys [line col]} (pos-at engine start)
        trivia @(:trivia-acc engine)
        tok (cond-> {:type type :raw raw :offset start :line line :col col}
              (seq trivia) (assoc :trivia/before trivia))]
    (vreset! (:trivia-acc engine) [])
    tok))

(defn- eof-token
  "A zero-width token at the end of input, so the error node for input that
   ends too soon carries a position (M8). It takes no trivia: pending trivia
   belongs to the root's trailing trivia, as it would with no error."
  [engine]
  (let [offset (cursor engine)]
    (assoc (pos-at engine offset) :type :eof :raw "" :offset offset)))

(defn make-trivia-token!
  "Produce a trivia token covering [start, cursor). Does NOT drain trivia-acc.
   Used by trivia consumers — the token is pushed onto trivia-acc by skip-trivia!."
  [engine type start]
  (let [end @(:pos engine)
        raw (subs (:source engine) start end)
        {:keys [line col]} (pos-at engine start)]
    {:type type :raw raw :offset start :line line :col col}))

;; ---------------------------------------------------------------------------
;; Trivia
;; ---------------------------------------------------------------------------

(defn- trivia-pred-match
  "Check :trivia-pred fallback list for a matching trivia consumer.
   Predicates are (fn [ch] → bool)."
  [engine ch]
  (when-let [preds (get-in engine [:spec :trivia-pred])]
    (some (fn [[pred consumer]]
            (when (pred ch) consumer))
          preds)))

(defn skip-trivia!
  "Consume trivia characters, accumulating trivia tokens in trivia-acc.
   A trivia consumer may return nil to signal no match (e.g., BOM not at
   position 0). In that case, stop the trivia loop."
  [engine]
  (loop []
    (when-not (eof? engine)
      (let [ch (peek-char engine)
            consumer (or (get (:trivia (:spec engine)) ch)
                         (trivia-pred-match engine ch))]
        (when consumer
          (let [tok (consumer engine)]
            (when tok
              (vswap! (:trivia-acc engine) conj tok)
              (recur))))))))

;; ---------------------------------------------------------------------------
;; Forward declarations
;; ---------------------------------------------------------------------------

(declare parse-expr)

;; ---------------------------------------------------------------------------
;; Close-delimiter handling
;; ---------------------------------------------------------------------------

(defn expect-close!
  "If the current character matches close-char, consume it and return a close
   token of the given type. Otherwise return nil (unclosed delimiter)."
  [engine close-char close-type]
  (skip-trivia! engine)
  (when (and (not (eof? engine)) (= (peek-char engine) close-char))
    (let [start (cursor engine)]
      (advance! engine 1)
      (make-token! engine close-type start))))

(def skipped-key
  "Key under which a transparent node rides on what follows it: on the next
   real node, or on the close token when nothing follows before it.
   Namespaced so it cannot collide with a grammar's own CST keys."
  ::skipped)

(defn- transparent? [engine node]
  (contains? (:transparent-nodes (:spec engine)) (:node node)))

(defn- park
  "`x` carrying the transparent nodes that preceded it, in source order."
  [x skipped]
  (cond-> x (seq skipped) (assoc skipped-key (into (vec skipped) (get x skipped-key)))))

(defn parse-until
  "Parse expressions until a closing character. Returns [nodes close-tok].
   close-tok is nil if EOF is reached before the close character.

   A transparent node — `#_` for every Clojure surface — is never one of
   the nodes: it rides on the next real node under `skipped-key`, or on the
   close token when it is the last thing before it. A discard is not a
   child, so it cannot take a child's place: in a map it shifted every
   key/value pairing, in `#?(…)` every feature/form pair."
  [engine close-char close-type]
  (loop [nodes [] skipped []]
    (skip-trivia! engine)
    (cond
      (eof? engine)
      [nodes nil]

      (= (peek-char engine) close-char)
      (let [start (cursor engine)]
        (advance! engine 1)
        [nodes (park (make-token! engine close-type start) skipped)])

      :else
      (let [node (parse-expr engine 0)]
        (if (transparent? engine node)
          (recur nodes (conj skipped node))
          (recur (conj nodes (park node skipped)) []))))))

;; ---------------------------------------------------------------------------
;; Parselet factories — generate common nud/led functions
;; ---------------------------------------------------------------------------

(defn nud-atom
  "Factory: atom parselet (leaf node, no operands)."
  [_node-type]
  (fn [_engine tok]
    (cst :atom {:token tok})))

(defn parse-operand
  "Parse one operand for a prefix parselet, stepping over any *transparent*
   node that precedes it.

   A transparent node is one the grammar declares in `:transparent-nodes` —
   `#{:discard}` for every Clojure surface. `#_` is not a value, so a prefix
   reader macro must bind to the next REAL form: `'#_a b` is `(quote b)` in
   Clojure, not `(quote nil)` followed by `b`. `parse-until` and the top
   level step over them the same way: one rule, wherever an expression is
   fetched.

   The nodes stepped over are not dropped. They ride back on the returned
   node under `skipped-key`, so `cst->ast` can re-hang them as leading
   trivia and the printer can write them out again in the place they were
   written. A grammar with no `:transparent-nodes` gets `parse-expr`
   unchanged."
  [engine bp]
  (loop [skipped []]
    (let [node (parse-expr engine bp)]
      (if (transparent? engine node)
        ;; An unterminated run — `'#_a` at EOF — ends at the :error node
        ;; parse-expr returns, so this cannot spin.
        (recur (conj skipped node))
        (park node skipped)))))

(defn nud-prefix
  "Factory: prefix parselet (consume 1 operand)."
  ([node-type] (nud-prefix node-type 0))
  ([node-type bp]
   (fn [engine tok]
     (let [form (parse-operand engine bp)]
       (cst node-type {:token tok :form form})))))

(defn nud-prefix-two
  "Factory: prefix parselet consuming 2 operands (e.g., metadata)."
  ([node-type first-key second-key] (nud-prefix-two node-type first-key second-key 0))
  ([node-type first-key second-key bp]
   (fn [engine tok]
     (let [a (parse-operand engine bp)
           b (parse-operand engine bp)]
       (cst node-type {:token tok first-key a second-key b})))))

(defn nud-delimited
  "Factory: delimited parselet (consume children until close char)."
  [node-type close-char close-type]
  (fn [engine open-tok]
    (let [[children close-tok] (parse-until engine close-char close-type)]
      (cst node-type {:open open-tok :children children :close close-tok}))))

(defn nud-empty-or-error
  "Factory: empty-or-error parselet (empty list or bare parens error).
   Empty means no children: `(#_x)` is the empty list, its discard riding on
   the close token."
  [empty-node-type close-char close-type error-message]
  (fn [engine open-tok]
    (let [[children close-tok] (parse-until engine close-char close-type)]
      (if (and close-tok (empty? children))
        (cst empty-node-type {:open open-tok :close close-tok})
        ;; Non-empty parens without head: error
        (cst :error {:message error-message
                     :open open-tok :children children :close close-tok})))))

(defn nud-prefixed-delimited
  "Factory: prefixed-delimited parselet (prefix token + delimited body).
   extra-fn: optional (fn [prefix-tok] → extra-fields-map)."
  ([node-type open-char open-type close-char close-type]
   (nud-prefixed-delimited node-type open-char open-type close-char close-type nil))
  ([node-type open-char open-type close-char close-type extra-fn]
   (fn [engine ns-tok]
     (skip-trivia! engine)
     (let [open-tok (when (and (not (eof? engine)) (= (peek-char engine) open-char))
                      (let [start (cursor engine)]
                        (advance! engine 1)
                        (make-token! engine open-type start)))
           [children close-tok] (if open-tok
                                  (parse-until engine close-char close-type)
                                  [[] nil])]
       (cst node-type (merge {:ns ns-tok :open open-tok
                              :children children :close close-tok}
                             (when extra-fn (extra-fn ns-tok))))))))

(defn led-call
  "Factory: call parselet (head + delimited args)."
  [node-type close-char close-type]
  (fn [engine lhs open-tok]
    (let [[args close-tok] (parse-until engine close-char close-type)]
      (cst node-type {:head lhs :open open-tok :args args :close close-tok}))))

(defn led-infix
  "Factory: binary infix parselet."
  ([node-type] (led-infix node-type nil))
  ([node-type right-bp]
   (fn [engine lhs op-tok]
     (let [rhs (parse-expr engine (or right-bp 0))]
       (cst node-type {:left lhs :token op-tok :right rhs})))))

;; ---------------------------------------------------------------------------
;; Predicate helpers — for :when clauses in led rules
;; ---------------------------------------------------------------------------

(defn next-char-is?
  "Factory: returns a predicate that checks if the char after cursor matches ch."
  [ch]
  (fn [engine]
    (let [pos (inc (cursor engine))]
      (and (< pos (source-len engine))
           (= (.charAt ^String (source-str engine) pos) ch)))))

(defn next-char-is-not?
  "Factory: returns a predicate that checks if the char after cursor does NOT match ch."
  [ch]
  (fn [engine]
    (let [pos (inc (cursor engine))]
      (or (>= pos (source-len engine))
          (not= (.charAt ^String (source-str engine) pos) ch)))))

;; ---------------------------------------------------------------------------
;; Multi-char operator helpers — for led rules with 2+ char operators
;; ---------------------------------------------------------------------------

(defn led-infix-2char
  "Factory: two-character infix parselet (==, !=, &&, ||, etc.).
   Consumes the second character after single-char dispatch."
  [node-type bp]
  (fn [engine lhs op-tok]
    (advance! engine 1)
    (let [rhs (parse-expr engine bp)]
      (cst node-type {:left lhs :token op-tok :right rhs}))))

(defn led-comparison-or-equal
  "Factory: led parselet for < or <= (or > or >=).
   Peeks at next char — if =, consumes it and uses eq-type; otherwise uses base-type."
  [base-type eq-type bp]
  (fn [engine lhs op-tok]
    (if (and (not (eof? engine)) (= (peek-char engine) \=))
      (do (advance! engine 1)
          (let [rhs (parse-expr engine bp)]
            (cst eq-type {:left lhs :token op-tok :right rhs})))
      (let [rhs (parse-expr engine bp)]
        (cst base-type {:left lhs :token op-tok :right rhs})))))

(defn led-compound
  "Factory: compound expression parselet (;).
   Handles trailing separator (returns nil right side)."
  [node-type bp]
  (fn [engine lhs op-tok]
    (skip-trivia! engine)
    (if (or (eof? engine) (= (peek-char engine) \)))
      (cst node-type {:left lhs :token op-tok :right nil})
      (let [rhs (parse-expr engine bp)]
        (cst node-type {:left lhs :token op-tok :right rhs})))))

;; ---------------------------------------------------------------------------
;; Nud dispatch
;; ---------------------------------------------------------------------------

(defn- nud-pred-match
  "Check :nud-pred fallback list for a matching nud parselet.
   Predicates are (fn [ch engine] → bool) — receive both the character
   and the engine for lookahead."
  [engine ch]
  (when-let [preds (get-in engine [:spec :nud-pred])]
    (some (fn [[pred parselet]]
            (when (pred ch engine) parselet))
          preds)))

;; ---------------------------------------------------------------------------
;; Led matching
;; ---------------------------------------------------------------------------

(defn- matching-led
  "Find the first led rule matching the current character at the given min-bp."
  [engine min-bp]
  (when-not (eof? engine)
    (let [ch (peek-char engine)]
      (first (filter (fn [rule]
                       (and (= (:char rule) ch)
                            (> (:bp rule) min-bp)
                            (if-let [pred (:when rule)]
                              (pred engine)
                              true)))
                     (:led (:spec engine)))))))

;; ---------------------------------------------------------------------------
;; Core Pratt loop
;; ---------------------------------------------------------------------------

(defn parse-expr
  "Parse one expression at the given minimum binding power."
  [engine min-bp]
  (skip-trivia! engine)
  (if (eof? engine)
    (cst :error {:message "Unexpected end of input" :token (eof-token engine)})
    (let [max-depth (:max-depth (:spec engine))
          d (vswap! (:depth engine) inc)]
      (if (and max-depth (> d max-depth))
        (do (vswap! (:depth engine) dec)
            ;; Marked as a reader's error, as `meme.tools.clj.errors/meme-error`
            ;; marks one; the keyword is written out so this generic engine
            ;; requires nothing Clojure-specific.
            (throw (ex-info "Maximum nesting depth exceeded"
                            (assoc (pos-at engine @(:pos engine))
                                   :meme.tools.clj.errors/reader-error true))))
        (let [ch (peek-char engine)
              nud-fn (or (get (:nud (:spec engine)) ch)
                         (nud-pred-match engine ch))
              lhs (if nud-fn
                    (nud-fn engine)
                    ;; Unknown character — consume as :invalid.
                    ;; Consume surrogate pairs (2 UTF-16 code units) as one token.
                    (let [start (cursor engine)
                          ;; Portable code point. `ch` is a Character on JVM but
                          ;; a one-char String on CLJS, where (int s) coerces to
                          ;; 0 — which would silently disable surrogate-pair
                          ;; merging on CLJS. Mirror meme.tools.lexer/char-code
                          ;; (can't require it: lexer depends on parser).
                          code (fn [c] #?(:clj (int ^Character c)
                                          :cljs (.charCodeAt (str c) 0)))
                          ch-code (code ch)
                          pair? (and (<= 0xD800 ch-code 0xDBFF)
                                     (let [next-ch (peek-char engine 1)]
                                       (and next-ch
                                            (<= 0xDC00 (code next-ch) 0xDFFF))))]
                      (advance! engine (if pair? 2 1))
                      (cst :error {:token (make-token! engine :invalid start)
                                   :message (str "Unexpected token: :invalid")})))
              result
              (loop [lhs lhs]
                (skip-trivia! engine)
                ;; A transparent node takes no postfix: it is not a value, so
                ;; it cannot be a call's head.
                (if-let [led (when-not (transparent? engine lhs) (matching-led engine min-bp))]
                  ;; Led matched — consume the opening char and call the led parselet
                  (let [start (cursor engine)]
                    (advance! engine 1)
                    (let [open-tok (make-token! engine (:open-type led) start)]
                      (recur ((:fn led) engine lhs open-tok))))
                  lhs))]
          (vswap! (:depth engine) dec)
          result)))))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(def ^:private last-line-starts
  "`[source line-starts]` of the source `parse-one` read last. A caller
   reading a source form by form calls it once per form, and positions need
   the whole source's line starts: built each time, that was quadratic in
   the source's length. Kept by identity, so equal text in another string
   is built again, and only for the last source, which it holds until the
   next."
  (atom nil))

(defn- line-starts-of [source]
  (let [[s starts] @last-line-starts]
    (if (identical? s source)
      starts
      (let [starts (build-line-starts source)]
        (reset! last-line-starts [source starts])
        starts))))

(defn parse-one
  "Parse the one top-level node at or after offset `pos` of `source`.
   Returns `[nodes end]`:
   - `nodes` is what `parse` would give for the text from `pos` to `end`;
   - `end` is the offset just past the node's last token, before any trivia
     after it, so a caller can read on from there.
   Transparent nodes before the node ride on it, as in `parse`. With only
   trivia and transparent nodes left, `nodes` is empty, with them in its
   metadata as `parse` leaves them, and `end` is the source's length.
   Positions are the whole source's. The source's line starts are kept
   from one call to the next while it is the same string, so reading it
   form by form is linear."
  [source spec pos]
  (let [engine (make-engine source spec (line-starts-of source))]
    (set-pos! engine pos)
    (loop [skipped []]
      (skip-trivia! engine)
      (if (eof? engine)
        (let [trailing @(:trivia-acc engine)
              m (cond-> {} (seq trailing) (assoc :trivia/after trailing)
                           (seq skipped) (assoc skipped-key skipped))]
          [(cond-> [] (seq m) (with-meta m)) (cursor engine)])
        (let [node (parse-expr engine 0)]
          (if (transparent? engine node)
            (recur (conj skipped node))
            ;; A postfix rule looks past trivia for its operator, so the
            ;; cursor may stand past what follows the node. The node ends
            ;; where that trivia begins.
            (let [after @(:trivia-acc engine)]
              [[(park node skipped)]
               (if (seq after) (:offset (first after)) (cursor engine))])))))))

(defn parse
  "Parse a source string into a vector of CST nodes using the given grammar spec."
  [source spec]
  (if (zero? (count source))
    []
    (let [engine (make-engine source spec)]
      (loop [nodes [] skipped []]
        (skip-trivia! engine)
        (if (eof? engine)
          ;; What follows the last node is the root's: its trailing trivia,
          ;; and the transparent nodes written after it, under `skipped-key`.
          (let [trailing @(:trivia-acc engine)
                m (cond-> {} (seq trailing) (assoc :trivia/after trailing)
                             (seq skipped) (assoc skipped-key skipped))]
            (cond-> nodes (seq m) (with-meta m)))
          (let [node (parse-expr engine 0)]
            (if (transparent? engine node)
              (recur nodes (conj skipped node))
              (recur (conj nodes (park node skipped)) []))))))))

