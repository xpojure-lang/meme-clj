(ns jolt-lang.numbers
  "Jolt's digit separators: `1_000_000` is `1000000`.

   The rule, from Jolt's CHANGELOG, is Java's: an underscore sits between
   two digits. It never touches the sign, the `0x` or `NrDDD` radix
   marker, the decimal point, the exponent marker, the ratio slash, or the
   `N`/`M` suffix. A run of underscores is one separator. A leading
   underscore is a symbol's, so `_1` never reaches here.

   What a digit is depends on where the separator is. Past `0x` it is a
   hex digit, past `NrR` a letter or digit, and elsewhere a decimal digit.
   With the separators taken out, the literal is Clojure's, and
   `meme.tools.clj.resolve/resolve-number` reads it. So the rest of Jolt's
   number grammar is Clojure's here, JR-4 included: `36rZ_N` is
   `36rZN`, digits `Z` and `N` (doc/jolt-gaps.md)."
  (:require [clojure.string :as str]
            [meme.tools.clj.errors :as errors]
            [meme.tools.lexer :as lexer]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.resolve :as resolve]))

(def ^:private code lexer/char-code)

(defn- decimal-digit? [ch] (and ch (<= 48 (code ch) 57)))

(defn- hex? [ch]
  (and ch (or (decimal-digit? ch) (<= 65 (code ch) 70) (<= 97 (code ch) 102))))

(defn- alnum? [ch]
  (and ch (or (decimal-digit? ch) (<= 65 (code ch) 90) (<= 97 (code ch) 122))))

(defn- separators-between-digits?
  "Does every run of underscores in `raw` sit between two digits of its
   part? `bare` is `raw` without them."
  [raw bare]
  (let [n (count bare)
        sign (if (and (pos? n) (#{\+ \-} (first bare))) 1 0)
        hex-from (when (and (< (inc sign) n)
                            (= \0 (nth bare sign))
                            (#{\x \X} (nth bare (inc sign))))
                   (+ sign 2))
        radix-from (when-not hex-from
                     (when-let [m (re-find #"^[+-]?[0-9]+[rR]" bare)]
                       (count m)))
        digit-at? (fn [i]
                    ;; Is bare[i] a digit of the part it is in?
                    (let [ch (when (< -1 i n) (nth bare i))]
                      (cond (and hex-from (>= i hex-from))     (hex? ch)
                            (and radix-from (>= i radix-from)) (alnum? ch)
                            :else                              (decimal-digit? ch))))]
    (loop [i 0 j 0 in-run? false]
      (if (= i (count raw))
        (not in-run?)
        (if (= \_ (nth raw i))
          (if (or in-run? (digit-at? (dec j)))
            (recur (inc i) j true)
            false)
          (if (and in-run? (not (and (digit-at? j) (digit-at? (dec j)))))
            false
            (recur (inc i) (inc j) false)))))))

(defn resolve-number
  "A number token as Jolt reads it: Clojure's, with digit separators. The
   value, or a `CljRaw` of it and the spelling, which a separator always
   makes one. `meme.tools.clj.ast.build/cst->ast`'s `:resolve-number`."
  [raw loc]
  (if-not (str/includes? raw "_")
    (resolve/resolve-number raw loc)
    (let [bare (str/replace raw "_" "")
          invalid #(errors/meme-error (str "Invalid number: " raw) loc)]
      (when-not (separators-between-digits? raw bare) (invalid))
      (let [v (try (resolve/resolve-number bare loc)
                   (catch #?(:clj Exception :cljs :default) _ (invalid)))]
        (forms/->CljRaw (if (forms/raw? v) (:value v) v) raw)))))

(defn without-separators
  "The spelling with its separators out: the same number in Clojure's
   notation, `0xFF_FF` as `0xFFFF`."
  [raw]
  (str/replace raw "_" ""))
