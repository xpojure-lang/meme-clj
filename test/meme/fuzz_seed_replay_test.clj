(ns meme.fuzz-seed-replay-test
  "Every seed of the fuzz corpus through every Jazzer target, without Jazzer.

   The fuzz gate (`bb fuzz-ci`) is in no ordinary suite's path, and its
   cross-check target failed on its second input — a seed file — for as long
   as nobody ran it, so it fuzzed nothing (W3). A harness that cannot pass its
   own seeds is broken, and that is a unit-test fact: this calls each target's
   `fuzzerTestOneInput` as Jazzer would, with the seed's text as the whole
   input. A seed that breaks a property, or a harness that breaks on a seed,
   fails here. JVM only.

   Two ways this is not Jazzer. Jazzer decodes raw bytes its own way, which
   differs from UTF-8 outside the BMP and on invalid UTF-8; the seeds are
   text, every one decodes the same both ways, and this hands the text over
   as read — a raw crash file may not. And the `:test` alias turns on the
   trivia census, whose `ex-info` the targets swallow as a reader error; no
   seed trips it."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [meme.fuzz.roundtrip :as fuzz])
  (:import [com.code_intelligence.jazzer.api FuzzedDataProvider]))

(def ^:private targets
  "The seven targets, by the names `bb fuzz` takes."
  [["roundtrip"      fuzz/rt-fuzzerTestOneInput]
   ["format"         fuzz/fmt-fuzzerTestOneInput]
   ["idempotent"     fuzz/idem-fuzzerTestOneInput]
   ["forms-to-clj"   fuzz/f2c-fuzzerTestOneInput]
   ["native-clj"     fuzz/ncj-fuzzerTestOneInput]
   ["cross-check"    fuzz/xc-fuzzerTestOneInput]
   ["clj-idempotent" fuzz/cidem-fuzzerTestOneInput]])

(defn- provider
  "A `FuzzedDataProvider` whose whole input is `s`. The targets consume
   nothing else."
  [^String s]
  (reify FuzzedDataProvider
    (consumeRemainingAsString [_] s)))

(defn- seeds []
  (->> (.listFiles (io/file "fuzz/seed-corpus"))
       (filter #(.isFile ^java.io.File %))
       (sort-by #(.getName ^java.io.File %))))

(deftest the-seed-corpus-is-there
  ;; Fifty-odd seeds; an empty or moved corpus would make the test below
  ;; pass having run nothing.
  (is (< 40 (count (seeds)))))

(deftest every-seed-passes-every-target
  ;; Under Jazzer's launcher `*ns*` is its root value, `clojure.core` —
  ;; `clojure.main` is what moves a JVM to `user` — and the targets run there.
  ;; Run here in `user`, cross-check passed the seed it fails under Jazzer.
  (doseq [[target-name target] targets
          ^java.io.File seed (seeds)]
    (testing (str target-name " ← " (.getName seed))
      ;; The throwable itself, not its message: a throwable without one
      ;; (`ExceptionInInitializerError`) made the message nil and passed.
      (is (nil? (binding [*ns* (the-ns 'clojure.core)]
                  (try (target (provider (slurp seed))) nil
                       (catch Throwable t t))))))))
