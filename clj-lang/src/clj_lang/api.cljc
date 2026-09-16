(ns clj-lang.api
  "Native Clojure lang — registered as `:clj` so the CLI's `format`
   and `to-clj` commands work on `.clj`/`.cljc` files via the
   native parser (`meme.tools.clj.parser.*`).

   This is a sovereign guest: it owns its own printer, form-shape
   registry, and formatters. The parser and AST tier are shared
   toolkit-level infrastructure (`meme.tools.clj.*`)."
  (:require [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.ast.nodes :as nodes
             #?@(:cljs [:refer [CljDiscard]])]
            [clj-lang.formatter.flat :as fmt-flat]
            [clj-lang.formatter.canon :as fmt-canon]
            [clj-lang.form-shape :as form-shape]
            #?(:clj [meme.registry :as registry]))
  #?(:clj (:import [meme.tools.clj.ast.nodes CljDiscard])))

;; ---------------------------------------------------------------------------
;; Bridge helpers — extract CljRoot's children for the formatter.
;; ---------------------------------------------------------------------------

(defn- ^:no-doc ast-root->children-with-trailing
  "Extract CljRoot's children as a vec, threading :trailing-trivia as
   `:trailing-ws` metadata. Matches the shape the formatter expects."
  [root]
  (let [children (filterv #(not (instance? CljDiscard %))
                          (:children root))
        trailing (seq (:trailing-trivia root))]
    (if trailing
      (with-meta children
        {:trailing-ws (apply str (map :raw trailing))})
      children)))

;; ---------------------------------------------------------------------------
;; Lang command implementations
;; ---------------------------------------------------------------------------

(defn format-clj
  "Format `.clj` source: read via native parser, render canonically.
   Preserves comments and trivia from the AST.

   opts: {:width 80 :style \"flat\"}
     :width   target line width (default 80)
     :style   \"flat\"  — single-line per form"
  [source opts]
  (let [ast (clj-parser/clj->ast source opts)
        children (ast-root->children-with-trailing ast)]
    (if (empty? children)
      ;; The preamble-stripped body, not `source`. Every other branch parses
      ;; the stripped source and so returns text with no BOM/shebang; handing
      ;; `source` back here was the one branch that re-emitted the preamble,
      ;; and a caller that re-attaches it (`meme format`) doubled it on every
      ;; run until the file no longer parsed.
      (stages/strip-source-preamble source)
      (case (:style opts)
        "flat" (fmt-flat/format-forms children)
        (fmt-canon/format-forms children (or opts {}))))))

(defn ^:no-doc to-clj
  "CLI-dispatch adapter: round-trip `.clj` source through the native
   parser and back. Useful for normalisation; behaves like `format` at
   default width when `opts` is empty."
  ([source] (to-clj source nil))
  ([source opts] (format-clj source opts)))

;; ---------------------------------------------------------------------------
;; Lang map + registration
;; ---------------------------------------------------------------------------

(def lang-map
  "Command map for the native Clojure lang.

   The `:form-shape` registry is owned by clj-lang. It starts from the
   same Clojure-semantic vocabulary as the other guests, but may diverge
   in the future without coupling."
  {:extension  ".clj"
   :extensions [".cljc"]
   :format     format-clj
   :to-clj     to-clj
   :form-shape form-shape/registry})

#?(:clj (registry/register-builtin! :clj lang-map))
