(ns meme.tools.clj.ast.nodes
  "AST node taxonomy for the Clojure-surface tier.

  Twenty-five record types representing every Clojure form shape with
  notation, position, and trivia preserved as fields (not metadata).
  This is the lossless tier: tooling that needs round-trip fidelity,
  scoped refactoring, or position-attributed warnings consumes AST
  nodes directly.  The plain-form pipeline (`forms->m1clj`,
  `forms->clj`) is intentionally lossy — it sees plain Clojure values
  with no notation data.

  Field shapes:
    pos     — {:line :col} (nil on programmatically constructed nodes).
              (End/offset/file spans are not currently populated.)
    trivia  — [{:type :comment|:whitespace|:discard, :raw \"...\"} ...]
              leading trivia, in source order
    raw     — preserved source text where escape spellings differ from
              the resolved value (numbers, strings, chars)

  All records implement the AstNode protocol, exposing `children` (a vec
  of child nodes in source order, empty for atomic literals) and
  `rebuild` (return a same-type node with new children substituted).")

(defprotocol AstNode
  (-children [n] "Vec of child AST nodes in source order. Empty for atomic literals.")
  (-rebuild [n new-children] "Return a same-type node with new children substituted."))

(defn children
  "Vec of child AST nodes in source order."
  [n]
  (-children n))

(defn rebuild
  "Return a same-type AST node with `new-children` substituted."
  [n new-children]
  (-rebuild n new-children))

;; ---------------------------------------------------------------------------
;; Atomic literals — no children.
;; ---------------------------------------------------------------------------

(defrecord CljSymbol [name ns pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

(defrecord CljKeyword [name ns auto-resolve? pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

(defrecord CljNumber [value raw pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

(defrecord CljString [value raw pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

(defrecord CljChar [value raw pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

(defrecord CljRegex [pattern pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

(defrecord CljNil [pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

(defrecord CljBool [value pos trivia]
  AstNode
  (-children [_] [])
  (-rebuild [n _] n))

;; ---------------------------------------------------------------------------
;; Collections — children-bearing.
;; ---------------------------------------------------------------------------

(defrecord CljList [children pos trivia close-trivia]
  AstNode
  (-children [_] children)
  (-rebuild [n cs] (assoc n :children (vec cs))))

(defrecord CljVector [children pos trivia close-trivia]
  AstNode
  (-children [_] children)
  (-rebuild [n cs] (assoc n :children (vec cs))))

(declare map-entries)

;; A map, a set and a namespaced map built from source also carry
;; `:close-pos`, the position of their closing delimiter, where Clojure's
;; reader reports a duplicate key. It is not a field: a node built by hand
;; has none, and a duplicate in it is reported at `:pos`.
(defrecord CljMap [pairs pos trivia close-trivia]
  AstNode
  (-children [_] (into [] cat pairs))
  (-rebuild [n cs] (assoc n :pairs (map-entries cs))))

(defrecord CljSet [children pos trivia close-trivia]
  AstNode
  (-children [_] children)
  (-rebuild [n cs] (assoc n :children (vec cs))))

;; ---------------------------------------------------------------------------
;; Reader-macro nodes — sugar that survives round-trip.
;;
;; Each wraps a single inner `form`. The notation (quote, deref, var,
;; backtick, tilde, tilde-at, anon-fn, discard) is the node type itself,
;; — sugar form lives on the AST node, not in metadata.
;; ---------------------------------------------------------------------------

(defrecord CljQuote [form pos trivia notation]
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defrecord CljDeref [form pos trivia]
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defrecord CljVar [form pos trivia]
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defrecord CljSyntaxQuote [form pos trivia]
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defrecord CljUnquote [form pos trivia]
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defrecord CljUnquoteSplicing [form pos trivia]
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defrecord CljAnonFn [body arity pos trivia close-trivia]
  AstNode
  (-children [_] [body])
  (-rebuild [n [c]] (assoc n :body c)))

(defrecord CljDiscard [form pos trivia]
  ;; A discard is trivia that carries a form: it rides in a node's `:trivia`,
  ;; `:close-trivia` or the root's `:trailing-trivia` as
  ;; `{:type :discard :node <CljDiscard>}`, never as a child, so it cannot
  ;; take a child's place. A stacked `#_#_ a b` is `#_` over `b`, and `b`
  ;; carries `#_a` in its own trivia.
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defn discards
  "The `CljDiscard` nodes among `trivia` entries, in source order."
  [trivia]
  (into [] (comp (filter #(= :discard (:type %))) (map :node)) trivia))

;; ---------------------------------------------------------------------------
;; Compound nodes.
;; ---------------------------------------------------------------------------

(defrecord CljTagged [tag form pos trivia]
  AstNode
  (-children [_] [form])
  (-rebuild [n [c]] (assoc n :form c)))

(defrecord CljReaderCond [pairs splicing? pos trivia close-trivia]
  AstNode
  (-children [_] (into [] cat pairs))
  (-rebuild [n cs] (assoc n :pairs (vec (partition-all 2 cs)))))

(defn reader-cond?
  "Is x a reader conditional node, `#?` or `#?@`?"
  [x]
  (instance? CljReaderCond x))

(defn splice?
  "Is x a splicing reader conditional, `#?@`?"
  [x]
  (and (instance? CljReaderCond x) (boolean (:splicing? x))))

(defn map-entries
  "Group a map literal's items into its entries. A `#?@` holds a number of
  items that depends on the platform, so it is an entry of its own and
  pairing restarts after it; the rest pair off two by two. Paired straight
  across a splice, every entry after it had its value in the key column.
  `splice?` recognizes a splice among `items`: AST nodes by default, and a
  printer walking forms passes its own."
  ([items] (map-entries splice? items))
  ([splice? items]
   (into [] (mapcat (fn [run]
                      (if (splice? (first run)) (map vector run) (partition-all 2 run))))
         (partition-by (comp boolean splice?) items))))

;; `chain` holds the markers in source order, the outermost first: `^:a ^:b x`
;; is `[:a :b]` and target `x`.
(defrecord CljMeta [chain target pos trivia]
  AstNode
  (-children [_] (conj (vec chain) target))
  (-rebuild [n cs] (assoc n :chain (vec (butlast cs)) :target (last cs))))

(defrecord CljNamespacedMap [ns auto-resolve? inner pos trivia close-trivia]
  AstNode
  (-children [_] [inner])
  (-rebuild [n [c]] (assoc n :inner c)))

;; ---------------------------------------------------------------------------
;; Top-level container.
;; ---------------------------------------------------------------------------

(defrecord CljRoot [children trailing-trivia pos]
  AstNode
  (-children [_] children)
  (-rebuild [n cs] (assoc n :children (vec cs))))

;; ---------------------------------------------------------------------------
;; Predicates & helpers
;; ---------------------------------------------------------------------------

(defn ast-node?
  "True if `x` participates in the AstNode protocol."
  [x]
  (satisfies? AstNode x))

(def ^:private notation-keys
  "Fields that capture how the source was spelled, not what it means.
  Stripped before `ast=` comparison so that `42` and `0x2A` are equal,
  identical symbols at different positions are equal, `'(x y z)` and
  m2clj's bare-paren `(x y z)` (both CljQuote, differing only in
  :notation) are equal, etc."
  #{:pos :close-pos :trivia :close-trivia :trailing-trivia :raw :notation})

(def ^:private child-bearing-keys
  "Fields holding child AST nodes. Compared recursively via `ast=`
  rather than directly so children's own notation fields don't leak in."
  #{:children :pairs :form :body :chain :target :inner})

(defn ast=
  "Structural equality ignoring notation (pos, trivia, raw source spelling),
  but not the forms a `#_` discards, which trivia carries.

  Two nodes are `ast=` if they have the same record type, matching
  semantic fields (name, value, tag, etc.), and matching children
  (compared recursively). Use this instead of `=` when comparing AST
  nodes for refactor / lint purposes — defrecord's `=` is too strict
  because it includes positional metadata."
  [a b]
  (and (= (type a) (type b))
       (let [strip #(apply dissoc % (concat notation-keys child-bearing-keys))
             ca (children a)
             cb (children b)
             ;; A discard is read and thrown away, and a `%` in one is an
             ;; argument: `#(f %1 #_%2)` takes two, `#(f %1)` one. So the
             ;; discarded forms are compared, wherever trivia carries them;
             ;; comments and whitespace are not (W24).
             da (mapcat #(discards (get a %)) [:trivia :close-trivia :trailing-trivia])
             db (mapcat #(discards (get b %)) [:trivia :close-trivia :trailing-trivia])]
         (and (= (strip a) (strip b))
              (= (count ca) (count cb))
              (every? identity (map ast= ca cb))
              (= (count da) (count db))
              (every? identity (map ast= da db))))))
