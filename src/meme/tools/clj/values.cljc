(ns meme.tools.clj.values
  "Shared value → string serialization for the printer and rewrite emitter.
   Handles atomic Clojure values (strings, numbers, chars, regex, etc.)
   that both emit paths must render identically."
  (:require [clojure.string :as str]))

(defn emit-regex-str
  "Serialize a regex pattern to its source representation: #\"pattern\".

   A Java `Pattern` keeps an inline flag group in its pattern text. A
   JavaScript `RegExp` keeps flags apart from `.-source`, so on ClojureScript
   they are written back as the leading `(?flags)` that `re-pattern` reads —
   without it `#\"(?i)a\"` printed as `#\"a\"`, another regex (M23). Only the
   flags `re-pattern` takes are written; `g` and `y` have no Clojure spelling."
  [form]
  (let [raw #?(:clj (.pattern ^java.util.regex.Pattern form)
               :cljs (let [flags (apply str (filter #{"i" "d" "m" "s" "u" "x"} (.-flags form)))]
                       (str (when (seq flags) (str "(?" flags ")")) (.-source form))))]
    (str "#\"" (str/replace raw #"\\.|\"" (fn [m] (if (= m "\"") "\\\"" m))) "\"")))

#?(:clj
   (defn emit-char-str
     "Serialize a character to its reader representation: \\newline, \\a, etc."
     [form]
     (let [named {(char 10) "newline" (char 13) "return" (char 9) "tab"
                  (char 32) "space" (char 8) "backspace" (char 12) "formfeed"}]
       (if-let [n (get named form)]
         (str \\ n)
         (let [cp (int form)]
           (if (or (< cp 32) (= cp 127))
             (format "\\u%04X" cp)
             (str \\ form)))))))

(defn emit-number-str
  "Serialize a number, preserving BigDecimal M, BigInt N, and symbolic values."
  [form]
  (cond
    #?@(:clj [(decimal? form) (str form "M")
              (instance? clojure.lang.BigInt form) (str form "N")
              (instance? java.math.BigInteger form) (str form "N")
              ;; Before the infinity test below, which converts to double
              ;; first: an exact ratio whose numerator overflows a double
              ;; answers `true` to Double/isInfinite and was written out as
              ;; `##Inf`, losing the value. `decimal?` and BigInt are safe
              ;; only because they are checked above; Ratio was not.
              (ratio? form) (str form)])
    (and (number? form)
         #?(:clj (Double/isNaN (double form))
            :cljs (js/isNaN form)))
    "##NaN"
    (and (number? form)
         #?(:clj (Double/isInfinite (double form))
            :cljs (and (not (js/isFinite form)) (not (js/isNaN form)))))
    (if (pos? (double form)) "##Inf" "##-Inf")
    ;; NOTE: On CLJS, (str 1.0) → "1" — float/integer distinction is lost because
    ;; JS has only one number type. CljRaw preserves the raw notation for values
    ;; read by the toolkit. Programmatically-constructed floats may lose .0.
    ;; Documented in doc/PRD.md known limitations.
    :else (str form)))

(defn emit-value-str
  "Serialize an atomic value to its string representation.
   Returns the string, or nil if the form is not an atomic value
   (i.e. the caller should handle it with its own dispatch).
   emit-child-fn is called for recursive cases (tagged literal data)."
  [form emit-child-fn]
  (cond
    (nil? form) "nil"
    (boolean? form) (str form)
    (string? form) (pr-str form)
    #?@(:clj [(char? form) (emit-char-str form)])
    (instance? #?(:clj java.util.regex.Pattern :cljs js/RegExp) form)
    (emit-regex-str form)
    (number? form) (emit-number-str form)
    ;; Portable keyword access (:tag / :form) instead of host .-tag / .-form
    ;; field interop. Unguarded so CLJS serializes tagged literals too —
    ;; the old :clj-only gate returned nil on CLJS, printing the raw record.
    (tagged-literal? form)
    (str "#" (:tag form) " " (emit-child-fn (:form form)))
    :else nil))
