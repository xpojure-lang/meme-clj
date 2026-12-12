(ns meme.cli
  "Unified CLI. Commands dispatch through lang maps.

   This namespace is the app — it explicitly requires each built-in lang,
   which triggers its self-registration in meme.registry.  The registry
   itself imports no langs; adding a new built-in means a one-line
   require here plus the lang's own register-builtin! call."
  ;; `format` is the command's name, under `-X:meme` as under `bb meme`.
  (:refer-clojure :exclude [format])
  (:require [meme.tools.clj.errors :as errors]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.clj.stages :as stages]
            [meme.registry :as registry]
            [meme.tools.run :as tools-run]
            [meme.tools.host :as host]
            ;; Built-in lang registrations fire on ns-load:
            [m1clj-lang.api]
            [m2clj-lang.api]
            [clj-lang.api]
            [jolt-lang.api]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; CLI exit — throw instead of System/exit so commands are testable
;; ---------------------------------------------------------------------------

(defn- cli-exit!
  "Signal a CLI exit. Throws ex-info with ::exit data instead of calling
   System/exit directly, so command functions are testable and composable.
   -main catches this and calls System/exit."
  [code]
  (throw (ex-info "" {::exit code})))


;; ---------------------------------------------------------------------------
;; Options, and the `clojure -X:meme` route
;; ---------------------------------------------------------------------------

(def ^:private stdin-token
  "What `-main` hands babashka.cli in place of a bare `-`, and
   `from-stdin-token` turns back. The babashka.cli in Babashka 1.12.217
   misreads every option after a bare `-`: `format - --lang m2clj` parsed as
   `:lang true` with `m2clj` a second input, and `--width 80` likewise
   (1.13.231 reads both). A path cannot hold a NUL, so the token names no
   file."
  "\u0000-")

(defn- from-stdin-token [arg]
  (if (= stdin-token arg) "-" arg))

(defn- collect-file-args
  "Normalise babashka.cli's parse into {:file <first> :files <all>}.

   `:file` now arrives as a vector (see `all-positionals`); `:args` still
   catches anything babashka.cli left over. Both `:file` and `:files` are
   set: `:files` is the batch to process, `:file` is the single path
   `get-lang` resolves the lang from. Dropping `:file` whenever there were
   two or more positionals meant `get-lang` saw nil, fell through to the
   default guest, and `meme format a.clj b.clj` reported \"No matching
   files found.\" and exited 1 while `meme format a.clj` worked."
  [{:keys [opts args]}]
  (let [f   (:file opts)
        all (mapv from-stdin-token
                  (into (cond (nil? f)          []
                              (sequential? f)   (vec f)
                              :else             [f])
                        args))]
    (cond-> (dissoc opts :file)
      (seq all) (assoc :file (first all) :files (vec all)))))

(def ^:private positional-file
  "`:spec` entry for the positional argument. `:coerce []` collects every
   positional into a vector instead of letting each one overwrite the last."
  {:coerce []})

(def ^:private option-specs
  "The options each command takes, stated once for both routes:
   babashka.cli's `:spec` under `bb meme`, and what `clojure -X:meme`
   checks its argument map against (`exec-options`). `run` is parsed by
   hand under `bb meme` (`parse-run-args`); its entry here is the `-X`
   route's. `::any`: the command takes any option and reads none, as
   `version` and the help do under `bb meme`, where babashka.cli
   dispatches them with no `:restrict`."
  (let [lang     {:lang {:coerce :string}}
        laid-out (merge lang {:file positional-file :stdout {:coerce :boolean}
                              :style {:coerce :string} :width {:coerce :long}})
        to-dir   (merge lang {:file positional-file :out {:coerce :string}})]
    {:run       (merge lang {:file {:coerce :string} :rest-args {:coerce []}})
     :repl      lang
     :to-clj    laid-out
     :to-m1clj  laid-out
     :to-m2clj  laid-out
     :format    (assoc laid-out :check {:coerce :boolean})
     :transpile to-dir
     :build     to-dir
     :inspect   lang
     :version   ::any
     :help      ::any}))

(defn- user-error [msg]
  (throw (ex-info msg {:meme/user-error true})))

(defn- exec-value
  "`v`, given for the option `k` under `clojure -X:meme`, as `coerce` takes
   it. That command line is EDN, so a value comes typed, and an unquoted
   word comes as a symbol or a keyword (`:lang m2clj`): a word is taken
   for its text, as every value is text under `bb meme`."
  [k coerce v]
  (let [word (fn [x] (cond (string? x) x
                           (or (symbol? x) (keyword? x)) (str (symbol x))))
        bad  #(user-error (str "Invalid value for option " k ": expected " %
                               ", got " (pr-str v)))]
    (case coerce
      :string  (or (word v) (bad "a string"))
      :long    (if (int? v) v (bad "an integer"))
      :boolean (if (boolean? v) v (bad "true or false"))
      ;; `[]`: every value, as babashka.cli collects the positionals.
      (cond (word v) [(word v)]
            (and (sequential? v) (every? word v)) (mapv word v)
            :else (bad "a string or a vector of strings")))))

(defn- exec-options
  "The argument map `clojure -X:meme <cmd>` passed, checked against the
   options `bb meme <cmd>` takes (`option-specs`), and in the shape `-main`
   gives the command: `:file` names one input or a vector of them, as the
   positionals do."
  [cmd opts]
  (let [spec    (get option-specs cmd)
        checked (if (= ::any spec)
                  opts
                  (into {}
                        (map (fn [[k v]]
                               (if-let [{:keys [coerce]} (get spec k)]
                                 [k (exec-value k coerce v)]
                                 (user-error (str "Unknown option: " (pr-str k))))))
                        opts))]
    (if (= positional-file (:file spec))
      (collect-file-args {:opts checked})
      checked)))

(defn- exec-launched?
  "Was the command running now called by `clojure.run.exec`, which runs
   `clojure -X` and `-T`? Its frame is the first below those of this
   namespace and of `clojure.lang` (`Var.invoke`). A test, a script or an
   embedder calling the same function has a frame of its own there, and
   Babashka's `-main` never has the launcher's."
  []
  (->> (.getStackTrace (Thread/currentThread))
       (map #(.getClassName ^StackTraceElement %))
       (drop-while #(or (= "java.lang.Thread" %)
                        (str/starts-with? % "meme.cli$")
                        (str/starts-with? % "clojure.lang.")))
       first
       (= "clojure.run.exec$exec")))

(def ^:private ^:dynamic *command*
  "The command `clojure -X:meme` called, while it runs. A command it calls
   in turn (`build` calls `transpile`) is an ordinary call."
  nil)

(defn- as-command
  "Run the command `cmd`: `(f opts)`.

   Called by `clojure -X:meme` (`exec-launched?`), it is the end of the
   line, as `-main` is under `bb meme` (W71). `opts` are checked against
   the options `bb meme` takes, so `to-clj :check true` is refused, not
   taken. The exit a command signals (`cli-exit!`) ends the process with
   its code, and a user error with its message and 1: `clojure.run.exec`
   reported both as an execution error at `cli-exit!`, with a report file,
   and exited 1. Called any other way — by a test, an embedder, `-main` —
   it is `(f opts)`: no command calls `System/exit`."
  [cmd opts f]
  (if (or *command* (not (exec-launched?)))
    (f opts)
    (let [code (binding [*command* cmd]
                 (try (f (exec-options cmd opts))
                      nil
                      (catch clojure.lang.ExceptionInfo e
                        (let [data (ex-data e)]
                          (cond
                            (::exit data) (::exit data)
                            (:meme/user-error data)
                            (do (binding [*out* *err*] (println (str "Error: " (ex-message e))))
                                1)
                            :else (throw e))))))]
      (when code
        (flush)
        (binding [*out* *err*] (flush))
        (System/exit code)))))

;; ---------------------------------------------------------------------------
;; File utilities
;; ---------------------------------------------------------------------------

