(ns e2e.cli-test
  "End-to-end CLI tests. Shells out to `bb meme` and asserts output."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- bb-meme
  "Run `bb meme <args>`, return {:out :err :exit}."
  [& args]
  (let [pb (ProcessBuilder. ^java.util.List (into ["bb" "meme"] args))
        _  (.directory pb (io/file "."))
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))
        exit (.waitFor p)]
    {:out out :err err :exit exit}))

(defn- jvm-meme-run
  "Shell out to JVM `clojure -T:meme run` with extra-paths added to the classpath.
   Returns {:out :err :exit}. Used to exercise the JVM require path (Babashka's
   SCI bypasses clojure.core/load so it can't be tested via bb-meme)."
  [extra-paths file]
  (let [paths-edn (str "{:paths [\"src\" \"m1clj-lang/src\" \"m2clj-lang/src\" \"clj-lang/src\" \"jolt-lang/src\" \"resources\" "
                       (str/join " " (map #(str "\"" % "\"") extra-paths))
                       "]}")
        pb (ProcessBuilder. ^java.util.List
            ["clojure" "-Sdeps" paths-edn "-T:meme" "run" ":file" (str "\"" file "\"")])
        _  (.directory pb (io/file "."))
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))
        exit (.waitFor p)]
    {:out out :err err :exit exit}))

(defn- tmp-meme
  "Write content to a temp .m1clj file, return the File."
  [content]
  (let [f (File/createTempFile "m1clj-e2e-" ".m1clj")]
    (.deleteOnExit f)
    (spit f content)
    f))

(defn- tmp-clj
  "Write content to a temp .clj file, return the File."
  [content]
  (let [f (File/createTempFile "m1clj-e2e-" ".clj")]
    (.deleteOnExit f)
    (spit f content)
    f))

(defn- tmp-ext
  "Write content to a temp file with the given extension, return the File."
  [ext content]
  (let [f (File/createTempFile "m1clj-e2e-" (str "." ext))]
    (.deleteOnExit f)
    (spit f content)
    f))

;; ---------------------------------------------------------------------------
;; version
;; ---------------------------------------------------------------------------

(deftest version-test
  (let [{:keys [out exit]} (bb-meme "version")]
    (is (zero? exit))
    (is (re-find #"^meme \d+\.\d+\.\d+" out))))

;; ---------------------------------------------------------------------------
;; help
;; ---------------------------------------------------------------------------

(deftest help-test
  (let [{:keys [out exit]} (bb-meme)]
    (is (zero? exit))
    (is (str/includes? out "Commands:"))
    (is (str/includes? out "meme run"))
    (is (str/includes? out "meme repl"))
    (is (str/includes? out "meme to-clj"))
    (is (str/includes? out "meme to-m1clj"))
    (is (str/includes? out "meme format"))
    (is (str/includes? out "meme inspect"))
    (is (str/includes? out "meme version"))))

(deftest unknown-command-test
  (let [{:keys [out err exit]} (bb-meme "nonexistent")]
    (is (= 1 exit))
    (is (str/includes? err "Unknown command: nonexistent"))
    ;; W43: the help that follows the error goes with it, to stderr.
    (is (= "" out))
    (is (str/includes? err "Commands:"))))

;; ---------------------------------------------------------------------------
;; inspect
;; ---------------------------------------------------------------------------

(deftest inspect-test
  (let [{:keys [out exit]} (bb-meme "inspect")]
    (is (zero? exit))
    (is (str/includes? out "Lang: m1clj"))
    (is (str/includes? out "run"))
    (is (str/includes? out "format"))
    (is (str/includes? out "to-clj"))
    (is (str/includes? out "to-m1clj"))))

(deftest inspect-lang-test
  (let [{:keys [out exit]} (bb-meme "inspect" "--lang" "m1clj")]
    (is (zero? exit))
    (is (str/includes? out "Lang: m1clj"))))

;; ---------------------------------------------------------------------------
;; run
;; ---------------------------------------------------------------------------

(deftest run-test
  (let [f (tmp-meme "println(+(1 2))")
        {:keys [out exit]} (bb-meme "run" (str f))]
    (is (zero? exit))
    (is (= "3\n" out))))

(deftest run-missing-file-test
  (let [{:keys [exit]} (bb-meme "run")]
    (is (= 1 exit))))

(deftest run-error-test
  (let [f (tmp-meme "def(")
        {:keys [exit err]} (bb-meme "run" (str f))]
    (is (= 1 exit))
    (is (not (str/blank? err)))))

;; ---------------------------------------------------------------------------
;; to-clj
;; ---------------------------------------------------------------------------

(deftest to-clj-stdout-test
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        {:keys [out exit]} (bb-meme "to-clj" (str f) "--stdout")]
    (is (zero? exit))
    (is (= "(defn foo [x] (+ x 1))\n" out))))

(deftest to-clj-file-test
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        clj-path (str/replace (str f) #"\.m1clj$" ".clj")
        clj-file (io/file clj-path)]
    (try
      (let [{:keys [exit]} (bb-meme "to-clj" (str f))]
        (is (zero? exit))
        (is (.exists clj-file))
        (is (= "(defn foo [x] (+ x 1))\n" (slurp clj-file))))
      (finally (.delete clj-file)))))

(deftest to-clj-lang-test
  (let [f (tmp-meme "f(x y)")
        {:keys [out exit]} (bb-meme "to-clj" (str f) "--stdout" "--lang" "m1clj")]
    (is (zero? exit))
    (is (= "(f x y)\n" out))))

(deftest from-meme-is-alias-of-to-clj
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        {:keys [out exit]} (bb-meme "from-meme" (str f) "--stdout")]
    (is (zero? exit))
    (is (= "(defn foo [x] (+ x 1))\n" out))))

;; ---------------------------------------------------------------------------
;; to-m1clj
;; ---------------------------------------------------------------------------

(deftest to-m1clj-stdout-test
  (let [f (tmp-clj "(defn foo [x] (+ x 1))")
        {:keys [out exit]} (bb-meme "to-m1clj" (str f) "--stdout")]
    (is (zero? exit))
    (is (= "defn( foo [x] +(x 1))\n" out))))

(deftest to-m1clj-style-flat-keeps-one-line
  ;; W16 (D-14): canon is the default; --style flat is the old output.
  (let [f (tmp-clj "(defn foo [x] (+ x 1))")
        {:keys [out exit]} (bb-meme "to-m1clj" (str f) "--stdout" "--style" "flat")]
    (is (zero? exit))
    (is (= "defn(foo [x] +(x 1))\n" out))))

(deftest from-clj-is-alias-of-to-m1clj
  (let [f (tmp-clj "(defn foo [x] (+ x 1))")
        {:keys [out exit]} (bb-meme "from-clj" (str f) "--stdout")]
    (is (zero? exit))
    (is (= "defn( foo [x] +(x 1))\n" out))))

