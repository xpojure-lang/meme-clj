(ns clj-lang.formatter.canon
  "Canonical formatter: width-aware Clojure output.
   Composes printer (form → Doc) with render (layout @ target width).
   Used by `meme format` CLI command for `.clj` files.

   Owns the canonical style — layout policy for how calls are structured.
   Uses `clj-lang.form-shape/registry` as the default form-shape vocabulary;
   callers can override via the `:form-shape` opts key."
  (:require [clj-lang.printer :as printer]
            [clj-lang.form-shape :as form-shape]
            [meme.tools.render :as render]))

(def ^:private default-width 80)

(def style
  "Canonical formatting style — opinions over semantic slot names.

   The vocabulary of slot names is contracted with `clj-lang.form-shape`.
   Style talks about categories (is this slot a signature part? a body
   part?), not about particular forms (`defn`, `let`, ...) — so any form
   that decomposes to the same slots inherits this layout for free."
  {:head-line-slots
   #{:name :doc :params
     :dispatch-val :dispatch-fn
     :test :expr
     :bindings :as-name}})

(defn format-form
  "Format a single Clojure form as canonical text.
   Width-aware — uses indented multi-line layout for forms that exceed width.
   Preserves comments only when called on AST nodes
   (`meme.tools.clj.parser.api/clj->ast`); plain forms carry no comment data.

   opts: {:width 80 :form-shape reg :style s} or bare integer width.
     :width       target line width (default 80)
     :form-shape  registry (default clj-lang.form-shape/registry).  Pass
                  a custom registry to teach canon about user macros or
                  pass (with-structural-fallback ...) to infer shapes for
                  unregistered heads.  Pass nil to disable decomposition.
     :style       slot-keyed style map (default this namespace's `style`).
                  Useful for project-level tweaks like custom slot renderers
                  or a narrower :head-line-slots set."
  ([form] (format-form form nil))
  ([form opts]
   (let [opts       (if (integer? opts) {:width opts} opts)
         width      (or (:width opts) default-width)
         form-shape (:form-shape opts form-shape/registry)
         effective  (:style opts style)]
     (render/layout (printer/to-doc form effective form-shape) width))))

(defn format-forms
  "Format a sequence of Clojure forms as canonical text, separated by
   blank lines. Comments are preserved only for AST input.
   opts: {:width 80} or bare integer width."
  ([forms] (format-forms forms nil))
  ([forms opts]
   (printer/validate-format-input forms)
   (let [opts (if (integer? opts) {:width opts} opts)]
     (printer/join-with-trailing-comments #(format-form % opts) forms))))
