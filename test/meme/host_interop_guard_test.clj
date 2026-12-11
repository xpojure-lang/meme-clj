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

   Scope: all three host-access shapes that throw on native-image — the
   field-access call `(.-tag …)`, the dot-special form `(. x -tag)`, and the
   method-call `(.getTag x)` / `(.getForm x)` / `(.getSplicing x)`. Prose
   mentions in comments and docstrings (`.-tag` not preceded by `(`) are
   intentionally not matched."
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private source-roots
  ["src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src" "jolt-lang/src"])

(def ^:private banned-interop
  ;; A `(`, optional whitespace, then any of the three host-access shapes that
  ;; crash on native-image:
  ;;   (a) field access      (.-tag x)
  ;;   (b) dot-special form   (. x -tag)
  ;;   (c) method call        (.getTag x)
  ;; The trailing \b keeps getTagline-style names from false-positiving. Prose
  ;; (".-tag", "`.-form`") has no preceding paren, so it never matches.
  #"\(\s*(?:\.-(?:tag|form|splicing)|\.\s+\S+\s+-(?:tag|form|splicing)|\.get(?:Tag|Form|Splicing))\b")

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

(deftest banned-interop-regex-catches-all-host-access-shapes
  ;; Positive: every forbidden host-access shape must match, so a future
  ;; regression in any of them turns the whole-tree scan red.
  (is (re-find banned-interop "(.-tag x)"))
  (is (re-find banned-interop "(.-form x)"))
  (is (re-find banned-interop "(.-splicing x)"))
  (is (re-find banned-interop "(. x -tag)"))
  (is (re-find banned-interop "(. x -form)"))
  (is (re-find banned-interop "(. rc -splicing)"))
  (is (re-find banned-interop "(.getTag x)"))
  (is (re-find banned-interop "(.getForm rc)"))
  (is (re-find banned-interop "(.getSplicing rc)"))
  ;; Negative: prose and unrelated interop must NOT match (no false positives).
  (is (not (re-find banned-interop ".-tag in a comment")))
  (is (not (re-find banned-interop "(:tag x)")))
  (is (not (re-find banned-interop "(:form x)")))
  (is (not (re-find banned-interop "(.getName f)")))
  (is (not (re-find banned-interop "(.getTagline x)")))
  (is (not (re-find banned-interop "(.toString x)"))))
