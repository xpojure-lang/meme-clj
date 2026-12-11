(ns meme.host-boundary-test
  "The host boundary (doc/jolt-plan-2026-12-11.md, the boundaries). The
   toolkit and the guests name their host in one place, `meme.tools.host`:
   - no other source looks for a host by its system property;
   - every `#?` branch on a host (`:bb`, `:jolt`) is one `reader-branches`
     lists;
   - no source calls a namespace only Jolt has (`jolt`, `grenadine`), whose
     code lives in `.jolt` files under `jolt-host/`, and nowhere else;
   - no source names `jolt-host`'s own namespaces, `meme.jolt.*`: the
     dependencies run `jolt-host` → guests → toolkit, one way.
   The sources are read with the toolkit's own reader, so a docstring or a
   comment that names a host is not code that does. Metadata is read too,
   and a string that is a Jolt name counts as naming it. What a program
   builds at run time (`(str \"jolt\" \".host\")`) no scan sees. A branch
   is listed by file, so one moved within its file still passes. JVM only."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.parser.api :as clj-parser]
            [meme.tools.host :as host]))

(def ^:private source-roots
  ["src" "m1clj-lang/src" "m2clj-lang/src" "clj-lang/src" "jolt-lang/src"])

(def ^:private host-file "src/meme/tools/host.cljc")

(defn- sources []
  (for [root source-roots
        ^java.io.File f (file-seq (io/file root))
        :let [path (.getPath f)]
        :when (re-find #"\.clj[cs]?$" path)]
    path))

(defn- nodes-of
  "Every form in `forms`, and what reader conditionals and metadata hold:
   a `def` evaluates its metadata, and a `^{:tag #?(…)}` is a branch."
  [forms]
  (tree-seq (some-fn coll? reader-conditional? meta)
            (fn [x] (cond-> (vec (cond (reader-conditional? x) (:form x)
                                       (coll? x) (seq x)))
                      (meta x) (conj (meta x))))
            forms))

(defn- nodes [path] (nodes-of (clj-parser/clj->forms (slurp path))))

(def ^:private jolt-roots
  "The roots of the namespaces only Jolt has: its own, its build tool's
   (`all-ns` on Jolt v0.8.34; its `clojure.*` are all the JVM's too), and
   `jolt-host`'s."
  #{"jolt" "grenadine" "meme.jolt"})

(defn- jolt-name?
  "`s` is a Jolt-only namespace, or a name in one."
  [s]
  (let [ns-part (first (str/split s #"/" 2))]
    (boolean (some #(or (= ns-part %) (str/starts-with? ns-part (str % "."))) jolt-roots))))

(defn- calls-jolt?
  "`x` names Jolt: a symbol in a Jolt namespace, `jolt/x` included, a
   namespace's own name, or a string that is one, which `symbol`,
   `requiring-resolve` or a property lookup would take. A plain symbol with
   no dot is a local or a var, whatever its name."
  [x]
  (cond (symbol? x) (if (namespace x)
                      (jolt-name? (namespace x))
                      (and (str/includes? (name x) ".") (jolt-name? (name x))))
        (string? x) (and (not (re-find #"\s" x)) (str/includes? x ".") (jolt-name? x))
        :else false))

(deftest no-source-looks-for-a-host-by-its-property
  (doseq [path (sources)
          :let [hits (filter #{"babashka.version" "jolt.version"} (nodes path))]]
    (is (empty? hits) (str path " looks for its host: " (pr-str (vec hits))))))

(deftest every-branch-on-a-host-is-listed
  (let [found (into {}
                    (for [path (sources)
                          :when (not= path host-file)
                          :let [features (->> (nodes path)
                                              (filter reader-conditional?)
                                              (mapcat #(take-nth 2 (:form %)))
                                              (filter #{:bb :jolt})
                                              frequencies)]
                          :when (seq features)]
                      [path features]))]
    (is (= host/reader-branches found))))

(deftest no-source-calls-jolt
  (doseq [path (sources)
          :let [hits (filter calls-jolt? (nodes path))]]
    (is (empty? hits) (str path " calls Jolt: " (pr-str (vec (distinct hits)))))))

(deftest the-checks-see-what-they-check
  ;; Holes the track's review found: metadata was not walked, only the
  ;; prefixes `jolt.` and `meme.jolt` were calls, and a string was never one.
  (let [read-all #(nodes-of (clj-parser/clj->forms %))
        branches #(->> (read-all %) (filter reader-conditional?)
                       (mapcat (fn [rc] (take-nth 2 (:form rc)))) (filter #{:jolt}) count)
        calls #(->> (read-all %) (filter calls-jolt?) vec)]
    (testing "a branch in metadata"
      (is (= 1 (branches "(defn f [] #?(:jolt 1 :clj 2))")))
      (is (= 1 (branches "(defn f [] ^{:tag #?(:jolt Object :clj String)} (g))")))
      (is (= 1 (branches "(def ^{:host #?(:jolt :j :clj :c)} h 1)"))))
    (testing "a call"
      (doseq [src ["(jolt.host/id)" "(def ^{:k (jolt.host/id)} x 1)" "(jolt/version)"
                   "(grenadine.version/version)" "((requiring-resolve (symbol \"jolt.host\" \"id\")))"
                   "(System/getProperty \"jolt.version\")" "(:require [jolt.reader :as r])"
                   "(meme.jolt.inline/register! \\~ :m1clj)"]]
        (is (seq (calls src)) src)))
    (testing "and not what is not one"
      (doseq [src ["(let [jolt 1] jolt)" ":jolt" "#?(:jolt 1)" "\"reads `jolt.reader/x` in prose\""
                   "(meme.jolt-guest/x)" "\".jolt\"" "(jolt-lang.api/format-jolt s)"]]
        (is (empty? (calls src)) src)))))

(deftest jolt-files-live-under-jolt-host
  (let [skip #{".git" "target" "vendor" ".jolt" "node_modules" ".cpcache"}
        stray (for [^java.io.File f (tree-seq #(and (.isDirectory ^java.io.File %)
                                                     (not (skip (.getName ^java.io.File %))))
                                               #(.listFiles ^java.io.File %)
                                               (io/file "."))
                    :let [path (str/replace (.getPath f) #"^\./" "")]
                    :when (and (.isFile f)
                               (str/ends-with? path ".jolt")
                               (not (str/starts-with? path "jolt-host/")))]
                path)]
    (is (empty? stray) (str "a .jolt file outside jolt-host/: " (pr-str (vec stray))))))

(deftest this-host-is-the-jvm
  (testing "the reader picked the JVM's branch, and its row"
    (is (= :jvm host/id))
    (is (= #{:clj} (host/fact :features)))))