(defn- symlink? [^java.io.File f]
  (java.nio.file.Files/isSymbolicLink (.toPath f)))

(defn- walk-tree
  "The regular files under the directory `dir`, and the symbolic links met on
   the way, which are not followed. A link can lead out of the tree — then
   `format` rewrites a file nobody named — or back into it, and two links to
   `.` made the walk exponential. `dir` itself is taken as given, link or
   not: it was named. A directory whose entries cannot be listed is
   unreadable, and so is one that lists them but cannot be searched (`r--`):
   no entry of it exists to `stat`. A named pipe or a device file is none
   of these and is passed over. Returns
   {:files [path …] :links [path …] :unreadable [path …]}."
  [dir]
  (letfn [(walk [^java.io.File d]
            (if-let [entries (.listFiles d)]
              (reduce (fn [acc ^java.io.File f]
                        (cond (symlink? f)     (update acc :links conj (str f))
                              (.isDirectory f) (merge-with into acc (walk f))
                              (.isFile f)      (update acc :files conj (str f))
                              (.exists f)      acc
                              :else            (update acc :unreadable conj (str d))))
                      {:files [] :links [] :unreadable []}
                      entries)
              {:files [] :links [] :unreadable [(str d)]}))]
    (walk (io/file dir))))

(defn- scan-inputs
  "What a run over `inputs` reads: {:files :links :unreadable}. A file named
   on the command line is taken when `pred` keeps it; a directory is walked,
   its files kept by `pred` and sorted."
  [inputs pred]
  (reduce (fn [acc path]
            (if (.isDirectory (io/file path))
              (let [{:keys [files links unreadable]} (walk-tree path)]
                (-> acc
                    (update :files into (sort (filter pred files)))
                    (update :links into links)
                    (update :unreadable into unreadable)))
              (cond-> acc (pred path) (update :files conj path))))
          {:files [] :links [] :unreadable []}
          inputs))

(defn- expand-inputs [inputs pred]
  (:files (scan-inputs inputs pred)))

