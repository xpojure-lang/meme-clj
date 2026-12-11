(ns e2e.embedder-registration-test
  "End-to-end: an embedder who requires only a guest's entry point gets a
   working lang.

   `meme.loader` is registry-driven. Self-registration used to live only in
   each guest's `api` namespace, so requiring `<lang>-lang.run` alone left the
   registry empty — the loader installed and then matched no extension, and
   `require` of a guest namespace failed while the README promised it worked
   (F16). The CLI never noticed because it requires the api namespaces itself.

   **Every test here runs in a fresh JVM.** An in-process test inherits
   whatever an earlier test already required, which is exactly what masked
   this: `test/meme/loader_test.clj` requires `m1clj-lang.api` at the top,
   with a comment explaining that omitting it breaks the suite."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(def ^:private src-paths
  ["src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src" "jolt-lang/src" "resources"])

(defn- fresh-jvm
  "Evaluate `code` in a brand-new JVM with the project's source paths plus
   `extra-paths` on the classpath. Returns {:out :err :exit}.

   A subprocess, not `with-redefs` or a fresh classloader, because the thing
   under test IS what a namespace's load-time side effects put in the registry.
   Nothing short of a new process can show that."
  [extra-paths code]
  (let [paths-edn (str "{:paths ["
                       (str/join " " (map pr-str (concat src-paths extra-paths)))
                       "]}")
        pb (ProcessBuilder. ^java.util.List
            ["clojure" "-Sdeps" paths-edn "-M" "-e" code])
        _  (.directory pb (io/file "."))
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))
        exit (.waitFor p)]
    {:out out :err err :exit exit}))

(defn- delete-tree [^File f]
  (when (.isDirectory f) (run! delete-tree (.listFiles f)))
  (.delete f))

(defn- classpath-root
  "An empty temp directory named `name`, the same path on every run. The
   path is part of the `-Sdeps` that `fresh-jvm` passes, and so of the
   project's `.cpcache` key: a random name added two cache files per run."
  [name]
  (let [root (io/file (System/getProperty "java.io.tmpdir") name)]
    (delete-tree root)
    (.mkdirs root)
    root))

(defn- classpath-dir-with-guest-ns
  "Build a temp classpath root holding `probe/target.<ext>`, and return it."
  [ext source]
  (let [root (classpath-root (str "m1clj-embedder" ext))
        dir (io/file root "probe")]
    (.mkdirs dir)
    (spit (io/file dir (str "target" ext)) source)
    (.deleteOnExit (io/file dir (str "target" ext)))
    (.deleteOnExit dir)
    (.deleteOnExit root)
    (.getPath root)))

(defn- registry-probe
  "Code that requires `entry-ns`, then reports what the registry knows."
  [entry-ns]
  (str "(require '[" entry-ns "])"
       "(require '[meme.registry :as reg])"
       "(prn {:langs (reg/available-langs)"
       "      :by-ext (first (reg/resolve-by-extension \"x.m1clj\"))})"))

;; ---------------------------------------------------------------------------
;; The four entry points
;; ---------------------------------------------------------------------------

(deftest requiring-only-an-entry-point-registers-the-lang
  (doseq [[entry-ns expected] [["m1clj-lang.run"  :m1clj]
                               ["m1clj-lang.repl" :m1clj]
                               ["m2clj-lang.run"  :m2clj]
                               ["m2clj-lang.repl" :m2clj]]]
    (testing entry-ns
      (let [{:keys [out err exit]} (fresh-jvm [] (registry-probe entry-ns))]
        (is (zero? exit) (str entry-ns " exit " exit " — " err))
        (when (zero? exit)
          (let [{:keys [langs]} (read-string (str/trim out))]
            (is (contains? langs expected)
                (str entry-ns " registered " (pr-str langs)))))))))

(deftest requiring-only-run-makes-the-loader-find-a-guest-namespace
  ;; The finding's own reproducer, and the only one that shows the CONSEQUENCE
  ;; rather than the registry state: with an empty registry the loader installs
  ;; and then matches no extension, so `require` reports the namespace missing.
  (let [cp (classpath-dir-with-guest-ns ".m1clj" "ns(probe.target)\n\ndef(y 99)\n")
        code (str "(require '[m1clj-lang.run :as r])"
                  "(r/run-string \"def(x 1)\")"
                  "(require 'probe.target)"
                  "(prn @(resolve 'probe.target/y))")
        {:keys [out err exit]} (fresh-jvm [cp] code)]
    (is (zero? exit) (str "exit " exit " — " err))
    ;; `run-string` returns the var it defined, which `-M -e` prints first.
    (is (= "99" (last (str/split-lines (str/trim out))))
        "the .m1clj namespace loaded and its var is readable")))

