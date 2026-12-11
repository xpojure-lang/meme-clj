(ns meme.loader
  "Namespace loader for registered languages.
   Intercepts clojure.core/load to search for source files with
   registered extensions on the classpath. When found, the source
   is loaded through the lang's :run function.

   Any lang registered via meme.registry with an :extension and :run
   function gets require support automatically.

   Installed implicitly by run-file and the REPL — no manual setup.

   Concurrency: install!/uninstall! serialize on a shared monitor. A
   load counter tracks in-flight lang-loads across threads so that
   uninstall! cannot tear down the var overrides while another thread
   is mid-load. See `uninstall!` for the throw contract."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [meme.registry :as registry]
            [meme.tools.run :as run]))

(defonce ^:private original-load (atom nil))
(defonce ^:private original-load-file (atom nil))
(defonce ^:private installed? (atom false))
(defonce ^:private extensions-fn (atom nil))
;; `install!` has to know whether a var still leads to this namespace's
;; function: at its root, or underneath a patch someone applied later. Book-
;; keeping cannot say — `with-redefs` around an `install!` takes the function
;; out again without telling anyone (P4-R3) — so the var is asked. A call for
;; `probe-path`, made with `*probe*` bound, either arrives here, where it is
;; answered and goes no further, or it does not.
(def ^:private ^:dynamic *probe* nil)
(def ^:private probe-path "/meme/loader/probe__not_a_resource")

(defn- probe?
  "Is this call `in-the-var?` asking whether we are here?"
  [path]
  (and *probe* (= probe-path path) (do (vreset! *probe* true) true)))

(defn- in-the-var?
  "Does a call through `v`'s root reach `f`, this namespace's function?"
  [v f]
  (or (identical? @v f)
      (let [seen (volatile! false)]
        (binding [*probe* seen]
          ;; Not reaching us, the call asks the host for a resource that does
          ;; not exist: FileNotFoundException, or whatever a patch does.
          (try (@v probe-path) (catch Throwable _ nil)))
        @seen)))

;; ---------------------------------------------------------------------------
;; Deprecated-extension warning (one-time per process)
;; ---------------------------------------------------------------------------
;; .meme / .memec / .memej / .memejs are still recognized for one release but
;; emit a single warning on first use. Removal is planned in the next major.

