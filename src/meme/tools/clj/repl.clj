(ns meme.tools.clj.repl
  "Clojure-surface REPL. Wires commons stages, error formatting, keyword
   resolution, and syntax-quote resolution into the generic REPL
   infrastructure.

   Grammar-agnostic — callers pass `:grammar` in opts. Each lang provides
   a thin wrapper that injects its grammar and banner text, then delegates
   here.

   Installs `meme.loader` by default so `require`/`load-file` of
   user-source files work from the REPL. Pass `:install-loader? false`
   to skip. JVM/Babashka only."
  (:require [meme.tools.repl :as repl]
            [meme.loader :as loader]
            [meme.tools.clj.stages :as stages]
            [meme.tools.clj.errors :as errors]
            [meme.tools.clj.run :as clj-run]))

(defn input-state
  "Returns :complete, :incomplete, or :invalid for the given input.
   Reads as the live REPL loop reads — parse, then the reader in `:eval`
   mode — so the predicate agrees with it: a malformed reader conditional is
   :invalid, not :complete. Input whose only fault is a name that does not
   resolve — an unknown tag, record class or `::alias/` — is :complete: the
   loop evaluates it and reports that. Requires `:grammar` in opts.

   Call with `run-fn` if you need to inject a wrapped pipeline (e.g.
   pre-opts grammar injection)."
  ([s opts]
   (input-state s opts (fn [s opts]
                         (-> {:source s :opts (assoc opts :mode :eval :read-cond :allow)}
                             stages/step-parse
                             stages/step-read))))
  ([s opts run-fn]
   ;; The whole input is read before any of it is evaluated, so a tag, a
   ;; record or an alias that an EARLIER form of the same input defines is
   ;; not resolvable yet: `(defrecord R [a]) #user.R{:a 1}`. Whether it
   ;; resolves is the live loop's to find out, form by form, and its error to
   ;; print. Here the question is only whether the input is all there, and it
   ;; is — parsing, which is what finds an unfinished form, is over before
   ;; anything is resolved.
   (repl/input-state s
                     (fn [s opts]
                       (try (run-fn s opts)
                            (catch Exception e
                              (when-not (contains? #{:m1clj/resolver-error :m1clj/unresolved-tag}
                                                   (:type (ex-data e)))
                                (throw e)))))
                     opts)))



(defn- scan-step
  "Carry `scan` — `{:depth :in}`, nil at the start — over `text`, by the
   lexical rules every Clojure surface shares: `;` and `#!` comment to the
   end of the line; a string or regex runs to an unescaped `\"`; a `\\`
   outside them takes the next character as a char literal. `:depth` counts
   open delimiters of any kind, so a mismatch reads as closed and the reader
   decides."
  [scan ^String text]
  (let [n (count text)]
    (loop [i 0, depth (:depth scan 0), in (:in scan)]
      (if (>= i n)
        {:depth depth :in in}
        (let [c (.charAt text i)]
          (case in
            :comment (recur (inc i) depth (when-not (= c \newline) :comment))
            :string  (recur (inc i) depth (case c \\ :escape \" nil :string))
            :escape  (recur (inc i) depth :string)
            :char    (recur (inc i) depth nil)
            (case c
              \; (recur (inc i) depth :comment)
              \" (recur (inc i) depth :string)
              \\ (recur (inc i) depth :char)
              (\( \[ \{) (recur (inc i) (inc depth) nil)
              (\) \] \}) (recur (inc i) (dec depth) nil)
              \# (if (and (< (inc i) n) (= \! (.charAt text (inc i))))
                   (recur (+ i 2) depth :comment)
                   (recur (inc i) depth nil))
              (recur (inc i) depth nil))))))))

(defn- scan-open?
  "Can the input scanned not be complete? Only an open delimiter or string
   says so."
  [{:keys [depth in]}]
  (boolean (or (pos? depth) (#{:string :escape} in))))

(defn start
  "Start a Clojure-surface REPL.

   Required opts:
     :grammar  — Grammar spec for step-parse.

   Optional opts:
     :banner          — string shown at REPL start.
     :install-loader? — default true; pass false to skip `meme.loader`.
     :resolve-keyword — override for `::kw` resolution.
     :resolve-symbol  — override for syntax-quote symbol resolution.
     :parser, :eval, :read-line, :prelude — passed to the generic harness."
  [opts]
  (clj-run/reject-stages-opt! opts)
  (when-not (false? (:install-loader? opts)) (loader/install!))
  (let [grammar (or (:grammar opts)
                    (throw (ex-info "meme.tools.clj.repl/start requires :grammar"
                                    {:type :m1clj/missing-grammar})))
        ;; Inject :grammar into every opts the REPL hands to the injected pair.
        with-grammar (fn [ropts] (assoc (or ropts {}) :grammar grammar))
        split-units (fn [source ropts] (clj-run/split-units source (with-grammar ropts)))
        prepare-unit (fn [unit ropts] (clj-run/read-unit unit (with-grammar ropts)))
        expand-fn stages/expand-syntax-quotes
        reader-opts (let [rk (or (:resolve-keyword opts) clj-run/default-resolve-keyword)
                          ;; `:read-cond :allow`: the REPL reads reader
                          ;; conditionals, as `clojure.main/repl-read` does —
                          ;; the one place besides a `.cljc` (D-10).
                          base (cond-> {:resolve-keyword rk :read-cond :allow}
                                 (:parser opts) (assoc :parser (:parser opts)))]
                      ;; `or`, not `when-not`: the documented `:resolve-symbol`
                      ;; override used to DISABLE the default without ever
                      ;; installing the supplied resolver, so a caller's
                      ;; resolver was called zero times and `` `x `` printed
                      ;; bare `x`.
                      (assoc base :resolve-symbol
                             (or (:resolve-symbol opts)
                                 clj-run/default-resolve-symbol)))]
    (repl/start {:split-units split-units
                 :prepare-unit prepare-unit
                 :scan-step scan-step
                 :scan-open? scan-open?
                 :expand-forms expand-fn
                 :format-error (fn [e input] (errors/format-error e input))
                 :eval (:eval opts)
                 :read-line (:read-line opts)
                 :banner (:banner opts)
                 :reader-opts reader-opts
                 :prelude (:prelude opts)})))