(deftest the-cycle-the-inversion-creates-is-actually-broken
  ;; `<lang>-lang.run` requires `<lang>-lang.api`, and the api resolves back
  ;; through a delay. Requiring the api FIRST must still work — a naive
  ;; inversion deadlocks or throws "Cyclic load dependency" here.
  (doseq [[first-ns second-ns] [["m1clj-lang.api" "m1clj-lang.run"]
                                ["m1clj-lang.run" "m1clj-lang.api"]
                                ["m2clj-lang.api" "m2clj-lang.repl"]
                                ["m2clj-lang.repl" "m2clj-lang.api"]]]
    (testing (str first-ns " then " second-ns)
      (let [{:keys [err exit]} (fresh-jvm [] (str "(require '[" first-ns "])"
                                                  "(require '[" second-ns "])"
                                                  "(prn :ok)"))]
        (is (zero? exit) (str "exit " exit " — " err))
        (is (not (str/includes? err "Cyclic load dependency")) err)))))

(deftest the-lang-map-entry-points-are-still-redefinable
  ;; The entry point is resolved to the VAR, not its value, so the lang map
  ;; stays redefinable — `meme.cli` dispatches through it and tests redefine
  ;; it.
  (let [code (str "(require '[m1clj-lang.api :as api] '[m1clj-lang.run :as run])"
                  "(let [run-fn (:run api/lang-map)]"
                  "  (prn [(run-fn \"+(1 2)\" {})"
                  "        (with-redefs [run/run-string (fn [& _] :redefined)]"
                  "          (run-fn \"+(1 2)\" {}))]))")
        {:keys [out err exit]} (fresh-jvm [] code)]
    (is (zero? exit) (str "exit " exit " — " err))
    (is (= [3 :redefined] (read-string (str/trim out)))
        "the entry point resolves, and with-redefs still reaches it")))

;; ---------------------------------------------------------------------------
;; Lock order (W2)
;; ---------------------------------------------------------------------------

(defn- classpath-dir-with-files
  "Build a temp classpath root named `name` holding `files`
   ({relative-path source}), and return it."
  [name files]
  (let [root (classpath-root name)]
    (doseq [[rel source] files :let [f (io/file root rel)]]
      (.mkdirs (.getParentFile f))
      (spit f source))
    (.getPath root)))

(deftest a-guest-load-does-not-deadlock-with-a-concurrent-require
  ;; The lang map's `:run` used to deref a `delay` over `requiring-resolve`.
  ;; Thread B, inside `requiring-resolve` (so holding `RT/REQUIRE_LOCK`),
  ;; loads a namespace that requires a guest one; thread A, requiring a guest
  ;; namespace meanwhile, holds the delay and waits for the lock; B waits for
  ;; the delay. Reachable whenever `<lang>-lang.run` is not loaded yet — after
  ;; requiring only `<lang>-lang.repl`, as here. The same arrangement with
  ;; `.clj` files completes.
  (doseq [[ext repl-ns] [[".m1clj" "m1clj-lang.repl"] [".m2clj" "m2clj-lang.repl"]]]
    (testing ext
      (let [cp (classpath-dir-with-files
                 (str "m1clj-lockorder" ext)
                 {"slow/native.clj" "(ns slow.native)\n(Thread/sleep 500)\n(require 'g2)\n(defn f [] :f)\n"
                  (str "g1" ext) "ns(g1)\n"
                  (str "g2" ext) "ns(g2)\n"})
            ;; One `do`, so `-e` prints nothing but the `prn`.
            code (str "(do (require '" repl-ns " 'meme.loader)"
                      "    (meme.loader/install!)"
                      "    (def b (future (requiring-resolve 'slow.native/f)))"
                      "    (Thread/sleep 100)"
                      "    (def a (future (require 'g1) :a-done))"
                      "    (prn [(deref a 10000 :timeout)"
                      "          (let [r (deref b 10000 :timeout)] (if (var? r) :b-done r))])"
                      ;; A deadlocked future never ends; exit regardless.
                      "    (System/exit 0))")
            {:keys [out err exit]} (try (fresh-jvm [cp] code)
                                        (finally (delete-tree (io/file cp))))]
        (is (zero? exit) (str "exit " exit " — " err))
        (is (= [:a-done :b-done] (read-string (str/trim out))) err)))))
