(ns meme.registry
  "Lang registry: registration, resolution, and EDN loading.
   JVM/Babashka only.

   A lang is a map of command functions:
     :run      (fn [source opts] → result)  — run a file
     :repl     (fn [opts] → nil)            — interactive loop
     :format   (fn [source opts] → text)    — format a file
     :to-clj   (fn [source] → clj-text)     — convert meme→clj
     :to-m1clj  (fn [source] → m1clj-text)    — convert clj→m1clj

   Plus optional metadata:
     :extension   \".ext\"           — file extension (string or vector)
     :extensions  [\".ext\" \".e\"]  — file extensions (string or vector)
     :host-extensions {\".extc\" \".cljc\"}
                                    — the host extension each guest extension
                                      compiles to; an extension not listed
                                      compiles to \".clj\". Transpile output
                                      paths and the loader's search order
                                      both derive from it.
     :form-shape  registry           — lang-owned decomposer map consumed by
                                       the printer/formatter (see
                                       `m1clj-lang.form-shape`)
   Both extension forms are accepted and normalized to :extensions [...].

   Every key is optional. A lang supports exactly the commands it has keys for.

   Built-in langs are self-describing: each defines a lang-map in its own namespace.
   User langs can be registered via register! with EDN-style config maps.

   String values in a lang-map (e.g. `:run \"prelude.m1clj\"` in EDN) are
   resolved through handlers installed via `register-string-handler!`. This
   keeps the registry lang-agnostic — langs install their own conventions
   rather than the registry hardcoding meme's."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Registry
;; ---------------------------------------------------------------------------

(defonce ^:private registry (atom {}))

;; Command slots whose EDN/register! value is a string are resolved through a
;; handler that a lang installs via `register-string-handler!`. The registry
;; itself stays lang-agnostic — it does not know how to interpret a string
;; path; whichever lang wants string-convention support (e.g. meme's "path is a
;; prelude file") installs its own handler at load time.
(defonce ^:private string-handlers (atom {}))

(defn register-string-handler!
  "Install a handler for resolving string values in the given command slot.
   `handler` is (fn [string-value] → command-fn) and is called once per
   register!/load-edn.

   First registration wins; subsequent calls for the same command are no-ops.
   This makes registration order across multiple Clojure-surface langs (m1clj,
   m2clj, …) deterministic — whichever lang's api ns loads first owns the
   convention. The choice is benign because the handlers behave alike: each
   guest's :run handler runs the prelude, then the source, through the lang
   the prelude's extension names, not through the guest that installed it.
   Once a lang needs a genuinely divergent string convention, scope handlers
   per-lang here (the post-split shape: `{lang-name {command handler}}`)."
  [command handler]
  (swap! string-handlers
         (fn [m] (if (contains? m command) m (assoc m command handler)))))

(defn- dotted [ext] (if (str/starts-with? ext ".") ext (str "." ext)))

(defn- normalize-extensions
  "Normalize :extension/:extensions into a flat vector of dot-prefixed strings.
   Accepts string or vector for either key. Both keys are merged.
   :host-extensions keys and values are dot-prefixed too."
  [m]
  (let [ext  (:extension m)
        exts (:extensions m)
        raw  (concat (if (sequential? ext) ext (when ext [ext]))
                     (if (sequential? exts) exts (when exts [exts])))
        normalized (mapv dotted raw)]
    (-> (dissoc m :extension :extensions)
        (cond-> (seq normalized) (assoc :extensions normalized))
        (cond-> (:host-extensions m)
          (update :host-extensions #(into {} (map (fn [[g h]] [(dotted g) (dotted h)])) %))))))

(defn- extension-holder
  "The lang in `snapshot`, other than `lang-name`, that holds `ext`; nil when
   none does."
  [snapshot lang-name ext]
  (some (fn [[n l]] (when (and (not= n lang-name) (some #{ext} (:extensions l))) n))
        snapshot))

(defn- refuse-held-extensions!
  "Throws, naming both langs, when another lang in `snapshot` holds one of
   `lang`'s extensions."
  [snapshot lang-name lang]
  (doseq [ext (:extensions lang)]
    (when-let [holder (extension-holder snapshot lang-name ext)]
      (throw (ex-info (str "Cannot register lang " (pr-str lang-name)
                           " — extension " ext " already claimed by "
                           (pr-str holder))
                      {:lang lang-name :extension ext :existing holder})))))

(defn register-builtin!
  "Register a built-in language. Called at ns-load time from each lang's
   own api namespace — the registry itself imports no langs.  User langs
   should use `register!` instead, which validates and guards against
   built-in overrides.

   An extension another lang holds is refused, naming both, as `register!`
   refuses one. Without the check registration depended on order: a user
   lang registered before a built-in's api loaded kept the built-in's
   extension, since `register!` had no built-in to check against yet."
  [lang-name lang-map]
  (let [lang (vary-meta (normalize-extensions lang-map) assoc :builtin? true)]
    (swap! registry (fn [snapshot]
                      (refuse-held-extensions! snapshot lang-name lang)
                      (assoc snapshot lang-name lang)))))

(def default-lang "The default lang used when none is specified." :m1clj)

;; ---------------------------------------------------------------------------
;; EDN value resolution (for user-defined langs)
;; ---------------------------------------------------------------------------

;; NOTE: resolve-symbol creates invisible runtime dependencies via requiring-resolve.
(defn- resolve-symbol
  "Resolve a qualified symbol to a var's value via requiring-resolve.
   Throws a clear error when the symbol cannot be resolved or when the
   resolved value is not invocable (e.g. the user pointed at a config var
   instead of a fn)."
  [sym]
  (if-let [v (requiring-resolve sym)]
    (let [val @v]
      (if (ifn? val)
        val
        (throw (ex-info (str "Symbol " sym " resolved to a non-invocable value of type "
                             (some-> val class .getName) " — expected a function.")
                        {:symbol sym :resolved-type (some-> val class .getName)}))))
    (throw (ex-info (str "Cannot resolve symbol: " sym) {:symbol sym}))))

(defn- against
  "`path` resolved against `base-dir`, when it is relative and there is one."
  [base-dir path]
  (if (and base-dir (not (.isAbsolute (java.io.File. ^String path))))
    (str (java.io.File. ^String base-dir ^String path))
    path))

(defn- resolve-value
  "Resolve a single EDN value for a command.
   symbol   → requiring-resolve to a function
   string   → a path, resolved against `base-dir` (the EDN file's directory;
              nil for `register!`) when relative, and dispatched through the
              handler installed via register-string-handler! for this command
              slot (e.g. meme installs a :run handler that treats the string
              as a prelude path)
   keyword  → look up that command from a registered lang
   fn/other → pass through (for register! with pre-resolved fns)

   A path may hold `..`. Refusing it looked like a sandbox and was none: the
   same map names any symbol for `requiring-resolve`."
  [command value base-dir]
  (cond
    (symbol? value)
    (resolve-symbol value)

    (string? value)
    (if-let [handler (get @string-handlers command)]
      (handler (against base-dir value))
      (throw (ex-info (str "String value not supported for :" (name command)
                           " — no string handler registered for this command. "
                           "Use a qualified symbol, keyword, or fn, or install "
                           "one via meme.registry/register-string-handler!.")
                      {:command command :value value})))

    (keyword? value)
    (let [base (get @registry value)]
      (when-not base
        (throw (ex-info (str "Unknown lang: " value) {:value value})))
      (let [cmd-fn (get base command)]
        (when-not cmd-fn
          (throw (ex-info (str "Lang '" (name value) "' does not support :" (name command))
                          {:lang value :command command})))
        cmd-fn))

    (ifn? value)
    value

    :else
    (throw (ex-info (str "Invalid lang value for :" (name command)
                         " — expected symbol, string, keyword, or fn, got " (type value))
                    {:command command :value value}))))

(defn- resolve-edn
  "Resolve all values in an EDN map to functions.
   Normalizes :extension/:extensions into :extensions vector.
   Bakes :parser into the :run closure. Relative paths resolve against
   `base-dir` (nil: as given)."
  ([edn-data] (resolve-edn edn-data nil))
  ([edn-data base-dir]
  (let [commands (dissoc edn-data :extension :extensions :host-extensions)
        base (into {} (map (fn [[k v]] [k (resolve-value k v base-dir)]) commands))
        run-fn (:run base)
        parser (:parser base)
        base (cond-> base
               (and run-fn parser)
               (assoc :run (fn [source opts]
                             (run-fn source (assoc opts :parser parser))))
               parser (dissoc :parser))]
    (normalize-extensions (merge base (select-keys edn-data [:extension :extensions :host-extensions]))))))

;; ---------------------------------------------------------------------------
;; EDN loading (for user-defined langs)
;; ---------------------------------------------------------------------------

(defn load-edn
  "Load a lang from an EDN file. Returns a lang map with functions.
   WARNING: this function executes code. Symbols in the EDN are resolved
   via requiring-resolve (loads namespaces from classpath). String values are
   paths, resolved against the EDN file's directory when relative, and
   dispatched through string handlers a lang installed via
   register-string-handler! (meme installs a :run handler that slurps and
   runs the string as a prelude file). Only use with trusted EDN files."
  [path]
  (let [edn-data (edn/read-string (slurp path))]
    (when-not (map? edn-data)
      (throw (ex-info (str "Lang EDN must be a map, got " (type edn-data))
                      {:path path})))
    (resolve-edn edn-data (.getParent (.getAbsoluteFile (java.io.File. (str path)))))))

;; ---------------------------------------------------------------------------
;; User lang registration
;; ---------------------------------------------------------------------------

(defn- builtin-extensions [snapshot]
  (into #{} (mapcat (fn [[_ v]] (when (:builtin? (meta v)) (:extensions v))))
        snapshot))

(defn- validate-registration!
  "Throws if adding `resolved` as `lang-name` would conflict with `snapshot`."
  [lang-name resolved snapshot]
  (when-let [existing (get snapshot lang-name)]
    (when (:builtin? (meta existing))
      (throw (ex-info (str "Cannot override built-in lang " (pr-str lang-name)
                           " — choose a different name")
                      {:lang lang-name}))))
  (let [reserved (builtin-extensions snapshot)]
    (doseq [ext (:extensions resolved)]
      (when (str/blank? ext)
        (throw (ex-info (str "Cannot register lang " (pr-str lang-name)
                             " — extension must be a non-empty string")
                        {:lang lang-name})))
      (when (reserved ext)
        (throw (ex-info (str "Cannot register lang " (pr-str lang-name)
                             " — extension " ext " is reserved for built-in langs")
                        {:lang lang-name :extension ext}))))
    (refuse-held-extensions! snapshot lang-name resolved)))

(defn register!
  "Register a user lang at runtime. config is an EDN-style map — symbols
   are resolved via requiring-resolve, strings and keywords follow the same
   rules as load-edn. Pre-resolved functions are passed through.
   Rejects attempts to override built-in langs.

   Validation and insertion are atomic via a compare-and-set! retry loop:
   each iteration re-validates against the current snapshot, so concurrent
   registrations with conflicting extensions detect the conflict rather
   than racing through."
  [lang-name config]
  (let [resolved (resolve-edn config nil)]
    (loop []
      (let [snapshot @registry]
        (validate-registration! lang-name resolved snapshot)
        (if (compare-and-set! registry snapshot (assoc snapshot lang-name resolved))
          resolved
          (recur))))))

(defn resolve-by-extension
  "Given a file path, find the lang whose :extensions match.
   Returns [lang-name lang-map] or nil."
  [path]
  (some (fn [[n l]]
          (when (some #(str/ends-with? path %) (:extensions l))
            [n l]))
        @registry))

(defn host-extension
  "The host extension that `ext`, one of `lang-map`'s extensions, compiles to:
   its `:host-extensions` entry, else \".clj\"."
  [lang-map ext]
  (get (:host-extensions lang-map) ext ".clj"))

(defn- claimed-extension
  "The longest of `lang-map`'s extensions that `path` ends with."
  [lang-map path]
  (->> (:extensions lang-map)
       (filter #(str/ends-with? path %))
       (sort-by count >)
       first))

(defn host-path
  "`path` with `lang-map`'s guest extension replaced by the host extension it
   compiles to — `app/port.m1cljc` → `app/port.cljc`. nil when `lang-map`
   claims no extension of `path`.

   Takes the lang, like `guest-path`, rather than looking the extension up in
   the registry: the lang is whichever one the caller resolved, and a
   `--lang path.edn` lang is resolved without ever being registered."
  [lang-map path]
  (when-let [ext (claimed-extension lang-map path)]
    (str (subs path 0 (- (count path) (count ext))) (host-extension lang-map ext))))

(defn guest-path
  "`path` with its host extension replaced by `lang-map`'s first extension
   that compiles to it — `a/b.cljc` → `a/b.m1cljc`. A host extension that no
   guest extension compiles to takes the lang's primary extension."
  [lang-map path]
  (let [dot (str/last-index-of path ".")
        [base host] (if (and dot (not (str/includes? (subs path dot) "/")))
                      [(subs path 0 dot) (subs path dot)]
                      [path nil])
        exts (:extensions lang-map)]
    (str base (or (first (filter #(= host (host-extension lang-map %)) exts))
                  (first exts)))))

(defn registered-langs
  "List all registered user language names (excludes built-ins)."
  []
  (keep (fn [[n l]] (when-not (:builtin? (meta l)) n)) @registry))

(defn available-langs
  "Return a set of all available lang names (built-in + user-registered)."
  []
  (set (keys @registry)))

(defn ^:no-doc registered-extensions
  "Return a seq of [dot-extension run-fn host-extension] for all langs with
   :extensions and :run. Internal plumbing — consumed by `meme.loader` to
   search the classpath for lang source files, and by the guests' prelude
   refusal to name the extensions a prelude may have. Not part of the
   public API."
  []
  (mapcat (fn [[_name lang-map]]
            (when-let [run-fn (:run lang-map)]
              (map (fn [ext] [ext run-fn (host-extension lang-map ext)]) (:extensions lang-map))))
          @registry))

(defn builtin-langs
  "Return a map of {lang-name lang-map} for all built-in langs."
  []
  (into {} (filter (fn [[_ v]] (:builtin? (meta v)))) @registry))

;; ---------------------------------------------------------------------------
;; Resolution
;; ---------------------------------------------------------------------------

(defn resolve-lang
  "Resolve a lang by keyword name. Returns the lang map.
   Throws on unknown name."
  [lang-name]
  (let [n (or lang-name default-lang)]
    (or (get @registry n)
        (throw (ex-info (str "Unknown lang: " (pr-str n)
                             " — available: " (pr-str (vec (keys @registry))))
                        {:lang n})))))

(defn supports?
  "Does the lang support the given command?"
  [lang command]
  (contains? lang command))

(def ^:private meta-keys
  "Lang-map keys that are metadata, not invokable commands."
  #{:extension :extensions :host-extensions :form-shape})

(defn command-keys
  "The invokable command keys of a lang map (keyword keys minus metadata like
   :extensions / :form-shape), so 'supported' listings show only real commands."
  [lang]
  (filterv keyword? (keys (apply dissoc lang meta-keys))))

(defn check-support
  "Assert that the lang supports the given command. Throws if not. The ex-info
   is tagged :meme/user-error so the CLI surfaces it as a clean one-line message
   rather than a raw stack-trace dump."
  [lang lang-name command]
  (when-not (supports? lang command)
    (throw (ex-info (str "Lang '" (if (keyword? lang-name) (name lang-name) lang-name)
                         "' does not support :"
                         (name command)
                         " — supported: " (str/join ", " (map name (command-keys lang))))
                    {:lang lang-name :command command :meme/user-error true}))))

