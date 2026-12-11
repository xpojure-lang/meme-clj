(ns meme.host-boundary-test
  "The host boundary (doc/jolt-plan-2026-12-11.md, the boundaries). The
   toolkit and the guests name their host in one place, `meme.tools.host`:
   - no other source looks for a host by its system property;
   - every `#?` branch on a host (`:bb`, `:jolt`) is one `reader-branches`
     lists;
   - no source calls a `jolt.*` namespace, whose code lives in `.jolt` files
     under `jolt-host/`, and nowhere else;
   - no source names `jolt-host`'s own namespaces, `meme.jolt.*`: the
     dependencies run `jolt-host` → guests → toolkit, one way.
   The sources are read with the toolkit's own reader, so a docstring or a
   comment that names a host is not code that does. JVM only."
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

(defn- nodes
  "Every form in `path`, reader conditionals and what they hold included."
  [path]
  (tree-seq (some-fn coll? reader-conditional?)
            (fn [x] (if (reader-conditional? x) (:form x) (seq x)))
            (clj-parser/clj->forms (slurp path))))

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
          :let [hits (filter (fn [x]
                               (and (symbol? x)
                                    (or (str/starts-with? (str x) "jolt.")
                                        (str/starts-with? (str x) "meme.jolt")
                                        (some-> (namespace x) (str/starts-with? "jolt."))
                                        (some-> (namespace x) (str/starts-with? "meme.jolt")))))
                             (nodes path))]]
    (is (empty? hits) (str path " calls Jolt: " (pr-str (vec (distinct hits)))))))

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
