(ns meme.host-interop-guard-test
  "Meta-test: ban host field interop on clojure.lang.TaggedLiteral /
   ReaderConditional in shippable source.

   `(.-tag x)` / `(.-form x)` / `(.-splicing x)` read the host record's
   fields directly. On the JVM that works; under Babashka's GraalVM
   native-image it throws MissingReflectionRegistrationError, because the
   fields aren't registered for reflection. The portable contract is
   keyword access — `(:tag x)` / `(:form x)` / `(:splicing? x)` — which
   works on every tier (see meme.tools.clj.forms).

   This trap has shipped twice: first in the rc/tagged-literal walkers
   (Phase 1), then — missed by Phase 1 — in all three guest printers'
   plain-form TaggedLiteral branch (it was `#?(:clj ...)`-gated, so the
   JVM and CLJS suites couldn't see it and only the bb tier ran it). The
   guests' printers are sovereign copies, so a regression in any one of
   them is invisible to the others. The bb example
   test/examples/tests/16_printer_host_interop.m1clj proves the m1clj path
   on actual native-image; this guard is the always-on, all-tiers,
   all-guests source-level net that needs no native-image to run.

   Scope: the direct field-access call form `(.-tag …)` etc. — exactly the
   shape that caused both regressions. Prose mentions in comments and
   docstrings (`.-tag` not preceded by `(`) are intentionally not matched."
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private source-roots
  ["src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src"])

(def ^:private banned-interop
  ;; (.-tag …) / (.-form …) / (.-splicing …): a `(`, optional whitespace,
  ;; then the field accessor. Prose (".-tag", "`.-form`") has no preceding
  ;; paren, so it never matches.
  #"\(\s*\.-(?:tag|form|splicing)\b")

(defn- source-files []
  (for [root source-roots
        :let [d (io/file root)]
        :when (.isDirectory d)
        f (file-seq d)
        :when (.isFile ^java.io.File f)
        :let [n (.getName ^java.io.File f)]
        :when (or (str/ends-with? n ".cljc") (str/ends-with? n ".clj"))]
    f))

(defn- violations
  "Return [{:file path :line n :text line} …] for every banned interop call."
  [^java.io.File f]
  (->> (str/split-lines (slurp f))
       (map-indexed (fn [i line] [(inc i) line]))
       (filter (fn [[_ line]] (re-find banned-interop line)))
       (map (fn [[n line]] {:file (.getPath f) :line n :text (str/trim line)}))))

(deftest no-host-field-interop-on-tagged-literal-or-reader-conditional
  (let [hits (mapcat violations (source-files))]
    (is (empty? hits)
        (str "Host field interop on TaggedLiteral/ReaderConditional found — "
             "use portable keyword access (:tag / :form / :splicing?) instead. "
             "Crashes under Babashka GraalVM native-image:\n"
             (str/join "\n"
                       (map #(str "  " (:file %) ":" (:line %) "  " (:text %))
                            hits))))))
