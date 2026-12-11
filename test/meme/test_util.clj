(ns meme.test-util
  "Shared test utilities for meme-clj test suite.
   Extracts helpers that were duplicated across dogfood, vendor roundtrip,
   and benchmark tests."
  (:require [m1clj-lang.api :as lang]
            [m1clj-lang.formatter.flat :as fmt-flat]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.expander :as expander]
            [meme.tools.clj.run :as clj-run]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [meme.tools.host :as host]))

;; ---------------------------------------------------------------------------
;; Clojure reader — read all forms from a .clj/.cljc file
;; ---------------------------------------------------------------------------

(defn read-clj-forms
  "Read all Clojure forms from a .clj/.cljc file using Clojure's reader.
   Returns vector of {:form f} or {:read-error msg}."
  [path]
  (binding [*read-eval* false]
    (let [rdr (java.io.PushbackReader. (io/reader path))]
      (loop [forms []]
        (let [result (try {:form (read {:read-cond :preserve :eof ::eof} rdr)}
                          (catch Exception e {:read-error (.getMessage e)}))]
          (cond
            (:read-error result) (conj forms result)
            (= (:form result) ::eof) forms
            :else (recur (conj forms result))))))))

;; ---------------------------------------------------------------------------
;; Form naming — extract a readable name for error messages
;; ---------------------------------------------------------------------------

