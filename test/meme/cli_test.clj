(ns meme.cli-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [meme.cli :as cli]
            [meme.registry :as registry]
            [meme.tools.host :as host])
  (:import [java.io File]))

(deftest lang-file-pred-test
  (let [lang-file-pred #'cli/lang-file-pred
        m1clj-pred (lang-file-pred {:extension ".m1clj"
                                    :extensions [".m1cljc" ".m1cljj" ".m1cljs"
                                                 ".meme" ".memec" ".memej" ".memejs"]})
        m2clj-pred (lang-file-pred {:extension ".m2clj"
                                    :extensions [".m2cljc"]})
        clj-pred   (lang-file-pred {:extension ".clj" :extensions [".cljc"]})]
    (testing "matches the lang's primary extension"
      (is (true? (m1clj-pred "foo.m1clj")))
      (is (true? (m1clj-pred "path/to/bar.m1clj")))
      (is (true? (m1clj-pred "/absolute/path.m1clj"))))
    (testing "matches the lang's secondary extensions"
      (is (true? (m1clj-pred "foo.m1cljc")))
      (is (true? (m1clj-pred "foo.m1cljs")))
      (is (true? (m1clj-pred "foo.meme"))))
    (testing "rejects sibling-guest files — single-lang model"
      (is (false? (m1clj-pred "foo.m2clj")))
      (is (false? (m2clj-pred "foo.m1clj")))
      (is (false? (clj-pred "foo.m1clj"))))
    (testing "rejects unrelated extensions"
      (is (false? (m1clj-pred "foo.txt")))
      (is (false? (m1clj-pred "foo.memes")))
      (is (false? (m1clj-pred "m1clj"))))
    (testing "tolerates a lang-map with no extensions"
      (let [empty-pred (lang-file-pred {})]
        (is (false? (empty-pred "foo.anything")))))))

