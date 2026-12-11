(ns jolt-lang.api-test
  "The Jolt guest (doc/jolt-plan-2026-12-11.md, J7): Jolt's documented
   reader additions read, written back as they were written, and converted
   to Clojure.

   The tables were measured on Jolt v0.8.34. When the Jolt tier runs them,
   each row is also read by Jolt's own reader, the oracle. A row where the
   guest reads otherwise names the gap in doc/jolt-gaps.md, and fails when
   Jolt starts to read as the guest does."
  (:require [clojure.test :refer [deftest is testing]]
            [jolt-lang.api :as j]
            [jolt-lang.formatter.flat :as flat]
            [jolt-lang.grammar :as grammar]
            #?(:clj [meme.registry :as registry])))

(defn- failure
  "The message `f` throws, or nil.

   Not `(try (f) nil (catch …))`: ClojureScript 1.12 types a `try` by its
   body alone, so it takes that for nil, and folds `(str (failure …))` to
   \"\" at compile time."
  [f]
  (let [r (try (f) ::returned
               (catch #?(:clj Exception :cljs :default) e (or (ex-message e) "error")))]
    (when-not (= ::returned r) r)))

(defn- eval-read [s] (j/jolt->forms s {:mode :eval}))

#?(:jolt
   (defn- jolt-read
     "Jolt's own reading of `s`: the form, or :invalid."
     [s]
     (try (read-string s) (catch Exception _ :invalid))))

;; ---------------------------------------------------------------------------
;; Digit separators
;; ---------------------------------------------------------------------------

(def ^:private numbers
  "[spelling value gap]: the value, or :invalid; the gap where Jolt reads
   it otherwise. On ClojureScript a value is what its reader gives the
   same literal without separators."
  [["1_000_000" 1000000] ["0xFF_FF" 65535] ["0_52" 42] ["36rR_Z" 1007]
   ["1_0.5_5" 10.55] ["1_0e1_0" 1.0E11] ["3_000N" #?(:clj 3000N :cljs 3000)] ["5_______2" 52]
   ["-1_0" -10] ["+1_0" 10] ["1/2_0" #?(:clj 1/20 :cljs 0.05)] ["1_0/2" 5] ["0xE_1" 225]
   ["0x1_e" 30] ["1E1_0" 1.0E10] ["1_0M" #?(:clj 10M :cljs 10)] ["1_0.0M" #?(:clj 10.0M :cljs 10)] ["2r1_0" 2]
   ["1_0r10" 10] ["0_0" 0] ["00_7" 7] ["1__0" 10]
   ["1_" :invalid] ["0x_52" :invalid] ["1e_5" :invalid] ["1_/2" :invalid]
   ["1.5_M" :invalid] ["1_.5" :invalid] ["1._5" :invalid] ["0xFF_N" :invalid]
   ["2_r10" :invalid] ["2r_10" :invalid] ["08_9" :invalid] ["1e1_" :invalid]
   ["1_2N_" :invalid] ["1_0a" :invalid] ["1_a" :invalid] ["0xG_1" :invalid]
   ;; The CHANGELOG's rule: never against the `0x` marker. Jolt reads 82.
   ["0_x52" :invalid "JX-2"]
   ;; `N` is a digit in radix 36, as in Clojure. Jolt takes it for a
   ;; suffix, here as without a separator.
   ["36rZ_N" 1283 "JR-4"]
   ;; A radix's base is one or two decimal digits, as in Clojure. Jolt
   ;; reads any number there: 10, 0 and 10.
   ["010r1_0" :invalid "JR-20"] ["1_0e0r0" :invalid "JR-20"] ["01_e1r0" :invalid "JR-20"]])

(deftest digit-separators
  (doseq [[s v gap] numbers]
    (testing s
      (if (= :invalid v)
        (is (re-find #"Invalid number" (str (failure #(eval-read s)))))
        (do (is (= [v] (eval-read s)))
            (testing "tooling forms keep the spelling"
              (is (= s (:raw (first (j/jolt->forms s))))))))
      #?(:jolt (if gap
                 (is (not= v (jolt-read s)) (str gap " is closed: delete the row's gap"))
                 (is (= v (jolt-read s)) "Jolt's reader"))))))

(deftest a-leading-underscore-is-a-symbol
  (is (= '[_1 -_1] (eval-read "_1 -_1"))))

;; ---------------------------------------------------------------------------
;; #$ interpolation
;; ---------------------------------------------------------------------------

(def ^:private interpolations
  "[source form]: what `#$` reads as, `:invalid` for a read error."
  [["#$\"a ~{x}\"" '(clojure.core/str "a " x)]
   ["#$ \"a ~{x}\"" '(clojure.core/str "a " x)]
   ["#$;c\n\"a\"" "a"]
   ["#$#_x\"a\"" "a"]
   ["#$\"plain\"" "plain"]
   ["#$\"\"" ""]
   ["#$\"~x ~~ ~{x}~{y}\"" '(clojure.core/str "~x ~~ " x y)]
   ["#$\"~{ x }\"" '(clojure.core/str x)]
   ["#$\"~(f x) ~( g)\"" '(clojure.core/str (f x) " " (g))]
   ["#$\"~{(f \\\"}\\\")}\"" '(clojure.core/str (f "}"))]
   ["#$\"a ~{x} b ~(inc x) c\"" '(clojure.core/str "a " x " b " (inc x) " c")]
   ["#$\"~{{:a 1}}\"" '(clojure.core/str {:a 1})]
   ["#$\"~{#_a b}\"" '(clojure.core/str b)]
   ["#$\"\\u0041~{x}\\n\"" '(clojure.core/str "A" x "\n")]
   ["#$\"~{x}}\"" '(clojure.core/str x "}")]
   ["#$\"~{:k}\"" '(clojure.core/str :k)]
   ["#$\"~{1_000}\"" '(clojure.core/str 1000)]
   ["#$\"~{#$\\\"~{y}\\\"}\"" '(clojure.core/str (clojure.core/str y))]
   ["#$\"~{x}~\"" '(clojure.core/str x "~")]
   ["#$\"~{x};c\"" '(clojure.core/str x ";c")]
   ["#$\"~{x ;c\n}\"" '(clojure.core/str x)]
   ["#$\"~(f)~(g)\"" '(clojure.core/str (f) (g))]
   ["#$\"~{x}~{y}z\"" '(clojure.core/str x y "z")]
   ["#$ #$\"x\"" "x"]
   ["#$foo" :invalid]
   ["#$[1]" :invalid]
   ["#$" :invalid]
   ["#$\"~{x\"" :invalid]
   ["#$\"~{}\"" :invalid]
   ["#$\"~{#_a}\"" :invalid]
   ["#$\"~{1 2}\"" :invalid]
   ["#$\"~{x #_y}\"" :invalid]
   ["#$\"~{x} ~{y\"" :invalid]
   ["#$\"~(\"" :invalid]
   ["#$\"~{(f x}\"" :invalid]
   ["#$ #$\"~{y}\"" :invalid]])

(deftest interpolation-reads-as-jolt-reads-it
  (doseq [[s form] interpolations]
    (testing (pr-str s)
      (if (= :invalid form)
        (do (is (failure #(eval-read s)))
            (testing "in tooling too: Jolt reads `#$` as it reads the file"
              (is (failure #(j/jolt->forms s)))))
        (is (= [form] (eval-read s))))
      #?(:jolt (is (= form (jolt-read s)) "Jolt's reader")))))

(deftest a-discarded-interpolation-is-read
  ;; `#_` reads its form, as Clojure's reader does: Jolt's `#$` runs there.
  (is (= '[y] (eval-read "#_#$\"~{x}\" y")))
  (is (failure #(eval-read "#_#$\"~{x\" y")))
  (testing "and converts"
    (is (= "#_(clojure.core/str 1000)\ny" (j/jolt->clj "#_#$\"~{1_000}\"\ny")))))

(deftest interpolation-has-no-positions
  ;; As on Jolt: neither the `str` call nor a form in it has a position.
  (let [[call] (eval-read "\n\n  #$\"ab ~(f x)\"")]
    (is (nil? (meta call)))
    (is (nil? (meta (second call))))))

(deftest an-interpolation-error-is-at-the-hash
  (is (re-find #"unterminated ~\{…\}.*\(line 2, col 3\)" (failure #(eval-read "\n  #$\"~{x\""))))
  (testing "a form's own error too"
    (is (re-find #"\(line 2, col 3\)$" (str (failure #(eval-read "\n  #$\"~{(f x}\"")))))
    (is (re-find #"in an interpolated string \(line 2, col 3\)$"
                 (str (failure #(eval-read "\n  #$\"~{1_}\""))))))
  (testing "an error the form's reading raises, as Jolt's reader raises it"
    ;; Lowering refuses a duplicate key. The pieces were lowered only after
    ;; their positions were taken, so in eval forms the error had none, and
    ;; tooling, which lowers the `#$` unexpanded, never raised it.
    (let [src "\n  #$\"~{{:a 1 :a 2}}\""]
      (doseq [[what f] [["tooling forms" #(j/jolt->forms src)]
                        ["eval forms" #(eval-read src)]
                        ["format" #(j/format-jolt src)]
                        ["conversion to Clojure" #(j/jolt->clj src)]]]
        (is (= "Duplicate key: :a, in an interpolated string (line 2, col 3)" (failure f)) what)))
    (testing "and in the same mode only: tooling forms keep an alias unresolved"
      (is (some? (j/jolt->forms "#$\"~{::a/b}\""))))
    (testing "and eval forms refuse it where they refuse it alone, at the `#$`"
      ;; Where the host resolves `::kw` as it reads (not ClojureScript,
      ;; which defers it to run time, in a `#$` or not).
      (let [alone (failure #(eval-read "::a/b"))
            inside (failure #(eval-read "#$\"~{::a/b}\""))]
        (is (= (some? alone) (some? inside)))
        (when inside (is (re-find #"\(line 1, col 1\)$" inside))))))
  (testing "a `#$` in a `#$` names the string once, at the outer `#$`"
    (is (= "unterminated ~{…} in an interpolated string: ~{x (line 2, col 3)"
           (failure #(eval-read "\n  #$\"~{#$\\\"~{x\\\"}\""))))))

(deftest interpolation-in-tooling-forms-is-as-written
  (let [[t] (j/jolt->forms "#$\"a ~{x}\"")]
    (is (= ['$ "a ~{x}"] [(:tag t) (:form t)]))))

;; ---------------------------------------------------------------------------
;; User dispatch macros
;; ---------------------------------------------------------------------------

(deftest a-declared-default-macro-reads-before-a-form
  (let [forms (j/jolt->forms "#%foo [1]" {:dispatch-macros {\% :default}})]
    (is (= '[[% foo] [1]] (mapv #(if (vector? %) % [(:tag %) (:form %)]) forms))))
  (testing "undeclared, `#%` is read as Clojure reads it: a tag, which ends the symbol"
    (let [[t] (j/jolt->forms "#%foo [1]")]
      (is (= '[%foo [1]] [(:tag t) (:form t)]))))
  (testing "in eval forms, only its function knows what it reads as"
    (is (re-find #"No reader function for tag %"
                 (str (failure #(j/jolt->forms "#%[1]" {:mode :eval :dispatch-macros {\% :default}})))))))

(deftest a-raw-macro-is-refused
  (is (re-find #"#~ is a raw reader macro"
               (str (failure #(j/jolt->forms "#~f(x)" {:dispatch-macros {\~ :raw}})))))
  (testing "`#$` can be declared over, as Jolt lets it be registered over"
    (is (failure #(j/jolt->forms "#$\"x\"" {:dispatch-macros {\$ :raw}})))))

(deftest a-declaration-jolt-would-refuse-is-refused
  (is (re-find #"no dispatch macro on" (str (failure #(j/jolt->forms "1" {:dispatch-macros {\a :default}})))))
  (is (re-find #"no dispatch macro on" (str (failure #(j/jolt->forms "1" {:dispatch-macros {\( :default}})))))
  (is (re-find #":default or :raw" (str (failure #(j/jolt->forms "1" {:dispatch-macros {\% :later}}))))))

;; ---------------------------------------------------------------------------
;; Formatting: as written
;; ---------------------------------------------------------------------------

(deftest format-keeps-what-is-jolts
  (doseq [s ["(def n 1_000_000)" "0xFF_FF" "#$\"a ~{x} b ~(inc x)\"" "#$ #$\"x\""
             "#inst \"2020\"" "#%[1]" "[#$\"x\" 1_0]" ";; c\n#$\"~{x}\""]]
    (is (= s (j/format-jolt s)) (pr-str s)))
  (testing "a dispatch character keeps a space before a symbol, so it reads back"
    (is (= "#% foo" (j/format-jolt "#%foo" {:dispatch-macros {\% :default}})))))

(def ^:private tagged-forms
  "What can follow `#<char>`, one of each kind of start: a delimiter, a
   symbol character (`#{`, `#(`, `#'`), a prefix, and trivia, which the
   formatter writes in front of the form."
  ["[1]" "{:a 1}" "#{1}" "\"s\"" "(f)" "x" "1" ":k" "\\c" "^:m [1]" "'[1]"
   "@x" "#(f)" "#:a{:b 1}" "#'v" "#inst \"2020\"" "`x" "#_x [1]" "#!c\n[1]"
   ";c\n[1]" "#_x #{1}"])

(defn- outcome [s opts]
  (let [r (try [:forms (j/jolt->forms s opts)]
               (catch #?(:clj Exception :cljs :default) _ ::unreadable))]
    r))

(deftest format-reads-back-after-a-dispatch-character
  ;; A tag of one dispatch character, declared or not, before every kind of
  ;; form, with and without a space. Whatever reads, its format reads the
  ;; same, and formats to itself. The formatter once wrote `#% #{1}` as
  ;; `#%#{1}`, a tag `%#` (`#` is a symbol character), and glued a `#_` or
  ;; `#!` in front of the form onto the tag, `#%#_x [1]`.
  (doseq [c (sort grammar/dispatch-chars)
          declared [nil {c :default}]
          :let [opts {:dispatch-macros declared}]
          form tagged-forms
          sep ["" " "]
          :let [src (str "#" c sep form)
                before (outcome src opts)]
          :when (not= ::unreadable before)
          :let [out (j/format-jolt src opts)]]
    (is (= before (outcome out opts)) (str (pr-str src) " formats to " (pr-str out)))
    (is (= out (j/format-jolt out opts)) (str (pr-str src) ": format is a fixed point"))
    (testing "and from forms, with no source to keep"
      (let [[_ forms] before
            out (flat/format-forms forms)]
        (is (= before (outcome out opts)) (str (pr-str src) " forms print as " (pr-str out)))))))

;; ---------------------------------------------------------------------------
;; Converting to Clojure
;; ---------------------------------------------------------------------------

(deftest jolt->clj-writes-clojure
  (is (= "(def n 1000)\n\n(clojure.core/str \"n=\" n)"
         (j/jolt->clj "(def n 1_000) #$\"n=~{n}\"")))
  (is (= "0xFFFF" (j/jolt->clj "0xFF_FF")) "the notation, without separators")
  (is (= "\"plain\"" (j/jolt->clj "#$\"plain\"")))
  (testing "comments in front of a `#$` stay in front of what it reads as"
    (is (= ";; c\n(clojure.core/str x)" (j/jolt->clj ";; c\n#$\"~{x}\""))))
  (testing "a declared macro has no Clojure: refused"
    (is (re-find #"#% is a Jolt reader macro"
                 (str (failure #(j/jolt->clj "#%[1]" {:dispatch-macros {\% :default}})))))))

(def ^:private reader-conditionals
  "A `.jolt` file is read for Jolt, whatever host reads it: `#{:jolt :clj}`
   by Clojure's positional rule. Measured on Jolt v0.8.34."
  [["#?(:jolt 1 :clj 2)" 1]
   ["#?(:clj 1 :jolt 2)" 1]
   ["#?(:cljs 1 :default 2)" 2]
   ["#?(:bb 1 :default 2)" 2]
   ["[#?@(:clj [1 2] :jolt [3])]" [1 2]]])

(deftest a-reader-conditional-is-read-for-jolt
  ;; It was read for the host the tool ran on: `#?(:jolt 1 :clj 2)` read 2
  ;; on the JVM, and `#?(:bb 1 :default 2)` read 1 under Babashka.
  (doseq [[s v] reader-conditionals]
    (is (= [v] (j/jolt->forms s {:mode :eval :read-cond :allow})) s)
    (is (= v (first (j/read-jolt s 0 {:mode :eval :read-cond :allow}))) s)
    #?(:jolt (is (= v (read-string {:read-cond :allow} s)) "Jolt's reader")))
  (testing "`:features` names others"
    (is (= [2] (j/jolt->forms "#?(:jolt 1 :clj 2)" {:mode :eval :read-cond :allow :features #{:clj}})))))

;; ---------------------------------------------------------------------------
;; One form at a time (J3)
;; ---------------------------------------------------------------------------

(deftest read-jolt-reads-one-form
  (is (= ['(clojure.core/str x) 8] (j/read-jolt "#$\"~{x}\" 1_0" 0 {:mode :eval})))
  (is (= [10 12] (j/read-jolt "#$\"~{x}\" 1_0" 8 {:mode :eval})))
  (is (nil? (j/read-jolt "#$\"~{x}\" ;c" 8)))
  (doseq [s ["" "1_0 #$\"a ~{b}\" c" "#_#$\"x\" y" "#$\"~{x}\"#$\"y\""]
          opts [nil {:mode :eval}]]
    (is (= (j/jolt->forms s opts)
           (loop [pos 0 acc []]
             (if-let [[form end] (j/read-jolt s pos opts)]
               (recur end (conj acc form))
               acc)))
        (str (pr-str s) " " opts))))

;; ---------------------------------------------------------------------------
;; Registration: tooling only
;; ---------------------------------------------------------------------------

#?(:clj
   (deftest registered-for-tooling-only
     (is (= :jolt (first (registry/resolve-by-extension "app/core.jolt"))))
     (testing "no :run, so the loader never looks for a .jolt file"
       (is (not-any? #(= ".jolt" (first %)) (registry/registered-extensions))))))