(deftest to-m1clj-file-test
  (let [f (tmp-clj "(defn foo [x] (+ x 1))")
        meme-path (str/replace (str f) #"\.clj$" ".m1clj")
        meme-file (io/file meme-path)]
    (try
      (let [{:keys [exit]} (bb-meme "to-m1clj" (str f))]
        (is (zero? exit))
        (is (.exists meme-file))
        (is (= "defn( foo [x] +(x 1))\n" (slurp meme-file))))
      (finally (.delete meme-file)))))

(deftest to-m1clj-cljc-file-test
  (let [f (tmp-ext "cljc" "(defn foo [x] (+ x 1))")
        ;; .cljc → .m1cljc: the host extension survives (H8, 2026-09-26 review).
        meme-path (str/replace (str f) #"\.cljc$" ".m1cljc")
        meme-file (io/file meme-path)
        original-content (slurp f)]
    (try
      (let [{:keys [exit]} (bb-meme "to-m1clj" (str f))]
        (is (zero? exit))
        (is (.exists meme-file) ".m1cljc output file should be created")
        (is (= "defn( foo [x] +(x 1))\n" (slurp meme-file)))
        ;; Critical: original .cljc must NOT be overwritten
        (is (= original-content (slurp f)) ".cljc source must not be overwritten"))
      (finally (.delete meme-file)))))

(deftest to-m1clj-cljs-file-test
  (let [f (tmp-ext "cljs" "(defn foo [x] (+ x 1))")
        meme-path (str/replace (str f) #"\.cljs$" ".m1cljs")
        meme-file (io/file meme-path)
        original-content (slurp f)]
    (try
      (let [{:keys [exit]} (bb-meme "to-m1clj" (str f))]
        (is (zero? exit))
        (is (.exists meme-file) ".m1cljs output file should be created")
        (is (= "defn( foo [x] +(x 1))\n" (slurp meme-file)))
        (is (= original-content (slurp f)) ".cljs source must not be overwritten"))
      (finally (.delete meme-file)))))

;; ---------------------------------------------------------------------------
;; format
;; ---------------------------------------------------------------------------

(deftest format-stdout-test
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        {:keys [out exit]} (bb-meme "format" (str f) "--stdout")]
    (is (zero? exit))
    (is (= "defn( foo [x] +(x 1))\n" out))))

(deftest format-style-flat-test
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        {:keys [out exit]} (bb-meme "format" (str f) "--stdout" "--style" "flat")]
    (is (zero? exit))
    (is (= "defn(foo [x] +(x 1))\n" out))))

(deftest format-style-clj-test
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        {:keys [out exit]} (bb-meme "format" (str f) "--stdout" "--style" "clj")]
    (is (zero? exit))
    (is (= "(defn foo [x] (+ x 1))\n" out))))

(deftest format-width-test
  (let [src "defn(greet [first-name last-name title] let([full str(title first-name last-name)] println(full)))"
        f (tmp-meme src)
        {:keys [out exit]} (bb-meme "format" (str f) "--stdout" "--width" "40")]
    (is (zero? exit))
    ;; width 40 should force multi-line
    (is (> (count (str/split-lines out)) 1))))

(deftest format-check-clean-test
  (let [f (tmp-meme "defn( foo [x] +(x 1))\n")
        {:keys [exit]} (bb-meme "format" (str f) "--check")]
    (is (zero? exit))))

(deftest format-check-dirty-test
  (let [f (tmp-meme "defn(foo    [x]    +(x    1))\n")
        {:keys [exit out]} (bb-meme "format" (str f) "--check")]
    (is (= 1 exit))
    (is (str/includes? out "would reformat"))))

(deftest format-inplace-test
  (let [f (tmp-meme "defn(foo    [x]    +(x    1))")
        {:keys [exit]} (bb-meme "format" (str f))]
    (is (zero? exit))
    (is (= "defn( foo [x] +(x 1))\n" (slurp f)))))

;; ---------------------------------------------------------------------------
;; Scar tissue (review B3): `meme format` must preserve a leading #! shebang so
;; executable .m1clj scripts stay runnable, and --check must not false-positive
;; on shebang'd files.
;; ---------------------------------------------------------------------------

(deftest format-shebang-survives-inplace-test
  (let [f (tmp-meme "#!/usr/bin/env meme run\ndefn(foo    [x]    +(x    1))\n")
        {:keys [exit]} (bb-meme "format" (str f))]
    (is (zero? exit))
    (is (= "#!/usr/bin/env meme run\ndefn( foo [x] +(x 1))\n" (slurp f)))))

(deftest format-check-clean-shebang-test
  (let [f (tmp-meme "#!/usr/bin/env meme run\ndefn( foo [x] +(x 1))\n")
        {:keys [exit]} (bb-meme "format" (str f) "--check")]
    (is (zero? exit))))

(deftest format-check-dirty-shebang-test
  (let [f (tmp-meme "#!/usr/bin/env meme run\ndefn(foo    [x]    +(x    1))\n")
        {:keys [exit out]} (bb-meme "format" (str f) "--check")]
    (is (= 1 exit))
    (is (str/includes? out "would reformat"))))

;; ---------------------------------------------------------------------------
;; format with --lang
;; ---------------------------------------------------------------------------

(deftest format-lang-test
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        {:keys [out exit]} (bb-meme "format" (str f) "--stdout" "--lang" "m1clj")]
    (is (zero? exit))
    (is (= "defn( foo [x] +(x 1))\n" out))))

;; ---------------------------------------------------------------------------
;; Scar tissue: Bug #3 — Babashka warns about .m1clj require limitation
;; Babashka's SCI require bypasses clojure.core/load, so the loader
;; cannot intercept. The loader now prints a warning instead of silently
;; doing nothing.
;; ---------------------------------------------------------------------------

(deftest run-babashka-loader-no-warning
  (let [f (tmp-meme "println(\"hello\")")
        {:keys [out err exit]} (bb-meme "run" (str f))]
    (is (zero? exit))
    (is (str/includes? out "hello"))
    (is (str/blank? err)
        "Babashka loader should be silent (SCI bypasses clojure.core/load)")))

;; ---------------------------------------------------------------------------
;; Scar tissue: Bug #4 — bb meme run with nested .m1clj require
;; The CLI run command now installs the loader. On Babashka, nested .m1clj
;; require is not supported (SCI limitation), but the file itself runs fine.
;; ---------------------------------------------------------------------------

(deftest run-file-with-require-of-clj-namespace
  (let [f (tmp-meme "require('[clojure.string :as s]) println(s/upper-case(\"hello\"))")
        {:keys [out exit]} (bb-meme "run" (str f))]
    (is (zero? exit))
    (is (= "HELLO\n" out)
        "require of standard .clj namespace should work")))

;; ---------------------------------------------------------------------------
;; compile
;; ---------------------------------------------------------------------------

