(ns meme.host-differential-test
  "G3 — host differential (the 2026-09-26 remediation plan, invariant I8).

   One generated token table, read by the toolkit and by the host's own
   reader: `clojure.core/read` on the JVM; `cljs.tools.reader` on
   ClojureScript, with `cljs.reader`'s validated `#inst`/`#uuid` readers —
   both ship with ClojureScript. The whole table, every run, not a sample:
   numbers × terminators × case, chars, strings, keywords, symbols,
   namespaced-map prefixes, tags, regexes and comment terminators.

   The toolkit reads every row twice, in the reader's two modes: through
   `clj->forms`, for tooling, and with `:mode :eval`, as the runner reads.
   Both must agree with the host. They are one reader, and differ where a
   token's value does: tooling keeps an unknown tag as a `TaggedLiteral` and
   a notation in a `CljRaw` (unwrapped here), and eval mode must do neither —
   it once left the `CljRaw` of a string written with an escape for `eval`.

   Agreement means the same value of the same type, or an error on both
   sides; the message is not compared. Each row is wrapped in `[` … newline
   `]`, and every form of the input is read, so a token that ends early
   shows up as a second form.

   CHARACTERIZATION. The rows that disagree today are named by finding id in
   `known-bad`, as rules in the table's own terms. A row that disagrees and
   is not known-bad fails; so does a known-bad row that has started to agree.
   The phase that fixes a finding deletes its rule.

   Under Jolt (`bb test-jolt`) the host is Jolt's reader. Where it reads a
   row otherwise than Clojure's, which the toolkit follows, the row is a gap
   of Jolt's, named in `doc/jolt-gaps.md`. Where Jolt's reader and the
   toolkit leave Clojure the same way, the row agrees there."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.parser.grammar :as clj-grammar]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.forms :as forms]
            #?@(:cljs [[cljs.tools.reader :as ctr]
                       [cljs.tools.reader.reader-types :as rt]
                       [cljs.reader :as cljs-reader]])))

;; ---------------------------------------------------------------------------
;; The table
;; ---------------------------------------------------------------------------

(def ^:private number-bases
  ["0" "1" "42" "-1" "+1" "007" "08" "0x1F" "0X1f" "-0x1F" "0xG" "2r101" "2R101" "36rZZ" "36RZZ"
   "16rff" "16Rff" "37r1" "1r0" "1N" "1M" "0x1FN" "1.5" "1e3" "1E3" "1e+3" "1e-3" "1.5M" "1.5e3M"
   "1/2" "-1/2" "+1/2" "1/0" "01/2" "1.0e" "1." ".5" "1e" "0x" "1/" "1.5N" "1/2N"])

(def ^:private numbers
  (distinct (for [b number-bases s ["" "N" "M"]] (str b s))))

(def ^:private terminators
  "What may follow a number: real terminators, and characters Clojure keeps
   inside the token."
  ["" " x" "," "(" ")" "[" "]" "{" "}" "\"" ";" "\\a" "^:m x" "`" "~" "@x"
   ":b" "!" "a" "#" "'" "%" "|" "." "/" "-" "+" "*" "?" "_" "&" "<" "=" "$"])

