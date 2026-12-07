(ns meme.vendor-cross-check-test
  "Native parser parity gate.

   Two-tier check, run per .clj/.cljc file under each vendor submodule:

     1. CRASH gate — the native parser must not throw on any input that
        clojure.core/read-string accepts cleanly. Crashes are real bugs.

     2. PARITY gate — post-expansion (syntax-quote + auto-resolve resolved
        on both sides), the form vectors must be `=` modulo a small set
        of cosmetic normalisations: `fn*` → `fn`, `pN__M#` and `%N` both
        → `<arg-N>`, auto-gensym suffixes collapsed, regex patterns
        compared by `.pattern` string. See `meme.test-util/normalize-form`
        for the full list.

   Files where read-string cannot read everything (auto-resolve keywords
   without ns context, record literals needing `*read-eval*`) are
   reported but do NOT count against the parity gate. Files where
   `expand-forms` throws are tracked separately as `:expander-error` —
   known expander limitations on nested syntax-quote / unquote that
   pre-date this work; tracked, not gated.

   A third check reads the same corpus the way `eval` is handed it — the
   reader in `:mode :eval` against `read` with `:read-cond :allow` — in
   `the-eval-reader-reads-the-vendor-corpus-as-clojure-does`. No baseline:
   zero divergences.

   Per-project divergence baselines are encoded below. The gate is a
   ratchet: lowering a baseline is good (means you fixed something),
   raising it requires explicit acknowledgment of a regression."
  (:require [clojure.test :refer [deftest is]]
            [meme.test-util :as tu]
            [clojure.java.io :as io]))

(def ^:private vendor-dir "test/vendor")

;; Per-project baselines. The number is the maximum allowed
;; (:diverged + :expander-error) count. Setting a baseline to 0
;; means full parity; non-zero baselines admit known limitations.
;;
;; To tighten: drive a baseline down. The test fails on REGRESSIONS
;; (count exceeds baseline) and reminds you to lower the constant
;; when count drops below it (so future regressions are caught).
(def ^:private parity-baselines
  ;; All seven vendor projects parse identically to clojure.core/read-string
  ;; modulo the cosmetic normalisations in `normalize-form`. A zero baseline
  ;; means: any new divergence is a regression.
  {"core.async"  0
   "specter"     0
   "malli"       0
   "ring"        0
   "clj-http"    0
   "medley"      0
   "hiccup"      0})

(defn- cross-check-project
  [project-dir]
  (let [project-name (.getName project-dir)
        files (tu/find-clj-files project-dir)
        results (mapv (fn [f]
                        (assoc (tu/cross-check-file f) :path (str f)))
                      files)
        by-status (group-by :status results)]
    {:project project-name
     :total-files (count results)
     :ok-count (count (:ok by-status))
     :diverged-count (count (:diverged by-status))
     :diverged (:diverged by-status)
     :native-crash-count (count (:native-crash by-status))
     :native-crashes (:native-crash by-status)
     :expander-error-count (count (:expander-error by-status))
     :read-string-incomplete-count (count (:read-string-incomplete by-status))}))

(defn- shorten [v]
  (let [s (pr-str v)]
    (if (> (count s) 240) (str (subs s 0 237) "...") s)))

(defn- report-cross-check
  [{:keys [project total-files ok-count diverged-count native-crash-count
           expander-error-count read-string-incomplete-count
           native-crashes diverged]}
   baseline]
  (let [parity-fail (+ diverged-count expander-error-count)]
    (println (format "\n=== %s parity === %d/%d ok  diverged=%d  expander-err=%d  rs-incomplete=%d  baseline=%d%s"
                     project ok-count total-files
                     diverged-count expander-error-count read-string-incomplete-count
                     baseline
                     (if (pos? native-crash-count)
                       (format "  CRASHES=%d" native-crash-count) "")))
    (doseq [{:keys [path native-error]} (take 5 native-crashes)]
      (println (format "  CRASH %s\n    %s" path native-error)))
    (when (and (pos? diverged-count) (> parity-fail baseline))
      (doseq [{:keys [path first-divergence]} (take 3 diverged)]
        (println (format "  DIVERGE %s" path))
        (when first-divergence
          (let [{:keys [index rs native]} first-divergence]
            (println (format "    form %d:" index))
            (println (format "      rs:     %s" (shorten rs)))
            (println (format "      native: %s" (shorten native)))))))))

