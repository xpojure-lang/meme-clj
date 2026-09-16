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

  **This is a CHARACTERIZATION tier.** It pins what the CLI does *today*,
  including where that is destructive. Every test that asserts buggy
  behaviour carries a `CHARACTERIZATION — F<n>` comment naming the finding
  from `doc/review-2026-09.md`; the batch that fixes the finding flips the
  assertion in the same commit. A characterization test of a bug is green,
  so the all-tiers-green rule holds.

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

  Findings pinned here: F1, F2, F14, F15, F18, F22. Four more defects were
  found while measuring and have no finding id yet — each is tagged
  `CHARACTERIZATION — no finding id` in place, so `grep` finds all of them
  and this sentence cannot drift out of date."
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
      ;; CHARACTERIZATION — no finding id. The summary reuses the verb
      ;; "formatted" for "passed the check", so the summary line cannot be
      ;; used to tell a check run from a write run. RC3b routes --check
      ;; through a render closure that reaches no writer; the wording
      ;; should follow.
      (is (str/includes? out "1 file(s), 1 formatted")))))

(deftest check-on-a-directory-writes-nothing
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          b (put! d "b.m1clj" clean)
          {:keys [out exit]} (bb-meme "format" d "--check")]
      (is (= 1 exit))
      (is (str/includes? out "would reformat"))
      (is (= dirty (txt a)))
      (is (= clean (txt b))))))

(deftest check-after-the-second-positional-is-lost-and-both-files-are-rewritten
  ;; CHARACTERIZATION — F2, critical. The flag is dropped, the files are
  ;; rewritten, and the command exits 0. A CI job doing
  ;; `meme format src/*.m1clj --check` reports success while mutating the
  ;; working tree. RC3b (commit C1.1) closes it.
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          b (put! d "b.m1clj" dirty)
          {:keys [out exit]} (bb-meme "format" a b "--check")]
      (is (= 0 exit)               "F2: exits 0 despite files needing reformat")
      (is (not (str/includes? out "would reformat")))
      (is (str/includes? out "2 file(s), 2 formatted"))
      (is (= clean (txt a))        "F2: --check rewrote the file")
      (is (= clean (txt b))        "F2: --check rewrote the file"))))