(def ^:private singles
  {:char    ["\\a" "\\A" "\\newline" "\\space" "\\tab" "\\backspace" "\\formfeed" "\\return"
             "\\u0041" "\\u00e9" "\\uZZZZ" "\\u004" "\\o101" "\\o400" "\\o8" "\\ab" "\\a-b" "\\("
             "\\)" "\\\\" "\\\"" "\\;" "\\," "\\ " "\\1" "\\12" "\\é" "\\newlinex" "\\x" "\\u"]
   :string  ["\"\"" "\"a\"" "\"\\n\"" "\"\\t\"" "\"\\r\"" "\"\\b\"" "\"\\f\"" "\"\\\"\"" "\"\\\\\""
             "\"\\u0041\"" "\"\\u004\"" "\"\\uZZZZ\"" "\"\\101\"" "\"\\1_\"" "\"\\u+123\"" "\"\\x\""
             "\"\\0\"" "\"\\377\"" "\"\\400\"" "\"a\nb\"" "\"\\a\""]
   :keyword [":a" ":a/b" ":a.b/c" ":a/1" ":1" ":a:b" ":a/b/c" ":/" ":a/" "::a:" ":" ":a#" ":a'"
             ":-" ":+1" ":.a" ":a."]
   :symbol  ["a" "a/b" "a.b" "a.b/c" "/" "a/" "/a" "a::b" ".a" "a." "ns/.m" "a'" "a#" "-" "+" "-a"
             "+a" "-1a" "a/b/c" "a//" "clojure.core//" "nil/a" "a:b" "a:" "%" "%1" "&" "_" "*a*"
             "a->b" "<a>" "a?" "a!" "a$b" "a|b" "é" "a/1" "true" "false" "nil" "truex"]
   :nsmap   ["#:a{:b 1}" "#:a.b{:c 1}" "#:a/b{:c 1}" "#:nil{:b 1}" "#:::a{:b 1}" "#:a{:_/b 1}"
             "#:a{b 1}" "#:a{:c/b 1}" "#:1{:b 1}" "#:a {:b 1}" "#:a,{:b 1}"]
   :tag     ["#inst \"2020-01-01\"" "#inst \"2020-01-01T00:00:00\"" "#inst \"2020-01-01T00:00:00Z\""
             "#inst \"2020-02-30\"" "#inst \"1\"" "#inst 0" "#inst \"2020-01-01T00:00:00.123+02:00\""
             "#uuid \"00000000-0000-0000-0000-000000000000\"" "#uuid \"x\"" "#nil 1" "#foo 1"
             "#foo/bar 1" "#_ 1" "## Inf" "##Inf" "##-Inf" "##NaN" "##Foo" "#<Object@1234> 1"]
   :regex   ["#\"a\"" "#\"(?i)a\"" "#\"\\d+\"" "#\"a\\\"b\"" "#\"[\""]
   ;; A line comment ends at \n or \r and nowhere else.
   :comment ["a ;c\nb" "a ;c\rb" "a ;c\r\nb" "a ;c\u2028b" "a ;c\u2029b" "a ;c\u0085b"]})

(def ^:private table
  (vec (concat (for [n numbers t terminators] {:token (str n t) :number n :term t})
               (for [[kind toks] singles t toks] {:token t :kind kind}))))

;; ---------------------------------------------------------------------------
;; Readers
;; ---------------------------------------------------------------------------

