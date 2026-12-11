(ns jolt-lang.interpolate
  "`#$\"…\"`, Jolt's string interpolation, as Jolt reads it.

   From Jolt's CHANGELOG: `#$` applies core.incubator's `~{form}` /
   `~(form)` grammar to a string literal at read time. `#$\"a ~{x} b
   ~(inc x)\"` reads as `(clojure.core/str \"a \" x \" b \" (inc x))`, and
   a string with no marker reads as itself.

   Measured on Jolt v0.8.34, for what the CHANGELOG leaves open:
   - the markers are found in the string's value, its escapes already
     read;
   - a form is read as any form is, so trivia and discards may come before
     it, but only whitespace and comments after it, before the `}`;
   - the forms carry no positions, and neither does the `str` call;
   - `#$` reads a string literal and nothing else. A `#$` before a `#$`
     that reads as a string is fine.

   In tooling forms `#$` stays what it was written as, a `CljTagged` (the
   printer writes it back). The eval reader and the conversion to Clojure
   expand it (`expand`)."
  (:require [clojure.string :as str]
            [meme.tools.parser :as pratt]
            [meme.tools.clj.ast.build :as ast-build]
            [meme.tools.clj.ast.lower :as ast-lower]
            [meme.tools.clj.ast.nodes :as nodes
             #?@(:cljs [:refer [CljString CljTagged]])]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.lex :as lex]
            [jolt-lang.walk :as walk])
  #?(:clj (:import [meme.tools.clj.ast.nodes CljString CljTagged])))

(defn- fail [msg] (throw (ex-info msg {::interpolation true})))

(defn- blank-end
  "From `i`, past whitespace, commas and comments: where Jolt looks for the
   `}` that closes a `~{form}`."
  [s i]
  (let [n (count s)]
    (loop [i i]
      (if (>= i n)
        n
        (let [ch (nth s i)]
          (cond (or (lex/whitespace-char? ch) (lex/newline-char? ch) (= \, ch)) (recur (inc i))
                (= \; ch) (recur (loop [i i]
                                   (if (or (>= i n) (lex/newline-char? (nth s i))) i (recur (inc i)))))
                :else i))))))

(defn pieces
  "The string `s`, an interpolated string's value, as `[:text string]` and
   `[:form cst-node]` in order, the forms read with `spec`. nil when it has
   no marker, so it reads as itself."
  [s spec]
  (let [n (count s)
        text (fn [acc from to] (cond-> acc (< from to) (conj [:text (subs s from to)])))]
    (loop [i 0 from 0 acc []]
      (let [k (str/index-of s "~" i)]
        (if (or (nil? k) (>= (inc k) n))
          (when (seq acc) (text acc from n))
          (case (nth s (inc k))
            \{ (let [j (blank-end s (+ k 2))]
                 (when (or (= j n) (= \} (nth s j)))
                   (fail (str "EOF in an interpolated form: " (subs s k))))
                 (let [[[node] end] (pratt/parse-one s spec j)
                       close (blank-end s end)]
                   (when (or (nil? node) (= close n) (not= \} (nth s close)))
                     (fail (str "unterminated ~{…} in an interpolated string: " (subs s k))))
                   (recur (inc close) (inc close) (conj (text acc from k) [:form node]))))
            \( (let [[[node] end] (pratt/parse-one s spec (inc k))]
                 (recur end end (conj (text acc from k) [:form node])))
            (recur (inc k) from acc)))))))

(defn- interpolation? [node]
  (and (instance? CljTagged node) (= "$" (:tag node))))

(defn- string-value [node]
  (when (instance? CljString node)
    (let [v (:value node)] (if (forms/raw? v) (:value v) v))))

(defn- without-positions [node]
  (let [node (if (contains? node :pos) (assoc node :pos nil) node)
        cs (nodes/children node)]
    (if (seq cs) (nodes/rebuild node (mapv without-positions cs)) node)))

(defn- without-location [msg]
  (str/replace msg #" \(line \d+, col \d+\)$" ""))

(declare expand)

(defn- interpolate
  "The `#$` node as Jolt reads it: its string, or a `str` call."
  [node spec opts]
  (let [form (:form node)
        s (string-value form)]
    (when-not s
      (errors/meme-error
       (str "string interpolation reads a string literal, got "
            (pr-str (ast-lower/ast->form form opts)))
       (:pos node)))
    (let [args (try
                 (some->> (pieces s spec)
                          (mapv (fn [[kind x]]
                                  (if (= :text kind)
                                    (nodes/->CljString x (pr-str x) nil [])
                                    ;; A form in it is read as any is: a
                                    ;; `#$` there expands too, and it is
                                    ;; lowered, in the caller's mode, for
                                    ;; the errors reading raises there (a
                                    ;; duplicate key), as out of a `#$`.
                                    (let [piece (expand (first (:children (ast-build/cst->ast [x] opts)))
                                                        spec opts)]
                                      (ast-lower/ast->form piece opts)
                                      (without-positions piece))))))
                 (catch #?(:clj Exception :cljs :default) e
                   ;; At this `#$`: a piece's own position is in the
                   ;; string's value, not the file. An inner `#$`'s error
                   ;; already names the string.
                   (let [msg (without-location (ex-message e))]
                     (errors/meme-error
                      (if (::interpolation (ex-data e)) msg (str msg ", in an interpolated string"))
                      (assoc (:pos node) ::interpolation true)))))]
      ;; What was written before the `#$`, and between it and the string,
      ;; stays in front of what it reads as.
      (let [trivia (into (vec (:trivia node)) (:trivia form))]
        (if-not args
          (assoc form :trivia trivia)
          (nodes/->CljList (into [(nodes/->CljSymbol "str" "clojure.core" nil [])] args)
                           nil trivia []))))))

(defn expand
  "Every `#$` in `ast` as Jolt reads it, inner ones first, discarded ones
   too. Throws where Jolt throws, at the `#$`. `spec` and `opts` are the
   guest's, for the forms."
  [ast spec opts]
  (walk/postwalk ast #(if (interpolation? %) (interpolate % spec opts) %)))
