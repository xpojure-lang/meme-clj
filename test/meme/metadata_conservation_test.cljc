(ns meme.metadata-conservation-test
  "G2 — metadata conservation (the 2026-09-26 remediation plan, invariant I8).

   Metadata is where the walkers and printers stop looking. Two findings of
   the 2026-09-26 review lived there: the eval-path walkers never descend into
   metadata, so reader-conditional, raw-number and syntax-quote records reach
   `eval` (C3); and form printers drop metadata in particular slots (M11, M12).

   Two tiers:
   - print → read: forms with random metadata at random positions — special
     forms included — through every guest's form printer and back, compared
     with the user metadata of every node. Portable.
   - eval: metadata holding `#?`, a syntax-quote and `0xFF` must reach `eval`
     as the host value Clojure's own reader would produce. JVM only.

   CHARACTERIZATION. A known-bad case is named by finding id. The property
   excludes it by predicate, and an explicit row asserts it still fails, so
   the phase that fixes it must delete both — the property then covers that
   slot too."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [m1clj-lang.api :as m1]
            [m1clj-lang.form-shape :as m1-shape]
            [m2clj-lang.api :as m2]
            [m2clj-lang.form-shape :as m2-shape]
            [meme.tools.clj.forms :as forms]
            #?@(:clj [[m1clj-lang.run :as run]])))

;; ---------------------------------------------------------------------------
;; Metadata as data
;; ---------------------------------------------------------------------------

(defn- iobj? [x]
  #?(:clj (instance? clojure.lang.IObj x) :cljs (satisfies? IWithMeta x)))

(defn- user-meta
  "Metadata a user wrote: the reader's position keys removed."
  [x]
  (when (iobj? x) (not-empty (forms/strip-internal-meta (meta x)))))

(defn- meta-tree
  "`x` with the user metadata of every node made part of the value, so `=`
   compares it: a node carrying metadata becomes [::meta m node]."
  [x]
  (let [m (user-meta x)
        body (cond (seq? x)    (cons ::list (map meta-tree x))
                   (vector? x) (mapv meta-tree x)
                   (map? x)    (into {} (map (fn [[k v]] [(meta-tree k) (meta-tree v)])) x)
                   (set? x)    (into #{} (map meta-tree) x)
                   :else x)]
    (if m [::meta (meta-tree m) body] body)))

(defn- subforms [f]
  (tree-seq #(or (seq? %) (vector? %) (map? %) (set? %))
            #(if (map? %) (mapcat identity %) (seq %))
            f))

;; ---------------------------------------------------------------------------
;; Generators
;; ---------------------------------------------------------------------------

(def ^:private gen-name
  (gen/fmap #(apply str %) (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz")) 1 5)))

(def ^:private gen-kw
  (gen/such-that #(not (forms/internal-meta-keys %)) (gen/fmap keyword gen-name)))

(def ^:private gen-sym  (gen/fmap #(symbol (str "s" %)) gen-name))
(def ^:private gen-head (gen/fmap #(symbol (str "f" %)) gen-name))

(def ^:private gen-meta-map
  "The three spellings: `^:k`, `^Type`, `^{…}`."
  (gen/one-of
    [(gen/fmap (fn [k] {k true}) gen-kw)
     (gen/fmap (fn [c] {:tag c}) (gen/elements ['String 'long 'Object 'java.util.Map]))
     (gen/fmap #(into {} %)
               (gen/vector (gen/tuple gen-kw (gen/one-of [gen-kw gen/small-integer gen-name gen/boolean
                                                          gen-sym (gen/vector gen-kw 0 2)]))
                           1 3))]))

(defn- maybe-meta [g]
  (gen/let [x g
            m (gen/frequency [[2 (gen/return nil)] [1 gen-meta-map]])]
    (if (and m (iobj? x)) (with-meta x m) x)))

(defn- bindings-slot
  "The value of the `:bindings` slot `registry` decomposes `form` into, if any."
  [registry form]
  (when (seq? form)
    (some (fn [[slot v]] (when (= :bindings slot) v))
          (m1-shape/decompose registry (first form) (rest form)))))

(def ^:private binding-heads
  "Every head a guest's form-shape registry gives a `:bindings` slot — `let`,
   `loop`, `for`, `binding`, `if-let`, … — read off the registries rather than
   listed, so a form added there is generated here."
  (vec (sort-by str (for [reg [m1-shape/registry m2-shape/registry]
                          head (keys reg)
                          :when (bindings-slot reg (list head '[a 1] 'a))]
                      head))))

(def ^:private gen-form
  "Any node may carry metadata, including the slots a form-shape decomposer
   names: a bindings vector, a `defn` name and params, a quoted form."
  (gen/recursive-gen
    (fn [inner]
      (maybe-meta
        (gen/one-of
          [(gen/vector inner 0 3)
           (gen/fmap #(into {} %) (gen/vector (gen/tuple gen-kw inner) 0 2))
           (gen/fmap set (gen/vector gen-kw 0 3))
           (gen/let [h gen-head as (gen/vector inner 0 3)] (apply list h as))
           (gen/let [h (gen/elements (distinct binding-heads))
                     bv (maybe-meta (gen/fmap (fn [v] ['a v]) inner))
                     b inner]
             (list h bv b))
           (gen/let [nm (maybe-meta gen-sym) pv (maybe-meta (gen/return '[x])) b inner] (list 'defn nm pv b))
           (gen/let [pv (maybe-meta (gen/return '[x])) b inner] (list 'fn pv b))
           (gen/let [a inner b inner c inner] (list 'if a b c))
           (gen/fmap #(list 'quote %) inner)])))
    (maybe-meta (gen/one-of [gen-sym gen-kw gen/small-integer gen-name]))))

;; ---------------------------------------------------------------------------
;; Tier 1: print → read
;; ---------------------------------------------------------------------------

(def ^:private writers
  "writer → [print read]. Each guest's flat and canonical form printers, and
   its `:clj` output mode read back as Clojure."
  {:m1-flat  [#(m1/forms->m1clj [%])                   m1/m1clj->forms]
   :m1-canon [#(m1/format-m1clj-forms [%] {:width 30}) m1/m1clj->forms]
   :m1-clj   [#(m1/forms->clj [%])                     m1/clj->forms]
   :m2-flat  [#(m2/forms->m2clj [%])                   m2/m2clj->forms]
   :m2-canon [#(m2/format-m2clj-forms [%] {:width 30}) m2/m2clj->forms]
   :m2-clj   [#(m2/forms->clj [%])                     m2/clj->forms]})

(def ^:private m2-notation-writers
  "m2clj writing m2clj — not its `:clj` output mode."
  #{:m2-flat :m2-canon})

(defn- shape-registry
  "The form-shape registry `writer`'s printer lays forms out with."
  [writer]
  (if (#{:m1-flat :m1-canon :m1-clj} writer) m1-shape/registry m2-shape/registry))

(def ^:private known-bad
  "finding → (fn [writer form] → truthy when `form` hits it under `writer`)."
  {;; The metadata of a `:bindings` slot is dropped by every form printer —
   ;; every form the writer's registry gives one, not just `let`.
   :M12 (fn [w f] (some #(user-meta (bindings-slot (shape-registry w) %)) (subforms f)))
   ;; m2clj writes a quoted list as a bare paren and drops its metadata.
   :M11 (fn [w f] (and (m2-notation-writers w)
                       (some #(and (seq? %) (= 'quote (first %)) (seq? (second %)) (user-meta (second %)))
                             (subforms f))))})

(defn- known-bad? [w f] (some (fn [[_ hits?]] (hits? w f)) known-bad))

(defn- conserved? [w f]
  (let [[print read] (writers w)]
    (try (= [(meta-tree f)] (mapv meta-tree (read (print f))))
         (catch #?(:clj Throwable :cljs :default) _ false))))

(defspec every-form-printer-conserves-metadata 300
  (prop/for-all [f gen-form]
    (every? #(or (known-bad? % f) (conserved? % f)) (keys writers))))

(deftest known-bad-metadata-losses-still-fail
  (testing "M12: the bindings vector of every binding form"
    (is (<= 12 (count (distinct binding-heads))) (pr-str binding-heads))
    (doseq [head (distinct binding-heads)
            :let [f (list head (with-meta '[a 1] {:tag 'long}) 'a)]
            w (keys writers)]
      (is (known-bad? w f) (str head " " w))
      (is (not (conserved? w f)) (str head " " w " — fixed? delete the :M12 row and its predicate"))))
  (testing "M11: a quoted list in m2clj"
    (let [f (list 'quote (with-meta '(a b) {:tag 'String}))]
      (doseq [w m2-notation-writers]
        (is (known-bad? w f))
        (is (not (conserved? w f)) (str w " — fixed? delete the :M11 row and its predicate")))
      (testing "m1clj, and m2clj's :clj output mode, keep it — the loss is m2clj notation's own"
        (doseq [w [:m1-flat :m1-canon :m1-clj :m2-clj]]
          (is (conserved? w f) (str w)))))))

;; ---------------------------------------------------------------------------
;; Tier 2: eval sees host values in metadata (JVM)
;; ---------------------------------------------------------------------------

#?(:clj
   (defn- oracle
     "What Clojure's own reader and compiler make of `clj-src`."
     [clj-src]
     (binding [*ns* *ns*]
       (let [r (java.io.PushbackReader. (java.io.StringReader. clj-src))]
         (loop [result nil]
           (let [form (read {:read-cond :allow :eof ::eof} r)]
             (if (= ::eof form) result (recur (eval form)))))))))

#?(:clj
   (def ^:private eval-rows
     "[label m1clj clj known-bad]. The m1clj and clj texts are one program."
     [["#? in a var's :private"
       "ns(g2-a) def(^{:private #?(:clj false :cljs true)} v 1) :private(meta(#'v))"
       "(ns g2-a) (def ^{:private #?(:clj false :cljs true)} v 1) (:private (meta #'v))" nil]
      ["0xFF in a var's metadata"
       "ns(g2-b) def(^{:k 0xFF} v 1) :k(meta(#'v))"
       "(ns g2-b) (def ^{:k 0xFF} v 1) (:k (meta #'v))" nil]
      ["#? as a def's :tag"
       "ns(g2-c) def(^{:tag #?(:clj String)} s \"abc\") .length(s)"
       "(ns g2-c) (def ^{:tag #?(:clj String)} s \"abc\") (.length s)" nil]
      ["a syntax-quote in a var's metadata"
       "ns(g2-d) def(^{:k `x} v 1) :k(meta(#'v))"
       "(ns g2-d) (def ^{:k `x} v 1) (:k (meta #'v))" nil]
      ["#? in a literal's metadata"
       "ns(g2-e) meta(^{:k #?(:clj 1 :cljs 2)} [1])"
       "(ns g2-e) (meta ^{:k #?(:clj 1 :cljs 2)} [1])" nil]
      ["0xFF in a quoted form's metadata"
       "ns(g2-f) meta('^{:k 0xFF} [1])"
       "(ns g2-f) (meta '^{:k 0xFF} [1])" nil]
      ["#? as a parameter's :tag"
       "ns(g2-g) defn(f [^{:tag #?(:clj String)} s] .length(s)) f(\"abc\")"
       "(ns g2-g) (defn f [^{:tag #?(:clj String)} s] (.length s)) (f \"abc\")" nil]
      ["plain metadata, the control"
       "ns(g2-h) def(^{:k 255 :private false} v 1) select-keys(meta(#'v) [:k :private])"
       "(ns g2-h) (def ^{:k 255 :private false} v 1) (select-keys (meta #'v) [:k :private])" nil]]))

#?(:clj
   (deftest eval-sees-host-values-in-metadata
     (doseq [[label m1 clj bad] eval-rows]
       (let [expected (oracle clj)
             ;; `:read-cond :allow`, as the oracle reads: a string is no
             ;; `.cljc`, and `load-string` would refuse the `#?` rows (D-10).
             actual (try (run/run-string m1 {:read-cond :allow})
                         (catch Throwable e [::threw (ex-message (or (ex-cause e) e))]))]
         (if bad
           (is (not= expected actual)
               (str label " — known-bad " bad " now matches Clojure; delete the tag"))
           (is (= expected actual) label))))))
