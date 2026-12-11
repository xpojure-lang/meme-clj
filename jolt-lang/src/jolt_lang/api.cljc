(ns jolt-lang.api
  "Jolt's surface as a guest: Clojure's, with the reader additions Jolt
   documents. Registered as `:jolt`, extension `.jolt`.

   Tooling only. It formats `.jolt` files and converts them to Clojure; it
   registers no `:run`, so meme's loader never loads a `.jolt` file, on any
   host (doc/jolt-plan-2026-12-11.md, J7 and the fifth boundary). Running
   Jolt code is Jolt's.

   What it reads beyond Clojure:
   - digit separators, `1_000_000` (`jolt-lang.numbers`);
   - `#$\"a ~{x}\"`, string interpolation (`jolt-lang.interpolate`);
   - user dispatch macros, `#<char>` before a form, for the characters
     declared in `:dispatch-macros` (`jolt-lang.grammar`).

   Everything else is Clojure's, read by the toolkit as the clj guest reads
   it, on every host. That includes where Jolt's reader differs from
   Clojure's (doc/jolt-gaps.md): the Jolt guest reads Jolt's additions, not
   its gaps.

   A sovereign guest: the printer, form-shape and formatters are its own,
   copied from clj-lang's (see jolt-lang/CLAUDE.md for the difference)."
  (:require [clojure.string :as str]
            [meme.tools.parser :as pratt]
            [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.ast.nodes #?@(:cljs [:refer [CljNumber CljTagged]])]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.host :as host]
            [jolt-lang.grammar :as grammar]
            [jolt-lang.numbers :as numbers]
            [jolt-lang.interpolate :as interpolate]
            [jolt-lang.walk :as walk]
            [jolt-lang.formatter.flat :as fmt-flat]
            [jolt-lang.formatter.canon :as fmt-canon]
            [jolt-lang.form-shape :as form-shape]
            #?(:clj [meme.registry :as registry]))
  #?(:clj (:import [meme.tools.clj.ast.nodes CljNumber CljTagged])))

;; ---------------------------------------------------------------------------
;; Reading
;; ---------------------------------------------------------------------------

(def ^:private features
  "What a reader conditional in a `.jolt` file is read for: Jolt's
   features, on whatever host the tool runs, since the file is Jolt code."
  (get-in host/facts [:jolt :features]))

(defn- reader-opts
  "opts with the guest's grammar for its dispatch macros, its numbers, and
   Jolt's features unless the caller names others."
  [opts]
  (let [macros (grammar/dispatch-macros (:dispatch-macros opts))]
    (assoc opts
           ::macros macros
           :grammar (or (:grammar opts) (grammar/grammar-for macros))
           :resolve-number (or (:resolve-number opts) numbers/resolve-number)
           :features (or (:features opts) features))))

(defn- eval-mode? [opts] (= :eval (:mode opts)))

(defn- read-ast
  "The AST, and the same with every `#$` expanded. Expanding is reading:
   Jolt reads a `#$` as it reads the file, so its errors are read errors
   in tooling too."
  [cst opts]
  (let [ast (ast-build/cst->ast cst opts)]
    [ast (interpolate/expand ast (:grammar opts) opts)]))

(defn jolt->ast
  "Read Jolt source. Returns a `CljRoot` AST, lossless as every guest's is:
   a separator keeps its spelling on the `CljNumber`, and `#$\"…\"` or a
   declared dispatch macro is a `CljTagged` whose tag is its character.

   `jolt->forms` reads and lowers. To lower the AST yourself
   (`meme.tools.clj.ast.lower/ast->forms`): eval forms need nothing of the
   guest's, but tooling forms keep a number's notation, which takes the
   guest's reader, `:resolve-number jolt-lang.numbers/resolve-number`.
   Without it, `1_000` is Clojure's, and refused.

   opts keys:
     :dispatch-macros  — `{char tier}`, the reader macros the source's
                         program registers beyond Jolt's `#$`; tier
                         `:default` or `:raw`, which is refused
     :resolve-keyword  — fn applied at lowering for `::kw`
     :grammar          — custom Pratt grammar spec (advanced)"
  ([s] (jolt->ast s nil))
  ([s opts]
   {:pre [(string? s)]}
   (let [opts (reader-opts opts)]
     (first (read-ast (clj-parser/parse-string s opts) opts)))))

(defn jolt->forms
  "Read Jolt source. Returns a vector of forms.

   TOOLING forms by default, as for every guest: `#$\"…\"` is a tagged
   literal `$`, a separated number a `CljRaw` with its spelling. With
   `:mode :eval`, the forms Jolt's reader gives: `#$` expanded to its
   string or a `clojure.core/str` call, numbers plain, and a reader
   conditional, with `:read-cond :allow`, read for Jolt's features
   (`#{:jolt :clj}`) on any host unless `:features` names others. A
   declared dispatch macro other than `#$` is then a tag with no reader,
   since only its function knows what it reads as. opts are `jolt->ast`'s
   and `meme.tools.clj.parser.api/clj->forms`'s."
  ([s] (jolt->forms s nil))
  ([s opts]
   {:pre [(string? s)]}
   (let [opts (reader-opts opts)
         [ast expanded] (read-ast (clj-parser/parse-string s opts) opts)]
     (ast-lower/ast->forms (if (eval-mode? opts) expanded ast) opts))))

(defn read-jolt
  "Read one Jolt form of `s`, from offset `pos`, as `clojure.core/read`
   reads one from a stream: `[form end]`, or nil when only trivia and
   discards are left. opts are `jolt->forms`'s. See
   `meme.tools.clj.parser.api/read-one`."
  ([s pos] (read-jolt s pos nil))
  ([s pos opts]
   {:pre [(string? s) (<= 0 pos (count s))]}
   (let [opts (reader-opts opts)]
     (loop [pos pos]
       (let [[cst end] (pratt/parse-one s (:grammar opts) pos)
             [ast expanded] (read-ast cst opts)
             forms (ast-lower/ast->forms (if (eval-mode? opts) expanded ast) opts)]
         (cond
           (seq forms) [(first forms) end]
           (seq cst) (recur end)
           :else nil))))))

;; ---------------------------------------------------------------------------
;; Writing
;; ---------------------------------------------------------------------------

(defn- ^:no-doc ast-root->children-with-trailing
  "CljRoot's children as a vec, its trailing trivia as `:trailing-ws` /
   `:trailing-trivia` metadata, as the formatters take them."
  [root]
  (let [children (vec (:children root))
        trailing (seq (:trailing-trivia root))]
    (if trailing
      (with-meta children
        {:trailing-ws (apply str (keep :raw trailing))
         :trailing-trivia (vec trailing)})
      children)))

(defn- canon-opts
  "`opts` as canon takes them: `:style` a style map. `\"canon\"`, `\"clj\"`
   and nil name canon's own (clj-lang's rule, see `clj-lang.api`).
   Anything else is refused."
  [opts]
  (let [s (:style opts)]
    (cond (map? s)                          opts
          (or (nil? s) (#{"canon" "clj"} s)) (dissoc (or opts {}) :style)
          :else (throw (ex-info (str "Unknown :style " (pr-str s)
                                     " — expected \"canon\", \"clj\", \"flat\" or a style map")
                                {:style s})))))

(defn- format-root [source root opts]
  (let [children (ast-root->children-with-trailing root)]
    (if (empty? children)
      ;; Nothing but trivia: the text comes back as written.
      source
      (case (:style opts)
        "flat" (fmt-flat/format-forms children)
        (fmt-canon/format-forms children (canon-opts opts))))))

(defn format-jolt
  "Format `.jolt` source: read losslessly, render canonically. Comments,
   separators and `#$` are kept as written.

   opts: `jolt->ast`'s, and
     :width   target line width (default 80)
     :style   \"flat\" — single-line per form; \"canon\", \"clj\" or
              unset — canon; a style map — canon with that style"
  ([source] (format-jolt source nil))
  ([source opts]
   (format-root source (jolt->ast source opts) opts)))

(defn- in-clojure
  "`ast` with what is Jolt's written as Clojure, discarded forms included:
   a separated number in its notation without separators. `#$` is already
   expanded. A declared dispatch macro is refused: only its function knows
   what it reads as."
  [ast macros]
  (walk/postwalk
   ast
   (fn [node]
     (cond
       (and (instance? CljNumber node) (str/includes? (:raw node) "_"))
       (assoc node :raw (numbers/without-separators (:raw node)))

       (and (instance? CljTagged node)
            (= 1 (count (:tag node)))
            (contains? macros (first (:tag node))))
       (errors/meme-error (str "#" (:tag node) " is a Jolt reader macro, and Clojure has no"
                               " equivalent: only its own function knows what it reads as")
                          (:pos node))

       :else node))))

(defn jolt->clj
  "Convert Jolt source to Clojure source, losslessly as for every guest
   (comments kept). `#$\"…\"` becomes the string or `clojure.core/str` call
   Jolt reads it as, and `1_000` becomes `1000`, `0xFF_FF` `0xFFFF`. A
   declared dispatch macro other than `#$` is refused. Formatted as
   `format-jolt` formats; opts are its."
  ([source] (jolt->clj source nil))
  ([source opts]
   {:pre [(string? source)]}
   (let [ropts (reader-opts opts)
         [_ expanded] (read-ast (clj-parser/parse-string source ropts) ropts)]
     (format-root source (in-clojure expanded (::macros ropts)) opts))))

(defn ^:no-doc to-clj
  "CLI-dispatch adapter: `jolt->clj`."
  ([source] (jolt->clj source nil))
  ([source opts] (jolt->clj source opts)))

;; ---------------------------------------------------------------------------
;; Lang map + registration
;; ---------------------------------------------------------------------------

(def lang-map
  "Command map for Jolt's surface. No `:run`: tooling only, so the loader
   leaves `.jolt` to Jolt."
  {:extension  ".jolt"
   :format     format-jolt
   :to-clj     to-clj
   :form-shape form-shape/registry})

#?(:clj (registry/register-builtin! :jolt lang-map))