(deftest clj-file?-test
  (let [clj-file? #'cli/clj-file?]
    (testing "returns true for Clojure source files"
      (is (true? (clj-file? "foo.clj")))
      (is (true? (clj-file? "foo.cljc")))
      (is (true? (clj-file? "foo.cljs")))
      (is (true? (clj-file? "foo.cljx")))
      (is (true? (clj-file? "path/to/bar.clj"))))
    (testing "returns false for non-Clojure files"
      (is (false? (clj-file? "foo.txt")))
      (is (false? (clj-file? "foo.m1clj")))
      (is (false? (clj-file? "foo.meme")))
      (is (false? (clj-file? "foo.cljfoo")))
      (is (false? (clj-file? "clj"))))))

(deftest output-paths-follow-the-extension-table
  ;; Scar (H8, 2026-09-26 review). Every guest extension transpiled to `.clj`,
  ;; so a `.m1cljc` holding `#?(…)` became a `.clj` that `require` rejects
  ;; ("Conditional read not allowed") and `build` could not compile — and
  ;; this test pinned that mapping. Each lang map now names the host
  ;; extension of each guest extension; both directions derive from it.
  (testing "guest → host"
    (doseq [[in out] [["foo.m1clj" "foo.clj"]   ["path/to/bar.m1clj" "path/to/bar.clj"]
                      ["foo.m1cljc" "foo.cljc"] ["foo.m1cljs" "foo.cljs"] ["foo.m1cljj" "foo.clj"]
                      ["foo.meme" "foo.clj"]    ["foo.memec" "foo.cljc"]
                      ["foo.memej" "foo.clj"]   ["foo.memejs" "foo.cljs"]
                      ["foo.m2clj" "foo.clj"]   ["foo.m2cljc" "foo.cljc"] ["foo.m2cljs" "foo.cljs"]]]
      (is (= out (registry/host-path (second (registry/resolve-by-extension in)) in)) in)))
  (testing "host → guest"
    (let [m1 (registry/resolve-lang :m1clj)
          m2 (registry/resolve-lang :m2clj)]
      (doseq [[lang in out] [[m1 "foo.clj" "foo.m1clj"] [m1 "a/b.cljc" "a/b.m1cljc"] [m1 "foo.cljs" "foo.m1cljs"]
                             [m2 "foo.clj" "foo.m2clj"] [m2 "foo.cljc" "foo.m2cljc"] [m2 "foo.cljs" "foo.m2cljs"]
                             ;; No guest extension for this host: the primary one.
                             [m1 "foo.cljd" "foo.m1clj"]]]
        (is (= out (registry/guest-path lang in)) in)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: `run` used to call (slurp file) twice — once for exec, once in
;; the error path. A file that changed between reads (or was unreadable on the
;; second read) would either show stale content in the error or lose source
;; context entirely. Fix: read once, pass same source to both paths.
;; ---------------------------------------------------------------------------

(defn- write-temp-meme! [src]
  (let [f (File/createTempFile "m1clj-cli-test" ".m1clj")]
    (.deleteOnExit f)
    (spit f src)
    f))

(deftest a-script-chooses-its-exit-code-where-the-host-lets-it
  ;; Babashka's `:babashka/exit`. J1 asked the host for the key and then
  ;; looked the ex-data up in the key, `(some-> k (get data))`, so on
  ;; Babashka every such script exited 1. The JVM has no key, so no JVM run
  ;; saw it; `e2e.load-parity-test` runs it under `bb`. Here the host is
  ;; given Babashka's facts.
  (let [script-exit #'cli/script-exit
        e (ex-info "bye" {:babashka/exit 3})]
    (with-redefs [host/fact (fn [k] (get-in host/facts [:bb k]))]
      (is (= 3 (script-exit e)))
      (is (nil? (script-exit (ex-info "bye" {})))))
    (testing "a host with no key: nil, whatever the ex-data holds"
      (with-redefs [host/fact (fn [k] (get-in host/facts [:jvm k]))]
        (is (nil? (script-exit e)))))))

(deftest run-reads-source-once
  (testing "slurp is called exactly once when run succeeds"
    (let [f       (write-temp-meme! "println(\"ok\")")
          counter (atom 0)
          real-slurp slurp]
      (with-redefs [slurp (fn [arg] (swap! counter inc) (real-slurp arg))
                    cli/cli-exit! (fn [_] nil)]
        (cli/run {:file (.getAbsolutePath f)}))
      (is (= 1 @counter))))
  (testing "slurp is called exactly once when the lang throws"
    (let [f       (write-temp-meme! "undefined-symbol-xyz123(1)")
          counter (atom 0)
          real-slurp slurp
          err-buf (java.io.StringWriter.)]
      (with-redefs [slurp (fn [arg] (swap! counter inc) (real-slurp arg))
                    cli/cli-exit! (fn [_] nil)]
        (binding [*err* err-buf]
          (cli/run {:file (.getAbsolutePath f)})))
      (is (= 1 @counter))))
  (testing "error display uses source that was actually executed"
    (let [f       (write-temp-meme! "println(\"original\")")
          reads   (atom [])
          real-slurp slurp
          err-buf (java.io.StringWriter.)]
      (with-redefs [slurp (fn [arg]
                            (let [s (real-slurp arg)]
                              (swap! reads conj s)
                              s))
                    cli/cli-exit! (fn [_] nil)]
        ;; Run once, then rewrite file between exec and error formatting.
        ;; After fix: only one slurp, so this doesn't matter.
        ;; Before fix: two slurps, so the error would see the rewritten source.
        ;; We assert only one read occurred (= fix applied, no race window).
        (binding [*err* err-buf]
          (try (cli/run {:file (.getAbsolutePath f)})
               (catch Exception _ nil))))
      (is (<= (count @reads) 1)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: process-files and transpile-m1clj re-slurped the file in their
;; error handlers, even though src was already loaded inside the try.
;; The redundant read is wasteful and gives an inconsistent error context if
;; the file changes between reads.
;; Fix: hoist src above the inner try; reuse it in catch.
;; ---------------------------------------------------------------------------

(deftest format-reads-source-once
  (testing "successful format reads source exactly once"
    (let [f       (write-temp-meme! "println(\"ok\")")
          counter (atom 0)
          real-read @#'cli/read-utf8
          out-buf (java.io.StringWriter.)]
      (with-redefs [cli/read-utf8 (fn [arg] (swap! counter inc) (real-read arg))
                    cli/cli-exit! (fn [_] nil)]
        (binding [*out* out-buf]
          (cli/format-files {:file (.getAbsolutePath f) :stdout true})))
      (is (= 1 @counter))))
  (testing "format error path reads source exactly once"
    (let [f       (write-temp-meme! "(broken")
          counter (atom 0)
          real-read @#'cli/read-utf8
          err-buf (java.io.StringWriter.)]
      (with-redefs [cli/read-utf8 (fn [arg] (swap! counter inc) (real-read arg))
                    cli/cli-exit! (fn [_] nil)]
        (binding [*err* err-buf]
          (cli/format-files {:file (.getAbsolutePath f) :stdout true})))
      (is (= 1 @counter)))))

;; ---------------------------------------------------------------------------
;; Scar tissue: lang-specific commands previously matched ANY guest extension
;; (`guest-file?`) when walking inputs. A directory containing both .m1clj
;; and .m2clj files would silently route every file through the resolved
;; lang's :to-clj — misparsing sibling-guest content. Fix: filter inputs
;; to the resolved lang's own extensions (lang-file-pred).
;; ---------------------------------------------------------------------------

(deftest transpile-filters-by-resolved-lang
  (let [src-dir (doto (File/createTempFile "meme-mixed-src" "")
                  (.delete) (.mkdirs))
        out-dir (doto (File/createTempFile "meme-mixed-out" "")
                  (.delete) (.mkdirs))
        m1 (File. src-dir "a.m1clj")
        m2 (File. src-dir "b.m2clj")
        out-buf (java.io.StringWriter.)]
    (spit m1 "println(\"m1\")\n")
    (spit m2 "println(\"m2\")\n")
    (testing "default lang transpiles only its own extension; sibling guest is skipped"
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* out-buf]
          (cli/transpile-m1clj {:files [(.getAbsolutePath src-dir)]
                                :out (.getAbsolutePath out-dir)})))
      (is (.exists (File. out-dir "a.clj"))
          ".m1clj input is transpiled under the default (m1clj) lang")
      (is (not (.exists (File. out-dir "b.clj")))
          ".m2clj input must NOT be transpiled under the m1clj lang")
      (is (str/includes? (str out-buf) "1 file(s), 1 transpiled")))
    (testing "--lang m2clj transpiles only m2clj inputs"
      (let [out-dir2 (doto (File/createTempFile "meme-mixed-out2" "")
                       (.delete) (.mkdirs))
            buf2 (java.io.StringWriter.)]
        (with-redefs [cli/cli-exit! (fn [_] nil)]
          (binding [*out* buf2]
            (cli/transpile-m1clj {:files [(.getAbsolutePath src-dir)]
                                  :out (.getAbsolutePath out-dir2)
                                  :lang "m2clj"})))
        (is (.exists (File. out-dir2 "b.clj")))
        (is (not (.exists (File. out-dir2 "a.clj"))))
        (is (str/includes? (str buf2) "1 file(s), 1 transpiled"))))))

(deftest transpile-reads-source-once
  (testing "successful transpile reads source exactly once"
    (let [f       (write-temp-meme! "println(\"ok\")")
          out-dir (.getAbsolutePath
                    (doto (File/createTempFile "m1clj-cli-transpile" "")
                      (.delete)
                      (.mkdirs)))
          counter (atom 0)
          real-read @#'cli/read-utf8
          out-buf (java.io.StringWriter.)]
      (with-redefs [cli/read-utf8 (fn [arg] (swap! counter inc) (real-read arg))
                    cli/cli-exit! (fn [_] nil)]
        (binding [*out* out-buf]
          (cli/transpile-m1clj {:file (.getAbsolutePath f) :out out-dir})))
      (is (= 1 @counter))))
  (testing "transpile error path reads source exactly once"
    (let [f       (write-temp-meme! "(broken")
          out-dir (.getAbsolutePath
                    (doto (File/createTempFile "m1clj-cli-transpile-err" "")
                      (.delete)
                      (.mkdirs)))
          counter (atom 0)
          real-read @#'cli/read-utf8
          err-buf (java.io.StringWriter.)]
      (with-redefs [cli/read-utf8 (fn [arg] (swap! counter inc) (real-read arg))
                    cli/cli-exit! (fn [_] nil)]
        (binding [*err* err-buf]
          (cli/transpile-m1clj {:file (.getAbsolutePath f) :out out-dir})))
      (is (= 1 @counter)))))

(deftest lang-opts-test
  (let [lang-opts #'cli/lang-opts]
    (testing "removes CLI-specific keys"
      (is (= {} (lang-opts {:file "x" :files ["a"] :stdout true :check true :lang "m1clj"}))))
    (testing "preserves non-CLI keys"
      (is (= {:width 80 :style "canon"}
             (lang-opts {:file "x" :stdout true :width 80 :style "canon"}))))
    (testing "empty map passes through"
      (is (= {} (lang-opts {}))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: `--out ""` / `--out "  "` must fail fast with a clear message.
;; Without the guard, `(str "" sep rel)` resolves to `/rel`, so a blank --out
;; silently writes the output tree into the filesystem root. The validation
;; was duplicated across transpile and build; extracted into
;; `validate-out-dir!` so both commands share the same error path.
;; ---------------------------------------------------------------------------

(deftest out-dir-validation
  (testing "validate-out-dir! rejects blank strings"
    (let [validate! #'cli/validate-out-dir!
          out-buf   (java.io.StringWriter.)
          exit-code (atom nil)]
      (with-redefs [cli/cli-exit! (fn [code] (reset! exit-code code))]
        (binding [*err* out-buf]
          (validate! "")
          (validate! "   ")))
      (is (= 1 @exit-code) "empty or whitespace-only --out must trigger exit code 1")
      (is (str/includes? (str out-buf) "--out cannot be empty"))))
  (testing "validate-out-dir! accepts nil (use default) and non-blank strings"
    (let [validate! #'cli/validate-out-dir!
          exit-called? (atom false)]
      (with-redefs [cli/cli-exit! (fn [_] (reset! exit-called? true))]
        (validate! nil)
        (validate! "target/m1clj")
        (validate! "/absolute/path"))
      (is (false? @exit-called?)
          "nil and non-blank strings must not trigger exit"))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C1): transpile/build NPE'd on a bare filename with no
;; directory component. `(io/file "foo.m1clj").getParentFile` is nil, so the
;; relative-path root computation did `(.getCanonicalPath nil)` → NPE — and
;; the documented usage `meme transpile <file>` passes exactly that shape.
;; Fix: normalize to an absolute file before taking the parent.
;; ---------------------------------------------------------------------------

(deftest input-root-handles-bare-filename
  (let [input-root #'cli/input-root
        cwd (.getCanonicalPath (io/file "."))]
    (testing "bare filename (no dir component) yields cwd, not an NPE"
      (is (= cwd (input-root "bare-name-xyz.m1clj"))))
    (testing "single-segment dotted path yields cwd"
      (is (= cwd (input-root "./bar.m1clj"))))
    (testing "directory input yields the directory itself"
      (let [d (doto (File/createTempFile "meme-input-root" "") (.delete) (.mkdirs))]
        (.deleteOnExit d)
        (is (= (.getCanonicalPath d) (input-root (.getPath d))))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C3): build never cleaned its fixed staging dir (target/m1clj),
;; so a source deleted since the last build left an orphaned .clj that the
;; namespace scan still discovered and AOT-compiled. delete-tree! is the
;; recursive cleaner build now runs first.
;; ---------------------------------------------------------------------------

(deftest delete-tree-removes-dir-and-contents
  (let [delete-tree! #'cli/delete-tree!
        d   (doto (File/createTempFile "meme-deltree" "") (.delete) (.mkdirs))
        sub (doto (File. d "sub") (.mkdirs))]
    (spit (File. d "a.clj") "x")
    (spit (File. sub "b.clj") "y")
    (is (.exists d))
    (delete-tree! (.getPath d))
    (is (not (.exists d)) "directory and all contents removed"))
  (testing "no-op on a path that does not exist"
    (let [delete-tree! #'cli/delete-tree!]
      (is (nil? (delete-tree! "/no/such/meme/path/here"))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C4): format silently accepted any --style and fell through to
;; canon, so `--style cannon` (typo) produced canonical output with exit 0.
;; ---------------------------------------------------------------------------

(deftest format-rejects-unknown-style
  (testing "unknown --style exits 1 with a message listing the valid styles"
    (let [f    (write-temp-meme! "println(\"ok\")")
          exit (atom nil)
          err  (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [c] (reset! exit c)
                                    (throw (ex-info "stop" {::stop true})))]
        (binding [*err* err]
          (try (cli/format-files {:file (.getAbsolutePath f) :style "cannon" :stdout true})
               (catch clojure.lang.ExceptionInfo e
                 (when-not (::stop (ex-data e)) (throw e))))))
      (is (= 1 @exit))
      (is (str/includes? (str err) "unknown --style"))
      (is (str/includes? (str err) "canon"))))
  (testing "a valid --style passes validation and formats"
    (let [f   (write-temp-meme! "println(\"ok\")")
          out (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* out]
          (cli/format-files {:file (.getAbsolutePath f) :style "flat" :stdout true})))
      (is (str/includes? (str out) "println")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (review B3): `meme format` fed raw src to the transform, but the
;; transform parses preamble-stripped source, so the CLI wrote back output with
;; the BOM/#!-shebang removed — silently breaking executable .m1clj scripts —
;; and `--check` compared raw src against preamble-stripped output, always
;; reporting "would reformat" for shebang/BOM files. Fix: `format` re-prepends
;; the preamble on write/stdout/check; converters (to-clj/transpile) still drop
;; it because they change the file extension/identity.
;; ---------------------------------------------------------------------------

(def ^:private shebang-line "#!/usr/bin/env meme run\n")

(deftest format-preserves-shebang-and-bom
  (testing "in-place format keeps the shebang and normalises the body"
    (let [f (write-temp-meme! (str shebang-line "defn(foo    [x]    +(x    1))\n"))]
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* (java.io.StringWriter.)]
          (cli/format-files {:file (.getAbsolutePath f)})))
      (is (str/starts-with? (slurp f) shebang-line) "shebang line survives")
      (is (str/includes? (slurp f) "defn( foo [x] +(x 1))") "body is normalised")))
  (testing "format --stdout re-prepends the shebang so piped scripts stay executable"
    (let [f   (write-temp-meme! (str shebang-line "defn(foo    [x]    +(x    1))\n"))
          out (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* out]
          (cli/format-files {:file (.getAbsolutePath f) :stdout true})))
      (is (str/starts-with? (str out) shebang-line))))
  (testing "a leading UTF-8 BOM survives in-place format"
    (let [f (write-temp-meme! (str "﻿" "defn(foo    [x] +(x 1))\n"))]
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* (java.io.StringWriter.)]
          (cli/format-files {:file (.getAbsolutePath f)})))
      (is (str/starts-with? (slurp f) "﻿") "BOM survives")))
  (testing "to-clj (extension changes) intentionally does NOT carry the shebang into .clj output"
    (let [f   (write-temp-meme! (str shebang-line "defn(foo [x] +(x 1))\n"))
          out (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* out]
          (cli/to-clj {:file (.getAbsolutePath f) :stdout true})))
      (is (not (str/starts-with? (str out) "#!")) "converter drops the meme shebang"))))

(deftest format-check-accounts-for-shebang-preamble
  (testing "--check on an already-canonical shebang file is clean (no false 'would reformat')"
    (let [;; derive the canonical body by formatting a body-only file in place
          bf (write-temp-meme! "defn(foo    [x]    +(x    1))\n")
          _  (with-redefs [cli/cli-exit! (fn [_] nil)]
               (binding [*out* (java.io.StringWriter.)]
                 (cli/format-files {:file (.getAbsolutePath bf)})))
          canon-body (slurp bf)
          sf   (write-temp-meme! (str shebang-line canon-body))
          exit (atom nil)
          out  (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [c] (reset! exit c))]
        (binding [*out* out]
          (cli/format-files {:file (.getAbsolutePath sf) :check true})))
      (is (nil? @exit) "clean file ⇒ no exit")
      (is (not (str/includes? (str out) "would reformat")))))
  (testing "--check still flags a shebang file whose BODY is not canonical"
    (let [f    (write-temp-meme! (str shebang-line "defn(foo    [x]    +(x    1))\n"))
          exit (atom nil)
          out  (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [c] (reset! exit c))]
        (binding [*out* out]
          (cli/format-files {:file (.getAbsolutePath f) :check true})))
      (is (= 1 @exit))
      (is (str/includes? (str out) "would reformat")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C5): --out naming an existing regular file produced a cryptic
;; per-file OS error ("out.txt/x.clj: Not a directory") and a "1 failed" tally
;; instead of one clear up-front message.
;; ---------------------------------------------------------------------------

(deftest out-dir-rejects-existing-file
  (testing "validate-out-dir! rejects an --out that is an existing file"
    (let [validate! #'cli/validate-out-dir!
          f         (write-temp-meme! "x")
          exit      (atom nil)
          out       (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [c] (reset! exit c))]
        (binding [*err* out]
          (validate! (.getAbsolutePath f))))
      (is (= 1 @exit))
      (is (str/includes? (str out) "must be a directory")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (C2; M13): a parse error in a shebang'd script reported the
;; wrong line and highlighted the shebang line. The first fix displayed the
;; preamble-stripped source the parser saw. Since Phase 2 of the 2026-09-26
;; remediation the parser sees the text as written — the shebang is trivia —
;; so the display is the source itself and the line is the file's own.
;; ---------------------------------------------------------------------------

(deftest run-shebang-error-points-at-code-not-shebang
  (testing "a parse error in a shebang'd script highlights the code line, not the shebang"
    (let [f   (write-temp-meme! "#!/usr/bin/env meme run\ndef(x foo(bar")
          err (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*err* err]
          (cli/run {:file (.getAbsolutePath f)})))
      (let [out (str err)]
        (is (str/includes? out "def(x foo(bar")
            "error display shows the offending code line")
        (is (not (str/includes? out "/usr/bin/env"))
            "error display must not highlight the shebang line")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (G): `run` caught only Exception, so an Error from user code —
;; a StackOverflowError from deep recursion, or an AssertionError — escaped as
;; a raw JVM stack dump instead of a formatted CLI error. Broadened to
;; Throwable (matching the REPL).
;; ---------------------------------------------------------------------------

(deftest run-catches-errors-not-just-exceptions
  (testing "an Error (AssertionError) from user code is caught and formatted, not propagated"
    (let [f    (write-temp-meme! "assert(false \"boom\")")
          exit (atom nil)
          err  (java.io.StringWriter.)]
      ;; If the catch were (catch Exception …), the AssertionError — which
      ;; extends Error, not Exception — would propagate out of cli/run and
      ;; fail this test by throwing. The Throwable catch handles it.
      (with-redefs [cli/cli-exit! (fn [c] (reset! exit c))]
        (binding [*err* err]
          (cli/run {:file (.getAbsolutePath f)})))
      (is (= 1 @exit) "the Error was caught and turned into a clean exit 1")
      (is (str/includes? (str err) "Error")))))

;; ---------------------------------------------------------------------------
;; help / version / inspect-lang — direct unit tests for the small println
;; commands that were only exercised via subprocess e2e.
;; ---------------------------------------------------------------------------

(deftest help-prints-commands-and-langs
  (let [out (with-out-str (cli/help nil))]
    (is (str/includes? out "meme-clj — syntax-experimentation toolkit (m1clj is the first language)"))
    (is (str/includes? out "Commands:"))
    (is (str/includes? out "meme run"))
    (is (str/includes? out "meme repl"))
    (is (str/includes? out "Langs:"))))

(deftest version-prints-meme-prefix
  (let [out (with-out-str (cli/version nil))]
    (is (str/starts-with? out "meme "))))

(deftest inspect-lang-prints-supported-commands
  (testing "default lang"
    (let [out (with-out-str (cli/inspect-lang {}))]
      (is (str/includes? out "Lang: m1clj"))
      (is (str/includes? out "Supported:"))
      (is (str/includes? out "run"))
      (is (str/includes? out "format"))))
  (testing "explicit --lang m1clj"
    (let [out (with-out-str (cli/inspect-lang {:lang "m1clj"}))]
      (is (str/includes? out "Lang: m1clj")))))

;; Scar tissue (review B10b): the 'Supported' list must show only command
;; keys, not :form-shape / :extensions metadata.
(deftest inspect-lang-omits-non-command-keys
  (let [out (with-out-str (cli/inspect-lang {:lang "clj"}))]
    (is (str/includes? out "format"))
    (is (str/includes? out "to-clj"))
    (is (not (str/includes? out "form-shape")))
    (is (not (str/includes? out "extensions")))))

;; Scar tissue (review B10c): a blank version.txt must fall back, not print
;; "meme " with a trailing space.
(deftest version-blank-resource-falls-back
  (with-redefs [slurp (fn [_] "   ")]
    (let [out (with-out-str (cli/version nil))]
      (is (str/includes? out "version unknown"))
      (is (not (re-find #"meme \n" out))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: `run` used to slurp outside its try, so a missing or
;; unreadable file produced a raw java.io.FileNotFoundException stack trace
;; instead of a clean CLI error. Fix: wrap slurp; emit "Cannot read file:".
;; ---------------------------------------------------------------------------

(deftest run-missing-file-clean-error
  (testing "missing file produces clean error message and exit 1"
    (let [exit-code (atom nil)
          err-buf   (java.io.StringWriter.)]
      ;; cli-exit! must throw so control flow halts (matches production where
      ;; it throws ::exit ex-info caught by -main); otherwise the function
      ;; would proceed to call (:run l) on a nil source.
      (with-redefs [cli/cli-exit! (fn [code]
                                    (reset! exit-code code)
                                    (throw (ex-info "test-exit" {::test-exit code})))]
        (binding [*err* err-buf]
          (try (cli/run {:file "/nonexistent/path/that/does/not/exist.m1clj"})
               (catch clojure.lang.ExceptionInfo e
                 (when-not (::test-exit (ex-data e)) (throw e))))))
      (is (= 1 @exit-code))
      (is (str/includes? (str err-buf) "Cannot read file"))
      (is (not (str/includes? (str err-buf) "FileNotFoundException"))
          "raw Java exception must not surface to user"))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC3b / F2): flags must be position-independent.
;;
;; babashka.cli stops parsing options once :args->opts is exhausted and a
;; further positional appears. Every file command bound a fixed `[:file]`, so
;; a second filename terminated option parsing and silently swallowed
;; `--check` / `--stdout` / `--out`: the command then WROTE when it had been
;; told not to, and exited 0. `meme format a b --check` used as a CI gate
;; rewrote the working tree and reported success.
;;
;; The fix is `(repeat :file)` — an infinite :args->opts never exhausts — plus
;; `:coerce []` so each positional is collected instead of overwriting the
;; last. `collect-file-args` then has to accept a vector.
;; ---------------------------------------------------------------------------

(deftest positional-spec-never-terminates-option-parsing
  (let [spec @#'cli/file-spec]
    (testing "the shared converter spec binds every positional to :file"
      (is (= :file (first (:args->opts spec))))
      (is (= :file (nth (:args->opts spec) 25))
          "the seq must be unbounded, not a fixed-length vector"))
    (testing ":coerce [] collects positionals instead of overwriting"
      (is (= [] (get-in spec [:spec :file :coerce]))))))

(deftest collect-file-args-accepts-a-vector-of-positionals
  (let [collect #'cli/collect-file-args]
    (testing "one positional yields both :file and :files"
      (is (= {:file "a.m1clj" :files ["a.m1clj"]}
             (collect {:opts {:file ["a.m1clj"]} :args []}))))
    (testing "several positionals are all kept as inputs"
      (is (= {:file "a.m1clj" :files ["a.m1clj" "b.m1clj" "c.m1clj"]}
             (collect {:opts {:file ["a.m1clj" "b.m1clj" "c.m1clj"]} :args []}))))
    (testing "flags parsed alongside the positionals survive"
      (is (= {:check true :file "a.m1clj" :files ["a.m1clj" "b.m1clj"]}
             (collect {:opts {:file ["a.m1clj" "b.m1clj"] :check true} :args []}))))
    (testing "a bare scalar :file still works — nothing is left behind"
      (is (= {:file "a.m1clj" :files ["a.m1clj"]}
             (collect {:opts {:file "a.m1clj"} :args []}))))
    (testing "leftover :args are appended as further inputs"
      (is (= {:file "a.m1clj" :files ["a.m1clj" "b.m1clj"]}
             (collect {:opts {:file ["a.m1clj"]} :args ["b.m1clj"]}))))
    (testing "no positional at all yields neither key, so usage is printed"
      (is (= {} (collect {:opts {} :args []})))
      (is (= {:stdout true} (collect {:opts {:stdout true} :args []}))))
    (testing ":file is retained for 2+ inputs — it is what get-lang resolves from"
      ;; Dropping it made `meme format a.clj b.clj` fall through to the
      ;; default guest and report "No matching files found." while
      ;; `meme format a.clj` worked.
      (is (= "a.clj" (:file (collect {:opts {:file ["a.clj" "b.clj"]} :args []})))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC3b / F18, F18b): the transform and `finish-output` are the
;; one place that decides the bytes, and they are pure — so --check and
;; --stdout reach no writer. `render-output` below is how `process-files`
;; composes them.
;;
;; F18: `process-files` did `(str preamble (transform src))` while the guest's
;; no-forms branch returned `src` — preamble included. A shebang-only file
;; grew a copy of its shebang per run until it no longer parsed.
;; F18b: the same branch also appended "\n" to a result that already ended in
;; one, so any form-less file grew a byte per run and --check never converged.
;; ---------------------------------------------------------------------------

(defn- render-output
  "The bytes `process-files` writes for `src` at `out-path`."
  [transform src path out-path]
  (#'cli/finish-output (transform src) path out-path))

(deftest render-output-emits-the-preamble-exactly-once
  (let [render render-output]
    (testing "in-place (out-path = path): the preamble is re-emitted once"
      (is (= "#!/usr/bin/env bb\n"
             (render identity "#!/usr/bin/env bb\n" "a.m1clj" "a.m1clj"))))
    (testing "a converter (out-path not= path) drops the preamble"
      (is (= "" (render identity "#!/usr/bin/env bb\n" "a.m1clj" "a.clj"))))
    (testing "the transform sees the text as written, and nothing is prepended"
      ;; Since Phase 2 of the 2026-09-26 remediation a shebang is trivia the
      ;; guest writes back itself (M13), so there is no preamble to re-attach.
      (let [seen (atom nil)]
        (render (fn [s] (reset! seen s) s) "#!/usr/bin/env bb\nbody\n" "a" "a")
        (is (= "#!/usr/bin/env bb\nbody\n" @seen))))
    (testing "a BOM is a preamble too — F18 was never shebang-specific"
      (is (= "﻿" (render identity "﻿" "a.m1clj" "a.m1clj"))))
    (testing "a transform that echoes its input yields it once"
      (is (= "#!/usr/bin/env bb\nbody\n"
             (render identity "#!/usr/bin/env bb\nbody\n" "a" "a"))))
    (testing "idempotent: feeding the render back in produces the same bytes"
      (let [once (render identity "#!/usr/bin/env bb\n" "a" "a")]
        (is (= once (render identity once "a" "a")))))))

(deftest render-output-appends-at-most-one-trailing-newline
  (let [render render-output]
    (testing "a result with no trailing newline gets exactly one"
      (is (= "(f x)\n" (render (constantly "(f x)") "src" "a" "b"))))
    (testing "a result that already ends in a newline is left alone"
      (is (= "(f x)\n" (render (constantly "(f x)\n") "src" "a" "b"))))
    (testing "an empty render stays empty — an empty file is not made non-empty"
      (is (= "" (render (constantly "") "" "a" "a"))))
    (testing "form-less sources are byte-stable across repeated renders"
      (doseq [content ["" "\n   \n\t\n" "; one\n; two\n" "#_a\n"]]
        (let [once (render identity content "a" "a")]
          (is (= content once) (str "first pass changed " (pr-str content)))
          (is (= once (render identity once "a" "a"))
              (str "second pass changed " (pr-str content))))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC3b / F15): output-path collisions fail the batch before any
;; write. Two inputs differing only by extension mapped to one output path;
;; each was reported converted, each overwrote the last, and the command
;; exited 0 having destroyed all but one.
;; ---------------------------------------------------------------------------

(deftest colliding-output-paths-exit-before-writing
  (let [check! #'cli/check-output-collisions!]
    (testing "two inputs on one output path is an error naming both"
      (let [exit (atom nil)
            err  (java.io.StringWriter.)]
        (with-redefs [cli/cli-exit! (fn [c] (reset! exit c))]
          (binding [*err* err]
            (check! ["foo.clj" "foo.cljc"] #(str/replace % #"\.cljc?$" ".m1clj"))))
        (is (= 1 @exit))
        (is (str/includes? (str err) "same output path"))
        (is (str/includes? (str err) "foo.clj"))
        (is (str/includes? (str err) "foo.cljc"))))
    (testing "distinct output paths are not a collision"
      (let [exit (atom nil)]
        (with-redefs [cli/cli-exit! (fn [c] (reset! exit c))]
          (check! ["a.clj" "b.clj"] #(str/replace % #"\.clj$" ".m1clj")))
        (is (nil? @exit))))
    (testing "an in-place command maps each file to itself and never collides"
      (let [exit (atom nil)]
        (with-redefs [cli/cli-exit! (fn [c] (reset! exit c))]
          (check! ["a.m1clj" "b.m1clj" "c.m1clj"] identity))
        (is (nil? @exit))))))

(deftest overlapping-inputs-are-deduplicated-not-reported-as-collisions
  (let [dedupe #'cli/distinct-by-canonical-path
        d (doto (File/createTempFile "meme-dedupe" "") (.delete) (.mkdirs))
        a (File. d "a.m1clj")]
    (.deleteOnExit d)
    (spit a "println(1)\n")
    (testing "the same file under two spellings collapses to one input"
      (is (= 1 (count (dedupe [(.getPath a) (.getAbsolutePath a)])))))
    (testing "the first spelling is the one kept"
      (is (= [(.getPath a)] (dedupe [(.getPath a) (.getAbsolutePath a)]))))
    (testing "genuinely distinct paths all survive, in order"
      (is (= ["x.m1clj" "y.m1clj" "z.m1clj"]
             (dedupe ["x.m1clj" "y.m1clj" "z.m1clj"]))))
    (testing "an unresolvable path still de-duplicates against itself"
      (is (= ["/no/such/meme/file.m1clj"]
             (dedupe ["/no/such/meme/file.m1clj" "/no/such/meme/file.m1clj"]))))))

;; ---------------------------------------------------------------------------
;; Scar tissue (RC3b / F14): `format --style clj` without --stdout wrote
;; Clojure S-expressions into a .m1clj file in place, exited 0, and left a
;; file the m1clj reader rejects — the tool could no longer read what it had
;; just written. The refusal is lang-aware: clj-lang's canonical output IS
;; Clojure, so it stays legal there.
;; ---------------------------------------------------------------------------

(deftest format-refuses-style-clj-without-stdout
  (testing "an m1clj target is refused before the file is opened"
    (let [f    (write-temp-meme! "defn(foo [x] +(x 1))\n")
          orig (slurp f)
          exit (atom nil)
          err  (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [c] (reset! exit c)
                                    (throw (ex-info "stop" {::stop true})))]
        (binding [*err* err]
          (try (cli/format-files {:file (.getAbsolutePath f) :style "clj"})
               (catch clojure.lang.ExceptionInfo e
                 (when-not (::stop (ex-data e)) (throw e))))))
      (is (= 1 @exit))
      (is (str/includes? (str err) "--style clj"))
      (is (= orig (slurp f)) "the file is byte-identical")))
  (testing "--check does not license it either"
    (let [f    (write-temp-meme! "defn(foo [x] +(x 1))\n")
          exit (atom nil)]
      (with-redefs [cli/cli-exit! (fn [c] (reset! exit c)
                                    (throw (ex-info "stop" {::stop true})))]
        (binding [*err* (java.io.StringWriter.)]
          (try (cli/format-files {:file (.getAbsolutePath f) :style "clj" :check true})
               (catch clojure.lang.ExceptionInfo e
                 (when-not (::stop (ex-data e)) (throw e))))))
      (is (= 1 @exit))))
  (testing "--stdout makes it legal again"
    (let [f   (write-temp-meme! "defn(foo [x] +(x 1))\n")
          out (java.io.StringWriter.)]
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* out]
          (cli/format-files {:file (.getAbsolutePath f) :style "clj" :stdout true})))
      (is (= "(defn foo [x] (+ x 1))\n" (str out)))))
  (testing "clj-lang is allowed to write its own surface in place"
    (let [f (File/createTempFile "meme-style-clj" ".clj")]
      (.deleteOnExit f)
      (spit f "(defn   foo   [x]   (+ x 1))\n")
      (with-redefs [cli/cli-exit! (fn [_] nil)]
        (binding [*out* (java.io.StringWriter.)]
          (cli/format-files {:file (.getAbsolutePath f) :style "clj"})))
      (is (= "(defn foo [x] (+ x 1))\n" (slurp f))))))

;; R4 (Phase 2's review). The top-level writer gave a form-less file's BOM a
;; line of its own, so the converter's output began "﻿\n#!…" and dropping
;; a leading BOM and shebang found no shebang to drop.
(deftest a-converter-drops-a-bom-and-shebang-with-nothing-after-them
  (let [render render-output
        to-clj (fn [s] ((requiring-resolve 'm1clj-lang.api/m1clj->clj) s))]
    (is (= "" (render to-clj "﻿#!/usr/bin/env bb\n" "a.m1clj" "a.clj")))
    (is (= ";; c\n" (render to-clj "﻿;; c\n" "a.m1clj" "a.clj")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (Phase 4 — H7, M19, M24): `meme run` is the host running a
;; file. `e2e.load-parity-test` compares `bb meme run x.m1clj …` with
;; `bb x.clj …` over real command lines; these pin the two pieces.
;;
;; M19: babashka.cli took any `--flag` on the line as an option of `run`, and
;; `run` forwarded every option it did not know into the runner's opts. So
;; `meme run f.m1clj --platform cljs` gave the program no arguments and
;; silently ran the `:cljs` branch of every reader conditional.
;; ---------------------------------------------------------------------------

(deftest run-arguments-belong-to-the-program-after-the-file
  (let [parse @#'cli/parse-run-args]
    (testing "the file and what follows it, verbatim"
      (is (= {:file "f.m1clj" :rest-args []} (parse ["f.m1clj"])))
      (is (= {:file "f.m1clj" :rest-args ["a" "b"]} (parse ["f.m1clj" "a" "b"])))
      (is (= {:file "f.m1clj" :rest-args ["--platform" "cljs"]}
             (parse ["f.m1clj" "--platform" "cljs"])))
      (is (= {:file "f.m1clj" :rest-args ["--lang" "m2clj"]}
             (parse ["f.m1clj" "--lang" "m2clj"]))
          "--lang after the file is the program's")
      (is (= {:file "f.m1clj" :rest-args ["--" "a"]} (parse ["f.m1clj" "--" "a"]))
          "-- is handed over, as `bb x.clj -- a` hands it over"))
    (testing "before the file, the CLI's own option"
      (is (= {:lang "m2clj" :file "f" :rest-args ["x"]} (parse ["--lang" "m2clj" "f" "x"])))
      (is (= {:lang "m2clj" :file "f" :rest-args []} (parse ["--lang=m2clj" "f"]))))
    (testing "and nothing else"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown option before the file: --platform"
                            (parse ["--platform" "cljs" "f"])))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--lang needs a value" (parse ["--lang"])))
      (is (:meme/user-error (try (parse ["--x" "f"]) (catch clojure.lang.ExceptionInfo e (ex-data e))))))
    (testing "no file is left for `run` to report"
      (is (= {} (parse []))))))

(deftest run-starts-in-user-with-the-file-and-its-arguments
  (let [;; `.m1cljc`: the script holds a reader conditional (D-10).
        f (java.io.File/createTempFile "run-scar" ".m1cljc")
        run! (fn [opts] (read-string (with-out-str (cli/run (assoc opts :file (str f))))))]
    (try
      (spit f "prn([str(*ns*) ::k *command-line-args* *file* #?(:clj :clj :cljs :cljs)])")
      (binding [*ns* (create-ns 'meme.cli-test.elsewhere)]
        (testing "in user, whatever namespace the caller is in"
          (is (= ["user" :user/k nil (.getAbsolutePath f) :clj] (run! {}))))
        (testing "the program's arguments, and nil when there are none"
          (is (= '("a" "--b") (nth (run! {:rest-args ["a" "--b"]}) 2)))
          (is (nil? (nth (run! {:rest-args []}) 2))))
        (testing "an option run does not know does not reach the reader"
          (is (= :clj (nth (run! {:platform "cljs" :features #{:cljs}}) 4)))))
      (finally (.delete f) (remove-ns 'meme.cli-test.elsewhere)))))

;; ---------------------------------------------------------------------------
;; Phase 4 adversarial review
;; ---------------------------------------------------------------------------

(deftest an-option-written-before-the-command-is-still-runs
  ;; P4-R7. `meme --lang m2clj run f` worked while babashka.cli parsed the
  ;; line. Parsing `run` by hand started at the token after the FIRST one,
  ;; and took `m2clj` for the file.
  (let [argv @#'cli/run-argv
        parse @#'cli/parse-run-args]
    (is (= {:lang "m2clj" :file "f" :rest-args []} (parse (argv ["--lang" "m2clj" "run" "f"]))))
    (is (= {:lang "m2clj" :file "f" :rest-args ["a"]} (parse (argv ["--lang=m2clj" "run" "f" "a"]))))
    (is (= {:file "f" :rest-args ["run" "x"]} (parse (argv ["run" "f" "run" "x"])))
        "a later `run` is the program's")
    (is (= {:file "f" :rest-args []} (parse (argv ["run" "f"]))))))

(deftest run-shows-an-error-against-the-text-it-came-from
  ;; P4-R6. `run` formatted every error against the script's source. A read
  ;; error in a file the script loaded was shown with its own line number
  ;; and the SCRIPT's line of that number underneath.
  (let [dir (doto (java.io.File/createTempFile "run-err" "") (.delete) (.mkdirs))
        main (java.io.File. dir "main.m1clj")
        lib (java.io.File. dir "lib_bad.m1clj")
        run-err (fn [f] (let [err (java.io.StringWriter.)]
                          (binding [*err* err]
                            (try (with-out-str (cli/run {:file (str f)}))
                                 (catch clojure.lang.ExceptionInfo _ nil)))
                          (str err)))]
    (try
      (spit lib "def(a 1)\ndef(b {:a})\n")
      (testing "a file the script loads"
        (spit main (str "println(\"line one of main\")\nprintln(\"line two of main\")\n"
                        "load-file(" (pr-str (.getAbsolutePath lib)) ")\n"))
        (let [err (run-err main)]
          (is (str/includes? err "Map must contain an even number of forms") err)
          (is (not (str/includes? err "line two of main")) "not the script's line 2")
          (is (str/includes? err "def(b {:a})") "the loaded file's line 2")
          (is (str/includes? err (.getAbsolutePath lib)) "and its name")))
      (testing "a string the script reads: no file, so no line of any file"
        (spit main "println(\"line one of main\")\nm1clj-lang.run/run-string(\"{:a}\")\n")
        (let [err (run-err main)]
          (is (str/includes? err "even number of forms") err)
          (is (not (str/includes? err "line one of main")))))
      (testing "the script's own read error is still shown against the script"
        (spit main "println(\"one\")\ndef(b {:a})\n")
        (let [err (run-err main)]
          (is (str/includes? err "2 | def(b {:a})") err)
          (is (not (str/includes? err (.getAbsolutePath main))) "which the user named")))
      (finally (doseq [f [main lib dir]] (.delete ^java.io.File f))))))

(deftest run-reports-a-runtime-error-as-the-host-does
  ;; D-9. `meme run` printed `Error: boom` for an error a form raised: no
  ;; file, no line. `clojure -M x.clj` prints where. The load now throws what
  ;; `Compiler.load` throws, and `run` words it as `clojure.main` does.
  (let [dir (doto (java.io.File/createTempFile "run-rt" "") (.delete) (.mkdirs))
        main (java.io.File. dir "main_d9.m1clj")
        twin (java.io.File. dir "main_d9.clj")
        lib (java.io.File. dir "lib_d9.m1clj")
        run-err (fn [f] (let [err (java.io.StringWriter.)]
                          (binding [*err* err]
                            (try (with-out-str (cli/run {:file (str f)}))
                                 (catch clojure.lang.ExceptionInfo _ nil)))
                          (str/trim (str err))))
        host-says (fn [f] (try (binding [*ns* (the-ns 'user)] (load-file (str f))) nil
                               (catch Throwable e
                                 (str/trim (clojure.main/ex-str
                                            (clojure.main/ex-triage (Throwable->map e)))))))]
    (if-not (host/fact :compiler-exception?)
      ;; A host whose loads wrap nothing the toolkit can build (Jolt): no
      ;; `clojure.main` wording to match. `run` prints the message.
      (try
        (spit main "def(a 1)\n\ndefn(f-d9 [] throw(ex-info(\"boom\" {:k 1})))\n  do(f-d9())\n")
        (is (= "Error: boom" (run-err main)))
        (finally (doseq [f [main dir]] (.delete ^java.io.File f))))
      (try
        (testing "a runtime error: the function, the file and the line it was raised at"
          (spit main "def(a 1)\n\ndefn(f-d9 [] throw(ex-info(\"boom\" {:k 1})))\n  do(f-d9())\n")
          (spit twin "(def a 1)\n\n(defn f-d9 [] (throw (ex-info \"boom\" {:k 1})))\n  (do (f-d9))\n")
          (let [err (run-err main)]
            (is (= "Execution error (ExceptionInfo) at user/f-d9 (main_d9.m1clj:3).\nboom" err))
            (is (= (str/replace (host-says twin) ".clj:" ".m1clj:") err)
                "word for word what the host prints for the `.clj` twin")))
        (testing "a compile error: the host's words, and its location"
          (spit main "def(a 1)\n\n  undefined-fn-d9(1)\n")
          (spit twin "(def a 1)\n\n  (undefined-fn-d9 1)\n")
          (let [err (run-err main)]
            (is (str/starts-with? err "Syntax error compiling at (") err)
            (is (str/includes? err "main_d9.m1clj:3:3") err)
            (is (= (-> (host-says twin) (str/replace "main_d9.clj" "main_d9.m1clj")) err))))
        (testing "a runtime error in a file the script loads: that file's name and line"
          (spit lib "def(b 1)\ndefn(g-d9 [] throw(ex-info(\"in lib\" {})))\n\ng-d9()\n")
          (spit main (str "def(a 1)\nload-file(" (pr-str (.getAbsolutePath lib)) ")\n"))
          (let [err (run-err main)]
            (is (= "Execution error (ExceptionInfo) at user/g-d9 (lib_d9.m1clj:2).\nin lib" err))))
        ;; P7-R1. The loader's own frames sat between `clojure.core/load` and
        ;; the program's, and `ex-triage` names the first frame that is not
        ;; Clojure's: `at meme.loader/lang-load$fn$flush! (loader.clj:288)`.
        (testing "a namespace that is not there: the form that required it"
          (doseq [[m1 clj] [["def(a 1)\nrequire('no.such.ns.d9)\n" "(def a 1)\n(require 'no.such.ns.d9)\n"]
                            ["ns(d9.missing :require([no.such.ns.d9]))\n" "(ns d9.missing (:require [no.such.ns.d9]))\n"]]]
            (spit main m1)
            (spit twin clj)
            (let [err (run-err main)
                  host (-> (host-says twin) (str/replace "main_d9.clj" "main_d9.m1clj"))
                  ;; `user/eval123` and `user/eval456`: the number is the host's counter.
                  unnumbered #(str/replace % #"eval\d+" "evalN")]
              (is (not (str/includes? err "meme.loader")) err)
              (is (= (unnumbered host) (unnumbered err))))))
        (testing "a read error is still shown against the text, with the caret"
          (spit main "println(\"one\")\ndef(b {:a})\n")
          (let [err (run-err main)]
            (is (str/includes? err "2 | def(b {:a})") err)
            (is (str/includes? err "Map must contain an even number of forms") err)))
        (finally (doseq [f [main twin lib dir]] (.delete ^java.io.File f)))))))

(deftest run-flushes-what-the-script-printed-before-it-failed
  ;; P4-R9. `print("partial") throw(…)`: the host shows `partial`. The CLI
  ;; reported the error and exited with the text still in the buffer.
  (let [f (java.io.File/createTempFile "run-flush" ".m1clj")
        sw (java.io.StringWriter.)
        ;; A writer that holds what it is given until it is flushed.
        out (java.io.BufferedWriter. sw 8192)]
    (try
      (spit f "print(\"partial\")\nthrow(Exception.(\"x\"))\n")
      (binding [*out* out *err* (java.io.StringWriter.)]
        (try (cli/run {:file (str f)}) (catch clojure.lang.ExceptionInfo _ nil)))
      (is (= "partial" (str sw)))
      (finally (.delete f)))))

;; ---------------------------------------------------------------------------
;; Scar (D-10, decided 2026-12-08). `meme transpile` wrote a `.clj` holding a
;; `#?` for a `.m1clj` that held one. Clojure does not read a reader
;; conditional in a `.clj`: the output did not load. The source no longer
;; runs either (the reader refuses it, as Clojure does), and transpile says
;; so before it writes a file that cannot be loaded.
;; ---------------------------------------------------------------------------

(deftest transpile-refuses-a-reader-conditional-outside-a-cljc
  (let [src-dir (doto (File/createTempFile "meme-d10-src" "") (.delete) (.mkdirs))
        out-dir (doto (File/createTempFile "meme-d10-out" "") (.delete) (.mkdirs))
        exits (atom [])
        out-buf (java.io.StringWriter.)
        err-buf (java.io.StringWriter.)]
    (try
      (spit (File. src-dir "a.m1clj") "def(a #?(:clj 1 :cljs 2))\n")
      (spit (File. src-dir "b.m1cljc") "def(b #?(:clj 1 :cljs 2))\n")
      (spit (File. src-dir "c.m1clj") "def(c \"#?(:clj 1) is only text here\") ; #?(:clj 2)\n")
      (spit (File. src-dir "d.m1clj") "def(d 1) #_#?(:clj 2)\n")
      (with-redefs [cli/cli-exit! (fn [code] (swap! exits conj code))]
        (binding [*out* out-buf *err* err-buf]
          (cli/transpile-m1clj {:files [(.getAbsolutePath src-dir)]
                                :out (.getAbsolutePath out-dir)})))
      (testing "the `.m1clj` that holds one is refused, by name, with the way out"
        (is (not (.exists (File. out-dir "a.clj"))) "no `.clj` that cannot be loaded")
        (is (re-find #"a\.m1clj" (str err-buf)))
        (is (re-find #"reader conditional" (str err-buf)))
        (is (re-find #"a\.m1cljc" (str err-buf)) "the name to give it"))
      (testing "and so is one that holds it in a discard, which Clojure refuses too"
        (is (not (.exists (File. out-dir "d.clj"))))
        (is (re-find #"d\.m1clj" (str err-buf))))
      (testing "a `.m1cljc` is a `.cljc`, where Clojure reads them"
        (is (= "(def b #?(:clj 1 :cljs 2))\n" (slurp (File. out-dir "b.cljc")))))
      (testing "text that only looks like one is not one"
        (is (.exists (File. out-dir "c.clj")))
        (is (not (re-find #"c\.m1clj" (str err-buf)))))
      (testing "the run fails"
        (is (= [1] @exits))
        (is (re-find #"4 file\(s\), 2 transpiled.*2 failed" (str out-buf))))
      (testing "and what was written loads"
        (binding [*ns* (create-ns 'meme.cli-test.d10)]
          (refer-clojure)
          (load-file (.getPath (File. out-dir "b.cljc")))
          (load-file (.getPath (File. out-dir "c.clj")))
          (is (= 1 @(resolve 'b)))))
      (finally
        (remove-ns 'meme.cli-test.d10)
        (doseq [d [src-dir out-dir] f (reverse (file-seq d))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; W16 (decision D-14): `to-m1clj`, `to-m2clj` and `to-clj` wrote each
;; top-level form on one line, whatever its length. They lay it out as canon
;; does, at --width; --style flat keeps the one-line output.
;; ---------------------------------------------------------------------------

(deftest the-converters-write-canon-and-flat-on-request
  (let [clj-src "(defn greet [first-name last-name] (let [full (str first-name \" \" last-name)] (println full)))\n"
        m1-src  "defn(greet [first-name last-name] let([full str(first-name \" \" last-name)] println(full)))\n"
        run (fn [cmd ext src extra]
              (let [f (File/createTempFile "meme-w16" ext)
                    out (java.io.StringWriter.)
                    err (java.io.StringWriter.)
                    exit (atom nil)]
                (.deleteOnExit f)
                (spit f src)
                (with-redefs [cli/cli-exit! (fn [c] (reset! exit c) (throw (ex-info "exit" {})))]
                  (binding [*out* out *err* err]
                    (try (cmd (merge {:file (.getAbsolutePath f) :stdout true} extra))
                         (catch clojure.lang.ExceptionInfo _ nil))))
                {:out (str out) :err (str err) :exit @exit}))
        lines #(count (str/split-lines %))]
    (doseq [[id cmd ext src] [[:to-m1clj cli/to-m1clj ".clj" clj-src]
                              [:to-m2clj cli/to-m2clj ".clj" clj-src]
                              [:to-clj cli/to-clj ".m1clj" m1-src]]]
      (testing id
        (let [canon  (:out (run cmd ext src {}))
              named  (:out (run cmd ext src {:style "canon"}))
              flat   (:out (run cmd ext src {:style "flat"}))
              narrow (:out (run cmd ext src {:width 40}))]
          (is (< 1 (lines canon)) canon)
          (is (every? #(<= (count %) 80) (str/split-lines canon)) canon)
          (is (= canon named))
          (is (= 1 (lines flat)) flat)
          (is (< (lines canon) (lines narrow)) narrow)
          (let [{:keys [exit err]} (run cmd ext src {:style "clj"})]
            (is (= 1 exit))
            (is (str/includes? err "unknown --style") err)))))))

;; ---------------------------------------------------------------------------
;; W41, W44: `transpile` had a loop of its own. A write that failed was a raw
;; error dump with no summary, and the summary counted a failed file as
;; transpiled. It runs through `process-files` now, as the other commands do.
;; ---------------------------------------------------------------------------

(defn- transpile-run
  "Run `transpile` on `opts`; {:out :err :exit}, :exit nil when it did not
   call `cli-exit!`."
  [opts]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (atom nil)]
    (with-redefs [cli/cli-exit! (fn [c] (reset! exit c) (throw (ex-info "exit" {::exit c})))]
      (binding [*out* out *err* err]
        (try (cli/transpile-m1clj opts)
             (catch clojure.lang.ExceptionInfo e
               (when-not (::exit (ex-data e)) (throw e))))))
    {:out (str out) :err (str err) :exit @exit}))

(defn- temp-dir [prefix]
  (doto (File/createTempFile prefix "") (.delete) (.mkdirs)))

(deftest transpile-reports-a-failed-write-and-counts-it
  (let [src (temp-dir "m1clj-w41-src")
        out (temp-dir "m1clj-w41-out")]
    (try
      (.mkdirs (io/file src "app"))
      (spit (io/file src "app" "core.m1clj") "ns(app.core)\n")
      (spit (io/file src "ok.m1clj") "ns(ok)\n")
      ;; A file where the output needs a directory: the write fails.
      (spit (io/file out "app") "in the way\n")
      (let [{:keys [out err exit]} (transpile-run {:file (.getPath src) :out (.getPath (io/file out))})]
        (is (= 1 exit) (str out err))
        (is (str/includes? err (str "Error in " (io/file src "app" "core.m1clj"))) err)
        (is (str/includes? out "2 file(s), 1 transpiled to") out)
        (is (str/includes? out "1 failed") out))
      (finally
        (doseq [d [src out] f (reverse (file-seq d))] (.delete ^File f))))))

(deftest transpile-does-not-count-a-failed-file-as-transpiled
  (let [src (temp-dir "m1clj-w44-src")
        out (temp-dir "m1clj-w44-out")]
    (try
      (spit (io/file src "good.m1clj") "ns(good)\n")
      (spit (io/file src "bad.m1clj") "ns(bad\n")
      (let [{:keys [out err exit]} (transpile-run {:file (.getPath src) :out (.getPath out)})]
        (is (= 1 exit) (str out err))
        (is (str/includes? out "2 file(s), 1 transpiled to") out)
        (is (str/includes? out "1 failed") out))
      (finally
        (doseq [d [src out] f (reverse (file-seq d))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; W8: `transpile` placed a walked file by the first input root it matched, so
;; the argument order changed the output tree. `transpile src/app/core.m1clj
;; src` wrote `out/util.clj` for `src/app/util.m1clj`; loading `app.core`
;; then failed, and the command exited 0. A walked file is placed relative to
;; the outermost directory input holding it.
;; ---------------------------------------------------------------------------

(deftest transpile-places-files-the-same-in-every-argument-order
  (let [src (temp-dir "m1clj-w8-src")
        core (io/file src "app" "core.m1clj")
        app (io/file src "app")]
    (try
      (.mkdirs app)
      (spit core "ns(app.core :require([app.util]))\n")
      (spit (io/file app "util.m1clj") "ns(app.util)\n")
      (doseq [order [[core src] [src core] [src app] [app src]]]
        (let [out (temp-dir "m1clj-w8-out")]
          (try
            (let [{:keys [exit] :as r} (transpile-run {:files (mapv str order) :out (.getPath out)})]
              (is (nil? exit) (pr-str r))
              (is (= #{"app/core.clj" "app/util.clj"}
                     (set (for [^File f (file-seq out) :when (.isFile f)]
                            (subs (.getPath f) (inc (count (.getPath out)))))))
                  (pr-str (mapv #(.getName ^File %) order))))
            (finally (doseq [f (reverse (file-seq out))] (.delete ^File f))))))
      (finally (doseq [f (reverse (file-seq src))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; W38: a file named on the command line went through the run's one lang, and
;; the walk's filter dropped it without a word when that lang did not read
;; it: `transpile a.m2clj` said "No .m1clj files found", and `to-clj a.m2clj
;; b.m1clj` converted one of the two.
;; ---------------------------------------------------------------------------

(defn- cli-run
  "Run the command fn `cmd` on `opts`: {:out :err :exit}."
  [cmd opts]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (atom nil)]
    (with-redefs [cli/cli-exit! (fn [c] (reset! exit c) (throw (ex-info "exit" {::exit c})))]
      (binding [*out* out *err* err]
        (try (cmd opts)
             (catch clojure.lang.ExceptionInfo e
               (when-not (::exit (ex-data e)) (throw e))))))
    {:out (str out) :err (str err) :exit @exit}))

(deftest a-named-file-is-read-by-its-own-lang
  (let [d (temp-dir "m1clj-w38")
        empty-dir (temp-dir "m1clj-w38-empty")
        a (str (io/file d "a.m2clj"))
        b (str (io/file d "b.m1clj"))
        t (str (io/file d "notes.txt"))
        forms (fn [text] (binding [*read-eval* false]
                           (read-string (str "[" text "]"))))]
    (try
      (spit a "def(x (1 2))\n")
      (spit b "def(y 2)\n")
      (spit t "text\n")
      (testing "transpile a.m2clj reads it as m2clj"
        (let [out (temp-dir "m1clj-w38-out")
              r (transpile-run {:file a :out (.getPath out)})]
          (is (nil? (:exit r)) (pr-str r))
          (is (= '[(def x (quote (1 2)))] (forms (slurp (io/file out "a.clj")))))
          (doseq [f (reverse (file-seq out))] (.delete ^File f))))
      (testing "to-clj converts two guests' named files, each by its own lang"
        (let [r (cli-run cli/to-clj {:files [a b] :stdout true})]
          (is (nil? (:exit r)) (pr-str r))
          (is (= '[(def x (quote (1 2))) (def y 2)] (forms (:out r))))))
      (testing "a --lang that does not read a named file is an error naming it"
        (let [r (cli-run cli/to-clj {:files [a b] :lang "m1clj" :stdout true})]
          (is (= 1 (:exit r)))
          (is (str/includes? (:err r) (str a " is not a m1clj file")) (:err r))))
      (testing "a named file no lang reads is an error naming it"
        (let [r (cli-run cli/format-files {:file t :check true})]
          (is (= 1 (:exit r)))
          (is (str/includes? (:err r) (str "no lang reads " t)) (:err r))))
      (testing "to-m1clj of a file that is not Clojure is an error"
        (let [r (cli-run cli/to-m1clj {:file b :stdout true})]
          (is (= 1 (:exit r)))
          (is (str/includes? (:err r) (str b " is not a Clojure file")) (:err r))))
      (testing "an empty walk names the files it looked for"
        (let [r (cli-run cli/to-clj {:file (.getPath empty-dir)})]
          (is (= 1 (:exit r)))
          (is (str/includes? (:err r) "No m1clj files found (.m1clj") (:err r)))
        (let [r (cli-run cli/to-m1clj {:file (.getPath empty-dir)})]
          (is (str/includes? (:err r) "No Clojure files found (.clj") (:err r)))
        (let [r (transpile-run {:file (.getPath empty-dir) :out (.getPath empty-dir)})]
          (is (str/includes? (:err r) "No m1clj files found (.m1clj") (:err r))))
      (finally
        (doseq [x [d empty-dir] f (reverse (file-seq x))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; Phase D review 1. A named file inside a directory input, read by another
;; lang than the run's and declaring no namespace, was placed by the run's
;; lang: `host-path` gave nil, and the output path was the output directory
;; itself. `transpile src src/app/q.m2clj` failed with "(Is a directory)";
;; the other order wrote a file where the directory goes, and every file
;; after it failed with "(Not a directory)".
;; ---------------------------------------------------------------------------

(deftest a-named-file-of-another-lang-is-placed-by-its-own-lang
  (let [src (temp-dir "m1clj-d1-src")
        app (io/file src "app")
        q (io/file app "q.m2clj")
        plain (io/file app "plain.clj")]
    (try
      (.mkdirs app)
      (spit (io/file app "core.m1clj") "ns(app.core)\n")
      (spit q "defn(q [] (1 2))\n")
      (spit plain "(defn p [] 1)\n")
      (doseq [named [q plain]
              order [[src named] [named src]]]
        (let [out (temp-dir "m1clj-d1-out")]
          (try
            (let [r (transpile-run {:files (mapv str order) :out (.getPath out)})
                  host (str "app/" (str/replace (.getName ^File named) #"\.m2clj$" ".clj"))]
              (is (nil? (:exit r)) (pr-str r))
              (is (= #{"app/core.clj" host}
                     (set (for [^File f (file-seq out) :when (.isFile f)]
                            (subs (.getPath f) (inc (count (.getPath out)))))))
                  (pr-str (mapv #(.getName ^File %) order))))
            (finally (doseq [f (reverse (file-seq out))] (.delete ^File f))))))
      (finally (doseq [f (reverse (file-seq src))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; Phase D review 5. W38 reads a named `.clj` file by clj-lang, whose
;; `:to-clj` is `format-clj`, and a `.clj` file's host path is itself: `to-clj
;; core.m1clj plain.clj` rewrote the user's Clojure in place, its layout
;; gone. A converter does not write over its input.
;; ---------------------------------------------------------------------------

(deftest a-converter-does-not-write-over-its-input
  (let [d (temp-dir "m1clj-d5")
        b (io/file d "b.m1clj")
        plain (io/file d "plain.clj")
        layout "(defn p []   ; my layout\n  1)\n"]
    (try
      (spit b "def(y 2)\n")
      (spit plain layout)
      (let [r (cli-run cli/to-clj {:files [(str b) (str plain)]})]
        (is (= 1 (:exit r)) (pr-str r))
        (is (str/includes? (:err r) (str plain)) (:err r))
        (is (= layout (slurp plain)) "the input is as it was")
        (is (= "(def y 2)\n" (slurp (io/file d "b.clj"))) "the other file is converted"))
      (testing "with --stdout nothing is written over"
        (let [r (cli-run cli/to-clj {:files [(str plain)] :stdout true})]
          (is (nil? (:exit r)) (pr-str r))
          (is (= layout (slurp plain)))))
      (finally (doseq [f (reverse (file-seq d))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; Phase D review, a further note. The docs say a directory is walked for the
;; files of `--lang`'s lang, else the default's. The run's lang came from the
;; first input instead, so `format a.m2clj src` walked `src` for `.m2clj` and
;; `format src a.m2clj` for `.m1clj`.
;; ---------------------------------------------------------------------------

(deftest the-walk-lang-does-not-depend-on-argument-order
  (let [d (temp-dir "m1clj-dwalk")
        src (io/file d "src")
        a (io/file d "a.m2clj")
        reported (fn [{:keys [out err]}]
                   (set (keep #(second (re-find #"would reformat: (.*)" %))
                              (str/split-lines (str out err)))))]
    (try
      (.mkdirs src)
      (spit (io/file src "x.m1clj") "def(x   1)\n")
      (spit (io/file src "y.m2clj") "def(y   (1 2))\n")
      (spit a "def(a   (1 2))\n")
      (let [expected #{(str a) (str (io/file src "x.m1clj"))}]
        (doseq [order [[a src] [src a]]]
          ;; As the CLI hands them over: `:file` the first input, `:files` all.
          (is (= expected (reported (cli-run cli/format-files {:file (str (first order))
                                                               :files (mapv str order)
                                                               :check true})))
              (pr-str (mapv #(.getName ^File %) order)))))
      (finally (doseq [f (reverse (file-seq d))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; Phase D review 9. A path that does not exist was taken for a named file
;; and refused by its extension: `format srcc` said "no lang reads srcc — its
;; extension is none a lang claims". It is named as missing.
;; ---------------------------------------------------------------------------

(deftest a-missing-input-is-named-as-missing
  (let [d (temp-dir "m1clj-d9")
        missing (str (io/file d "srcc"))
        missing-guest (str (io/file d "gone.m1clj"))]
    (try
      (doseq [m [missing missing-guest]]
        (let [r (cli-run cli/format-files {:file m :files [m]})]
          (is (= 1 (:exit r)) (pr-str r))
          (is (str/includes? (:err r) (str m ": no such file or directory")) (:err r))
          (is (not (str/includes? (:err r) "no lang reads")) (:err r))))
      (finally (doseq [f (reverse (file-seq d))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; W43: usage text and errors went to stdout, so `meme to-clj --stdout … >
;; out.clj` could leave an error message where the output was expected, and a
;; caller reading stdout took it for output. They go to stderr; stdout keeps
;; what the command made.
;; ---------------------------------------------------------------------------

(deftest usage-and-errors-go-to-stderr
  (let [empty-dir (temp-dir "m1clj-w43")
        a-file (doto (File/createTempFile "m1clj-w43" ".txt") (spit "x\n"))]
    (try
      (doseq [[label cmd opts expected]
              [["usage of a file command" cli/to-clj {} "Usage: meme to-clj"]
               ["usage of transpile" cli/transpile-m1clj {} "Usage: meme transpile"]
               ["an empty walk" cli/to-clj {:file (.getPath empty-dir)} "No m1clj files found"]
               ["a blank --out" cli/transpile-m1clj {:file (.getPath empty-dir) :out " "}
                "--out cannot be empty"]
               ["an --out that is a file" cli/transpile-m1clj {:file (.getPath empty-dir)
                                                               :out (.getPath a-file)}
                "--out must be a directory"]]]
        (testing label
          (let [{:keys [out err exit]} (cli-run cmd opts)]
            (is (= 1 exit))
            (is (= "" out) (str label " wrote to stdout: " (pr-str out)))
            (is (str/includes? err expected) err))))
      (finally
        (.delete a-file)
        (.delete empty-dir)))))

;; ---------------------------------------------------------------------------
;; W42: `format` rewrote every file it read, changed or not, and read with a
;; decoder that replaces what is not UTF-8: a Latin-1 comment became U+FFFD
;; on disk, and every canonical file got a new mtime. It writes only what
;; changed now, and refuses, by name, a file that is not UTF-8.
;; ---------------------------------------------------------------------------

(deftest format-writes-only-what-changed-and-only-utf-8
  (let [d (temp-dir "m1clj-w42")
        canonical (io/file d "a.m1clj")
        messy (io/file d "b.m1clj")
        latin1 (io/file d "c.m1clj")
        latin1-bytes (.getBytes ";; café\ndef(x 1)\n" "ISO-8859-1")]
    (try
      (spit canonical "def( x 1)\n")
      (.setLastModified canonical 1000000)
      (spit messy "def(  y   2)\n")
      (testing "a canonical file is left alone, and counted as unchanged"
        (let [{:keys [out exit]} (cli-run cli/format-files {:files [(str canonical) (str messy)]})]
          (is (nil? exit) out)
          (is (= 1000000 (.lastModified canonical)) "the canonical file was rewritten")
          (is (= "def( y 2)\n" (slurp messy)))
          (is (str/includes? out (str "unchanged " canonical)) out)
          (is (str/includes? out "2 file(s), 1 formatted, 1 unchanged") out)))
      (testing "a file that is not UTF-8 is refused by name and left as it is"
        (with-open [o (java.io.FileOutputStream. latin1)] (.write o latin1-bytes))
        (let [{:keys [out err exit]} (cli-run cli/format-files {:file (str latin1)})]
          (is (= 1 exit))
          (is (str/includes? err (str latin1)) err)
          (is (str/includes? err "not UTF-8") err)
          (is (java.util.Arrays/equals latin1-bytes
                                       (java.nio.file.Files/readAllBytes (.toPath latin1)))
              "the file's bytes changed")
          (is (str/includes? out "1 failed") out)))
      (finally
        (doseq [f (reverse (file-seq d))] (.delete ^File f))))))

;; W72, found by Phase D's review. `format --check --stdout` printed the
;; formatted text and exited 0 on a file that was not canonical: `--stdout`
;; won, and a CI gate written that way passed whatever it checked. On stdin
;; `--check` already won (`format - --check --stdout` exits 1, writing no
;; text). `--check` decides on files too: with it, `--stdout` changes
;; nothing.
(deftest check-decides-whatever-stdout-says
  (doseq [[what src opts] [["not canonical" "defn(foo    [x]    +(x    1))\n" {}]
                           ["canonical" "defn( foo [x] +(x 1))\n" {}]
                           ["--style clj, refused by --check" "f(x)\n" {:style "clj"}]]]
    (let [path (.getAbsolutePath ^File (write-temp-meme! src))
          alone (cli-run cli/format-files (merge {:file path :check true} opts))
          both  (cli-run cli/format-files (merge {:file path :check true :stdout true} opts))]
      (testing what
        (is (= alone both))
        (is (= src (slurp path)) "--check writes nothing")))))