(def ^:private deprecated-extensions
  #{".meme" ".memec" ".memej" ".memejs"})

(defonce ^:private deprecation-warned?
  (atom false))

(defn warn-deprecated-extension!
  "Emit a one-time deprecation warning to *err* if path uses a deprecated
   extension. Idempotent across the process."
  [path]
  (when (and path (string? path))
    (when (some #(str/ends-with? path %) deprecated-extensions)
      (when (compare-and-set! deprecation-warned? false true)
        (binding [*out* *err*]
          (println (str "warning: file extension is deprecated; rename to .m1clj. "
                        "Recognition will be removed in the next major release. "
                        "(first seen: " path ")")))))))

(defn host-extension
  "The host extension the source at `path` stands for — \".clj\", \".cljc\"
   or \".cljs\" — by the registered lang that claims the path, or nil when
   none does. `app/port.m1cljc` is a `.cljc`; `app/core.m1clj` is a `.clj`."
  [path]
  (when (string? path)
    (when-let [[_ lang-map] (registry/resolve-by-extension path)]
      (some->> (registry/host-path lang-map path) (re-find #"\.[^./\\]+$")))))

;; Number of lang-load / lang-load-file invocations currently executing on
;; any thread. Incremented on entry, decremented in finally. uninstall!
;; observes this under the install-lock monitor to decide whether the loader
;; is quiescent and safe to remove.
(defonce ^:private load-counter (atom 0))

;; Shared monitor for install!/uninstall!. Holding this lock guarantees no
;; concurrent install or uninstall while we read/write the atom pair. Not
;; held during lang-load itself — loads are tracked via load-counter so that
;; concurrent loads proceed in parallel without mutual blocking.
(defonce ^:private install-lock (Object.))

;; ---------------------------------------------------------------------------
;; Resource lookup
;; ---------------------------------------------------------------------------

(def ^:private jvm-host-extensions
  "The source extensions Clojure's own `load` tries, in its order: RT.load
   prefers `.clj` to `.cljc`. A `.cljs` source is never loaded on the JVM."
  [".clj" ".cljc"])

(defn- find-lang-resource
  "Search the classpath for a guest source of `path`. Returns [resource run-fn
   classpath-relative-name] or nil, for native loading. Uses the
   eagerly-resolved extensions-fn (set at install! time) to avoid calling
   requiring-resolve during load interception, which would cause infinite
   recursion through load → lang-load → find-lang-resource.

   The search goes host extension by host extension, in Clojure's order.
   Within one, a guest source beats the native one, so `.m1clj` beats `.clj`;
   across them Clojure's preference holds, so a native `.clj` beats a
   `.m1cljc`, and a `.m1cljs` — hosted by `.cljs` — is never a candidate.
   Searching every guest extension first, in registration order, loaded
   ClojureScript sources on the JVM (M21).

   The third element is what `*file*` must be bound to on the require path:
   native `require` reports the classpath-relative name (`probe/part.clj`),
   not the resource URL."
  [path]
  (when-let [ext-fn @extensions-fn]
    (let [base (if (str/starts-with? path "/") (subs path 1) path)
          exts (ext-fn)]
      (loop [[host & more] jvm-host-extensions]
        (when host
          (or (some (fn [[ext run-fn ext-host]]
                      (when (= host ext-host)
                        (let [rel (str base ext)]
                          (when-let [resource (io/resource rel)]
                            [resource run-fn rel]))))
                    exts)
              ;; A native source at this tier wins over every later tier.
              (when-not (io/resource (str base host))
                (recur more))))))))

;; ---------------------------------------------------------------------------
;; Compiled classes
;; ---------------------------------------------------------------------------

(defn- compiled-and-current?
  "Is there an AOT-compiled `<base>__init.class` newer than the guest source?

   `RT.load` loads the class in that case and does not read the source at
   all — the rule that makes AOT compilation worth doing. `lang-load` read
   the guest source whenever it found one, so an application shipped with
   both (`meme build` output beside its sources) evaluated every guest
   namespace again at startup, and redefined the records and protocols its
   compiled callers were already linked to (P4-2). Such a path is left to
   the original `load`, which loads the class.

   The comparison is `RT.load`'s own: strictly newer, by
   `RT/lastModified`, which knows a jar entry from a file."
  [base resource rel]
  (when (instance? java.net.URL resource)
    (let [classfile (str base "__init.class")]
      (when-let [class-url (io/resource classfile)]
        (> (clojure.lang.RT/lastModified class-url classfile)
           (clojure.lang.RT/lastModified resource rel))))))

;; ---------------------------------------------------------------------------
;; clojure.core/load's own internals
;; ---------------------------------------------------------------------------
;; `lang-load` REPLACES `clojure.core/load`, so it owes what load does: resolve
;; a relative path against the current namespace's root directory, refuse a
;; cyclic dependency, and push the path onto the pending stack. The three
;; pieces it needs are private vars in clojure.core, and none of them resolves
;; under Babashka — where `lang-load` is never installed, because SCI bypasses
;; `clojure.core/load` entirely. So they are resolved dynamically at install!
;; time and stashed, and nothing in a body Babashka analyzes names them.
;;
;; Binding the REAL `*pending-paths*` rather than a loader-local set is what
;; buys cross-language cycle detection: a `.clj` ↔ `.m1clj` cycle is caught
;; because native loading reads the same var.

(defonce ^:private load-internals (atom nil))

(defn- capture-load-internals!
  []
  (reset! load-internals
          (when-let [pp (resolve 'clojure.core/*pending-paths*)]
            {:pending-paths pp
             :root-directory (some-> (resolve 'clojure.core/root-directory) deref)
             :check-cyclic (some-> (resolve 'clojure.core/check-cyclic-dependency)
                                   deref)})))

(defn- resolve-load-path
  "Make `path` absolute the way `clojure.core/load` does — against the root
   directory of the CURRENT namespace — before any extension is probed.

   Without this, `probe/rel.m1clj` calling `load(\"part\")` probed the
   classpath root for `part.m1clj`, missed, and fell through to native loading,
   which then looked for `probe/part.clj` and failed. An absolute
   `load(\"/probe/part\")` worked, which isolates relative resolution as the
   whole of the defect."
  [path]
  (if (str/starts-with? path "/")
    path
    (if-let [root-directory (:root-directory @load-internals)]
      (str (root-directory (ns-name *ns*)) "/" path)
      path)))

;; ---------------------------------------------------------------------------
;; Load interception
;; ---------------------------------------------------------------------------

(defn- without-loader-frames!
  "Take this namespace's frames out of the stack traces of `t` and its
   causes, and return `t`.

   A replacement for `clojure.core/load` stands between `load`'s callers and
   `load`, so its frames are in the trace of whatever a load throws. Tools
   that say where an error happened name the first frame that is not
   Clojure's own (`clojure.main/ex-triage`): for a namespace that is not on
   the classpath that was `meme.loader/lang-load$fn$flush! (loader.clj:288)`,
   where the host names the form that required it (P7-R1). The loader is
   plumbing, like `clojure.core/load` itself, and is no more a place in the
   user's program. The JVM only: under Babashka `require` does not come
   through here, and its errors carry SCI's own location."
  [^Throwable t]
  (when-not (System/getProperty "babashka.version")
    (doseq [^Throwable e (take 32 (take-while some? (iterate #(.getCause ^Throwable %) t)))]
      (let [trace (.getStackTrace e)
            kept (remove #(str/starts-with? (.getClassName ^StackTraceElement %) "meme.loader$") trace)]
        (when (< (count kept) (alength trace))
          (.setStackTrace e (into-array StackTraceElement kept))))))
  t)

(defn- with-load-tracking
  "Run body-fn while this thread is considered mid-load. Increments the
   shared load-counter on entry and decrements it in finally. uninstall!
   reads the counter under install-lock to refuse quiescence if any thread
   is still inside a load.

   The increment runs before the try/finally so a throw from swap! itself
   leaves the counter in its original state rather than triggering a
   decrement that was never balanced by an increment.

   The increment is performed under install-lock — the same monitor
   uninstall! uses to read the counter. Without it, a thread that had
   already dispatched into lang-load (via the var override) but not yet
   incremented could race against uninstall!: uninstall would observe
   counter=0, tear down the var overrides, and the in-flight thread would
   resume into a now-invalid state. Holding the lock only for the single
   atom swap keeps uninstall!'s quiescence check honest without
   serializing the bodies of concurrent loads."
  [body-fn]
  (locking install-lock
    (swap! load-counter inc))
  (try (body-fn)
       (catch Throwable e (throw (without-loader-frames! e)))
       (finally (swap! load-counter dec))))

(defn- run-source!
  "Hand `source` to the lang's `:run`, inside the load context of the file it
   came from (`meme.tools.run/with-load-context`).

   The identity is stated twice on purpose. The frame here is what this
   namespace owes as the replacement of `load`, whatever `run-fn` does with
   it. The opts are for a `:run` that is `load-string` with another reader —
   every bundled one — which would otherwise bind `*file*` to nil for its
   string, inside this frame."
  [identity run-fn source]
  (run/with-load-context identity #(run-fn source identity)))

(defn- load-guest-resource!
  "Load one guest resource with the same ceremony `clojure.core/load` performs
   around `RT/load`: refuse a cycle, push the path, establish the loaded
   source's own identity — the classpath-relative name and its last segment,
   as `RT.load` passes them to `Compiler.load`."
  [resolved-path rel-path resource run-fn]
  (let [{:keys [pending-paths check-cyclic]} @load-internals
        identity {:file rel-path
                  :source-name (.getName (io/file rel-path))}
        run (fn [] (run-source! identity run-fn (slurp resource)))]
    (when check-cyclic (check-cyclic resolved-path))
    ;; load's own re-entrancy guard: the path at the top of the pending stack
    ;; is the one currently loading, and must not be started again.
    (when-not (and pending-paths (= resolved-path (first @pending-paths)))
      (if pending-paths
        (with-bindings* {pending-paths (conj @pending-paths resolved-path)} run)
        (run)))))

(defn- load-via
  "Replacement for clojure.core/load that checks registered lang extensions,
   delegating every other path to `delegate`: the original `load` for
   `lang-load`, a stand-in for a hook put over one (see `hook!`).

   A replacement owes what it replaces. `clojure.core/load`'s body is four
   steps — resolve the path against `*ns*`'s root directory, check for a cycle,
   push `*pending-paths*`, then load (which establishes `*file*`) — and this
   implemented only the last. Two mutually-requiring `.m1clj` namespaces
   recursed to StackOverflowError where the `.clj` equivalents report
   `Cyclic load dependency`.

   Batches consecutive non-lang paths into a single original-load call to
   preserve Clojure's batched *loaded-libs* semantics — calling original-load
   per-path defeats its duplicate-load tracking across the batch. Those paths
   go to `original-load` UNRESOLVED and with no pre-bound `*pending-paths*`:
   load resolves them itself, and a pre-pushed path would trip its own
   `(when-not (= path (first *pending-paths*)))` guard and silently skip the
   real load."
  [delegate paths]
  (cond
    (probe? (first paths)) nil
    ;; Uninstalled, but still in the var: someone patched `load` over this
    ;; function, and `uninstall!` left their patch in place (P4-1).
    (not @installed?) (apply delegate paths)
    :else
    (with-load-tracking
      (fn []
        (let [flush! (fn [pending]
                       (when (seq pending) (apply delegate pending)))]
          (loop [remaining paths
                 pending  []]
            (if (empty? remaining)
              (flush! pending)
              (let [path (first remaining)
                    resolved (resolve-load-path path)
                    [resource run-fn rel] (find-lang-resource resolved)]
                (if (and resource
                         (not (compiled-and-current? (subs resolved 1) resource rel)))
                  (do (flush! pending)
                      ;; `load` says this itself, for the paths it is given.
                      (when (some-> (resolve 'clojure.core/*loading-verbosely*) deref)
                        (printf "(clojure.core/load \"%s\")\n" resolved)
                        (flush))
                      (warn-deprecated-extension! (str resource))
                      (load-guest-resource! resolved rel resource run-fn)
                      (recur (rest remaining) []))
                  (recur (rest remaining) (conj pending path)))))))))))

(defn- lang-load
  "The loader's `clojure.core/load`: `load-via` the original."
  [& paths]
  (load-via @original-load paths))

(defn- load-file-via
  "Replacement for clojure.core/load-file that handles .m1clj files.
   Delegates to the lang's :run function for registered extensions,
   falls back to `delegate` for everything else: the original `load-file`
   for `lang-load-file`, a stand-in for a hook put over one (see `hook!`).

   `*file*` is bound to the ABSOLUTE path, which is what `Compiler.loadFile`
   binds (and Babashka's `load-file`) — unlike the require path, which
   reports the classpath-relative name. It was the path as given, and a
   var's `:file` then depended on the directory the caller happened to be in
   (G4-1). This half runs on Babashka too."
  [delegate path]
  (cond
    (probe? path) nil
    (not @installed?) (delegate path)
    :else
    (with-load-tracking
      (fn []
        (let [run-fn (when-let [ext-fn @extensions-fn]
                       (some (fn [[ext run-fn]]
                               (when (str/ends-with? path ext) run-fn))
                             (ext-fn)))]
          (if run-fn
            (do (warn-deprecated-extension! path)
                (run-source! (run/source-identity path) run-fn (slurp path)))
            (delegate path)))))))

(defn- lang-load-file
  "The loader's `clojure.core/load-file`: `load-file-via` the original."
  [path]
  (load-file-via @original-load-file path))

;; ---------------------------------------------------------------------------
;; Platform detection
;; ---------------------------------------------------------------------------

(defn- babashka?
  "True when running under Babashka (SCI). Babashka's require does not
   dispatch through clojure.core/load, so alter-var-root is ineffective."
  []
  (some? (System/getProperty "babashka.version")))

;; ---------------------------------------------------------------------------
;; Install / uninstall
;; ---------------------------------------------------------------------------

(defn- hook!
  "Put the loader into `v`, over what `v` holds now.

   The original is captured once, at the first install, and kept: what the
   var holds then goes into `original`, and `f` goes in. Installed again
   later over that same original, `f` goes in over it. Anything else the var
   holds — a `with-redefs` stand-in, or a patch put over the original since —
   is not the original, and cannot be told apart. It gets a hook of its own,
   the loader delegating to it, which remembers what it went over, and the
   original is left alone. When `with-redefs` puts its value back, the hook
   goes with the stand-in. Capturing the stand-in as the original kept it for
   good: at a re-hook, and at an install from the uninstalled state."
  [v installing? original f via]
  (let [held @v]
    (cond
      (and installing? (nil? @original))
      (do (reset! original held)
          (alter-var-root v (constantly f)))

      (and installing? (identical? held @original))
      (alter-var-root v (constantly f))

      :else
      (alter-var-root v (constantly (with-meta (fn [& args] (via held args))
                                      {::over held}))))))

(defn- unhook!
  "Take the loader out of `v`, if it is what `v` holds: `f` gives the var
   back its original, a hook what it went over."
  [v original f]
  (let [held @v]
    (cond
      (identical? held f) (alter-var-root v (constantly @original))
      (contains? (meta held) ::over) (alter-var-root v (constantly (::over (meta held)))))))

(defn install!
  "Install the lang-aware loader. Idempotent — safe to call multiple times
   and safe to call concurrently from multiple threads.
   After this, (require 'my.ns) searches all registered lang extensions.
   On Babashka, require-based loading is not supported (SCI bypasses
   clojure.core/load)."
  []
  (locking install-lock
    (let [installing? (compare-and-set! installed? false true)]
      (when installing?
        (reset! extensions-fn registry/registered-extensions)
        (capture-load-internals!))
      ;; Checked on every call, not only the first: `run-string` calls this,
      ;; so a loader taken out of the var is back by the next run (P4-R3).
      ;; A var that still leads here — underneath a patch `uninstall!` left
      ;; in place — is not hooked again: its root is that patch, and
      ;; capturing it as "the original" would make this function its own
      ;; delegate.
      (when-not (in-the-var? #'clojure.core/load-file lang-load-file)
        (hook! #'clojure.core/load-file installing? original-load-file lang-load-file
               (fn [held [path]] (load-file-via held path))))
      (when-not (or (babashka?) (in-the-var? #'clojure.core/load lang-load))
        (hook! #'clojure.core/load installing? original-load lang-load
               (fn [held paths] (load-via held paths))))))
  :installed)

(defn uninstall!
  "Uninstall the loader, restoring the original clojure.core/load and
   clojure.core/load-file.

   Throws ex-info with {:reason :active-load, :in-flight N} if any thread
   — including the calling thread — is currently inside a lang-load. This
   prevents tearing down the var overrides while another thread is mid-load.

   A var is restored only while this namespace's function is still what it
   holds. If something patched `load` after `install!` — a profiler, another
   loader — restoring the original would silently remove that patch too
   (P4-1). It is left in place: this function stays underneath it and passes
   every call through until the next `install!`.

   Thread-safe: serialized with install! on a shared monitor. Safe to call
   concurrently with itself (second caller sees installed? false and is a
   no-op)."
  []
  (locking install-lock
    (let [in-flight @load-counter]
      (when (pos? in-flight)
        (throw (ex-info "Cannot uninstall loader while a lang file is being loaded"
                        {:reason :active-load
                         :in-flight in-flight}))))
    (when (compare-and-set! installed? true false)
      (unhook! #'clojure.core/load original-load lang-load)
      (unhook! #'clojure.core/load-file original-load-file lang-load-file))
    ;; Intentionally do NOT reset original-load, original-load-file, or
    ;; extensions-fn to nil. In-flight callers hold references to lang-load /
    ;; lang-load-file and dereference these atoms to delegate to the original
    ;; or look up registered extensions. Nilling them introduced an NPE
    ;; window between dispatch and the tracked-section increment; see the
    ;; note on `with-load-tracking`. The originals are captured once and
    ;; kept (`hook!`); a subsequent `install!` re-captures only
    ;; `extensions-fn`.
    )
  :uninstalled)
