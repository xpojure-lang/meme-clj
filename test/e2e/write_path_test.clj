(ns e2e.write-path-test
  "End-to-end write-path tier — what the real CLI actually puts on disk.

  Write a fixture, run `bb meme ...` as a subprocess, read the bytes back,
  compare. `e2e.cli-test` covers the command surface, stdout, and the
  happy-path contents of a handful of written files. What is new here is
  the destructive side of the write path: commands that write when they
  were told not to, several inputs landing on one output path, growth that
  never converges, raw-byte comparison (a BOM decoded as a String is
  invisible), and no-partial-write on a mid-batch failure. Form-level
  soundness is `meme.guest-conformance-test`'s job, not this file's.

  **This started as a CHARACTERIZATION tier.** It pinned what the CLI did,
  including where that was destructive. Every test asserting buggy behaviour
  carried a `CHARACTERIZATION — F<n>` comment naming the finding from the
  2026-09 review (removed from `doc/` once its remediation landed; in git
  history at `54c475a`), and the batch that fixes the finding flips the
  assertion in the same commit. A characterization test of a bug is green,
  so the all-tiers-green rule holds either way.

  **Batch RC3b has landed and flipped its rows.** F2, F14, F15 and F18 are
  closed here; the rows that pinned them now assert the correct behaviour
  and say `FIXED by RC3b` with the commit that did it. Two unnumbered
  defects found while validating RC3b went with them: a form-less file
  growing a newline per run (\"F18b\"), and a directory run emitting
  anonymous `Error:` blocks. A third — a mixed-lang directory walk covering
  only one guest — is only half closed: the skip is now reported, but the
  exit code and the single-lang dispatch are unchanged, and that row says so.

  **Still characterization:** F1 and F22, which belong to batch RC3a. Those
  rows keep their `CHARACTERIZATION — F<n>` tags and must not be touched by
  anyone working on the CLI.

  **Why it lands before the fixes and not with them.** A tier that ships
  alongside the fix it defends can only certify that fix. It can never have
  caught the bug, and it cannot show the fix is complete rather than narrow.
  Measured in a worktree at `926acd6`, before this tier and
  `meme.guest-conformance-test` existed. Removing the three printers'
  `effective-ast-children` (RC3a step (A)) left the JVM suite at 1304 tests,
  3669 assertions, 0 failures. Removing the three `ast-root->children-with-
  trailing` bridge filters as well (step (B)) also left those 1304 tests
  green — while making `clj->m1clj \"(#_a f x)\"` emit `#_a(f x)`, which
  re-reads as `[]`: the entire call discarded. `(#_a)` and `(#_a #_b)` went
  the same way, and `#(#_a inc %)` emitted text that no longer parses. Four
  new silent-corruption bugs, strictly worse than the F1 they set out to
  fix, and the suite as it stood gave them no signal in either direction.
  With these two tiers in place the same change fails 68 assertions in the
  conformance tier and 5 here.

  **Discovery.** Matched only by the `:e2e` alias pattern `\"e2e\\\\..*-test\"`.
  Excluded from `clojure -X:test` (patterns `meme\\.` / `m1clj-lang\\.` /
  `m2clj-lang\\.` / `clj-lang\\.`) and from the ClojureScript runner (`-d
  test/meme`, `-d */test/*_lang`). `meme.meta-test` unions both alias
  pattern sets, so this file needs no `deps.edn` change. Run it with
  `clojure -X:e2e`.

  Findings covered here: F1 and F22 (still pinned, RC3a), F2, F14, F15 and
  F18 (closed by RC3b). `grep CHARACTERIZATION` lists exactly what is still
  pinned as known-bad, so this sentence cannot drift out of date."
  ;; `with-dir` below has the shape `(with-dir [d] body...)`, which is
  ;; `fn`'s shape. Telling clj-kondo that keeps `d` resolvable instead of
  ;; adding a new class of known-noise diagnostics to this repo.
  {:clj-kondo/config '{:lint-as {e2e.write-path-test/with-dir clojure.core/fn}}}
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- bb-meme
  "Run `bb meme <args>` from the repo root, return {:out :err :exit}."
  [& args]
  (let [pb (ProcessBuilder. ^java.util.List (into ["bb" "meme"] (map str args)))
        _  (.directory pb (io/file "."))
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))
        exit (.waitFor p)]
    {:out out :err err :exit exit}))

(defn- rm-rf! [^File f]
  (when (.isDirectory f)
    (doseq [c (.listFiles f)] (rm-rf! c)))
  (.delete f))

(defn- tmp-dir! ^File []
  (.toFile (Files/createTempDirectory "meme-e2e-write-" (make-array FileAttribute 0))))