(defn- describe
  "A value with its type, recursively: `1` and `1N` differ, so do a list and
   a vector. A regex is compared by its source and flags."
  [v]
  (cond
    #?(:clj (instance? java.util.regex.Pattern v)
       :cljs (regexp? v))
    [:regex #?(:clj (str v) :cljs [(.-source v) (.-flags v)])]

    (and (number? v) #?(:clj (Double/isNaN (double v)) :cljs (js/isNaN v))) [:NaN (type v)]
    (seq? v)    [:seq (mapv describe v)]
    (vector? v) [:vector (mapv describe v)]
    (map? v)    [(type v) (into {} (map (fn [[k x]] [(describe k) (describe x)])) v)]
    (set? v)    [:set (into #{} (map describe) v)]
    #?@(:cljs [(inst? v) [:inst (.getTime v)]])
    :else [(type v) v]))

(defn- outcome [read-all]
  (try [:ok (describe (read-all))]
       (catch #?(:clj Throwable :cljs :default) _ [:error])))

(defn- wrap [s] (str "[" s "\n]"))

(defn- host [s]
  (outcome
    #?(:clj
       #(binding [*read-eval* false]
          (let [r (java.io.PushbackReader. (java.io.StringReader. (wrap s)))]
            (loop [acc []]
              (let [f (read {:read-cond :preserve :eof ::eof} r)]
                (if (= ::eof f) acc (recur (conj acc f)))))))
       :cljs
       #(binding [ctr/*data-readers* @cljs-reader/*tag-table*]
          (let [r (rt/string-push-back-reader (wrap s))]
            (loop [acc []]
              (let [f (ctr/read {:read-cond :preserve :eof ::eof} r)]
                (if (= ::eof f) acc (recur (conj acc f))))))))))

(defn- toolkit
  "The tooling reading: `clj->forms`, its notation wrappers removed."
  [s]
  (outcome #(forms/unwrap-raw (clj-parser/clj->forms (wrap s)))))

(defn- toolkit-eval
  "The reading `eval` gets: the reader in `:eval` mode, as the runner calls it."
  [s]
  (outcome #(:forms (-> {:source (wrap s) :opts {:grammar clj-grammar/grammar :mode :eval}}
                        stages/step-parse
                        stages/step-read))))

;; ---------------------------------------------------------------------------
;; Known-bad
;; ---------------------------------------------------------------------------

(def ^:private kept-in-token
  "Characters the host keeps inside a number token and the toolkit's number
   scanner does not: `1!` is one invalid token to the host, `1` and `!` to the
   toolkit (M14). ClojureScript's reader, like the toolkit, ends a number at
   `:`, so `1:b` agrees there."
  #?(:clj  #{":b" "!" "|" "*" "?" "&" "<" "=" "$"}
     :cljs #{"!" "|" "*" "?" "&" "<" "=" "$"}))

(def ^:private known-bad-singles
  (merge
    {"\\uZZZZ" :M14 "\\a-b" :M14                          ; char tokens end early
     ":a/1" :PARSE-9 "::a:" :PARSE-9                          ; invalid tokens accepted
     "#:a/b{:c 1}" :PARSE-9

     "## Inf" :PARSE-8                                        ; valid Clojure rejected
     "a ;c\u2028b" :H2 "a ;c\u2029b" :H2                      ; a comment ends at U+2028/2029
     ;; An octal escape followed by a character that is neither an octal
     ;; digit nor a delimiter is "Invalid digit" to both hosts, and accepted.
     "\"\\1_\"" :READ-12}
    #?(:clj
       {"\"\\u+123\"" :READ-12                         ; invalid string escapes accepted
        "a::b" :PARSE-9 "#:nil{:b 1}" :PARSE-9 "#:1{:b 1}" :PARSE-9}
       :cljs
       {"#:::a{:b 1}" :PARSE-9
        ;; Not findings: ClojureScript's reader differs from Clojure's here,
        ;; and the toolkit follows Clojure — it accepts `:a/b/c`, `a/b/c` and
        ;; `a/1`, rejects the out-of-range octal escape `\400`, and ends a
        ;; comment at a lone CR.
        ":a/b/c" :follows-clojure "a/b/c" :follows-clojure "a/1" :follows-clojure
        "\"\\400\"" :follows-clojure "a ;c\rb" :follows-clojure})))

(def ^:private known-bad-tooling
  "Rows only the tooling reading disagrees on. In eval mode each is an error,
   as on the host."
  {"#nil 1" :READ-13 "#<Object@1234> 1" :READ-13   ; invalid tags accepted
   ;; An invalid token accepted. Read for evaluation on the JVM its alias is
   ;; looked up, as the host looks it up, and there is none. (ClojureScript
   ;; has no namespace to look in: pinned in both modes there, below.)
   #?@(:clj ["#:::a{:b 1}" :PARSE-9])
   ;; By design: tooling forms keep a tag that has no reader as a
   ;; TaggedLiteral, so a printer can write it back. The host refuses it, and
   ;; so does eval mode (M22).
   "#foo 1" :tooling-keeps-an-unknown-tag "#foo/bar 1" :tooling-keeps-an-unknown-tag})

(defn- clojure-known-bad
  "The finding a row is known to disagree with Clojure under in `mode`, or
   nil."
  [{:keys [token number term]} mode reads-bare? host-number? toolkit-number?]
  (cond
    (and (= :tooling mode) (known-bad-tooling token)) (known-bad-tooling token)
    ;; Only where both sides read the bare token as a number: the split needs
    ;; a number to split off. (`.5` is a symbol to both.)
    (and number (host-number? number) (toolkit-number? mode number) (kept-in-token term)) :M14
    ;; ClojureScript: hex, octal, radix, N, M and ratio literals are read as
    ;; ClojureScript's reader reads them (G3-2, closed by decision D-8).
    ;;
    ;; Five the toolkit calls invalid, as Clojure does, where ClojureScript's
    ;; reader reads a number: a zero denominator, and a radix literal with a
    ;; digit its radix does not have (`2r101N`, `2r101a`; N is a digit in
    ;; radix 36, not a suffix), with `r` or `R`. Not findings.
    #?@(:cljs [(and (reads-bare? token)
                    (or (#{"1/0" "2r101N" "2r101M" "16rffN" "16rffM"
                           "2R101N" "2R101M" "16RffN" "16RffM"} number)
                        (#{"2r101a" "2R101a"} token)))
               :follows-clojure])
    :else (known-bad-singles token)))

#?(:jolt
   (defn- jolt-gap
     "The gap of Jolt's reader a row shows, in `doc/jolt-gaps.md`, or nil."
     [{:keys [token number term]} mode toolkit-number?]
     (cond
       ;; `#` after the digits is one more digit, R4RS's placeholder: `1#` is 10.0.
       (and (= "#" term)
            (#{"0" "1" "42" "-1" "+1" "007" "08" "0x1F" "0X1f" "-0x1F" "1.5" "1."} number))
       :JR-1
       ;; A number followed by `%` is refused.
       (and (= "%" term) (toolkit-number? mode number)) :JR-2
       ;; A hex integer followed by `.` is a double.
       (and (= "." term) (#{"0x1F" "0X1f" "-0x1F"} number)) :JR-3
       ;; `N` after a radix integer or a leading-zero decimal is a suffix:
       ;; `08N` is 8, `36rZZN` is 1295. Where the number stands alone.
       (and (#{"08N" "2r101N" "2R101N" "16rffN" "16RffN" "36rZZN" "36RZZN"} number)
            (#{"" " x" "," ";" "@x" "\\a" "^:m x"} term))
       :JR-4
       ;; A character token ends early.
       (= "\\12" token) :JR-5
       ;; An unknown tag, and `nil` as a tag, are kept as a tagged literal.
       (and (= :eval mode) (#{"#nil 1" "#foo 1" "#foo/bar 1"} token)) :JR-6
       ;; `default-data-readers` takes what Jolt's reader refuses.
       (#{"#inst \"2020-02-30\"" "#uuid \"x\""} token) :JH-3)))

#?(:jolt
   (defn- jolt-shares?
     "A row on which the toolkit leaves Clojure as Jolt's reader does: a
      finding of the toolkit's (above) and a gap of Jolt's."
     [{:keys [token]} mode]
     (or (#{":a/1" "\\a-b"} token)                                  ; JR-7, JR-5
         (and (= :tooling mode) (#{"#nil 1" "#foo 1" "#foo/bar 1"} token)))))  ; JR-6

(defn- known-bad
  "The finding or gap a row is known to disagree under in `mode`, or nil."
  [row mode reads-bare? host-number? toolkit-number?]
  #?(:jolt (when-not (jolt-shares? row mode)
             (or (jolt-gap row mode toolkit-number?)
                 (clojure-known-bad row mode reads-bare? host-number? toolkit-number?)))
     :default (clojure-known-bad row mode reads-bare? host-number? toolkit-number?)))

;; ---------------------------------------------------------------------------
;; The gate
;; ---------------------------------------------------------------------------

(deftest the-toolkit-reads-every-token-as-the-host-does
  (let [reads-bare? (memoize #(= :ok (first (host %))))
        ;; [:ok [:vector [[:vector [[type value]]]]]] — the forms read, of
        ;; which the only one is the row's `[…]` wrapper, holding one number.
        one-number? (fn [[status [_ forms]]]
                      (let [[[_ items]] forms]
                        (and (= :ok status) (= 1 (count forms)) (= 1 (count items))
                             (number? (second (first items))))))
        host-number? (memoize #(one-number? (host %)))
        ;; One number TOKEN, in the mode the row is read in. On ClojureScript
        ;; a tooling form holds `1N` with no value, and the token still ends
        ;; where a number's does; read for evaluation it is refused, and
        ;; there is nothing to split.
        toolkit-number? (memoize
                          (fn [mode s]
                            (if (= :eval mode)
                              (one-number? (toolkit-eval s))
                              (let [fs (try (clj-parser/clj->forms s)
                                            (catch #?(:clj Throwable :cljs :default) _ nil))
                                    v (first fs)
                                    v (if (forms/raw? v) (:value v) v)]
                                (and (= 1 (count fs)) (number? v))))))
        rows (for [row table
                   :let [h (host (:token row))]
                   [mode read] [[:tooling toolkit] [:eval toolkit-eval]]
                   :let [t (read (:token row))]]
               (assoc row :mode mode :agree? (= h t) :host h :toolkit t
                      :known-bad (known-bad row mode reads-bare? host-number? toolkit-number?)))
        unexpected (filter #(and (not (:agree? %)) (not (:known-bad %))) rows)
        fixed (filter #(and (:agree? %) (:known-bad %)) rows)]
    (testing "the table is the whole table, in both modes"
      (is (< 8000 (count rows))))
    (testing "every disagreement is a known finding"
      (doseq [{:keys [token mode host toolkit]} unexpected]
        (is false (str mode " " (pr-str token) "\n  host:    " (pr-str host)
                       "\n  toolkit: " (pr-str toolkit)))))
    (testing "every known-bad row still disagrees — delete the rule a fix closes"
      (doseq [{:keys [token mode known-bad]} fixed]
        (is false (str mode " " (pr-str token) " — " known-bad " now agrees with the host"))))))
