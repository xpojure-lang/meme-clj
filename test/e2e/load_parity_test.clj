(ns e2e.load-parity-test
  "G4 — load parity (the 2026-09-26 remediation plan, invariants I5 and I8).

   A guest file must behave exactly like the equivalent `.clj` file under
   `clojure.core/load`: the same dynamic-var isolation, `*file*`, line
   numbers, namespace and result. `Compiler.load` pushes bindings for `*ns*`,
   `*file*`, `*warn-on-reflection*`, `*unchecked-math*`, `*data-readers*` and
   `*read-eval*`, and reads forms carrying `:line`/`:column`; each case below
   probes one of those clauses.

   Each case is run three ways: `load-file` of a `.clj` fixture — the oracle —
   and, for its m1clj twin laid out on the same lines, `load-file` through the
   loader and `m1clj-lang.run/run-file`. The facts each path observes are
   compared with the oracle's.

   All of it runs in ONE fresh JVM, the paths isolated by a binding frame
   each: the thing under test is what a load does to the caller's dynamic
   state, and a test JVM that other tests have already loaded into cannot
   show that.

   CHARACTERIZATION. The paths that disagree today are named by finding id in
   `known-bad`; the phase that fixes a finding deletes its rows, and a row
   that starts to agree fails."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]))

;; ---------------------------------------------------------------------------
;; Fixtures: each case as a .clj file and its m1clj twin, line for line
;; ---------------------------------------------------------------------------

(def ^:private cases
  {:var-meta           ["(ns g4.var-meta)\n\n(defn f [] 1)\n"
                        "ns(g4.var-meta)\n\ndefn(f [] 1)\n"]
   :dynamic-vars       ["(ns g4.dynamic-vars)\n(set! *unchecked-math* true)\n(set! *warn-on-reflection* true)\n"
                        "ns(g4.dynamic-vars)\nset!(*unchecked-math* true)\nset!(*warn-on-reflection* true)\n"]
   :ns-after           ["(ns g4.ns-after)\n"
                        "ns(g4.ns-after)\n"]
   :result             ["(ns g4.result)\n(+ 1 2)\n"
                        "ns(g4.result)\n+(1 2)\n"]
   :compile-error-line ["(ns g4.compile-error)\n\n\n(undefined-symbol-xyz)\n"
                        "ns(g4.compile-error)\n\n\nundefined-symbol-xyz()\n"]
   :file-binding       ["(ns g4.file-binding)\n(def file *file*)\n"
                        "ns(g4.file-binding)\ndef(file *file*)\n"]
   ;; The dynamic-vars fixture again, loaded from a thread with no binding
   ;; frames: `load` establishes the frame `set!` needs.
   :raw-thread         ["(ns g4.raw-thread)\n(set! *unchecked-math* true)\n"
                        "ns(g4.raw-thread)\nset!(*unchecked-math* true)\n"]})

(def ^:private known-bad
  "[case path] → finding(s). `:load` is the oracle and never appears here."
  {;; Forms carry no :line, so a def and a compile error report the driver's
   ;; line, not the file's (H3).
   [:var-meta :guest-load-file]           :H3
   [:compile-error-line :guest-load-file] :H3
   [:compile-error-line :guest-run-file]  :H3
   ;; run-file binds no *file*, so a def also reports the driver's file (M24).
   [:var-meta :guest-run-file]            #{:H3 :M24}
   [:file-binding :guest-run-file]        :M24
   ;; Only *ns* (and *file*) are bound per file: a set! of a compiler var
   ;; leaks into the caller, and throws where no frame exists (C6).
   [:dynamic-vars :guest-load-file]       :C6
   [:dynamic-vars :guest-run-file]        :C6
   [:raw-thread :guest-load-file]         :C6
   [:raw-thread :guest-run-file]          :C6})

;; ---------------------------------------------------------------------------
;; The driver, evaluated in the fresh JVM
;; ---------------------------------------------------------------------------

(def ^:private driver
  "(require '[meme.loader :as loader] '[m1clj-lang.run :as m1-run] '[clojure.java.io :as io] '[clojure.string :as str])
   (loader/install!)
   (def dir (first *command-line-args*))
   (defn base-name [f] (when f (str/replace (.getName (io/file (str f))) #\"\\..*$\" \"\")))
   (defn error-line [^Throwable e]
     (some #(let [d (ex-data %)] (or (:clojure.error/line d) (:line d)))
           (take-while some? (iterate #(.getCause ^Throwable %) e))))
   (defn load-by [path file]
     (case path
       :load            (load-file file)
       :guest-load-file (load-file file)
       :guest-run-file  (m1-run/run-file file)))
   (defn observe [probe path file]
     (binding [*ns* (the-ns 'user) *unchecked-math* false *warn-on-reflection* false]
       (case probe
         :var-meta (do (load-by path file)
                       (-> (meta (resolve 'g4.var-meta/f)) (select-keys [:line :file]) (update :file base-name)))
         :dynamic-vars (do (load-by path file) [*unchecked-math* *warn-on-reflection*])
         :ns-after (do (load-by path file) (str *ns*))
         :result (load-by path file)
         :compile-error-line (try (load-by path file) :no-error (catch Throwable e (error-line e)))
         :file-binding (do (load-by path file) (base-name @(resolve 'g4.file-binding/file)))
         :raw-thread (let [p (promise)]
                       (doto (Thread. (fn [] (deliver p (try (load-by path file) :ok
                                                            (catch Throwable _ :threw)))))
                         (.start))
                       (deref p 60000 :timeout)))))
   (prn (into (sorted-map)
              (for [probe [:var-meta :dynamic-vars :ns-after :result :compile-error-line :file-binding :raw-thread]
                    path [:load :guest-load-file :guest-run-file]]
                [[probe path] (observe probe path (str dir \"/\" (name probe) (if (= path :load) \".clj\" \".m1clj\")))])))")

(defn- run-driver [dir]
  (let [driver-file (io/file dir "driver.clj")
        _ (spit driver-file driver)
        paths-edn (str "{:paths [" (str/join " " (map pr-str ["src" "m1clj-lang/src" "m2clj-lang/src"
                                                               "clj-lang/src" "resources"])) "]}")
        pb (ProcessBuilder. ^java.util.List
            ["clojure" "-Sdeps" paths-edn "-M" (str driver-file) (str dir)])
        _  (.directory pb (io/file "."))
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))
        exit (.waitFor p)]
    {:out out :err err :exit exit}))

(defn- temp-dir []
  (doto (File/createTempFile "m1clj-load-parity-" "") (.delete) (.mkdirs)))

(deftest a-guest-file-loads-like-its-clj-twin
  (let [dir (temp-dir)]
    (try
      (doseq [[case [clj m1clj]] cases]
        (spit (io/file dir (str (name case) ".clj")) clj)
        (spit (io/file dir (str (name case) ".m1clj")) m1clj))
      (let [{:keys [out err exit]} (run-driver dir)
            facts (when (zero? exit) (edn/read-string (last (str/split-lines out))))]
        (is (zero? exit) err)
        (when facts
          (doseq [case (keys cases)
                  :let [oracle (facts [case :load])]
                  path [:guest-load-file :guest-run-file]
                  :let [actual (facts [case path])
                        bad (known-bad [case path])]]
            (testing (str case " via " path)
              (if bad
                (is (not= oracle actual)
                    (str "known-bad " bad " now matches clojure.core/load — delete its row"))
                (is (= oracle actual)
                    (str "clojure.core/load observes " (pr-str oracle) ", " path " " (pr-str actual))))))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))

;; ---------------------------------------------------------------------------
;; Babashka: the starting namespace
;; ---------------------------------------------------------------------------

(defn- bb [& args]
  (let [pb (ProcessBuilder. ^java.util.List (into ["bb"] args))
        _  (.directory pb (io/file "."))
        p  (.start pb)
        out (slurp (.getInputStream p))
        err (slurp (.getErrorStream p))]
    {:out (str/trim out) :err err :exit (.waitFor p)}))

(deftest babashka-starts-a-guest-file-where-it-starts-a-clj-file
  ;; Known-bad (H7): `bb meme run` evaluates in bb's task namespace
  ;; `user-<uuid>`, which changes on every run, so a `::kw` a script writes
  ;; out differs every time. `bb x.clj` — the oracle — starts in `user`.
  (let [dir (temp-dir)
        clj (io/file dir "probe.clj")
        m1clj (io/file dir "probe.m1clj")]
    (try
      (spit clj "(prn [(str *ns*) ::k])\n")
      (spit m1clj "prn([str(*ns*) ::k])\n")
      (let [oracle (bb (str clj))
            guest (bb "meme" "run" (str m1clj))]
        (is (zero? (:exit oracle)) (:err oracle))
        (is (zero? (:exit guest)) (:err guest))
        (is (= "[\"user\" :user/k]" (:out oracle)))
        (is (not= (:out oracle) (:out guest))
            "known-bad H7 now matches `bb x.clj` — turn this into an equality"))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^File f))))))