(deftest compile-to-custom-dir
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        out-dir (str (System/getProperty "java.io.tmpdir") "/m1clj-e2e-compile-" (System/nanoTime))]
    (try
      (let [{:keys [out exit]} (bb-meme "compile" (str f) "--out" out-dir)]
        (is (zero? exit))
        (is (str/includes? out "transpiled to"))
        ;; Check output file exists and has correct content
        (let [clj-name (str/replace (.getName f) #"\.m1clj$" ".clj")
              clj-file (io/file out-dir clj-name)]
          (is (.exists clj-file) "compiled .clj should exist")
          (is (= "(defn foo [x] (+ x 1))\n" (slurp clj-file)))))
      (finally
        (doseq [f (reverse (file-seq (io/file out-dir)))]
          (.delete f))))))

(deftest compile-preserves-relative-paths
  (let [dir (io/file (System/getProperty "java.io.tmpdir")
                     (str "m1clj-e2e-src-" (System/nanoTime)))
        sub (io/file dir "my_ns")
        out-dir (str dir "-out")]
    (try
      (.mkdirs sub)
      (spit (io/file sub "core.m1clj") "ns(my-ns.core)\ndef(x 42)\n")
      (let [{:keys [exit]} (bb-meme "compile" (str dir) "--out" out-dir)]
        (is (zero? exit))
        (let [compiled (io/file out-dir "my_ns" "core.clj")]
          (is (.exists compiled) "should preserve my_ns/core.clj path")
          (is (str/includes? (slurp compiled) "(ns my-ns.core)"))))
      (finally
        (doseq [d [dir (io/file out-dir)]]
          (doseq [f (reverse (file-seq d))]
            (.delete f)))))))

(deftest compile-rejects-empty-out-dir
  (let [f (tmp-meme "def(x 1)")
        {:keys [exit err]} (bb-meme "compile" (str f) "--out" "")]
    (is (= 1 exit) "empty --out should exit 1")
    (is (str/includes? err "--out cannot be empty"))))

(deftest transpile-is-canonical-name-for-compile
  (let [f (tmp-meme "defn(foo [x] +(x 1))")
        out-dir (str (System/getProperty "java.io.tmpdir") "/m1clj-e2e-tx-" (System/nanoTime))]
    (try
      (let [{:keys [out exit]} (bb-meme "transpile" (str f) "--out" out-dir)]
        (is (zero? exit))
        (is (str/includes? out "transpiled to"))
        (let [clj-name (str/replace (.getName f) #"\.m1clj$" ".clj")]
          (is (.exists (io/file out-dir clj-name)))))
      (finally
        (doseq [f (reverse (file-seq (io/file out-dir)))]
          (.delete f))))))

(deftest build-produces-jvm-bytecode
  (let [src-dir (io/file (System/getProperty "java.io.tmpdir")
                         (str "m1clj-e2e-build-" (System/nanoTime)))
        demo (io/file src-dir "demo")
        aot-dir (str src-dir "-aot")]
    (try
      (.mkdirs demo)
      (spit (io/file demo "core.m1clj") "ns(demo.core)\ndefn(greet [x] str(\"hello \" x))")
      ;; Run from the user project dir so relative `target/meme` staging
      ;; doesn't collide with the meme-clj project's own target/.
      (let [pb (ProcessBuilder. ^java.util.List
                 ["bb" "--config"
                  (.getAbsolutePath (io/file "bb.edn"))
                  "meme" "build" (str src-dir) "--out" aot-dir])
            _  (.directory pb src-dir)
            p  (.start pb)
            out (slurp (.getInputStream p))
            _err (slurp (.getErrorStream p))
            exit (.waitFor p)]
        (is (zero? exit) (str "build should succeed, got: " out))
        (is (str/includes? out "Built 1 namespace"))
        (is (.exists (io/file aot-dir "demo" "core__init.class"))
            "AOT bytecode should include core__init.class"))
      (finally
        (doseq [d [src-dir
                   (io/file src-dir "target")
                   (io/file aot-dir)]]
          (when (.exists d)
            (doseq [f (reverse (file-seq d))]
              (.delete f))))))))

(deftest compile-reports-errors
  (let [dir (io/file (System/getProperty "java.io.tmpdir")
                     (str "m1clj-e2e-err-" (System/nanoTime)))
        out-dir (str dir "-out")]
    (try
      (.mkdirs dir)
      (spit (io/file dir "good.m1clj") "def(x 1)")
      (spit (io/file dir "bad.m1clj") "def(x")
      (let [{:keys [exit err out]} (bb-meme "compile" (str dir) "--out" out-dir)]
        (is (= 1 exit) "should exit 1 on compile error")
        (is (str/includes? (str out err) "failed"))
        ;; Good file should still be compiled
        (is (.exists (io/file out-dir "good.clj"))))
      (finally
        (doseq [d [dir (io/file out-dir)]]
          (doseq [f (reverse (file-seq d))]
            (.delete f)))))))

;; ---------------------------------------------------------------------------
;; load-file of .m1clj via bb meme run
;; ---------------------------------------------------------------------------

(deftest run-load-file-meme
  (let [lib (tmp-meme "defn(greet [x] str(\"hi \" x))")
        main (tmp-meme (str "load-file(\"" (.getAbsolutePath lib) "\")\nprintln(greet(\"bb\"))"))
        {:keys [out exit]} (bb-meme "run" (str main))]
    (is (zero? exit))
    (is (= "hi bb\n" out)
        "load-file of .m1clj should work from within bb meme run")))

;; ---------------------------------------------------------------------------
;; JVM require of .m1clj namespace (loader auto-install via language tier)
;;
;; Demonstrates that the loader is a core DX utility installed by
;; m1clj-lang.run automatically — the CLI does no manual install, yet
;; require of a .m1clj file on the classpath resolves through the meme
;; pipeline. If m1clj-lang.run/run-string ever stops auto-installing the
;; loader, this test fails.
;; ---------------------------------------------------------------------------

(deftest run-jvm-require-meme-namespace
  (let [dir (io/file (System/getProperty "java.io.tmpdir")
                     (str "m1clj-e2e-req-" (System/nanoTime)))
        lib-dir (io/file dir "mylib")]
    (try
      (.mkdirs lib-dir)
      (spit (io/file lib-dir "core.m1clj")
            "ns(mylib.core)\ndefn(greet [x] str(\"hi \" x))\n")
      (let [main (io/file dir "main.m1clj")]
        (spit main "require('[mylib.core])\nprintln(mylib.core/greet(\"jvm\"))\n")
        (let [{:keys [out err exit]}
              (jvm-meme-run [(.getAbsolutePath dir)] (.getAbsolutePath main))]
          (is (zero? exit) (str "exit=" exit "\nstdout=" out "\nstderr=" err))
          (is (str/includes? out "hi jvm")
              "require of .m1clj namespace from classpath should resolve through the loader")))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete f))))))

