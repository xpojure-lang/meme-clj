(ns jolt-lang.formatter.flat
  "Flat formatter: single-line Clojure output — true pass-through.
   Composes printer (form → Doc) with render (layout @ infinite width).
   No style opinions: no definition-form spacing, no head-line splitting.

   Form-shape decomposition still runs so semantic slots like :bindings
   and :clause render correctly (binding vectors, case/cond pairs); flat
   layout at infinite width produces the same result regardless."
  (:require [jolt-lang.printer :as printer]
            [jolt-lang.form-shape :as form-shape]
            [meme.tools.render :as render]))

(defn format-form
  "Format a single Clojure form as flat text (single-line, no style)."
  [form]
  (render/layout (printer/to-doc form nil form-shape/registry) ##Inf))

(defn format-forms
  "Format Clojure forms as flat text, separated by blank lines."
  [forms]
  (printer/validate-format-input forms)
  (printer/join-with-trailing-comments format-form forms))
