(ns meme.tools.clj.forms-test
  "Tests for shared form-level predicates, constructors, and constants."
  (:require [clojure.test :refer [deftest is testing]]
            [meme.tools.clj.forms :as forms]))

;; ============================================================
;; CljAutoKeyword
;; ============================================================

(deftest deferred-auto-keyword-roundtrip
  (let [ak (forms/deferred-auto-keyword "::foo")]
    (is (forms/deferred-auto-keyword? ak))
    (is (= "::foo" (forms/deferred-auto-keyword-raw ak)))
    ;; C65: platform-appropriate read-string
    (is (= (list #?(:clj 'clojure.core/read-string
                    :cljs 'cljs.reader/read-string) "::foo")
           (forms/deferred-auto-keyword->form ak)))))

(deftest deferred-auto-keyword-predicate
  (is (not (forms/deferred-auto-keyword? :foo)))
  (is (not (forms/deferred-auto-keyword? "::foo")))
  (is (not (forms/deferred-auto-keyword? nil))))

;; ============================================================
;; CljRaw
;; ============================================================

(deftest raw-wrapper
  (let [r (forms/->CljRaw 42 "0x2A")]
    (is (forms/raw? r))
    (is (= 42 (:value r)))
    (is (= "0x2A" (:raw r)))))

(deftest raw-predicate
  (is (not (forms/raw? 42)))
  (is (not (forms/raw? nil)))
  (is (not (forms/raw? "hello"))))

;; ============================================================
;; Syntax-quote AST nodes
;; ============================================================

(deftest syntax-quote-nodes
  (testing "CljSyntaxQuote"
    (let [sq (forms/->CljSyntaxQuote '(+ 1 2))]
      (is (forms/syntax-quote? sq))
      (is (not (forms/unquote? sq)))
      (is (= '(+ 1 2) (:form sq)))))
  (testing "CljUnquote"
    (let [uq (forms/->CljUnquote 'x)]
      (is (forms/unquote? uq))
      (is (not (forms/syntax-quote? uq)))
      (is (= 'x (:form uq)))))
  (testing "CljUnquoteSplicing"
    (let [uqs (forms/->CljUnquoteSplicing 'xs)]
      (is (forms/unquote-splicing? uqs))
      (is (not (forms/unquote? uqs)))
      (is (= 'xs (:form uqs))))))

;; ============================================================
;; Reader conditionals (portable)
;; ============================================================

(deftest reader-conditional-portable
  (let [rc (forms/make-reader-conditional '(:clj 1 :cljs 2) false)]
    (is (forms/clj-reader-conditional? rc))
    (is (= '(:clj 1 :cljs 2) (forms/rc-form rc)))
    (is (not (forms/rc-splicing? rc)))))

(deftest reader-conditional-splicing
  (let [rc (forms/make-reader-conditional '(:clj [1] :cljs [2]) true)]
    (is (forms/clj-reader-conditional? rc))
    (is (forms/rc-splicing? rc))))

(deftest reader-conditional-predicate
  (is (not (forms/clj-reader-conditional? nil)))
  (is (not (forms/clj-reader-conditional? '(:clj 1)))))

;; ============================================================
;; strip-internal-meta
;; ============================================================

(deftest strip-internal-meta-removes-position-keys
  (let [m {:line 1 :col 2 :column 3 :file "x.m1clj" :user-key "val" :tag 'String}]
    (is (= {:user-key "val" :tag 'String} (forms/strip-internal-meta m)))))

(deftest strip-internal-meta-preserves-empty
  (is (= {} (forms/strip-internal-meta {:line 1 :col 2}))))

;; ============================================================
;; percent-param-type
;; ============================================================

(deftest percent-param-type-classification
  (is (= :bare (forms/percent-param-type '%)))
  (is (= :rest (forms/percent-param-type '%&)))
  (is (= 1 (forms/percent-param-type '%1)))
  (is (= 2 (forms/percent-param-type '%2)))
  (is (= 10 (forms/percent-param-type '%10)))
  (is (nil? (forms/percent-param-type 'x)))
  (is (nil? (forms/percent-param-type '%abc)))
  (is (nil? (forms/percent-param-type 42))))

;; ============================================================
;; build-anon-fn-params
;; ============================================================

(deftest build-anon-fn-params-bare
  (is (= ['%1] (forms/build-anon-fn-params #{:bare}))))

(deftest build-anon-fn-params-numbered
  (is (= ['%1 '%2] (forms/build-anon-fn-params #{1 2}))))

(deftest build-anon-fn-params-rest
  (is (= ['%1 '& '%&] (forms/build-anon-fn-params #{1 :rest}))))

(deftest build-anon-fn-params-empty
  (is (= [] (forms/build-anon-fn-params #{}))))

;; ============================================================
;; find-percent-params
;; ============================================================

(deftest find-percent-params-bare
  (is (= #{:bare} (forms/find-percent-params '%))))

(deftest find-percent-params-numbered
  (is (= #{1 2} (forms/find-percent-params '(+ %1 %2)))))

(deftest find-percent-params-rest
  (is (= #{:rest} (forms/find-percent-params '%&))))

(deftest find-percent-params-mixed
  (is (= #{:bare :rest} (forms/find-percent-params '(apply str % %&)))))

(deftest find-percent-params-in-vector
  (is (= #{1 2} (forms/find-percent-params '[%1 %2]))))

(deftest find-percent-params-in-map
  (is (= #{1 2} (forms/find-percent-params '{%1 %2}))))

(deftest find-percent-params-in-set
  (is (= #{1} (forms/find-percent-params '#{%1}))))

(deftest find-percent-params-nested-containers
  (is (= #{1 2 3} (forms/find-percent-params '[[%1] {%2 :a} #{%3}]))))

(deftest find-percent-params-skips-nested-fn
  (testing "nested (fn ...) body is not walked"
    (is (= #{1} (forms/find-percent-params '(+ %1 (fn [x] %2)))))))

;; Scar tissue (review B7): the -deep variant powered the eval path's former
;; form-level #() lowering, where a nested (fn …) is a user fn whose % belongs
;; to the enclosing #().
(deftest find-percent-params-deep-walks-nested-fn
  (testing "deep walker collects % inside a nested (fn ...) — Clojure #() scoping"
    (is (= #{1 2} (forms/find-percent-params-deep '(+ %1 (fn [x] %2))))))
  (testing "contrast: the skipping walker stops at the nested fn"
    (is (= #{1} (forms/find-percent-params '(+ %1 (fn [x] %2)))))))

(deftest find-percent-params-empty
  (is (= #{} (forms/find-percent-params '(+ 1 2)))))

;; ============================================================
;; normalize-bare-percent
;; ============================================================

(deftest normalize-bare-percent-simple
  (is (= '%1 (forms/normalize-bare-percent '%))))

(deftest normalize-bare-percent-in-list
  (is (= '(+ %1 1) (forms/normalize-bare-percent '(+ % 1)))))

(deftest normalize-bare-percent-rest-unchanged
  (is (= '%& (forms/normalize-bare-percent '%&))))

(deftest normalize-bare-percent-numbered-unchanged
  (is (= '%2 (forms/normalize-bare-percent '%2))))

(deftest normalize-bare-percent-nested-containers
  (is (= '[%1 {%1 :a}] (forms/normalize-bare-percent '[% {% :a}]))))

(deftest normalize-bare-percent-skips-nested-fn
  (testing "nested (fn ...) body is not walked — bare % inside fn is untouched"
    (is (= '(+ %1 (fn [x] %))
           (forms/normalize-bare-percent '(+ % (fn [x] %)))))))

(deftest normalize-bare-percent-deep-walks-nested-fn
  (testing "deep variant normalizes % inside a nested (fn ...)"
    (is (= '(+ %1 (fn [x] %1))
           (forms/normalize-bare-percent-deep '(+ % (fn [x] %)))))))

;; ============================================================
;; Scar tissue — F4: record sentinels must survive the anon-fn walker.
;;
;; CljAutoKeyword, CljDeferredMap and the ClojureScript CljReaderConditional
;; polyfill are defrecords, so `map?` is true for all three. The walker's
;; generic `(map? form)` rebuild turned each of them into a plain map, and
;; every later consumer (the printer, stages/walk-rc, the expander) keys off
;; the record TYPE — so the marker was gone. These assert identity of type,
;; not just of value: `=` between a record and a plain map with the same
;; entries is TRUE, which is exactly why the bug survived the suite.
;; ============================================================

(deftest walker-preserves-deferred-auto-keyword
  (testing "F4: ::x inside an #() body stays a CljAutoKeyword record"
    (let [ak (forms/deferred-auto-keyword "::x")
          out (forms/normalize-bare-percent (list 'assoc '% ak 1))
          sentinel (nth out 2)]
      (is (forms/deferred-auto-keyword? sentinel)
          "rebuilt as a plain map — the marker is destroyed")
      (is (= "::x" (forms/deferred-auto-keyword-raw sentinel)))
      (is (= '%1 (second out)) "the surrounding walk still renames bare %"))))

(deftest walker-preserves-deferred-map
  (testing "F4: a CljDeferredMap keeps its type and walks its :items"
    (let [dm (forms/->CljDeferredMap ['%] "ns")
          out (forms/normalize-bare-percent (list 'do dm))
          sentinel (second out)]
      (is (forms/deferred-map? sentinel)
          "rebuilt as a plain map — the #?@ splice would never materialize")
      (is (= ['%1] (:items sentinel)) "the interior is walked, not skipped")
      (is (= "ns" (:qual-ns sentinel)) "the namespace prefix survives"))))

(deftest walker-recurses-into-reader-conditionals
  (testing "F4: #? is a container, not a leaf — % in ANY branch is collected"
    (let [rc (forms/make-reader-conditional (list :clj '% :cljs '%2) false)
          body (list 'inc rc)]
      (is (= #{:bare 2} (forms/find-percent-params body))
          "a reader conditional was treated as a leaf, so arity came out 0")
      (let [out (forms/normalize-bare-percent body)
            walked (second out)]
        (is (forms/clj-reader-conditional? walked)
            "the reader conditional must be rebuilt as a reader conditional")
        (is (= (list :clj '%1 :cljs '%2) (forms/rc-form walked)))
        (is (false? (forms/rc-splicing? walked))))))
  (testing "F4: #?@ keeps its splicing flag through the walker"
    (let [rc (forms/make-reader-conditional (list :clj ['%]) true)
          walked (second (forms/normalize-bare-percent (list 'do rc)))]
      (is (forms/clj-reader-conditional? walked))
      (is (true? (forms/rc-splicing? walked))))))

;; ============================================================
;; Scar tissue — F21: the % → %1 rename dropped the symbol's metadata, so
;; `#(.length ^String %)` reflected while the `%1` spelling did not. Testing
;; `%1` is what made the original refutation look right — the rename only
;; ever fires on BARE %.
;; ============================================================

(deftest normalize-bare-percent-preserves-metadata
  (testing "F21: ^String % keeps its tag through the rename"
    (let [out (forms/normalize-bare-percent (with-meta '% {:tag 'String}))]
      (is (= '%1 out))
      (is (= {:tag 'String} (meta out))
          "(symbol \"%1\") carries no metadata — the type hint was dropped")))
  (testing "F21: the deep variant had the same bug and takes the same fix"
    (let [out (forms/normalize-bare-percent-deep (with-meta '% {:tag 'String}))]
      (is (= '%1 out))
      (is (= {:tag 'String} (meta out)))))
  (testing "F21: a bare % with no metadata still renames cleanly"
    (let [out (forms/normalize-bare-percent '%)]
      (is (= '%1 out))
      (is (nil? (meta out)))))
  (testing "F21: metadata deeper inside a body survives too"
    (let [out (forms/normalize-bare-percent (list '.length (with-meta '% {:tag 'String})))]
      (is (= {:tag 'String} (meta (second out)))))))

;; ============================================================
;; The two spellings of an unquote (sq-unquote? / sq-unquote-splicing? /
;; sq-unquote-target)
;;
;; Clojure's reader lowers `~x` to the LIST `(clojure.core/unquote x)` and
;; `LispReader/isUnquote` tests exactly that shape. meme's reader lowers it
;; to a `CljUnquote` record so the printer can put the `~` back. Both are the
;; same form, so syntax-quote expansion must accept either — and the printer
;; must NOT, which is why `unquote?` above stays the record test.
;; ============================================================

(deftest sq-unquote-accepts-both-spellings
  (testing "the record spelling"
    (is (forms/sq-unquote? (forms/->CljUnquote 'f)))
    (is (forms/sq-unquote-splicing? (forms/->CljUnquoteSplicing 'f)))
    (is (= 'f (forms/sq-unquote-target (forms/->CljUnquote 'f)))))
  (testing "Clojure's own list spelling"
    (is (forms/sq-unquote? '(clojure.core/unquote f)))
    (is (forms/sq-unquote-splicing? '(clojure.core/unquote-splicing f)))
    (is (= 'f (forms/sq-unquote-target '(clojure.core/unquote f))))
    (is (= 'f (forms/sq-unquote-target '(clojure.core/unquote-splicing f)))))
  (testing "length is NOT checked, matching LispReader/isUnquote"
    ;; Measured against the oracle: `(clojure.core/unquote f g) reads as f.
    (is (forms/sq-unquote? '(clojure.core/unquote f g)))
    (is (= 'f (forms/sq-unquote-target '(clojure.core/unquote f g)))))
  (testing "an unqualified `unquote` head is not an unquote"
    ;; Measured: `(unquote f) is an ordinary list in Clojure.
    (is (not (forms/sq-unquote? '(unquote f))))
    (is (not (forms/sq-unquote-splicing? '(unquote-splicing f)))))
  (testing "ordinary values are not unquotes"
    (doseq [x ['f :k 1 "s" nil true [] {} #{} '() '(f x)]]
      (is (not (forms/sq-unquote? x)) (pr-str x))
      (is (not (forms/sq-unquote-splicing? x)) (pr-str x))))
  (testing "the two spellings do not cross"
    (is (not (forms/sq-unquote? '(clojure.core/unquote-splicing f))))
    (is (not (forms/sq-unquote-splicing? '(clojure.core/unquote f))))
    (is (not (forms/sq-unquote? (forms/->CljUnquoteSplicing 'f))))))

(deftest unquote-stays-the-record-test-for-printers
  ;; The printers decide whether to emit `~` from `unquote?`. Broadening it
  ;; would make a literal `(clojure.core/unquote f)` print as `~f`, which
  ;; Clojure's own printer does not do — and in call-head position that is
  ;; the F3 corruption all over again.
  (is (forms/unquote? (forms/->CljUnquote 'f)))
  (is (not (forms/unquote? '(clojure.core/unquote f))))
  (is (forms/unquote-splicing? (forms/->CljUnquoteSplicing 'f)))
  (is (not (forms/unquote-splicing? '(clojure.core/unquote-splicing f)))))

;; ---------------------------------------------------------------------------
;; Scar tissue (2026-09-17 review, F13): a qualified symbol is never a `%`
;; parameter marker.
;;
;; All three sites tested `(name sym)` and ignored the namespace, so
;; `#(identity user/%)` grew a parameter it must not have (Clojure reads it as
;; a zero-argument function referring to the var `user/%`) and `#(user/%foo)`
;; was REJECTED as an invalid `%` param although Clojure accepts it.
;;
;; The three move together. Guarding only `percent-param-type` converts the
;; arity bug into a new false rejection, because `invalid-percent-symbol?` is
;; independently namespace-blind. And guarding both predicates still leaves
;; `rename-bare-percent` rewriting `user/%` to `%1` — the site that rewrites
;; rather than classifies, and the reason the eval path kept diverging from
;; the tooling path after the review's two-predicate fix. The AST twin
;; (ast.lower/normalize-bare-percent-ast) has always carried the guard.
;; ---------------------------------------------------------------------------

(deftest percent-param-type-ignores-qualified-symbols
  (testing "unqualified markers still classify"
    (is (= :bare (forms/percent-param-type '%)))
    (is (= :rest (forms/percent-param-type '%&)))
    (is (= 1 (forms/percent-param-type '%1))))
  (testing "the same spellings, qualified, are ordinary symbols"
    (is (nil? (forms/percent-param-type 'user/%)))
    (is (nil? (forms/percent-param-type 'user/%&)))
    (is (nil? (forms/percent-param-type 'a/%1)))
    (is (nil? (forms/percent-param-type 'some.long.ns/%20)))))

(deftest invalid-percent-symbol-ignores-qualified-symbols
  (testing "unqualified near-misses are still rejected"
    (is (forms/invalid-percent-symbol? '%foo))
    (is (forms/invalid-percent-symbol? '%-1))
    (is (forms/invalid-percent-symbol? '%1a))
    (is (forms/invalid-percent-symbol? '%01)))
  (testing "qualified ones are not %-params at all, so not invalid ones either"
    (is (not (forms/invalid-percent-symbol? 'user/%foo)))
    (is (not (forms/invalid-percent-symbol? 'a/%-1)))
    (is (not (forms/invalid-percent-symbol? 'a/%1a)))
    (is (not (forms/invalid-percent-symbol? 'a/%01))))
  (testing "and a plain symbol is neither"
    (is (not (forms/invalid-percent-symbol? 'x)))
    (is (not (forms/invalid-percent-symbol? 'a/x)))))

(deftest normalize-bare-percent-ignores-qualified-symbols
  (testing "a bare % is still renamed"
    (is (= '(inc %1) (forms/normalize-bare-percent '(inc %))))
    (is (= '(inc %1) (forms/normalize-bare-percent-deep '(inc %)))))
  (testing "a qualified % is left alone — this is the site the predicates miss"
    (is (= '(identity user/%) (forms/normalize-bare-percent '(identity user/%))))
    (is (= '(identity user/%) (forms/normalize-bare-percent-deep '(identity user/%)))))
  (testing "both in one body: only the bare one moves"
    (is (= '(list %1 user/%) (forms/normalize-bare-percent '(list % user/%)))))
  (testing "metadata still rides across the rename"
    (let [out (forms/normalize-bare-percent (list 'f (with-meta '% {:tag 'String})))]
      (is (= '(f %1) out))
      (is (= 'String (:tag (meta (second out))))))))

(deftest find-percent-params-ignores-qualified-symbols
  (is (= #{} (forms/find-percent-params '(identity user/%))))
  (is (= #{} (forms/find-percent-params '(a/%1))))
  (is (= #{} (forms/find-percent-params '(a/%&))))
  (is (= #{:bare} (forms/find-percent-params '(list % user/%))))
  (is (= #{1} (forms/find-percent-params '(user/%1 %1)))))
