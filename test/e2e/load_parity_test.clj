(ns e2e.load-parity-test
  "G4 — load parity (the 2026-09-26 remediation plan, invariants I5 and I8).

   A guest file must behave exactly like the equivalent `.clj` file under
   `clojure.core/load`: the same dynamic-var isolation, `*file*`, line
   numbers, namespace and result. `Compiler.load` pushes bindings for `*ns*`,
   `*file*`, `*warn-on-reflection*`, `*unchecked-math*`, `*data-readers*` and
   `*read-eval*`, and reads forms carrying `:line`/`:column`; each case below
   probes one of those clauses. And it throws one thing, a CompilerException
   around whatever went wrong (D-9): five cases probe its class, phase,
   position, source and cause. Two more probe what a macro is handed, and
   what a syntax-quoted form's metadata keeps.

   Each case is a `.clj` fixture and its m1clj twin, laid out on the same
   lines. Clojure loads the first three ways — `load-file`, `load-string`,
   `require` — and each is the oracle for the guest paths that claim to be
   it: `load-file` through the loader and `m1clj-lang.run/run-file`,
   `run-string`, and `require` through the loader. The facts each path
   observes are compared with its oracle's.

   All of it runs in ONE fresh JVM, the paths isolated by a binding frame
   each: the thing under test is what a load does to the caller's dynamic
   state, and a test JVM that other tests have already loaded into cannot
   show that.

   A path that disagrees is named by finding id in `known-bad`; the phase
   that fixes a finding deletes its rows, and a row that starts to agree
   fails."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]))

;; ---------------------------------------------------------------------------
;; Fixtures: each case as a .clj file and its m1clj twin, line for line
;; ---------------------------------------------------------------------------

(def ^:private cases
  "case → [clj m1clj]. `NS` is replaced by the namespace the fixture is
   loaded as, which differs by path: see `fixture-ns`."
  {:var-meta           ["(ns NS)\n\n(defn f [] 1)\n"
                        "ns(NS)\n\ndefn(f [] 1)\n"]
   :dynamic-vars       ["(ns NS)\n(set! *unchecked-math* true)\n(set! *warn-on-reflection* true)\n(set! *data-readers* (assoc *data-readers* 'g4/t identity))\n"
                        "ns(NS)\nset!(*unchecked-math* true)\nset!(*warn-on-reflection* true)\nset!(*data-readers* assoc(*data-readers* 'g4/t identity))\n"]
   :ns-after           ["(ns NS)\n"
                        "ns(NS)\n"]
   :result             ["(ns NS)\n(+ 1 2)\n"
                        "ns(NS)\n+(1 2)\n"]
   :compile-error      ["(ns NS)\n\n\n(undefined-symbol-xyz)\n"
                        "ns(NS)\n\n\nundefined-symbol-xyz()\n"]
   :file-binding       ["(ns NS)\n(def file *file*)\n"
                        "ns(NS)\ndef(file *file*)\n"]
   ;; What a stack frame of the file's code names: the source name and line
   ;; `Compiler.load` compiles into the class.
   :stack-frame        ["(ns NS)\n\n(defn f []\n  (throw (ex-info \"boom\" {})))\n"
                        "ns(NS)\n\ndefn(f []\n  throw(ex-info(\"boom\" {})))\n"]
   ;; `Compiler.load` binds `*read-eval*` to true, whatever the caller has.
   :read-eval          ["(ns NS)\n(def re *read-eval*)\n"
                        "ns(NS)\ndef(re *read-eval*)\n"]
   ;; The dynamic-vars fixture again, loaded from a thread with no binding
   ;; frames: `load` establishes the frame `set!` needs.
   :raw-thread         ["(ns NS)\n(set! *unchecked-math* true)\n"
                        "ns(NS)\nset!(*unchecked-math* true)\n"]
   ;; What a load THROWS (D-9). `Compiler.load` wraps whatever a form raises
   ;; in a CompilerException: phase `:execution`, the source's path, and the
   ;; position where the form before it ended — whitespace skipped, a
   ;; comment or a `#_` not. Here that is the `do`, at 4:3.
   :runtime-error      ["(ns NS)\n\n(defn f [] (throw (ex-info \"boom\" {:k 1})))\n  (do (f))\n"
                        "ns(NS)\n\ndefn(f [] throw(ex-info(\"boom\" {:k 1})))\n  do(f())\n"]
   ;; … and here the comment, at 3:3: two lines above the form that throws.
   :runtime-error-after-comment
   ["(ns NS)\n(def a 1)\n  ;; why\n\n  #_(x) (do (throw (Error. \"e\")))\n"
    "ns(NS)\ndef(a 1)\n  ;; why\n\n  #_x() do(throw(Error.(\"e\")))\n"]
   ;; A `def`'s init is evaluated by the compiler's own `eval`, which wraps
   ;; it itself: at the init's position, and under the source's NAME.
   :runtime-error-in-def ["(ns NS)\n(def b\n    (throw (ex-info \"boom\" {})))\n"
                          "ns(NS)\ndef(b\n    throw(ex-info(\"boom\" {})))\n"]
   :macro-error        ["(ns NS)\n(defmacro m [] (throw (ex-info \"in macro\" {})))\n\n (m)\n"
                        "ns(NS)\ndefmacro(m [] throw(ex-info(\"in macro\" {})))\n\n m()\n"]
   ;; A source that cannot be read: phase `:read-source`. Where, and in what
   ;; words, is each reader's own; that it is a CompilerException naming the
   ;; source is not.
   :read-error         ["(ns NS)\n(def a [1 2\n"
                        "ns(NS)\ndef(a [1 2\n"]
   ;; A reader conditional in a source that is not a `.cljc` (D-10): `load`
   ;; refuses it, `Conditional read not allowed`, even where the form would
   ;; be thrown away. Each fixture here is a `.clj` and a `.m1clj`.
   :conditional-read   ["(ns NS)\n(def a #?(:clj 1 :default 2))\n"
                        "ns(NS)\ndef(a #?(:clj 1 :default 2))\n"]
   :conditional-read-discarded
   ["(ns NS)\n(def a 1)\n#_#?(:clj 1)\n"
    "ns(NS)\ndef(a 1)\n#_#?(:clj 1)\n"]
   ;; What a macro is handed. A map literal past 8 entries is a hash map,
   ;; its keys in hash order.
   :macro-map
   ["(ns NS)\n(defmacro seen [m] (pr-str [(.getName (class m)) (vec (keys m))]))\n(def s (seen {:a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9}))\n"
    "ns(NS)\ndefmacro(seen [m] pr-str([.getName(class(m)) vec(keys(m))]))\ndef(s seen({:a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9}))\n"]
   ;; Metadata on a syntax-quoted form is quoted whole: the user's `:file`
   ;; and `:line`, and the column the reader placed the form at. The twins
   ;; put the `^` in the same column.
   :syntax-quoted-meta
   ["(ns NS)\n(def s (meta `^{:file \"gen.clj\" :line 10} (inc 1)))\n"
    "ns(NS)\ndef( s meta( `^{:file \"gen.clj\" :line 10} inc(1)))\n"]})

(def ^:private oracles
  "guest path → the Clojure path it must agree with."
  {:guest-load-file  :load-file      ; the loader's `load-file` branch
   :guest-run-file   :load-file      ; `m1clj-lang.run/run-file`
   :guest-run-string :load-string    ; `m1clj-lang.run/run-string`
   :guest-require    :require})      ; the loader's `load` branch

(def ^:private known-bad
  "[case path] → finding(s). The oracle paths never appear here.

   Empty from Phase 4 to Phase E: every path loads inside the one
   `meme.tools.run/with-load-context`. The 26 rows it held named C6 (a
   `set!` of a compiler var leaked to the caller, and threw on a thread with
   no frame), M24 and G4-2 (`run-file` and `run-string` left the caller's
   `*file*`), G4-1 (the loader's `load-file` bound the path as given, where
   `load-file` binds the absolute one) and H3 (no path bound the source
   name, so a stack frame named the caller's file).

   Phase E's probes of what a macro is handed: W11 (a map literal past 8
   entries reaches it as an array map in source order) and W10 (a
   syntax-quoted form's `:file`, `:line` and `:column` are dropped)."
  (into {} (for [[case finding] {:macro-map :W11 :syntax-quoted-meta :W10}
                 path [:guest-load-file :guest-run-file :guest-run-string :guest-require]]
             [[case path] finding])))

;; ---------------------------------------------------------------------------
;; The driver, evaluated in the fresh JVM
;; ---------------------------------------------------------------------------
;;
;; It runs IN the fixture directory, with every file named relatively: a
;; path that binds `*file*` as given and one that binds it absolute differ
;; only there. Facts are normalized so the twins can be compared — the
;; fixture directory, the `.clj`/`.m1clj` extension and the `c`/`m` segment
;; of a required namespace are replaced by placeholders.

(def ^:private driver
  "(require '[meme.loader :as loader] '[m1clj-lang.run :as m1-run] '[clojure.java.io :as io] '[clojure.string :as str])
   (loader/install!)
   (def dir (.getCanonicalPath (io/file \".\")))
   (defn norm [x]
     (cond (string? x) (-> x
                           (str/replace (str (.getAbsolutePath (io/file \".\"))) \"<abs>\")
                           (str/replace dir \"<dir>\")
                           (str/replace #\"\\.(clj|m1clj)\\b\" \".<ext>\")
                           (str/replace #\"g4r([./])[cm]([./])\" \"g4r$1<t>$2\"))
           (map? x) (into {} (map (fn [[k v]] [k (norm v)])) x)
           (coll? x) (mapv norm x)
           :else x))
   (defn fixture-ns [probe path]
     (let [n (str/replace (name probe) \"-\" \"_\")]
       (case path
         :require       (symbol (str \"g4r.c.\" n))
         :guest-require (symbol (str \"g4r.m.\" n))
         (symbol (str \"g4.\" n)))))
   (defn fixture-file [probe path]
     (str (str/replace (str (fixture-ns probe path)) \".\" \"/\")
          (if (#{:load-file :load-string :require} path) \".clj\" \".m1clj\")))
   (defn error-facts [^Throwable e]
     (let [chain (take-while some? (iterate #(.getCause ^Throwable %) e))
           d (some #(let [d (ex-data %)] (when (or (:clojure.error/line d) (:line d)) d)) chain)]
       {:line (or (:clojure.error/line d) (:line d))
        :source (:clojure.error/source d)}))
   (defn thrown-facts [^Throwable e]
     (let [d (ex-data e) c (.getCause e)]
       {:class (.getName (class e))
        :phase (:clojure.error/phase d) :line (:clojure.error/line d) :column (:clojure.error/column d)
        :source (:clojure.error/source d) :symbol (:clojure.error/symbol d)
        :message (.getMessage e)
        :cause-class (some-> c class .getName) :cause-message (some-> c .getMessage)
        :cause-data (some-> c ex-data)}))
   (defn load-by [probe path]
     (let [file (fixture-file probe path)]
       (case path
         (:load-file :guest-load-file) (load-file file)
         :guest-run-file               (m1-run/run-file file)
         :load-string                  (load-string (slurp file))
         :guest-run-string             (m1-run/run-string (slurp file))
         (:require :guest-require)     (do (require (fixture-ns probe path) :reload) nil))))
   (defn observe [probe path]
     (let [v (fn [sym] (resolve (symbol (str (fixture-ns probe path)) (str sym))))]
       (binding [*ns* (the-ns 'user) *unchecked-math* false *warn-on-reflection* false
                 *data-readers* *data-readers* *read-eval* false]
         (case probe
           :var-meta (do (load-by probe path) (select-keys (meta (v 'f)) [:line :file]))
           :dynamic-vars (do (load-by probe path)
                             [*unchecked-math* *warn-on-reflection* (contains? *data-readers* 'g4/t)])
           :ns-after (do (load-by probe path) (str *ns*))
           :result (load-by probe path)
           :compile-error (try (load-by probe path) :no-error (catch Throwable e (error-facts e)))
           (:runtime-error :runtime-error-after-comment :runtime-error-in-def :macro-error)
           (try (load-by probe path) :no-error (catch Throwable e (thrown-facts e)))
           :read-error (try (load-by probe path) :no-error
                            (catch Throwable e (select-keys (thrown-facts e) [:class :phase :source])))
           (:conditional-read :conditional-read-discarded)
           (try (load-by probe path) :no-error
                (catch Throwable e
                  (-> (thrown-facts e)
                      (select-keys [:class :phase :source :line :cause-message])
                      ;; The toolkit's message goes on to say where.
                      (update :cause-message #(str/starts-with? (str %) \"Conditional read not allowed\")))))
           :file-binding (do (load-by probe path) @(v 'file))
           (:macro-map :syntax-quoted-meta) (do (load-by probe path) @(v 's))
           :stack-frame (do (load-by probe path)
                            (try ((v 'f)) :no-throw
                                 (catch Exception e
                                   (let [^StackTraceElement el (first (.getStackTrace e))]
                                     [(.getFileName el) (.getLineNumber el)]))))
           :read-eval (do (load-by probe path) [@(v 're) *read-eval*])
           :raw-thread (let [p (promise)]
                         (doto (Thread. (fn [] (deliver p (try (load-by probe path) :ok
                                                              (catch Throwable _ :threw)))))
                           (.start))
                         (deref p 60000 :timeout))))))
   (prn (into (sorted-map)
              (for [probe [:var-meta :dynamic-vars :ns-after :result :compile-error :file-binding
                           :stack-frame :read-eval :raw-thread
                           :runtime-error :runtime-error-after-comment :runtime-error-in-def
                           :macro-error :read-error
                           :conditional-read :conditional-read-discarded
                           :macro-map :syntax-quoted-meta]
                    path [:load-file :guest-load-file :guest-run-file
                          :load-string :guest-run-string
                          :require :guest-require]]
                [[probe path] (norm (observe probe path))])))")

(defn- run-driver [^File dir]
  (let [driver-file (io/file dir "driver.clj")
        _ (spit driver-file driver)
        root (.getCanonicalPath (io/file "."))
        paths-edn (str "{:paths ["
                       (str/join " " (map pr-str (cons "." (map #(str root "/" %)
                                                                ["src" "m1clj-lang/src" "m2clj-lang/src"
                                                                 "clj-lang/src" "jolt-lang/src" "resources"]))))
                       "]}")
        pb (ProcessBuilder. ^java.util.List
            ["clojure" "-Sdeps" paths-edn "-M" "driver.clj"])
        _  (.directory pb dir)
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))
        exit (.waitFor p)]
    {:out out :err err :exit exit}))

(defn- temp-dir []
  (doto (File/createTempFile "m1clj-load-parity-" "") (.delete) (.mkdirs)))

(defn- spit-fixture! [dir ns-name ext text]
  (let [f (io/file dir (str (str/replace ns-name "." "/") ext))]
    (io/make-parents f)
    (spit f (str/replace text "NS" ns-name))))

(defn load-parity-facts
  "Write the fixtures, run the driver in a fresh JVM, return its facts."
  []
  (let [dir (temp-dir)]
    (try
      (doseq [[case [clj m1clj]] cases
              :let [n (str/replace (name case) "-" "_")]]
        (spit-fixture! dir (str "g4." n) ".clj" clj)
        (spit-fixture! dir (str "g4." n) ".m1clj" m1clj)
        (spit-fixture! dir (str "g4r.c." n) ".clj" clj)
        (spit-fixture! dir (str "g4r.m." n) ".m1clj" m1clj))
      (let [{:keys [out err exit]} (run-driver dir)]
        {:exit exit :err err
         :facts (when (zero? exit) (edn/read-string (last (str/split-lines out))))})
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))

(deftest a-guest-file-loads-like-its-clj-twin
  (let [{:keys [exit err facts]} (load-parity-facts)]
    (is (zero? exit) err)
    (when facts
      (doseq [case (keys cases)
              [path oracle-path] oracles
              :let [oracle (facts [case oracle-path])
                    actual (facts [case path])
                    bad (known-bad [case path])]]
        (testing (str case " via " path)
          (if bad
            (is (not= oracle actual)
                (str "known-bad " bad " now matches " oracle-path " — delete its row"))
            (is (= oracle actual)
                (str oracle-path " observes " (pr-str oracle) ", " path " " (pr-str actual)))))))))

;; ---------------------------------------------------------------------------
;; The command line: `bb meme run x.m1clj …` against `bb x.clj …`
;; ---------------------------------------------------------------------------

(defn- bb [dir & args]
  (let [pb (ProcessBuilder. ^java.util.List (into ["bb"] args))
        _  (.directory pb (io/file dir))
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))]
    {:out (str/trim out) :err err :exit (.waitFor p)}))

(def ^:private script
  ["(ns-unmap *ns* 'f)\n(defn f [] 1)\n(prn [(str *ns*) ::k *command-line-args* *file* (select-keys (meta #'f) [:file :line])])\n"
   "ns-unmap(*ns* 'f)\ndefn(f [] 1)\nprn([str(*ns*) ::k *command-line-args* *file* select-keys(meta(var(f)) [:file :line])])\n"])

(def ^:private command-lines
  "What is written after the script's path. Everything there is the
   program's: `bb x.clj` and `clojure -M x.clj` hand it over verbatim, `--`
   included, and hand over nil when there is nothing."
  [[]
   ["a" "b"]
   ["--platform" "cljs"]            ; M19: was taken as a runner option
   ["a" "--lang" "m2clj"]
   ["--lang" "m2clj"]               ; M19: was taken as the CLI's own option
   ["--" "a"]])

(deftest the-cli-runs-a-guest-file-as-the-host-runs-a-clj-file
  ;; H7: `bb meme run` evaluated in bb's task namespace `user-<uuid>`, which
  ;; changes on every run, so a `::kw` a script wrote out differed every
  ;; time. M19: a flag written after the script was parsed as an option of
  ;; the runner. M24: `*file*` was not the script.
  (let [dir (temp-dir)
        root (.getCanonicalPath (io/file "."))
        norm #(-> %
                  (str/replace (.getCanonicalPath ^File dir) "<dir>")
                  (str/replace (.getAbsolutePath ^File dir) "<dir>")
                  (str/replace #"\.(clj|m1clj)\b" ".<ext>"))]
    (try
      (spit (io/file dir "probe.clj") (first script))
      (spit (io/file dir "probe.m1clj") (second script))
      (doseq [args command-lines]
        (testing (pr-str args)
          (let [oracle (apply bb dir "probe.clj" args)
                guest (apply bb dir "--config" (str root "/bb.edn") "meme" "run" "probe.m1clj" args)]
            (is (zero? (:exit oracle)) (:err oracle))
            (is (zero? (:exit guest)) (:err guest))
            (is (str/starts-with? (:out oracle) "[\"user\" :user/k"))
            (is (= (norm (:out oracle)) (norm (:out guest)))))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))

(def ^:private endings
  "How a script ends, as [name clj m1clj]. Compared on stdout and exit code;
   what Babashka writes to stderr about an error is its own report."
  [;; P4-R9: what was printed before the failure is still shown …
   ["unflushed-output"
    "(print \"partial\")\n(throw (Exception. \"x\"))\n"
    "print(\"partial\")\nthrow(Exception.(\"x\"))\n"]
   ;; … and Babashka's way for a script to choose its exit code is honoured.
   ["babashka-exit"
    "(print \"partial\")\n(throw (ex-info \"bye\" {:babashka/exit 3}))\n"
    "print(\"partial\")\nthrow(ex-info(\"bye\" {:babashka/exit 3}))\n"]])

(deftest the-cli-ends-a-script-as-the-host-does
  (let [dir (temp-dir)
        root (.getCanonicalPath (io/file "."))]
    (try
      (doseq [[nm clj m1] endings]
        (testing nm
          (spit (io/file dir (str nm ".cljc")) clj)
          (spit (io/file dir (str nm ".m1cljc")) m1)
          (let [oracle (bb dir (str nm ".cljc"))
                guest (bb dir "--config" (str root "/bb.edn") "meme" "run" (str nm ".m1cljc"))]
            (is (= (:out oracle) (:out guest)))
            (is (= (:exit oracle) (:exit guest)) (:err guest)))))
      ;; Not compared with Babashka, by decision (D-11): `bb` reads a
      ;; top-level `#?@` as `#?` and runs this script to its end. A guest
      ;; source is read by Clojure's rules under either host, and `load`
      ;; refuses it (G6-1). Phase 4's review had made the guest follow
      ;; Babashka here (P4-R4).
      (testing "a top-level #?@ is refused under Babashka as under Clojure"
        (spit (io/file dir "splice.m1cljc")
              "println(:before)\n#?@(:clj [println(:x) println(:y)])\nprintln(:after)\n")
        (let [guest (bb dir "--config" (str root "/bb.edn") "meme" "run" "splice.m1cljc")]
          (is (= ":before" (str/trim (:out guest))))
          (is (not (zero? (:exit guest))))
          (is (str/includes? (:err guest) "Reader conditional splicing not allowed at the top level")
              (:err guest))))
      (testing "an option before the command (P4-R7)"
        (spit (io/file dir "q.m1clj") "prn((1 2 3))\n")
        (let [guest (bb dir "--config" (str root "/bb.edn") "meme" "--lang" "m2clj" "run" "q.m1clj")]
          (is (= "(1 2 3)" (:out guest)) (:err guest))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; The REPL: a guest session against the host's own
;; ---------------------------------------------------------------------------

(def ^:private repl-session
  "One session, as [clj m1clj] lines. What it prints to stdout — prompts and
   values — is what is compared: an error is printed to stderr, by the host
   in both, and a reader error has no twin."
  [["(+ 1 2)"                          "+(1 2)"]
   ["(inc *1)"                         "inc(*1)"]                  ; M25
   ["[*1 *2 *3]"                       "[*1 *2 *3]"]
   ["(/ 1 0) (println :after)"         "/(1 0) println(:after)"]   ; the line goes on
   ["(ex-message *e)"                  "ex-message(*e)"]           ; M25
   ["1 2"                              "1 2"]
   [""                                 ""]
   ["[(str *ns*) ::k]"                 "[str(*ns*) ::k]"]          ; H7
   ["(ns g4.repl)"                     "ns(g4.repl)"]
   ["::k"                              "::k"]
   ["(set! *unchecked-math* true)"     "set!(*unchecked-math* true)"]
   ["*unchecked-math*"                 "*unchecked-math*"]
   ["(def x 5)"                        "def(x 5)"]
   ["(inc x)"                          "inc(x)"]])

(defn- pipe
  "Run `cmd` in `dir` with `input` on stdin; return its stdout."
  [dir input cmd]
  (let [pb (ProcessBuilder. ^java.util.List cmd)
        _  (.directory pb (io/file dir))
        p  (.start pb)]
    (future (slurp (.getErrorStream p)))
    (with-open [w (io/writer (.getOutputStream p))] (.write w ^String input))
    (let [out (slurp (.getInputStream p))]
      (.waitFor p)
      out)))

(defn- drop-banner [out] (subs out (inc (str/index-of out "\n"))))

(deftest a-guest-repl-session-is-the-hosts
  (let [root (.getCanonicalPath (io/file "."))
        clj (str (str/join "\n" (map first repl-session)) "\n")
        m1clj (str (str/join "\n" (map second repl-session)) "\n")
        paths-edn (str "{:paths ["
                       (str/join " " (map #(pr-str (str root "/" %))
                                          ["src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src" "jolt-lang/src" "resources"]))
                       "]}")
        dir (temp-dir)]
    (try
      (testing "Clojure: clojure.main/repl"
        (let [oracle (pipe dir clj ["clojure" "-Sdeps" "{:paths []}" "-M" "-e" "(clojure.main/repl)"])
              guest (pipe dir m1clj ["clojure" "-Sdeps" paths-edn "-M" "-e"
                                     "(require 'meme.cli) (meme.cli/repl {})"])]
          (is (str/includes? oracle "user=> 4\nuser=> [4 3 nil]\n"))
          (is (= oracle (drop-banner guest)))))
      (testing "Babashka: its clojure.main/repl, and `bb meme repl`"
        (let [oracle (pipe dir clj ["bb" "-e" "(clojure.main/repl :init (fn []))"])
              guest (pipe dir m1clj ["bb" "--config" (str root "/bb.edn") "meme" "repl"])]
          ;; Values only. Babashka's loop asks for a prompt after every form
          ;; (`need-prompt` is constantly true there), so `1 2` on a line is
          ;; `1`, a prompt, `2`; the guest counts prompts as Clojure does,
          ;; which the block above compares exactly.
          (let [values #(str/replace % #"[\w.\-]+=> " "")]
            (is (str/includes? oracle "user=> [\"user\" :user/k]\n"))
            (is (= (values oracle) (values (drop-banner guest)))))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))

(defn- pipe-all
  "`pipe`, with stderr in the same stream."
  [dir input cmd]
  (let [pb (doto (ProcessBuilder. ^java.util.List cmd)
             (.directory (io/file dir))
             (.redirectErrorStream true))
        p  (.start pb)]
    (with-open [w (io/writer (.getOutputStream p))] (.write w ^String input))
    (let [out (slurp (.getInputStream p))]
      (.waitFor p)
      out)))

(deftest what-the-guest-reader-adds-at-the-prompt-works-on-both-hosts
  ;; The session above compares what the two REPLs share. These are the
  ;; guest's own, found by the Phase 4 review on one host or the other.
  (let [root (.getCanonicalPath (io/file "."))
        paths-edn (str "{:paths ["
                       (str/join " " (map #(pr-str (str root "/" %))
                                          ["src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src" "jolt-lang/src" "resources"]))
                       "]}")
        dir (temp-dir)
        hosts {"Clojure" ["clojure" "-Sdeps" paths-edn "-M" "-e" "(require 'meme.cli) (meme.cli/repl {})"]
               "Babashka" ["bb" "--config" (str root "/bb.edn") "meme" "repl"]}]
    (try
      (doseq [[host cmd] hosts]
        (testing host
          (testing "a reader error is shown against the input, with a caret"
            ;; Under Babashka the exception reaches `:caught` wrapped by SCI,
            ;; and was taken for an evaluation error: no source line.
            (let [out (pipe-all dir "+(1 1/)\n2\n" cmd)]
              (is (str/includes? out "1 | +(1 1/)") out)
              (is (str/includes? out "=> 2\n") "and the session goes on")))
          (testing "input that ends inside a form is reported (P4-R11)"
            (let [out (pipe-all dir "1\n+(1\n" cmd)]
              (is (str/includes? out "Unclosed call") out)
              (is (str/includes? out "1 | +(1") out)))
          (testing "a form after a discard finished on the next line runs (P4-R1)"
            (let [out (pipe-all dir "#_println(\"a\") #_println(\n  \"b\") println(\"c\")\n" cmd)]
              (is (str/includes? out "c\n") out)
              (is (not (str/includes? out "a\n")) out)))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; Compiled classes: `RT.load` prefers a class newer than its source
;; ---------------------------------------------------------------------------

(defn- clojure-e
  "Evaluate `code` in a fresh JVM in `dir`, the toolkit and `paths` on the
   classpath. Returns the last line it printed."
  [^File dir paths code]
  (let [root (.getCanonicalPath (io/file "."))
        paths-edn (str "{:paths ["
                       (str/join " " (map pr-str (concat paths
                                                         (map #(str root "/" %)
                                                              ["src" "m1clj-lang/src" "m2clj-lang/src"
                                                               "clj-lang/src" "jolt-lang/src" "resources"]))))
                       "]}")
        pb (ProcessBuilder. ^java.util.List ["clojure" "-Sdeps" paths-edn "-M" "-e" code])
        _  (.directory pb dir)
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))]
    {:exit (.waitFor p) :err err :last (last (str/split-lines out))}))

(deftest a-compiled-guest-namespace-loads-as-its-twin-does
  ;; P4-2. An application built with `meme build` and run with its sources
  ;; still on the classpath: `require` read every guest source again, class
  ;; or no class. Clojure loads the class when it is newer than the source,
  ;; and the source when it is not.
  (let [dir (temp-dir)
        write! (fn [origin]
                 (spit-fixture! dir "aotp.twin" ".clj" (str "(ns NS)\n(def origin " origin ")\n"))
                 (spit-fixture! dir "aotp.core" ".m1clj" (str "ns(NS)\ndef(origin " origin ")\n")))
        sources [(io/file dir "aotp/twin.clj") (io/file dir "aotp/core.m1clj")]
        origins "(require 'meme.loader 'm1clj-lang.api) (meme.loader/install!)
                 (require 'aotp.twin 'aotp.core)
                 (prn [aotp.twin/origin aotp.core/origin])"]
    (try
      (write! :compiled)
      ;; What `meme build` does: the guest transpiled to Clojure, then both
      ;; compiled.
      (let [gen (io/file dir "gen/aotp/core.clj")]
        (io/make-parents gen)
        (spit gen "(ns aotp.core)\n(def origin :compiled)\n"))
      (.mkdirs (io/file dir "classes"))
      (let [{:keys [exit err]}
            (clojure-e dir ["gen" "classes"]
                       "(spit \"gen/aotp/twin.clj\" (slurp \"aotp/twin.clj\"))
                        (binding [*compile-path* \"classes\"] (compile 'aotp.twin) (compile 'aotp.core))")]
        (is (zero? exit) err)
        (is (.exists (io/file dir "classes/aotp/core__init.class"))))
      (write! :source)
      (testing "classes newer than the sources: the classes are loaded"
        (doseq [^File f sources] (.setLastModified f 946684800000))
        (let [{:keys [exit err last]} (clojure-e dir ["." "classes"] origins)]
          (is (zero? exit) err)
          (is (= "[:compiled :compiled]" last))))
      (testing "sources newer than the classes: the sources are read"
        (doseq [^File f sources] (.setLastModified f (+ (System/currentTimeMillis) 60000)))
        (let [{:keys [exit err last]} (clojure-e dir ["." "classes"] origins)]
          (is (zero? exit) err)
          (is (= "[:source :source]" last))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))
