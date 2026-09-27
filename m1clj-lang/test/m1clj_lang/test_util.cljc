(ns m1clj-lang.test-util
  "Shared .cljc test utilities for m1clj-lang tests."
  (:require [meme.tools.parser :as pratt]
            [m1clj-lang.grammar :as grammar]))

;; ---------------------------------------------------------------------------
;; CST → flat token extraction (for scanner-level tests)
;; ---------------------------------------------------------------------------

(declare collect-tokens! collect-node!)

(defn- parked
  "Collect the discards the parser parked on a node or token — written
   before it, so collected first."
  [tokens x]
  (reduce collect-tokens! tokens (get x pratt/skipped-key)))

(defn- add-token [tokens tok]
  (let [tokens (parked tokens tok)]
    (if-let [trivia (:trivia/before tok)]
      (let [tokens (reduce conj! tokens trivia)]
        (conj! tokens (dissoc tok :trivia/before pratt/skipped-key)))
      (conj! tokens (dissoc tok pratt/skipped-key)))))

(defn- collect-tokens!
  "Walk a CST node and collect all tokens into a transient vector."
  [tokens node]
  (collect-node! (parked tokens node) node))

(defn- collect-node!
  "Collect the tokens of `node` itself, its parked discards already taken."
  [tokens node]
  (case (:node node)
    :atom
    (add-token tokens (:token node))

    :call
    (let [tokens (collect-tokens! tokens (:head node))
          tokens (add-token tokens (:open node))
          tokens (reduce collect-tokens! tokens (:args node))]
      (if-let [close (:close node)]
        (add-token tokens close)
        tokens))

    (:vector :map :set :anon-fn)
    (let [tokens (add-token tokens (:open node))
          tokens (reduce collect-tokens! tokens (:children node))]
      (if-let [close (:close node)]
        (add-token tokens close)
        tokens))

    (:quote :deref :syntax-quote :unquote :unquote-splicing :var-quote :tagged)
    (let [tokens (add-token tokens (:token node))]
      (collect-tokens! tokens (:form node)))

    :discard
    ;; A stacked `#_#_ a b` is `#_` over `b`, and `b` carries `#_a`.
    (let [tokens (add-token tokens (:token node))]
      (collect-tokens! tokens (:form node)))

    :meta
    (let [tokens (add-token tokens (:token node))
          tokens (collect-tokens! tokens (:meta node))]
      (collect-tokens! tokens (:target node)))

    (:namespaced-map :reader-cond)
    (let [tokens (add-token tokens (:ns node))]
      (if-let [open (:open node)]
        (let [tokens (add-token tokens open)
              tokens (reduce collect-tokens! tokens (:children node))]
          (if-let [close (:close node)]
            (add-token tokens close)
            tokens))
        tokens))

    (:list)
    (let [tokens (add-token tokens (:open node))]
      (if-let [close (:close node)]
        (add-token tokens close)
        tokens))

    :error
    (if-let [tok (:token node)]
      (add-token tokens tok)
      (if-let [open (:open node)]
        (let [tokens (add-token tokens open)
              tokens (reduce collect-tokens! tokens (or (:children node) []))]
          (if-let [close (:close node)]
            (add-token tokens close)
            tokens))
        tokens))

    ;; Default — try to extract what we can
    (if-let [tok (:token node)]
      (add-token tokens tok)
      tokens)))

(defn tokenize
  "Parse source and extract a flat token vector from the CST.
   Structural invariant: (= source (apply str (map :raw tokens))).
   Used by scanner-level tests."
  [source]
  (if (zero? (count source))
    []
    (let [spec grammar/grammar
          cst (pratt/parse source spec)
          trailing (:trivia/after (meta cst))
          tokens (reduce collect-tokens! (transient []) cst)
          tokens (parked tokens (meta cst))
          tokens (if trailing (reduce conj! tokens trailing) tokens)]
      (persistent! tokens))))
