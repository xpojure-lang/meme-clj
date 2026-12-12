(ns meme.tools.clj.resolve
  "Value resolution: converts raw token text to Clojure values.
   All resolution is native — no delegation to read-string."
  (:require [meme.tools.clj.errors :as errors]
            [meme.tools.clj.forms :as forms]
            [meme.tools.clj.lex :as lex]
            [clojure.string :as str]
            #?(:cljs [cljs.reader :as cljs-reader])))

;; ---------------------------------------------------------------------------
;; String resolution — process escape sequences natively
;; ---------------------------------------------------------------------------

(def ^:private string-escapes
  {\n \newline \t \tab \r \return \\ \\ \" \" \b \backspace \f \formfeed})

(defn- pos-in
  "Where `raw`'s character at `idx` is, for a token that starts at `loc`:
   the start advanced through the token's text, a line at each of the
   scanner's line breaks (`\\n`, `\\r`, `\\r\\n`, U+2028, U+2029). An
   error inside a token is reported there, not at its start (W14)."
  [loc ^String raw idx]
  (if-not (:line loc)
    loc
    (loop [i 0 line (:line loc) col (:col loc)]
      (if (>= i (min idx (count raw)))
        (assoc loc :line line :col col)
        (let [ch (.charAt raw i)]
          (cond
            ;; `\r\n` is one break, taken at its `\n`.
            (and (= ch \return) (< (inc i) (count raw)) (= \newline (.charAt raw (inc i))))
            (recur (inc i) line (inc col))
            (lex/newline-char? ch) (recur (inc i) (inc line) 1)
            :else (recur (inc i) line (inc col))))))))

(defn- hex-digit
  "The value of `ch` as a hexadecimal digit, or -1. On the JVM
   `Character.digit`, which Clojure's reader asks, and which takes any
   Unicode digit (`\"\\u٣٣٣٣\"` reads); on ClojureScript the ASCII
   digits, as `cljs.tools.reader`."
  [ch]
  #?(:clj (Character/digit (char ch) 16)
     :cljs (let [n (js/parseInt ch 16)] (if (js/isNaN n) -1 n))))

(def ^:private reader-macro-chars
  "The characters `LispReader` has a reader macro for. One ends the digits
   of a `\\u` escape, as whitespace does."
  (set "\"#%'();@[\\]^`{}~"))

(defn- ends-unicode-digits? [ch]
  (or (= ch \,) (contains? reader-macro-chars ch)
      #?(:clj (Character/isWhitespace (char ch))
         :cljs (some? (re-matches #"\s" ch)))))

(defn- parse-unicode-escape
  "Parse \\uNNNN from raw string starting at idx (pointing at 'u').
   Returns [char new-idx].

   As Clojure's `StringReader` and `readUnicodeChar`: the character after
   the `u` must be a digit; up to three more are read, stopping at
   whitespace, a macro character or the closing quote; four are required.
   Each failure in Clojure's words (W13). `Integer/parseInt` took a sign:
   `\\u-123` escaped the `try` as a raw exception and `\\u+0041` read as
   `\\u0004` followed by `1`."
  [raw idx loc]
  (let [len (count raw)
        ;; Past the content is the closing quote, which the reader reads.
        at #(if (< % len) (nth raw %) \")
        first-ch (at (inc idx))
        _ (when (neg? (hex-digit first-ch))
            (errors/meme-error (str "Invalid unicode escape: \\u" first-ch) loc))
        [code end] (loop [i 1 code (hex-digit first-ch)]
                     (let [j (+ idx 1 i)]
                       (if (or (= i 4) (>= j len) (ends-unicode-digits? (at j)))
                         [code j i]
                         (let [d (hex-digit (at j))]
                           (when (neg? d)
                             (errors/meme-error (str "Invalid digit: " (at j)) loc))
                           (recur (inc i) (+ (* code 16) d))))))
        digits (- end idx 1)]
    (when (< digits 4)
      (errors/meme-error (str "Invalid character length: " digits ", should be: 4") loc))
    ;; NOTE: Clojure accepts surrogate code points in strings ("\uD800").
    ;; We match Clojure's behavior — no rejection of surrogates.
    [(char code) end]))

(defn resolve-string
  "Resolve a quoted string token to a string value. Handles escape sequences natively.
   Wraps in CljRaw when the string contains unicode escapes (\\uNNNN) that would
   be lost through pr-str roundtrip."
  [raw loc]
  (when (or (< (count raw) 2)
            (not= (.charAt ^String raw (dec (count raw))) \"))
    (errors/meme-error "Unterminated string literal" (assoc loc :incomplete true)))
  (let [inner (subs raw 1 (dec (count raw)))] ; strip surrounding quotes
    ;; Fast path: most strings have no escapes — skip char-by-char loop
    (if (not (str/includes? inner "\\"))
      inner
      ;; Slow path: has escapes, process char-by-char
      (let [len (count inner)
            has-unicode? (volatile! false)
            ;; Where the escape at `inner`'s `i` is: an error is placed there.
            esc-loc (fn [i] (pos-in loc raw (inc i)))
            resolved
            (loop [i 0 sb #?(:clj (StringBuilder.) :cljs #js [])]
              (if (>= i len)
                #?(:clj (.toString sb) :cljs (.join sb ""))
                (let [ch (nth inner i)]
                  (if (= ch \\)
                    (if (>= (inc i) len)
                      ;; Trailing backslash with no following char can only arise
                      ;; from EOF mid-escape — tag :incomplete so the REPL treats
                      ;; it as a continuation (Clojure: "EOF while reading string").
                      (errors/meme-error "Unterminated escape sequence in string"
                                         (assoc (esc-loc i) :incomplete true))
                      (let [esc (nth inner (inc i))]
                        (if-let [replacement (get string-escapes esc)]
                          (recur (+ i 2) #?(:clj (.append sb replacement) :cljs (do (.push sb replacement) sb)))
                          (if (= esc \u)
                            (let [[ch' new-i] (parse-unicode-escape inner (inc i) (esc-loc i))]
                              (vreset! has-unicode? true)
                              (recur new-i #?(:clj (.append sb ch') :cljs (do (.push sb ch') sb))))
                            ;; RT3-F11: octal escapes \0-\377 in strings.
                            ;; An octal escape, `\0` to `\377`: up to three
                            ;; octal digits. Arithmetic, so it reads on every
                            ;; host — `cljs.tools.reader` reads it too.
                            (if-let [oct-str (re-find #"^[0-7]{1,3}" (subs inner (inc i)))]
                              (let [start (inc i)
                                    oct-end (+ start (count oct-str))
                                    code #?(:clj (Integer/parseInt oct-str 8)
                                            :cljs (js/parseInt oct-str 8))]
                                (when (> code 255)
                                  (errors/meme-error (str "Octal escape out of range: \\" oct-str) (esc-loc i)))
                                ;; Clojure errors "Invalid digit" when fewer
                                ;; than 3 octal digits are followed by a
                                ;; non-octal alphanumeric (e.g. \18, \77x):
                                ;; the match above stops at the bad char and
                                ;; would otherwise treat it as a literal,
                                ;; silently producing a different string.
                                (when (and (< (count oct-str) 3) (< oct-end len)
                                           (re-matches #"[0-9a-zA-Z]" (str (nth inner oct-end))))
                                  (errors/meme-error
                                    (str "Invalid digit: " (nth inner oct-end)) (esc-loc i)))
                                (vreset! has-unicode? true)
                                (recur oct-end #?(:clj (.append sb (char code))
                                                  :cljs (do (.push sb (char code)) sb))))
                              (errors/meme-error (str "Unsupported escape sequence \\" esc " in string") (esc-loc i)))))))
                    (recur (inc i) #?(:clj (.append sb ch) :cljs (do (.push sb (str ch)) sb)))))))]
        (if @has-unicode?
          (forms/->CljRaw resolved raw)
          resolved)))))

;; ---------------------------------------------------------------------------
;; Character resolution
;; ---------------------------------------------------------------------------

(def ^:private named-chars
  ;; JVM-only because CLJS has no char type (Phase 1e rejects chars on CLJS)
  ;; NOTE: Clojure's LispReader does NOT support \delete, \null, \nul — removed.
  {"newline" \newline "space" \space "tab" \tab "backspace" \backspace
   "formfeed" \formfeed "return" \return})

(defn resolve-char
  "Resolve a character literal token (e.g. \\a, \\newline, \\u0041) to a char value."
  [raw loc]
  ;; NOTE: On CLJS, char values are JS strings (single-char). This is a known
  ;; platform limitation — char literals read successfully but roundtrip as strings.
  ;; Documented in doc/PRD.md known limitations.
  (let [name-part (subs raw 1)] ; strip leading backslash
    (cond
      ;; Lone trailing backslash (`\` with nothing after it) — EOF mid-literal,
      ;; not a malformed char. Tag :incomplete so the REPL keeps reading the
      ;; next line instead of rejecting. A malformed-but-non-EOF literal like
      ;; `\xx` or `\u00g1` always has name-part length >= 1 and falls through
      ;; to :else as :invalid, so this never over-reaches.
      (zero? (count name-part))
      (errors/meme-error "Unexpected end of input after \\"
                         (assoc loc :incomplete true))

      ;; RT3-F5: use nth instead of .charAt for portability (nth returns char on JVM,
      ;; single-char string on CLJS — both work for downstream comparisons).
      ;; Note: on CLJS, char values are JS strings — this is a known platform limitation.
      ;; A character past the BMP is no `char`. On the JVM `\🎉` leaves a
      ;; surrogate over, and is an error; Jolt's strings hold the code point
      ;; as one character, and it is refused the same.
      (and (= 1 (count name-part))
           (< 0xFFFF #?(:clj (int (nth name-part 0)) :cljs (.charCodeAt name-part 0))))
      (errors/meme-error (str "Invalid character literal: " raw) loc)

      (= 1 (count name-part))
      (nth name-part 0)

      (contains? named-chars name-part)
      (get named-chars name-part)

      (and (str/starts-with? name-part "u") (= 5 (count name-part)))
      (let [hex (subs name-part 1)
            ;; Validate hex digits up front — on CLJS, parseInt with radix 16
            ;; silently accepts "00g1" as 0 (parses prefix, ignores the rest).
            _ (when-not (re-matches #"[0-9A-Fa-f]{4}" hex)
                (errors/meme-error (str "Invalid character literal: " raw) loc))
            code (try #?(:clj (Integer/parseInt hex 16)
                         :cljs (let [n (js/parseInt hex 16)]
                                 (when (js/isNaN n) (throw (ex-info "NaN" {})))
                                 n))
                      (catch #?(:clj Exception :cljs :default) _
                        (errors/meme-error (str "Invalid character literal: " raw) loc)))]
        ;; M10: reject surrogate range — same check as parse-unicode-escape for strings
        (when (and (>= code 0xD800) (<= code 0xDFFF))
          (errors/meme-error
            (str "Invalid unicode character \\u" hex
                 " — code point is in the surrogate range (U+D800..U+DFFF)")
            loc))
        (forms/->CljRaw (char code) raw))

      ;; `\oNNN`, an octal character. Arithmetic: it reads on every host.
      (and (str/starts-with? name-part "o")
           (<= 2 (count name-part) 4))
      (let [oct (subs name-part 1)
            _ (when-not (re-matches #"[0-7]+" oct)
                (errors/meme-error (str "Invalid octal character \\" name-part) loc))
            code #?(:clj (Integer/parseInt oct 8) :cljs (js/parseInt oct 8))]
        (when (> code 255)
          (errors/meme-error (str "Octal character out of range: \\" name-part) loc))
        (forms/->CljRaw (char code) raw))

      :else
      (errors/meme-error (str "Invalid character literal: " raw) loc))))

;; ---------------------------------------------------------------------------
;; Number resolution
;; ---------------------------------------------------------------------------

;; Every pattern below is explicitly anchored. `re-matches` anchors implicitly
;; on the JVM (`Matcher.matches`), but on ClojureScript it calls `.exec` and
;; compares the result to the input — and an unanchored JS alternation returns
;; its FIRST success rather than backtracking for a whole-string match. Without
;; `^`/`$`, `0xFF` matched only the leading `0` alternative and this very gate
;; rejected a valid literal, on the one platform it was written to protect.

(def ^:private int-token-re
  ;; clojure.lang.LispReader/intPat, minus its `0[0-9]+` alternative — that one
  ;; exists in Clojure only so a leading-zero decimal is CLAIMED by the integer
  ;; pattern and then rejected, which `leading-zero-decimal-re` below does here.
  #"^[-+]?(?:0|[1-9][0-9]*|0[xX][0-9A-Fa-f]+|0[0-7]+|[1-9][0-9]?[rR][0-9A-Za-z]+)N?$")

(def ^:private ratio-token-re
  ;; clojure.lang.LispReader/ratioPat. The denominator carries no sign.
  #"^[-+]?[0-9]+/[0-9]+$")

(def ^:private float-token-re
  ;; clojure.lang.LispReader/floatPat.
  #"^[-+]?[0-9]+(?:\.[0-9]*)?(?:[eE][-+]?[0-9]+)?M?$")

(def ^:private leading-zero-decimal-re
  ;; `08`, `09`, `0189`: Clojure's intPat claims these and then yields no value,
  ;; so they never reach floatPat. Without this exclusion `08` would match
  ;; `float-token-re` and read as 8.
  #"^[-+]?0[0-9]+N?$")

#?(:cljs
   (defn- notated
     "A ClojureScript number written in a notation its value does not show:
      `0xFF`, `017`, `2r101`, `1N`, `1.5M`, `1/2`, an integer past 2^53. The
      value is the one ClojureScript's own reader gives the token (D-8) —
      which for `1N`, `1M`, a ratio and a large integer is a double, the
      type or the precision gone, as everywhere in ClojureScript. The
      `CljRaw` keeps the token, so a tooling form prints it back as written
      and a `.cljc` file formatted on ClojureScript is not rewritten into
      what ClojureScript made of it."
     [value raw]
     (forms/->CljRaw value raw)))

#?(:cljs
   (defn- cljs-integer
     "A decimal integer token. Past 2^53 a double cannot hold it exactly;
      the token is kept beside the value it was read as."
     [raw]
     (let [n (js/parseInt raw 10)]
       (cond
         (> (js/Math.abs n) 9007199254740991) (notated n raw)
         ;; `-0`: `parseInt` gives negative zero; the integer zero has no
         ;; sign, in Clojure or in ClojureScript's reader (P7-R3).
         (zero? n) 0
         :else n))))

(defn- valid-number-token?
  "Does `raw` match Clojure's numeric grammar in full?

   The JVM validated the whole token only as a side effect of
   `Long/parseLong` and friends rejecting trailing garbage. `js/parseInt` and
   `js/parseFloat` consume a valid PREFIX and return, so ClojureScript read
   `1x` as 1, `1.5.5` as 1.5, `0b101` as 0 and `123abc` as 123 — invalid
   source becoming a successful value instead of a reader error.

   A single gate on both platforms rather than a `:cljs`-only guard: this file
   already carries one platform asymmetry per numeric form, and a fifth would
   be the next divergence waiting to happen. The patterns are Clojure's own,
   applied in Clojure's order."
  [raw]
  (boolean
    (or (re-matches int-token-re raw)
        (re-matches ratio-token-re raw)
        (and (re-matches float-token-re raw)
             (not (re-matches leading-zero-decimal-re raw))))))

#?(:clj
   (def ^:private nan
     "Every `##NaN` is this one boxed Double, as every `##NaN` Clojure's reader
      reads is one box. NaN is not equal to itself, but Clojure's equality
      tests identity first, and that is the whole of its NaN rule: two `##NaN`
      in a set are a duplicate key, `[##NaN]` twice too, and nothing else is
      (R4). ClojureScript numbers are not boxed; there two NaNs are two keys,
      as in cljs.tools.reader."
     Double/NaN))

(defn resolve-number
  "Resolve a number token to a numeric value. Handles integers, floats,
   hex (0x), octal (0), radix (NNr), ratios, BigInt (N), BigDecimal (M),
   and special values (##Inf, ##-Inf, ##NaN)."
  [raw loc]
  (try
    (cond
      ;; Special float values
      (= raw "##Inf")  #?(:clj Double/POSITIVE_INFINITY :cljs js/Infinity)
      (= raw "##-Inf") #?(:clj Double/NEGATIVE_INFINITY :cljs (- js/Infinity))
      (= raw "##NaN")  #?(:clj nan :cljs js/NaN)

      ;; Whole-token validation, before any parsing. See valid-number-token?.
      (not (valid-number-token? raw))
      (errors/meme-error (str "Invalid number: " raw) loc)

      ;; Fast path: plain decimal integer (most common number type)
      ;; Matches 42, -7, +123 but NOT 0x.., 07 (leading zero), 42N, 3.14, 1/2, etc.
      (re-matches #"[+-]?[1-9]\d*" raw)
      #?(:clj (try (Long/parseLong raw)
                   (catch NumberFormatException _
                     (clojure.lang.BigInt/fromBigInteger (java.math.BigInteger. ^String raw))))
         :cljs (cljs-integer raw))

      #?@(:clj
          [;; BigDecimal — but not radix (e.g. 36rABCM where M is digit 22)
           (and (str/ends-with? raw "M")
                (not (re-find #"^[+-]?\d{1,2}[rR]" raw)))
           (BigDecimal. (subs raw 0 (dec (count raw))))

           ;; BigInt — strip N suffix, then detect base (octal, hex, radix, decimal)
           ;; Guard: not radix (e.g. 36rZZN where N is digit 23)
           (and (str/ends-with? raw "N")
                (not (re-find #"^[+-]?\d{1,2}[rR]" raw)))
           (let [s (subs raw 0 (dec (count raw)))
                 s (cond-> s (str/starts-with? s "+") (subs 1))
                 negative? (str/starts-with? s "-")
                 body (cond-> s negative? (subs 1))]
             (clojure.lang.BigInt/fromBigInteger
               (let [bi (cond
                          ;; Hex: 0xFFN
                          (or (str/starts-with? body "0x") (str/starts-with? body "0X"))
                          (java.math.BigInteger. (subs body 2) 16)
                          ;; Radix: 8r77N
                          (re-matches #"\d{1,2}r[0-9a-zA-Z]+" body)
                          (let [idx (str/index-of body "r")]
                            (java.math.BigInteger. (subs body (inc idx))
                                                   (int (Integer/parseInt (subs body 0 idx)))))
                          ;; Octal: 0777N (starts with 0, >1 digit, all 0-7)
                          (and (str/starts-with? body "0")
                               (> (count body) 1)
                               (re-matches #"0[0-7]+" body))
                          (java.math.BigInteger. (subs body 1) 8)
                          ;; Decimal
                          :else
                          (java.math.BigInteger. body))]
                 (if negative? (.negate bi) bi))))

           ;; Ratio — use BigInteger to handle arbitrary-precision components
           ;; Strip leading + from numerator (BigInteger rejects it)
           ;; When ratio simplifies to an integer, produce Long (not BigInt) to match Clojure
           (str/includes? raw "/")
           (let [idx   (str/index-of raw "/")
                 num-s (subs raw 0 idx)
                 num-s (cond-> num-s (str/starts-with? num-s "+") (subs 1))
                 den-s (subs raw (inc idx))
                 _ (when (or (str/starts-with? den-s "+") (str/starts-with? den-s "-"))
                     (errors/meme-error (str "Invalid number: " raw) loc))
                 num   (java.math.BigInteger. ^String num-s)
                 den   (java.math.BigInteger. ^String den-s)
                 result (/ (clojure.lang.BigInt/fromBigInteger num)
                           (clojure.lang.BigInt/fromBigInteger den))]
             (cond
               (not (integer? result)) result
               (and (<= Long/MIN_VALUE result) (<= result Long/MAX_VALUE)) (long result)
               :else result))

           ;; Hex — wrap in CljRaw to preserve notation
           (or (str/starts-with? raw "0x") (str/starts-with? raw "0X")
               (str/starts-with? raw "+0x") (str/starts-with? raw "+0X")
               (str/starts-with? raw "-0x") (str/starts-with? raw "-0X"))
           (let [negative? (str/starts-with? raw "-")
                 hex-str (subs raw (if (or (str/starts-with? raw "+") (str/starts-with? raw "-")) 3 2))
                 _ (when (empty? hex-str)
                     (errors/meme-error (str "Empty hex literal: " raw) loc))
                 bi (java.math.BigInteger. hex-str 16)
                 bi (if negative? (.negate bi) bi)
                 val (if (< (.bitLength bi) 64) (.longValue bi) (clojure.lang.BigInt/fromBigInteger bi))]
             (forms/->CljRaw val raw))

           ;; Octal — wrap in CljRaw to preserve notation
           (and (or (str/starts-with? raw "0") (str/starts-with? raw "-0") (str/starts-with? raw "+0"))
                (> (count raw) 1)
                (not (str/starts-with? raw "0x")) (not (str/starts-with? raw "0X"))
                (not (str/starts-with? raw "+0x")) (not (str/starts-with? raw "+0X"))
                (not (str/starts-with? raw "-0x")) (not (str/starts-with? raw "-0X"))
                (not (str/includes? raw "."))
                (not (str/includes? raw "e")) (not (str/includes? raw "E"))
                (re-matches #"[+-]?0[0-7]+" raw))
           (let [negative? (str/starts-with? raw "-")
                 oct-str (subs raw (if (or (str/starts-with? raw "+") (str/starts-with? raw "-")) 2 1))
                 bi (java.math.BigInteger. oct-str 8)
                 bi (if negative? (.negate bi) bi)
                 val (if (< (.bitLength bi) 64) (.longValue bi) (clojure.lang.BigInt/fromBigInteger bi))]
             (forms/->CljRaw val raw))

           ;; Radix NNrDDDD — wrap in CljRaw to preserve notation
           ;; `r` or `R`, as in Clojure's intPat (H12).
           (re-matches #"[+-]?\d{1,2}[rR][0-9a-zA-Z]+" raw)
           (let [[_ sign radix digits] (re-matches #"([+-]?)(\d{1,2})[rR]([0-9a-zA-Z]+)" raw)
                 negative? (= "-" sign)
                 radix (Integer/parseInt radix)
                 bi (java.math.BigInteger. ^String digits (int radix))
                 bi (if negative? (.negate bi) bi)
                 val (if (< (.bitLength bi) 64) (.longValue bi) (clojure.lang.BigInt/fromBigInteger bi))]
             (forms/->CljRaw val raw))

           ;; Invalid octal — starts with 0, not hex/float/valid-octal, contains 8 or 9.
           ;; Clojure rejects these (e.g. 08, 09, 0189). Must error before the plain integer fallback.
           (and (or (str/starts-with? raw "0") (str/starts-with? raw "-0") (str/starts-with? raw "+0"))
                (> (count raw) 1)
                (not (str/starts-with? raw "0x")) (not (str/starts-with? raw "0X"))
                (not (str/starts-with? raw "+0x")) (not (str/starts-with? raw "+0X"))
                (not (str/starts-with? raw "-0x")) (not (str/starts-with? raw "-0X"))
                (not (str/includes? raw "."))
                (not (str/includes? raw "e")) (not (str/includes? raw "E"))
                (re-matches #"[+-]?0\d+" raw))
           (errors/meme-error (str "Invalid number: " raw) loc)]

          :cljs
          [;; What ClojureScript's own reader reads, with the value it gives
           ;; (D-8) — and nothing it reads that Clojure calls invalid: a
           ;; radix digit the radix does not have, a zero denominator.
           ;;
           ;; Radix NNrDDDD. Before the N and M suffixes: `36rZZN` is a radix
           ;; literal whose last digit is N, and `2r1N` is not a number.
           (re-matches #"[+-]?\d{1,2}[rR][0-9a-zA-Z]+" raw)
           (let [[_ sign radix digits] (re-matches #"([+-]?)(\d{1,2})[rR]([0-9a-zA-Z]+)" raw)
                 radix (js/parseInt radix 10)]
             (when-not (<= 2 radix 36)
               (errors/meme-error (str "Invalid number " raw " — Radix out of range") loc))
             (when-not (every? #(< (js/parseInt % 36) radix) digits)
               (errors/meme-error (str "Invalid number " raw " — digit out of range for radix " radix) loc))
             (notated (cond-> (js/parseInt digits radix) (= "-" sign) -) raw))

           ;; N suffix: the integer without it — hex, octal or decimal.
           (str/ends-with? raw "N")
           (let [v (resolve-number (subs raw 0 (dec (count raw))) loc)]
             (notated (if (forms/raw? v) (:value v) v) raw))

           ;; M suffix: a double.
           (str/ends-with? raw "M")
           (notated (js/parseFloat (subs raw 0 (dec (count raw)))) raw)

           ;; Ratio: the quotient, a double.
           (str/includes? raw "/")
           (let [[_ num den] (re-matches #"\+?(-?\d+)/(\d+)" raw)]
             (when (re-matches #"0+" den)
               (errors/meme-error (str "Invalid number " raw " — Divide by zero") loc))
             (notated (/ (js/parseInt num 10) (js/parseInt den 10)) raw))

           ;; Hex
           (re-matches #"[+-]?0[xX][0-9a-fA-F]+" raw)
           (let [[_ sign digits] (re-matches #"([+-]?)0[xX]([0-9a-fA-F]+)" raw)]
             (notated (cond-> (js/parseInt digits 16) (= "-" sign) -) raw))

           ;; Octal (leading 0, more than one digit, all 0-7)
           (re-matches #"[+-]?0[0-7]+" raw)
           (let [[_ sign digits] (re-matches #"([+-]?)0([0-7]+)" raw)]
             (notated (cond-> (js/parseInt digits 8) (= "-" sign) -) raw))

           ;; Invalid octal — starts with 0, contains 8 or 9 (e.g. 08, 09)
           (and (or (str/starts-with? raw "0") (str/starts-with? raw "-0") (str/starts-with? raw "+0"))
                (> (count raw) 1)
                (not (str/starts-with? raw "0x")) (not (str/starts-with? raw "0X"))
                (not (str/starts-with? raw "+0x")) (not (str/starts-with? raw "+0X"))
                (not (str/starts-with? raw "-0x")) (not (str/starts-with? raw "-0X"))
                (not (str/includes? raw "."))
                (not (str/includes? raw "e")) (not (str/includes? raw "E"))
                (re-matches #"[+-]?0\d+" raw))
           (errors/meme-error (str "Invalid number: " raw) loc)])

      ;; Float (contains . or e/E) — wrap in CljRaw when scientific notation
      (or (str/includes? raw ".") (str/includes? raw "e") (str/includes? raw "E"))
      (let [val #?(:clj (Double/parseDouble raw) :cljs (js/parseFloat raw))]
        (cond
          (or (str/includes? raw "e") (str/includes? raw "E"))
          (forms/->CljRaw val raw)
          ;; ClojureScript has one number type: `1.0` is 1 and prints as
          ;; `1`, which Clojure reads as an integer — `(/ 1.0 2)` came back
          ;; from a form printer as `(/ 1 2)`, a ratio. The token is the
          ;; only record that it was a float (P7-R4), as for `1N` (D-8).
          #?@(:cljs [(js/Number.isInteger val) (notated val raw)])
          :else val))

      ;; Plain integer — auto-promote to BigInt if too large for Long (JVM).
      ;; ClojureScript reads it as its reader does, a double (D-8).
      :else
      #?(:clj (try (Long/parseLong raw)
                   (catch NumberFormatException _
                     (clojure.lang.BigInt/fromBigInteger (java.math.BigInteger. ^String raw))))
         :cljs (cljs-integer raw)))
    (catch #?(:clj Exception :cljs :default) e
      (if (instance? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e)
        (throw e) ; re-throw meme errors
        (errors/meme-error (str "Invalid number " raw " — " (#?(:clj ex-message :cljs .-message) e))
                           (assoc loc :cause e))))))

;; ---------------------------------------------------------------------------
;; Regex resolution
;; ---------------------------------------------------------------------------

(defn resolve-regex
  "Resolve a regex literal token to a regex value.

   The host's own constructor for a regex LITERAL: `Pattern/compile` on the
   JVM, `re-pattern` on ClojureScript. Not `js/RegExp.` — JavaScript has no
   `(?i)` group, and `re-pattern` is where ClojureScript lifts a leading
   `(?flags)` into the RegExp's flags, so `#\"(?i)a\"` reads there as it
   does in a ClojureScript source file (M23)."
  [raw loc]
  (when (or (< (count raw) 3)
            (not= (.charAt ^String raw (dec (count raw))) \"))
    (errors/meme-error "Unterminated regex literal" (assoc loc :incomplete true)))
  (let [pattern (subs raw 2 (dec (count raw)))] ; strip #" and "
    (try #?(:clj (java.util.regex.Pattern/compile pattern)
            :cljs (re-pattern pattern))
         (catch #?(:clj Exception :cljs :default) e
           ;; At the index the JVM's pattern compiler names, in the token's
           ;; text past its `#"` (W14). ClojureScript's names none.
           (let [at #?(:clj (when (instance? java.util.regex.PatternSyntaxException e)
                              (let [i (.getIndex ^java.util.regex.PatternSyntaxException e)]
                                (when-not (neg? i) (pos-in loc raw (+ 2 i)))))
                       :cljs nil)]
             (errors/meme-error (str "Invalid regex " raw " — " (#?(:clj ex-message :cljs .-message) e))
                                (assoc (or at loc) :cause e)))))))

;; ---------------------------------------------------------------------------
;; Symbol tokens
;; ---------------------------------------------------------------------------

(defn symbol-token
  "The namespace and name, `[ns name]`, of the symbol token `raw`, as
   Clojure's `LispReader.matchSymbol` reads it; `Invalid token` at `loc`
   when it reads none. A symbol and a tag (`readTagged` reads its tag with
   `read`) are both such a token. `nil`, `true` and `false` are the
   caller's.

   A leading `/` only as the bare `/`; a trailing `:` never; a trailing `/`
   only as `/` or the `ns//` division form (`foo//`, `clojure.core//`).
   A digit after the last `/` is no name to `symbolPat`; `matchSymbol` then
   tries `arraySymbolPat`, `([\\D&&[^/:]].*)/([1-9])`, an array class of
   the component before that `/`: `a/b/3` is `3` in `a/b`, and `a/12` is
   no symbol (W77). `\\D` is ASCII there. Otherwise the namespace is what
   comes before the first `/`, as `Symbol.intern` cuts it."
  [raw loc]
  (when (or (and (str/starts-with? raw "/") (not= raw "/"))
            (str/ends-with? raw ":")
            (and (str/ends-with? raw "/") (not= raw "/")
                 (not (str/ends-with? raw "//"))))
    (errors/meme-error (str "Invalid token: " raw) loc))
  (if (re-find #"/[0-9][^/]*$" raw)
    (if-let [[_ component dims] (re-matches #"([^0-9/:].*)/([1-9])" raw)]
      [component dims]
      (errors/meme-error (str "Invalid token: " raw) loc))
    (let [s (symbol raw)]
      [(namespace s) (name s)])))

;; ---------------------------------------------------------------------------
;; Auto-resolve keywords
;; ---------------------------------------------------------------------------

(defn resolve-auto-keyword
  "Resolve an auto-resolve keyword (::foo).
   If resolve-fn is provided, resolves at read time.
   Otherwise, defers to eval time via forms/deferred-auto-keyword."
  [raw loc resolve-fn]
  (if resolve-fn
    (try (resolve-fn raw)
         (catch #?(:clj Exception :cljs :default) e
           (let [data (ex-data e)]
             (if (= :m1clj/resolver-error (:type data))
               ;; The resolver already produced a reader-shaped diagnostic
               ;; ("Invalid token: ::nosuch/kw", matching clojure.core). It
               ;; only lacks the one thing this frame knows — where in the
               ;; source it happened. Re-throw with line/col attached and the
               ;; resolver's own data carried through, rather than wrapping a
               ;; second "Failed to resolve keyword …" sentence around a
               ;; message that already says what went wrong.
               ;; `loc` last: the reader knows where this token is, and a
               ;; resolver that happens to carry its own :line/:col must not
               ;; overwrite the real position with a guess.
               (errors/meme-error (#?(:clj ex-message :cljs .-message) e)
                                  (merge data loc))
               (let [cause-msg (#?(:clj ex-message :cljs .-message) e)
                     detail (if cause-msg
                              (str "Failed to resolve keyword " raw " — " cause-msg)
                              (str "Failed to resolve keyword: " raw))]
                 (errors/meme-error detail (assoc loc :cause e)))))))
    ;; Defer resolution to eval time on all platforms. On CLJS this avoids
    ;; errors when :: keywords appear in non-matching reader-cond branches
    ;; (e.g. #?(:clj ::foo :cljs :bar) — ::foo must not error on CLJS).
    (forms/deferred-auto-keyword raw)))

(defn resolve-namespaced-map-alias
  "Resolve a `#::alias{...}` or bare `#::{...}` map prefix to its target
   namespace name, reusing the same `:resolve-keyword` fn the `::alias/kw`
   path uses (it consults ns-aliases / the current ns). Returns the resolved
   namespace string.

   - `#::alias` → the alias resolved to its target namespace.
   - bare `#::` (blank alias) → the current namespace, via the no-slash
     auto-keyword `::_` (whose namespace is `(name *ns*)`), matching
     `clojure.core/read-string`.

   With no resolver (resolver-less tooling, which has no live ns) the alias is
   returned verbatim and a blank alias stays blank, whereas native Clojure
   always resolves it."
  [alias resolve-fn loc]
  (if resolve-fn
    (if (str/blank? alias)
      (namespace (resolve-auto-keyword "::_" loc resolve-fn))
      ;; The probe is the synthetic keyword `::alias/_`, which the user never
      ;; wrote. A strict resolver reports an unregistered alias as
      ;; `Invalid token: ::nosuch/_` — correct for the probe, and a leak here.
      ;; Clojure has a separate message for exactly this position and so do we.
      (try (namespace (resolve-auto-keyword (str "::" alias "/_") loc resolve-fn))
           (catch #?(:clj Exception :cljs :default) e
             (if (= :m1clj/resolver-error (:type (ex-data e)))
               (errors/meme-error (str "Unknown auto-resolved namespace alias: " alias)
                                  (merge {:type :m1clj/resolver-error :alias alias}
                                         loc))
               (throw e)))))
    alias))

;; ---------------------------------------------------------------------------
;; The host's resolvers: `::kw` and syntax-quoted symbols against `*ns*`
;; ---------------------------------------------------------------------------
;;
;; What Clojure's own reader does with the namespace it is reading in. The
;; reader uses them in `:mode :eval` when the caller names no resolver (so a
;; direct `(clj->forms src {:mode :eval})` reads as `read-string` does), and
;; `meme.tools.clj.run` re-exports them as `default-resolve-keyword` and
;; `default-resolve-symbol`. JVM and Babashka: ClojureScript has no `*ns*` to
;; read against.

#?(:clj
   (def ^:private sq-special-forms
     "Clojure compiler special forms — must stay unqualified in syntax-quote."
     #{'def 'if 'do 'let* 'fn* 'loop* 'try 'catch 'finally 'recur
       'quote 'var 'throw 'new 'set! 'monitor-enter 'monitor-exit
       'deftype* 'reify* 'letfn* 'case* 'clojure.core/import* '& '.}))

#?(:clj
   (defn- ns-mapping
     "What `*ns*` maps the unqualified symbol to: a var, a class, or nil.

      `Compiler.resolveSymbol` asks `Namespace.getMapping`, and this asks the
      same table, `ns-map`, which every host with namespaces has (Jolt has
      no `getMapping`). Not `ns-resolve`, which is the compiler's LOOKUP and
      does more: it loads and initialises a class named in full, and it
      knows `ns` and `in-ns` in a namespace that refers nothing (P6-R1).

      Babashka has no `Namespace` to ask; there `ns-resolve` is SCI's."
     [sym]
     #?(:bb (try (ns-resolve *ns* sym) (catch Exception _ nil))
        :clj (get (ns-map *ns*) sym))))

#?(:clj
   (defn- var-symbol
     "The symbol that names a var: its namespace and its own symbol.

      `:refer [join] :rename {join combine}` maps `combine` to
      `clojure.string/join`, and the name is the var's, not the spelling that
      found it. On the JVM it is read off the var (`v.ns`, `v.sym`), as
      `resolveSymbol` reads it, not off its metadata: metadata is the user's
      to change, and a var given another's (`alter-meta!` with
      `(meta #'other)`, which is how potemkin's `import-vars` leaves them)
      was named as the other var (P6-R1). SCI's vars carry only metadata."
     [v]
     ;; `(symbol v)` is `Var.toSymbol`, which reads `v.ns` and `v.sym`; Jolt
     ;; has it, and not those fields.
     #?(:bb (let [m (meta v)]
              (symbol (name (ns-name (:ns m))) (name (:name m))))
        :clj (symbol v))))

#?(:clj
   (defn host-resolve-symbol
     "Resolve a symbol for syntax-quote, as Clojure's `SyntaxQuoteReader` and
      `Compiler.resolveSymbol` do. `resolve-test` reads tables of symbols
      with this and with `clojure.core/read-string`, and compares.

      In order:
       special form     →  as written    (compiler primitives)
       `Foo.`           →  `pkg.Foo.`    (a constructor: the class, with its dot)
       `.method`        →  as written
       `dotted.name`    →  as written    (a class named in full; never loaded)
       `name`           →  what `*ns*` MAPS it to: a var → its namespace and
                           symbol, a class → its full name; unmapped →
                           `<current-ns>/name`
       `Class/member`   →  `pkg.Class/member`, when `*ns*` maps `Class` to a class
       `ns/dotted.name` →  as written    (an interior dot: already qualified)
       `alias/name`     →  `full.ns/name`
       `ns/name`        →  as written

      A constructor or a method is one only with NO namespace: Clojure tests
      `sym.ns == null` on both. `s/String.` is a symbol in `s`, not `String.`,
      and `Date/.getTime` — Clojure 1.12's qualified method — is a member of
      `Date`, resolved like any other (M18).

      The namespace part names a class only when `*ns*` maps it to one — an
      import. `java.util.Map/entry`, where `java.util.Map` is an alias here,
      is the alias's (P6-R1)."
     [sym]
     (let [n (name sym)
           ns-str (namespace sym)
           interior-dot? (pos? (or (str/index-of n ".") -1))]
       (cond
         (contains? sq-special-forms sym) sym

         ns-str
         (let [mapped (ns-mapping (symbol ns-str))]
           (cond
             (class? mapped) (symbol (.getName ^Class mapped) n)
             ;; `resolveSymbol` returns such a symbol untouched, before it
             ;; looks at aliases.
             interior-dot? sym
             :else (if-let [alias-ns (get (ns-aliases *ns*) (symbol ns-str))]
                     (symbol (name (ns-name alias-ns)) n)
                     sym)))

         ;; `Foo.` — but not `.` or `..`, which are not constructors.
         (and (> (count n) 1) (str/ends-with? n ".") (not (str/starts-with? n ".")))
         (let [base (subs n 0 (dec (count n)))
               mapped (when-not (str/includes? base ".") (ns-mapping (symbol base)))]
           (if (class? mapped)
             (symbol (str (.getName ^Class mapped) "."))
             sym))

         (str/starts-with? n ".") sym

         ;; Already a class's full name, or meant as one. Not looked up: to
         ;; look a class up is to load it.
         interior-dot? sym

         :else
         (let [mapped (ns-mapping sym)]
           (cond
             (var? mapped) (var-symbol mapped)
             (class? mapped) (symbol (.getName ^Class mapped))
             ;; Unmapped: a var defined later, or in another platform's branch.
             :else (symbol (name (ns-name *ns*)) n)))))))

#?(:clj
   (defn host-resolve-keyword
     "Clojure-surface `::kw` resolver, matching `clojure.core/read-string`:

       `::name`        →  `:<current-ns>/name`
       `::alias/name`  →  `:<aliased-ns>/name`
       `::nosuch/name` →  throws `Invalid token: ::nosuch/name`

     The third case is the one worth stating. It used to fall back to
     `(keyword \"nosuch\" \"name\")`, which is lenient where Clojure is strict, and
     the leniency is not symmetric between paths: on a tooling path it produces a
     keyword nobody asked for, but on the EVAL path it would replace a currently
     correct throw with a silently wrong value baked into compiled code. Measured
     against the oracle, Clojure resolves through `ns-aliases` ONLY — a loaded
     namespace with no alias (`::clojure.string/x`) throws too — and it throws
     even for a `::alias/kw` sitting in a reader-conditional branch that is not
     selected. Both of those are parity, not regressions.

     The throw carries no `:incomplete` key, so `meme.tools.repl/input-state`
     classifies it `:invalid` and the REPL re-prompts instead of hanging. The
     `:m1clj/resolver-error` type is what `resolve/resolve-auto-keyword` keys on
     to re-throw with the source location attached and no second message wrapped
     around this one."
     [raw]
     (let [s (subs raw 2)]
       (if-let [idx (str/index-of s "/")]
         (let [alias-str (subs s 0 idx)
               kw-name (subs s (inc idx))
               alias-ns (get (ns-aliases *ns*) (symbol alias-str))]
           (if alias-ns
             (keyword (str alias-ns) kw-name)
             (throw (ex-info (str "Invalid token: " raw)
                             {:type :m1clj/resolver-error
                              :token raw
                              :alias alias-str}))))
         (keyword (str (ns-name *ns*)) s)))))

;; ---------------------------------------------------------------------------
;; Tagged literals
;; ---------------------------------------------------------------------------

(defn record-tag?
  "Is this a record-literal tag? Clojure's `CtorReader` routes on the
   symbol's NAME containing a dot, whatever its namespace — measured:
   `#foo.bar/baz 1` goes to the data readers and errors with \"No reader
   function for tag foo.bar/baz\", `#my.ns.Rec{…}` constructs, and
   `#a/b.c 1` goes to the record path, where no class is named `a/b.c`:
   no data reader is asked, `*default-data-reader-fn*` neither (W29).
   Babashka's reader sends `#a/b.c` to the data readers; the toolkit reads
   Clojure's rule there too (D-11)."
  [tag]
  (and (symbol? tag)
       (str/includes? (name tag) ".")))

(defn- whole-record-data?
  "Can tooling build a record from this data — is its shape known here?
   Not a deferred map (a record of the reader's own, which satisfies
   `map?`), and not a vector holding a reader conditional: how many
   arguments that is, the platform decides."
  [data]
  (cond
    (record? data) false
    (map? data) true
    (vector? data) (not-any? forms/clj-reader-conditional? data)
    :else false))

#?(:clj
   (defn record-class?
     "Does this tag name a record class on this host? The eval reader asks
      before it reads the literal's data: a record's fields are read inside
      the enclosing syntax-quote (the expander rebuilds a record), any other
      class's are not. Never initialises a class. On Babashka, whose records
      are not classes, every record tag is taken for one."
     [tag]
     #?(:bb (record-tag? tag)
        :clj (and (record-tag? tag)
                  (try (.isAssignableFrom clojure.lang.IRecord
                                          (clojure.lang.RT/classForNameNonLoading (str tag)))
                       (catch Throwable _ false))))))

#?(:clj
   (defn- record-literal
     "Build the value a dotted tag names. Returns it, or nil when there is
      nothing to build — the caller then keeps a `TaggedLiteral`, or, when
      strict, reports the tag.

      The tag is a CLASS name: `(pr-str (->Rec 1))` in `my-app.core` writes
      `#my_app.core.Rec{:a 1}`. Looking for a factory var `my_app.core/map->Rec`
      found no such namespace, so a record from a hyphenated namespace did
      not read back (H10).

      **JVM** — what `LispReader.CtorReader` does, by calling what it calls:
      the class from `RT/classForNameNonLoading`, then its static `create`
      for a map or the constructor of that arity for a vector. Strict (the
      reader in `:eval` mode), this is Clojure's reader exactly: any class
      with such a constructor, `*read-eval*` required, and the host's own
      complaint — rethrown with a position — when it has one. Not strict
      (tooling forms), only a record's class is built, and nothing throws:
      a formatter reads source it was only asked to lay out, and
      `#java.io.FileOutputStream[\"x\"]` is a constructor call. Clojure
      raises `ClassNotFoundException` for an unknown class there; a
      `TaggedLiteral`, which prints back as written, is the deliberate
      divergence (doc/design-decisions.md) —
      `test/vendor/malli/test/malli/parser_test.cljc` carries a dozen
      `#malli.core.Tag{…}` literals.

      **Babashka** — records are not classes. The factory var is looked up,
      under the namespace as written and as demunged; Babashka itself reads
      both spellings.

      ClojureScript has no runtime resolution, so a record literal stays a
      `TaggedLiteral` there.

      Not strict, three more things are left unbuilt, each found by building
      it (the adversarial review of Phase 6):
      - data whose shape the platform decides — a deferred map, or a vector
        holding a reader conditional. The deferred map is a record of the
        reader's own; it satisfies `map?` and was poured into `create`;
      - a vector that is not one argument a field. A record class has
        constructors of further arities, for metadata and the extension
        map, that take anything: `#R[1 1 1]` built a value that threw
        when printed;
      - on Babashka, a tag `ns.X` for which `ns` holds no record type `X`.
        The factory is found by name, and any function named `->X` was
        called."
     [tag data strict? loc]
     #?(:bb
        ;; A namespaced tag names no class: `#a/b.c` builds nothing (W29).
        (let [s (name tag)
              idx (when-not (namespace tag) (str/last-index-of s "."))
              ns-part (when (and idx (pos? idx)) (subs s 0 idx))
              rec-name (when ns-part (subs s (inc idx)))
              factory (cond (map? data) "map->" (vector? data) "->")]
          (when (and ns-part (seq ns-part) (seq rec-name) factory
                     (or strict? (whole-record-data? data)))
            (some (fn [ns-name]
                    (when-let [the-ns (find-ns (symbol ns-name))]
                      ;; The type `defrecord` interned there. It is named as a
                      ;; class would be: the namespace munged.
                      (when (= (str (munge ns-name) "." rec-name)
                               (str (try (ns-resolve the-ns (symbol rec-name))
                                         (catch Exception _ nil))))
                        (when-let [v (try (ns-resolve the-ns (symbol (str factory rec-name)))
                                          (catch Exception _ nil))]
                          (let [r (try (if (map? data) (v data) (apply v data))
                                       (catch Exception _ nil))]
                            (when (record? r) r))))))
                  (distinct [ns-part (str/replace ns-part "_" "-")]))))

        :clj
        (let [fail (fn [msg cause]
                     (errors/meme-error (str "Cannot construct #" tag ": " msg)
                                        (assoc loc :type :m1clj/unresolved-tag :tag tag
                                               :cause cause)))
              build (fn [^Class c]
                      (cond
                        (vector? data)
                        (if (some #(= (count data) (count (.getParameterTypes ^java.lang.reflect.Constructor %)))
                                  (.getConstructors c))
                          (clojure.lang.Reflector/invokeConstructor c (object-array data))
                          (throw (ex-info (str "Unexpected number of constructor arguments to "
                                               c ": got " (count data))
                                          {})))

                        (map? data)
                        (if-let [k (first (remove keyword? (keys data)))]
                          (throw (ex-info (str "Unreadable defrecord form: key must be of type "
                                               "clojure.lang.Keyword, got " (pr-str k))
                                          {}))
                          (clojure.lang.Reflector/invokeStaticMethod
                            c "create" ^objects (object-array [data])))

                        :else
                        (throw (ex-info "a record literal takes a map or a vector" {}))))]
          (if strict?
            (do (when-not *read-eval*
                  (fail "record construction syntax can only be used when *read-eval* == true" nil))
                (let [c (try (clojure.lang.RT/classForNameNonLoading (str tag))
                             (catch Exception e (fail "no such class" e)))]
                  (try (build c)
                       (catch Exception e (fail (or (ex-message e) (str e)) e)))))
            (when (and *read-eval* (whole-record-data? data))
              (try (let [c (clojure.lang.RT/classForNameNonLoading (str tag))]
                     (when (and (.isAssignableFrom clojure.lang.IRecord c)
                                (or (map? data)
                                    (= (count data)
                                       (count (clojure.lang.Reflector/invokeStaticMethod
                                                c "getBasis" ^objects (object-array 0))))))
                       (build c)))
                   (catch Exception _ nil))))))))

(defn resolve-tagged-literal
  "Resolve a tagged literal, mirroring `clojure.core/read-string`:
   if the tag has a registered data-reader (via `*data-readers*` or
   `default-data-readers`), apply it and return the resolved value.

   A tag with no reader is the caller's decision, `:strict?` in `opts`:
   - Not strict (tooling forms): a `TaggedLiteral`, which a printer writes
     back as it was read.
   - Strict (the reader in `:eval` mode): what Clojure does. On the JVM and
     Babashka `*default-data-reader-fn*` is asked, with the tag and the
     value; unbound, it is an error, `No reader function for tag foo`. A
     dotted tag whose record cannot be constructed is an error too. Nothing
     downstream of `eval` can use a `TaggedLiteral` (M22).

   On JVM/Babashka, `default-data-readers` covers `#inst` (java.util.Date)
   and `#uuid` (java.util.UUID); `*data-readers*` picks up user-registered tags.

   On ClojureScript, the same two tags are recognised at read time:
   `#inst` → js/Date, `#uuid` → cljs.core/UUID. cljs.core does not
   carry a `*data-readers*` analogue, so user-registered CLJS tags are
   not consulted by this resolver; another tag — or one of these two with
   no parser in `cljs.reader`'s tag table — is a `TaggedLiteral`, or, when
   strict, what `cljs.reader`'s default parser makes of it, or an error."
  ([tag data loc] (resolve-tagged-literal tag data loc nil))
  ([tag data loc {:keys [strict?]}]
  ;; `value` is what a runtime callback gets: CljRaw is a tooling-tier notation
  ;; wrapper and no data reader can cast it. `data` — still wrapped — is what
  ;; the unresolved TaggedLiteral fallback keeps, because there the notation
  ;; survives all the way back out to the printer and there is no callback to
  ;; confuse. Clojure hands its readers decoded values; so does this.
  (let [value (forms/unwrap-raw data)]
    #?(:clj (if (record-tag? tag)
              ;; A dotted tag never reaches the data readers in Clojure, so it
              ;; does not here either. On failure it falls back to a
              ;; TaggedLiteral rather than consulting them.
              (or (record-literal tag value strict? loc)
                  (if strict?
                    (errors/meme-error
                      (str "Cannot construct record " tag ": no such record "
                           "class, or its constructor refused the value")
                      (assoc loc :type :m1clj/unresolved-tag :tag tag))
                    (tagged-literal tag data)))
              (let [reader (or (get *data-readers* tag)
                             (get default-data-readers tag))]
              (cond
                reader
                (try (reader value)
                     (catch Exception e
                       (errors/meme-error
                         (str "Tagged literal #" tag " reader threw: " (ex-message e))
                         (assoc loc :cause e))))
                (not strict?) (tagged-literal tag data)
                ;; What the default reader throws is the caller's own error,
                ;; as in Clojure.
                *default-data-reader-fn* (*default-data-reader-fn* tag value)
                :else (errors/meme-error (str "No reader function for tag " tag)
                                         (assoc loc :type :m1clj/unresolved-tag :tag tag)))))
       :cljs (cond
               ;; `#inst` and `#uuid` are `cljs.reader`'s, the readers
               ;; ClojureScript itself has for them (H13) — taken from its
               ;; tag table, which is public; the functions are not, and the
               ;; table is where `cljs.reader/read-string` finds them, so a
               ;; parser registered for either tag is the one used here too. `(js/Date. s)` is
               ;; JavaScript's date parser, not a reader: a timestamp with no
               ;; offset is local time there, the 30th of February is the 1st
               ;; of March, `"1"` is a year and `0` is the epoch. `read-date`
               ;; validates each field and reads an offset-less timestamp as
               ;; UTC, as Clojure does; both refuse what is not a string.
               ;; `read-uuid` is as permissive about the string as
               ;; `cljs.core/uuid` — the JVM's `UUID/fromString` is stricter.
               (and (= tag 'inst) (get @cljs-reader/*tag-table* 'inst))
               (try ((get @cljs-reader/*tag-table* 'inst) value)
                    (catch :default e
                      (errors/meme-error
                        (str "Invalid #inst " (pr-str value) " — " (.-message e))
                        (assoc loc :cause e))))

               (and (= tag 'uuid) (get @cljs-reader/*tag-table* 'uuid))
               (try ((get @cljs-reader/*tag-table* 'uuid) value)
                    (catch :default e
                      (errors/meme-error
                        (str "Invalid #uuid " (pr-str value) " — " (.-message e))
                        (assoc loc :cause e))))

               (not strict?) (tagged-literal tag data)

               ;; No parser for the tag — `inst` and `uuid` included, when
               ;; theirs was deregistered (P7-R7): `cljs.reader` asks its
               ;; default parser, and what that throws is the caller's own.
               @cljs-reader/*default-data-reader-fn*
               (@cljs-reader/*default-data-reader-fn* tag value)

               :else
               (errors/meme-error (str "No reader function for tag " tag)
                                  (assoc loc :type :m1clj/unresolved-tag :tag tag)))))))