(deftest check-before-the-second-positional-is-honored
  ;; The boundary, measured — F2's own wording is exact: a flag is lost when
  ;; it comes after the SECOND positional, not merely after the last one.
  ;; With three files, `format a b --check c` loses it too (pinned below).
  ;; Whoever fixes F2 must keep the two honored orders working, so each one
  ;; asserts the positive signal and not just "exit 1 and nothing written" —
  ;; a parse failure produces that too.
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

(deftest check-in-the-middle-of-three-positionals-is-also-lost
  ;; CHARACTERIZATION — F2. The discriminating case. It rules out the
  ;; narrower rule "only a trailing flag is lost", which `format a --check b`
  ;; above would otherwise suggest and which a fix could satisfy while
  ;; leaving this broken.
  (with-dir [d]
    (let [a (put! d "a.m1clj" dirty)
          b (put! d "b.m1clj" dirty)
          c (put! d "c.m1clj" dirty)
          {:keys [out exit]} (bb-meme "format" a b "--check" c)]
      (is (= 0 exit))
      (is (str/includes? out "3 file(s), 3 formatted"))
      (is (= clean (txt a)))
      (is (= clean (txt b)))
      (is (= clean (txt c))))))

;; ---------------------------------------------------------------------------
;; B. The whole lost-flag class, not just `format --check`
;; ---------------------------------------------------------------------------

(deftest stdout-after-the-second-positional-is-lost-on-every-converter
  ;; CHARACTERIZATION — F2. `--check` is the harmful instance; the cause is
  ;; shared by `file-spec`, which `to-clj`, `from-meme`, `to-m1clj`,
  ;; `from-clj` and `to-m2clj` all use. Fixing only `format` closes the
  ;; repro and leaves the class open, so each converter gets a row.
  (testing "to-clj writes .clj files instead of printing"
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            b (put! d "b.m1clj" dirty)
            {:keys [out exit]} (bb-meme "to-clj" a b "--stdout")]
        (is (= 0 exit))
        (is (str/includes? out "2 file(s), 2 converted"))
        (is (= #{"a.m1clj" "b.m1clj" "a.clj" "b.clj"} (names d))
            "F2: --stdout was ignored and two files were written"))))
  (testing "to-m1clj writes .m1clj files instead of printing"
    (with-dir [d]
      (let [a (put! d "a.clj" "(defn foo [x] (+ x 1))\n")
            b (put! d "b.clj" "(defn bar [y] (* y 2))\n")
            {:keys [exit]} (bb-meme "to-m1clj" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.clj" "b.clj" "a.m1clj" "b.m1clj"} (names d))))))
  (testing "to-m2clj writes .m2clj files instead of printing"
    (with-dir [d]
      (let [a (put! d "a.clj" "(defn foo [x] (+ x 1))\n")
            b (put! d "b.clj" "(defn bar [y] (* y 2))\n")
            {:keys [exit]} (bb-meme "to-m2clj" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.clj" "b.clj" "a.m2clj" "b.m2clj"} (names d))))))
  (testing "from-meme, the to-clj alias, does the same"
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            b (put! d "b.m1clj" dirty)
            {:keys [exit]} (bb-meme "from-meme" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.m1clj" "b.m1clj" "a.clj" "b.clj"} (names d))))))
  (testing "from-clj, the to-m1clj alias, does the same"
    (with-dir [d]
      (let [a (put! d "a.clj" "(defn foo [x] (+ x 1))\n")
            b (put! d "b.clj" "(defn bar [y] (* y 2))\n")
            {:keys [exit]} (bb-meme "from-clj" a b "--stdout")]
        (is (= 0 exit))
        (is (= #{"a.clj" "b.clj" "a.m1clj" "b.m1clj"} (names d))))))
  (testing "format rewrites in place instead of printing"
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            b (put! d "b.m1clj" dirty)
            {:keys [exit]} (bb-meme "format" a b "--stdout")]
        (is (= 0 exit))
        (is (= clean (txt a)))
        (is (= clean (txt b)))))))

(deftest out-after-the-second-positional-is-lost-on-transpile-and-compile
  ;; CHARACTERIZATION — F2, the other half of the class. `transpile`,
  ;; `compile` and `build` are standalone dispatch entries that do not share
  ;; `file-spec`, so an implementer who fixes `file-spec` and `format` closes
  ;; every row above and leaves these three broken. With two positionals the
  ;; `--out` directory is ignored and the output lands in the default
  ;; `target/m1clj` instead.
  (doseq [cmd ["transpile" "compile"]]
    (testing cmd
      (with-dir [src]
        (with-dir [out]
          (let [a (put! src "wp_a.m1clj" dirty)
                b (put! src "wp_b.m1clj" dirty)
                default-dir (io/file "target" "m1clj")
                produced (mapv #(io/file default-dir %) ["wp_a.clj" "wp_b.clj"])]
            (try
              (let [{:keys [out exit]} (bb-meme cmd a b "--out" out)]
                (is (= 0 exit))
                (is (str/includes? out "target/m1clj")
                    "F2: --out was ignored and the default dir was used")
                (is (every? #(.exists ^File %) produced)))
              (is (empty? (names out)) "F2: the requested --out dir stayed empty")
              (finally
                ;; `target/` is the documented, gitignored default output
                ;; root. Remove only what this test put there, and the dir
                ;; itself if we were the ones who created it.
                (doseq [^File f produced] (.delete f))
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

(deftest style-clj-without-stdout-writes-clojure-into-the-m1clj-file
  ;; CHARACTERIZATION — F14. `--style clj` is an output-mode flag; combined
  ;; with an in-place write it replaces a .m1clj file with Clojure source,
  ;; exits 0, and the result no longer parses as m1clj. RC3b (commit C1.1,
  ;; item 5) refuses `--style clj` without `--stdout`.
  (with-dir [d]
    (let [f (put! d "a.m1clj" dirty)
          {:keys [exit]} (bb-meme "format" f "--style" "clj")]
      (is (= 0 exit) "F14: exits 0")
      (is (= "(defn foo [x] (+ x 1))\n" (txt f))
          "F14: Clojure S-expressions written into a .m1clj file")
      (let [again (bb-meme "format" f "--stdout")]
        (is (= 1 (:exit again))
            "F14: the tool can no longer read the file it just wrote")
        (is (str/includes? (:err again) "Bare parentheses not allowed"))))))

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

(deftest colliding-output-paths-silently-destroy-all-but-one-conversion
  ;; CHARACTERIZATION — F15. Several inputs map to one output path; each is
  ;; reported converted, each overwrites the last, and the command exits 0.
  ;; RC3b (commit C1.2) pre-flights the batch for collisions before any
  ;; write, in both `process-files` and `transpile-m1clj`.
  (testing ".clj and .cljc both convert onto the same .m1clj"
    (with-dir [d]
      (put! d "foo.clj"  "(def marker :FROM-CLJ)\n")
      (put! d "foo.cljc" "(def marker :FROM-CLJC)\n")
      (let [{:keys [out exit]} (bb-meme "to-m1clj" d)]
        (is (= 0 exit) "F15: no warning, no failure")
        (is (str/includes? out "2 file(s), 2 converted")
            "F15: both reported converted")
        (is (= #{"foo.clj" "foo.cljc" "foo.m1clj"} (names d))
            "F15: only one output file exists")
        (let [survivor (txt (io/file d "foo.m1clj"))
              markers (filter #(str/includes? survivor %) [":FROM-CLJ)" ":FROM-CLJC)"])]
          (is (= 1 (count markers))
              (str "F15: one of two conversions was destroyed; file holds " (pr-str survivor)))))))
  (testing "transpile has its own write loop, and its own collision"
    ;; `transpile-m1clj` is a separate loop from `process-files`, so RC3b
    ;; item 4 has two sites. An implementer who pre-flights only
    ;; `process-files` passes every other row in this file.
    (with-dir [src]
      (with-dir [out]
        (put! src "foo.m1clj" "def(marker :FROM-M1CLJ)\n")
        (put! src "foo.meme"  "def(marker :FROM-MEME)\n")
        (let [{:keys [exit]} (bb-meme "transpile" src "--out" out)]
          (is (= 0 exit) "F15: no warning, no failure")
          (is (= #{"foo.clj"} (names out)) "F15: two inputs, one output file")
          (let [survivor (txt (io/file out "foo.clj"))
                markers (filter #(str/includes? survivor %) [":FROM-M1CLJ)" ":FROM-MEME)"])]
            (is (= 1 (count markers))
                (str "F15: one of two transpiles was destroyed; file holds "
                     (pr-str survivor))))))))
  (testing "the same file listed twice writes the output twice"
    (with-dir [d]
      (let [a (put! d "a.m1clj" dirty)
            {:keys [out exit]} (bb-meme "to-clj" a a "--stdout")]
        (is (= 0 exit))
        (is (str/includes? out "2 file(s), 2 converted"))
        (is (= #{"a.m1clj" "a.clj"} (names d)))))))

;; ---------------------------------------------------------------------------
;; E. Mixed-lang inputs
;; ---------------------------------------------------------------------------

(deftest format-over-a-mixed-lang-directory-silently-skips-the-other-guest
  ;; CHARACTERIZATION — no finding id; found while validating RC3b and
  ;; brought into its scope. A CI gate over a mixed tree reports success
  ;; while checking half the files.
  (with-dir [d]
    (let [m1 (put! d "d1.m1clj" dirty)
          c1 (put! d "d2.clj"   "(defn   d2   [x]   (+ x 1))\n")
          c2 (put! d "d3.clj"   "(defn   d3   [x]   (+ x 1))\n")
          m2 (put! d "d4.m1clj" dirty)
          {:keys [out exit]} (bb-meme "format" d)]
      (is (= 0 exit) "reports success")
      (is (= "2 file(s), 2 formatted"
             (str/trim (last (remove str/blank? (str/split-lines out)))))
          "counts only the .m1clj files")
      (is (not (str/includes? out "d2.clj")) "and never mentions the skipped ones")
      (is (not (str/includes? out "d3.clj")))
      (is (= clean (txt m1)))
      (is (= clean (txt m2)))
      (is (= "(defn   d2   [x]   (+ x 1))\n" (txt c1)) "silently skipped")
      (is (= "(defn   d3   [x]   (+ x 1))\n" (txt c2)) "silently skipped"))))

(deftest lang-is-resolved-only-from-a-single-positional
  ;; CHARACTERIZATION — the root of the row above, and stronger than
  ;; "mixed-lang files are skipped". `collect-file-args` drops `:file`
  ;; whenever there are two or more positionals, so `get-lang` falls
  ;; through to the default lang and extension dispatch never happens.
  ;; Formatting two .clj files at once is therefore impossible.
  (with-dir [d]
    (let [a (put! d "a.clj" "(defn   a   [x]   x)\n")
          b (put! d "b.clj" "(defn   b   [x]   x)\n")
          two (bb-meme "format" a b)]
      (is (= 1 (:exit two)))
      (is (str/includes? (:out two) "No matching files found."))
      (is (= "(defn   a   [x]   x)\n" (txt a)))
      (is (= "(defn   b   [x]   x)\n" (txt b))))
    ;; One at a time works fine, which is what makes this a bug and not a
    ;; missing feature.
    (let [a (io/file d "a.clj")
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
      ;; CHARACTERIZATION — no finding id. A directory run emits anonymous
      ;; `Error:` blocks; with three files failing you cannot tell which is
      ;; which. RC3b prints `path` at the `process-one` catch site.
      (is (not (str/includes? err "b_bad.m1clj"))
          "the error message does not name the file"))))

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

(deftest a-form-less-file-multiplies-its-preamble-on-every-format
  ;; CHARACTERIZATION — F18, and worse than the finding records. The
  ;; duplication is unbounded: each run appends another copy until the file
  ;; stops parsing, at which point the formatter refuses to touch the file
  ;; it corrupted and leaves it in the corrupt state.
  (testing "shebang only"
    (with-dir [d]
      (let [f (put! d "a.m1clj" "#!/usr/bin/env bb\n")]
        (bb-meme "format" f)
        (is (= "#!/usr/bin/env bb\n#!/usr/bin/env bb\n\n" (txt f)) "F18: doubled")
        (bb-meme "format" f)
        (is (= (str "#!/usr/bin/env bb\n" "#!/usr/bin/env bb\n" "#!/usr/bin/env bb\n" "\n\n")
               (txt f))
            "F18: tripled")
        (let [{:keys [err exit]} (bb-meme "format" f)]
          (is (= 1 exit) "F18: the third pass can no longer parse what the second wrote")
          (is (str/includes? err "Unexpected token"))))))
  (testing "BOM only — F18 is not shebang-specific"
    (with-dir [d]
      (let [f (put-bytes! d "a.m1clj" bom)]
        (bb-meme "format" f)
        (is (= (vec (concat bom bom [0x0A])) (raw f)) "F18: the BOM doubled")))))

(deftest the-preamble-is-duplicated-on-stdout-too
  ;; CHARACTERIZATION — F18. This is the row that constrains the fix.
  ;; RC3b item 3 derives preamble preservation from `(= path out-path)`,
  ;; but the duplication happens inside `(str preamble (transform src))`
  ;; in `process-files`, before any path comparison can matter. A fix keyed
  ;; purely on path equality leaves `--stdout` wrong.
  (with-dir [d]
    (let [f (put! d "a.m1clj" "#!/usr/bin/env bb\n")
          before (raw f)
          {:keys [out exit]} (bb-meme "format" f "--stdout")]
      (is (= 0 exit))
      (is (= "#!/usr/bin/env bb\n#!/usr/bin/env bb\n\n" out)
          "F18: doubled on a path that can never equal the input path")
      (is (= before (raw f)) "--stdout still writes nothing"))))

(deftest a-form-less-file-gains-a-newline-on-every-format
  ;; CHARACTERIZATION — no finding id ("F18b"). Distinct from F18 and not
  ;; covered by its description: a file with no forms and NO preamble still
  ;; grows by one trailing newline per run. `process-files` appends "\n" to
  ;; the transform result, and for a form-less file the transform returns
  ;; the whole source including its own trailing newline. Files WITH a form
  ;; are idempotent, so the defect lives entirely in the empty-children
  ;; branch that RC3a's step (B) also touches.
  (doseq [[label content] [["empty"          ""]
                           ["whitespace"     "\n   \n\t\n"]
                           ["comments only"  "; one\n; two\n"]
                           ["discard only"   "#_a\n"]]]
    (testing label
      (with-dir [d]
        (let [f (put! d "a.m1clj" content)]
          (bb-meme "format" f)
          (is (= (str content "\n") (txt f)) "one pass adds a newline")
          (bb-meme "format" f)
          (is (= (str content "\n\n") (txt f)) "and another"))))))

(deftest check-never-converges-on-a-form-less-file
  ;; CHARACTERIZATION — F18 / F18b together. `--check` reports the file
  ;; needs reformatting, running `format` makes it worse, and `--check`
  ;; reports it again. A CI gate on a repo containing a shebang-only script
  ;; fails permanently and cannot be satisfied by running the formatter.
  (with-dir [d]
    (let [f (put! d "a.m1clj" "#!/usr/bin/env bb\n")]
      (is (= 1 (:exit (bb-meme "format" f "--check"))))
      (bb-meme "format" f)
      (is (= 1 (:exit (bb-meme "format" f "--check")))
          "still dirty after formatting"))))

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
;; H. What `format` deletes from a file that does have forms
;; ---------------------------------------------------------------------------

(deftest format-deletes-discards-from-the-file
  ;; CHARACTERIZATION — F1, critical, on disk. RC3a (commits C1.4, C1.5)
  ;; closes it. Note what survives: comments in the same position are kept,
  ;; so this is not "the formatter drops trivia", it is specifically `#_`.
  (with-dir [d]
    (let [f (put! d "a.m1clj" "defn(f [x]\n  #_dead-code\n  inc(x))\n")
          {:keys [exit]} (bb-meme "format" f)]
      (is (= 0 exit))
      (is (= "defn( f [x] inc(x))\n" (txt f)))
      (is (not (str/includes? (txt f) "#_dead-code"))
          "F1: the commented-out form is gone from the user's file")))
  (testing "a top-level discard goes too, once the file has a real form"
    (with-dir [d]
      (let [f (put! d "a.m1clj" "#_a\nprintln(1)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (= "println(1)\n" (txt f))))))
  (testing "a comment in the same position survives — the loss is specific to #_"
    (with-dir [d]
      (let [f (put! d "a.m1clj" "; a\nprintln(1)\n")]
        (is (= 0 (:exit (bb-meme "format" f))))
        (is (str/includes? (txt f) "; a"))))))

(deftest format-deletes-trailing-comments-from-binding-vectors
  ;; CHARACTERIZATION — F22, critical, on disk. Promoted from the review's
  ;; refuted list: the original refutation tested a LEADING comment, which
  ;; does survive. A comment trailing the last binding pair, and a comment
  ;; before the closing bracket, are both deleted. RC3a step (D), commit
  ;; C1.5.
  (with-dir [d]
    (let [f (put! d "a.m1clj"
                  (str "let([a 1 ;; trailing a\n"
                       "     b 2 ;; trailing b\n"
                       "     ]\n"
                       "  a)\n"))
          {:keys [exit]} (bb-meme "format" f)
          after (txt f)]
      (is (= 0 exit))
      (is (str/includes? after ";; trailing a") "the first one survives, relocated")
      (is (not (str/includes? after ";; trailing b"))
          "F22: the comment on the LAST binding pair is deleted from the file"))))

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
        (is (= "\n" (txt (io/file out "a.clj")))
            "the shebang is dropped, not re-emitted")))))