;; ---------------------------------------------------------------------------
;; Scar tissue: *command-line-args* must not leak "run" and filename
;; ---------------------------------------------------------------------------

(deftest run-command-line-args-not-leaked
  (let [f (tmp-meme "println(pr-str(*command-line-args*))")
        {:keys [out exit]} (bb-meme "run" (str f) "--" "--user-arg" "value")]
    (is (zero? exit))
    (is (str/includes? out "--user-arg") "user args visible")
    (is (not (str/includes? out "run")) "CLI verb 'run' not leaked")
    (is (not (str/includes? out ".m1clj")) "filename not leaked")))

;; ---------------------------------------------------------------------------
;; Scar tissue: bad CLI flag coercion must produce a clean error, not a stack
;; trace. The catch in -main now matches on ex-data :type :org.babashka/cli,
;; superseding the earlier regex on the English "Coerce" message which would
;; have missed other babashka.cli failure modes (e.g. :require).
;; ---------------------------------------------------------------------------

(deftest bad-coerce-flag-is-clean-error
  (let [f (tmp-meme "42")
        {:keys [out err exit]} (bb-meme "format" (str f) "--width" "not-a-number" "--stdout")]
    (is (pos? exit) "non-zero exit on coerce failure")
    (is (str/includes? err "Error:")
        (str "stderr should carry the structured Error: prefix; stderr=" err))
    (is (not (str/includes? out "Exception"))
        (str "no stack trace on stdout; stdout=" out))
    (is (not (str/includes? err "at clojure."))
        (str "no stack trace on stderr; stderr=" err))))

;; ---------------------------------------------------------------------------
;; Scar tissue (review B10a/B10b): an unsupported command for a lang must
;; surface as a clean one-line error, not a raw stack-trace dump; and inspect
;; must not list metadata keys as commands.
;; ---------------------------------------------------------------------------

(deftest run-unsupported-lang-clean-error
  (let [f (tmp-clj "(println 1)")
        {:keys [exit err]} (bb-meme "run" (str f) "--lang" "clj")]
    (is (= 1 exit))
    (is (str/includes? err "does not support"))
    (is (not (str/includes? err "Stack trace")) (str "no stack trace; stderr=" err))
    (is (not (str/includes? err "clojure.lang.ExceptionInfo")))))

(deftest repl-unsupported-lang-clean-error
  (let [{:keys [exit err]} (bb-meme "repl" "--lang" "clj")]
    (is (= 1 exit))
    (is (str/includes? err "does not support"))
    (is (not (str/includes? err "Stack trace")) (str "no stack trace; stderr=" err))))

(deftest inspect-clj-omits-metadata-keys
  (let [{:keys [exit out]} (bb-meme "inspect" "--lang" "clj")]
    (is (zero? exit))
    (is (str/includes? out "to-clj"))
    (is (not (str/includes? out "form-shape")))
    (is (not (str/includes? out "extensions")))))

;; ---------------------------------------------------------------------------
;; Scar tissue (F8 / F7, RC1b + RC2b): a file's own `ns`, `require` and `alias`
;; are in effect for the forms below them, and `::kw` resolves in the file's
;; namespace.
;;
;; This tier runs the real `bb meme`, which is Babashka — a different runtime
;; for the same `.clj` sources, with SCI in place of the JVM compiler. The
;; incremental loop lives in `meme.tools.run`, which only this tier exercises
;; under Babashka at all.
;; ---------------------------------------------------------------------------

(defn- bb-meme-in
  "Run `bb meme <args>` with `input` written to stdin. Returns {:out :err :exit}."
  [input & args]
  (let [pb (ProcessBuilder. ^java.util.List (into ["bb" "meme"] args))
        _  (.directory pb (io/file "."))
        p  (.start pb)]
    (with-open [w (io/writer (.getOutputStream p))]
      (.write w ^String input))
    (let [out (slurp (.getInputStream p))
          err (slurp (.getErrorStream p))
          exit (.waitFor p)]
      {:out out :err err :exit exit})))

(deftest run-file-with-ns-form-exits-zero
  ;; The F10 half: `bb meme run` on a file containing an `ns` form used to exit 1.
  (let [f (tmp-meme "ns(e2e.f8.demo)\ndefn(greet [] \"hi\")\nprintln(greet())\n")
        {:keys [out err exit]} (bb-meme "run" (str f))]
    (is (zero? exit) (str "stderr=" err))
    (is (= "hi" (str/trim out)))))

(deftest run-file-sees-its-own-ns-and-require-alias
  ;; The F8 half, both halves of the review's repro in one file: a syntax-quoted
  ;; symbol resolving against the file's own namespace, and against an alias the
  ;; file itself established. Measured before: `user/my-var` and `s/join`.
  (let [f (tmp-meme (str "ns(e2e.f8.aliased)\n"
                         "require('[clojure.string :as s])\n"
                         "println(`my-var)\n"
                         "println(`s/join)\n"))
        {:keys [out err exit]} (bb-meme "run" (str f))]
    (is (zero? exit) (str "stderr=" err))
    (is (= ["e2e.f8.aliased/my-var" "clojure.string/join"]
           (str/split-lines (str/trim out))))))

(deftest run-file-auto-keyword-resolves-in-the-files-namespace
  ;; F7, both defects: the keyword is the file's, and under `quote` it is a
  ;; keyword rather than the surviving call (clojure.core/read-string "::hello").
  (let [f (tmp-meme "ns(e2e.f7.demo)\nprintln(::hello)\nprintln('::hello)\n")
        {:keys [out err exit]} (bb-meme "run" (str f))]
    (is (zero? exit) (str "stderr=" err))
    (is (= [":e2e.f7.demo/hello" ":e2e.f7.demo/hello"]
           (str/split-lines (str/trim out))))))

(deftest repl-with-ns-form-exits-zero
  ;; The REPL was always F8's control — it reads and evaluates one input at a
  ;; time. This pins that it still is, now that the file runner does the same.
  (let [{:keys [out err exit]} (bb-meme-in "ns(e2e.repl.demo)\n`my-var\n" "repl")]
    (is (zero? exit) (str "stderr=" err))
    (is (str/includes? out "e2e.repl.demo/my-var") (str "stdout=" out))))

;; ---------------------------------------------------------------------------
;; Scar tissue (H8, M20, 2026-09-26 review): the output path of `transpile`
;; and `build` follows the extension table and the namespace.
;;
;; H8: every guest extension transpiled to `.clj`, so `app/port.m1cljc`
;; holding `#?(…)` became `app/port.clj`, which `require` rejects and `build`
;; could not compile. M20: a single FILE input was flattened to its basename,
;; so `src/app/core.m1clj` landed at `out/core.clj`, off the classpath path of
;; its namespace. A file's classpath path is its `ns`, so that is where a
;; single file's output goes; a directory input mirrors the directory.
;; ---------------------------------------------------------------------------

