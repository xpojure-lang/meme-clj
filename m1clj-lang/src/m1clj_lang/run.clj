(ns m1clj-lang.run
  "Meme's eval pipeline entry point. Injects meme's grammar and delegates
   to `meme.tools.clj.run`. Exists so m1clj-lang has a natural home for
   any meme-specific eval-time concern that emerges later."
  ;; Bare require, for its load-time side effect only: `m1clj-lang.api`
  ;; registers the lang, and `meme.loader` is registry-driven — without
  ;; this an embedder who requires only this namespace gets a loader that
  ;; installs and then matches no extension (F16). The api namespace
  ;; resolves back to here through a delay, which is what keeps this from
  ;; being a cycle.
  (:require [m1clj-lang.api]
            [meme.tools.clj.run :as clj-run]
            [m1clj-lang.grammar :as grammar]))

(def default-resolve-symbol clj-run/default-resolve-symbol)

(defn run-string
  "Read meme source string, eval each form, return the last result."
  ([s] (run-string s {}))
  ([s eval-fn-or-opts]
   (let [opts (if (map? eval-fn-or-opts) eval-fn-or-opts {:eval eval-fn-or-opts})]
     (clj-run/run-string s (grammar/with-grammar opts)))))

(defn run-file
  "Read and eval a meme file. Returns the last result."
  ([path] (run-file path {}))
  ([path eval-fn-or-opts]
   (let [opts (if (map? eval-fn-or-opts) eval-fn-or-opts {:eval eval-fn-or-opts})]
     (clj-run/run-file path (grammar/with-grammar opts)))))
