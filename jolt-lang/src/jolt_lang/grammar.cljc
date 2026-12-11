(ns jolt-lang.grammar
  "Jolt's surface: Clojure's grammar (`meme.tools.clj.parser.grammar`) with
   Jolt's open `#` dispatch table.

   Jolt lets a program put a reader function on a punctuation character
   (`jolt.reader/set-dispatch-macro!`), and ships one: `#$`, string
   interpolation. A tooling reader cannot run those functions, so it is
   told which characters are taken and how, in `:dispatch-macros`:
   - `:default`: Jolt reads the next form, as for any form, and the
     function rewrites it. Read here as `#<char>` before a form: a
     `CljTagged` whose tag is the character, as a tagged literal is read.
   - `:raw`: the function reads the text itself, from where the character
     ends. Nothing but that function can say where it ends, so it is
     refused.

   A character no one declared is read as Clojure reads it: `#%[1]` is a
   tag `%` before `[1]`, which is how Jolt reads it while nothing is
   registered.

   Digit separators are not here: they are the number token's reading
   (`jolt-lang.numbers`), and the token is Clojure's.

   Written from Jolt's documented reader rules (its CHANGELOG), not from
   its source (doc/jolt-plan-2026-12-11.md, the eighth boundary)."
  (:require [meme.tools.parser :as pratt]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [meme.tools.clj.parser.parselets :as cp]))

(def dispatch-chars
  "The characters Jolt lets `set-dispatch-macro!` take (measured on v0.8.34:
   every other printable character is claimed by the reader, or is a letter
   or digit and so begins a tag)."
  #{\$ \% \& \* \+ \- \. \/ \< \> \@ \[ \` \| \~})

(def default-dispatch-macros
  "What Jolt registers: `#$`, interpolation, a default-tier macro."
  {\$ :default})

(defn dispatch-macros
  "Jolt's own, with `declared` over them. Refuses a character Jolt would
   refuse, and a tier that is not `:default` or `:raw`."
  [declared]
  (doseq [[ch tier] declared]
    (when-not (contains? dispatch-chars ch)
      (throw (ex-info (str "Jolt takes no dispatch macro on " (pr-str ch)
                           "; one of " (apply str (sort dispatch-chars)))
                      {:char ch})))
    (when-not (#{:default :raw} tier)
      (throw (ex-info (str "A dispatch macro's tier is :default or :raw, not " (pr-str tier))
                      {:char ch :tier tier}))))
  (merge default-dispatch-macros declared))

(defn- dispatch-scanlet
  "`#`: a declared dispatch macro, else Clojure's dispatch."
  [macros]
  (let [clj-dispatch (cp/make-dispatch-scanlet {:anon-fn-body :list})]
    (fn [engine]
      (let [start (pratt/cursor engine)
            source (pratt/source-str engine)
            ch (when (< (inc start) (pratt/source-len engine))
                 (.charAt ^String source (inc start)))]
        (case (get macros ch)
          :default
          (do (pratt/advance! engine 2)
              ((pratt/nud-prefix :tagged) engine (pratt/make-token! engine :hashtag-symbol start)))
          :raw
          (do (pratt/advance! engine 2)
              (pratt/cst :error
                         {:token (pratt/make-token! engine :invalid start)
                          :message (str "#" ch " is a raw reader macro: only its own function"
                                        " can read what follows it, so the Jolt guest cannot")}))
          (clj-dispatch engine))))))

(def ^:private grammar-for*
  (memoize
   (fn [macros]
     (assoc-in clj-grammar/grammar [:nud \#] (dispatch-scanlet macros)))))

(defn grammar-for
  "The grammar for a set of dispatch macros, as `dispatch-macros` gives
   them."
  [macros]
  (grammar-for* macros))

(def grammar
  "Jolt's surface with Jolt's own dispatch macros."
  (grammar-for default-dispatch-macros))