(defn- symlink? [^File f]
  (java.nio.file.Files/isSymbolicLink (.toPath f)))

(defn- delete-tree
  "Delete each directory and what it holds, removing a symbolic link rather
   than what it leads to — a fixture may hold links out of its own tree."
  [& dirs]
  (letfn [(del [^File f]
            (when (and (.isDirectory f) (not (symlink? f)))
              (run! del (.listFiles f)))
            (.delete f))]
    (doseq [d dirs :let [d (io/file d)] :when (or (.exists d) (symlink? d))]
      (del d))))

(deftest transpile-keeps-the-host-extension
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "m1clj-e2e-ext-" (System/nanoTime)))
        out-dir (str dir "-out")]
    (try
      (.mkdirs (io/file dir "app"))
      (spit (io/file dir "app" "port.m1cljc") "ns(app.port)\ndef(x #?(:clj 1 :cljs 2))\n")
      (spit (io/file dir "app" "web.m1cljs") "ns(app.web)\ndef(y 3)\n")
      (let [{:keys [exit out]} (bb-meme "transpile" (str dir) "--out" out-dir)]
        (is (zero? exit) out)
        (is (.exists (io/file out-dir "app" "port.cljc")) ".m1cljc → .cljc")
        (is (.exists (io/file out-dir "app" "web.cljs")) ".m1cljs → .cljs")
        (is (not (.exists (io/file out-dir "app" "port.clj")))))
      (finally (delete-tree dir out-dir)))))

(deftest transpile-of-one-file-lands-on-its-namespace-path
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "m1clj-e2e-nspath-" (System/nanoTime)))
        out-dir (str dir "-out")]
    (try
      (.mkdirs (io/file dir "src" "my_app"))
      (spit (io/file dir "src" "my_app" "core.m1clj") "ns(my-app.core)\ndef(x 1)\n")
      (spit (io/file dir "script.m1clj") "println(1)\n")
      (let [{:keys [exit out]} (bb-meme "transpile" (str (io/file dir "src" "my_app" "core.m1clj"))
                                        (str (io/file dir "script.m1clj")) "--out" out-dir)]
        (is (zero? exit) out)
        (is (.exists (io/file out-dir "my_app" "core.clj")) "the ns decides the path")
        (is (.exists (io/file out-dir "script.clj")) "no ns form: the file name"))
      (finally (delete-tree dir out-dir)))))