(defn- clj-file? [path] (boolean (re-find #"\.clj[cdsx]?$" path)))

(defn- canonical
  "Canonical filesystem path, for identity comparisons. Falls back to the
   string itself when the path cannot be canonicalised (a broken symlink,
   an unreadable parent) — a best-effort identity is still better than
   treating two spellings of one file as two files."
  [path]
  (try (.getCanonicalPath (io/file path)) (catch Exception _ (str path))))

(defn- distinct-by-canonical-path
  "Expanded inputs with duplicates removed, first spelling wins. `meme
   format src/ src/a.m1clj` and `meme to-clj a.m1clj a.m1clj` both expand
   the same file twice; processing it twice is wasted work, and it would
   make the collision pre-flight below report a file as colliding with
   itself."
  [paths]
  (second
    (reduce (fn [[seen acc] p]
              (let [c (canonical p)]
                (if (contains? seen c) [seen acc] [(conj seen c) (conj acc p)])))
            [#{} []]
            paths)))

(defn- input-root
  "Canonical directory used to compute an input's relative output path.
   For a directory input, the directory itself; for a file input, its
   parent directory. Resolves to an absolute file first — a bare filename
   with no directory component (`foo.m1clj`) has a nil `.getParentFile`,
   so without this it NPEs in transpile/build."
  [input]
  (let [f (.getAbsoluteFile (io/file input))]
    (if (.isDirectory f)
      (.getCanonicalPath f)
      (.getCanonicalPath (.getParentFile f)))))

(defn- delete-tree!
  "Recursively delete a directory and its contents (children-first so the
   directory itself is removed last). A symbolic link is removed, never
   entered: `build` empties its staging directory with this, and a link
   inside it used to take the delete into the directory it pointed to. A
   link at `dir` itself is removed the same way. No-op if nothing is there."
  [dir]
  (letfn [(del [^java.io.File f]
            (when (and (.isDirectory f) (not (symlink? f)))
              (run! del (.listFiles f)))
            (.delete f))]
    (let [f (io/file dir)]
      (when (or (.exists f) (symlink? f))
        (del f)))))

(defn- lang-file-pred
  "Predicate matching files whose extension belongs to `lang-map`.
   Every CLI invocation resolves to a single lang (default or `--lang`);
   this predicate keeps a directory walk from silently piping a sibling
   guest's files (e.g. `.m2clj`) through that one lang's converter."
  [lang-map]
  (let [exts (filter some? (cons (:extension lang-map) (:extensions lang-map)))]
    (fn [path] (boolean (some #(str/ends-with? path %) exts)))))

;; ---------------------------------------------------------------------------
;; Generic file processor
;; ---------------------------------------------------------------------------

(defn- converted
  "What a converter writes: its output without the leading BOM and shebang
   line. A new extension makes an interpreter line wrong, so `to-clj`,
   `to-m1clj` and `transpile` drop it; `format` keeps the file's identity and
   writes both back."
  [text]
  (-> text stages/strip-bom stages/strip-shebang))

(defn- finish-output
  "The exact bytes one input file becomes, from what its command made of it:
   `text`, to be written at `out-path`. A pure function, so `--check` and
   `--stdout` route through it and never reach a writer.

   `out-path` equals `path` for an in-place command like `format`. A BOM and
   a `#!` shebang line are trivia the writers keep like any other, so an
   executable .m1clj script keeps its shebang through `format`. A converter
   changes the extension, and there the interpreter line is wrong: it is
   dropped from the output. The decision is derived from the paths rather
   than from which command is running, so there is one rule instead of a
   per-command flag that has to be kept in sync.

   The trailing newline belongs to the BODY — the output after any BOM and
   shebang — and is added only when the body is not empty and does not end in
   one. Appending unconditionally grew every form-less file by one byte per
   run, so `--check` on such a file never converged; deciding on the whole
   output would put a newline after a BOM-only file's BOM."
  [text path out-path]
  (let [body (converted text)
        out (if (= path out-path) text body)]
    (if (or (= "" body) (str/ends-with? out "\n"))
      out
      (str out "\n"))))

(defn- check-output-collisions!
  "Fail the whole batch before ANY write when two inputs map to one output
   path. Written in sequence they silently destroy all but the last while
   the command reports every one converted and exits 0 (F15). `paths` must
   already be de-duplicated, so listing one file twice is not a collision."
  [paths out-path-fn]
  (let [groups (->> paths
                    (group-by #(canonical (out-path-fn %)))
                    (filter (fn [[_ ins]] (next ins)))
                    (sort-by first))]
    (when (seq groups)
      (binding [*out* *err*]
        (println "Error: several inputs map to the same output path:")
        (doseq [[out ins] groups]
          (println (str "  " out))
          (doseq [in (sort ins)] (println (str "    <- " in)))))
      (cli-exit! 1))))

(defn- warn-skipped-guest-files!
  "Name the files a directory walk dropped because they belong to a sibling
   guest. One invocation resolves exactly one lang, so `pred` keeps only
   that lang's extensions; without this a `meme format --check` gate over a
   mixed tree reports success having checked half the files and never
   mentions the rest. Files of no registered lang (README.md, deps.edn) are
   not the user's mistake and stay quiet.

   Only identity-preserving commands ask for this — see `:warn-skipped?`.
   A converter's target lang is by definition a different lang, so warning
   there would fire on the converter's own previous output."
  [inputs pred]
  (let [skipped (->> (expand-inputs inputs (constantly true))
                     (remove pred)
                     (filter #(some? (registry/resolve-by-extension %)))
                     distinct
                     sort)]
    (when (seq skipped)
      (binding [*out* *err*]
        (println (str "Warning: skipped " (count skipped)
                      " file(s) belonging to another lang"
                      " (re-run with --lang, or one lang at a time):"))
        (doseq [p skipped] (println (str "  " p)))))))

(defn- report-walk!
  "Say on stderr what a directory walk left out, so nothing is left out
   silently. A symbolic link the walk did not follow is named when it could
   have held input — a directory, or a file `pred` keeps — and the run does
   not read its target anyway: a link to a directory named on the command
   line or inside a walked one, or to a file the run reads, leaves nothing
   out. A broken link leads to nothing the run reads. A directory that
   cannot be listed or searched is an error, once however it was reached.
   Returns how many there were."
  [inputs pred {:keys [files links unreadable]}]
  (let [sep        java.io.File/separator
        read-dirs  (mapv canonical (filter #(.isDirectory (io/file %)) inputs))
        read-files (set (map canonical files))
        covered?   (fn [link]
                     (let [f (io/file link)
                           c (canonical link)]
                       (cond (not (.exists f)) false
                             (.isDirectory f)  (some #(or (= c %) (str/starts-with? c (str % sep)))
                                                     read-dirs)
                             :else             (contains? read-files c))))
        unreadable (distinct-by-canonical-path unreadable)
        links   (->> links
                     distinct
                     (remove covered?)
                     (filter #(or (.isDirectory (io/file %)) (pred %)))
                     sort)]
    (binding [*out* *err*]
      (when (seq links)
        (println (str "Note: did not follow " (count links) " symbolic link(s)"
                      " (name a link's target to include it):"))
        (doseq [p links] (println (str "  " p))))
      (doseq [d unreadable]
        (println (str "Cannot read directory: " d))))
    (count unreadable)))

(defn- unreadable-note [n]
  (when (pos? n) (str ", " n " unreadable director" (if (= 1 n) "y" "ies"))))

(defn- decode-utf8
  "`bytes` decoded as UTF-8, strictly: what is not UTF-8 is an error naming
   `source`, not a U+FFFD."
  [^bytes bytes source]
  (let [decoder (doto (.newDecoder java.nio.charset.StandardCharsets/UTF_8)
                  (.onMalformedInput java.nio.charset.CodingErrorAction/REPORT)
                  (.onUnmappableCharacter java.nio.charset.CodingErrorAction/REPORT))]
    (try (str (.decode decoder (java.nio.ByteBuffer/wrap bytes)))
         (catch java.nio.charset.CharacterCodingException _
           (throw (ex-info (str source " is not UTF-8; it is left as it is") {:source source}))))))

(defn- read-utf8
  "The text of `path`, decoded strictly. `slurp` replaces what is not UTF-8
   with U+FFFD, and a command that writes the file back then destroys it:
   `format` turned a Latin-1 comment into replacement characters on disk.
   A file that is not UTF-8 is an error naming it, and is left alone."
  [path]
  (decode-utf8 (java.nio.file.Files/readAllBytes (.toPath (io/file path))) path))

(defn- process-files
  "The one loop of every file command. Walk `inputs` for the files `pred`
   keeps, make each file's output with `transform` (fn [src path] → text),
   then print it (`stdout`), compare it with the file (`check`), or write it
   where `out-path` (fn [path text] → path) says. Every file is made before
   any is written: `transpile` places a named file by the namespace its
   output declares, and the collision pre-flight needs every output path.
   A file that cannot be read, made or written is an error of its own, named
   with the file; the others go on, and the summary counts both.
   `transpile` had a loop of its own, without that error path or count."
  [{:keys [inputs pred transform out-path stdout check verb warn-skipped?
           empty-message]}]
  (let [scan       (scan-inputs inputs pred)
        expanded   (distinct-by-canonical-path (:files scan))
        unreadable (report-walk! inputs pred scan)]
    (when warn-skipped? (warn-skipped-guest-files! inputs pred))
    (when (empty? expanded)
      (binding [*out* *err*] (println (or empty-message "No matching files found.")))
      (cli-exit! 1))
    (let [made (mapv (fn [path]
                       (let [src (try (read-utf8 path)
                                      (catch clojure.lang.ExceptionInfo e e)
                                      (catch Exception _ nil))]
                         (cond
                           (nil? src)
                           {:path path :error (ex-info (str "Cannot read file: " path) {})}

                           (instance? Throwable src) {:path path :error src}

                           :else
                           ;; Throwable so a StackOverflowError / AssertionError
                           ;; on a pathological file is formatted, not dumped.
                           (try (let [text (transform src path)
                                      out  (out-path path text)]
                                  {:path path :src src :out out
                                   :output (finish-output text path out)})
                                (catch Throwable e {:path path :src src :error e})))))
                     expanded)
          ;; Pre-flight before the first write. `--check` and `--stdout`
          ;; write nothing, so a collision cannot destroy anything on those
          ;; paths and is not an error there. A file that failed is written
          ;; nowhere.
          writable (remove :error made)
          _ (when-not (or stdout check)
              (check-output-collisions! (map :path writable)
                                        (into {} (map (juxt :path :out)) writable)))
          banner-stdout? (and stdout (> (count expanded) 1))
          fail! (fn [path src e]
                  (binding [*out* *err*]
                    ;; Name the file. A directory run used to emit anonymous
                    ;; `Error:` blocks, so with several failures you could
                    ;; not tell which file each one came from.
                    (println (str "Error in " path ":"))
                    (println (errors/format-error e src)))
                  :fail)
          process-one
          (fn [{:keys [path src out output error]}]
            (if error
              (fail! path src error)
              (try
                (cond
                  ;; Several inputs concatenated onto one stream need to say
                  ;; where each part came from, or the result is a blob that
                  ;; names none of its sources. A banner is ordinary comment
                  ;; trivia, so the output stays parseable; `finish-output`
                  ;; guarantees the trailing newline that keeps the next
                  ;; banner on its own line. Single-file --stdout is
                  ;; unchanged.
                  stdout (do (when banner-stdout?
                               (println (str ";; ==> " path)))
                             (print output) (flush) :ok)
                  ;; :dirty, not :fail — "needs reformatting" and "could not
                  ;; be processed" are different outcomes and the summary
                  ;; reports them separately. Both still exit 1.
                  check  (if (= src output)
                           :ok
                           (do (println (str "would reformat: " path)) :dirty))
                  ;; Only what changed is written: a file `format` leaves
                  ;; canonical keeps its mtime, so a build or an editor
                  ;; watching it sees nothing happen.
                  (if (= path out)
                    (= src output)
                    (let [f (io/file out)]
                      (and (.isFile f)
                           (= output (try (read-utf8 out) (catch Exception _ nil))))))
                  (do (println (if (= path out)
                                 (str "unchanged " path)
                                 (str path " → " out " (unchanged)")))
                      :unchanged)

                  :else  (do (some-> (.getParentFile (io/file out)) .mkdirs)
                             (spit out output)
                             (println (if (= path out)
                                        (str verb " " path)
                                        (str path " → " out)))
                             :ok))
                (catch Throwable e (fail! path src e)))))
          results (doall (map process-one made))
          total   (count results)
          failed  (count (filter #{:fail} results))
          dirty   (count (filter #{:dirty} results))
          unchanged (count (filter #{:unchanged} results))]
      (when-not stdout
        (println)
        ;; `--check` wrote nothing, so reporting "N formatted" made the
        ;; summary line useless for telling a check run from a write run.
        (println (if check
                   (str total " file(s) checked"
                        (if (pos? dirty)
                          (str ", " dirty " would be reformatted")
                          ", all canonical")
                        (when (pos? failed) (str ", " failed " failed"))
                        (unreadable-note unreadable))
                   (str total " file(s), " (- total failed unchanged) " " verb
                        (when (pos? unchanged) (str ", " unchanged " unchanged"))
                        (when (pos? failed) (str ", " failed " failed"))
                        (unreadable-note unreadable)))))
      (when (pos? (+ failed dirty unreadable)) (cli-exit! 1)))))

;; ---------------------------------------------------------------------------
;; Lang resolution
;; ---------------------------------------------------------------------------

(def ^:private cli-keys #{:file :files :stdout :check :lang})

(defn- lang-opts [m] (apply dissoc m cli-keys))

(defn- get-lang [lang-str file]
  (cond
    (and lang-str (str/ends-with? lang-str ".edn"))
    (try [lang-str (registry/load-edn lang-str)]
         (catch Exception e
           (binding [*out* *err*]
             (println (str "Error loading lang " lang-str ": " (ex-message e))))
           (cli-exit! 1)))

    lang-str
    (let [kw (keyword lang-str)]
      (try [kw (registry/resolve-lang kw)]
           (catch Exception _
             (binding [*out* *err*]
               (println (str "Unknown lang: " kw))
               (println (str "Available: " (str/join ", " (map name (registry/available-langs))))))
             (cli-exit! 1))))

    file
    (or (registry/resolve-by-extension file)
        [registry/default-lang (registry/resolve-lang registry/default-lang)])

    :else [registry/default-lang (registry/resolve-lang registry/default-lang)]))

;; ---------------------------------------------------------------------------
;; Which lang reads which file
;; ---------------------------------------------------------------------------

(defn- lang-label [lang-name]
  (if (keyword? lang-name) (name lang-name) (str lang-name)))

(defn- lang-extensions [lang-map]
  (filter some? (distinct (cons (:extension lang-map) (:extensions lang-map)))))

(def ^:private clj-extensions [".clj" ".cljc" ".cljd" ".cljs" ".cljx"])

(defn- named-file-langs
  "{canonical path → [lang-name lang]} for the files named on the command
   line. Each is read by the lang its extension names, as `run` reads one,
   unless `forced` ([lang-name lang] — `--lang`, or a converter whose source
   is Clojure) fixes it; then `forced-pred` must keep the file. A named file
   no lang reads is an error naming it. The walk's filter used to
   drop it silently: `transpile a.m2clj` said \"No .m1clj files found\", and
   `to-clj a.m2clj b.m1clj` converted one of the two."
  [named forced forced-pred]
  (into {}
        (for [f named]
          (let [nl (or forced (registry/resolve-by-extension f))
                ;; A missing path is no file: `format srcc` was refused by
                ;; its extension. A link is taken as given; a broken one is
                ;; as missing as its target.
                missing? (not (.exists (io/file f)))]
            (if (and (not missing?) nl (or (not forced) (forced-pred f)))
              [(canonical f) nl]
              (do (binding [*out* *err*]
                    (println
                      (cond
                        missing?
                        (str "Error: " f ": no such file or directory.")

                        (nil? nl)
                        (str "Error: no lang reads " f " — its extension is none a lang claims.")

                        (= clj-file? forced-pred)
                        (str "Error: " f " is not a Clojure file ("
                             (str/join ", " clj-extensions) ").")

                        :else
                        (str "Error: " f " is not a " (lang-label (first nl)) " file ("
                             (str/join ", " (lang-extensions (second nl))) ")."))))
                  (cli-exit! 1)))))))

(defn- no-files-message
  "What an empty run says: which files it looked for."
  [pred lang-name l]
  (if (= clj-file? pred)
    (str "No Clojure files found (" (str/join ", " clj-extensions) ").")
    (str "No " (lang-label lang-name) " files found ("
         (str/join ", " (lang-extensions l)) ").")))

(defn- run-langs
  "The langs one run uses: `lang-for` (fn [path] → [lang-name lang]) — a
   named file's own, else the run's lang, which walks the directories — and
   `pred`, which keeps every named file and the walked files the run's lang
   reads."
  [inputs [lang-name l] walk-pred forced]
  (let [named   (remove #(.isDirectory (io/file %)) inputs)
        by-path (named-file-langs named forced walk-pred)
        named?  (set named)
        ;; The run's lang is one of the run's only when it walks a
        ;; directory: `format a.clj --style clj` is clj-lang's, and the
        ;; default's refusal of `--style clj` is not its to make.
        walks?  (< (count named) (count inputs))]
    {:lang-for (fn [path] (get by-path (canonical path) [lang-name l]))
     :langs    (distinct (concat (when walks? [[lang-name l]]) (vals by-path)))
     :pred     (fn [path] (or (contains? named? path) (walk-pred path)))}))

;; ---------------------------------------------------------------------------
;; Commands — all delegate to lang
;; ---------------------------------------------------------------------------

(defn- file-command
  "Generic: resolve lang, check support, process files via lang command.

   `:lang-override` (in cmd-spec) pins the lang to a specific keyword
   regardless of file extension or `--lang` opt. Used by `to-m1clj` /
   `to-m2clj` whose target is implicit in the command name and whose
   source files are always Clojure (so extension dispatch would resolve
   to clj-lang, which doesn't carry guest-target slots).

   `:pred-from-lang?` true builds the file predicate from the resolved
   lang's own extensions. Single-lang commands (`to-clj`, `format`) use
   this so a directory walk under one resolved lang doesn't pick up
   sibling-guest files. Commands whose source extension is fixed
   independent of lang (`to-m1clj`, `to-m2clj` — source is .clj) pass
   `:pred` directly.

   `:validate!` (optional) is called with the resolved `[lang-name lang]`
   after resolution and before any file is touched. It is the hook for
   opts whose legality depends on which lang the inputs resolved to.

   `:output-fn` (optional) is `(fn [lang path] → out-path)`, called with the
   resolved lang: a converter's output extension comes from that lang's
   extension table, and a `--lang path.edn` lang is in no registry to look
   it up in. Omitted, output goes back to the input path.

   `:warn-skipped?` true names the sibling-guest files a directory walk
   dropped. Only identity-preserving commands (`format`) set it: a
   converter's target lang is a different lang by construction, so the
   warning would fire on its own previous output."
  [{:keys [file files stdout check lang] :as opts}
   {:keys [cmd pred pred-from-lang? output-fn verb usage lang-override validate!
           warn-skipped?]}]
  (let [inputs (or files (when file [file]))]
    (when (empty? inputs) (binding [*out* *err*] (println usage)) (cli-exit! 1))
    ;; The run's lang walks the directories: `--lang`'s, else the default.
    ;; Not the first input's: `format a.m2clj src` walked `src` for `.m2clj`
    ;; and `format src a.m2clj` for `.m1clj`. A named file is read by its
    ;; own lang either way (`run-langs`).
    (let [[lang-name l :as run-lang] (if lang-override
                                       [lang-override (registry/resolve-lang lang-override)]
                                       (get-lang lang nil))
          lopts (lang-opts opts)
          walk-pred (if pred-from-lang? (lang-file-pred l) pred)
          ;; A named file is read by its own lang, unless --lang or the
          ;; command fixes the lang; then that lang must read it.
          forced (when (or lang-override lang) run-lang)
          {:keys [lang-for langs] run-pred :pred}
          (run-langs inputs run-lang walk-pred forced)]
      (doseq [[n lm] langs]
        (registry/check-support lm n cmd)
        (when validate! (validate! n lm)))
      (process-files
        {:inputs    inputs
         :pred      run-pred
         :transform (fn [src path] ((cmd (second (lang-for path))) src lopts))
         :out-path  (if output-fn
                      ;; A converter does not write over its input. A file
                      ;; already in the language it converts to — a `.clj`
                      ;; under `to-clj` — has itself as its output path.
                      (fn [path _]
                        (let [o (output-fn (second (lang-for path)) path)]
                          (when (and (not stdout) (not check)
                                     (= (canonical o) (canonical path)))
                            (throw (ex-info (str path " is already in the language it would be"
                                                 " converted to; it is left as it is")
                                            {:path path})))
                          o))
                      (fn [path _] path))
         :stdout    stdout
         :check     check
         :verb      verb
         :warn-skipped? warn-skipped?
         :empty-message (no-files-message walk-pred lang-name l)}))))

(defn- user-ns
  "The namespace a program starts in: `user`, as under `clojure -M x.clj`
   and `bb x.clj`. A Babashka task runs in a namespace named `user-<uuid>`,
   new on every run, and `bb meme run` evaluated there — so a `::kw` a
   script wrote out differed every time it ran (H7)."
  []
  (create-ns 'user))

(defn- script-exit
  "The exit code a script chose by its host's rule, or nil: the value under
   the host's `:script-exit-key` in what the script threw (Babashka's
   `:babashka/exit`)."
  [e]
  (when-let [k (host/fact :script-exit-key)]
    (get (ex-data e) k)))

(defn- compiler-exception?
  "Is `e` what a failed load throws on the JVM? By name: Babashka reads this
   file too, and has no such class."
  [e]
  (= "clojure.lang.Compiler$CompilerException" (.getName (class e))))

(defn- run-error-report
  "What `run` prints for `e`.

   On the JVM a failed load throws a CompilerException around the error, as
   `Compiler.load` does (D-9). One around a guest reader's error is opened,
   and the error shown as below. Any other is the host's to word, and is
   printed as `clojure.main` prints it for a `.clj` script: a runtime error
   with the function, file and line it was raised at.

   Only an error the reader raised is positioned in a source: its ex-data
   is marked (`errors/reader-error?`). A program's own `ex-info` may carry a
   `:line` and a `:file` too, and under Babashka, which wraps nothing, it was
   shown against the script's line of that number, and the file it named was
   read and shown. Any other error is its message.

   A reader's error says which source it is in (`meme.tools.run`): the
   script's is shown against the script, another file's against that file
   and under its name, a string's against nothing (P4-R6). One that names no
   source — raised by a lang whose `:run` is its own — is shown against the
   script."
  [e source script]
  (let [wrapped (when (compiler-exception? e) (ex-cause e))
        guest-read-error (when (and wrapped
                                    (= :read-source (:clojure.error/phase (ex-data e)))
                                    (errors/reader-error? wrapped))
                           wrapped)
        shown (or guest-read-error e)
        data (ex-data shown)
        file (:file data)]
    (cond
      (and (compiler-exception? e) (not guest-read-error))
      (str/trimr ((requiring-resolve 'clojure.main/ex-str)
                  ((requiring-resolve 'clojure.main/ex-triage) (Throwable->map e))))

      (not (errors/reader-error? shown)) (str "Error: " (ex-message shown))
      (not (contains? data :file)) (errors/format-error shown source)
      (= file script) (errors/format-error shown source)
      (nil? file) (errors/format-error shown nil)
      :else (str "In " file ":\n"
                 (errors/format-error shown (try (slurp file) (catch Exception _ nil)))))))

(defn run
  "Run a guest source file as the host runs a `.clj` file: in `user`, with
   `*file*` the file and `*command-line-args*` what follows it.

   opts: `:file` (required), `:lang`, and `:rest-args` — the program's
   arguments. Nothing else reaches the runner: a flag written after the
   script was forwarded into the reader's opts, where `--platform cljs`
   silently changed which reader-conditional branch ran (M19).
   The lang's :run installs the loader by default."
  [opts]
  (as-command :run opts
    (fn [{:keys [file lang rest-args]}]
      (when-not file
        (binding [*out* *err*] (println "Usage: meme run [--lang name] <file> [args...]"))
        (cli-exit! 1))
      (let [[lang-name l] (get-lang lang file)
            source (try (slurp file)
                        (catch Exception e
                          (binding [*out* *err*]
                            (println (str "Cannot read file: " file
                                          (when-let [m (ex-message e)] (str " — " m)))))
                          (cli-exit! 1)))
            ;; Whether the source may hold a reader conditional is a question
            ;; about the host file it stands for (D-10). The runner asks the
            ;; registry, and a `--lang path.edn` lang is in none: the lang
            ;; resolved here answers.
            identity (cond-> (tools-run/source-identity file)
                       (some-> (registry/host-path l (.getName (io/file file)))
                               (str/ends-with? ".cljc"))
                       (assoc :read-cond :allow))]
        (registry/check-support l lang-name :run)
        (try (binding [*ns* (user-ns)
                       ;; nil, not [], when there are none — as both hosts have it.
                       *command-line-args* (seq rest-args)]
               ;; The file's identity is all the runner is told (M24): a lang's
               ;; `:run` takes text, and loads it as `load-file` would the file.
               ((:run l) source identity))
             ;; Throwable, not Exception: deep user recursion throws
             ;; StackOverflowError (an Error, not an Exception), which would
             ;; otherwise escape as a raw JVM stack dump instead of a formatted
             ;; CLI error. Matches the REPL, which already catches Throwable.
             (catch Throwable e
               ;; What the script printed before it failed is still its output:
               ;; both hosts show it (P4-R9).
               (flush)
               (let [exit (script-exit e)]
                 (if (int? exit)
                   ;; The host's way for a script to choose its exit code —
                   ;; Babashka's `:babashka/exit` — the message alone on stderr,
                   ;; and that code.
                   (do (binding [*out* *err*] (println (ex-message e)))
                       (cli-exit! exit))
                   (do (binding [*out* *err*]
                         (println (run-error-report e source (:file identity))))
                       (cli-exit! 1))))))))))

(defn- repl-starter
  "Resolve the lang and check it has a REPL — the part that can fail with a
   message for the user — and return the function that starts it."
  [{:keys [lang] :as opts}]
  (let [[lang-name l] (get-lang lang nil)]
    (registry/check-support l lang-name :repl)
    ;; In `user`, as `clojure.main` and `bb repl` start (H7). The REPL binds
    ;; its own frame over this one, so the namespace typed into ends with it.
    (fn [] (binding [*ns* (user-ns)]
             ((:repl l) (lang-opts opts))))))

(defn repl
  "Start an interactive REPL (m1clj by default; selectable via --lang)."
  [opts]
  (as-command :repl opts
    (fn [opts]
      ((repl-starter opts)))))

(defn- check-style!
  "Refuse a `--style` outside `valid` before any file is touched."
  [style valid]
  (when (and (some? style) (not (valid style)))
    (binding [*out* *err*]
      (println (str "Error: unknown --style " (pr-str style)
                    " (expected: " (str/join ", " (sort valid)) ")")))
    (cli-exit! 1)))

(def ^:private converter-styles
  "Accepted --style values of the converters. Canon at --width is the
   default; `flat` writes each top-level form on one line."
  #{"canon" "flat"})

(defn to-clj
  "Convert guest files of the resolved lang to Clojure and print to stdout
   or write to .clj files. The source lang is resolved from `--lang`,
   the (single) input file's extension, or the registry default; only
   files matching that lang's extensions are processed. Mixed-guest
   directories require separate invocations."
  [opts]
  (as-command :to-clj opts
    (fn [opts]
      (check-style! (:style opts) converter-styles)
      (file-command opts
        {:cmd :to-clj, :pred-from-lang? true, :output-fn registry/host-path
         :verb "converted"
         :usage "Usage: meme to-clj <file|dir> [--lang name] [--width N] [--style canon|flat] [--stdout]"}))))

(defn to-m1clj
  "Convert Clojure files to m1clj and print to stdout or write to .m1clj files."
  [opts]
  (as-command :to-m1clj opts
    (fn [opts]
      (check-style! (:style opts) converter-styles)
      (file-command opts
        {:cmd :to-m1clj, :pred clj-file?, :output-fn registry/guest-path
         :lang-override :m1clj
         :verb "converted"
         :usage "Usage: meme to-m1clj <file|dir> [--width N] [--style canon|flat] [--stdout]"}))))

(defn to-m2clj
  "Convert Clojure files to m2clj and print to stdout or write to .m2clj files."
  [opts]
  (as-command :to-m2clj opts
    (fn [opts]
      (check-style! (:style opts) converter-styles)
      (file-command opts
        {:cmd :to-m2clj, :pred clj-file?, :output-fn registry/guest-path
         :lang-override :m2clj
         :verb "converted"
         :usage "Usage: meme to-m2clj <file|dir> [--width N] [--style canon|flat] [--stdout]"}))))

(def ^:private valid-styles
  "Accepted --style values. nil (unset) defaults to canon."
  #{"canon" "flat" "clj"})

(defn- format-stdin!
  "`format -`: format stdin onto stdout, in `--lang`'s guest or the
   default's. With `--check`, write nothing and exit 1 when stdin is not
   canonical. An editor integration otherwise had to write a temporary
   file to format a buffer."
  [{:keys [lang check] :as opts}]
  (let [[lang-name l] (get-lang lang nil)
        _ (registry/check-support l lang-name :format)
        src (try (decode-utf8 (.readAllBytes System/in) "<stdin>")
                 (catch clojure.lang.ExceptionInfo e
                   (binding [*out* *err*] (println (str "Error: " (ex-message e))))
                   (cli-exit! 1)))]
    (try
      (let [output (finish-output ((:format l) src (lang-opts opts)) "-" "-")]
        (cond
          (not check)     (do (print output) (flush))
          (not= src output) (do (println "would reformat: <stdin>") (cli-exit! 1))))
      (catch Throwable e
        (when (::exit (ex-data e)) (throw e))
        (binding [*out* *err*]
          (println "Error in <stdin>:")
          (println (errors/format-error e src)))
        (cli-exit! 1)))))

(defn format-files
  "Format source files of the resolved lang in canonical style. The lang
   is resolved from `--lang`, the (single) input file's extension, or
   the registry default; only files matching that lang's extensions are
   processed. Pass --width, --style, --stdout, --check as needed. The
   input `-` alone formats stdin onto stdout. `--check` writes no formatted
   text, so with it `--stdout` changes nothing."
  [opts]
  (as-command :format opts
    (fn [given]
      ;; `--check` decides, as it does on stdin (W72): `--stdout` won, and
      ;; `format --check --stdout` printed the text and exited 0 on a file
      ;; that was not canonical.
      (let [{:keys [style stdout file files] :as opts}
            (cond-> given (:check given) (dissoc :stdout))]
        (check-style! style valid-styles)
        (let [inputs (or files (when file [file]))]
          (cond
            (= ["-"] inputs) (format-stdin! opts)

            (some #{"-"} inputs)
            (do (binding [*out* *err*]
                  (println "Error: `-` reads stdin and takes no other input."))
                (cli-exit! 1))

            :else
            (file-command opts
              {:cmd :format, :pred-from-lang? true, :output-fn nil
               ;; `format` keeps each file's identity, so a file it skipped is one it
               ;; was asked about and did not answer for. A `--check` gate over a
               ;; mixed tree otherwise reports success having checked half the files.
               :warn-skipped? true
               ;; `--style clj` renders Clojure S-expressions. `format` writes in
               ;; place, so without --stdout that puts Clojure into a .m1clj file:
               ;; the extension still claims m1clj, the guest's own reader rejects
               ;; the bare parens, and the tool can no longer read the file it just
               ;; wrote. It is an output mode and needs an output that is not the
               ;; source file. Harmless — and allowed — for clj-lang, whose
               ;; canonical output IS Clojure.
               :validate! (fn [lang-name _]
                            (when (and (= "clj" style) (not stdout) (not= :clj lang-name))
                              (binding [*out* *err*]
                                (println (str "Error: --style clj writes Clojure S-expressions, which "
                                              (name lang-name) " cannot read back."))
                                (println (str (if (:check given)
                                                "  Under --check the file is compared with Clojure, and never passes."
                                                "  Add --stdout to print it.")
                                              " Use `meme to-clj` to convert the file properly.")))
                              (cli-exit! 1)))
               :verb "formatted", :usage "Usage: meme format <file|dir|-> [--width N] [--style canon|flat|clj] [--stdout] [--check]"})))))))

(defn- validate-out-dir!
  "Reject an explicit but blank --out value. Without this, `(str \"\" sep rel)`
   resolves to `/rel` and we silently write into the filesystem root. Also
   reject an --out that names an existing regular file — otherwise every
   write fails per-file with a cryptic OS error (`out.txt/x.clj: Not a
   directory`) instead of one clear message up front."
  [out]
  (when (and (some? out) (str/blank? out))
    (binding [*out* *err*] (println "Error: --out cannot be empty"))
    (cli-exit! 1))
  (when (and (some? out) (not (str/blank? out)) (.isFile (io/file out)))
    (binding [*out* *err*]
      (println (str "Error: --out must be a directory, but " out " is a file")))
    (cli-exit! 1)))

(defn- ns-declared-by
  "The namespace a Clojure source declares in its first form, or nil. Read
   with `:read-cond :allow`, so a `.cljc` whose `ns` form holds a reader
   conditional still names its namespace."
  [text]
  (when text
    (try
      (binding [*read-eval* false]
        (let [form (read-string {:read-cond :allow :eof nil} text)]
          (when (and (seq? form) (= 'ns (first form)) (symbol? (second form)))
            (second form))))
      (catch Exception _ nil))))

(defn- ns->path
  "Classpath-relative path of a namespace, without extension: `my-app.core`
   → `my_app/core`, as `clojure.core/load` looks it up."
  [ns-sym sep]
  (-> (str ns-sym) (str/replace "-" "_") (str/replace "." sep)))

(defn- reader-conditional-in?
  "Does the Clojure source `text` hold a reader conditional — as a form, in
   a discard, under a quote: anywhere a reader would meet one? Read, not
   searched for: `\"#?(…)\"` in a string or a comment is text."
  [text]
  (boolean (some #(instance? meme.tools.clj.ast.nodes.CljReaderCond %)
                 (tree-seq coll? seq (clj-parser/clj->ast text)))))

(defn- unloadable-output
  "nil, or the error for a guest file whose transpiled `text` Clojure would
   refuse to load: a reader conditional in anything but a `.cljc` (D-10).
   Such a source does not run as a guest file either — the reader refuses it
   where Clojure would — so writing its `.clj` would only move the failure
   to whoever loads the output."
  [l path text]
  (let [host (registry/host-path l (.getName (io/file path)))]
    (when (and host
               (not (str/ends-with? host ".cljc"))
               (reader-conditional-in? text))
      (let [as-cljc (registry/guest-path l (str (subs host 0 (str/last-index-of host ".")) ".cljc"))]
        (ex-info (str "This file holds a reader conditional (#? or #?@). Clojure reads "
                      "one only in a .cljc file, so the "
                      (subs host (str/last-index-of host "."))
                      " file this transpiles to would not load."
                      (when (and as-cljc (not= as-cljc (.getName (io/file path))))
                        (str " Rename it " as-cljc ".")))
                 {:type :m1clj/conditional-read})))))

(defn transpile-m1clj
  "Transpile guest files to Clojure in a separate output directory. Each
   file gets the host extension its lang map names (`.m1clj` → `.clj`,
   `.m1cljc` → `.cljc`, `.m1cljs` → `.cljs`). A directory input keeps its
   relative paths; a file input lands on the path of the namespace it
   declares. Output can be added to :paths in deps.edn so that require,
   load-file, and nREPL all work without runtime patching."
  [opts]
  (as-command :transpile opts
    (fn [{:keys [file files out lang]}]
      (validate-out-dir! out)
      (let [inputs (or files (when file [file]))
            out-dir (or out "target/m1clj")]
        (when (empty? inputs)
          (binding [*out* *err*]
            (println "Usage: meme transpile <src-dir|file...> [--out target/m1clj] [--lang name]"))
          (cli-exit! 1))
        (let [[lang-name l :as run-lang] (get-lang lang nil)
              walk-pred (lang-file-pred l)
              ;; A named file is transpiled by the lang its extension names,
              ;; unless --lang fixes it.
              {:keys [lang-for langs] run-pred :pred}
              (run-langs inputs run-lang walk-pred (when lang run-lang))
              _ (doseq [[n lm] langs] (registry/check-support lm n :to-clj))
              sep java.io.File/separator
              ;; The directory inputs, from which a walked file keeps its path.
              ;; A file input's own directory is no root for the others: `foo.m1clj
              ;; src` would place everything under `src/` relative to `.`.
              dir-roots (->> inputs (filter #(.isDirectory (io/file %))) (mapv input-root))
              file-inputs (into #{} (comp (remove #(.isDirectory (io/file %))) (map canonical)) inputs)
              out-path-for
              (fn [path text]
                (let [abs (canonical path)
                      ;; The file's own lang places it, as it reads it: a file
                      ;; named on the command line may be another lang's than
                      ;; the run's, and the run's lang gave its path no host
                      ;; extension.
                      lm (second (lang-for path))
                      host (registry/host-path lm (.getName (io/file path)))
                      host-ext (subs host (str/last-index-of host "."))
                      ns-sym (when (contains? file-inputs abs)
                               (ns-declared-by text))
                      ;; The OUTERMOST directory input holding the file is the
                      ;; root to strip, whatever the argument order: the first
                      ;; to match placed `src/app/util.m1clj` at `util.clj`
                      ;; under `src/app src` and at `app/util.clj` under
                      ;; `src src/app`. Use the platform File separator —
                      ;; getCanonicalPath returns a backslash on Windows and `/`
                      ;; elsewhere; a hardcoded `/` would never match on Windows
                      ;; and collapse every file to its basename in the flat
                      ;; `out-dir` fallback.
                      root (->> dir-roots
                                (filter #(str/starts-with? abs (str % sep)))
                                (sort-by count)
                                first)
                      rel (cond
                            ;; A file named on the command line lands on the
                            ;; classpath path of its namespace, not on its
                            ;; basename (M20).
                            ns-sym (str (ns->path ns-sym sep) host-ext)
                            root   (registry/host-path lm (subs abs (inc (count root))))
                            :else  host)]
                  (str out-dir sep rel)))]
          (process-files
            {:inputs inputs
             :pred run-pred
             :transform (fn [src path]
                          (let [lm (second (lang-for path))
                                text ((:to-clj lm) src)]
                            (if-let [refusal (unloadable-output lm path text)]
                              (throw refusal)
                              text)))
             :out-path out-path-for
             :verb (str "transpiled to " out-dir)
             :empty-message (no-files-message walk-pred lang-name l)}))))))

(defn- ns-of-clj-file
  "Read the first `(ns ...)` form from a .clj or .cljc file, return its symbol."
  [^java.io.File f]
  (ns-declared-by (slurp f)))

(defn build
  "AOT-compile .m1clj sources to JVM bytecode.

   Pipeline: transpile to a staging dir (fixed at `target/m1clj`), then
   spawn `clojure` with that dir on the classpath and run
   `clojure.core/compile` on each discovered namespace. Output is
   `.class` files in `--out` (default `target/classes`).

   Meme stops at bytecode — JAR packaging stays in your own tools.build
   layer. For finer control (skip the staging dir, use the meme loader
   at compile time, or integrate with an existing build.clj), see the
   recipes in doc/language-reference.md."
  [opts]
  (as-command :build opts
    (fn [{:keys [file files out lang]}]
      (validate-out-dir! out)
      (let [inputs (or files (when file [file]) ["src"])
            stage-dir "target/m1clj"
            aot-dir (or out "target/classes")]
        ;; Clean the staging dir first. It's a fixed, internal location under
        ;; target/; without this, a source file deleted since the last build
        ;; leaves an orphaned .clj that the namespace scan below would still
        ;; discover and AOT-compile, emitting bytecode for code no longer in
        ;; the source tree.
        (delete-tree! stage-dir)
        (println (str "[1/2] Transpiling to " stage-dir "..."))
        (transpile-m1clj (cond-> {:out stage-dir :lang lang}
                          (seq files) (assoc :files files)
                          (and file (not files)) (assoc :file file)
                          (not (or file files)) (assoc :files inputs)))
        (println)
        (let [stage (io/file stage-dir)
              ;; What the JVM loads: `.clj` and `.cljc`. A `.cljs` output is
              ;; ClojureScript's to compile, not ours (H8).
              clj-files (->> (:files (walk-tree stage))
                             (map io/file)
                             (filter #(re-find #"\.cljc?$" (.getName ^java.io.File %))))
              nses (keep ns-of-clj-file clj-files)]
          (when (empty? nses)
            (binding [*out* *err*] (println "No compilable namespaces found in" stage-dir))
            (cli-exit! 1))
          (println (str "[2/2] AOT-compiling " (count nses) " namespace(s) to " aot-dir "..."))
          (.mkdirs (io/file aot-dir))
          (let [path-sep java.io.File/pathSeparator
                stage-abs (.getCanonicalPath (io/file stage-dir))
                ;; The project's basis, as `clojure` computes it here: its
                ;; `:paths` and `:deps`, or the default basis without a
                ;; `deps.edn`. Neither `-T`, which drops the project, nor
                ;; Babashka has it on its own classpath, and copying only the
                ;; running classpath into `-Sdeps {:paths …}` replaced the
                ;; project's paths: a guest namespace requiring the project's
                ;; own code did not compile.
                project-cp (let [{:keys [exit out]} (shell/sh "clojure" "-Spath")]
                             (if (zero? exit) (str/trim out) ""))
                cur-cp (or (System/getProperty "java.class.path") "")
                ;; The stage first: what is compiled is what was transpiled.
                cp (->> (concat [stage-abs]
                                (str/split project-cp (re-pattern path-sep))
                                (str/split cur-cp (re-pattern path-sep)))
                        (remove str/blank?) distinct (str/join path-sep))
                compile-form (clojure.core/format
                               (str "(binding [*compile-path* %s]"
                                    " (doseq [n '%s]"
                                    "   (println (str \"  compile \" n))"
                                    "   (compile n)))")
                               (pr-str aot-dir)
                               (pr-str (vec nses)))
                {:keys [exit out err]}
                (shell/sh "clojure" "-Scp" cp "-M" "-e" compile-form)]
            (when (seq out) (print out) (flush))
            (when (seq err) (binding [*out* *err*] (print err) (flush)))
            (if (zero? exit)
              (println (str "Built " (count nses) " namespace(s) to " aot-dir))
              (do (binding [*out* *err*]
                    (println (str "AOT compile failed (exit " exit ")")))
                  (cli-exit! exit)))))))))

(defn inspect-lang
  "Print diagnostic info about the current lang configuration."
  [opts]
  (as-command :inspect opts
    (fn [{:keys [lang]}]
      (let [[lang-name l] (get-lang lang nil)]
        (println (str "Lang: " (name lang-name)))
        (println (str "  Supported: " (str/join ", " (map name (registry/command-keys l)))))))))

;; The JVM names. `clojure -X:meme <command>` calls the function of that
;; name, so the commands `bb meme` knows as `format`, `transpile` and
;; `inspect` are public under those names too. `clojure -X:meme transpile`
;; answered "function not found". The longer names stay for the callers
;; that use them.

(defn format
  "`meme format`: see `format-files`."
  [opts]
  (format-files opts))

(defn transpile
  "`meme transpile`: see `transpile-m1clj`."
  [opts]
  (transpile-m1clj opts))

(defn inspect
  "`meme inspect`: see `inspect-lang`."
  [opts]
  (inspect-lang opts))

(defn version
  "Print the meme version."
  [opts]
  (as-command :version opts
    (fn [_]
      (println (if-let [v (some-> (io/resource "meme/version.txt") slurp str/trim not-empty)]
                 (str "meme " v) "meme (version unknown)")))))

(defn help
  "Print CLI usage help."
  [opts]
  (as-command :help opts
    (fn [_]
      (let [l (registry/resolve-lang registry/default-lang)
            has? #(registry/supports? l %)]
        (println "meme-clj — syntax-experimentation toolkit (m1clj is the first language)")
        (println)
        (println "Commands:")
        (when (has? :run)     (println "  meme run [--lang name] <file> [args...]"))
        (when (has? :repl)    (println "  meme repl [--lang name]"))
        (when (has? :to-clj)  (println "  meme to-clj   <file|dir> [--lang name] [--width N] [--style canon|flat] [--stdout]  (alias: from-meme)"))
        (when (has? :to-m1clj) (println "  meme to-m1clj  <file|dir> [--width N] [--style canon|flat] [--stdout]  (alias: from-clj)"))
        (when (some #(get (registry/resolve-lang %) :to-m2clj) (registry/available-langs))
          (println "  meme to-m2clj  <file|dir> [--width N] [--style canon|flat] [--stdout]"))
        (when (has? :format)  (println "  meme format <file|dir|-> [--width N] [--style canon|flat|clj] [--stdout] [--check]"))
        (when (has? :to-clj)  (println "  meme transpile <src-dir|file...> [--out target/m1clj] [--lang name]  (alias: compile)"))
        (when (has? :to-clj)  (println "  meme build     <src-dir|file...> [--out target/classes] [--lang name]"))
        (println "  meme inspect [--lang name]")
        (println "  meme version")
        (println)
        (println (str "Langs: " (str/join ", " (map name (registry/available-langs)))))))))

;; ---------------------------------------------------------------------------
;; bb entry point
;; ---------------------------------------------------------------------------

(def ^:private all-positionals
  "`:args->opts` that binds EVERY positional argument to `:file`.

   babashka.cli stops parsing options once `:args->opts` is exhausted and a
   further positional appears, so a fixed `[:file]` silently drops
   `--check`, `--stdout` and `--out` once a second file is named — the
   command then writes when it was told not to, and exits 0 (F2). An
   infinite seq never exhausts, so flags stay flags wherever they appear.
   Pair it with `positional-file` above, or only the last value survives."
  (repeat :file))

(defn- parse-run-args
  "`meme run [--lang name] <file> [args...]` → `{:lang :file :rest-args}`.

   Parsed by hand because the line has two owners. What precedes the file is
   the CLI's; the file and everything after it is the program's, verbatim —
   `--` included, which is what `bb x.clj -- a` and `clojure -M x.clj -- a`
   hand over. babashka.cli took any `--flag` anywhere as an option of `run`:
   `meme run f.m1clj --platform cljs` gave the program no arguments and the
   reader a platform (M19)."
  [args]
  (let [fail (fn [msg] (throw (ex-info msg {:meme/user-error true})))]
    (loop [[a & more] args, opts {}]
      (cond
        (nil? a) opts
        (= a "--lang") (if (seq more)
                         (recur (rest more) (assoc opts :lang (first more)))
                         (fail "--lang needs a value"))
        (str/starts-with? a "--lang=") (recur more (assoc opts :lang (subs a 7)))
        (and (str/starts-with? a "-") (not= a "-"))
        (fail (str "Unknown option before the file: " a
                   " (usage: meme run [--lang name] <file> [args...])"))
        :else (assoc opts :file a :rest-args (vec more))))))

(defn- run-argv
  "The command line of `run`, without the word `run`. An option may be
   written before the command — `meme --lang m2clj run f` — and babashka.cli
   steps over it to find the command, so what precedes the first `run` is
   kept, not assumed to be nothing (P4-R7)."
  [args]
  (let [[before [_run & after]] (split-with #(not= "run" %) args)]
    (concat before after)))

(def ^:private file-spec
  ;; :restrict true surfaces mistyped flags (`--stdou`, `--lnag`) through the
  ;; :org.babashka/cli error branch in -main instead of silently dropping them.
  ;; :file is declared in :spec so :restrict accepts the positional value that
  ;; :args->opts maps onto it (otherwise :restrict rejects :file itself).
  ;; The converters' spec: they lay their output out as canon does, so they
  ;; take --width and --style (canon or flat) as `format` does.
  {:args->opts all-positionals :restrict true :spec (:to-clj option-specs)})

(defn -main
  "CLI entry point. Parses args and dispatches to subcommands."
  [& args]
  ;; babashka.cli is loaded lazily here rather than via `ns :require` so
  ;; non-CLI consumers of meme.cli (programmatic embedders) don't pay
  ;; the dep cost. Babashka bundles it. On the JVM it is NOT on the :meme
  ;; alias's classpath (`:replace-deps {}`), so `-main` is the Babashka entry
  ;; point; the JVM route is `clojure -X:meme <command>`, which calls the
  ;; command functions below directly and never reaches this require.
  (require 'babashka.cli)
  (let [dispatch (resolve 'babashka.cli/dispatch)
        file-cmd (fn [f] (fn [m] (f (collect-file-args m))))
        ;; What to run once the `try` below is left. The REPL must not start
        ;; inside a `try … catch`: under Babashka a `clojure.main/repl`
        ;; started there never sets `*e` and reports errors without their
        ;; location — measured on Babashka's own REPL, with no guest code.
        after (volatile! nil)]
    (try
      (dispatch
        ;; `run` never reaches babashka.cli, which would take the program's
        ;; flags as its own before any `:fn` saw them: see `parse-run-args`.
        [{:cmds ["run"] :fn (fn [_] (run (parse-run-args (run-argv args))))}
         {:cmds ["repl"]    :fn (fn [m] (vreset! after (repl-starter (:opts m))))
          :restrict true :spec (:repl option-specs)}
         (assoc file-spec :cmds ["to-clj"]    :fn (file-cmd to-clj))
         (assoc file-spec :cmds ["from-meme"] :fn (file-cmd to-clj))
         (assoc file-spec :cmds ["to-m1clj"]   :fn (file-cmd to-m1clj))
         (assoc file-spec :cmds ["from-clj"]  :fn (file-cmd to-m1clj))
         (assoc file-spec :cmds ["to-m2clj"]   :fn (file-cmd to-m2clj))
         {:cmds ["format"]  :fn (file-cmd format-files) :restrict true
          :args->opts all-positionals :spec (:format option-specs)}
         {:cmds ["transpile"] :fn (file-cmd transpile-m1clj) :restrict true
          :args->opts all-positionals :spec (:transpile option-specs)}
         {:cmds ["compile"]   :fn (file-cmd transpile-m1clj) :restrict true
          :args->opts all-positionals :spec (:transpile option-specs)}
         {:cmds ["build"]     :fn (file-cmd build) :restrict true
          :args->opts all-positionals :spec (:build option-specs)}
         {:cmds ["inspect"] :fn (comp inspect-lang :opts) :restrict true :spec (:inspect option-specs)}
         {:cmds ["version"] :fn (fn [_] (version nil))}
         {:cmds [] :fn (fn [{:keys [args]}]
                         ;; An unknown command is an error, and the help after
                         ;; it goes with it to stderr. `meme` alone asks for
                         ;; the help: stdout.
                         (if (seq args)
                           (do (binding [*out* *err*]
                                 (println (str "Unknown command: " (from-stdin-token (first args))))
                                 (println)
                                 (help nil))
                               (cli-exit! 1))
                           (help nil)))}]
        (map #(if (= "-" %) stdin-token %) args))
      (catch Exception e
        (let [data (ex-data e)]
          (cond
            ;; Internal exit signal from cli-exit!
            (::exit data)
            (System/exit (::exit data))

            ;; babashka.cli argument/coerce errors — tagged with :type
            ;; :org.babashka/cli and carry a :cause keyword (:coerce,
            ;; :require, etc.). Structured match supersedes the earlier
            ;; regex that pattern-matched the English "Coerce" message
            ;; and would miss other failure modes (e.g. :require).
            (= :org.babashka/cli (:type data))
            (do (binding [*out* *err*] (println (str "Error: " (ex-message e))))
                (System/exit 1))

            ;; User-facing errors (e.g. registry/check-support: unsupported
            ;; command for a lang) — one clean line, not a raw stack-trace dump.
            (:meme/user-error data)
            (do (binding [*out* *err*] (println (str "Error: " (ex-message e))))
                (System/exit 1))

            :else (throw e)))))
    (when-let [f @after] (f))))