(defmacro ^:private with-dir
  "Bind `sym` to a fresh temp directory, delete it afterwards."
  [[sym] & body]
  `(let [~sym (tmp-dir!)]
     (try ~@body (finally (rm-rf! ~sym)))))

(defn- put!
  "Write `content` (a String, encoded UTF-8) into `dir`/`nm`. Returns the File."
  ^File [^File dir nm ^String content]
  (let [f (io/file dir nm)]
    (Files/write (.toPath f) (.getBytes content "UTF-8")
                 (make-array java.nio.file.OpenOption 0))
    f))

(defn- put-bytes!
  "Write raw bytes into `dir`/`nm`. Returns the File."
  ^File [^File dir nm byte-seq]
  (let [f (io/file dir nm)]
    (Files/write (.toPath f) (byte-array (map unchecked-byte byte-seq))
                 (make-array java.nio.file.OpenOption 0))
    f))

(defn- raw
  "The file's exact bytes, as a vector of unsigned ints. Use this whenever
   the assertion is about bytes rather than characters — a BOM decoded as a
   String is invisible."
  [^File f]
  (vec (map #(bit-and (int %) 0xff) (Files/readAllBytes (.toPath f)))))

(defn- txt [^File f] (String. (Files/readAllBytes (.toPath f)) "UTF-8"))

(defn- names [^File dir] (set (map #(.getName ^File %) (.listFiles dir))))

(def ^:private bom [0xEF 0xBB 0xBF])

;; A file needing reformat, and its canonical form. Measured, not guessed.
(def ^:private dirty "defn(foo [x] +(x 1))\n")
(def ^:private clean "defn( foo [x] +(x 1))\n")

;; ---------------------------------------------------------------------------
;; A. `--check` must not write
;; ---------------------------------------------------------------------------

(deftest check-on-one-file-writes-nothing
  (with-dir [d]
    (let [f (put! d "a.m1clj" dirty)
          before (raw f)
          {:keys [out exit]} (bb-meme "format" f "--check")]
      (is (= 1 exit))
      (is (str/includes? out "would reformat"))
      (is (= before (raw f)) "--check must leave the file byte-identical"))))

(deftest check-on-a-canonical-file-exits-zero
  (with-dir [d]
    (let [f (put! d "a.m1clj" clean)
          {:keys [out exit]} (bb-meme "format" f "--check")]
      (is (= 0 exit))
      (is (= clean (txt f)))
      ;; FIXED by RC3b (C1.1). The summary used to reuse the write verb
      ;; ("1 file(s), 1 formatted") for "passed the check", so the summary
      ;; line could not be used to tell a check run from a write run.
      ;; --check now routes through a render closure that reaches no
      ;; writer, and the wording follows it.
      (is (str/includes? out "1 file(s) checked, all canonical"))
      (is (not (str/includes? out "formatted"))
          "the write verb must not appear on a path that wrote nothing"))))

(deftest check-on-a-directory-writes-nothing
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          b (put! d "b.m1clj" clean)
          {:keys [out exit]} (bb-meme "format" d "--check")]
      (is (= 1 exit))
      (is (str/includes? out "would reformat"))
      (is (= dirty (txt a)))
      (is (= clean (txt b))))))

(deftest check-after-the-second-positional-is-honored
  ;; F2, critical — FIXED by RC3b (C1.1). The flag used to be dropped once
  ;; two positionals had been seen: the files were rewritten and the command
  ;; exited 0, so a CI job doing `meme format src/*.m1clj --check` reported
  ;; success while mutating the working tree. `:args->opts` is now an
  ;; infinite `(repeat :file)`, which never exhausts, so option parsing is
  ;; never terminated by a positional.
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          b (put! d "b.m1clj" dirty)
          {:keys [out exit]} (bb-meme "format" a b "--check")]
      (is (= 1 exit)               "exits non-zero because both files need reformatting")
      (is (str/includes? out "would reformat"))
      (is (str/includes? out "2 file(s) checked, 2 would be reformatted"))
      (is (= dirty (txt a))        "--check wrote nothing")
      (is (= dirty (txt b))        "--check wrote nothing"))))

(deftest check-before-the-second-positional-is-honored
  ;; The boundary. Before RC3b these were the only two orders that worked —
  ;; F2's wording was exact, a flag was lost once it came after the SECOND
  ;; positional, not merely after the last one. They are the control that
  ;; the fix did not simply move the breakage: each asserts the positive
  ;; signal and not just "exit 1 and nothing written", which a parse failure
  ;; would also produce.
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          b (put! d "b.m1clj" dirty)
          leading (bb-meme "format" "--check" a b)]
      (is (= 1 (:exit leading)))
      (is (str/includes? (:out leading) "would reformat"))
      (is (= dirty (txt a)))
      (is (= dirty (txt b)))
      (let [between (bb-meme "format" a "--check" b)]
        (is (= 1 (:exit between)))
        (is (str/includes? (:out between) "would reformat"))
        (is (= dirty (txt a)))
        (is (= dirty (txt b)))))))

(deftest check-in-the-middle-of-three-positionals-is-also-honored
  ;; F2 — FIXED by RC3b (C1.1). The discriminating case. It rules out the
  ;; narrower rule "only a trailing flag is lost", which `format a --check b`
  ;; above would otherwise suggest and which a fix could satisfy while
  ;; leaving this broken. All three files are still collected as inputs.
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          b (put! d "b.m1clj" dirty)
          c (put! d "c.m1clj" dirty)
          {:keys [out exit]} (bb-meme "format" a b "--check" c)]
      (is (= 1 exit))
      (is (str/includes? out "3 file(s) checked, 3 would be reformatted")
          "the flag is honored AND the positional after it is still an input")
      (is (= dirty (txt a)))
      (is (= dirty (txt b)))
      (is (= dirty (txt c))))))

;; ---------------------------------------------------------------------------
;; B. The whole lost-flag class, not just `format --check`
;; ---------------------------------------------------------------------------

(deftest stdout-after-the-second-positional-is-honored-on-every-converter
  ;; F2 — FIXED by RC3b (C1.1). `--check` is the harmful instance; the cause
  ;; was shared by `file-spec`, which `to-clj`, `from-meme`, `to-m1clj`,
  ;; `from-clj` and `to-m2clj` all use. Fixing only `format` would have
  ;; closed the repro and left the class open, so each converter keeps a row
  ;; and each one asserts that NOTHING was written.
  (testing "to-clj prints and writes nothing"
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            b (put! d "b.m1clj" dirty)
            {:keys [out exit]} (bb-meme "to-clj" a b "--stdout")]
        (is (= 0 exit))
        (is (= (str ";; ==> " a "\n(defn foo [x] (+ x 1))\n"
                    ";; ==> " b "\n(defn foo [x] (+ x 1))\n")
               out)
            (str "both conversions printed, each preceded by a banner naming "
                 "its source — Q3: several inputs concatenated onto one "
                 "stream must say where each part came from. The banner is "
                 "ordinary comment trivia, so the output stays parseable, "
                 "and the bodies are exactly the bytes a write would produce."))
        (is (not (str/includes? out "file(s)"))
            "--stdout prints no summary line")
        (is (= #{"a.m1clj" "b.m1clj"} (names d))
            "F2: --stdout is honored and nothing is written"))))
  (testing "to-m1clj prints and writes nothing"
    (with-dir [d]
      (let [a (put! d "a.clj" "(defn foo [x] (+ x 1))\n")
            b (put! d "b.clj" "(defn bar [y] (* y 2))\n")
            {:keys [exit]} (bb-meme "to-m1clj" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.clj" "b.clj"} (names d))))))
  (testing "to-m2clj prints and writes nothing"
    (with-dir [d]
      (let [a (put! d "a.clj" "(defn foo [x] (+ x 1))\n")
            b (put! d "b.clj" "(defn bar [y] (* y 2))\n")
            {:keys [exit]} (bb-meme "to-m2clj" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.clj" "b.clj"} (names d))))))
  (testing "from-meme, the to-clj alias, does the same"
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            b (put! d "b.m1clj" dirty)
            {:keys [exit]} (bb-meme "from-meme" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.m1clj" "b.m1clj"} (names d))))))
  (testing "from-clj, the to-m1clj alias, does the same"
    (with-dir [d]
      (let [a (put! d "a.clj" "(defn foo [x] (+ x 1))\n")
            b (put! d "b.clj" "(defn bar [y] (* y 2))\n")
            {:keys [exit]} (bb-meme "from-clj" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.clj" "b.clj"} (names d))))))
  (testing "format prints and leaves both files alone"
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            b (put! d "b.m1clj" dirty)
            {:keys [out exit]} (bb-meme "format" a b "--stdout")]
        (is (= 0 exit))
        (is (= (str ";; ==> " a "\n" clean ";; ==> " b "\n" clean) out))
        (is (= dirty (txt a)))
        (is (= dirty (txt b)))))))

(deftest single-file-stdout-has-no-banner
  ;; The banner exists to disambiguate a concatenation. One input is not a
  ;; concatenation, and `--stdout` on one file is a pipe target — `bb meme
  ;; to-clj f.m1clj --stdout | clojure -` must keep working.
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          {:keys [out exit]} (bb-meme "to-clj" a "--stdout")]
      (is (= 0 exit))
      (is (= "(defn foo [x] (+ x 1))\n" out))
      (is (not (str/includes? out ";; ==>"))))))

(deftest a-refused-call-head-fails-one-file-and-converts-the-rest
  ;; RC4 / Q3's CLI contract. A head with no sound m1clj spelling raises
  ;; `:m1clj/unrepresentable-head`, and the CLI must turn that into a report
  ;; rather than an abort: every other file still converts, the refusing
  ;; input is left byte-identical, the diagnostic names the file and the
  ;; line, and the run exits 1.
  (with-dir [d]
    (let [good   "(defn ok [x] (inc x))\n"
          hinted "(defn bad []\n  (^String f x))\n"
          a (put! d "a.clj" good)
          b (put! d "b.clj" hinted)
          c (put! d "c.clj" good)
          {:keys [out err exit]} (bb-meme "to-m1clj" a b c)]
      (is (= 1 exit) "a refusal fails the run")
      (is (= #{"a.clj" "b.clj" "c.clj" "a.m1clj" "c.m1clj"} (names d))
          "the two convertible files are written; the refusing one is not")
      (is (= hinted (txt b)) "the refusing input is left byte-identical")
      (is (str/includes? out "3 file(s), 2 converted, 1 failed")
          "the summary counts the refusal without hiding the successes")
      (is (str/includes? err (str "Error in " b ":"))
          "the diagnostic names the file")
      (is (str/includes? err "^meta")
          "and names the notation it cannot write")
      (is (str/includes? err "2 |")
          "and points at the offending line"))))

(deftest every-refused-head-in-one-file-is-reported-at-once
  ;; Q3: collect during the walk the printer already does, then throw once.
  ;; Reporting only the first would make a file with N of them take N runs.
  (with-dir [d]
    (let [b (put! d "b.clj" "(^String f x)\n\n(^long g y)\n\n(defn ok [] 1)\n")
          {:keys [err exit]} (bb-meme "to-m1clj" b)]
      (is (= 1 exit))
      (is (str/includes? err "(2 sites)"))
      (is (str/includes? err "1 |") "the first site is the primary caret")
      (is (str/includes? err "3 |") "the second rides as a secondary location"))))

(deftest out-after-the-second-positional-is-honored-on-transpile-and-compile
  ;; F2, the other half of the class — FIXED by RC3b (C1.1). `transpile`,
  ;; `compile` and `build` are standalone dispatch entries that do not share
  ;; `file-spec`, so an implementer who fixed `file-spec` and `format` would
  ;; have closed every row above and left these three broken. With two
  ;; positionals the `--out` directory used to be ignored and the output
  ;; landed in the default `target/m1clj` instead.
  (doseq [cmd ["transpile" "compile"]]
    (testing cmd
      (with-dir [src]
        (with-dir [out]
          (let [a (put! src "wp_a.m1clj" dirty)
                b (put! src "wp_b.m1clj" dirty)
                default-dir (io/file "target" "m1clj")
                leaked (mapv #(io/file default-dir %) ["wp_a.clj" "wp_b.clj"])]
            (try
              (let [{:keys [out exit] :as res} (bb-meme cmd a b "--out" out)]
                (is (= 0 exit))
                (is (not (str/includes? out "target/m1clj"))
                    "the default dir is not used when --out is given")
                (is (= 2 (count (re-seq #"→" out)) )
                    (str "both inputs were transpiled: " (pr-str res))))
              (is (= #{"wp_a.clj" "wp_b.clj"} (names out))
                  "F2: the requested --out dir received both files")
              (is (not-any? #(.exists ^File %) leaked)
                  "F2: nothing leaked into the default target/m1clj")
              (finally
                ;; `target/` is the documented, gitignored default output
                ;; root. Remove only what this test could have put there, and
                ;; the dir itself if we were the ones who created it.
                (doseq [^File f leaked] (.delete f))
                (when (and (.isDirectory default-dir)
                           (zero? (alength (.listFiles default-dir))))
                  (.delete default-dir)))))))))
  (testing "one positional plus --out is honored — the control"
    (with-dir [src]
      (with-dir [out]
        (put! src "a.m1clj" dirty)
        (is (= 0 (:exit (bb-meme "transpile" (io/file src "a.m1clj") "--out" out))))
        (is (= #{"a.clj"} (names out)))))))

(deftest one-positional-plus-stdout-is-honored
  ;; The control that makes the row above a bug report rather than a
  ;; description of the intended design.
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          {:keys [out exit]} (bb-meme "to-clj" a "--stdout")]
      (is (= 0 exit))
      (is (= "(defn foo [x] (+ x 1))\n" out))
      (is (= #{"a.m1clj"} (names d)) "nothing written"))))

;; ---------------------------------------------------------------------------
;; C. `--style clj` in place
;; ---------------------------------------------------------------------------

(deftest style-clj-without-stdout-is-refused
  ;; F14 — FIXED by RC3b (C1.1, item 5). `--style clj` is an output-mode
  ;; flag; combined with an in-place write it used to replace a .m1clj file
  ;; with Clojure source, exit 0, and leave a file that no longer parses as
  ;; m1clj. It is now refused before any file is opened.
  (with-dir [d]
    (let [f (put! d "a.m1clj" dirty)
          {:keys [err exit]} (bb-meme "format" f "--style" "clj")]
      (is (= 1 exit) "refused")
      (is (str/includes? err "--style clj"))
      (is (str/includes? err "m1clj cannot read back"))
      (is (= dirty (txt f)) "F14: the file is byte-identical")
      (let [again (bb-meme "format" f "--stdout")]
        (is (= 0 (:exit again))
            "F14: the file is still readable by its own toolchain"))))
  (testing "--check does not license it either — a check run must be meaningful"
    (with-dir [d]
      (let [f (put! d "a.m1clj" dirty)
            {:keys [exit]} (bb-meme "format" f "--style" "clj" "--check")]
        (is (= 1 exit))
        (is (= dirty (txt f))))))
  (testing "clj-lang is allowed: its canonical output IS Clojure"
    (with-dir [d]
      (let [f (put! d "a.clj" "(defn   foo   [x]   (+ x 1))\n")
            {:keys [exit]} (bb-meme "format" f "--style" "clj")]
        (is (= 0 exit) "the refusal is lang-aware, not a blanket ban")
        (is (= "(defn foo [x] (+ x 1))\n" (txt f)))))))

(deftest style-clj-with-stdout-leaves-the-file-alone
  (with-dir [d]
    (let [f (put! d "a.m1clj" dirty)
          {:keys [out exit]} (bb-meme "format" f "--style" "clj" "--stdout")]
      (is (= 0 exit))
      (is (str/includes? out "(defn foo [x] (+ x 1))"))
      (is (= dirty (txt f))))))

;; ---------------------------------------------------------------------------
;; D. Output-path collisions
;; ---------------------------------------------------------------------------

(deftest colliding-output-paths-fail-the-batch-before-any-write
  ;; F15 — FIXED by RC3b (C1.2). Several inputs mapping to one output path
  ;; used to be reported converted one by one, each overwriting the last,
  ;; exiting 0. The batch is now pre-flighted for collisions before the
  ;; first write, in both `process-files` and `transpile-m1clj`.
  (testing ".clj and .cljd both convert onto the same .m1clj"
    ;; m1clj has no extension hosted by `.cljd`, so it takes the primary one
    ;; and collides with the `.clj` sibling. (`.clj` and `.cljc` used to be
    ;; this row's collision; since H8 they convert to `.m1clj` and `.m1cljc`.)
    (with-dir [d]
      (put! d "foo.clj"  "(def marker :FROM-CLJ)\n")
      (put! d "foo.cljd" "(def marker :FROM-CLJD)\n")
      (let [{:keys [err exit]} (bb-meme "to-m1clj" d)]
        (is (= 1 exit) "F15: the batch fails")
        (is (str/includes? err "same output path"))
        (is (str/includes? err "foo.clj"))
        (is (str/includes? err "foo.cljd") "both colliding inputs are named")
        (is (= #{"foo.clj" "foo.cljd"} (names d))
            "F15: nothing was written — the failure is before the first spit"))))
  (testing ".clj and .cljc keep their host extensions, so they do not collide (H8)"
    (with-dir [d]
      (put! d "foo.clj"  "(def marker :FROM-CLJ)\n")
      (put! d "foo.cljc" "(def marker :FROM-CLJC)\n")
      (let [{:keys [exit]} (bb-meme "to-m1clj" d)]
        (is (= 0 exit))
        (is (= #{"foo.clj" "foo.cljc" "foo.m1clj" "foo.m1cljc"} (names d))))))
  (testing "transpile has its own write loop, and its own pre-flight"
    ;; `transpile-m1clj` is a separate loop from `process-files`, so RC3b
    ;; item 4 has two sites. An implementer who pre-flights only
    ;; `process-files` passes every other row in this file.
    (with-dir [src]
      (with-dir [out]
        (put! src "foo.m1clj" "def(marker :FROM-M1CLJ)\n")
        (put! src "foo.meme"  "def(marker :FROM-MEME)\n")
        (let [{:keys [err exit]} (bb-meme "transpile" src "--out" out)]
          (is (= 1 exit) "F15: the batch fails")
          (is (str/includes? err "same output path"))
          (is (empty? (names out)) "F15: the out dir stayed empty")))))
  (testing "the same file listed twice is one input, not a collision"
    ;; The reason the pre-flight de-duplicates by canonical path first:
    ;; overlapping inputs (`src/ src/a.m1clj`, or a path repeated) are a
    ;; user convenience, not a destructive write.
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            {:keys [out exit]} (bb-meme "to-clj" a a "--stdout")]
        (is (= 0 exit))
        (is (= "(defn foo [x] (+ x 1))\n" out) "converted once, not twice")
        (is (= #{"a.m1clj"} (names d)))))
    (testing "and it writes, rather than reporting a collision with itself"
      (with-dir [d]
        (let [a (put! d "a.m1clj" dirty)
              {:keys [out exit]} (bb-meme "to-clj" a a)]
          (is (= 0 exit))
          (is (str/includes? out "1 file(s), 1 converted"))
          (is (= #{"a.m1clj" "a.clj"} (names d)))))))
  (testing "a directory and a file inside it overlap without colliding"
    (with-dir [d]
      (put! d "a.m1clj" dirty)
      (let [{:keys [out exit]} (bb-meme "format" d (io/file d "a.m1clj"))]
        (is (= 0 exit))
        (is (str/includes? out "1 file(s), 1 formatted"))
        (is (= clean (txt (io/file d "a.m1clj"))))))))

;; ---------------------------------------------------------------------------
;; E. Mixed-lang inputs
;; ---------------------------------------------------------------------------

(deftest format-over-a-mixed-lang-directory-says-what-it-skipped
  ;; No finding id; found while validating RC3b and brought into its scope.
  ;; PARTIALLY FIXED by RC3b (C1.1): one invocation still resolves exactly
  ;; one lang, so the sibling guest's files are still not formatted — but
  ;; the run now names them on stderr instead of behaving as if they were
  ;; not there. The exit code is deliberately left at 0: which lang a
  ;; directory walk covers is a dispatch question, and turning "you have a
  ;; mixed tree" into a build failure is a policy change, not a write-path
  ;; fix. Revisit it with per-file lang dispatch, not here.
  (with-dir [d]
    (let [m1 (put! d "d1.m1clj" dirty)
          c1 (put! d "d2.clj"   "(defn   d2   [x]   (+ x 1))\n")
          c2 (put! d "d3.clj"   "(defn   d3   [x]   (+ x 1))\n")
          m2 (put! d "d4.m1clj" dirty)
          {:keys [out err exit]} (bb-meme "format" d)]
      (is (= 0 exit) "still succeeds")
      (is (= "2 file(s), 2 formatted"
             (str/trim (last (remove str/blank? (str/split-lines out)))))
          "counts only the .m1clj files")
      (is (str/includes? err "skipped 2 file(s) belonging to another lang")
          "the skip is no longer silent")
      (is (str/includes? err "d2.clj") "and each skipped file is named")
      (is (str/includes? err "d3.clj"))
      (is (= clean (txt m1)))
      (is (= clean (txt m2)))
      (is (= "(defn   d2   [x]   (+ x 1))\n" (txt c1)) "skipped, and said so")
      (is (= "(defn   d3   [x]   (+ x 1))\n" (txt c2)) "skipped, and said so")))
  (testing "a file of no registered lang stays quiet — it is not the user's mistake"
    (with-dir [d]
      (put! d "a.m1clj" dirty)
      (put! d "README.md" "# hi\n")
      (let [{:keys [err exit]} (bb-meme "format" d)]
        (is (= 0 exit))
        (is (not (str/includes? err "README.md")))))))

(deftest lang-is-resolved-from-the-first-of-several-positionals
  ;; FIXED by RC3b (C1.1) — the root of the row above. `collect-file-args`
  ;; used to drop `:file` whenever there were two or more positionals, so
  ;; `get-lang` saw nil, fell through to the default guest, and extension
  ;; dispatch never happened: `format a.clj b.clj` reported "No matching
  ;; files found." and exited 1 while `format a.clj` worked. Multi-file
  ;; .clj formatting was impossible, not merely partial. `:file` is now
  ;; kept alongside `:files` and holds the first input.
  (with-dir [d]
    (let [a (put! d "a.clj" "(defn   a   [x]   x)\n")
          b (put! d "b.clj" "(defn   b   [x]   x)\n")
          two (bb-meme "format" a b)]
      (is (= 0 (:exit two)))
      (is (str/includes? (:out two) "2 file(s), 2 formatted"))
      (is (= "(defn a [x] x)\n" (txt a)))
      (is (= "(defn b [x] x)\n" (txt b))))
    ;; One at a time still works — the control that made this a bug.
    (let [a (put! d "a.clj" "(defn   a   [x]   x)\n")
          one (bb-meme "format" a)]
      (is (= 0 (:exit one)))
      (is (= "(defn a [x] x)\n" (txt a))))))

;; ---------------------------------------------------------------------------
;; F. A failure mid-batch
;; ---------------------------------------------------------------------------

(deftest a-failing-file-does-not-stop-the-batch-or-get-partially-written
  (with-dir [d]
    (let [good1 (put! d "a_good.m1clj" dirty)
          bad   (put! d "b_bad.m1clj"  "defn(bad [x] (+ x 1))\n")
          good2 (put! d "c_good.m1clj" dirty)
          bad-before (raw bad)
          {:keys [out err exit]} (bb-meme "format" d)]
      (is (= 1 exit))
      (is (str/includes? out "3 file(s), 2 formatted, 1 failed"))
      (is (= clean (txt good1))   "the good files are written")
      (is (= clean (txt good2)))
      (is (= bad-before (raw bad)) "the failing file is left byte-identical")
      (is (str/includes? err "Bare parentheses not allowed"))
      ;; FIXED by RC3b (C1.1). A directory run used to emit anonymous
      ;; `Error:` blocks; with three files failing you could not tell which
      ;; was which. `process-one` now prints `path` at the catch site.
      (is (str/includes? err "b_bad.m1clj")
          "the error message names the file it came from")
      (is (not (str/includes? err "a_good.m1clj"))
          "and only the file that actually failed"))))

;; ---------------------------------------------------------------------------
;; G. Preambles and form-less files
;; ---------------------------------------------------------------------------

(deftest shebang-with-a-form-survives-and-is-idempotent
  (with-dir [d]
    (let [f (put! d "a.m1clj" (str "#!/usr/bin/env bb\n" dirty))]
      (is (= 0 (:exit (bb-meme "format" f))))
      (is (= (str "#!/usr/bin/env bb\n" clean) (txt f)))
      (is (= 0 (:exit (bb-meme "format" f))))
      (is (= (str "#!/usr/bin/env bb\n" clean) (txt f)) "second pass is a no-op"))))

(deftest a-form-less-file-keeps-its-preamble-exactly-once
  ;; F18 — FIXED by RC3b (C1.3 plus the three sovereign guest edits). The
  ;; duplication used to be unbounded: each run appended another copy until
  ;; the file stopped parsing, at which point the formatter refused to touch
  ;; the file it had corrupted and left it corrupt. Each guest's `format-*`
  ;; now returns the preamble-STRIPPED body from its no-forms branch, and
  ;; `render-output` hands the transform that body rather than the raw
  ;; source, so the preamble is emitted by exactly one place.
  (testing "shebang only"
    (with-dir [d]
      (let [f (put! d "a.m1clj" "#!/usr/bin/env bb\n")]
        (bb-meme "format" f)
        (is (= "#!/usr/bin/env bb\n" (txt f)) "unchanged after one pass")
        (bb-meme "format" f)
        (is (= "#!/usr/bin/env bb\n" (txt f)) "and after two")
        (let [{:keys [exit]} (bb-meme "format" f)]
          (is (= 0 exit) "the file still parses, so a third pass succeeds")
          (is (= "#!/usr/bin/env bb\n" (txt f)))))))
  (testing "BOM only — F18 was not shebang-specific, and neither is the fix"
    (with-dir [d]
      (let [f (put-bytes! d "a.m1clj" bom)]
        (bb-meme "format" f)
        (is (= bom (raw f)) "the BOM survives exactly once")
        (bb-meme "format" f)
        (is (= bom (raw f)) "and does not grow"))))
  (testing "BOM and shebang together, in that order"
    (with-dir [d]
      (let [f (put-bytes! d "a.m1clj"
                          (concat bom (map int "#!/usr/bin/env bb\n")))
            before (raw f)]
        (bb-meme "format" f)
        (is (= before (raw f)))
        (bb-meme "format" f)
        (is (= before (raw f)))))))

(deftest the-preamble-is-not-duplicated-on-stdout-either
  ;; F18 — FIXED by RC3b, and this is the row that constrained the fix.
  ;; Item 3 of the plan derives preamble preservation from
  ;; `(= path out-path)`, but the duplication happened inside
  ;; `(str preamble (transform src))`, before any path comparison could
  ;; matter — so a fix keyed purely on path equality would have left
  ;; `--stdout` wrong. The root fix is that the transform is handed the
  ;; preamble-stripped BODY and each guest's no-forms branch returns that
  ;; body, which holds on every output path.
  (with-dir [d]
    (let [f (put! d "a.m1clj" "#!/usr/bin/env bb\n")
          before (raw f)
          {:keys [out exit]} (bb-meme "format" f "--stdout")]
      (is (= 0 exit))
      (is (= "#!/usr/bin/env bb\n" out)
          "F18: emitted once on a path that can never equal the input path")
      (is (= before (raw f)) "--stdout still writes nothing")))
  (testing "and --stdout prints exactly what a write would have put on disk"
    (with-dir [d]
      (let [f (put! d "a.m1clj" (str "#!/usr/bin/env bb\n" dirty))
            printed (:out (bb-meme "format" f "--stdout"))]
        (bb-meme "format" f)
        (is (= printed (txt f))
            "one render, two consumers — the bytes cannot diverge")))))

(deftest a-form-less-file-gains-nothing-on-format
  ;; "F18b" — no finding id, FIXED by RC3b (C1.3). Distinct from F18 and
  ;; not covered by its description: a file with no forms and NO preamble
  ;; also grew, by one trailing newline per run, because `process-files`
  ;; appended "\n" to a transform result that for a form-less file was the
  ;; whole source including its own trailing newline. `render-output` now
  ;; appends the newline only when the render does not already end in one.
  ;; Files WITH a form were always idempotent, so the defect lived entirely
  ;; in the empty-children branch that RC3a's step (B) also touches.
  (doseq [[label content] [["empty"          ""]
                           ["whitespace"     "\n   \n\t\n"]
                           ["comments only"  "; one\n; two\n"]
                           ["discard only"   "#_a\n"]]]
    (testing label
      (with-dir [d]
        (let [f (put! d "a.m1clj" content)]
          (bb-meme "format" f)
          (is (= content (txt f)) "one pass is a no-op")
          (bb-meme "format" f)
          (is (= content (txt f)) "and so is the next")
          (is (= 0 (:exit (bb-meme "format" f "--check")))
              "--check agrees the file is already canonical"))))))

(deftest check-converges-on-a-form-less-file
  ;; F18 / F18b together — FIXED by RC3b. `--check` used to report the file
  ;; as needing reformatting, running `format` made it worse, and `--check`
  ;; reported it again: a CI gate on a repo containing a shebang-only script
  ;; failed permanently and could not be satisfied by running the formatter.
  (with-dir [d]
    (let [f (put! d "a.m1clj" "#!/usr/bin/env bb\n")
          before (raw f)]
      (is (= 0 (:exit (bb-meme "format" f "--check")))
          "already canonical — the check passes without anything being run")
      (is (= before (raw f)))
      (bb-meme "format" f)
      (is (= before (raw f)) "and formatting did not change it")
      (is (= 0 (:exit (bb-meme "format" f "--check")))
          "still clean afterwards"))))

(deftest crlf-is-normalized-to-lf
  ;; Characterization, not a finding: LF output is a defensible choice for a
  ;; canonicalizing formatter. Pinned because it means one `meme format` run
  ;; rewrites every line of a CRLF checkout, and nobody should discover that
  ;; from a diff.
  (with-dir [d]
    (let [f (put! d "a.m1clj" "println(\"a\")\r\nprintln(\"b\")\r\n")]
      (is (= 0 (:exit (bb-meme "format" f))))
      (is (not (str/includes? (txt f) "\r")) "every CR is gone"))))

;; ---------------------------------------------------------------------------
;; H. What `format` keeps in a file that does have forms
;; ---------------------------------------------------------------------------

(deftest format-keeps-discards-in-the-file
  ;; F1 CLOSED — RC3a, commits C1.4 and C1.5. This deftest asserted the
  ;; deletion until the printers stopped filtering `CljDiscard` out; it is
  ;; flipped here rather than removed, so the diff shows the behaviour
  ;; change on disk, which is what the tier is for.
  (with-dir [d]
    (let [f (put! d "a.m1clj" "defn(f [x]\n  #_dead-code\n  inc(x))\n")
          {:keys [exit]} (bb-meme "format" f)]
      (is (= 0 exit))
      ;; Since Phase 2 a discard is followed by what followed it in the
      ;; source: the line break after `#_dead-code` is kept.
      (is (= "defn( f [x]\n  #_dead-code\n  inc(x)\n)\n" (txt f)))
      (is (str/includes? (txt f) "#_dead-code")
          "F1: the commented-out form survives in the user's file")))
  (testing "a top-level discard survives too — that is the api bridge, step (B)"
    (with-dir [d]
      (let [f (put! d "a.m1clj" "#_a\nprintln(1)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (= "#_a\nprintln(1)\n" (txt f))
            "followed by the line break that followed it — not a blank line it never had"))))
  (testing "a comment in the same position still survives"
    (with-dir [d]
      (let [f (put! d "a.m1clj" "; a\nprintln(1)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (str/includes? (txt f) "; a")))))
  (testing "a STACKED discard keeps both operands on disk"
    ;; `#_#_ a b` is two discards. The AST carried only the second, so
    ;; `meme format` — in place by default — wrote the first one out of the
    ;; user's file. Asserted on the bytes, because that is where the loss was.
    (with-dir [d]
      (let [f (put! d "a.m1clj" "def(xs [#_#_ 1 2 3])\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (= "def( xs [#_#_1 2 3])\n" (txt f)))
        (is (= 0 (:exit (bb-meme "format" f "--check"))) "and --check agrees"))))
  (testing "a discard-only file is a fixed point, not an empty file"
    ;; It used to reach `format-*`'s no-forms branch because the printer
    ;; filtered the discard out and left no children. It is now printed.
    (with-dir [d]
      (let [f (put! d "a.m1clj" "#_a\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (= "#_a\n" (txt f)))
        (is (= 0 (:exit (bb-meme "format" f "--check"))) "and --check agrees")))))

(deftest format-keeps-trailing-comments-in-binding-vectors
  ;; F22 CLOSED — RC3a step (D), commit C1.5. The comment on the LAST
  ;; binding pair used to be deleted from disk while the one above it
  ;; survived; the original refutation of this finding tested a LEADING
  ;; comment, which always survived, which is why it looked refuted.
  ;; A slot renderer is reached directly from `slot->doc`, so the binding
  ;; vector's own leading and close trivia have to be re-attached there.
  (with-dir [d]
    (let [f (put! d "a.m1clj"
                  (str "let([a 1 ;; trailing a\n"
                       "     b 2 ;; trailing b\n"
                       "     ]\n"
                       "  a)\n"))
          {:keys [exit]} (bb-meme "format" f)
          after (txt f)]
      (is (= 0 exit))
      (is (str/includes? after ";; trailing a"))
      (is (str/includes? after ";; trailing b")
          "F22: the comment on the LAST binding pair survives")
      (is (= 0 (:exit (bb-meme "format" f "--check")))
          "and the result is a fixed point")))
  (testing "a comment before the closing bracket survives too"
    (with-dir [d]
      (let [f (put! d "a.m1clj" "let([a 1\n     ;; before close\n     ]\n  a)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (str/includes? (txt f) ";; before close"))))))

(deftest format-with-forms-is-idempotent
  ;; The invariant the tests above are the exceptions to. Whatever `format`
  ;; produces, running it again must be a no-op — this is what makes a
  ;; `--check` gate meaningful at all.
  (with-dir [d]
    (let [f (put! d "a.m1clj"
                  (str ";; leading comment\n"
                       "defn(calc [n]\n"
                       "  ;; inner comment\n"
                       "  let([a *(n 2) b +(a 1)]\n"
                       "    vector(a b)))\n"
                       "; trailing comment\n"))]
      (is (= 0 (:exit (bb-meme "format" f))))
      (let [pass1 (raw f)]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (= pass1 (raw f)) "second pass is byte-identical"))
      (is (= 0 (:exit (bb-meme "format" f "--check")))
          "and --check agrees the file is canonical"))))

;; ---------------------------------------------------------------------------
;; I. transpile
;; ---------------------------------------------------------------------------

(deftest transpile-writes-only-into-the-out-dir
  (with-dir [src]
    (with-dir [out]
      (let [a (put! src "a.m1clj" dirty)
            before (raw a)
            {:keys [exit]} (bb-meme "transpile" src "--out" out)]
        (is (= 0 exit))
        (is (= before (raw a)) "the source tree is untouched")
        (is (contains? (names out) "a.clj"))
        (is (= "(defn foo [x] (+ x 1))\n" (txt (io/file out "a.clj"))))))))

(deftest transpile-drops-the-preamble-instead-of-duplicating-it
  ;; The converse control for F18: `transpile` changes the extension, so it
  ;; deliberately drops the preamble rather than re-emitting it. Pinned so
  ;; that RC3b's rework of preamble handling — which moves the decision from
  ;; "which command is this" to "does the output path equal the input path"
  ;; — cannot accidentally start duplicating here.
  (testing "a preamble and a form"
    (with-dir [src]
      (with-dir [out]
        (put! src "a.m1clj" "#!/usr/bin/env bb\nprintln(1)\n")
        (is (= 0 (:exit (bb-meme "transpile" src "--out" out))))
        (is (= "(println 1)\n" (txt (io/file out "a.clj")))
            "the shebang is dropped exactly once, not re-emitted"))))
  (testing "a preamble and NO form — the branch F18 lives in"
    ;; This is the fixture that duplicates under `format`. Through
    ;; `transpile` it must stay dropped, not doubled.
    (with-dir [src]
      (with-dir [out]
        (put! src "a.m1clj" "#!/usr/bin/env bb\n")
        (is (= 0 (:exit (bb-meme "transpile" src "--out" out))))
        ;; Empty, as `to-clj` writes it: `transpile` runs through the same
        ;; loop since W41/W44, and an empty body gets no newline. Its own
        ;; loop wrote "\n".
        (is (= "" (txt (io/file out "a.clj")))
            "the shebang is dropped, not re-emitted")))))

;; ---------------------------------------------------------------------------
;; 2026-09-17 review — F1 and F2. Both delete the user's source from disk, and
;; both only reach disk through the real CLI: the library assertion in
;; `meme.regression.emit-test` / `m2clj-lang.printer-test` says the Doc is
;; right, not that `meme format` wrote it. These rows assert the FIXED
;; behaviour — they were measured red at 54c475a before B1 landed.
;; ---------------------------------------------------------------------------

(deftest format-keeps-a-discard-written-inside-a-metadata-prefix
  ;; 2026-09-17 F1 — FIXED by B1. At 54c475a each of these three files came
  ;; back with the discard gone: `def( ^:m x 1)` / `(def ^:m x 1)`. The AST
  ;; carried the `#_` all along as `:discard` trivia on the chain marker; the
  ;; metadata renderer emitted comments from those markers and nothing else.
  (doseq [[nm src] [["a.m1clj" "def(^#_dead :m x 1)\n"]
                    ["a.clj"   "(def ^#_dead :m x 1)\n"]
                    ["a.m2clj" "def(^#_dead :m x 1)\n"]]]
    (testing nm
      (with-dir [d]
        (let [f (put! d nm src)]
          (is (= 0 (:exit (bb-meme "format" f))))
          (is (str/includes? (txt f) "#_dead") "the discard was deleted from disk")
          (let [once (txt f)]
            (is (= 0 (:exit (bb-meme "format" f))))
            (is (= once (txt f)) "second pass is a no-op")))))))

(deftest format-keeps-a-comment-the-m2clj-quote-collapse-would-drop
  ;; 2026-09-17 F2 — FIXED by B1. At 54c475a `def(quote(y ;keep\n) 1)` came
  ;; back as `def( 'y 1)`. The collapse now declines when the outer node
  ;; carries close comments, and forwards the argument's own when it does not.
  (testing "a scalar argument — the comment was dropped with the outer paren"
    (with-dir [d]
      (let [f (put! d "b.m2clj" "def(quote(y ;keep\n) 1)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (str/includes? (txt f) ";keep") "the comment was deleted from disk")
        (let [once (txt f)]
          (is (= 0 (:exit (bb-meme "format" f))))
          (is (= once (txt f)) "second pass is a no-op")))))
  (testing "a list argument — the inner comment was replaced by the outer"
    (with-dir [d]
      (let [f (put! d "b.m2clj" "def(quote(f(y ;inner\n) ;outer\n) 1)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (str/includes? (txt f) ";inner"))
        (is (str/includes? (txt f) ";outer")))))
  (testing "with nothing to lose, the collapse still happens"
    (with-dir [d]
      (let [f (put! d "b.m2clj" "def(quote(y) 1)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (str/includes? (txt f) "'y"))))))