(deftest an-edn-lang-names-its-own-host-extensions
  ;; Scar (2026-09-26 Phase 0 review, finding 2). `registry/host-path` looked
  ;; the extension up in the registry, where a `--lang path.edn` lang never
  ;; is: `transpile` died on a raw NullPointerException and `to-clj` on
  ;; "Cannot open <nil> as a Writer". The CLI now passes the lang it resolved.
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "m1clj-e2e-ednlang-" (System/nanoTime)))
        out-dir (str dir "-out")
        edn (io/file dir "my.edn")]
    (try
      (.mkdirs dir)
      (spit edn (pr-str {:extension [".foo" ".fooc"]
                         :host-extensions {".fooc" ".cljc"}
                         :to-clj 'm1clj-lang.api/to-clj
                         :run 'm1clj-lang.run/run-string}))
      (spit (io/file dir "x.foo") "ns(foo.bar)\ndef(x 1)\n")
      (spit (io/file dir "y.fooc") "ns(foo.baz)\ndef(y #?(:clj 1 :cljs 2))\n")
      (let [{:keys [exit out err]} (bb-meme "transpile" (str (io/file dir "x.foo")) (str (io/file dir "y.fooc"))
                                            "--lang" (str edn) "--out" out-dir)]
        (is (zero? exit) (str out err))
        (is (.exists (io/file out-dir "foo" "bar.clj")))
        (is (.exists (io/file out-dir "foo" "baz.cljc")) "the lang's own table: .fooc → .cljc"))
      (let [{:keys [exit out err]} (bb-meme "to-clj" (str (io/file dir "y.fooc")) "--lang" (str edn))]
        (is (zero? exit) (str out err))
        (is (.exists (io/file dir "y.cljc")))
        (is (= "ns(foo.baz)\ndef(y #?(:clj 1 :cljs 2))\n" (slurp (io/file dir "y.fooc")))
            "the source is not overwritten"))
      ;; D-10. Whether a source may hold a reader conditional is a question
      ;; about its host extension, which for this lang no registry knows:
      ;; `run` passes what the lang it resolved says.
      ;; `.fooc` is a `.cljc`, and `.foo` is a `.clj`.
      (do
        (spit (io/file dir "r.fooc") "println(#?(:clj :read :cljs :read))\n")
        (spit (io/file dir "r.foo") "println(#?(:clj :read :cljs :read))\n")
        (let [{:keys [exit out err]} (bb-meme "run" "--lang" (str edn) (str (io/file dir "r.fooc")))]
          (is (zero? exit) (str out err))
          (is (= ":read\n" out)))
        (let [{:keys [exit err]} (bb-meme "run" "--lang" (str edn) (str (io/file dir "r.foo")))]
          (is (= 1 exit))
          (is (re-find #"Conditional read not allowed" err))))
      (finally (delete-tree dir out-dir)))))

(deftest build-compiles-a-cljc-guest-source
  (let [src-dir (io/file (System/getProperty "java.io.tmpdir") (str "m1clj-e2e-buildc-" (System/nanoTime)))
        aot-dir (str src-dir "-aot")]
    (try
      (.mkdirs (io/file src-dir "demo"))
      (spit (io/file src-dir "demo" "port.m1cljc") "ns(demo.port)\ndefn(which [] #?(:clj :jvm :cljs :js))\n")
      (spit (io/file src-dir "demo" "web.m1cljs") "ns(demo.web)\ndefn(only-js [] js/Date)\n")
      (let [pb (ProcessBuilder. ^java.util.List
                 ["bb" "--config" (.getAbsolutePath (io/file "bb.edn"))
                  "meme" "build" (str src-dir) "--out" aot-dir])
            _  (.directory pb src-dir)
            p  (.start pb)
            out (slurp (.getInputStream p))
            err (slurp (.getErrorStream p))
            exit (.waitFor p)]
        (is (zero? exit) (str out err))
        (is (str/includes? out "Built 1 namespace") "the .cljs output is not AOT-compiled")
        (is (.exists (io/file aot-dir "demo" "port__init.class"))))
      (finally (delete-tree src-dir (io/file src-dir "target") aot-dir)))))

;; ---------------------------------------------------------------------------
;; Symbolic links (W1, W9): a directory walk does not follow one, and
;; neither does a delete
;; ---------------------------------------------------------------------------

(defn- link!
  "Create the symbolic link `link` → `target` (a path relative to the link's
   directory, as `ln -s` takes it)."
  [link target]
  (java.nio.file.Files/createSymbolicLink
    (.toPath (io/file link)) (.toPath (io/file target))
    (make-array java.nio.file.attribute.FileAttribute 0)))

(defn- bb-meme-at
  "Run `bb --config <this project> meme <args>` in `dir`, killing it after
   `secs` seconds. Returns {:out :err :exit}, :exit :timeout if killed."
  [dir secs & args]
  (let [pb (ProcessBuilder. ^java.util.List
             (into ["bb" "--config" (.getAbsolutePath (io/file "bb.edn")) "meme"] args))
        _  (.directory pb (io/file dir))
        p  (.start pb)
        out (future (slurp (.getInputStream p)))
        err (future (slurp (.getErrorStream p)))]
    (if (.waitFor p secs java.util.concurrent.TimeUnit/SECONDS)
      {:out @out :err @err :exit (.exitValue p)}
      (do (.destroyForcibly p) (.waitFor p)
          {:out "" :err "" :exit :timeout}))))

(defn- fixture-dir [tag]
  (io/file (System/getProperty "java.io.tmpdir") (str "m1clj-e2e-" tag "-" (System/nanoTime))))

(deftest build-does-not-delete-through-a-symlink
  ;; `build` empties its staging directory first. A link inside it led the
  ;; delete into the directory it points to: `precious/` lost both files
  ;; and its subdirectory, and the build still said `Built 1 namespace(s)`.
  (let [root (fixture-dir "build-link")
        proj (io/file root "proj")
        precious (io/file root "precious")]
    (try
      (.mkdirs (io/file proj "src" "demo"))
      (.mkdirs (io/file proj "target" "m1clj"))
      (.mkdirs (io/file precious "sub"))
      (spit (io/file proj "src" "demo" "core.m1clj") "ns(demo.core)\ndefn(f [] 1)\n")
      (spit (io/file precious "important.txt") "keep")
      (spit (io/file precious "sub" "also.txt") "keep")
      (link! (io/file proj "target" "m1clj" "vendor") "../../../precious")
      (let [{:keys [exit out err]} (bb-meme-at proj 300 "build" "src" "--out" "classes")]
        (is (zero? exit) (str out err)))
      (is (= "keep" (slurp (io/file precious "important.txt"))))
      (is (= "keep" (slurp (io/file precious "sub" "also.txt"))))
      (finally (delete-tree root)))))

(deftest format-does-not-follow-a-symlink-out-of-the-tree
  ;; `format src` rewrote a file outside `src`, reached through a link.
  (let [root (fixture-dir "fmt-link")
        src (io/file root "proj" "src")
        elsewhere (io/file root "elsewhere")]
    (try
      (.mkdirs src)
      (.mkdirs elsewhere)
      (spit (io/file src "a.m1clj") "def(  a 1)\n")
      (spit (io/file elsewhere "other.m1clj") "def(  other 1)\n")
      (link! (io/file src "vendor") "../../elsewhere")
      (let [{:keys [exit out err]} (bb-meme-at root 120 "format" (str src))]
        (is (zero? exit) (str out err))
        (is (str/includes? err (str (io/file src "vendor"))) "the link is named on stderr"))
      (is (= "def( a 1)\n" (slurp (io/file src "a.m1clj"))) "the named tree is formatted")
      (is (= "def(  other 1)\n" (slurp (io/file elsewhere "other.m1clj")))
          "a file reached only through a link is not touched")
      (finally (delete-tree root)))))

(deftest a-directory-walk-ends-with-self-links
  ;; Two links to `.` made the walk exponential, up to the OS limit on link
  ;; depth: still running after 60 s.
  (let [src (fixture-dir "self-link")]
    (try
      (.mkdirs src)
      (spit (io/file src "a.m1clj") "def( a 1)\n")
      (link! (io/file src "self") ".")
      (link! (io/file src "self2") ".")
      (let [{:keys [exit out err]} (bb-meme-at src 30 "format" "--check" (str src))]
        (is (= 0 exit) (str out err))
        (is (re-find #"(?m)^1 file\(s\) checked" out) "the file is checked once, through its own path")
        (is (not (str/includes? err "did not follow"))
            "a link back into the tree leaves nothing out, so it is not named"))
      (finally (delete-tree src)))))

(deftest the-links-note-names-only-what-the-run-left-out
  ;; The note named a link to a directory the same run read, and links to
  ;; files no command would have read (`README.md` in a `.m1clj` run).
  (let [root (fixture-dir "link-note")
        src (io/file root "src")
        shared (io/file root "shared")]
    (try
      (.mkdirs (io/file src "sub"))
      (.mkdirs shared)
      (spit (io/file src "a.m1clj") "def( a 1)\n")
      (spit (io/file shared "s.m1clj") "def( s 1)\n")
      (spit (io/file root "README.md") "readme\n")
      (link! (io/file src "dirlink") "../shared")
      (link! (io/file src "s.m1clj") "../shared/s.m1clj")
      (link! (io/file src "readme") "../README.md")
      (link! (io/file src "inside") "sub")
      ;; A broken link, and a link whose target the run filters out, lead
      ;; to nothing the run reads.
      (spit (io/file src "plain.txt") "text\n")
      (link! (io/file src "broken.m1clj") "../nowhere.m1clj")
      (link! (io/file src "disguised.m1clj") "plain.txt")
      (testing "a link to a directory or a matching file whose target the run does not read is named"
        (let [{:keys [exit out err]} (bb-meme-at root 120 "format" "--check" (str src))]
          (is (zero? exit) (str out err))
          (doseq [l ["dirlink" "s.m1clj" "broken.m1clj" "disguised.m1clj"]]
            (is (str/includes? err (str (io/file src l))) (str l " in " err)))
          (is (str/includes? err "4 symbolic link(s)") err)))
      (testing "a link whose target the run reads is not"
        ;; `src/dirlink` named reads `shared/`, which holds the target of
        ;; the file link too: nothing is left out.
        (let [{:keys [exit out err]} (bb-meme-at root 120 "format" "--check" (str src)
                                                 (str (io/file src "dirlink")))]
          (is (zero? exit) (str out err))
          (is (re-find #"(?m)^2 file\(s\) checked" out) out)
          (is (not (str/includes? err (str (io/file src "dirlink")))) err)
          (is (not (str/includes? err (str (io/file src "s.m1clj")))) err)
          (is (str/includes? err "2 symbolic link(s)") err)))
      (finally (delete-tree root)))))

(deftest an-unreadable-directory-fails-the-run
  ;; A directory the walk could not list was skipped without a word: a
  ;; `format --check` gate passed having checked none of it.
  (let [src (fixture-dir "locked")
        locked (io/file src "locked")]
    (try
      (.mkdirs locked)
      (spit (io/file src "a.m1clj") "def( a 1)\n")
      (spit (io/file locked "b.m1clj") "def(  b 1)\n")
      (.setReadable locked false false)
      (when-not (.canRead locked) ; root reads everything; nothing to test then
        (let [{:keys [exit out err]} (bb-meme-at src 120 "format" "--check" (str src))]
          (is (= 1 exit) (str out err))
          (is (str/includes? err (str "Cannot read directory: " locked)) err)
          (is (str/includes? out "1 unreadable directory") out))
        (testing "reached twice, it is one directory"
          (let [{:keys [out err]} (bb-meme-at src 120 "format" "--check" (str src)
                                              (str src "/./locked"))]
            (is (= 1 (count (re-seq #"Cannot read directory" err))) err)
            (is (str/includes? out "1 unreadable directory") out)))
        (testing "with --stdout too"
          (let [{:keys [exit err]} (bb-meme-at src 120 "to-clj" "--stdout" (str src))]
            (is (= 1 exit) err)
            (is (str/includes? err "Cannot read directory") err))))
      (finally
        (.setReadable locked true false)
        (delete-tree src)))))

(deftest a-directory-that-cannot-be-searched-fails-the-run
  ;; `r--`, as `chmod -R 644` leaves a directory: it lists its entries, and
  ;; none of them can be `stat`ed, so each was neither file nor directory and
  ;; was passed over. A `format --check` gate passed.
  (let [src (fixture-dir "noexec")
        noexec (io/file src "noexec")]
    (try
      (.mkdirs noexec)
      (spit (io/file src "a.m1clj") "def( a 1)\n")
      (spit (io/file noexec "b.m1clj") "def(  b 1)\n")
      (.setExecutable noexec false false)
      (when-not (.exists (io/file noexec "b.m1clj")) ; root searches everything
        (let [{:keys [exit out err]} (bb-meme-at src 120 "format" "--check" (str src))]
          (is (= 1 exit) (str out err))
          (is (str/includes? err (str "Cannot read directory: " noexec)) err)))
      (finally
        (.setExecutable noexec true false)
        (delete-tree src)))))

;; ---------------------------------------------------------------------------
;; W36: under Babashka nothing wraps what a program throws, and `meme run`
;; took any `ex-info` with a `:line` for a reader error. A program's own
;; `{:line 1}` was shown against the script's line 1 with a caret, and a
;; `:file` it named was slurped and shown. Only the reader's errors are
;; positioned now.
;; ---------------------------------------------------------------------------

(deftest run-positions-only-the-readers-errors
  (let [secret (doto (File/createTempFile "m1clj-w36-secret" ".txt")
                 (.deleteOnExit)
                 (spit "SECRET-CONTENT\n"))]
    (testing "a program's :line is not a script position"
      (let [f (tmp-meme "println(\"before\")\nthrow(ex-info(\"boom\" {:line 1 :col 1}))\n")
            {:keys [exit out err]} (bb-meme "run" (str f))]
        (is (= 1 exit))
        (is (= "before\n" out))
        (is (str/includes? err "boom") err)
        (is (not (str/includes? err "println(\"before\")")) err)))
    (testing "a program's :file is not read"
      (let [f (tmp-meme (str "throw(ex-info(\"boom\" {:line 1 :col 1 :file "
                             (pr-str (str secret)) "}))\n"))
            {:keys [exit err]} (bb-meme "run" (str f))]
        (is (= 1 exit))
        (is (str/includes? err "boom") err)
        (is (not (str/includes? err "SECRET-CONTENT")) err)
        (is (not (str/includes? err (str "In " secret))) err)))
    (testing "the reader's own error is still shown against the script"
      (let [f (tmp-meme "println(\"ok\")\nfoo(\n")
            {:keys [exit err]} (bb-meme "run" (str f))]
        (is (= 1 exit))
        (is (str/includes? err "foo(") err)
        (is (str/includes? err "^") err)))))

;; ---------------------------------------------------------------------------
;; V5: `format` had no stdin mode — `echo 'f(x)' | bb meme format -` printed
;; the usage line, and an editor integration had to write a temporary file.
;; `format -` reads stdin and writes stdout.
;; ---------------------------------------------------------------------------

(deftest format-dash-reads-stdin-and-writes-stdout
  (testing "stdin is formatted onto stdout"
    (let [{:keys [out exit err]} (bb-meme-in "def(  x   1)" "format" "-")]
      (is (= 0 exit) err)
      (is (= "def( x 1)\n" out))))
  (testing "--lang chooses the reader"
    (let [{:keys [out exit err]} (bb-meme-in "def(xs   (1 2))" "format" "-" "--lang" "m2clj")]
      (is (= 0 exit) err)
      (is (= "def( xs (1 2))\n" out))))
  ;; Babashka 1.12.217's babashka.cli read every option after a bare `-` as
  ;; a flag, its value as a second input: CI's Babashka failed the row above
  ;; and this one, where 1.13.231 passed both.
  (testing "an option's value after `-` is the option's"
    (let [{:keys [out exit err]} (bb-meme-in "def(  x   1)" "format" "-" "--width" "80")]
      (is (= 0 exit) err)
      (is (= "def( x 1)\n" out) err)))
  (testing "--check says whether stdin is canonical, and writes no output"
    (let [r1 (bb-meme-in "def( x 1)\n" "format" "-" "--check")
          r2 (bb-meme-in "def(  x 1)\n" "format" "-" "--check")]
      (is (= 0 (:exit r1)) (pr-str r1))
      (is (= 1 (:exit r2)) (pr-str r2))
      (is (not (str/includes? (:out r2) "def(")) (:out r2))))
  (testing "a read error is shown against stdin"
    (let [{:keys [exit err]} (bb-meme-in "foo(\n" "format" "-")]
      (is (= 1 exit))
      (is (str/includes? err "<stdin>") err)))
  (testing "`-` takes no other input"
    (let [f (tmp-meme "def(x 1)")
          {:keys [exit err]} (bb-meme-in "" "format" "-" (str f))]
      (is (= 1 exit))
      (is (str/includes? err "-") err))))

;; ---------------------------------------------------------------------------
;; W7: the documented JVM command was `clojure -T:meme run`, and tool mode
;; drops the project's `:paths` — a guest script requiring the project's own
;; Clojure could not find it. `build` copied the running classpath into
;; `-Sdeps {:paths …}`, which replaced the project's, so `-T:meme build` and
;; `bb meme build` failed the same way; and three commands had other names
;; under `-X` than under `bb meme`. One scratch project, one run per route.
;; ---------------------------------------------------------------------------

(defn- sh-in
  "Run `cmd` in `dir`: {:out :err :exit}."
  [dir & cmd]
  (let [p (-> (ProcessBuilder. ^java.util.List (vec cmd))
              (.directory (io/file dir))
              (.start))
        out (future (slurp (.getInputStream p)))
        err (future (slurp (.getErrorStream p)))]
    {:exit (.waitFor p) :out @out :err @err}))

(defn- scratch-project []
  (let [repo (.getCanonicalPath (io/file "."))
        dir (doto (File/createTempFile "m1clj-w7-project" "") (.delete) (.mkdirs))]
    (spit (io/file dir "deps.edn")
          (pr-str {:paths ["src"]
                   :aliases {:meme {:extra-deps {'meme/meme-clj {:local/root repo}}
                                    :deps {'meme/meme-clj {:local/root repo}}
                                    :ns-default 'meme.cli}}}))
    (.mkdirs (io/file dir "src" "app"))
    (spit (io/file dir "src" "app" "helper.clj") "(ns app.helper)\n(defn greeting [] \"hello\")\n")
    (spit (io/file dir "src" "app" "core.m1clj")
          "ns(app.core :require([app.helper :as h]))\ndefn(run [] h/greeting())\n")
    (spit (io/file dir "hello.m1clj") "require('[app.helper :as h])\nprintln(h/greeting())\n")
    dir))

(deftest every-jvm-route-sees-the-project
  (let [dir (scratch-project)
        repo (.getCanonicalPath (io/file "."))
        built? #(.isFile (io/file dir "target" "classes" "app" "core__init.class"))
        clean! #(doseq [f (reverse (file-seq (io/file dir "target")))] (.delete ^File f))]
    (try
      (testing "-X:meme run sees the project's code"
        (let [{:keys [exit out err]} (sh-in dir "clojure" "-X:meme" "run" ":file" "\"hello.m1clj\"")]
          (is (= 0 exit) err)
          (is (= "hello\n" out))))
      (testing "-T:meme does not: tool mode drops the project, as the docs say"
        (let [{:keys [exit err]} (sh-in dir "clojure" "-T:meme" "run" ":file" "\"hello.m1clj\"")]
          (is (not= 0 exit))
          (is (str/includes? err "app/helper") err)))
      (doseq [[route cmd] [["-X:meme" ["clojure" "-X:meme" "build" ":file" "\"src\""]]
                           ["-T:meme" ["clojure" "-T:meme" "build" ":file" "\"src\""]]
                           ["bb meme" ["bb" "--config" (str repo "/bb.edn") "meme" "build" "src"]]]]
        (testing (str route " build compiles a guest namespace that requires the project's code")
          (clean!)
          (let [{:keys [exit out err]} (apply sh-in dir cmd)]
            (is (= 0 exit) (str out err))
            (is (built?) (str route " wrote no class")))))
      (testing "-X:meme has the bb meme names"
        (let [{:keys [exit err]} (sh-in dir "clojure" "-X:meme" "transpile" ":file" "\"src\"" ":out" "\"out\"")]
          (is (= 0 exit) err)
          (is (.isFile (io/file dir "out" "app" "core.clj"))))
        (let [{:keys [exit out err]} (sh-in dir "clojure" "-X:meme" "inspect")]
          (is (= 0 exit) err)
          (is (str/includes? out "Lang: m1clj")))
        (let [{:keys [exit err]} (sh-in dir "clojure" "-X:meme" "format" ":file" "\"hello.m1clj\"" ":stdout" "true")]
          (is (= 0 exit) err)))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))

;; W71, found by Phase D's review. Under `clojure -X:meme`, `cli-exit!`
;; reached `clojure.run.exec` as an exception: every failure was printed as
;; an execution error at `cli-exit!` with a "Full report" file, and exited
;; 1 whatever its code, so `build` lost the AOT run's. Options a command
;; does not take were accepted: `to-clj :check true` reported "would
;; reformat", and `transpile :stdout true` was ignored. The -X route now
;; ends as `-main` does, and checks options against `bb meme`'s specs.
(deftest the-x-route-ends-as-bb-meme-does
  (let [dir (scratch-project)
        x   #(apply sh-in dir "clojure" "-X:meme" %&)
        clean? #(not (or (str/includes? % "Execution error") (str/includes? % "Full report")))]
    (try
      (testing "a failure is the command's message and exit"
        (let [{:keys [exit err]} (x "format" ":file" "\"nope.m1clj\"")]
          (is (= 1 exit))
          (is (str/includes? err "nope.m1clj: no such file") err)
          (is (clean? err) err)))
      (testing "an option the command does not take is refused, as `bb meme` refuses it"
        (doseq [[cmd opt] [["to-clj" ":check"] ["transpile" ":stdout"]]]
          (let [{:keys [exit out err]} (x cmd ":file" "\"hello.m1clj\"" opt "true" ":out" "\"out\"")]
            (is (= 1 exit) (str cmd " " opt))
            (is (str/includes? err (str "Unknown option: " (if (= ":check" opt) ":check" ":stdout")))
                (str cmd " " opt ": " err))
            (is (not (str/includes? out "would reformat")) out)
            (is (clean? err) err))))
      ;; Phase E review 7: `version` and the help took none, where `bb meme`
      ;; takes any.
      (testing "version and help take any option, as under `bb meme`"
        (let [{:keys [exit out err]} (x "version" ":verbose" "true")]
          (is (= 0 exit) err)
          (is (str/starts-with? out "meme ") out))
        (let [{:keys [exit out err]} (x "help" ":verbose" "true")]
          (is (= 0 exit) err)
          (is (str/includes? out "Commands:") out))
        (let [{:keys [exit out]} (bb-meme "version" "--verbose")]
          (is (= 0 exit))
          (is (str/starts-with? out "meme ") out))
        (let [{:keys [exit out]} (bb-meme "--verbose")]
          (is (= 0 exit))
          (is (str/includes? out "Commands:") out)))
      (testing "a value of the wrong type is refused"
        (let [{:keys [exit err]} (x "format" ":file" "\"hello.m1clj\"" ":width" "\"80\"")]
          (is (= 1 exit))
          (is (str/includes? err "Invalid value for option :width") err)))
      (testing "a word is a string, and :file takes several inputs"
        (let [{:keys [exit out err]} (x "inspect" ":lang" "m2clj")]
          (is (= 0 exit) err)
          (is (str/includes? out "Lang: m2clj")))
        (let [{:keys [exit out err]} (x "format" ":file" "[\"hello.m1clj\" \"src\"]" ":stdout" "true")]
          (is (= 0 exit) err)
          (is (str/includes? out "h/greeting()"))
          (is (str/includes? out "defn("))))
      (testing "the exit code is the command's: build's is the AOT run's"
        (spit (io/file dir "src" "app" "core.m1clj") "ns(app.core)\nSystem/exit(7)\n")
        (let [{:keys [exit err]} (x "build" ":file" "\"src\"")]
          (is (= 7 exit) err)
          (is (str/includes? err "AOT compile failed (exit 7)") err)
          (is (clean? err) err)))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))