(defn- check-project!
  "The gate's assertions for one vendor project directory. A directory that is
   missing, or that holds no source files, FAILS: an uninitialised submodule —
   a fresh clone, a git worktree — used to pass the parity gate while testing
   nothing (T1, 2026-09-26 review). `vendor_roundtrip_test` already failed
   there; this gate now agrees with it."
  [project-name ^java.io.File dir]
  (if-not (.isDirectory dir)
    (is false (str project-name " — vendor submodule not initialized at " dir
                   ". Run: git submodule update --init"))
    (let [result (cross-check-project dir)
          baseline (get parity-baselines project-name 0)
          parity-fail (+ (:diverged-count result)
                         (:expander-error-count result))]
      (report-cross-check result baseline)
      ;; No vacuous pass.
      (is (pos? (:total-files result))
          (str project-name " — no .clj/.cljc files under " dir
               ". Run: git submodule update --init"))
      ;; Crash gate — never tolerate.
      (is (zero? (:native-crash-count result))
          (str project-name " — native parser crashed on "
               (:native-crash-count result) " files"))
      ;; Parity gate — must not exceed baseline.
      (is (<= parity-fail baseline)
          (str project-name " — " parity-fail
               " files diverged or hit expander errors; baseline is "
               baseline ". A REGRESSION raised the count; either fix "
               "the cause or update parity-baselines if intentional."))
      ;; Reminder when the count drops — keeps baselines tight.
      (when (< parity-fail baseline)
        (println (format "  NOTE: %s parity-fail (%d) is below baseline (%d) — lower the baseline in vendor_cross_check_test.clj."
                         project-name parity-fail baseline))))))

(defmacro ^:private defcrosscheck
  [project-name]
  (let [test-sym (symbol (str "vendor-parity-" project-name))
        dir-path (str vendor-dir "/" project-name)]
    `(deftest ~test-sym
       (check-project! ~project-name (io/file ~dir-path)))))

(defcrosscheck "core.async")
(defcrosscheck "specter")
(defcrosscheck "malli")
(defcrosscheck "ring")
(defcrosscheck "clj-http")
(defcrosscheck "medley")
(defcrosscheck "hiccup")

;; ---------------------------------------------------------------------------
;; The eval reader. The gate above compares TOOLING forms, expanded by the
;; form-level expander, with `read` under `:read-cond :preserve`. Since Phase 3
;; of the 2026-09-26 remediation that is not what `eval` is handed: the runner,
;; the REPL and the loader read with `:mode :eval`, which selects branches and
;; expands syntax-quotes as it lowers. This is the same corpus through that
;; path, against what `clojure.core/load` reads — `:read-cond :allow`.
;; ---------------------------------------------------------------------------

(defn- eval-check-corpus [opts]
  (let [files (mapcat tu/find-clj-files
                      (filter #(.isDirectory ^java.io.File %)
                              (.listFiles (io/file vendor-dir))))]
    (group-by :status (map #(assoc (tu/eval-check-file % opts) :path (str %)) files))))

(deftest the-eval-reader-reads-the-vendor-corpus-as-clojure-does
  (let [{:keys [ok diverged toolkit-error read-incomplete]} (eval-check-corpus nil)]
    (println (format "\n=== eval-reader parity === %d ok  diverged=%d  toolkit-error=%d  clj-incomplete=%d"
                     (count ok) (count diverged) (count toolkit-error) (count read-incomplete)))
    ;; No vacuous pass: 627 files when this was written.
    (is (< 600 (count ok)) "the corpus is the whole corpus — git submodule update --init")
    (doseq [{:keys [path toolkit-error]} toolkit-error]
      (is false (str path " — Clojure reads it and the eval reader throws: " toolkit-error)))
    (doseq [{:keys [path first-divergence]} diverged]
      (is false (str path " — the eval reader's forms differ from Clojure's: "
                     (pr-str first-divergence)))))
  ;; The gate's own scar: read for another platform and it must fail, or it
  ;; is not looking at the branches.
  (let [{:keys [ok diverged toolkit-error]} (eval-check-corpus {:features #{:cljs}})]
    (is (pos? (+ (count diverged) (count toolkit-error)))
        "reading the corpus for :cljs is seen to differ from Clojure's :clj reading")
    (is (pos? (count ok)) "and a file with no conditional reads the same")))

(deftest an-empty-corpus-fails-the-gate
  ;; Scar (T1, G5). Run the gate's own assertions against an empty directory
  ;; and a missing one, capturing what they report instead of letting it reach
  ;; this test's result: each must report a failure.
  (let [empty-dir (doto (java.io.File/createTempFile "vendor-empty" "")
                    (.delete) (.mkdirs))
        missing (io/file empty-dir "no-such-project")
        failures (fn [dir]
                   (let [types (atom [])]
                     (binding [clojure.test/report #(swap! types conj (:type %))]
                       (with-out-str (check-project! "probe" dir)))
                     (count (filter #{:fail} @types))))]
    (try
      (is (pos? (failures empty-dir)) "an empty submodule directory fails")
      (is (pos? (failures missing)) "a missing submodule directory fails")
      (finally (.delete empty-dir)))))
