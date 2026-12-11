(ns meme.jolt-tier
  "The Jolt tier (`doc/jolt-plan-2026-12-11.md`, J2): meme-clj's tests run
   under Jolt, a Clojure on Chez Scheme. `bb test-jolt` runs this through the
   `:jolt-test` alias, `jolt -M:jolt-test`; the same alias runs it on the JVM.

   It runs every `.cljc` test namespace, found by walking the test roots, and
   the `.clj` namespaces in `clj-namespaces`; or the namespaces named on
   its command line, `jolt -M:jolt-test meme.foo-test`. A namespace that does not
   load is a failure, as a test is. Where Jolt differs from the JVM by
   design, the test says so in a `#?(:jolt …)` row and names the rule; the
   toolkit's reading does not change by host (the plan's first boundary)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]
            [meme.tools.host :as host]))

(def ^:private test-roots ["test" "m1clj-lang/test" "m2clj-lang/test" "clj-lang/test" "jolt-lang/test"])

(def clj-namespaces
  "The `.clj` test namespaces the tier runs:
   - the runtime, where it applies. These ask `meme.tools.host` what a load
     wraps and binds.
   - the vendor corpus gate (J5): 658 files read by Jolt's reader and by
     the clj guest, in both reading modes.

   Left out:
   - `meme.loader-test`: Jolt's `require` does not come through
     `clojure.core/load` (`:require-calls-load?`), so nothing there can
     take it over. J6 is the way.
   - `m1clj-lang.run-test`: its oracle is the host's own `load-string`,
     and Jolt's answers there are its own (`doc/jolt-gaps.md`, JR-12 to
     JR-14, JH-7 to JH-9). One row, unbounded recursion, never returns on
     Jolt (JH-7).
   - The JVM-only gates: G1, G2, G6, generative, dogfood and the meta
     tests."
  '[meme.registry-test meme.tools.run-test meme.cli-test
    m2clj-lang.run-test m1clj-lang.repl-test
    meme.vendor-cross-check-test])

(def jolt-namespaces
  "The tests of `jolt-host/`, in `.jolt` files: Jolt's own, which no other
   host reads, so the JVM run of this alias leaves them out."
  '[meme.jolt.inline-test])

(defn- cljc-test-namespaces []
  (sort
    (for [root test-roots
          :let [dir (io/file root)]
          :when (.isDirectory dir)
          f (file-seq dir)
          :let [path (.getPath ^java.io.File f)]
          :when (and (str/ends-with? path "_test.cljc")
                     (not (str/includes? path "/vendor/")))]
      (-> (subs path (inc (count root)) (- (count path) (count ".cljc")))
          (str/replace "/" ".")
          (str/replace "_" "-")
          symbol))))

(defn -main [& args]
  (let [nses (if (seq args)
               (map symbol args)
               (concat (cljc-test-namespaces) clj-namespaces
                (when (= :jolt host/id) jolt-namespaces)))
        loaded (doall (for [n nses]
                        (try (require n) [n nil]
                             (catch Throwable e [n e]))))
        unloaded (filter second loaded)
        r (apply t/run-tests (map first (remove second loaded)))]
    (doseq [[n e] unloaded]
      (println "Could not load" n "—" (ex-message e)))
    (println (str "Jolt tier: " (count nses) " namespaces, " (count unloaded)
                  " not loaded; " (:test r) " tests, " (:pass r) " passed, "
                  (:fail r) " failed, " (:error r) " errors."))
    (System/exit (if (and (empty? unloaded) (zero? (+ (:fail r) (:error r)))) 0 1))))
