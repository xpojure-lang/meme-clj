(ns clj-lang.api
  "Native Clojure lang — registered as `:clj` so the CLI's `format`
   and `to-clj` commands work on `.clj`/`.cljc` files via the
   native parser (`meme.tools.clj.parser.*`).

   This is a sovereign guest: it owns its own printer, form-shape
   registry, and formatters. The parser and AST tier are shared
   toolkit-level infrastructure (`meme.tools.clj.*`)."
  (:require [meme.tools.clj.parser.api :as clj-parser]
            [clj-lang.formatter.flat :as fmt-flat]
            [clj-lang.formatter.canon :as fmt-canon]
            [clj-lang.form-shape :as form-shape]
            #?(:clj [meme.registry :as registry])))

;; ---------------------------------------------------------------------------
;; Bridge helpers — extract CljRoot's children for the formatter.
;; ---------------------------------------------------------------------------

(defn- ^:no-doc ast-root->children-with-trailing
  "Extract CljRoot's children as a vec, threading :trailing-trivia as
   `:trailing-ws` metadata. Matches the shape the formatter expects."
  [root]
  (let [children (vec (:children root))
        trailing (seq (:trailing-trivia root))]
    (if trailing
      (with-meta children
        ;; The entries too: a discard after the last form has no raw text
        ;; of its own, so the string alone would lose it.
        {:trailing-ws (apply str (keep :raw trailing))
         :trailing-trivia (vec trailing)})
      children)))

;; ---------------------------------------------------------------------------
;; Lang command implementations
;; ---------------------------------------------------------------------------

(defn- canon-opts
  "`opts` as canon takes them. To canon `:style` is a style map; to the CLI
   it is a style's name, and both `\"canon\"` and `\"clj\"` name canon
   here, since clj-lang's canon writes Clojure. Handed on, the name replaced
   canon's style map, and canon then kept no slot on the head line; so did a
   `:style nil` that was present, since canon reads `(:style opts style)`.
   A style map is canon's; nil and these names are canon's own. Anything
   else is refused."
  [opts]
  (let [s (:style opts)]
    (cond (map? s)                          opts
          (or (nil? s) (#{"canon" "clj"} s)) (dissoc (or opts {}) :style)
          :else (throw (ex-info (str "Unknown :style " (pr-str s)
                                     " — expected \"canon\", \"clj\", \"flat\" or a style map")
                                {:style s})))))

(defn read-clj
  "Read one Clojure form of `s`, from offset `pos`, as `clojure.core/read`
   reads one from a stream: `[form end]`, or nil when only trivia and
   discards are left. opts are `meme.tools.clj.parser.api/clj->forms`'s.
   See `meme.tools.clj.parser.api/read-one`."
  ([s pos] (read-clj s pos nil))
  ([s pos opts] (clj-parser/read-one s pos opts)))

(defn format-clj
  "Format `.clj` source: read via native parser, render canonically.
   Preserves comments and trivia from the AST.

   opts: {:width 80 :style \"flat\"}
     :width   target line width (default 80)
     :style   \"flat\" — single-line per form; \"canon\", \"clj\" or
              unset — canon; a style map — canon with that style"
  [source opts]
  (let [ast (clj-parser/clj->ast source opts)
        children (ast-root->children-with-trailing ast)]
    (if (empty? children)
      ;; Nothing but trivia — comments, discards, a shebang, a BOM — so
      ;; nothing to format: the text comes back as written.
      source
      (case (:style opts)
        "flat" (fmt-flat/format-forms children)
        (fmt-canon/format-forms children (canon-opts opts))))))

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
   :host-extensions {".cljc" ".cljc"}
   :format     format-clj
   :to-clj     to-clj
   :form-shape form-shape/registry})

#?(:clj (registry/register-builtin! :clj lang-map))