(defn form-name
  "Extract a readable name for a form (for failure messages). Always
   returns a non-empty string so failures are actionable: top-level
   def-likes get their declared name, other seqs show the head, and
   non-seq forms (bare symbols, literals, reader-conditional records)
   render as a truncated `pr-str`."
  [form]
  (cond
    (seq? form)
    (let [head (first form)]
      (cond
        (#{'defn 'defn- 'def 'defmacro 'defmulti 'defmethod
           'defprotocol 'defrecord 'deftype} head)
        (str head " " (second form))
        (= 'ns head) (str "ns " (second form))
        :else (str head "...")))
    :else
    (let [s (pr-str form)]
      (if (> (count s) 60) (str (subs s 0 57) "...") s))))

;; ---------------------------------------------------------------------------
;; Per-form roundtrip
;; ---------------------------------------------------------------------------

(defn try-roundtrip-form
  "Try to roundtrip a single form. Returns {:ok form}, {:refused msg} or
   {:error msg}. m1clj->forms preserves ReaderConditional records by default.

   `:refused` is a third bucket, and the distinction is the point. RC4 makes
   the printer throw `:m1clj/unrepresentable-head` rather than emit text
   whose documented reading is a different form: a call head written
   `^meta f`, `` `f `` or `#tag f` has no sound spelling in an M-expression
   surface, where a prefix binds to the next complete form INCLUDING its
   call suffix. Folding that into `:error` would leave the gate unable to
   tell \"we corrupted this form\" from \"we declined to corrupt it\", and the
   corruption is the thing the gate exists to catch."
  [form]
  (try
    (let [meme-text (fmt-flat/format-form form)
          forms2 (lang/m1clj->forms meme-text)]
      {:ok (if (= 1 (count forms2)) (first forms2) forms2)})
    (catch Exception e
      (if (= :m1clj/unrepresentable-head (:type (ex-data e)))
        {:refused (.getMessage e)}
        {:error (.getMessage e)}))))

(defn roundtrip-file-forms
  "Roundtrip every form in a file individually.
   Returns {:path p :total n :succeeded [...] :failed [...] :refused [...]
   :read-errors [...]}. The :path key is the stringified path (nil if not
   provided). See `try-roundtrip-form` for why `:refused` is its own bucket."
  ([path] (roundtrip-file-forms path nil))
  ([path opts]
   (let [read-results (read-clj-forms path)
         read-errors (filterv :read-error read-results)
         forms (mapv :form (filterv :form read-results))
         results (mapv (fn [form]
                         (merge (try-roundtrip-form form)
                                {:name (form-name form)}))
                       forms)]
     (cond-> {:total (+ (count results) (count read-errors))
              :succeeded (filterv :ok results)
              :failed (filterv :error results)
              :refused (filterv :refused results)
              :read-errors read-errors}
       (:include-path opts) (assoc :path (str path))))))

;; ---------------------------------------------------------------------------
;; Native-parser cross-check — the native parser is compared against
;; clojure.core/read-string on every vendor file. Two-tier gate:
;;
;;   1. CRASH: if the native parser throws on input read-string accepts,
;;      that is a regression — fail loud.
;;
;;   2. PARITY: post-expansion (syntax-quote + auto-resolve resolved on
;;      both sides), the form vectors should be `=` modulo a small set of
;;      cosmetic normalisations. Real-world syntactic divergences (a
;;      mis-tokenised number, a dropped form, a wrong dispatch case)
;;      surface here.
;;
;; Cosmetic normalisations applied (see `normalize-form`):
;;   • `pN__M#`            → `<arg-N>`       (#() arg names — read-string)
;;   • `%N`                → `<arg-N>`       (#() arg names — native)
;;   • `prefix__N__auto__` → `prefix__<g>__auto__`  (auto-gensyms in `~)
;;   • #regex Pattern      → `"#regex \"...\""` string  (Pattern equality
;;                                                      checks identity)
;;
;; Files where read-string itself errors (auto-resolve keywords without
;; ns context, record literals needing *read-eval*) are reported but
;; not counted against the gate.
;; ---------------------------------------------------------------------------

(def ^:private gensym-arg-rs-pattern
  ;; read-string emits #() args as p<N>__<gensym-id>(#).
  ;; Inside syntax-quote, the trailing # triggers auto-gensym, layering
  ;; another gensym suffix and __auto__ on top: p<N>__<id>__<id2>__auto__.
  ;; Both shapes collapse to <arg-N>.
  #"p(\d+)__\d+(?:__\d+)?(?:#|__auto__)?")

(def ^:private gensym-arg-native-pattern
  ;; Native lowering emits #() args as %<N>.
  #"%(\d+)")

(def ^:private rest-arg-rs-pattern
  ;; read-string emits #()'s rest-arg `%&` as `rest__<id>#` OUTSIDE a
  ;; syntax-quote. Inside one the trailing `#` triggers auto-gensym and the
  ;; symbol becomes `rest__<id>__<id2>__auto__`, which the auto-gensym pattern
  ;; below handles instead — deliberately, because collapsing that shape here
  ;; would also swallow a user-written auto-gensym `rest#`, and specter has
  ;; one. Measured: broadening this pattern breaks `vendor-parity-specter`.
  #"rest__\d+#")

(def ^:private auto-gensym-pattern
  ;; Auto-gensym inside `: prefix__<gensym-id>__auto__.
  ;; Native passes through `(gensym)` which prepends G__, so the prefix
  ;; may carry a trailing __G that read-string never emits — strip it
  ;; into the same placeholder.
  ;;
  ;; The optional SECOND id level is `#()`'s rest-arg inside a syntax-quote.
  ;; read-string lowers `%&` to `rest__<id>#`, whose trailing `#` then
  ;; auto-gensyms into `rest__<id>__<id2>__auto__`; the native lowering
  ;; gensyms the parameter directly (F6 — it has to, or the form will not
  ;; compile) and produces one level. Without this the two sides normalise to
  ;; `rest__<id>__<g>__auto__` and `rest__<g>__auto__` and never compare equal.
  ;; `gensym-arg-rs-pattern` above carries the same `(?:__\d+)?` for the same
  ;; reason, and is matched first, so `pN` names are unaffected.
  #"(.+?)(?:__G)?__\d+(?:__\d+)?__auto__")

(defn- normalize-symbol [sym]
  (let [n (name sym)]
    (cond
      ;; Inside a syntax-quote Jolt's `#()` parameter has no position in its
      ;; name, the rest parameter included: `p__5__1__auto__` (JR-15). There
      ;; the position is not compared.
      (and (= :jolt host/id) (re-matches #"(?:p\d*|rest)__\d+(?:__\d+)?__auto__" n))
      'p__<g>__auto__

      ;; #()'s rest-arg: native emits `%&`, read-string emits `rest__<id>#`.
      (or (= sym '%&) (re-matches rest-arg-rs-pattern n))
      '<rest>

      (re-matches gensym-arg-rs-pattern n)
      (let [[_ idx] (re-matches gensym-arg-rs-pattern n)]
        (symbol (str "<arg-" idx ">")))

      (re-matches gensym-arg-native-pattern n)
      (let [[_ idx] (re-matches gensym-arg-native-pattern n)]
        (symbol (str "<arg-" idx ">")))

      (re-matches auto-gensym-pattern n)
      (let [[_ base] (re-matches auto-gensym-pattern n)]
        (symbol (str base "__<g>__auto__")))

      :else sym)))

(defn- jolt-anon-fn?
  "`(fn* [p__1# & p__2#] …)`: an anonymous function as Jolt's reader writes
   it, its parameters named `p__N#` with no position, the rest parameter
   too (doc/jolt-gaps.md, JR-15). Clojure writes `p1__N#` and `rest__N#`."
  [form]
  (and (= :jolt host/id) (seq? form) (= 'fn* (first form))
       (vector? (second form)) (seq (second form))
       (every? #(and (symbol? %) (or (= '& %) (re-matches #"p__\d+#" (name %))))
               (second form))))

(defn- rename-jolt-anon-fn
  "The parameters of a `jolt-anon-fn?` renamed by their place, as
   `normalize-symbol` names Clojure's."
  [[_ params :as form]]
  (let [fixed (take-while #(not= '& %) params)
        rest-param (second (drop-while #(not= '& %) params))]
    (walk/postwalk-replace
      (cond-> (zipmap fixed (map #(symbol (str "<arg-" % ">")) (iterate inc 1)))
        rest-param (assoc rest-param '<rest>))
      form)))

(defn normalize-form
  "Recursively normalise away surface differences between read-string
  and the native parser. See namespace comment above for the rules.

  Public so the fuzz cross-check property target (`fuzz/meme/fuzz/roundtrip.clj`)
  can reuse the same normalisation rules as `vendor_cross_check_test`."
  [form]
  (cond
    (symbol? form) (normalize-symbol form)

    (jolt-anon-fn? form) (normalize-form (rename-jolt-anon-fn form))

    ;; Jolt's syntax-quote leaves `true`, `false` and `nil` bare, where
    ;; Clojure quotes them (JR-16), and drops a symbol's metadata, where
    ;; Clojure writes `(with-meta (quote s) …)` (JR-17). Both sides are taken
    ;; to Jolt's spelling.
    (and (= :jolt host/id) (seq? form) (= 'quote (first form))
         (contains? #{true false nil} (second form)) (= 2 (count form)))
    (second form)

    (and (= :jolt host/id) (seq? form) (= 'clojure.core/with-meta (first form))
         (= 3 (count form)) (seq? (second form)) (= 'quote (first (second form)))
         (symbol? (second (second form))))
    (normalize-form (second form))

    ;; IEEE 754 NaN is never `=` to itself; collapse to a sentinel.
    ;; Without this, ##NaN inputs always diverge between read-string and
    ;; the native parser even though both produce a (`Double/isNaN`) value.
    (and (number? form) (Double/isNaN (double form))) ::NaN

    ;; java.util.regex.Pattern equality is identity; collapse to a
    ;; pattern-string token instead.
    (instance? java.util.regex.Pattern form)
    (str "#regex \"" (.pattern ^java.util.regex.Pattern form) "\"")

    ;; Through its keys, which every host's has, not its fields.
    (reader-conditional? form)
    (reader-conditional (normalize-form (:form form)) (:splicing? form))

    ;; Into a tagged literal too: a regex inside one made two equal literals
    ;; unequal (the fuzz cross-check, on `#t #"a"`).
    (tagged-literal? form)
    (tagged-literal (:tag form) (normalize-form (:form form)))

    ;; Records other than ReaderConditional: leave intact (the type tag
    ;; is the semantic identity).
    (record? form) form

    (map? form)
    (into (empty form)
          (map (fn [[k v]] [(normalize-form k) (normalize-form v)]))
          form)

    (set? form) (into (empty form) (map normalize-form) form)
    (vector? form) (mapv normalize-form form)
    (seq? form) (apply list (map normalize-form form))
    :else form))

(defn cross-check-resolve-keyword
  "Mimic clojure.core/read-string's auto-resolve-keyword behaviour with
  *ns* defaulting to user. Plain ::foo → :user/foo. ::alias/foo keeps
  the alias as-is (we don't know read-string's ns aliases here).

  Public — the fuzz cross-check property target consumes this."
  [raw]
  (let [body (subs raw 2)
        slash (str/index-of body "/")]
    (if slash
      (keyword (subs body 0 slash) (subs body (inc slash)))
      (keyword "user" body))))

(defn cross-check-file
  "Compare a file's parse output via clojure.core/read-string and the
   native parser. Returns a status map with one of:

     :ok                       — both parsers produced equal forms (post-
                                  normalisation)
     :native-crash             — native threw on input read-string accepted
     :diverged                 — both parsed cleanly but normalised forms
                                 differ (semantic divergence — bug or
                                 missing feature)
     :expander-error           — expander threw while expanding native
                                 output (known expander limitation)
     :read-string-incomplete   — read-string couldn't read every form
                                 (auto-resolve keyword without ns context,
                                 record literal needing *read-eval*).
                                 Not counted against the parity gate.

   Status maps for divergent / crashed cases include `:first-divergence`
   or `:native-error` for diagnostics."
  [path]
  (let [read-results (read-clj-forms path)
        had-rs-error? (boolean (some :read-error read-results))]
    (cond
      had-rs-error?
      {:status :read-string-incomplete
       :read-error (first (keep :read-error read-results))}

      :else
      (let [native-raw (try
                        (clj-parser/clj->forms
                          (slurp path)
                          {:resolve-keyword cross-check-resolve-keyword})
                        (catch Exception e {:error (.getMessage e)}))
            crashed? (and (map? native-raw) (:error native-raw))]
        (cond
          crashed?
          {:status :native-crash :native-error (:error native-raw)}

          :else
          (let [expanded (try
                           (binding [*ns* (the-ns 'user)]
                             (expander/expand-forms
                               native-raw
                               {:resolve-symbol clj-run/default-resolve-symbol}))
                           (catch Exception e {:error (.getMessage e)}))]
            (if (and (map? expanded) (:error expanded))
              {:status :expander-error :expander-error (:error expanded)}
              (let [rs (mapv normalize-form (mapv :form read-results))
                    native (mapv normalize-form expanded)]
                (if (and (= (count rs) (count native))
                         (every? identity (map = rs native)))
                  {:status :ok}
                  {:status :diverged
                   :rs-count (count rs)
                   :native-count (count native)
                   :first-divergence
                   (first (keep-indexed
                            (fn [i [a b]]
                              (when (not= a b) {:index i :rs a :native b}))
                            (map vector rs native)))})))))))))

;; ---------------------------------------------------------------------------
;; The eval reader, against `clojure.core/read` with `:read-cond :allow`
;; ---------------------------------------------------------------------------

(defn- read-clj-forms-allow
  "Every form of the file as `clojure.core/load` would read it: `:read-cond
   :allow`, branches selected for `:clj`. `{:forms […]}` or `{:read-error msg}`."
  [path]
  (binding [*read-eval* false]
    (with-open [rdr (java.io.PushbackReader. (io/reader path))]
      (loop [forms []]
        (let [result (try {:form (read {:read-cond :allow :eof ::eof} rdr)}
                          (catch Exception e {:read-error (.getMessage e)}))]
          (cond
            (:read-error result) result
            (= (:form result) ::eof) {:forms forms}
            :else (recur (conj forms (:form result)))))))))

(defn eval-check-file
  "Compare the forms `eval` would be handed: the file read by the toolkit in
   `:mode :eval` (`opts` are merged over that, for the gate's own scar) and by
   `clojure.core/read` with `:read-cond :allow`. Both in `user`, and both with
   `tagged-literal` as `*default-data-reader-fn*`, so a `#js` in a `.cljc`
   reads the same on both sides instead of failing on both.

   Returns `{:status …}`, one of `:ok`, `:diverged` (with `:first-divergence`),
   `:toolkit-error` (the toolkit threw on a file Clojure reads), and
   `:read-incomplete` (Clojure could not read the file — an alias it does not
   know, a record literal under `*read-eval*` false; not counted)."
  ([path] (eval-check-file path nil))
  ([path opts]
   (binding [*ns* (the-ns 'user)
             *default-data-reader-fn* tagged-literal]
     (let [clj (read-clj-forms-allow path)]
       (if (:read-error clj)
         {:status :read-incomplete :read-error (:read-error clj)}
         (let [toolkit (try {:forms (clj-parser/clj->forms
                                      (slurp path)
                                      (merge {:mode :eval
                                              ;; as the oracle reads it
                                              :read-cond :allow
                                              :resolve-keyword cross-check-resolve-keyword
                                              :resolve-symbol clj-run/default-resolve-symbol}
                                             opts))}
                            (catch Exception e {:error (.getMessage e)}))]
           (if (:error toolkit)
             {:status :toolkit-error :toolkit-error (:error toolkit)}
             (let [expected (mapv normalize-form (:forms clj))
                   actual (mapv normalize-form (:forms toolkit))]
               (if (= expected actual)
                 {:status :ok}
                 {:status :diverged
                  :first-divergence
                  (or (first (keep-indexed (fn [i [a b]] (when (not= a b) {:index i :clj a :toolkit b}))
                                           (map vector expected actual)))
                      {:clj-count (count expected) :toolkit-count (count actual)})})))))))))

;; ---------------------------------------------------------------------------
;; File discovery
;; ---------------------------------------------------------------------------

(defn find-clj-files
  "Find all .clj and .cljc files under a directory, sorted."
  [dir]
  (->> (file-seq (io/file dir))
       (filter #(.isFile %))
       (filter #(let [name (.getName %)]
                  (or (str/ends-with? name ".clj")
                      (str/ends-with? name ".cljc"))))
       (sort-by str)))
