(ns meme.vendor-roundtrip-test
  "Roundtrip vendor Clojure projects through clj->m1clj->clj.
   Each git submodule in test/vendor/ is a real-world Clojure project.
   Every .clj/.cljc file is roundtripped per-form with precise accounting."
  (:require [clojure.test :refer [deftest is]]
            [meme.test-util :as tu]
            [clojure.java.io :as io]))

(def ^:private vendor-dir "test/vendor")

;; ---------------------------------------------------------------------------
;; Refusal baselines — the third bucket
;;
;; RC4 makes the printer throw `:m1clj/unrepresentable-head` instead of
;; emitting text whose documented reading is a different form. A call head
;; written `^meta f`, `` `f `` or `#tag f` has no sound spelling in an
;; M-expression surface: a prefix binds to the next complete form INCLUDING
;; its call suffix, so `^String f(x)` re-reads with the tag on the enclosing
;; list rather than on `f`.
;;
;; A refusal is NOT a roundtrip failure, so it does not fail this gate. It is
;; also not free, so it does not go unmeasured: each project pins the number
;; of top-level forms it refuses, and the gate is a ratchet in the same idiom
;; as `vendor_cross_check_test`'s parity baselines. Exceeding a baseline is a
;; regression — RC4 widened onto a shape it should have kept. Coming in under
;; one means a later batch found a sound spelling; lower the constant.
;;
;; Every refused form here is a hinted head — `(^String [x] x)` arity bodies,
;; `^{:once true} fn*`, `(^long f x)`. None of them round-tripped before RC4
;; either: the tag silently relocated to the enclosing list, where `=` and
;; `pr-str` both reported success. The refusal makes a pre-existing defect
;; loud; it does not remove working behaviour.
;; ---------------------------------------------------------------------------

(def ^:private refusal-baselines
  {"core.async" 2
   "specter"    0
   "malli"      3
   "ring"       5
   "clj-http"   0
   "medley"     0
   "hiccup"     3})

;; ---------------------------------------------------------------------------
;; Per-project roundtrip test
;; ---------------------------------------------------------------------------

(defn- test-project
  "Roundtrip all files in a vendor project. Returns summary map."
  [project-dir]
  (let [project-name (.getName project-dir)
        files (tu/find-clj-files project-dir)
        results (mapv #(tu/roundtrip-file-forms % {:include-path true}) files)
        total-files (count results)
        total-forms (reduce + (map :total results))
        total-succeeded (reduce + (map #(count (:succeeded %)) results))
        total-failed (reduce + (map #(count (:failed %)) results))
        total-refused (reduce + (map #(count (:refused %)) results))
        total-read-errors (reduce + (map #(count (:read-errors %)) results))
        passed-files (count (filter #(and (zero? (count (:failed %)))
                                          (zero? (count (:read-errors %))))
                                    results))
        problem-files (filter #(or (pos? (count (:failed %)))
                                   (pos? (count (:refused %)))
                                   (pos? (count (:read-errors %))))
                              results)]
    {:project project-name
     :total-files total-files
     :passed-files passed-files
     :total-forms total-forms
     :succeeded-forms total-succeeded
     :failed-forms total-failed
     :refused-forms total-refused
     :read-errors total-read-errors
     :file-details results
     :problem-file-details problem-files}))

(defn- report-project
  "Print a human-readable report for a project result."
  [{:keys [project total-files passed-files total-forms succeeded-forms
           refused-forms read-errors problem-file-details]}]
  (println (format "\n=== %s === files: %d/%d  forms: %d/%d%s%s"
                   project passed-files total-files
                   succeeded-forms total-forms
                   (if (pos? refused-forms)
                     (format "  (refused: %d)" refused-forms)
                     "")
                   (if (pos? read-errors)
                     (format "  (read-errors: %d)" read-errors)
                     "")))
  (doseq [{:keys [path failed refused read-errors]} problem-file-details]
    (when (seq failed)
      (println (format "  ROUNDTRIP-FAIL %s (%d forms)" path (count failed)))
      (doseq [{:keys [name error]} failed]
        (println (format "    - %s: %s" name error))))
    (when (seq refused)
      (println (format "  REFUSED %s (%d forms)" path (count refused)))
      (doseq [{:keys [name refused]} refused]
        (println (format "    - %s: %s" name refused))))
    (when (seq read-errors)
      (println (format "  READ-ERROR %s (%d forms)" path (count read-errors)))
      (doseq [{:keys [read-error]} read-errors]
        (println (format "    - %s" read-error))))))

;; ---------------------------------------------------------------------------
;; Test definitions — one deftest per vendor project
;; ---------------------------------------------------------------------------

(defmacro ^:private defvendortest
  "Define a vendor roundtrip test for a project directory name."
  [project-name]
  (let [test-sym (symbol (str "vendor-roundtrip-" project-name))
        dir-path (str vendor-dir "/" project-name)]
    `(deftest ~test-sym
       (let [dir# (io/file ~dir-path)]
         (if-not (.isDirectory dir#)
           ;; Explicit failure (not silent skip) so CI surfaces uninitialized
           ;; submodules instead of passing trivially with zero forms tested.
           (is false
               (str ~project-name " — vendor submodule not initialized "
                    "at " ~dir-path ". "
                    "Run: git submodule update --init"))
           (let [result# (test-project dir#)]
             (report-project result#)
             (is (pos? (:total-forms result#))
                 (str ~project-name " should have forms to test"))
             ;; Read errors are not meme's fault — report but don't fail
             (when (pos? (:read-errors result#))
               (println (format "  NOTE: %d forms could not be read by Clojure's reader"
                                (:read-errors result#))))
             ;; Roundtrip failures ARE meme's fault — these must be zero
             (is (zero? (:failed-forms result#))
                 (str ~project-name " — "
                      (:failed-forms result#) " forms failed roundtrip"))
             ;; Refusals are deliberate, but ratcheted — see refusal-baselines.
             (let [baseline# (get refusal-baselines ~project-name 0)]
               (is (<= (:refused-forms result#) baseline#)
                   (str ~project-name " — " (:refused-forms result#)
                        " forms refused as unrepresentable call heads;"
                        " baseline is " baseline#
                        ". A REGRESSION raised the count: RC4's refusal"
                        " widened onto a head it should have kept."))
               (when (< (:refused-forms result#) baseline#)
                 (println (format "  NOTE: %s refuses %d forms, baseline %d — lower it."
                                  ~project-name (:refused-forms result#) baseline#))))))))))

(defvendortest "core.async")
(defvendortest "specter")
(defvendortest "malli")
(defvendortest "ring")
(defvendortest "clj-http")
(defvendortest "medley")
(defvendortest "hiccup")
