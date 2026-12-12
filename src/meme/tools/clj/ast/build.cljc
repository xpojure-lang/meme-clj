(ns meme.tools.clj.ast.build
  "Build the AST tier from a CST.

   Walks the parser's CST and produces records from `meme.tools.clj.ast.nodes`
   that capture position, trivia, sugar-form, raw spelling, and namespace
   prefix as record fields. Reuses the existing atomic resolvers
   (`resolve/resolve-number`, `resolve-char`, etc.) and disassembles
   their results into AST node fields.

   Pipeline: scanner → trivia-attacher → pratt-parser → **cst→ast** → ast→form (eval-time)"
  (:require [clojure.string :as str]
            [meme.tools.clj.ast.nodes :as nodes]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.resolve :as resolve]
            [meme.tools.parser :as pratt]))

;; ---------------------------------------------------------------------------
;; Position / trivia extraction
;; ---------------------------------------------------------------------------

(defn- tok-pos [tok]
  (when tok (select-keys tok [:line :col])))

(defn- leading-token
  "The node's own first token in source order. A node spelled with a prefix
   and a delimiter (`#?` + `(`, `#:a` + `{`) owns both, and whatever was
   written in front of the node rides on the prefix. Ordering the fields by
   name instead of by offset took the delimiter and deleted the comment (C1)."
  [node]
  (let [toks (keep #(get node %) [:token :ns :open])]
    (when (seq toks)
      (apply min-key :offset toks))))

(defn- node-pos [node]
  (or (tok-pos (leading-token node))
      {:line 1 :col 1}))

(defn- trivia-from
  "Vec of trivia items from a token's :trivia/before. Empty when absent."
  [tok]
  (vec (:trivia/before tok)))

(declare cst->ast-node)

(defn- discard-entries
  "Trivia entries for the discards the parser parked (under
   `pratt/skipped-key`) on a node or a token."
  [x opts]
  (mapv (fn [d] {:type :discard :node (cst->ast-node d opts)})
        (get x pratt/skipped-key)))

(defn- close-trivia
  "A collection's close trivia: the discards written before its closing
   delimiter, then the trivia the delimiter's token carries — which is the
   order they were written in."
  [node opts]
  (into (discard-entries (:close node) opts) (trivia-from (:close node))))

(defn- closed-at
  "`ast-node`, a map, set or namespaced map, with the position of the
   closing delimiter that `node`, its CST node, ends with, under
   `:close-pos`. Clojure's reader builds such a collection once it has read
   that delimiter, and a duplicate key is reported there."
  [node ast-node]
  (assoc ast-node :close-pos (tok-pos (:close node))))

(defn- check-closed!
  [node ctx-name]
  (when-not (:close node)
    (errors/meme-error
      (str "Unclosed " ctx-name " — expected closing delimiter")
      (assoc (node-pos node) :incomplete true))))

;; ---------------------------------------------------------------------------
;; Atomic resolution → AST node
;;
;; Each branch parses raw source text into a canonical AST node, using the
;; existing resolvers for the heavy lifting (parse rules, error messages,
;; CLJS asymmetries) and disassembling their outputs into structured fields.
;; ---------------------------------------------------------------------------

(defn- symbol-atom [tok pos trivia]
  (let [raw (:raw tok)]
    (case raw
      "nil"   (nodes/->CljNil pos trivia)
      "true"  (nodes/->CljBool true pos trivia)
      "false" (nodes/->CljBool false pos trivia)
      ;; Symbol validity, matching Clojure's LispReader:
      ;; leading `/` only as the bare `/`; trailing `:` never; trailing `/`
      ;; only as `/` or the `ns//` division form (foo//, clojure.core//).
      (do
        (when (or (and (str/starts-with? raw "/") (not= raw "/"))
                  (str/ends-with? raw ":")
                  (and (str/ends-with? raw "/") (not= raw "/")
                       (not (str/ends-with? raw "//"))))
          (errors/meme-error (str "Invalid token: " raw) pos))
        (if (re-find #"/[0-9][^/]*$" raw)
          ;; A digit after the last `/` is no name to Clojure's `symbolPat`;
          ;; `matchSymbol` then tries `arraySymbolPat`,
          ;; `([\D&&[^/:]].*)/([1-9])`, an array class of the component
          ;; before that `/` (W77). `\D` is ASCII there.
          (if-let [[_ component dims] (re-matches #"([^0-9/:].*)/([1-9])" raw)]
            (nodes/->CljSymbol dims component pos trivia)
            (errors/meme-error (str "Invalid token: " raw) pos))
          (let [s (symbol raw)]
            (nodes/->CljSymbol (name s) (namespace s) pos trivia)))))))

(defn- namespaced-map-prefix-error
  "Why `token`, written after `#:` or `#::`, names no namespace, or nil.
   Clojure's `readNamespacedMap` reads it as a form and takes only a symbol
   with no namespace: a keyword, a number, `nil`, `true` or `false` names
   none, and neither does `a/b`. A token that is no symbol at all is an
   invalid token, by `symbol-atom`'s rules and `::` within."
  [token]
  (let [invalid (str "Invalid token: " token)
        none (str "Namespaced map must specify a valid namespace: " token)]
    (cond
      (= token ":") invalid
      (or (str/starts-with? token ":")
          (re-find #"^[+-]?\d" token)
          (#{"nil" "true" "false"} token)) none
      (or (and (str/starts-with? token "/") (not= token "/"))
          (str/ends-with? token ":")
          (str/includes? token "::")
          (and (str/ends-with? token "/") (not= token "/"))) invalid
      (and (str/includes? token "/") (not= token "/")) none)))

(defn- keyword-atom
  "Parse a keyword token into a CljKeyword AST node.

  Captures source structure (name, namespace alias, auto-resolve flag);
  does NOT resolve the alias to a real namespace. Resolution happens at
  ast→form lowering time, where the `:resolve-keyword` opt may apply."
  [tok pos trivia]
  (let [raw (:raw tok)
        loc (tok-pos tok)]
    (when (str/starts-with? raw ":::")
      (errors/meme-error (str "Invalid token: " raw) loc))
    (if (str/starts-with? raw "::")
      (let [body (subs raw 2)]
        (when (or (= body "") (str/starts-with? body "/") (str/ends-with? body "/"))
          (errors/meme-error (str "Invalid token: " raw) loc))
        (let [slash (str/index-of body "/")]
          (if (some? slash)
            (nodes/->CljKeyword (subs body (inc slash)) (subs body 0 slash) true pos trivia)
            (nodes/->CljKeyword body nil true pos trivia))))
      (let [s (subs raw 1)]
        (cond
          (= s "/") (nodes/->CljKeyword "/" nil false pos trivia)
          ;; :ns// — division keyword (ns + name "/"); precedes trailing-/ reject.
          (and (str/ends-with? s "//")
               (> (count s) 2)
               (not (str/includes? (subs s 0 (- (count s) 2)) "/")))
          (nodes/->CljKeyword "/" (subs s 0 (- (count s) 2)) false pos trivia)
          (or (= s "")
              (str/starts-with? s "/")
              (str/ends-with? s ":")
              (str/ends-with? s "/")
              (str/includes? s "::"))
          (errors/meme-error (str "Invalid token: " raw) loc)
          :else
          (let [i (str/index-of s "/")]
            (if (some? i)
              (let [ns-part (subs s 0 i)
                    name-part (subs s (inc i))]
                (when (or (= ns-part "") (= name-part ""))
                  (errors/meme-error (str "Invalid token: " raw) loc))
                (nodes/->CljKeyword name-part ns-part false pos trivia))
              (nodes/->CljKeyword s nil false pos trivia))))))))

(defn- number-atom [tok pos trivia opts]
  (let [raw (:raw tok)
        loc (tok-pos tok)
        v ((or (:resolve-number opts) resolve/resolve-number) raw loc)
        [value src] (if (forms/raw? v) [(:value v) (:raw v)] [v raw])]
    (nodes/->CljNumber value src pos trivia)))

(defn- string-atom
  "A string node: `:value` the string, `:raw` its spelling. The resolver
   wraps a string written with a `\\u` or octal escape in a `CljRaw`; the
   node holds what it wraps, as a number's and a character's do, so two
   nodes for `\"A\"` and `\"\\u0041\"` hold the same value (W24)."
  [tok pos trivia]
  (let [raw (:raw tok)
        v (resolve/resolve-string raw (tok-pos tok))]
    (nodes/->CljString (if (forms/raw? v) (:value v) v) raw pos trivia)))

(defn- char-atom [tok pos trivia]
  (let [raw (:raw tok)
        v (resolve/resolve-char raw (tok-pos tok))
        [value src] (if (forms/raw? v) [(:value v) (:raw v)] [v raw])]
    (nodes/->CljChar value src pos trivia)))

(defn- regex-atom [tok pos trivia]
  ;; The AST stores the pattern source (between #" and ") so the tier
  ;; stays portable. We still call resolve-regex at build time to validate
  ;; — it throws on unterminated / malformed regex (the parser produces
  ;; the token regardless of whether the closing " is present).
  (let [raw (:raw tok)]
    (resolve/resolve-regex raw (tok-pos tok))
    (let [pattern (subs raw 2 (dec (count raw)))]
      (nodes/->CljRegex pattern pos trivia))))

(defn- atom-node [node opts]
  (let [tok (:token node)
        pos (tok-pos tok)
        trivia (trivia-from tok)]
    (case (:type tok)
      :symbol       (symbol-atom tok pos trivia)
      :keyword      (keyword-atom tok pos trivia)
      :number       (number-atom tok pos trivia opts)
      :string       (string-atom tok pos trivia)
      :char-literal (char-atom tok pos trivia)
      :regex        (regex-atom tok pos trivia)
      (errors/meme-error (str "Unknown atom type: " (:type tok)) (tok-pos tok)))))

;; ---------------------------------------------------------------------------
;; Children walker
;; ---------------------------------------------------------------------------

(defn- read-children
  "Build a vector of CST children. Reader conds are preserved as records (no
  splicing at read time)."
  [children opts]
  (mapv #(cst->ast-node % opts) children))

(defn- odd-entries?
  "Does a map literal's `items` hold an odd number of forms, whatever the
   platform? Not while one of them is a reader conditional: a `#?@` stands
   for any number of forms and a `#?` for one or none, so the count is
   unknown until a platform is chosen. Lowering checks the parity then —
   eval mode after it selects, as Clojure's `:allow` reader does, and
   tooling mode counting each conditional as one form, as `:preserve` does
   (P1-1, G6-6). `{:a #?(:clj 1) #?(:cljs 2)}` is a map on both platforms;
   refusing it here made `meme format` refuse a file `meme run` reads."
  [items]
  (and (odd? (count items))
       (not-any? nodes/reader-cond? items)))

;; ---------------------------------------------------------------------------
;; Main walker
;; ---------------------------------------------------------------------------

(defn- hang-leading
  "Prepend trivia `entries` to the node that holds `ast`'s leading trivia. A
   call written `f(x)` has no token of its own before its head, so what was
   written before the call — comments, line breaks — rides on the head, and
   a discard written there goes in front of it, in source order."
  [ast cst entries]
  (if (and (= :call (:node cst)) (instance? meme.tools.clj.ast.nodes.CljList ast))
    (update-in ast [:children 0] hang-leading (:head cst) entries)
    (update ast :trivia #(into entries (vec %)))))

(defn- attach-skipped-discards
  "Re-hang the transparent nodes the parser stepped over as leading
   `:discard` trivia on the node they preceded.

   `#_` is not a value, so a prefix reader macro binds past it — but the text
   is still the user's, and a formatter that deleted it would be F1 all over
   again, introduced by the fix for F5.

   Trivia rather than a positional child, for a reason worth writing down: a
   child would have to be spliced into the ENCLOSING collection, and inside a
   map that shifts every key/value pairing. Trivia rides on the node and
   cannot disturb its siblings.

   The entry carries the built `CljDiscard` node rather than a raw string, so
   the printers reuse the `#_` branch they already have instead of growing a
   second way to render a discard."
  [ast cst opts]
  (if (seq (get cst pratt/skipped-key))
    (hang-leading ast cst (discard-entries cst opts))
    ast))

(defn cst->ast-node
  "Walk a single CST node, return the AST representation."
  [node opts]
  (let [depth (or (::depth opts) 0)]
    (when (>= depth forms/max-parse-depth)
      (errors/meme-error "Maximum nesting depth exceeded" (node-pos node))))
  (let [opts (update opts ::depth (fnil inc 0))
        pos  (node-pos node)
        ;; CST nodes themselves don't carry trivia — trivia rides on tokens,
        ;; and a node's leading trivia rides on its first one.
        trivia (trivia-from (leading-token node))]
    (attach-skipped-discards
     (case (:node node)

      :atom
      (atom-node node opts)

      :call
      ;; A call written `f(x)` starts where its head does — for a chained
      ;; call `f(x)(y)`, its head's head: at `f`. Placed at its `(`, the
      ;; outer call of `f(x)(y)(z)` was at the second group, and on another
      ;; line than `f` when a group broke one.
      (do (check-closed! node "call")
          (let [head (cst->ast-node (:head node) opts)
                args (read-children (:args node) opts)]
            (nodes/->CljList (into [head] args) (or (:pos head) pos) trivia
                             (close-trivia node opts))))

      :list
      ;; Two parser-engine shapes feed this branch:
      ;;   • m1clj grammar's `()` empty case — no :children field, no head extraction
      ;;   • native-Clojure grammar's `(f x y)` — :children holds head + args
      ;; Both lower to a CljList. check-closed! tolerates the empty-paren node
      ;; from m1clj's nud-empty-or-error (which always emits :close).
      ;; The clj grammar's `#(…)` body is a synthetic `:list` holding the
      ;; anon-fn's own open and close tokens. It owns neither: their trivia
      ;; is the anon-fn's, and read twice it was written twice (M6).
      (do (check-closed! node "list")
          (nodes/->CljList
            (read-children (:children node) opts) pos
            (if (:synthetic? node) [] trivia)
            (if (:synthetic? node) [] (close-trivia node opts))))

      :vector
      (do (check-closed! node "vector")
          (nodes/->CljVector
            (read-children (:children node) opts) pos trivia (close-trivia node opts)))

      :bare-list
      ;; m2clj's bare-paren-as-list-literal: (x y z) at no-adjacency reads to
      ;; this CST node. Lifts to (quote (x y z)) at the AST tier — semantically
      ;; equivalent to '(x y z), distinguished only by the :bare notation.
      ;; The synthesized outer CljQuote owns the leading trivia and position;
      ;; the inner CljList carries empty trivia so a comment before the bare
      ;; paren isn't attributed to (and potentially emitted by) both nodes.
      ;; Mirrors the :tick branch, where the quote owns its leading trivia.
      (do (check-closed! node "list")
          (let [inner (nodes/->CljList
                        (read-children (:children node) opts) pos []
                        (close-trivia node opts))]
            (nodes/->CljQuote inner pos trivia :bare)))

      :map
      (do (check-closed! node "map")
          (let [items (read-children (:children node) opts)]
            ;; Count only real forms — discards retained in `items` (and in
            ;; :pairs, for tooling) must not flip parity. lower-map re-filters
            ;; discards before building the runtime map.
            (when (odd-entries? items)
              (errors/meme-error "Map must contain an even number of forms" pos))
            (closed-at node (nodes/->CljMap (nodes/map-entries items) pos trivia
                                            (close-trivia node opts)))))

      :set
      (do (check-closed! node "set")
          (closed-at node (nodes/->CljSet
                            (read-children (:children node) opts) pos trivia
                            (close-trivia node opts))))

      :quote
      (nodes/->CljQuote (cst->ast-node (:form node) opts) pos trivia :tick)

      :deref
      (nodes/->CljDeref (cst->ast-node (:form node) opts) pos trivia)

      :var-quote
      ;; Any form: what a `var` may name is the compiler's rule (DIFF-6).
      (nodes/->CljVar (cst->ast-node (:form node) opts) pos trivia)

      :syntax-quote
      (nodes/->CljSyntaxQuote (cst->ast-node (:form node) opts) pos trivia)

      :unquote
      (nodes/->CljUnquote (cst->ast-node (:form node) opts) pos trivia)

      :unquote-splicing
      (nodes/->CljUnquoteSplicing (cst->ast-node (:form node) opts) pos trivia)

      :discard
      ;; Reached only through `discard-entries`: the parser never makes a
      ;; discard a child. A stacked `#_#_ a b` is `#_` over `b`, which carries
      ;; `#_a` as its own leading trivia.
      (nodes/->CljDiscard (cst->ast-node (:form node) opts) pos trivia)

      :tagged
      (let [tag-raw (:raw (:token node))
            tag (subs tag-raw 1)]
        (nodes/->CljTagged tag (cst->ast-node (:form node) opts) pos trivia))

      :meta
      (let [m-ast (cst->ast-node (:meta node) opts)
            target (cst->ast-node (:target node) opts)
            meta-target? (instance? meme.tools.clj.ast.nodes.CljMeta target)
            ;; Flatten chained metadata (^:a ^:b x) into one chain, in source
            ;; order: `[:a :b]`, the outermost marker first, as `children`
            ;; promises (W25). The intermediate CljMeta's own leading trivia
            ;; — e.g. a comment between stacked markers (^:a ;;c\n ^:b x) —
            ;; precedes its OUTERMOST marker, which is the FIRST element of
            ;; its chain. Fold it there so the lossless tier keeps it (it was
            ;; silently dropped before); the printer emits it ahead of that
            ;; marker.
            inner-chain (when meta-target? (vec (:chain target)))
            inner-chain (if (and meta-target?
                                 (seq (:trivia target))
                                 (seq inner-chain))
                          (update-in inner-chain [0 :trivia]
                                     #(into (vec (:trivia target)) (vec %)))
                          inner-chain)
            chain (into [m-ast] inner-chain)
            inner-target (if meta-target?
                           (:target target)
                           target)]
        (nodes/->CljMeta chain inner-target pos trivia))

      :anon-fn
      (do (check-closed! node "anonymous function")
          (when (::in-anon-fn opts)
            (errors/meme-error "Nested #() are not allowed" pos))
          (let [effective (read-children (:children node)
                                         (assoc opts ::in-anon-fn true))]
            (when (empty? effective)
              (errors/meme-error "#() requires a body" pos))
            (let [body (if (= 1 (count effective))
                         (first effective)
                         ;; Multi-form body — wrap in an implicit do-list.
                         (nodes/->CljList
                           (into [(nodes/->CljSymbol "do" nil pos [])] effective)
                           pos [] []))
                  ;; Arity is computed from %-symbols in the body during
                  ;; ast→form lowering. AST stores raw body for fidelity;
                  ;; arity is :unresolved at AST time.
                  arity :unresolved]
              ;; What was written before the `)` is inside the `#()`: a
              ;; discarded `#()` there is nested too.
              (nodes/->CljAnonFn body arity pos trivia
                                 (close-trivia node (assoc opts ::in-anon-fn true))))))

      :namespaced-map
      (do (check-closed! node "namespaced map")
          (let [ns-raw (:raw (:ns node))
                auto-resolve? (str/starts-with? ns-raw "#::")
                ns-name (if auto-resolve? (subs ns-raw 3) (subs ns-raw 2))]
            (when (and (str/blank? ns-name) (not auto-resolve?))
              (errors/meme-error "Namespaced map must specify a namespace" pos))
            (when-let [msg (and (seq ns-name) (namespaced-map-prefix-error ns-name))]
              (errors/meme-error msg pos))
            (let [items (read-children (:children node) opts)]
              (when (odd-entries? items)
                (errors/meme-error "Namespaced map must contain even number of forms" pos))
              (let [inner-map (nodes/->CljMap (nodes/map-entries items) pos [] [])]
                (closed-at node (nodes/->CljNamespacedMap ns-name auto-resolve? inner-map pos
                                                          trivia (close-trivia node opts)))))))

      :reader-cond
      (do (check-closed! node "reader conditional")
          (let [items (read-children (:children node) opts)
                pairs (vec (partition-all 2 items))]
            (nodes/->CljReaderCond pairs (boolean (:splicing? node)) pos trivia
                                   (close-trivia node opts))))

      :error
      (let [msg (or (:message node) "Parse error")
            eof? (or (str/includes? msg "end of input")
                     (str/includes? msg "Unexpected end"))]
        (errors/meme-error msg (cond-> pos eof? (assoc :incomplete true))))

      (errors/meme-error (str "Unknown CST node: " (:node node)) pos))
     node opts)))

;; ---------------------------------------------------------------------------
;; Trivia census (I3)
;;
;; The lossless tier's promise, stated as a check: the trivia a writer writes
;; back — every comment, shebang and BOM, and every `#_` marker — is the same
;; in the CST and in the AST. A token two CST nodes share (the clj `#(` body
;; list's) is one token. Off by default; the JVM test tier turns it on with
;; the `meme.trivia-census` system property, so every source the suite reads
;; is checked.
;; ---------------------------------------------------------------------------

(def ^:private census-types #{:comment :shebang :bom})

(def ^:private census?
  #?(:clj (Boolean/getBoolean "meme.trivia-census") :cljs false))

(defn- cst-census [cst]
  (let [seen (volatile! #{})]
    (letfn [(walk [x]
              (cond
                (map? x) (do (when (and (:offset x) (string? (:raw x))
                                        (or (census-types (:type x)) (= :discard (:type x))))
                               (vswap! seen conj [(:offset x) (:type x)]))
                             (run! walk (vals x)))
                (sequential? x) (run! walk x)
                :else nil))]
      (walk cst)
      (walk (meta cst)))
    {:kept (into #{} (remove #(= :discard (second %))) @seen)
     :discards (count (filter #(= :discard (second %)) @seen))}))

(defn- ast-census
  "The AST's side, as a multiset: trivia hung on two nodes is written twice,
   so it counts twice (the M6 class)."
  [root]
  (let [kept (volatile! []) discards (volatile! 0)]
    (letfn [(walk [n]
              (when (nodes/ast-node? n)
                (doseq [t (concat (:trivia n) (:close-trivia n) (:trailing-trivia n))]
                  (cond
                    (census-types (:type t)) (vswap! kept conj [(:offset t) (:type t)])
                    (= :discard (:type t)) (do (vswap! discards inc) (walk (:node t)))))
                (run! walk (nodes/children n))))]
      (walk root))
    {:kept (frequencies @kept) :discards @discards}))

(defn- check-census! [cst root]
  (let [c (cst-census cst) a (ast-census root)
        kept-a (:kept a)]
    (when (or (not= (:kept c) (set (keys kept-a)))
              (some #(> % 1) (vals kept-a))
              (not= (:discards c) (:discards a)))
      (throw (ex-info "Trivia census mismatch: build lost, invented or duplicated trivia"
                      {:type :m1clj/trivia-census
                       :lost (sort (remove kept-a (:kept c)))
                       :invented (sort (remove (:kept c) (keys kept-a)))
                       :duplicated (sort (keep (fn [[k n]] (when (> n 1) k)) kept-a))
                       :cst-discards (:discards c) :ast-discards (:discards a)})))))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn- guard-deprecated-opts!
  "Every read passes through here, so the reader's `:read-cond` is checked
   here. It has one value in one mode: `{:mode :eval :read-cond :allow}`,
   Clojure's reader option with Clojure's meaning — read `#?` and select a
   branch; without it eval mode refuses a `#?`, as `read` does (D-10).
   Anything else is the option's retired meaning and is refused: the tooling
   reader always preserves reader conditionals as records, and a
   `:read-cond` that silently did nothing would look honoured."
  [opts]
  (when (and (contains? opts :read-cond)
             (not (and (= :eval (:mode opts)) (= :allow (:read-cond opts)))))
    (throw (ex-info
             (str "The :read-cond option is supported only as "
                  "{:mode :eval :read-cond :allow}, which reads reader "
                  "conditionals for evaluation as Clojure's reader does. The "
                  "tooling reader always preserves them as "
                  "CljReaderConditional records. To read for evaluation pass "
                  ":mode :eval (and :features) to meme.tools.clj.stages/step-read, "
                  "or use a guest's run-string / run-file.")
             {:type  :m1clj/deprecated-opt
              :opt   :read-cond
              :value (:read-cond opts)}))))

(defn cst->ast
  "Top-level: walk a vector of CST nodes (the parser's output) and produce
  a CljRoot AST. Trailing trivia from the CST root metadata becomes
  `:trailing-trivia` on the root. Throws `:m1clj/deprecated-opt` on a
  `:read-cond` other than `:allow` in eval mode.

  `:resolve-number` in opts, `(fn [raw loc])`, reads a number token in
  place of `meme.tools.clj.resolve/resolve-number`. It returns the value,
  or a `CljRaw` of the value and `raw` when the spelling is a notation.
  It throws as that one does: `meme-error` at `loc`. A guest whose numbers
  are not Clojure's passes it. The Jolt guest's digit separators are an
  example."
  ([cst] (cst->ast cst nil))
  ([cst opts]
   (guard-deprecated-opts! opts)
   (let [;; A discard with no form after it is the root's trailing trivia:
         ;; the parser parks such discards on the root, and a caller reading
         ;; one top-level unit at a time (`meme.tools.clj.run/split-units`)
         ;; hands them over as units of their own.
         {discards true, nodes false} (group-by #(= :discard (:node %)) cst)
         children (mapv #(cst->ast-node % opts) nodes)
         ;; The discards after the last form, then the trivia after them.
         trailing (-> (discard-entries (meta cst) opts)
                      (into (discard-entries {pratt/skipped-key discards} opts))
                      (into (:trivia/after (meta cst))))
         root (nodes/->CljRoot children trailing nil)]
     (when census? (check-census! cst root))
     root)))
