(ns m1clj-lang.repl
  "Meme's REPL entry point. Injects meme's grammar and banner and
   delegates to `meme.tools.clj.repl`. Exists so m1clj-lang has a home
   for any meme-specific REPL concern that emerges later."
  ;; Bare require, for its load-time side effect only: `m1clj-lang.api`
  ;; registers the lang, and `meme.loader` is registry-driven — without
  ;; this an embedder who requires only this namespace gets a loader that
  ;; installs and then matches no extension (F16). The api namespace
  ;; resolves back to here through a delay, which is what keeps this from
  ;; being a cycle.
  (:require [m1clj-lang.api]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [meme.tools.clj.repl :as clj-repl]
            [meme.tools.clj.stages :as stages]
            [m1clj-lang.grammar :as grammar]))

(defn input-state
  "Returns :complete, :incomplete, or :invalid for the given input string."
  ([s] (input-state s nil))
  ([s opts] (clj-repl/input-state s (grammar/with-grammar opts)
              ;; Read as the live loop reads, in eval mode, so input-state
              ;; agrees with it: a malformed reader conditional is :invalid,
              ;; not :complete.
              (fn [s o] (-> {:source s :opts (assoc (grammar/with-grammar o) :mode :eval :read-cond :allow)}
                            stages/step-parse
                            stages/step-read))))
  ([s opts run-fn]
   (clj-repl/input-state s opts run-fn)))

(defn- m1clj-banner []
  (let [version (try (some-> (io/resource "meme/version.txt") slurp str/trim)
                     (catch Exception _ nil))]
    (if version
      (str "m1clj " version " REPL. Type m1clj expressions, balanced input to eval. Ctrl-D to exit.")
      "m1clj REPL. Type m1clj expressions, balanced input to eval. Ctrl-D to exit.")))

(defn start
  "Start the m1clj REPL.

   Optional opts:
     :install-loader? — default true; pass false to skip installing
                        `meme.loader`."
  ([] (start {}))
  ([opts]
   (clj-repl/start (assoc (grammar/with-grammar opts) :banner (m1clj-banner)))))
