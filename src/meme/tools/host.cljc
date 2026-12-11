(ns meme.tools.host
  "The host meme-clj runs on, and what that host does, stated in one place.

   The toolkit and the guests read the same on every host; what differs is
   the host under them. Each place that differs asks `fact`, or, where the
   code itself cannot compile on every host, is a `#?(:bb …)` or `#?(:jolt …)`
   branch listed in `reader-branches`. `meme.host-boundary-test` checks the
   sources against this namespace: no other file looks for a host by its
   system property, and no `#?` branch on a host is unlisted.

   Pure data; no host API is called here.")

(def id
  "This host: `:jvm`, `:bb` (Babashka), `:jolt` (Jolt, Clojure on Chez
   Scheme) or `:cljs`. Each host's reader picks it: Jolt reads a `.cljc` with
   `#{:jolt :clj}`, Babashka with `#{:bb :clj}`, and a reader conditional
   takes the first branch whose feature is there."
  #?(:jolt :jolt :bb :bb :clj :jvm :cljs :cljs))

(def facts
  "What each host does, where the toolkit has to know.

   `:features` — what a reader conditional is read for when the caller names
     nothing: the host's own reader's set.
   `:load-binds` — what a load binds around the source it runs, as the
     host's own `load-file` does:
       `:read-eval` `*read-eval*` true; `:file` `*file*`, nil for a string;
       `:source-path` `*source-path*`; `:given-file` `*file*`, only when a
       file is given.
   `:compiler-exception?` — a failed load is wrapped as `Compiler.load`
     wraps it, in a `CompilerException`. Jolt's own loads wrap one, but its
     class has no constructor the toolkit can reach: a failed guest load
     arrives there as it was raised.
   `:require-calls-load?` — `require` reaches `clojure.core/load` through
     its var, so the loader can take it over there, and its frames are in
     the trace of what a load throws. `load-file` reaches its var on every
     host that has one.
   `:set-stack-trace?` — a throwable's trace can be replaced.
   `:script-exit-key` — the ex-data key by which a script chooses its exit
     code, or nil."
  {:jvm  {:features #{:clj}
          :load-binds #{:read-eval :file :source-path}
          :compiler-exception? true
          :require-calls-load? true
          :set-stack-trace? true
          :script-exit-key nil}
   :bb   {:features #{:bb :clj}
          :load-binds #{:given-file}
          :compiler-exception? false
          :require-calls-load? false
          :set-stack-trace? true
          :script-exit-key :babashka/exit}
   :jolt {:features #{:jolt :clj}
          :load-binds #{:file :source-path}
          :compiler-exception? false
          :require-calls-load? false
          :set-stack-trace? false
          :script-exit-key nil}
   :cljs {:features #{:cljs}}})

(defn fact
  "What this host does for `k`: see `facts`."
  [k]
  (get (facts id) k))

(def reader-branches
  "Each source file of the toolkit and the guests that holds a `#?` branch
   on a host (`:bb` or `:jolt`), other than this one, and how many of each.
   They are where the code cannot be written once for every host: a class
   or a field one host does not have."
  {"src/meme/tools/clj/resolve.cljc" {:bb 4}})
