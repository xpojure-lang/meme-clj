# meme-clj — Review Remediation Plan

> Generated from the in-depth multi-agent review (2026-05-30). Addresses all
> **31 confirmed findings** plus documentation/CLI-surface drift and the
> cross-platform CI blind spot, organized into **13 work batches**. Every bug
> follows the **reproduce → add test(s) → fix** discipline; every fix carries a
> scar-tissue regression test placed per the repo's test-placement conventions.

## Status at plan time

- **Baseline is green:** JVM `clojure -X:test` = 1261 tests / 3507 assertions, 0 failures; Babashka `bb test-meme` = all `.m1clj` examples + 12/12 emit fixtures pass.
- **Overall health: strong.** No architectural rot; findings are leaf-level correctness bugs concentrated in a few repeating root-cause patterns.

## How findings were produced & vetted

Subsystem finders → each finding adversarially verified by 3 perspective-diverse skeptics (kept only on ≥2/3 confirming) → 34 raw, **31 confirmed**, 3 rejected. The four highest-impact bugs (alias expansion, duplicate-key swallowing, `format` preamble loss, m2clj quoted-vector) were additionally re-verified by hand against source. Each batch below was then re-grounded against the *current* code (line numbers re-confirmed) and the relevant test files.

## The dominant pattern: twin-path divergence

Wherever a behavior is implemented twice — eval/forms path vs lossless AST path, literal-collection path vs reader-conditional-materialization path, AST-printer path vs plain-form-printer path — the copies have silently drifted, and the equivalence test only protects one pair. Batches **B5, B6, B7** each close a twin-path divergence and extend `equivalence_test.cljc` so the twins cannot re-drift.

## Execution sequence

Batches are mostly independent. Recommended ordering by impact, then risk:

| Phase | Batches | Why this order |
|-------|---------|----------------|
| **1 — Headline correctness** (small, high-impact, independent) | **B1** alias expansion · **B2** duplicate-key family · **B3** `format` preamble · **B4** m2clj quoted-vector | Highest real-world impact; each is a small, isolated fix with no cross-batch dependency. |
| **2 — Twin-path / transparency** (medium) | **B5** metadata-chain · **B6** namespaced-map symbol keys · **B7** anon-fn `%` | Close the twin-path divergences and extend the equivalence test. |
| **3 — Leaf, formatter, CLI** (isolated) | **B8** Clojure-fidelity leaf fixes · **B9** formatter columnar layout · **B10** CLI/REPL misc · **B11** render O(n²) | Localized; can be parallelized across contributors. B9 fixes are applied **separately per guest** (sovereignty). |
| **4 — Infra & docs** (last) | **B12** cross-platform CI · **B13** documentation | B12 adds the CI gates that lock in the behavioral fixes, so it lands **after** the batches that touch `resolve.cljc`/guest printers/cst-reader. B13 is doc-only and should reflect whatever the code batches shipped. |

## Considered and intentionally NOT actioned (rejected findings)

These were surfaced by finders but filtered out by adversarial verification; recorded here for traceability:

1. **"Anon-fn `%` skips nested `(fn …)` bodies" as a standalone bug** (1/3) — `find-percent-params`'s skip is intentional *in isolation* and is pinned by `forms_test/find-percent-params-skips-nested-fn`. The *real* defect is the twin-path divergence at the lowering layer, which **is** addressed in **B7** without changing `find-percent-params` semantics. No separate action.
2. **"Dead `..` guard in `load-edn`"** (`registry.clj:179-183`, 1/3) — `resolve-edn`/`resolve-value` already reject any `..`-bearing command string upstream, so the block is redundant defensive code. Optional micro-cleanup only; **no action required**.
3. **"Shebang stripping shifts error line numbers"** (`stages.cljc:327-355`, **0/3**) — refuted: runtime error paths operate on the preamble-stripped source consistently, so positions are internally correct. **No action.** (Unrelated to **B3**, which only concerns `format` round-tripping output to disk.)

---

# Per-batch detail

## B1 - Syntax-quote namespace-alias expansion

**Effort:** small · **Items:** 2

**Root cause:** `meme.tools.clj.run/default-resolve-symbol` (the shared Clojure-surface syntax-quote symbol resolver, src/meme/tools/clj/run.clj lines 32-90) handles a namespace-qualified symbol (`ns/name`) only via a CLASS check: it calls `(ns-resolve *ns* (symbol ns-str))` and, if that yields a class, rewrites the ns component to the fully-qualified class name (static-call / Class/member case). It NEVER consults `(ns-aliases *ns*)`. So inside a syntax-quote, after `(require '[clojure.string :as str])`, `` `str/join `` expands to `(quote str/join)` instead of Clojure's `SyntaxQuoteReader` output `(quote clojure.string/join)`. Confirmed at the unit level (`(default-resolve-symbol 'str/join)` => `str/join`, Clojure `(read-string "`str/join")` => `(quote clojure.string/join)`) and through the full eval pipeline (`(run/run-string "`str/join")` => `str/join` vs Clojure `(eval (read-string "`str/join"))` => `clojure.string/join`). Two extra facts pinned down by reading Clojure's `LispReader$SyntaxQuoteReader.resolveSymbol` behavior empirically: (1) the alias rewrite happens on the NAMESPACE COMPONENT regardless of whether the var exists in the target ns — `` `str/nonexistent `` => `clojure.string/nonexistent`; (2) when a name is BOTH a class and an alias (e.g. alias `Integer` -> `clojure.string`), the CLASS wins — `` `Integer/blank? `` => `java.lang.Integer/blank?`. So the correct order is: class-of-ns-component first, then alias, then passthrough. The current code already puts the class check first, so the fix is purely additive: insert an `ns-aliases` lookup in the fallthrough position. This is a single toolkit-level resolver (not per-guest): m1clj-lang.run and m2clj-lang.run both just `(def default-resolve-symbol clj-run/default-resolve-symbol)`, and the REPL harness (meme.tools.clj.repl/start) wires the same fn — so one fix corrects every guest's run-string, run-file, and REPL paths. No sovereignty/dedup concern. Note: the REPL's separate `::kw` resolver (`default-resolve-keyword`, repl.clj lines 31-43) already consults `ns-aliases` for keywords; this fix brings the symbol resolver to parity.

**Shared fix:** Single root cause, single one-function fix in src/meme/tools/clj/run.clj. Because m1clj-lang.run and m2clj-lang.run re-export the shared `default-resolve-symbol` by reference and the REPL harness wires the same fn, fixing the one function in meme.tools.clj.run repairs the alias behavior across run-string, run-file, and REPL for all three guests (m1clj, m2clj, and the clj-lang surface) at once. This is toolkit-tier (`meme.tools.clj.*`), NOT guest-owned, so there is no sovereignty conflict and no per-guest duplication of the fix. The primary scar-tissue test goes in m1clj-lang/test/m1clj_lang/run_test.clj (extending the existing `run-string-syntax-quote-resolves-symbols` deftest, which already covers the fully-qualified / special-form / class / gensym cases). The optional differential-parity hardening test (item 2) is a separate, broader test and can go in the same file as a new deftest.

**Dependencies:** Independent of other batches. The fix touches only `default-resolve-symbol` in src/meme/tools/clj/run.clj; it does not alter the expander, cst-reader, parser, or any guest grammar/printer. No ordering constraint relative to other batches. The differential-parity hardening test (item 2) should land in the same commit as item 1 (it exercises the fixed function). Note for sequencing: if any other batch also adds tests to m1clj-lang/test/m1clj_lang/run_test.clj, expect a trivial merge in that file only.

### default-resolve-symbol ignores ns-aliases: `str/join inside syntax-quote expands to (quote str/join) instead of (quote clojure.string/join)  — **HIGH**

- **Location:** src/meme/tools/clj/run.clj, fn default-resolve-symbol, the `ns-str` cond branch at lines 64-70 (the `if-let [resolved (try (ns-resolve *ns* (symbol ns-str)) ...)]` block). Confirmed current at HEAD (working tree clean).
- **Reproduce** (unit-repl):
```clojure
(require '[clojure.string :as str])
;; unit-level:
(require '[meme.tools.clj.run :as clj-run])
(clj-run/default-resolve-symbol 'str/join)
;; full pipeline:
(require '[m1clj-lang.run :as run])
(run/run-string "`str/join")
;; Clojure reference (target behavior):
(read-string "`str/join")            ;=> (quote clojure.string/join)
(eval (read-string "`str/join"))     ;=> clojure.string/join
```
  - **Expected:** default-resolve-symbol returns clojure.string/join; run-string returns the symbol clojure.string/join (matching Clojure's SyntaxQuoteReader). Also: `str/nonexistent => clojure.string/nonexistent (alias rewrite happens on the ns component even when the var does not exist); `str/foo# => clojure.string/foo# (qualified gensym preserves the bare name but resolves the alias).
  - **Actual:** default-resolve-symbol returns str/join unchanged; run-string returns str/join. The alias clojure.string is never consulted, so any macro that emits an aliased var inside a backtick breaks when expanded in a namespace that uses (or lacks) that alias.

- **Tests:**
  - `m1clj-lang/test/m1clj_lang/run_test.clj` → **run-string-syntax-quote-resolves-symbols (extend the existing deftest at lines 138-157 by adding new testing blocks; do NOT add a new top-level deftest with the same name)**
    - Assert: Add to the existing deftest body. The ns under test does NOT alias clojure.string, so set up the alias locally inside a (binding [*ns* *ns*] ...) so eval sees it. Concrete blocks:
(testing "ns-aliased symbol resolves to full ns (matches SyntaxQuoteReader)"
  (let [r (binding [*ns* *ns*]
            (eval `(do (require '[clojure.string :as ~'strx]) nil))
            (run/run-string "`strx/join"))]
    (is (= 'clojure.string/join r))))
Simpler/robust alternative that avoids require side-effects on the test ns: drive default-resolve-symbol directly with a controlled *ns*. Add a sibling deftest `default-resolve-symbol-consults-ns-aliases` that does:
(deftest default-resolve-symbol-consults-ns-aliases
  (let [tmp (create-ns 'm1clj.run-test.alias-fixture)]
    (binding [*ns* tmp]
      (require '[clojure.string :as str])
      (is (= 'clojure.string/join (clj-run/default-resolve-symbol 'str/join)))
      (is (= 'clojure.string/nonexistent (clj-run/default-resolve-symbol 'str/nonexistent)) "alias rewrite is on the ns component, independent of whether the var exists")
      (is (= 'clojure.string/foo# (clj-run/default-resolve-symbol 'str/foo#)) "qualified gensym keeps bare name, resolves alias")
      (is (= 'clojure.string/join (clj-run/default-resolve-symbol 'clojure.string/join)) "fully-qualified ns passes through unchanged")
      (is (= 'java.lang.String/valueOf (clj-run/default-resolve-symbol 'String/valueOf)) "Class/member static call still rewrites ns to class name"))))
Require clj-run via [meme.tools.clj.run :as clj-run] in the ns form (or use [m1clj-lang.run :as run] which re-exports run/default-resolve-symbol). Add a finally (remove-ns 'm1clj.run-test.alias-fixture) for hygiene.
    - Gating: None — run_test.clj is a .clj file (JVM/Babashka only); ns-aliases / create-ns / require are available on both. No #?(:clj/:cljs) gating needed because the file is .clj, not .cljc. (If the test were ever moved to a .cljc location it would need :clj gating, since ns-aliases/create-ns are not meaningful under self-hosted CLJS — but it should stay in run_test.clj.)

- **Fix:** `src/meme/tools/clj/run.clj` — fn default-resolve-symbol, the `ns-str` cond branch, lines 64-70

  Replace the current `ns-str` branch so it consults ns-aliases after the class check fails. Preserve order: class-of-ns first (static call), then alias, then passthrough. Concretely change:
  
        ns-str
        (if-let [resolved (try (ns-resolve *ns* (symbol ns-str))
                               (catch Exception _ nil))]
          (if (class? resolved)
            (symbol (.getName ^Class resolved) n)
            sym)
          sym)
  
  to:
  
        ns-str
        (let [ns-sym (symbol ns-str)
              resolved (try (ns-resolve *ns* ns-sym)
                            (catch Exception _ nil))]
          (cond
            ;; Class/member static call — rewrite ns to fully-qualified class.
            (class? resolved)
            (symbol (.getName ^Class resolved) n)
            ;; Namespace alias — rewrite ns component to the aliased ns's
            ;; full name (matches SyntaxQuoteReader.resolveSymbol / namespaceFor).
            ;; Applies whether or not `n` names a var in the target ns.
            :else
            (if-let [alias-ns (get (ns-aliases *ns*) ns-sym)]
              (symbol (name (ns-name alias-ns)) n)
              sym)))
  
  Update the branch's leading comment (lines 61-63) to mention the alias case as well. Keep the class check strictly first so a name that is both a class and an alias resolves to the class (empirically verified against Clojure). No other branch changes; the `.method`, ctor, special-form, and unqualified branches are unaffected.

---

### Optional hardening: resolve-symbol differential parity vs clojure.core read-string (fully-qualified, referred vars, special forms, aliases inside backtick)  — **LOW**

- **Location:** Coverage gap, not a code defect. The existing run_test.clj `run-string-syntax-quote-resolves-symbols` covers `map (core var), `if/`do (special forms), `clojure.string/join (already-qualified), `.toString (interop), `String (class), `x# (gensym), and unresolved-symbol qualification — but nothing asserts parity against clojure.core/read-string programmatically, and no alias case existed (that gap is exactly item 1).
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.run :as run])
(doseq [s ["`map" "`if" "`do" "`inc" "`clojure.string/join" "`String" "`nonexistent-sym"]]
  (println s '=> (run/run-string s) '| 'clj '=> (eval (read-string s))))
```
  - **Expected:** For each non-gensym, non-aliased input, (run/run-string s) equals (eval (read-string s)) — e.g. `map => clojure.core/map on both, `if => if on both, `String => java.lang.String on both, `nonexistent-sym => <this-ns>/nonexistent-sym on both.
  - **Actual:** Today these happen to match for the listed cases (the broken case is the alias case, fixed in item 1). This item just pins the parity down so a future regression in resolve-symbol ordering is caught.

- **Tests:**
  - `m1clj-lang/test/m1clj_lang/run_test.clj` → **resolve-symbol-matches-read-string (new deftest)**
    - Assert: A small differential table comparing default-resolve-symbol (driven directly, to avoid eval-side gensym non-determinism) against (read-string (str "`" tok)) unwrapped of its leading quote. Use a fixture ns with a known alias so the alias case is included:
(deftest resolve-symbol-matches-read-string
  (let [tmp (create-ns 'm1clj.run-test.parity-fixture)]
    (try
      (binding [*ns* tmp]
        (require '[clojure.string :as str])
        (refer-clojure)
        (doseq [tok '[map if do quote let* fn* recur clojure.string/join str/join str/blank? String String/valueOf .toString nonexistent-sym]]
          (let [clj-form (binding [*ns* tmp] (read-string (str "`" tok)))
                clj-sym  (if (and (seq? clj-form) (= 'quote (first clj-form))) (second clj-form) clj-form)
                ours     (clj-run/default-resolve-symbol tok)]
            (is (= clj-sym ours) (str "resolve parity for `" tok)))))
      (finally (remove-ns 'm1clj.run-test.parity-fixture)))))
Exclude auto-gensym tokens (foo#) from this table since their suffixes are non-deterministic; gensym is already covered by the existing test. Keep the token list focused on: core vars, special forms (must stay unqualified), fully-qualified syms (passthrough), aliased syms (item-1 fix), classes, Class/member static, interop .method, and unresolved (current-ns qualification).
    - Gating: None — .clj file, JVM/Babashka only. read-string, create-ns, ns-aliases, refer-clojure all available. No reader-conditional gating. Do NOT generalize this to a .cljc location, because clojure.core/read-string + ns-aliases parity is JVM/bb-specific and would be meaningless / unavailable under self-hosted CLJS.

- **Fix:** `src/meme/tools/clj/run.clj` — No production change for this item beyond item 1's fix.

  This item is test-only hardening; it depends on item 1's fix landing first (the alias tokens str/join and str/blank? will only pass once default-resolve-symbol consults ns-aliases). No additional source edit. Optionally, if desired later, this differential could be promoted into a property-based test alongside the vendor cross-check parity gate, but the focused table above is sufficient and avoids dragging test.check into run_test.clj.

---

## B2 — Duplicate-key swallowing in reader-conditional materialization

**Effort:** small · **Items:** 3

**Root cause:** `walk-rc` in src/meme/tools/clj/stages.cljc materializes #?/#?@ branches and then rebuilds maps/sets WITHOUT any duplicate-key detection, diverging from both Clojure (`read-string {:read-cond :allow}` throws "Duplicate key: ...") and from the literal cst-reader paths (which run `first-duplicate` over keys/elements before building). Three collinear branches share this defect: (1) the deferred-map branch (lines 213-233) builds with `(apply array-map kvs)` — and the comment at lines 231-232 FALSELY claims "apply array-map throws Duplicate key on collisions"; it does not (PersistentArrayMap does last-write-wins). (2) the map? branch (lines 242-249) does `(apply array-map walked)` — same false assumption; reached when a NON-splicing #? sits in a key position so cst-reader built a real array-map at read time with an unmaterialized CljReaderConditional key that only collides after materialization. (3) the set? branch (lines 251-256) does `(set walked)` — silent dedup. Confirmed empirically against the JVM: `{:a 1 #?@(:clj [:a 2])}` → `{:a 2}` (oracle throws), `{:a 1 #?(:clj :a :cljs :b) 2}` → `{:a 2}` (oracle throws), `#{1 #?@(:clj [1 2])}` → `#{1 2}` (oracle throws). Additionally verified that cross-notation dups must use canonical-key unwrapping: `{0xFF 1 #?@(:clj [255 2])}` leaves the key as CljRaw{:value 255} distinct from plain 255 under `=`, so a parity-correct check MUST unwrap CljRaw before comparing — exactly what cst-reader's `first-duplicate`/`canonical-key` already do. The existing dup-key scar tests (reader_test/duplicate-keys-rejected ~L80, duplicate-map-key-across-notations ~L1220, namespaced-map-duplicate-keys ~L1255) all use the TOOLING path (lang/m1clj->forms) which never runs step-evaluate-reader-conditionals, so the eval-path regression is entirely uncovered. stages.cljc is shared toolkit code (meme.tools.clj.*) used by all three guests via the same step-evaluate-reader-conditionals; one fix here corrects m1clj/m2clj/clj-lang at once — toolkit-level sharing, not cross-guest dedup.

**Shared fix:** All three items share one root cause and one enabling change. STEP 0 (enabling, do once): in src/meme/tools/clj/cst_reader.cljc, promote `first-duplicate` (and its dependency `canonical-key`) from private (`defn-`) to public (`defn`) so stages.cljc can reuse them. Both live in meme.tools.clj.* (toolkit tier) — exposing them to a sibling toolkit ns is allowed and is NOT cross-guest dedup. cst_reader is already required by stages as `cst-reader` (stages.cljc line 28). Then call `(cst-reader/first-duplicate <coll>)` from each of the three branches; on a non-nil result, throw via `(errors/meme-error (str "Duplicate key: " (pr-str dup)) (select-keys (meta form) [:line :col]))` — identical message/loc shape to cst-reader's literal-path calls (cst_reader lines 243-244, 250-251, 375-376) and to the node-loc used elsewhere in walk-rc (`(select-keys (meta form) [:line :col])`). Using first-duplicate (not relying on array-map/set) is REQUIRED for cross-notation parity (CljRaw 0xFF vs 255), since CljRaw survives walk-rc (it is a leaf at stages line 206) and would otherwise read as a distinct key. The three branch edits are independent of each other but all depend on STEP 0. Reuse the existing `eval-rc-forms` helper at reader_test.cljc line 530 for all new deftests. NOTE: `eval-rc-forms` does not pass `:platform`, so it materializes for the compile-time platform; gate every snippet's #?/#?@ on the current platform with #?(:clj ".." :cljs "..") exactly as the surrounding splice tests do (e.g. lines 539-548, 570-571).

**Dependencies:** Self-contained within stages.cljc + a one-line visibility change in cst_reader.cljc; no ordering dependency on other batches. If another batch (e.g. B-resolve/REPL) also edits cst_reader.cljc, coordinate only to avoid textual merge conflicts on the helper region (cst_reader lines 39-52) — no logical coupling. The three items in THIS batch must all be landed together (single PR) because they share the STEP-0 visibility change; landing one branch without STEP 0 is impossible (no callable helper) and landing STEP 0 without all three branches leaves two known-bad branches.

**Sequencing:** Do STEP 0 (expose first-duplicate/canonical-key in cst_reader.cljc) first, then edit the three walk-rc branches, then add the three deftests. Run `clojure -X:test` (JVM) and `bb test-cljs` (the new tests are platform-gated .cljc so they exercise both). The .m1clj example tier (bb test-meme) does not cover this path.

### deferred-map branch: #?@ splice into a map silently last-write-wins on duplicate keys (false 'array-map throws' comment)  — **HIGH**

- **Location:** src/meme/tools/clj/stages.cljc lines 213-233 (deferred-map branch). False comment at lines 231-232. Helper to reuse: meme.tools.clj.cst-reader/first-duplicate + canonical-key (cst_reader.cljc lines 39-52, currently private).
- **Reproduce** (unit-repl):
```clojure
(:forms (-> {:source "{:a 1 #?@(:clj [:a 2])}" :opts {:grammar m1clj-lang.grammar/grammar :platform :clj}} meme.tools.clj.stages/step-parse meme.tools.clj.stages/step-read meme.tools.clj.stages/step-evaluate-reader-conditionals))  ;; cross-notation variant: "{0xFF 1 #?@(:clj [255 2])}"
```
  - **Expected:** throws meme-error "Duplicate key: :a" (matches (read-string {:read-cond :allow} "{:a 1 #?@(:clj [:a 2])}") which throws "Duplicate key: :a"); cross-notation variant throws "Duplicate key: 255"
  - **Actual:** returns [{:a 2}] (silent last-write-wins); cross-notation variant returns [{#CljRaw{:value 255 :raw "0xFF"} 1, 255 2}] (silently keeps both)

- **Tests:**
  - `test/meme/regression/reader_test.cljc` → **splice-reader-conditional-dup-keys-rejected-eval-path**
    - Assert: Reuse eval-rc-forms (defined at reader_test.cljc line 530; ensure deftest is placed AFTER that defn — e.g. immediately after splice-reader-conditional-in-namespaced-map at ~line 601). testing block 1: (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key" (eval-rc-forms #?(:clj "{:a 1 #?@(:clj [:a 2])}" :cljs "{:a 1 #?@(:cljs [:a 2])}")))). testing block 2 (cross-notation, JVM only — hex unsupported on CLJS, mirror duplicate-map-key-hex-vs-decimal at L1226): wrap in #?(:clj (deftest ...)) OR add a JVM-only testing guarded by #?(:clj ...): (is (thrown-with-msg? Exception #"Duplicate key" (eval-rc-forms "{0xFF 1 #?@(:clj [255 2])}"))). testing block 3 (negative control, distinct keys still build): (is (= [{:a 1 :b 2}] (eval-rc-forms #?(:clj "{:a 1 #?@(:clj [:b 2])}" :cljs "{:a 1 #?@(:cljs [:b 2])}")))). Also add a namespaced-map deferred dup case in this or a sibling deftest: (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key" (eval-rc-forms #?(:clj "#:foo{:a 1 #?@(:clj [:a 2])}" :cljs "#:foo{:a 1 #?@(:cljs [:a 2])}")))) — confirms dup-check runs on qualified keys (qual-ns applied at stages lines 219-230 before the check).
    - Gating: deftest itself is unguarded .cljc; gate each snippet with #?(:clj "..." :cljs "...") so the named platform branch matches the compile-time platform (eval-rc-forms does not pass :platform). The hex/decimal cross-notation testing block must be JVM-only via #?(:clj ...) (hex literals unsupported on CLJS — see duplicate-map-key-hex-vs-decimal precedent at reader_test L1226-1236).

- **Fix:** `src/meme/tools/clj/stages.cljc` — deferred-map branch, the `let [kvs ...]` body at lines 219-233

  After computing `kvs` and before building the map: extract keys `(take-nth 2 kvs)` and run `(when-let [dup (cst-reader/first-duplicate (take-nth 2 kvs))] (errors/meme-error (str "Duplicate key: " (pr-str dup)) (select-keys (meta form) [:line :col])))`. Also handle the splice-completed odd-but-also-dup interaction order to match cst-reader: keep the existing odd-count check at lines 216-218 first, then the dup-key check, then build. Replace the FALSE comment at lines 231-232 ('apply array-map throws Duplicate key') with an accurate note that the dup check above guarantees no collision, then keep `(apply array-map kvs)`. Requires STEP 0 (first-duplicate made public in cst_reader.cljc).

---

### map? branch: non-splicing #? in key position silently last-write-wins after materialization  — **HIGH**

- **Location:** src/meme/tools/clj/stages.cljc lines 242-249 (map? branch). Reached when cst-reader built a real array-map at read time (non-splicing #?, so :map branch at cst_reader.cljc lines 230-245 did NOT defer) carrying an unmaterialized CljReaderConditional key that collides only after walk-rc materializes it.
- **Reproduce** (unit-repl):
```clojure
(:forms (-> {:source "{:a 1 #?(:clj :a :cljs :b) 2}" :opts {:grammar m1clj-lang.grammar/grammar :platform :clj}} meme.tools.clj.stages/step-parse meme.tools.clj.stages/step-read meme.tools.clj.stages/step-evaluate-reader-conditionals))
```
  - **Expected:** throws meme-error "Duplicate key: :a" (matches (read-string {:read-cond :allow} "{:a 1 #?(:clj :a :cljs :b) 2}") → throws "Duplicate key: :a")
  - **Actual:** returns [{:a 2}] (the materialized #? key :a collides with the literal :a, silently last-write-wins)

- **Tests:**
  - `test/meme/regression/reader_test.cljc` → **reader-cond-key-materializing-to-dup-rejected-eval-path**
    - Assert: Reuse eval-rc-forms. testing block 1 (collision): (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key" (eval-rc-forms #?(:clj "{:a 1 #?(:clj :a :cljs :b) 2}" :cljs "{:a 1 #?(:cljs :a :clj :b) 2}")))). testing block 2 (negative control — #? key materializes to a distinct key, must build): (is (= [{:a 1 :b 2}] (eval-rc-forms #?(:clj "{:a 1 #?(:clj :b :cljs :a) 2}" :cljs "{:a 1 #?(:cljs :b :clj :a) 2}")))). testing block 3 (non-matching #? key drops, leaving odd count → existing even-number error still fires, confirms ordering): (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"even number" (eval-rc-forms #?(:clj "{:a 1 #?(:cljs :x) 2}" :cljs "{:a 1 #?(:clj :x) 2}")))) — here the #? key matches no platform, materializes to nothing, leaving 3 forms.
    - Gating: Unguarded .cljc deftest; gate each snippet via #?(:clj ... :cljs ...) so the chosen branch matches compile-time platform (keyword keys are valid on both JVM and CLJS, so no JVM-only guard needed for these).

- **Fix:** `src/meme/tools/clj/stages.cljc` — map? branch, the `let [flat ... walked ...]` body at lines 242-249

  After the existing odd-count check (lines 245-248) and before `(apply array-map walked)`: add `(when-let [dup (cst-reader/first-duplicate (take-nth 2 walked))] (errors/meme-error (str "Duplicate key: " (pr-str dup)) (select-keys (meta form) [:line :col])))`. Keep the odd-count check first (a non-matching #? key can drop, producing odd count — that path must still report 'even number of forms', as verified by testing block 3). Requires STEP 0.

---

### set? branch: #?/#?@ materializing duplicate set elements is silently deduped  — **HIGH**

- **Location:** src/meme/tools/clj/stages.cljc lines 251-256 (set? branch). cst-reader's :set branch (cst_reader.cljc lines 247-252) builds via (set items) after a first-duplicate guard, but that guard runs at read time before materialization, so an unmaterialized RC element passes it and collides only after walk-rc.
- **Reproduce** (unit-repl):
```clojure
(:forms (-> {:source "#{1 #?@(:clj [1 2])}" :opts {:grammar m1clj-lang.grammar/grammar :platform :clj}} meme.tools.clj.stages/step-parse meme.tools.clj.stages/step-read meme.tools.clj.stages/step-evaluate-reader-conditionals))  ;; non-splicing variant: "#{:a #?(:clj :a :cljs :z)}"
```
  - **Expected:** throws meme-error "Duplicate key: 1" (matches (read-string {:read-cond :allow} "#{1 #?@(:clj [1 2])}") → throws "Duplicate key: 1")
  - **Actual:** returns [#{1 2}] (the spliced 1 silently merges with the literal 1)

- **Tests:**
  - `test/meme/regression/reader_test.cljc` → **splice-reader-conditional-dup-set-elements-rejected-eval-path**
    - Assert: Reuse eval-rc-forms. testing block 1 (#?@ splice dup): (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key" (eval-rc-forms #?(:clj "#{1 #?@(:clj [1 2])}" :cljs "#{1 #?@(:cljs [1 2])}")))). testing block 2 (non-splicing #? element materializes to dup): (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key" (eval-rc-forms #?(:clj "#{:a #?(:clj :a :cljs :z)}" :cljs "#{:a #?(:cljs :a :clj :z)}")))). testing block 3 (cross-notation, JVM only): wrap as #?(:clj (deftest ...)) sibling OR a #?(:clj ...)-guarded testing: (is (thrown-with-msg? Exception #"Duplicate key" (eval-rc-forms "#{0xFF #?@(:clj [255])}"))). testing block 4 (negative control — distinct elements build): (is (= [#{1 2 3}] (eval-rc-forms #?(:clj "#{1 #?@(:clj [2 3])}" :cljs "#{1 #?@(:cljs [2 3])}")))).
    - Gating: Unguarded .cljc deftest; gate snippets with #?(:clj ... :cljs ...). The hex/decimal cross-notation testing block must be JVM-only (#?(:clj ...)) — hex literals unsupported on CLJS, mirroring duplicate-set-key-across-notations at reader_test L1238-1245.

- **Fix:** `src/meme/tools/clj/stages.cljc` — set? branch, the `let [walked ...]` body at lines 255-256

  Before building the set, add `(when-let [dup (cst-reader/first-duplicate walked)] (errors/meme-error (str "Duplicate key: " (pr-str dup)) (select-keys (meta form) [:line :col])))`, then keep `(set walked)`. Using first-duplicate (canonical-key) is required so cross-notation dups (CljRaw 0xFF vs 255) are caught — CljRaw survives walk-rc as a leaf (line 206) and is not `=` to the plain number. Requires STEP 0. Update the branch comment (lines 252-254) to note dup-check now runs post-materialization, matching cst-reader's literal :set path.

---

## B3 - meme format strips shebang/BOM (data loss on disk)

**Effort:** small · **Items:** 2

**Root cause:** `meme.cli/process-files` (src/meme/cli.clj:106-139) feeds the raw slurped `src` to `transform`, but every lang `:format`/`:to-clj` transform internally strips the leading preamble (BOM + `#!` shebang) before parsing — e.g. m1clj's `format-m1clj` → `m1clj->ast` calls `stages/strip-source-preamble` at m1clj-lang/src/m1clj_lang/api.cljc:65, and `stages/run` does the same at stages.cljc:361. The CLI never re-prepends what the transform dropped. Two concrete consequences confirmed by reproduction:
  (1) `:else` write branch (cli.clj:121-125) does `(spit out (str result "\n"))` where `result = (transform src)`, so an executable `.m1clj` script written back to disk loses its `#!` shebang (and a UTF-8 BOM), silently making the file no longer runnable. Verified: `printf '#!/usr/bin/env meme run\ndefn(foo [x]    +(x 1))\n'` formatted in place yields `defn( foo [x] +(x 1))\n` on disk — shebang gone. BOM (efbbbf) likewise stripped.
  (2) `--check` branch (cli.clj:118-120) compares raw `src` against `(str (transform src) "\n")`; because `transform` dropped the preamble, the comparison can never be equal for a shebang/BOM file even when the body is already canonical. Verified: an already-canonical shebang file reports `would reformat:` and exits 1.
Fix is at the CLI layer because that is the only place raw `src` (preamble intact) is in scope; the transforms are pure and preamble-blind by design. The stages ns already exposes `strip-bom`, `strip-shebang`, and `strip-source-preamble` but has NO splitting variant that returns the dropped preamble — that is the one missing primitive.

**Shared fix:** Both findings (data-loss on write, and false-positive on --check) are the same root cause — the CLI discards the preamble that the transform strips. ONE structural change fixes both: introduce a preamble split in stages, then in `process-files` split raw `src` into `[preamble body]` ONCE, transform the body (or full src — see note), and re-attach `preamble` before BOTH the `spit` (`:else`) and the `--check` comparison. Implementation detail: the transforms re-strip internally, so it is safe to keep passing the full `src` to `transform` (the transform ignores the preamble either way); the only requirement is to PREPEND `preamble` to the result for the write branch, and to compare `(str preamble (transform src) "\n")` against `src` for the check branch. This avoids changing the transform contract. Decision to document: `to-clj`/`transpile`/`build` change the file extension (`.m1clj` → `.clj`), and a `.clj` file produced from a `.m1clj` script SHOULD NOT keep a `meme run` shebang (it is no longer a meme script and the shebang would be wrong). So intentionally leave those paths preamble-stripping; restore the preamble ONLY for `format` (same-extension, in-place/stdout/check) where the file identity is preserved. `format --stdout` should also re-prepend so piping a script through format keeps it executable. Add a short comment in cli.clj documenting this format-vs-convert split, and note it in doc/PRD.md known-limitations/requirements table if a row covers shebang handling.

**Dependencies:** Independent of other batches. The only shared file is src/meme/tools/clj/stages.cljc, where a new public `split-source-preamble` (or `split-bom`/`split-shebang`) helper is added next to the existing `strip-*` fns (lines 320-355) — additive, no signature change to existing fns, so it will not conflict with batches that only READ stages. If another batch edits `process-files` in cli.clj, sequence this one first (it adds the preamble-split plumbing those edits would build on) or coordinate the merge of cli.clj:106-139.

**Sequencing:** Do the stages helper first (pure, easily unit-tested), then wire it into process-files, then add the CLI unit test and the e2e test. Run `clojure -X:test` for the unit tier and `bb test-meme`/e2e for the shell tier.

### format writes preamble-stripped source to disk — shebang/BOM lost, executable .m1clj scripts stop running  — **HIGH**

- **Location:** src/meme/cli.clj:121-125 (:else write branch of process-files) and :117 (stdout branch); the transform drops the preamble because the lang :format fn re-strips it at m1clj-lang/src/m1clj_lang/api.cljc:65 and stages.cljc:361. New helper goes in src/meme/tools/clj/stages.cljc next to strip-* (lines 320-355).
- **Reproduce** (cli):
```clojure
tmp=$(mktemp -t shebang-XXXX).m1clj; printf '#!/usr/bin/env meme run\ndefn(foo [x]    +(x 1))\n' > "$tmp"; bb meme format "$tmp"; cat "$tmp"
```
  - **Expected:** Disk after in-place format retains the shebang line: '#!/usr/bin/env meme run\ndefn( foo [x] +(x 1))\n' (only the body is normalized; the script stays executable). A leading UTF-8 BOM (efbbbf) likewise survives.
  - **Actual:** Disk after format is 'defn( foo [x] +(x 1))\n' — the '#!/usr/bin/env meme run' shebang line is gone, so the script is no longer directly runnable. With a BOM, the efbbbf bytes are stripped too.

- **Tests:**
  - `test/meme/cli_test.clj` → **format-preserves-shebang-and-bom**
    - Assert: Use the existing write-temp-meme! helper (cli_test.clj:78). (1) In-place format: write "#!/usr/bin/env meme run\ndefn(foo    [x]    +(x    1))\n"; with-redefs cli/cli-exit! to no-op; bind *out* to a StringWriter; call (cli/format-files {:file path}); assert (str/starts-with? (slurp f) "#!/usr/bin/env meme run\n") AND (str/includes? (slurp f) "defn( foo [x] +(x 1))"). (2) stdout: call (cli/format-files {:file path :stdout true}) capturing *out*; assert the captured output starts with the shebang line. (3) BOM: write "﻿defn(foo    [x] +(x 1))\n"; format in place; assert (str/starts-with? (slurp f) "﻿"). (4) Negative/decision-doc test: a shebang'd file run through to-clj (cli/to-clj {:file path :stdout true}) MUST NOT carry the shebang into the .clj output — assert (not (str/starts-with? captured "#!")). Plain .clj file — JVM-only test (.clj), no platform gating needed.
    - Gating: None — file lives in test/meme/cli_test.clj (.clj, JVM-only by design).
  - `test/e2e/cli_test.clj` → **format-shebang-survives-inplace**
    - Assert: Use tmp-meme (e2e/cli_test.clj:40). Write "#!/usr/bin/env meme run\ndefn(foo    [x]    +(x    1))\n"; run (bb-meme "format" (str f)); assert (zero? exit) and (str/starts-with? (slurp f) "#!/usr/bin/env meme run\n") and (str/includes? (slurp f) "defn( foo [x] +(x 1))"). Place next to the existing format e2e block (around line 260, after format-inplace-test).
    - Gating: None — e2e shells out to bb meme; JVM-only test ns.

- **Fix:** `src/meme/cli.clj` — process-files :else branch (lines 121-125) and stdout branch (line 117); plus a new helper in src/meme/tools/clj/stages.cljc near lines 320-355.

  1) In stages.cljc add (defn split-source-preamble [source] -> [preamble body]) that mirrors strip-source-preamble: BOM first, then #! shebang. Implement by computing body = (strip-source-preamble source) and preamble = (subs source 0 (- (count source) (count body))) when source is a string, else ["" source]. Export it (public). 2) In cli.clj, thread a flag through process-files indicating whether to preserve the preamble — e.g. add a :preserve-preamble? key to the process-files opts map and set it true only from format-files' file-command path (NOT from to-clj/transpile, which change extension). The cleanest minimal route: have file-command pass :preserve-preamble? (= cmd :format) into process-files. 3) In process-files' process-one: when :preserve-preamble? is true, let [[preamble _] (stages/split-source-preamble src)] and (a) stdout branch: (println (str preamble (transform src))) — note transform already strips, so this re-prepends; (b) :else write branch: (spit out (str preamble (transform src) "\n")); (c) check branch: compare src against (str preamble (transform src) "\n"). When :preserve-preamble? is false (to-clj/transpile), keep the current behavior unchanged. Keep transform receiving full src (transforms re-strip internally), so no transform-signature change. Add a comment at the format/convert split documenting that converters intentionally drop the shebang because the extension/identity changes.

---

### format --check always reports 'would reformat' for shebang/BOM files (false positive, spurious exit 1)  — **HIGH**

- **Location:** src/meme/cli.clj:118-120 (check branch of process-files). Comparison is `(= src (str (transform src) "\n"))`; transform drops the preamble, so a clean shebang/BOM file never compares equal.
- **Reproduce** (cli):
```clojure
tmp=$(mktemp -t shebang-XXXX).m1clj; printf '#!/usr/bin/env meme run\ndefn( foo [x] +(x 1))\n' > "$tmp"; bb meme format "$tmp" --check; echo exit=$?
```
  - **Expected:** Body is already canonical, so --check exits 0 and prints no 'would reformat' line (the only difference from canonical output is the preserved shebang, which --check should account for).
  - **Actual:** Prints 'would reformat: <path>' and exits 1, because the comparison pits raw src (with shebang) against transform output (shebang stripped) + newline — never equal.

- **Tests:**
  - `test/meme/cli_test.clj` → **format-check-accounts-for-shebang-preamble**
    - Assert: write-temp-meme! "#!/usr/bin/env meme run\ndefn( foo [x] +(x 1))\n" (body already in canonical form). with-redefs cli/cli-exit! to capture exit code into an atom (reset!, do NOT throw so the doall completes); bind *out*. Call (cli/format-files {:file path :check true}). Assert the captured exit-code atom is nil (no exit triggered ⇒ no failures) AND the captured *out* does NOT include "would reformat". Add a second case: a shebang file whose BODY is dirty ("#!/usr/bin/env meme run\ndefn(foo    [x]   +(x   1))\n") MUST still report "would reformat" and exit 1 — proving the preamble fix didn't mask real reformatting needs. Mirror the style of the existing format-rejects-unknown-style test (cli_test.clj:307) for exit-capture.
    - Gating: None — .clj test, JVM-only.
  - `test/e2e/cli_test.clj` → **format-check-clean-shebang-test**
    - Assert: Mirror existing format-check-clean-test (e2e/cli_test.clj:249). tmp-meme "#!/usr/bin/env meme run\ndefn( foo [x] +(x 1))\n"; (bb-meme "format" (str f) "--check"); assert (zero? exit). Add format-check-dirty-shebang-test: tmp-meme "#!/usr/bin/env meme run\ndefn(foo    [x]    +(x    1))\n"; assert (= 1 exit) and (str/includes? out "would reformat").
    - Gating: None — e2e JVM-only ns.

- **Fix:** `src/meme/cli.clj` — process-files check branch, lines 118-120.

  With the same :preserve-preamble? plumbing and (stages/split-source-preamble src) → [preamble _], change the check branch to: (let [formatted (str preamble (transform src) "\n")] (if (= src formatted) :ok (do (println (str "would reformat: " path)) :fail))). When :preserve-preamble? is false the existing (str (transform src) "\n") comparison is retained. This is the same single split-preamble change as item 1; both branches consume `preamble`.

---

## B4 - m2clj quoted-vector corrupted to a list (plain-form path)

**Effort:** small · **Items:** 1

**Root cause:** In m2clj-lang/src/m2clj_lang/printer.cljc, the plain-form `(quote x)` special-case branch (to-doc-form, lines 753-759) decides between bare-paren `(elements...)` and tick `'x` rendering using the guard `(sequential? arg)`. `sequential?` is true for BOTH lists and vectors, so a quoted vector `(quote [1 2 3])` takes the bare-paren branch `(collection-doc "(" ")" (vec arg) ...)` and renders as `(1 2 3)`. In m2clj source, `(1 2 3)` is a bare-paren list literal that re-reads as `(quote (1 2 3))` — a quoted LIST. The vector type is silently lost (verified: `(flat/format-form '(quote [1 2 3]))` => "(1 2 3)", and `(m2/m2clj->forms "(1 2 3)")` => `[(quote (1 2 3))]`, inner `seq?=true vector?=false`). The intent (comment at line 747 and the AST tier) is bare-paren ONLY for quoted lists: the lossless AST/CljQuote path correctly guards on `(instance? CljList ...)`. The plain-form path should match by guarding on list-ness, not sequential-ness. Sets and maps are already correct because they are not `sequential?` — they fall through to the tick branch (verified: `(quote #{1 2})` => "'#{1 2}", `(quote {:a 1})` => "'{:a 1}"). This is m2clj-only: m1clj-lang and clj-lang printers have no bare-paren branch (grep for `sequential? arg` matches only m2clj line 757), so no sovereignty fan-out is needed.

**Shared fix:** Single-item batch — one one-line guard change (`sequential?` -> `seq?`) plus a one-word comment update fixes the only finding. No shared root cause spans other batches. Note for the implementer: do NOT broaden to `coll?` (would re-include vectors/sets/maps and bring back the corruption for all three). `seq?` is the exact predicate that mirrors the AST tier's `(instance? CljList ...)` guard. After the fix: vector/set/map all fall through to the tick branch (`'[..]`, `'#{..}`, `'{..}`), and only non-empty lists canonicalize to bare-paren. Re-run the existing m2clj printer_test deftests — none should regress: plain-form-quote-of-list-renders-as-bare-paren (lists still bare-paren), plain-form-quote-of-empty-list-renders-as-tick (empty list still tick via the `(seq arg)` clause), and the AST-path tests are unaffected (they go through CljQuote, a different code path).

**Dependencies:** Independent of other batches. The fix touches only m2clj-lang/src/m2clj_lang/printer.cljc line 757 (one form) and the comment at line 747; the test touches only m2clj-lang/test/m2clj_lang/printer_test.cljc (new deftests, reusing the already-present `[m2clj-lang.api :as m2]` require). No ordering constraint relative to B1/B2/B3 or any AST-tier batch. Can be applied in isolation and merged in any order.

### m2clj plain-form path: (quote [vector]) renders as bare-paren and re-reads as a quoted list (vector->list type corruption)  — **HIGH**

- **Location:** m2clj-lang/src/m2clj_lang/printer.cljc:757 (guard `(sequential? arg)`), comment at line 747 says 'non-empty sequential x'. Branch spans 753-759. The quote special-case dispatch is inside `to-doc-form`. Empirically confirmed: vector=>"(1 2 3)" (BUG), list=>"(1 2 3)" (correct), set=>"'#{1 2}" (correct fall-through), map=>"'{:a 1}" (correct fall-through).
- **Reproduce** (unit-repl):
```clojure
(require '[m2clj-lang.formatter.flat :as flat] '[m2clj-lang.api :as m2])
;; render a quoted vector through the plain-form path:
(flat/format-form '(quote [1 2 3]))
;; re-read the rendered string in m2clj:
(m2/m2clj->forms (flat/format-form '(quote [1 2 3])))
```
  - **Expected:** format-form returns "'[1 2 3]"; re-read returns [(quote [1 2 3])] with the inner value still a vector (vector? => true)
  - **Actual:** format-form returns "(1 2 3)"; re-read returns [(quote (1 2 3))] — inner value is now a list (seq? => true, vector? => false). The vector was silently converted to a list.

- **Tests:**
  - `m2clj-lang/test/m2clj_lang/printer_test.cljc` → **plain-form-quote-of-vector-renders-as-tick**
    - Assert: New deftest, placed immediately after `plain-form-quote-of-list-renders-as-bare-paren` (currently lines 37-43) so the list/vector contrast is adjacent. Must assert the RENDERED STRING and the re-read TYPE (value-equality alone cannot catch the corruption because a quoted vector and quoted list both read as sequential). Assertions: (1) `(is (= "'[1 2 3]" (flat/format-form '(quote [1 2 3]))))` — string-level: tick over the vector, NOT bare-paren. (2) `(is (= "'[]" (flat/format-form '(quote []))))` — empty vector also stays a tick (it is sequential but not a list). (3) round-trip type guard: `(let [out (flat/format-form '(quote [1 2 3])) reparsed (m2/m2clj->forms out)] (is (= [(list 'quote [1 2 3])] reparsed)) (is (vector? (second (first reparsed))) "inner must stay a vector, not degrade to a list") (is (not (seq? (second (first reparsed))))))`. Requires adding `[m2clj-lang.api :as m2]` to the ns :require (already imported at line 17 — reuse it). No platform gating needed: all-platform behavior, flat/format-form and m2clj->forms are .cljc and platform-independent here.
    - Gating: None. Pure form->string and string->form behavior, identical on JVM/bb/CLJS. Do not add #?(:clj ...)/#?(:cljs ...).
  - `m2clj-lang/test/m2clj_lang/printer_test.cljc` → **plain-form-quote-of-set-and-map-stay-tick**
    - Assert: New deftest documenting the (already-correct) fall-through for non-sequential collections, locking it as scar tissue alongside the vector fix. Assertions: `(is (= "'#{1 2}" (flat/format-form '(quote #{1 2}))))` and `(is (= "'{:a 1}" (flat/format-form '(quote {:a 1}))))`. These pass today; they guard against a future regression where someone broadens the guard back to `sequential?` or `coll?`. Note: set element order under `(vec #{1 2})` is JVM-stable for small int sets here (#{1 2} prints as 1 2); if flaky on a platform, use a single-element set `#{1}` => "'#{1}" to avoid ordering concerns. Recommend using `#{1}` and `{:a 1}` (single element) to be ordering-safe across platforms.
    - Gating: None expected. If set-ordering proves platform-variant, use single-element collections (`#{1}`) rather than #? gating.

- **Fix:** `m2clj-lang/src/m2clj_lang/printer.cljc` — to-doc-form, line 757 (the guard inside the `(quote x)` special-case let), plus the comment at line 747.

  Line 757: change `(if (and (= :m2clj (:mode ctx)) (sequential? arg) (seq arg))` to `(if (and (= :m2clj (:mode ctx)) (seq? arg) (seq arg))`. `seq?` is true only for lists/seqs and excludes vectors, sets, maps — matching the AST path's `(instance? CljList ...)` guard intent. `(seq arg)` still guards out the empty list so `(quote ())` keeps rendering `'()` (existing test plain-form-quote-of-empty-list-renders-as-tick at line 53 still passes). Line 747 comment: change `;;   :m2clj + non-empty sequential x → bare-paren `(elements...)`` to `;;   :m2clj + non-empty list x       → bare-paren `(elements...)`` so the comment matches the corrected guard.

---

## B5 — Metadata-chain bugs (^::foo auto-resolve loss + inner-comment trivia drop)

**Effort:** medium · **Items:** 2

**Root cause:** Two independent defects in how the lossless metadata-chain path (CljMeta) is built and printed.

(1) AUTO-RESOLVE LOSS (printer, all three guests): The CljMeta printer branch reconstructs each chain item into a plain `{kw true}` map via `(keyword ns name)` and routes it through `emit-meta-prefix-doc`. This reconstruction never consults the CljKeyword node's `:auto-resolve?` field, so `^::foo x` prints as `^:foo x`. This is BOTH a transparency violation AND a semantic change: native Clojure reads `^::foo x` as metadata `#:user{:foo true}` (namespace-qualified to *ns*), while `^:foo x` reads as `{:foo true}` — a different key. Confirmed end-to-end via `format-m1clj`, `m1clj->clj`, `clj->m1clj`, and reproduced identically in `clj-lang/format-clj` and `m2clj-lang/format-m2clj`. The AST itself is correct: the chain CljKeyword carries `:auto-resolve? true` (verified by AST walk). The leaf CljKeyword renderer (the `(instance? CljKeyword node)` branch) already emits `::`/`::ns/name` correctly, so the fix is to route chain items through that leaf renderer instead of rebuilding a map. Because each guest owns its own sovereign printer, the fix must be applied SEPARATELY to all three (not deduped).

(2) INNER-COMMENT TRIVIA DROP (build, shared toolkit): When the `:meta` branch of `cst->ast-node` flattens a chained CljMeta target, it keeps `(:chain target)` and `(:target target)` but DROPS `(:trivia target)`. For stacked markers `^:a ;;c\n^:b foo`, the parser attaches the `;;c` comment to the inner `^` marker token's `:trivia/before`; when the inner `:meta` CST node is built as a CljMeta, that comment lands on the inner CljMeta's `:trivia` field. Flattening discards it irrecoverably, violating losslessness. Confirmed: `format-m1clj "^:a ;;c\n^:b foo"` → `"^:a ^:b foo"` (comment gone); a comment before the OUTER marker survives. Verified merge-order is correct and must be preserved (chain = inner-chain elements first, then outer marker; outermost wins on key conflicts). This bug lives in the shared `build.cljc`, so one fix covers all guests — but it also requires the printer half (item 1's routing fix) so the recovered trivia is actually emitted as a comment.

**Shared fix:** The two items share the printer CljMeta branch as a common touch-point and are best fixed together per guest. Item-1's fix (route each chain item through the leaf renderer via `to-doc-inner`) ALSO supplies the emission half of item-2: `to-doc-inner` already prepends `(comment-doc (ast-comments form))` before recursing, so once `build.cljc` folds the inner CljMeta's trivia onto the chain element it precedes, the same routed renderer will emit that comment. Sequencing within the batch: land the printer routing change first (it is the larger surface and fixes item 1 outright on all three guests), then the small build.cljc trivia-fold (item 2) which depends on the printer honoring chain-element trivia to be observable. GUEST SOVEREIGNTY: the printer change is the SAME edit copied across m1clj-lang/printer.cljc, m2clj-lang/printer.cljc, and clj-lang/printer.cljc — apply it three times, do NOT extract a shared helper. The build.cljc change is shared toolkit (single edit). When routing chain items through `to-doc-inner`, handle the non-keyword chain item types (CljSymbol → `^Type`, CljString → `^"tag"`, CljMap → `^{...}`) exactly as today; only the CljKeyword case must change (and gain trivia/auto-resolve preservation). Simplest concrete shape per guest: replace the per-item `m-form` reconstruction + `emit-meta-prefix-doc` with a branch that, for `(instance? CljKeyword m)`, returns `(render/doc-cat (caret-with-leading-comment m) (to-doc-ast-node m ctx))` where the leading comment comes from `(ast-comments m)` and the value doc comes from the leaf CljKeyword renderer — or, more uniformly, build the per-item doc as `[optional comment-doc] ^ <value-doc>` where comment-doc = `(when-let [cs (ast-comments m)] (comment-doc cs))`. Keep the symbol/string/map items going through `emit-meta-prefix-doc` (their reconstruction is lossless for those types), but still prepend `(ast-comments m)` so a comment before a `^Type`/`^{...}` marker also survives.

**Dependencies:** Independent of other batches (no shared files with the other reported batches except that build.cljc is touched only here for the meta branch). Internal ordering: do the printer routing edit before the build.cljc trivia-fold so the recovered comment is observable in tests. No dependency on the unrelated columnar-key-width finding (that is a different printer site, doc-flat-width / binding-vector-doc). The stale-docstring (quote) finding is documentation-only and unrelated.

**Sequencing:** Within B5: (A) apply the printer CljMeta chain-item routing fix to all three sovereign printers (m1clj, m2clj, clj) — this fully fixes item 1 and provides the emission path for item 2; (B) apply the build.cljc :meta trivia-fold — fixes the data-loss half of item 2. Run the format-m1clj-based scar tests after (A)+(B); the auto-resolve assertions pass after (A) alone, the inner-comment assertion requires both.

### Auto-resolve metadata keyword (^::foo) loses its :: notation and semantics on the lossless AST printer path (all three guests)  — **HIGH**

- **Location:** m1clj-lang/src/m1clj_lang/printer.cljc:592-616 (CljMeta branch; the CljKeyword reconstruction is lines 597-600). Same bug copied in m2clj-lang/src/m2clj_lang/printer.cljc:615-639 (CljKeyword reconstruction 620-623) and clj-lang/src/clj_lang/printer.cljc:510-533 (CljKeyword reconstruction 515-518). The correct leaf renderer to route through is the CljKeyword branch at m1clj printer.cljc:501-507 (and the analogous clj-lang printer.cljc:428-... / m2clj equivalent), which honors :auto-resolve? and emits :: / ::ns/name.
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as m]) (m/format-m1clj "^::foo x" nil) ;; and (m/m1clj->clj "^::foo x"), (m/clj->m1clj "^::foo x"); also (require '[clj-lang.api :as c]) (c/format-clj "^::foo x" nil); (require '[m2clj-lang.api :as m2]) (m2/format-m2clj "^::foo x" nil). Semantic check: (meta (read-string "^::foo x")) => #:user{:foo true} vs (meta (read-string "^:foo x")) => {:foo true}.
```
  - **Expected:** "^::foo x" round-trips to "^::foo x" (and "^::ns/name x" to "^::ns/name x") through every lossless path on every guest; the :: marker survives, preserving the namespace-qualified metadata key.
  - **Actual:** All three guests emit "^:foo x" (and "^:ns/name x") — the :: is stripped, changing the metadata key from a namespace-qualified key to a plain keyword. AST confirms chain[0] = CljKeyword{:name "foo" :auto-resolve? true}, so data is intact; only the printer discards it.

- **Tests:**
  - `test/meme/regression/emit_test.cljc` → **meta-chain-auto-resolve-keyword-preserved**
    - Assert: Portable (NOT #?(:clj)-gated, so it runs on CLJS too). Use lang/format-m1clj (already required as `lang`). For src in ["^::foo x" "^::ns/name x" "^::a ^::b foo"]: assert (lang/format-m1clj src nil) contains the literal "::" substring and re-reads to an equivalent AST/forms — but DO NOT rely on value equality alone (it cannot catch :: vs :). Assert the RENDERED STRING: (re-find #"\^::foo\b" out) for "^::foo x"; (re-find #"\^::ns/name\b" out) for "^::ns/name x"; for the chain case assert BOTH markers keep :: (str/includes? out "^::a") and (str/includes? out "^::b"). Add a regression assertion that the plain "^:foo x" still prints "^:foo x" (no over-correction). Add an idempotency assertion: (= out (lang/format-m1clj out nil)).
    - Gating: None — format-m1clj is portable (JVM/bb/CLJS). Do not gate.
  - `test/meme/regression/emit_test.cljc` → **meta-chain-auto-resolve-keyword-preserved**
    - Assert: Within the same deftest add a JVM/bb-only testing block #?(:clj ...) for m1clj->clj / clj->m1clj round-trip (these paths are equally affected): (str/includes? (lang/m1clj->clj "^::foo x") "::") and likewise for clj->m1clj. Gate this block because clj->m1clj's full toolkit path is most exercised on JVM/bb; the format-m1clj assertions above already cover CLJS.
    - Gating: #?(:clj ...) for the m1clj->clj/clj->m1clj sub-block only; the format-m1clj sub-block stays ungated.
  - `m2clj-lang/test/m2clj_lang/printer_test.cljc` → **meta-chain-auto-resolve-keyword-preserved**
    - Assert: Per-guest sovereignty scar: require m2clj-lang.api; assert (m2clj-api/format-m2clj "^::foo x" nil) keeps :: (re-find #"\^::foo\b"), and "^::sql/spec x" keeps :: (re-find #"\^::sql/spec\b"). Mirror the style of the existing m2clj printer_test cases.
    - Gating: None — format-m2clj is portable.
  - `clj-lang/test/clj_lang/printer_test.cljc` → **meta-chain-auto-resolve-keyword-preserved**
    - Assert: Per-guest sovereignty scar: require clj-lang.api; assert (clj-api/format-clj "^::foo x" nil) keeps :: (re-find #"\^::foo\b") and "^::ns/name x" keeps :: (re-find #"\^::ns/name\b"). Mirror the existing clj-lang printer_test metadata case style.
    - Gating: None — format-clj is portable.

- **Fix:** `m1clj-lang/src/m1clj_lang/printer.cljc (then repeat the identical change in m2clj-lang/src/m2clj_lang/printer.cljc and clj-lang/src/clj_lang/printer.cljc — sovereign, do not dedup)` — The CljMeta branch: m1clj printer.cljc lines 592-616; m2clj 615-639; clj-lang 510-533. Specifically the per-item mapping fn that builds `m-form` and calls `emit-meta-prefix-doc`.

  Replace the per-chain-item reconstruction so a CljKeyword item is rendered via the leaf renderer rather than rebuilt into a plain map. Concretely: in the `(mapv (fn [m] ...) (reverse chain))`, change the CljKeyword cond branch from constructing `{(keyword ns name) true}` + `emit-meta-prefix-doc` to producing the prefix doc directly as `(render/doc-cat doc-caret (to-doc-ast-node m ctx))` (the leaf CljKeyword branch emits ::/:: ns/name honoring :auto-resolve?). Keep the CljSymbol/CljString/CljMap branches going through `emit-meta-prefix-doc` (their reconstruction is lossless). Use doc-caret (already defined at printer.cljc:149) + the leaf value doc. NOTE: to-doc-ast-node (not to-doc-inner) is the value-only renderer; pair it with the explicit caret. For item-2 emission, additionally prepend `(when-let [cs (ast-comments m)] (comment-doc cs))` in front of the caret for EVERY item type so a comment that was folded onto a chain element (see item 2) is emitted on its own line before the marker. Do not change the outer `prefix-doc` reduce/space-join or the trailing `(to-doc-inner target ctx)`.

---

### Comment trivia between chained metadata markers is silently dropped by the lossless AST tier  — **HIGH**

- **Location:** src/meme/tools/clj/ast/build.cljc:295-304 (the :meta branch of cst->ast-node). The drop is at lines 298-304: `chain` is `(conj (vec (:chain target)) m-ast)` and `inner-target` is `(:target target)`, but `(:trivia target)` is never consumed, so the inner CljMeta's :trivia (which holds the inter-marker comment) is discarded. Shared toolkit file — one fix covers all guests. CljMeta record def: src/meme/tools/clj/ast/nodes.cljc:168. Confirmed via CST inspection that the comment lives on the inner ^ marker token's :trivia/before and lands on the inner CljMeta's :trivia (verified by building the inner :meta node directly with build/cst->ast-node and reading its :trivia).
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as m]) (m/format-m1clj "^:a ;;c\n^:b foo" nil) ;; also (m/m1clj->clj "^:a ;;c\n^:b foo") and (require '[clj-lang.api :as c]) (c/format-clj "^:a ;;c\n^:b foo" nil). AST evidence: (let [a (m/m1clj->ast "^:a ;;c\n^:b foo")] (mapv #(vector (:name %) (:trivia %)) (:chain (first (:children a))))) => [["b" []] ["a" []]] (no comment anywhere).
```
  - **Expected:** The inter-marker comment ;;c survives the lossless round-trip — e.g. "^:a ;;c\n^:b foo" reformats to output that still contains ";;c" (on its own line before ^:b), with the metadata chain order unchanged (outermost ^:a wins / stays first).
  - **Actual:** format-m1clj, m1clj->clj, and clj-lang format-clj all return "^:a ^:b foo" — the ;;c comment is irrecoverably gone. A comment before the OUTER marker (";;OUTER\n^:a ^:b foo") survives, proving the loss is specific to the flattened intermediate node.

- **Tests:**
  - `test/meme/regression/emit_test.cljc` → **meta-chain-inner-comment-not-dropped**
    - Assert: Portable (ungated). Use lang/format-m1clj. For src "^:a ;;c\n^:b foo": assert (re-find #";;c" out) (comment survives) AND that the chain markers are still present and ordered (str/includes? out "^:a") (str/includes? out "^:b"). Assert forms are unchanged: (= (lang/m1clj->forms src) (lang/m1clj->forms out)) — mirror the existing close-comment-before-delimiter-not-dropped style (lines 40-49). Add a second case combining both findings: src "^::a ;;c\n^::b foo" — assert the comment survives AND both :: markers survive (regression guard that item-1 and item-2 fixes coexist). Also assert an outer-comment control case still works: ";; outer\n^:a ^:b foo" keeps ";; outer".
    - Gating: None — format-m1clj is portable; keep ungated so it runs on CLJS.

- **Fix:** `src/meme/tools/clj/ast/build.cljc` — :meta branch, lines 295-304 (the `(let [m-ast ... chain ... inner-target ...] (nodes/->CljMeta chain inner-target pos trivia))`).

  When the target is a CljMeta (the flattening branch), fold the intermediate CljMeta's :trivia onto the chain element it precedes BEFORE conj-ing the outer marker. The inter-marker comment precedes the inner ^ marker, which corresponds to (first (:chain target)) (since the inner chain's first element is the innermost-of-the-inner markers / the marker the comment sits in front of). Concretely: when (instance? CljMeta target), compute `inner-chain (vec (:chain target))`, and if `(:trivia target)` is non-empty, prepend it to the :trivia of the chain element it precedes — i.e. `(update-in inner-chain [0 :trivia] #(into (vec (:trivia target)) (vec %)))` (merge inner-meta trivia ahead of any trivia already on that element; all chain element record types — CljKeyword/CljSymbol/CljString/CljMap — carry a :trivia field, so update is safe). Then `chain (conj folded-inner-chain m-ast)`. Keep `inner-target (:target target)` and the outer `trivia`/`pos` exactly as today — DO NOT alter the merge order (outermost marker stays last in the chain vector; outermost wins on conflicts, already verified correct). This preserves losslessness; the printer fix in item 1 (prepending (ast-comments m) per chain item) then emits the recovered comment. Add a one-line comment explaining the fold so the intent (lossless inter-marker trivia) is documented.

---

## B6 - Namespaced-map symbol keys not qualified (3 lowering paths)

**Effort:** small · **Items:** 3

**Root cause:** All three namespaced-map lowering paths qualify ONLY keyword keys. Each `qualify-key`/inline `cond` tests `(keyword? k)` in both its `_`-unqualify arm and its bare-key-qualify arm, then falls through to `:else k` for everything else — so symbol keys are left untouched. This diverges from Clojure's reader, which qualifies symbol keys identically to keyword keys and applies the `_`-namespace unqualify directive to symbols too.

Confirmed against the `clojure.core/read-string` oracle and the live m1clj pipelines:
  Clojure: `#:p{x 1}` -> `#:p{x 1}` (i.e. `{p/x 1}`);  `#:p{_/x 1}` -> `{x 1}`;  `#:p{q/x 1}` -> `#:q{x 1}`.
  m1clj (all 3 paths): `#:p{x 1}` -> `{x 1}` (drops the ns); `#:p{_/x 1}` -> `#:_{x 1}` (i.e. keeps the literal `_/x` symbol — wrong); `#:p{q/x 1}` -> `#:q{x 1}` (this one is correct, falls through `:else`).

The bug is identical in shape across the three twins, which is exactly why the AST/forms equivalence test does NOT catch it: both the reference pipeline (cst-reader) and the AST pipeline (build->lower) are wrong in the same way, so `forms=` agrees. The fix must touch all three AND add an equivalence-test row that pins the CORRECT (oracle-matching) value, plus a reader scar test, so the twins cannot silently re-drift in lockstep.

Fix shape (per site): generalize each cond so symbols are handled symmetrically with keywords:
  `(and (symbol? k) (= "_" (namespace k)))` -> `(symbol (name k))`            ; explicit unqualify
  `(and (symbol? k) (nil? (namespace k)) <ns-non-blank>)` -> `(symbol qual-ns (name k))`  ; qualify bare symbol
Already-namespaced symbols (e.g. `q/x`) correctly keep falling through `:else` (Clojure re-homes them to `#:q{x 1}` only via the rendered prefix; the underlying symbol `q/x` is preserved, so no change needed there). `name`/`namespace` work on symbols, and `(symbol "p" "x")` => `p/x`, `(symbol (name '_/x))` => `x` were verified.

Standalone `_/x` outside a namespaced-map context is unaffected — the unqualify only fires inside these cond arms (mirrors the existing keyword behavior asserted by `namespaced-map-underscore-unqualify-parity`).

**Shared fix:** These three are sovereign-but-twinned within the SHARED Clojure-surface backbone (meme.tools.clj.*) — NOT across guest languages, so fixing them together is correct and does not violate guest sovereignty (all three are toolkit-tier files consumed by every guest). One conceptual change (add symbol arms to the qualify cond) applied at three sites:
  1. src/meme/tools/clj/cst_reader.cljc — `qualify-key` fn, lines 364-373 (used by the eval-path cst-reader / `stages/run`).
  2. src/meme/tools/clj/ast/lower.cljc — `qualify-key` fn inside `lower-namespaced-map`, lines 279-288 (used by the AST tooling path / `m1clj->forms`, `clj->...`). NOTE this file uses `clojure.core/name` (it shadows `name` via a local elsewhere) — keep that fully-qualified form for the symbol arms too.
  3. src/meme/tools/clj/stages.cljc — inline `cond` inside the `deferred-map?` branch of `walk-rc`, lines 224-230 (the `#?@`-completed namespaced-map path). This site's bare-key arm uses `(nil? (namespace k))` WITHOUT a `(not (str/blank? qual-ns))` guard, because the outer `(if (str/blank? qual-ns) walked ...)` at line 219 already gates entry. The symbol arm here MUST mirror that: `(and (symbol? k) (nil? (namespace k)))` — do NOT add a blank-ns guard, to stay consistent with the keyword arm two lines up.

All three are .cljc and run on JVM/bb/CLJS; the change uses only portable `symbol`/`name`/`namespace`/`symbol?` — no host interop, safe on Babashka GraalVM. The duplicate-key guard (`first-duplicate qualified-ks`) sits AFTER qualify-key at all three sites, so qualified symbol collisions (`#:p{x 1 x 2}` -> dup `p/x`) will start erroring correctly as a free side effect — matching Clojure. Tests should assert that too.

Suggested sequencing: edit lower.cljc + cst_reader.cljc first (they back `m1clj->forms` and `cst-read`, used by every test), then stages.cljc (deferred-map / `#?@`). Then update equivalence_test.cljc and add the reader scar test.

**Dependencies:** Independent of other batches — these three files are not touched by the other batches' primary fix sites. Mild interaction note: the equivalence_test `dispatch-equiv` row additions and the reader_test scar test both call the same pipelines other batches may also edit, but there is no ordering dependency. If any batch touches `walk-rc` in stages.cljc (e.g. reader-conditional batches), land B6's stages edit in the same file with care to avoid textual conflicts, but the change is line-local to the `deferred-map?` branch.

### cst-reader namespaced-map qualify-key skips symbol keys (eval-path)  — **HIGH**

- **Location:** src/meme/tools/clj/cst_reader.cljc, qualify-key fn inside the :namespaced-map branch of read-node, lines 364-373 (cond arms at 368-369 keyword-only unqualify, 370-372 keyword-only qualify, 373 :else)
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.parser :as parser] '[meme.tools.clj.cst-reader :as cst-reader] '[m1clj-lang.grammar :as grammar])
(defn rf [s] (cst-reader/read-forms (parser/parse s grammar/grammar) nil))
(rf "#:p{x 1}")   ;; and (rf "#:p{_/x 1}")
```
  - **Expected:** (rf "#:p{x 1}") => [#:p{x 1}] i.e. [{p/x 1}]; (rf "#:p{_/x 1}") => [{x 1}] (matches clojure.core/read-string)
  - **Actual:** (rf "#:p{x 1}") => [{x 1}] (ns dropped); (rf "#:p{_/x 1}") => [#:_{x 1}] i.e. the symbol _/x kept verbatim

- **Tests:**
  - `test/meme/regression/reader_test.cljc` → **namespaced-map-symbol-keys-qualified (NEW)**
    - Assert: Cover all three pipelines (lang/m1clj->forms = AST path, cst-read = stages eval-path defined at line 649, and lang again). Assert: (= '[{p/x 1}] (lang/m1clj->forms "#:p{x 1}")) and (= '[{p/x 1}] (cst-read "#:p{x 1}")); unqualify directive on a symbol: (= '[{x 1}] (lang/m1clj->forms "#:p{_/x 1}")) and via cst-read; already-qualified symbol untouched/re-homed: (= '[{q/x 1}] (lang/m1clj->forms "#:p{q/x 1}")); mixed: (= '[{p/a 1 b 2}] (lang/m1clj->forms "#:p{a 1 _/b 2}")); duplicate symbol keys after qualification error: (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Duplicate key: p/x" (lang/m1clj->forms "#:p{x 1 x 2}"))); standalone _/x outside nsmap keeps its ns: (= '[_/x] (lang/m1clj->forms "_/x")). Use quoted symbols (the ' reader sugar) for expected values so they compare as symbols, not vars. NO platform gating needed — pure symbol logic is identical on JVM/bb/CLJS; the helpers (lang, cst-read) already exist in this file.
    - Gating: none (portable)

- **Fix:** `src/meme/tools/clj/cst_reader.cljc` — qualify-key fn body, lines 364-373

  Replace the keyword-only cond with one that handles symbols symmetrically. New body:
                qualify-key (fn [k]
                              (cond
                                (and (keyword? k) (= "_" (namespace k)))
                                (keyword (name k))
                                (and (symbol? k) (= "_" (namespace k)))
                                (symbol (name k))
                                (and (keyword? k) (nil? (namespace k))
                                     (not (str/blank? qual-ns)))
                                (keyword qual-ns (name k))
                                (and (symbol? k) (nil? (namespace k))
                                     (not (str/blank? qual-ns)))
                                (symbol qual-ns (name k))
                                :else k))
  Keep the existing leading comment about `_` = explicit unqualify directive. No other lines change.

---

### AST lower-namespaced-map qualify-key skips symbol keys (tooling/AST path)  — **HIGH**

- **Location:** src/meme/tools/clj/ast/lower.cljc, qualify-key fn inside lower-namespaced-map (defined line 262), lines 279-288 (keyword-only arms 283-284, 285-287, :else 288). lower-namespaced-map is wired via the Lowerable extend-protocol at line 371.
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as lang])
(lang/m1clj->forms "#:p{x 1}")   ;; AST build->lower path
(lang/m1clj->forms "#:p{_/x 1}")
```
  - **Expected:** [{p/x 1}] for #:p{x 1}; [{x 1}] for #:p{_/x 1}
  - **Actual:** [{x 1}] (ns dropped) for #:p{x 1}; [#:_{x 1}] (symbol _/x kept) for #:p{_/x 1}

- **Tests:**
  - `test/meme/tools/clj/ast/equivalence_test.cljc` → **dispatch-equiv (EXTEND existing, lines 136-144)**
    - Assert: Add symbol-key namespaced-map sources to the doseq vector so the AST and cst-reader pipelines are pinned to AGREE — but since both were wrong in lockstep, ALSO add a NEW deftest `namespaced-map-symbol-keys-oracle` that asserts the ABSOLUTE correct value (not just AST==ref): use (ast-forms src) and (ref-forms src) helpers already in the file and assert each equals the oracle. New rows in dispatch-equiv: "#:my.ns{a 1 b 2}", "#:my.ns{_/a 1}", "#:my.ns{q/x 1}". New deftest namespaced-map-symbol-keys-oracle: (is (= '[{my.ns/a 1 my.ns/b 2}] (ast-forms "#:my.ns{a 1 b 2}"))) and the same for (ref-forms ...); (is (= '[{a 1}] (ast-forms "#:my.ns{_/a 1}"))) and ref-forms; this is the anchor that makes the twins un-driftable because it pins the value, not just the cross-pipeline equality.
    - Gating: none — symbol values are platform-identical; do not add #? branches for these rows
  - `test/meme/regression/reader_test.cljc` → **namespaced-map-symbol-keys-qualified (SAME new deftest as item 1)**
    - Assert: The lang/m1clj->forms assertions in that scar test exercise THIS lower.cljc path (m1clj->forms goes through ast.build/ast.lower). No separate deftest needed; the shared scar test covers both this and item 1.
    - Gating: none

- **Fix:** `src/meme/tools/clj/ast/lower.cljc` — qualify-key fn body inside lower-namespaced-map, lines 279-288

  Mirror the cst_reader fix, BUT preserve this file's use of `clojure.core/name` (it is fully-qualified here, line 284/287). New body:
          qualify-key (fn [k]
                        (cond
                          (and (keyword? k) (= "_" (namespace k)))
                          (keyword (clojure.core/name k))
                          (and (symbol? k) (= "_" (namespace k)))
                          (symbol (clojure.core/name k))
                          (and (keyword? k) (nil? (namespace k))
                               (not (str/blank? qual-ns)))
                          (keyword qual-ns (clojure.core/name k))
                          (and (symbol? k) (nil? (namespace k))
                               (not (str/blank? qual-ns)))
                          (symbol qual-ns (clojure.core/name k))
                          :else k))
  Keep the existing `_`-directive comment. No other lines change.

---

### stages walk-rc deferred-map qualifies keyword keys only (#?@-splice path)  — **HIGH**

- **Location:** src/meme/tools/clj/stages.cljc, inline cond inside the (forms/deferred-map? form) branch of walk-rc, lines 224-230 (branch starts line 213; outer blank-ns gate at line 219; keyword arms at 226-227, :else 228)
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.clj.stages :as stages] '[m1clj-lang.grammar :as grammar])
(defn ev [s] (:forms (-> {:source s :opts {:grammar grammar/grammar}} stages/step-parse stages/step-read stages/step-evaluate-reader-conditionals)))
(ev "#:p{#?@(:clj [x 1])}")
(ev "#:p{x 1 #?@(:clj [y 2])}")
```
  - **Expected:** [{p/x 1}] for #:p{#?@(:clj [x 1])}; [{p/x 1 p/y 2}] for the mixed case (matches Clojure with #:p{x 1 y 2})
  - **Actual:** [{x 1}] (ns dropped) for the splice; [{x 1, y 2}] (ns dropped on both) for the mixed case; #:p{#?@(:clj [_/x 1])} gives [#:_{x 1}] (symbol _/x kept)

- **Tests:**
  - `test/meme/regression/reader_test.cljc` → **splice-reader-conditional-in-namespaced-map (EXTEND existing, lines 593-601)**
    - Assert: Add a testing block for SYMBOL keys via #?@ splice, using the existing eval-rc-forms helper already used in that deftest. Platform-gate the source string with #?(:clj ... :cljs ...) exactly as the existing assertions do (lines 596-597). Add: (testing "#?@ completes a namespaced map; spliced SYMBOL keys are qualified" (is (= '[{foo/x 1 foo/a 1 foo/b 2}] (eval-rc-forms #?(:clj "#:foo{x 1 #?@(:clj [a 1 b 2])}" :cljs "#:foo{x 1 #?@(:cljs [a 1 b 2])}")))) (is (= '[{x 1}] (eval-rc-forms #?(:clj "#:foo{#?@(:clj [_/x 1])}" :cljs "#:foo{#?@(:cljs [_/x 1])}"))))). Use quoted symbol maps for expected. THIS gating IS required because the snippets select a platform branch in the #?@.
    - Gating: REQUIRED — #?(:clj "...:clj..." :cljs "...:cljs...") on each source string, matching existing rows at lines 596-597, 600-601

- **Fix:** `src/meme/tools/clj/stages.cljc` — inline cond inside the deferred-map? branch, lines 224-230

  Add symbol arms mirroring the keyword arms. Because entry is already gated by (if (str/blank? qual-ns) walked ...) at line 219, the bare-key arm here uses (nil? (namespace k)) WITHOUT a blank-ns guard — keep that for the symbol arm too. New mapcat fn body:
                    (mapcat (fn [[k v]]
                              [(cond
                                 (and (keyword? k) (= "_" (namespace k))) (keyword (name k))
                                 (and (symbol? k) (= "_" (namespace k))) (symbol (name k))
                                 (and (keyword? k) (nil? (namespace k))) (keyword qual-ns (name k))
                                 (and (symbol? k) (nil? (namespace k))) (symbol qual-ns (name k))
                                 :else k)
                               v])
                            (partition 2 walked))
  Keep the existing comment block above (lines 221-223). No other lines change.

---

## B7 - Anonymous-fn % bugs (eval-path nested-fn scoping + #() :clj-mode printer)

**Effort:** medium · **Items:** 4

**Root cause:** Two distinct defects, both rooted in the fact that the form-tier `%`-collection walker (`forms/walk-anon-fn-body`, forms.cljc:228-262) boundaries on ANY `(fn …)` form — its line-239 clause `(and (seq? form) (= 'fn (first form)))` treats a user-written `(fn …)` as a scope boundary and stops collecting `%`. The AST tier (lower.cljc `walk-anon-fn-body-ast`, lines 155-172) instead boundaries only on `CljAnonFn`, which never fires inside a valid `#()` (nested `#()` is structurally rejected at cst_reader.cljc:312-313 AND ast/build.cljc:308-309), so the AST path effectively walks the WHOLE body and gets scoping right — matching native Clojure.

(1) The DEFAULT eval pipeline (meme.tools.clj.run/run-string|run-file → stages/step-read → cst-reader/read-forms; run.clj:109-113, stages.cljc:121) lowers `#()` via cst_reader.cljc `:anon-fn` (lines 310-328), which uses the boundary-on-(fn) helpers `forms/find-invalid-percent-symbols` (line 320), `forms/walk-anon-fn-body forms/normalize-bare-percent` (line 325, also a redundant double-walk since normalize-bare-percent is itself a walker), and `forms/find-percent-params` (line 326). So a `%` inside a user `(fn …)` nested in an outer `#()` is left bare and the outer params come out empty → uncompilable. The AST-tier api fns (m1clj->forms, parser.api/clj->forms) route through build→lower and are CORRECT, hence the twin-path divergence. cst-reader lives in the SHARED meme.tools.clj.* backbone (not a guest), so one fix there covers m1clj/m2clj/clj.

(2) The printer's `:clj`-mode non-list-body branch lowers the body with ast-lower/ast->form but does NOT run forms/normalize-bare-percent before synthesizing params + (fn …), so bare `%` survives into emitted Clojure where `%` is only meaningful inside `#()` → uncompilable. The eval path normalizes (cst_reader line 325) so it is correct; the printer branch is the divergent one. Identical branch is copied into all three sovereign printers.

**Shared fix:** Finding 1 and Finding 2 do NOT share a single code change, but both rely on the same correct primitive: a `%`-walk that does NOT boundary on user `(fn …)`.

Sovereignty boundary is the key planning fact:
 - Finding 1 fix lives in the SHARED toolkit backbone (meme.tools.clj.forms + meme.tools.clj.cst-reader). cst-reader is meme.tools.clj.*, used by step-read for ALL guests — fixing it once fixes m1clj, m2clj, and clj. This is NOT a sovereignty violation: meme.tools.clj.* is explicitly the shared Clojure-surface tier per the root CLAUDE.md. Do NOT duplicate this fix per guest.
 - Finding 2 fix lives in the SOVEREIGN per-guest printers. The same buggy branch is independently copied into m1clj-lang/printer.cljc (571-576), m2clj-lang/printer.cljc (594-599), and clj-lang/printer.cljc (498-502). Per guest sovereignty each must be fixed SEPARATELY with the identical one-line change (wrap the lowered body in forms/normalize-bare-percent). Do NOT extract a shared helper across the three printers.

Do NOT change the semantics of forms/find-percent-params / forms/normalize-bare-percent / forms/walk-anon-fn-body — those deliberately skip nested `(fn …)` and the printer's restore/arity paths plus the existing tests forms_test/find-percent-params-skips-nested-fn (line 148-150) and forms_test/normalize-bare-percent-skips-nested-fn (line 174) assert that contract. For Finding 1, ADD new "deep" (non-skipping) variants alongside them and call those only from cst-reader's `:anon-fn`. The skips-nested-fn tests stay AS-IS (no update needed) — the answer to the batch note's question is: the fix lives at the cst-reader lowering layer with new helpers; find-percent-params semantics are unchanged.

Recommended new helpers in forms.cljc (mirror the existing trio but without the line-239 `(fn …)` boundary): a private `walk-anon-fn-body-deep` (copy of walk-anon-fn-body minus the first cond clause, so seqs always recurse), plus `find-percent-params-deep`, `find-invalid-percent-symbols-deep`, `normalize-bare-percent-deep` built on it. Verified prototype output: body `(reduce (fn [_ p] (parser %)) xs)` → params #{1}, normalized `(reduce (fn [_ p] (parser %1)) xs)`, fn-form `(fn [%1] (reduce (fn [_ p] (parser %1)) xs))` — matches native Clojure `(fn* [p1__#] (reduce (fn [_ p] (parser p1__#)) xs))`.

**Dependencies:** Independent of other batches; no ordering constraint against B-other. Internal ordering: Finding 1 and Finding 2 are independent edits and can land in either order. If both land together, note that the new forms.cljc deep helpers (Finding 1) are NOT reused by the printer fix (Finding 2) — Finding 2 reuses the EXISTING forms/normalize-bare-percent because a non-list `#()` body cannot contain a user `(fn …)` call (a call is a list), so the skip-vs-deep distinction is moot for the printer branch (verified). Keep them decoupled to respect printer sovereignty.

### Form-tier eval path (cst-reader :anon-fn) mis-scopes % inside a nested user (fn …) within #(); AST tier is correct — twin-path divergence  — **HIGH**

- **Location:** src/meme/tools/clj/cst_reader.cljc :anon-fn branch, lines 310-328 (specifically line 320 forms/find-invalid-percent-symbols, line 325 forms/walk-anon-fn-body forms/normalize-bare-percent, line 326 forms/find-percent-params). Buggy primitive: src/meme/tools/clj/forms.cljc walk-anon-fn-body line 239 `(and (seq? form) (= 'fn (first form)))`. Correct twin: src/meme/tools/clj/ast/lower.cljc walk-anon-fn-body-ast lines 155-172 (boundary on CljAnonFn only). Eval path wiring: src/meme/tools/clj/run.clj lines 109-113, src/meme/tools/clj/stages.cljc line 121.
- **Reproduce** (eval-pipeline):
```clojure
(require '[meme.tools.clj.cst-reader :as cr] '[meme.tools.parser :as p] '[m1clj-lang.grammar :as g])
;; THE EVAL PATH (step-read uses cst-reader/read-forms):
(cr/read-forms (p/parse "#(reduce fn([_ p] parser(%)) xs)" g/grammar) nil)
;; Compare the AST/api path which is correct:
(require '[m1clj-lang.api :as m])
(m/m1clj->forms "#(reduce fn([_ p] parser(%)) xs)")
```
  - **Expected:** Both paths bind % to the OUTER #() param, matching native Clojure: [(fn [%1] (reduce (fn [_ p] (parser %1)) xs))]  (native: (fn* [p1__#] (reduce (fn [_ p] (parser p1__#)) xs)))
  - **Actual:** Eval path (cst-reader): [(fn [] (do reduce (fn [_ p] (parser %)) xs))] — empty param vector [], bare % left unbound (uncompilable; % only valid inside #()). AST/api path: [(fn [%1] (reduce (fn [_ p] (parser %1)) xs))] — correct. Divergence confirmed.

- **Tests:**
  - `test/meme/tools/clj/ast/equivalence_test.cljc` → **anon-fn-nested-user-fn-equiv**
    - Assert: Use the file's existing check-equiv helper (runs ref-forms=cst-reader path AND ast-forms=AST path and asserts forms= equality). doseq over srcs ["#(reduce fn([_ p] parser(%)) xs)" "#(reduce fn([_ p] conj(p %)) [])" "#(map fn([x] inc(%1)) coll)"]; (testing src (check-equiv src)). This currently FAILS (ref vs ast diverge) and passes after the fix — the canonical scar for the twin-path divergence. Additionally add one direct-value assertion: (is (= '[(fn [%1] (reduce (fn [_ p] (parser %1)) xs))] (ref-forms "#(reduce fn([_ p] parser(%)) xs)"))) to pin the concrete corrected form, not just ref/ast agreement.
    - Gating: None — pure-form pipeline, runs on JVM/bb/CLJS. No host interop. (File already has #?(:clj …) only for the regex/BigInt cases; this test needs none.)
  - `test/meme/tools/clj/forms_test.cljc` → **find-percent-params-deep-walks-nested-fn**
    - Assert: Pin the NEW non-skipping helpers' contract distinct from the skipping ones. (is (= #{1} (forms/find-percent-params-deep '(+ %1 (fn [x] %2))))) NOTE: deep should still NOT count %2 here? — CAREFUL: %2 inside the inner (fn …) DOES belong to the OUTER #() per Clojure semantics, so deep MUST collect it: assert (is (= #{1 2} (forms/find-percent-params-deep '(+ %1 (fn [x] %2))))). Contrast immediately below with the unchanged skipping helper to document the divergence: (is (= #{1} (forms/find-percent-params '(+ %1 (fn [x] %2))))). Also (is (= '(+ %1 (fn [x] %1)) (forms/normalize-bare-percent-deep '(+ % (fn [x] %))))) vs the skipping (is (= '(+ %1 (fn [x] %)) (forms/normalize-bare-percent '(+ % (fn [x] %))))).
    - Gating: None — pure form helpers. Runs on all platforms.

- **Fix:** `src/meme/tools/clj/forms.cljc + src/meme/tools/clj/cst_reader.cljc` — forms.cljc: add new helpers after the existing trio (after normalize-bare-percent, ~line 294). cst_reader.cljc: :anon-fn branch lines 320, 325, 326.

  In forms.cljc add a private non-skipping walker `walk-anon-fn-body-deep` — an exact copy of walk-anon-fn-body (lines 228-262) MINUS the first cond clause (the line-239 `(and (seq? form) (= 'fn (first form))) (f form)` boundary) so seqs always recurse via the generic `(seq? form)` branch. Then define public `find-percent-params-deep`, `find-invalid-percent-symbols-deep`, `normalize-bare-percent-deep` as copies of their skipping counterparts (lines 264-294) but built on walk-anon-fn-body-deep. In cst_reader.cljc :anon-fn: line 320 `forms/find-invalid-percent-symbols` → `forms/find-invalid-percent-symbols-deep`; line 325 replace the double-walk `(forms/walk-anon-fn-body forms/normalize-bare-percent body-form)` with `(forms/normalize-bare-percent-deep body-form)` (also fixes the pre-existing redundant double-walk); line 326 `forms/find-percent-params` → `forms/find-percent-params-deep`. Rationale: nested #() is already rejected (cst_reader:312-313), so any nested (fn …) inside an #() body is a USER fn whose % belongs to the enclosing #() — deep-walking is exactly Clojure's scoping and matches the AST tier. Do NOT touch the existing skipping helpers (printer + forms_test skips-nested-fn tests depend on them).

---

### m1clj-lang printer :clj-mode non-list anon-fn body emits uncompilable bare % (e.g. #(%) → (fn [%1] %))  — **HIGH**

- **Location:** m1clj-lang/src/m1clj_lang/printer.cljc CljAnonFn branch, :clj-mode non-list-body cond clause lines 571-576 (line 572 `(ast-lower/ast->form body)` produces body-form with bare %; lines 573-575 synthesize params and (fn …) without normalizing).
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as m])
(m/m1clj->clj "#(%)")
(m/m1clj->clj "#([%])")  ; broader: vector body also affected
;; compile check:
(eval (read-string (m/m1clj->clj "#(%)")))
```
  - **Expected:** Compilable Clojure equivalent to native #() semantics: "(fn [%1] %1)" for #(%) and "(fn [%1] [%1])" for #([%]). (Eval path m/m1clj->forms already yields (fn [%1] %1).)
  - **Actual:** m1clj->clj "#(%)" => "(fn [%1] %)" and m1clj->clj "#([%])" => "(fn [%1] [%])" — bare % survives; (eval (read-string "(fn [%1] %)")) throws Syntax error (% unresolvable outside #()). Confirmed broader than #(%): any non-list body (symbol, vector, map, set, sugar) containing bare % is corrupted.

- **Tests:**
  - `test/meme/regression/emit_test.cljc` → **anon-fn-clj-mode-bare-percent-normalized**
    - Assert: `lang` alias (m1clj-lang.api) already required. (testing "#(%) :clj mode emits compilable (fn [%1] %1)" (is (= "(fn [%1] %1)" (lang/m1clj->clj "#(%)"))) #?(:clj (is (fn? (eval (read-string (lang/m1clj->clj "#(%)"))))))). Add broader cases: (is (= "(fn [%1] [%1])" (lang/m1clj->clj "#([%])"))) and (is (= "(fn [%1 %2] %2)" (lang/m1clj->clj "#(%2)"))). Behavioral identity to native: #?(:clj (is (= ((eval (read-string (lang/m1clj->clj "#(%)"))) 42) ((eval (read-string "#(%)")) 42)))) — both must return 42 (identity).
    - Gating: The (eval (read-string …)) compile/behavior assertions MUST be wrapped #?(:clj …) — eval of arbitrary forms is JVM/bb only; CLJS has no runtime eval here. The pure string-equality assertions (= "(fn [%1] %1)" …) are unguarded (printer is .cljc, runs everywhere).

- **Fix:** `m1clj-lang/src/m1clj_lang/printer.cljc` — CljAnonFn branch, :clj-mode non-list-body clause, line 572

  Wrap the lowered body in forms/normalize-bare-percent before computing params: change `body-form (ast-lower/ast->form body)` to `body-form (forms/normalize-bare-percent (ast-lower/ast->form body))`. `forms` (meme.tools.clj.forms) is already required (printer.cljc require list). This mirrors the eval path's normalization. The skipping (non-deep) helper is correct here because a non-list #() body cannot contain a user (fn …) call (a call is a list), so there is no nested-fn to worry about — verified. lines 573-575 (find-percent-params/build-anon-fn-params/fn-form) then see %1 instead of bare %.

---

### m2clj-lang printer :clj-mode non-list anon-fn body emits uncompilable bare % (sovereign copy of the same bug)  — **HIGH**

- **Location:** m2clj-lang/src/m2clj_lang/printer.cljc CljAnonFn branch, :clj-mode non-list-body cond clause lines 594-599 (line 595 `(ast-lower/ast->form body)`).
- **Reproduce** (unit-repl):
```clojure
(require '[m2clj-lang.api :as m2])
(m2/m2clj->clj "#(%)")
#?(:clj (eval (read-string (m2/m2clj->clj "#(%)"))))
```
  - **Expected:** "(fn [%1] %1)" — compilable, identity fn.
  - **Actual:** "(fn [%1] %)" — confirmed via (m2/m2clj->clj "#(%)"); bare % uncompilable. Identical to the m1clj bug (sovereign copy).

- **Tests:**
  - `m2clj-lang/test/m2clj_lang/printer_test.cljc` → **anon-fn-clj-mode-bare-percent-normalized**
    - Assert: (is (= "(fn [%1] %1)" (m2/m2clj->clj "#(%)"))); (is (= "(fn [%1] [%1])" (m2/m2clj->clj "#([%])"))); #?(:clj (is (= ((eval (read-string (m2/m2clj->clj "#(%)"))) 7) 7))). Use whatever m2clj api alias the file already establishes (m2clj-lang.api as m2 or lang); read the ns form first to match.
    - Gating: eval-based compile/behavior assertions wrapped #?(:clj …); pure string-equality assertions unguarded.

- **Fix:** `m2clj-lang/src/m2clj_lang/printer.cljc` — CljAnonFn branch, :clj-mode non-list-body clause, line 595

  Change `body-form (ast-lower/ast->form body)` to `body-form (forms/normalize-bare-percent (ast-lower/ast->form body))`. `forms` already required. SEPARATE edit from m1clj per guest sovereignty — do not extract a shared helper.

---

### clj-lang printer :clj non-list anon-fn body emits uncompilable bare % (sovereign copy; clj-lang's primary output IS native Clojure, so this is its core path)  — **HIGH**

- **Location:** clj-lang/src/clj_lang/printer.cljc CljAnonFn branch, non-list-body else clause lines 498-502 (line 498 `(ast-lower/ast->form body)`). Note clj-lang's printer has no `(= mode :clj)` gate — it always emits Clojure, so the branch is the plain else of the CljList check at line 490.
- **Reproduce** (format-roundtrip):
```clojure
(require '[clj-lang.api :as c] '[meme.tools.clj.parser.api :as pa])
;; clj-lang formats native .clj; format-clj on #(%):
(c/format-clj "#(%)" nil)  ; or whatever the public format entry is (read api.cljc: format-clj / to-clj)
#?(:clj (eval (read-string (c/format-clj "#(%)" nil))))
```
  - **Expected:** A compilable rendering of #(%) — either "#(%)" preserved or "(fn [%1] %1)"; never "(fn [%1] %)".
  - **Actual:** The non-list-body branch (lines 498-502) builds `(fn fn-params body-form)` with body-form still bare % → "(fn [%1] %)", uncompilable. (clj-lang surface input #(%) hits CljAnonFn with non-list body % symbol.) Confirmed structurally identical to m1clj/m2clj; verify the exact rendered string against the file's public formatter entry when writing the test.

- **Tests:**
  - `clj-lang/test/clj_lang/printer_test.cljc` → **anon-fn-bare-percent-normalized**
    - Assert: Read clj-lang/src/clj_lang/api.cljc first for the public formatter entry (format-clj / to-clj) and the test file's existing alias. Assert the rendered string for #(%) is compilable: it must NOT equal "(fn [%1] %)"; assert it equals the chosen canonical ("(fn [%1] %1)" after the fix). #?(:clj (is (fn? (eval (read-string <rendered>))))). Also #(%2) and #([%]) cases. If clj-lang has a vendor cross-check parity baseline, sanity that this doesn't regress it (the inputs here are anon-fn non-list bodies, rare in vendored libs).
    - Gating: eval assertions #?(:clj …); string-equality unguarded.

- **Fix:** `clj-lang/src/clj_lang/printer.cljc` — CljAnonFn branch, non-list-body else clause, line 498

  Change `body-form (ast-lower/ast->form body)` to `body-form (forms/normalize-bare-percent (ast-lower/ast->form body))`. Confirm `forms` (meme.tools.clj.forms) is in clj-lang/printer.cljc requires; if not, add it. SEPARATE edit per guest sovereignty.

---

## B8 — Clojure-fidelity & platform leaf fixes (accepts-what-Clojure-rejects + EOF/incomplete + CLJS branches)

**Effort:** medium · **Items:** 7

**Root cause:** No single root cause — this batch is seven independent leaf defects in the Clojure-surface commons (meme.tools.clj.*), each a place where meme-clj's native resolution/scanning diverges from Clojure's reader, mishandles EOF-mid-token (classifying continuation cases as :invalid/:complete instead of :incomplete), or diverges JVM-vs-CLJS. They share only a theme (fidelity/platform leaves), not a fix. Confirmed empirically against `clojure -M` read-string and against `meme.tools.clj.repl/input-state`:
(a) resolve.cljc resolve-string line 59: an escaped-quote-at-EOF token like `"abc\"` (raw token's last char IS the escaped `"`, so the top "Unterminated string literal" guard at L42-44 passes) reaches the escape loop and at the trailing `\` (inc i == len) throws "Unterminated escape sequence in string" with PLAIN loc (no :incomplete). input-state therefore returns :invalid; Clojure raises "EOF while reading string" (a continuation). Verified: `"abc\"` and `"\"` → :invalid, both should be :incomplete.
(b) lex.cljc consume-char-literal \o branch (L154-176): the octal run loop caps at 3 digits `(< cnt 3)`; the trailing-consume only fires for a following DECIMAL 8/9 (L167-169). A 4th OCTAL digit 0-7 is uncovered, so `\o0000` consumes `\o000` (valid NUL char) and leaves a separate `0` number — two forms. Clojure rejects: "Invalid octal escape sequence length: 4". Verified: `\o0000` → [CljRaw \^@ + 0].
(c) forms.cljc percent-param-type L203: regex `#"0*[1-9]\d*"` lets a leading-zero arg literal like `%020`/`%01` parse (the `0*` prefix), returning 20/1; Clojure rejects ("arg literal must be %, %& or %integer"). Verified percent-param-type('%020) => 20, invalid? => false.
(d) expander.cljc: neither expand-syntax-quotes (L239-298) nor check-no-leftover-unquotes! (L300-323) has a tagged-literal? branch (unlike walk-rc/walk-anon-fn-body), so a leftover `~`/`~@` record sitting in a tagged literal's :form (outside any syntax-quote) hits the :else and survives both passes. Verified: `#foo ~bar` reads to #foo{CljUnquote bar} and expand-forms returns it UNCHANGED (a raw CljUnquote leaking into eval), whereas bare `~bar` and `[~bar]` correctly throw "Unquote (~) not in syntax-quote".
(e) parser/parselets.cljc discard branch (L141-147): at EOF the target `(parse-expr engine 0)` returns an :error{:message "Unexpected end of input"} node, but cst-reader's :discard branch (cst_reader.cljc L300-302) returns nil unconditionally (never reads :form) and read-forms filters discard nodes — so the EOF error is swallowed. `#_` at EOF → :complete; Clojure raises "EOF while reading". Verified: input-state("#_") => :complete.
(f) lex.cljc whitespace-char? (L22-36): JVM delegates to Character/isWhitespace, which returns true for the C0 information separators U+001C–U+001F (and Clojure's reader splits `a<U+001C>b` into two symbols). The hand-rolled :cljs branch (L33-36) omits 0x1C–0x1F, so on CLJS those chars are NOT whitespace — a JVM/CLJS divergence. Canonical behavior = match JVM/Clojure (treat as whitespace).
(g) expander.cljc expand-sq self-quote branch (L221-224): `(instance? java.util.regex.Pattern form)` is :clj-only; on CLJS a regex literal resolves to a js/RegExp (resolve.cljc L393) and falls to :else (self-quoting `form`) instead of `(quote form)`. Clojure (JVM) reads `` `#"foo" `` as `(quote #"foo")` — verified. CLJS diverges (emits the bare regex).

**Shared fix:** No items share a code change — each is a separate one-to-three-line edit, so there is NO shared-fix consolidation. Two grouping notes only: (1) items (a) and (e) are both "EOF-mid-token must be :incomplete, not :invalid/:complete" and rely on the same downstream mechanism — cst-reader's :error branch (cst_reader.cljc L394-396) sniffs "end of input"/"Unexpected end" to tag :incomplete, and resolve.cljc's loc-assoc pattern (already used at L44, L390) — so the FIX SHAPE is the same idiom in both, but the edits are in different files/functions. (2) All five source edits are in shared `meme.tools.clj.*` commons (resolve.cljc, lex.cljc, forms.cljc, expander.cljc, parser/parselets.cljc), NOT in any guest tree — verified the guest-side references (m1clj-lang.lexlets, *.grammar) merely `def`-alias/reference the commons, so each fix lands once and all guests (m1clj/m2clj/clj) inherit it. This does NOT violate guest sovereignty: these are toolkit-tier functions, not per-guest copies. Do not "fix per guest". The cst-reader :discard branch (cst_reader.cljc L300-302) is the alternative fix site for (e) but the finding's recommendation (and the cleaner fix) is at the parselet so the discard CST node itself carries the EOF signal, mirroring the existing bare-#-at-EOF parselet at parselets.cljc L97-104.

**Dependencies:** Independent of all other batches — these are isolated leaf fixes in commons with no overlap with printer/formatter/AST/registry/CLI work. Ordering within the batch is free (no edit touches the same function as another). One cross-file awareness: items (a) and (e) depend on cst-reader's existing :error→:incomplete sniffing (cst_reader.cljc L394-396) staying intact; if any other batch rewrites that sniffing, (a)/(e) must re-verify. No test-file collisions with other batches: scan_test/reader_test/expander_test/repl_test deftests added here are new names. Recommend landing the two CLJS-divergence items (f, g) together with a single `bb test-cljs` run to amortize the slow ClojureScript build.

### resolve-string: escaped-quote-at-EOF (e.g. "abc\") throws without :incomplete, so REPL classifies continuation input as :invalid  — **HIGH**

- **Location:** src/meme/tools/clj/resolve.cljc line 59 (in resolve-string, the `(>= (inc i) len)` escape-EOF branch). The top-of-fn guard at L42-44 already uses the `(assoc loc :incomplete true)` idiom for the unterminated-string case.
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.clj.repl :as repl] '[m1clj-lang.grammar :as g] '[meme.tools.clj.resolve :as r])
(let [s (str \" "abc" \\ \")]  ; raw token = "abc\"  (escaped quote at end)
  (println (repl/input-state s {:grammar g/grammar}))
  (try (r/resolve-string s {:line 1 :col 1}) (catch Throwable t (pr-str (ex-data t)))))
```
  - **Expected:** :incomplete  (ex-data has :incomplete true) — matches Clojure's "EOF while reading string"
  - **Actual:** :invalid  (ex-data {:line 1 :col 1} — no :incomplete); resolve-string msg "Unterminated escape sequence in string"

- **Tests:**
  - `test/meme/regression/scan_test.cljc` → **eof-after-backslash-in-string-regex-incomplete (EXTEND existing deftest, currently only asserts a :string/:regex token is produced)**
    - Assert: Add: a raw string token ending in an escaped quote at EOF tags ex-data :incomplete. Build the token via char codes to avoid escaping confusion: (let [s (str \" "abc" \\ \")] (let [e (try (lang/m1clj->forms s) (catch #?(:clj Exception :cljs :default) e e))] (is (true? (:incomplete (ex-data e)))))). Also assert the lone case (str \" \\ \") is :incomplete. Cross-assert via stages: same for `(repl/input-state ...)` is not available here (scan_test has no repl require) — keep this to ex-data only; the input-state assertion lives in repl_test.
    - Gating: None — resolve-string and the escape loop are .cljc and run on JVM/bb/CLJS identically. Use #?(:clj Exception :cljs :default) in the catch (the file's established idiom).
  - `m1clj-lang/test/m1clj_lang/repl_test.clj` → **input-state-incomplete-strings (EXTEND existing deftest at line 72)**
    - Assert: Add: (testing "string ending in escaped quote at EOF is :incomplete" (is (= :incomplete (input-state (str \" "abc" \\ \"))))) and the lone-escaped-quote case (is (= :incomplete (input-state (str \" \\ \")))). This pins the end-user-visible REPL behavior (the bug's real symptom).
    - Gating: None needed — repl_test.clj is JVM-only (.clj) and JVM-gated by file extension.

- **Fix:** `src/meme/tools/clj/resolve.cljc` — resolve-string, line 59: `(errors/meme-error "Unterminated escape sequence in string" loc)`

  Assoc :incomplete onto loc, because a trailing backslash with no following char can only arise from EOF mid-escape (the scanner only reaches this branch when the raw token's last two chars were a consumed escaped quote): change to `(errors/meme-error "Unterminated escape sequence in string" (assoc loc :incomplete true))`. This mirrors the existing L44 unterminated-string and L390 unterminated-regex patterns, and lets repl/input-state classify it :incomplete (continuation) instead of :invalid.

---

### consume-char-literal \o branch: a 4th octal digit (\o0000) is split into a 3-digit char + a number instead of being consumed and rejected  — **MEDIUM**

- **Location:** src/meme/tools/clj/lex.cljc consume-char-literal, \o branch at lines 154-176 (octal-run loop caps at `(< cnt 3)` L156; the trailing-consume at L167-169 only fires for a following decimal 8/9, not a 4th octal digit). resolve.cljc's \o resolve branch (L163-171) only matches name-part length 2-4 (1-3 octal digits), so a fully-consumed `\o0000` (name-part "o0000", len 5) falls to :else → "Invalid character literal".
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.clj.stages :as stages] '[m1clj-lang.grammar :as g])
(:forms (stages/run (str \\ "o0000") {:grammar g/grammar}))
```
  - **Expected:** a thrown error (Clojure: "Invalid octal escape sequence length: 4")
  - **Actual:** [#meme.tools.clj.forms.CljRaw{:value \^@ :raw "\o000"} 0]  — two forms: octal-NUL char + the number 0

- **Tests:**
  - `test/meme/regression/scan_test.cljc` → **octal-char-literal-overlength-rejected (NEW deftest; place adjacent to char-literal-trailing-alphanumerics-rejected at L577)**
    - Assert: (is (thrown-with-msg? Exception #"Invalid character literal" (lang/m1clj->forms (str \\ "o0000")))). Add a longer case (str \\ "o7777") (also length>3) → thrown. Add a NEGATIVE regression: valid 3-digit octal still works and is a single form: (is (= 1 (count (lang/m1clj->forms (str \\ "o377"))))) and (is (= \^? ...)) — assert the value is the char (Integer 0377). Also keep the already-covered 8-follow-on case green: (is (thrown-with-msg? Exception #"Invalid octal character" (lang/m1clj->forms (str \\ "o18")))).
    - Gating: Wrap the whole deftest in #?(:clj (deftest ...)) — octal CHAR literals are JVM-only (resolve-char's \o branch is #?@(:clj [...]); on CLJS \o000 already falls to :else). Mirror the existing #?(:clj (deftest empty-hex-literal-clean-error ...)) at scan_test L794.

- **Fix:** `src/meme/tools/clj/lex.cljc` — consume-char-literal, \o branch, the trailing-consume conditional at lines 167-176 (the `(if (and (< oct-end len) <decimal-8-or-9?>) <consume-digit-run> oct-end)`)

  Broaden the trailing-consume trigger so a 4th OCTAL digit (or any decimal digit) following a 3-octal-digit run is also consumed, pushing the over-length run into resolve-char (which rejects length>3). Concretely, change the trigger predicate at L167-169 from only-8/9 `(and (>= c 0x38) (<= c 0x39))` to any decimal digit `(and (>= c 0x30) (<= c 0x39))`. The existing digit-run loop at L170-175 already consumes the contiguous 0x30-0x39 run, so no further change is needed there. After this, `\o0000` consumes the whole token, name-part becomes "o0000" (len 5), which falls through resolve-char's length-2-4 \o guard to :else → "Invalid character literal". Verify `\o18` (already-covered 8-follow-on) is unaffected and `\o377`/`\og` (letter, no octal digits) keep current behavior.

---

### percent-param-type accepts leading-zero arg literals (%020, %01) that Clojure rejects  — **MEDIUM**

- **Location:** src/meme/tools/clj/forms.cljc percent-param-type, line 203: `(re-matches #"0*[1-9]\d*" (subs n 1))`. invalid-percent-symbol? (L217-226) flags anything that starts with % (len>1, not %&) for which percent-param-type returns nil; cst_reader.cljc L320-324 turns that into "Invalid % parameter" inside #().
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.clj.forms :as forms])
[(forms/percent-param-type (symbol "%020")) (forms/invalid-percent-symbol? (symbol "%020"))]
```
  - **Expected:** [nil true]  (so #(inc %020) throws "Invalid % parameter"; Clojure: "arg literal must be %, %& or %integer")
  - **Actual:** [20 false]  (%020 silently accepted as %20)

- **Tests:**
  - `test/meme/regression/reader_test.cljc` → **leading-zero-percent-param-rejected (NEW deftest; place adjacent to percent-params-in-tagged-literals at L54 / mirror percent-param-bounds in scan_test)**
    - Assert: (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Invalid % parameter" (lang/m1clj->forms "#(inc %020)"))). Add (is (thrown-with-msg? ... #"Invalid % parameter" (lang/m1clj->forms "#(%01)"))). Add NEGATIVE regressions to prevent over-correction: %1..%9 and %20 still valid — (is (some? (lang/m1clj->forms "#(%1)"))), (is (some? (lang/m1clj->forms "#(%20)"))). Optionally add a direct forms-level assert: (is (nil? (forms/percent-param-type (symbol "%020")))) and (is (forms/invalid-percent-symbol? (symbol "%020"))).
    - Gating: None — forms.cljc is .cljc, behavior identical across platforms. Use #?(:clj Exception :cljs js/Error) in thrown-with-msg? (the file's established idiom).

- **Fix:** `src/meme/tools/clj/forms.cljc` — percent-param-type, line 203: the regex `#"0*[1-9]\d*"`

  Drop the leading-zero-tolerant prefix: change `#"0*[1-9]\d*"` to `#"[1-9]\d*"`. Then %020/%01 no longer match → percent-param-type returns nil → invalid-percent-symbol? returns true → cst-reader raises "Invalid % parameter". %1..%20 are unaffected (they have no leading zero); the <=12-char and <=20 caps at L202/L206 still apply afterward.

---

### expander: leftover ~/~@ inside a tagged-literal interior escapes both expand-syntax-quotes and check-no-leftover-unquotes! (no tagged-literal? branch)  — **MEDIUM**

- **Location:** src/meme/tools/clj/expander.cljc — expand-syntax-quotes (L239-298) has branches for raw/auto-kw/syntax-quote/unquote/unquote-splicing/reader-cond/seq/vector/map/set but no tagged-literal? branch (a TaggedLiteral satisfies none of map?/seq?/vector?/set?, verified, so it hits :else L298 and is returned unchanged); check-no-leftover-unquotes! (L300-323) likewise has no tagged-literal? branch. Compare forms.cljc walk-anon-fn-body L259-260 which DOES handle tagged literals via portable (:tag/:form) access.
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.clj.stages :as stages] '[meme.tools.clj.expander :as exp] '[m1clj-lang.grammar :as g])
(exp/expand-forms (:forms (stages/run "#foo ~bar" {:grammar g/grammar})) {})
```
  - **Expected:** throws "Unquote (~) not in syntax-quote" (same as bare ~bar and [~bar], which DO throw)
  - **Actual:** [#foo #meme.tools.clj.forms.CljUnquote{:form bar}]  — the CljUnquote record leaks unchanged into eval

- **Tests:**
  - `test/meme/tools/clj/expander_test.cljc` → **unquote-inside-tagged-literal-detected-during-expansion (NEW deftest; model it on unquote-inside-rc-detected-during-expansion at L371)**
    - Assert: Record-construction path (portable, primary): (let [tl (tagged-literal 'foo (forms/->CljUnquote 'x))] (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unquote .~." (expander/expand-forms [tl])))). Same for ->CljUnquoteSplicing with #"Unquote-splicing .~@.". Source path (cross-check, JVM/bb-friendly via lang/m1clj->forms): (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Unquote" (expander/expand-forms (lang/m1clj->forms "#foo ~bar")))) and the nested-in-vector variant "#foo [~bar]". Add a POSITIVE regression so the fix doesn't break valid tagged literals inside syntax-quote: (is (some? (expander/expand-forms (lang/m1clj->forms "`#foo [a b]")))).
    - Gating: None for the record-construction path (portable). The lang/m1clj->forms source path is also .cljc-safe. Use #?(:clj Exception :cljs js/Error).

- **Fix:** `src/meme/tools/clj/expander.cljc` — two spots: (1) expand-syntax-quotes (L239-298) — add a `(tagged-literal? form)` branch before the :else; (2) check-no-leftover-unquotes! (L300-323) — add a `(tagged-literal? form)` branch before :else.

  In expand-syntax-quotes add: `(tagged-literal? form) (tagged-literal (:tag form) (expand-syntax-quotes (:form form) opts))` — recursing into :form makes a bare ~/~@ in the interior hit the existing unquote?/unquote-splicing? branches (L260-274) which throw "Unquote (~) not in syntax-quote" when :inside-sq is unset. In check-no-leftover-unquotes! add: `(tagged-literal? form) (check-no-leftover-unquotes! (:form form))` as a defense-in-depth backstop for unquotes that survive expansion. Use PORTABLE keyword access (:tag / :form) and the clojure.core `tagged-literal`/`tagged-literal?` (auto-referred in cljc), exactly as forms.cljc walk-anon-fn-body L259-260 does — do NOT use .-tag/.-form host interop (crashes under bb GraalVM). Branch placement is free vs map? since TaggedLiteral does not satisfy map? (verified).

---

### Lone #_ discard at EOF returns :complete/nil instead of :incomplete (Clojure: EOF while reading)  — **LOW**

- **Location:** src/meme/tools/clj/parser/parselets.cljc — discard branch in make-dispatch-scanlet, lines 128-147 (target parsed at L143 `(pratt/parse-expr engine 0)`). At EOF parse-expr returns cst :error{:message "Unexpected end of input"} (parser.cljc L448-449), but cst_reader.cljc's :discard branch (L300-302) returns nil without ever reading :form, and read-forms (L411-415) filters discard nodes — so the EOF error is swallowed.
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.clj.repl :as repl] '[m1clj-lang.grammar :as g])
(repl/input-state "#_" {:grammar g/grammar})
```
  - **Expected:** :incomplete  (Clojure read-string "#_" → "EOF while reading")
  - **Actual:** :complete

- **Tests:**
  - `test/meme/regression/scan_test.cljc` → **discard-at-eof-incomplete (NEW deftest; place near lone-backslash-at-eof / bare-hash-at-eof at L120-138)**
    - Assert: (let [e (try (lang/m1clj->forms "#_") (catch #?(:clj Exception :cljs :default) e e))] (is (some? e)) (is (re-find #"end of input" (ex-message e))) (is (true? (:incomplete (ex-data e))))). Add the trailing-whitespace variant "#_ " (also incomplete). NEGATIVE regression (no over-reach): "#_foo" stays complete — (is (= '[] (lang/m1clj->forms "#_foo"))); and "1 #_ 2" still discards the 2 — (is (= '[1] (lang/m1clj->forms "1 #_ 2"))).
    - Gating: None — parselets/parser are .cljc, EOF handling is platform-identical. Use #?(:clj Exception :cljs :default) catch.
  - `m1clj-lang/test/m1clj_lang/repl_test.clj` → **input-state-incomplete (EXTEND existing deftest at line 56; it already covers bare # and lone \\)**
    - Assert: Add: (testing "lone #_ discard at EOF is incomplete" (is (= :incomplete (input-state "#_")))). Keep the existing L52 assertion green: (= :complete (input-state "#_foo")) — discard WITH a target stays complete.
    - Gating: None — repl_test.clj is JVM-only by extension.

- **Fix:** `src/meme/tools/clj/parser/parselets.cljc` — discard branch in make-dispatch-scanlet, the final clause at lines 141-147 (the let that parses `discarded-forms` + `form` and emits `(pratt/cst :discard ...)`).

  Before parsing the final target form (or right after, checking the engine state), detect a missing target at EOF and emit an :error CST node carrying the EOF message so cst-reader's :error branch (cst_reader.cljc L394-396) tags ex-data :incomplete — exactly as the bare-#-at-EOF path does at parselets.cljc L97-104. Concretely: at L141-143, after computing discarded-forms, do `(pratt/skip-trivia! engine)` then `(if (pratt/eof? engine) (let [tok (pratt/make-token! engine :invalid (pratt/cursor engine))] (pratt/cst :error {:token tok :message "Unexpected end of input after #_"})) <existing: parse form and emit :discard>)`. This keeps CST losslessness for the normal discard case and routes the trailing-#_ case to the :incomplete error. (Alternative site — making cst-reader's :discard branch read :form and rethrow an :error child — is messier because read-forms filters discard nodes upstream; prefer the parselet fix.)

---

### whitespace-char? diverges JVM vs CLJS for C0 information separators U+001C–U+001F  — **LOW**

- **Location:** src/meme/tools/clj/lex.cljc whitespace-char?, lines 22-36. JVM path L30-32 delegates to Character/isWhitespace, which returns true for 0x1C-0x1F (confirmed; Clojure's reader also splits `a<U+001C>b` into two symbols). The :cljs path L33-36 only covers 0x2000-0x2006, 0x2008-0x200A, 0x1680, 0x205F, 0x3000 — omits 0x1C-0x1F, so CLJS returns false for them.
- **Reproduce** (unit-repl):
```clojure
; JVM (current): (require '[meme.tools.clj.lex :as lex]) (lex/whitespace-char? (char 0x1C)) => true
; CLJS (current): (lex/whitespace-char? "") => false   ; DIVERGES
; Cross-check Clojure reader: (read-string (str "[a" (char 0x1C) "b]")) => [a b]  (split)
```
  - **Expected:** both platforms return true for U+001C..U+001F (canonical = match JVM/Clojure)
  - **Actual:** JVM true, CLJS false

- **Tests:**
  - `test/meme/regression/scan_test.cljc` → **c0-info-separators-are-whitespace (NEW deftest; model on figure-space-is-whitespace at L811)**
    - Assert: For each c in [0x1C 0x1D 0x1E 0x1F]: (is (= '[a b] (lang/m1clj->forms (str "a" (char c) "b")))) — asserting the separator splits two symbols rather than joining them. Run on BOTH platforms (no gating) so the test fails on CLJS until the :cljs branch is fixed, then passes on both. (char c) is portable here since these are BMP scalars; on CLJS (char 0x1C) yields the single-char string.
    - Gating: None — intentionally UN-gated so it asserts cross-platform agreement (the whole point of item f). It currently passes on JVM and fails on CLJS; after the fix it passes on both. Run via `bb test-cljs` to confirm the CLJS branch.

- **Fix:** `src/meme/tools/clj/lex.cljc` — whitespace-char?, the :cljs branch of the inner `or` at lines 33-36

  Add the C0 information-separator range to the :cljs branch so CLJS matches JVM/Clojure: insert `(<= 0x1C c 0x1F)` into the :cljs `or` (e.g. as the first clause). The JVM branch already covers these via Character/isWhitespace, so no JVM change. Do NOT also add a no-break-space etc.; scope strictly to 0x1C-0x1F to match the confirmed Character.isWhitespace set without touching unrelated ranges.

---

### Regex inside syntax-quote has no :cljs js/RegExp branch — CLJS self-quotes the regex instead of emitting (quote re) like JVM  — **LOW**

- **Location:** src/meme/tools/clj/expander.cljc expand-sq, the self-quote branch at lines 221-224: `(or (nil? form) (true? form) (false? form) #?(:clj (instance? java.util.regex.Pattern form))) → (list 'quote form)`. The :clj-only Pattern check means on CLJS a regex (js/RegExp, per resolve.cljc L393) falls to :else L227 (self-quoting). Clojure JVM reads `` `#"foo" `` as `(quote #"foo")` (verified via read-string).
- **Reproduce** (unit-repl):
```clojure
; JVM: (read-string "`#\"foo\"") => (quote #"foo")  and meme expander emits the same
; CLJS: expand-forms of (lang/m1clj->forms "`#\"foo\"") yields the bare regex (self-quoted), not (quote re)
```
  - **Expected:** both platforms: a (quote <regex>) form (or at minimum the same shape)
  - **Actual:** JVM (quote #"foo"); CLJS bare regex — divergence

- **Tests:**
  - `test/meme/tools/clj/expander_test.cljc` → **syntax-quote-regex-is-quoted-on-both-platforms (NEW deftest; place near expand-syntax-quotes-self-quoting at L170)**
    - Assert: #?(:clj ...) JVM: (let [r (first (expander/expand-forms (lang/m1clj->forms "`#\"foo\"")))] (is (seq? r)) (is (= 'quote (first r))) (is (instance? java.util.regex.Pattern (second r)))). #?(:cljs ...) CLJS: (let [r (first (expander/expand-forms (lang/m1clj->forms "`#\"foo\"")))] (is (seq? r)) (is (= 'quote (first r))) (is (instance? js/RegExp (second r)))). The two branches assert the SAME shape (quote + the platform's regex type), pinning cross-platform parity. Because value-equality alone cannot distinguish self-quote from (quote re), assert the RENDERED SHAPE (seq? + 'quote head + concrete regex type), per the batch note.
    - Gating: REQUIRED — split into #?(:clj ...) and #?(:cljs ...) testing blocks because the regex host type differs (java.util.regex.Pattern vs js/RegExp). Run on JVM (clojure -X:test) and CLJS (bb test-cljs).

- **Fix:** `src/meme/tools/clj/expander.cljc` — expand-sq self-quote branch, lines 221-224 (the `or` test predicate)

  Add a :cljs regex check alongside the :clj Pattern check so a CLJS regex also takes the `(list 'quote form)` path: change the regex clause from `#?(:clj (instance? java.util.regex.Pattern form))` to `#?(:clj (instance? java.util.regex.Pattern form) :cljs (instance? js/RegExp form))`. No other change; the `(list 'quote form)` body already handles both.

---

## B9 - Formatter columnar-layout bugs (comment width pollution + wrong indent)

**Effort:** medium · **Items:** 4

**Root cause:** In each guest printer, `columnar-pairs-doc` computes per-key alignment width via `doc-flat-width`, which is `(count (render/layout key-doc ##Inf))`. The `key-doc` it measures is produced by `to-doc-inner` (printer.cljc m1clj L207 / m2clj L213 / clj-lang L200), and `to-doc-inner` PREPENDS a comment prefix when the key's AST node carries leading `:trivia`: `(doc-cat (comment-doc comments) doc)` where `comment-doc` ends each comment line with `render/hardline` (a `DocLine` whose `:flat-alt` is nil). In `meme.tools.render/layout`, a hardline DocLine always emits `\n`+indent even at `##Inf` width (render.cljc L146-156: the `(and (= mode :flat) (some? flat-alt))` guard is false for a nil flat-alt, so it falls to the break branch unconditionally). Therefore the flat render of a comment-bearing key is `"<comment text>\n<keytext>"`, and `(count ...)` counts the comment characters plus the newline as horizontal width. That inflated number becomes (or dominates) `max-key-w`, so every sibling key in the same binding/pair group gets padded out to the comment's length. Confirmed reproduction: `let([x 1 ;;comment-on-y y 2] x)` at width 40 renders `x` padded by ~20 spaces; a long comment on the first key pads the `bb` key out to ~49 columns. The fix per guest: measure key width on the COMMENT-FREE key doc (`to-doc-form`, the builder that does NOT attach trivia) and take its last line, so the hardline-introduced comment is excluded from the measurement while the comment is still emitted (the emitted `key-doc` is unchanged). The separate LOW item is unrelated to width: it is the inherent Wadler-Lindig limitation that `binding-vector-doc`'s internal `(render/nest 1 ...)` is indent-relative, not column-relative — when a binding vector sits inline after `let( [`, the nest indent (2 from the call body + 1) does not equal the column where `[`'s content actually starts, so the comment line and continuation bindings land at indent 3 instead of aligned under the first binding's key.

**Shared fix:** The MEDIUM width-pollution bug is the SAME defect copied verbatim across all three sovereign guest printers (m1clj/m2clj/clj-lang `columnar-pairs-doc`). Per guest sovereignty (CLAUDE.md, MEMORY language-sovereignty), DO NOT extract a shared helper into meme.tools.* — apply the identical surgical fix three times, once in each guest's printer.cljc. In every file `doc-flat-width` is a private single-use helper (grep shows 2 hits = defn + one call site, the `(mapv doc-flat-width key-docs)` line in `columnar-pairs-doc`). The minimal change in each guest is to replace the `key-widths` binding so it measures the comment-free key doc. Concretely, change `key-widths (mapv doc-flat-width key-docs)` to measure `(to-doc-form (first %) ctx)` for each pair and take the LAST line width of its `##Inf` layout (last line is robust against both the key's own leading comment AND any comment nested inside a destructuring key). `to-doc-form` is the declared comment-free builder in all three (m1clj L195/L670, m2clj L201/L710, clj-lang L188/L583). The emitted `key-docs` (built via `to-doc-inner`) MUST stay unchanged so the comment is still emitted. Verified with an in-ns monkeypatch of all three printers: `x 1` regains a single space, `a`/`bb` align on the actual key widths (`a  1`/`bb 2`), the comment is still printed, and the no-comment columnar case still aligns correctly on break (`short`/`a-much-longer-name`/`mid`). The fix is pure Doc/string manipulation — no clojure.lang.* host interop — so it is safe on JVM, Babashka/GraalVM, and ClojureScript (.cljc-safe).

**Dependencies:** Independent of other batches; touches only the three guest printers' `columnar-pairs-doc` and adds regression tests. No ordering constraint. The LOW indent item (B9-3) shares the file `m1clj-lang/src/m1clj_lang/printer.cljc` with B9-1 but a different function (`binding-vector-doc` vs `columnar-pairs-doc`), so the two m1clj edits do not conflict. If any other batch also edits these printer files, sequence so edits to distinct functions are applied independently (no overlap expected).

**Sequencing:** Apply B9-1 (m1clj), B9-2a (m2clj), B9-2b (clj-lang) in any order — they are independent files. Add the per-guest scar tests with each fix. B9-3 (LOW indent) is recommended for DEFERRAL (see its risk field); if pursued it is a separate m1clj-only change and should land after B9-1 since both touch m1clj printer.cljc.

### m1clj columnar key width counts leading-comment trivia, over-padding sibling keys  — **MEDIUM**

- **Location:** m1clj-lang/src/m1clj_lang/printer.cljc — `columnar-pairs-doc` at L202-222; the offending measurement is L208 `key-widths (mapv doc-flat-width key-docs)`; `doc-flat-width` at L197-200; comment attachment in `to-doc-inner` at L771-779 via `comment-doc` (L84-91, hardline-terminated); hardline-at-Inf behavior in src/meme/tools/render.cljc L146-156.
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as m1])
(m1/format-m1clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})
```
  - **Expected:** "let( [x 1\n   ;; comment about y\n   y 2]\n  x\n)"  — key `x` has a single space before its value; comment still emitted.
  - **Actual:** "let( [x                    1\n   ;; comment about y\n   y 2]\n  x\n)"  — key `x` is padded by ~20 spaces because the comment text + newline of the `y` key were counted as horizontal width, inflating max-key-w.

- **Tests:**
  - `test/meme/regression/emit_test.cljc` → **canon-binding-key-width-excludes-leading-comment**
    - Assert: Use the source-driven AST path (comments only survive via AST): `(let [out (lang/format-m1clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})] ...)`. Assert (1) `(re-find #"\[x 1\n" out)` is truthy — the comment-free key `x` keeps a single space (this regex is FALSE on the buggy 20-space output, TRUE on the fix); (2) `(re-find #";; comment about y" out)` is truthy — the comment is still emitted; (3) optional stronger guard: `(is (not (re-find #"x {2,}1" out)))` — no run of padding spaces between `x` and `1`. Place next to the existing sibling scar `canon-map-value-column-uses-actual-key-width` (emit_test.cljc L116) and reuse the file's existing `lang` alias (m1clj-lang.api) and `str` alias.
    - Gating: None — `.cljc` but pure string assertions, runs identically on JVM/bb/CLJS. The existing `close-comment-before-delimiter-not-dropped` deftest in this file is ungated and uses the same `lang/format-m1clj` source-driven path, so match that (no `#?(:clj ...)` wrapper needed).

- **Fix:** `m1clj-lang/src/m1clj_lang/printer.cljc` — `columnar-pairs-doc`, the `key-widths` binding at L208

  Replace `key-widths (mapv doc-flat-width key-docs)` with a measurement over the COMMENT-FREE key docs: build each key's measurement doc via `to-doc-form` (not `to-doc-inner`) and take the last line of its `##Inf` layout. Concretely add a tiny private helper above the fn — `(defn- last-line-width [doc] (count (last (str/split (render/layout doc ##Inf) #"\n" -1))))` (str is already required as `clojure.string`; confirm/add the alias) — and change the binding to `key-widths (mapv #(last-line-width (to-doc-form (first %) ctx)) pairs)`. Leave `key-docs` (built via `to-doc-inner`) untouched so the comment is still emitted; leave the value-doc rendering untouched. `doc-flat-width` can stay (still used? after this change it has no caller — either delete it or keep; deleting is cleaner). Verified output via in-ns patch: `x 1` (single space), `a`/`bb` align on real key widths, comment preserved, no-comment columnar alignment unchanged.

---

### m2clj columnar key width counts leading-comment trivia, over-padding sibling keys (sovereign copy)  — **MEDIUM**

- **Location:** m2clj-lang/src/m2clj_lang/printer.cljc — `columnar-pairs-doc` at L208-228; offending measurement L214 `key-widths (mapv doc-flat-width key-docs)`; `doc-flat-width` L203-206; `to-doc-form` declared L201, defined L710; comment attachment `to-doc-inner` (L833) via `comment-doc` (L90-96).
- **Reproduce** (unit-repl):
```clojure
(require '[m2clj-lang.api :as m2])
(m2/format-m2clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})
```
  - **Expected:** "let( [x 1\n   ;; comment about y\n   y 2]\n  x\n)"  — key `x` single space; comment still emitted.
  - **Actual:** "let( [x                    1\n   ;; comment about y\n   y 2]\n  x\n)"  — `x` padded by ~20 spaces (identical defect to m1clj).

- **Tests:**
  - `m2clj-lang/test/m2clj_lang/printer_test.cljc` → **canon-binding-key-width-excludes-leading-comment**
    - Assert: `(let [out (m2/format-m2clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})] (is (re-find #"\[x 1\n" out)) (is (re-find #";; comment about y" out)) (is (not (re-find #"x {2,}1" out))))`. The file already requires `[m2clj-lang.api :as m2]` (L17) so `m2/format-m2clj` is in scope; add `[clojure.string]`/use `re-find` only (no str needed). Add a section comment mirroring the file's existing scar-tissue header style.
    - Gating: None — pure string assertions; `.cljc`-safe on all three platforms. File's existing deftests are ungated.

- **Fix:** `m2clj-lang/src/m2clj_lang/printer.cljc` — `columnar-pairs-doc`, `key-widths` binding at L214

  Identical surgical change to the m1clj fix, applied independently (sovereignty — do NOT share code): add private `last-line-width` helper and change `key-widths (mapv doc-flat-width key-docs)` to `key-widths (mapv #(last-line-width (to-doc-form (first %) ctx)) pairs)`. Keep `key-docs` (via `to-doc-inner`) and the value rendering unchanged. Verified via in-ns patch on m2clj-lang.printer: produces single-space `x 1`, comment preserved.

---

### clj-lang columnar key width counts leading-comment trivia, over-padding sibling keys (sovereign copy)  — **MEDIUM**

- **Location:** clj-lang/src/clj_lang/printer.cljc — `columnar-pairs-doc` at L195-214; offending measurement L201 `key-widths (mapv doc-flat-width key-docs)`; `doc-flat-width` L190-193; `to-doc-form` declared L188, defined L583; comment attachment `to-doc-inner` (L688) via `comment-doc` (L84-89).
- **Reproduce** (unit-repl):
```clojure
(require '[clj-lang.api :as clj])
(clj/format-clj "(let [x 1\n      ;; comment about y\n      y 2]\n  x)" {:width 40})
```
  - **Expected:** "(let [x 1\n   ;; comment about y\n   y 2]\n  x)"  — key `x` single space; comment still emitted.
  - **Actual:** "(let [x                    1\n   ;; comment about y\n   y 2]\n  x)"  — `x` padded by ~20 spaces (identical defect).

- **Tests:**
  - `clj-lang/test/clj_lang/printer_test.cljc` → **canon-binding-key-width-excludes-leading-comment**
    - Assert: `(let [out (clj/format-clj "(let [x 1\n      ;; comment about y\n      y 2]\n  x)" {:width 40})] (is (re-find #"\[x 1\n" out)) (is (re-find #";; comment about y" out)) (is (not (re-find #"x {2,}1" out))))`. File already requires `[clj-lang.api :as clj]` (L8); `clj/format-clj` is the source-driven AST path that preserves comments. Sits alongside the existing `bindings-default-renders-columnar` deftest (L31) which exercises the same columnar path without comments.
    - Gating: None — pure string assertions, `.cljc`-safe on all three platforms; existing deftests in this file are ungated.

- **Fix:** `clj-lang/src/clj_lang/printer.cljc` — `columnar-pairs-doc`, `key-widths` binding at L201

  Identical surgical change applied independently (sovereignty): add private `last-line-width` helper and change `key-widths (mapv doc-flat-width key-docs)` to `key-widths (mapv #(last-line-width (to-doc-form (first %) ctx)) pairs)`. Keep `key-docs` and value rendering unchanged. Verified via in-ns patch on clj-lang.printer: single-space `x 1`, comment preserved, no-comment columnar alignment intact.

---

### m1clj comment-bearing binding + continuation lines break to wrong indent (not aligned under first binding)  — **LOW**

- **Location:** m1clj-lang/src/m1clj_lang/printer.cljc — `binding-vector-doc` at L224-235, specifically the inner `(render/nest 1 ...)` at L234; the binding vector is placed inline after the head by `head-body-split-doc` (L328-343) which wraps head-line slots in `(render/nest 2 ...)`. The render engine (src/meme/tools/render.cljc) has only `DocNest` (indent-relative) and NO column-relative `align` primitive (records at L21-26).
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as m1])
(m1/format-m1clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})
```
  - **Expected:** The comment line and the continuation binding `y 2]` align under the first binding `x` (which sits at column 6 after `let( [`).
  - **Actual:** "let( [x ...\n   ;; comment about y\n   y 2]\n  x\n)" — the comment line and `y 2]` land at indent 3 (binding-vector nest 1 + call body nest 2), two columns left of where `x` starts (column 6). The `[`'s content column is not statically known to the Doc model, so the indent-relative nest cannot reach it.

- **Tests:**
  - `test/meme/regression/emit_test.cljc` → **canon-binding-continuation-aligns-under-first-binding**
    - Assert: ONLY add this test if the fix is pursued (see fix/risk). It would assert that, in `(lang/format-m1clj "let([x 1\n     ;; comment about y\n     y 2]\n  x)" {:width 40})`, the line containing `;; comment about y` and the line containing `y 2]` begin at the same column as the first binding key `x` — e.g. compute the column of `x` on the head line and assert the continuation lines' leading-whitespace count equals it. Mark `#?(:clj ...)`-gated only if it depends on JVM-specific layout (it does not; keep ungated). Note: a value-equality roundtrip would NOT catch this (indentation is whitespace), so the assertion must compare leading-whitespace column counts of the rendered string.
    - Gating: None functionally; but only write the test if B9-3 is actually fixed.
  - `test/meme/regression/emit_test.cljc` → **(no test if deferred)**
    - Assert: If B9-3 is DEFERRED (recommended), add no test; the B9-1 scar already documents that the comment is preserved and the width bug is fixed. Record the deferral rationale in the PR/commit message.
    - Gating: N/A

- **Fix:** `m1clj-lang/src/m1clj_lang/printer.cljc` — `binding-vector-doc` L224-235 (the `(render/nest 1 ...)` at L234) and/or `head-body-split-doc` L328-343

  RECOMMEND DEFERRAL. A correct fix requires column-relative alignment (align the binding-vector body under the actual column where `[`'s content starts), but the shared render engine exposes only indent-relative `DocNest` and no `align` primitive (confirmed: render.cljc records L21-26 have no DocAlign). The `[`'s column depends on the head spelling at format time (`let( [` = 6, but other heads differ), so it is not statically derivable from a fixed nest constant. Two options if pursued: (a) add a column-tracking `align` primitive to meme.tools.render and use it in `binding-vector-doc` — but that edits SHARED tooling and is broad/risky, out of this batch's scope; (b) compute the head-doc flat width in the call wrapper and pass a dynamic nest offset into `binding-vector-doc` — fragile and entangles the slot renderer with call geometry. Given LOW severity, the cosmetic-only impact (the comment and continuations are indented 2-3 columns short but are still emitted, on their own lines, and re-read identically), and the absence of a clean primitive, the safe plan is to DEFER and document. If a future change adds `render/align`, revisit. The review scoped this item to m1clj; the same geometry exists in m2clj/clj-lang but is explicitly out of this batch's scope.

---

## B10 — CLI/REPL UX + small correctness + doc-on-field drift

**Effort:** medium · **Items:** 8

**Root cause:** Three independent clusters plus standalone items. (1) CLI error-surfacing gaps: meme.cli/run and meme.cli/repl call (registry/check-support …) OUTSIDE their try blocks (cli.clj:226 and :242 respectively), so the raw clojure.lang.ExceptionInfo thrown by registry/check-support (registry.clj:293-301) escapes to -main's catch (cli.clj:520-536), where it carries no ::exit and no :org.babashka/cli :type, hits the :else (throw e) branch (cli.clj:536), and Babashka dumps a full multi-line ----- Error / Type / ----- Stack trace block to *err* instead of one clean line. (2) "Supported commands" listing leaks non-command metadata keys: both registry/check-support's message (registry.clj:300) and cli/inspect-lang (cli.clj:433) compute the command list as (filter keyword? (keys lang)), which includes :extensions and :form-shape — confirmed lang maps carry keys (:extensions :form-shape :format :repl :run :to-clj :to-m1clj), so the user sees ":form-shape" and ":extensions" presented as commands. (3) version (cli.clj:438-439) treats an empty version.txt as a present value: (str/trim "") = "" is truthy, so if-let binds v="" and prints "meme " (trailing space) instead of falling to "meme (version unknown)". Standalone: input-state's default pipeline (repl.clj:26-29 in commons, and m1clj-lang/repl.clj:14-15) uses stages/run (parse+read only), omitting step-evaluate-reader-conditionals that the live loop's repl-pipeline (repl.clj:45-53) runs, so a malformed reader conditional like #?(:clj) is classified :complete by the predicate but :invalid by the loop. The duplicate-key error message (cst_reader.cljc:244, also :251 set and :376 namespaced-map) pr-str's first-duplicate's return value, which preserves the original element including CljRaw wrappers produced by resolve/resolve-number for hex/octal/radix/scientific and resolve-char/string for unicode escapes — so "{0x1 :a 1 :b}" reports "Duplicate key: #meme.tools.clj.forms.CljRaw{:value 1, :raw \"0x1\"}". Doc/design drift: ast/nodes.cljc:12-13 promises pos = {:line :col :end-line :end-col :offset :end-offset :file} but ast.build/tok-pos (build.cljc:28-29) only select-keys [:line :col] even though tokens carry :offset (parser.cljc:189); api.cljc:108-109 claims forms->clj collapses (quote x) to 'x but it actually emits "(quote x)"; form_shape decompose-threading (form_shape.cljc:249-254) lumps cond->/cond->> test/form pairs as flat :body slots, losing the pairing (identical in all three guests). The malformed-RC eval error carrying no :line/:col (e) is genuinely hard: native clojure.lang.ReaderConditional is not IObj (with-meta throws "cannot be cast to clojure.lang.IObj"), cst-reader emits it with no loc, and the preserve-at-read/validate-at-eval contract is locked in by existing scar tests — so it is a design decision, not a one-line node-loc attach.

**Shared fix:** Items (a) and (b) share registry/check-support. Recommended single coordinated change: (i) tag check-support's ex-info with {:meme/user-error true} (registry.clj:297-301) AND fix its "supported:" list to drop non-command keys; (ii) add a -main catch branch (cli.clj, before the :else at :536) that, when (:meme/user-error data) is set, prints (str "Error: " (ex-message e)) to *err* and (System/exit 1) — symmetric with the existing :org.babashka/cli branch; (iii) fix inspect-lang (cli.clj:433) with the same non-command-key filter as check-support. The non-command-key filter (b) appears in TWO places (registry.clj:300 and cli.clj:433) — define the command-key set once (e.g. a registry/command-key? predicate or a known #{:run :repl :to-clj :to-m1clj :to-m2clj :format} set / (dissoc lang :extensions :form-shape) then filter keyword?) and use it in both, since check-support's message is what the user sees in the (a) fix output. Alternatively for (a), simply moving (registry/check-support …) INSIDE the existing try in run (cli.clj:227-236, which already catches Throwable and formats via errors/format-error + cli-exit! 1) and adding an analogous try to repl is a smaller change and reuses the existing clean-error path — prefer this if you want to avoid touching -main; but check-support's ex-info is not a parse error, so errors/format-error would render it without source context, which is acceptable (one-line message). Decide between "tag + -main branch" (cleaner, also catches any future stray check-support) and "move inside try" (smaller). Items (e), (g), (h), (i) are independent. (d) requires changing BOTH the commons default (repl.clj:26-29) and the m1clj wrapper (m1clj-lang/repl.clj:14-15) since the wrapper hardcodes stages/run as its run-fn; m2clj-lang/repl.clj likely has the same shape (sovereign — fix separately if present).

**Dependencies:** Self-contained batch; no ordering dependency on other batches. Internal ordering: do the (a)+(b) shared registry/cli change together (one touches registry/check-support output that the (a) error path then prints). (d) commons+wrapper change should land together (two files, one behavior). (e)/(g)/(h)/(i) are documentation/design flags — resolve the decision before any code change; (g) and (h) interact with span-tooling and formatter respectively but neither is required by other findings.

**Sequencing:** No cross-batch sequencing. If another batch also edits meme/registry.clj or src/meme/cli.clj -main, coordinate the merge so the (a) -main catch branch and the (b) command-key filter are not duplicated/overwritten.

### (a) Unsupported command (run/repl) on a lang missing that command escapes as a raw Babashka stack-trace dump instead of a clean one-line error  — **MEDIUM**

- **Location:** src/meme/cli.clj:226 (run: check-support outside try at :227-236) and :242 (repl: check-support, no try); registry/check-support at src/meme/registry.clj:293-301; -main :else (throw e) at src/meme/cli.clj:536
- **Reproduce** (cli):
```clojure
printf '(println 1)\n' > /tmp/foo.clj; bb meme run /tmp/foo.clj 2>&1 | head -4   # and: echo '' | bb meme repl --lang clj 2>&1 | head -4
```
  - **Expected:** One clean line to *err*, e.g. "Error: Lang 'clj' does not support :run — supported: run, repl, ..." with exit 1, no ----- Error / Type / Stack trace block
  - **Actual:** Multi-line Babashka dump: '----- Error ----', 'Type:     clojure.lang.ExceptionInfo', 'Message:  Lang 'clj' does not support :run — supported: [:format :to-clj :form-shape :extensions]', and a '----- Stack trace -----' section (exit 1 happens to be set by bb's own printer)

- **Tests:**
  - `test/e2e/cli_test.clj` → **run-unsupported-lang-clean-error**
    - Assert: (bb-meme "run" (str (tmp-clj "(println 1)")) "--lang" "clj") => (is (= 1 exit)); (is (str/includes? err "does not support")); (is (not (str/includes? err "Stack trace"))); (is (not (str/includes? err "clojure.lang.ExceptionInfo")))
    - Gating: none (.clj e2e file, JVM-only suite; shells out to bb)
  - `test/e2e/cli_test.clj` → **repl-unsupported-lang-clean-error**
    - Assert: (bb-meme "repl" "--lang" "clj") with empty stdin => (is (= 1 exit)); (is (str/includes? err "does not support")); (is (not (str/includes? err "Stack trace")))
    - Gating: none (.clj e2e)

- **Fix:** `src/meme/cli.clj` — run (~226) and repl (~242); -main catch (~520-536); plus registry/check-support tagging in src/meme/registry.clj:297

  Preferred: tag check-support's ex-info with :meme/user-error true (registry.clj:297-301), and add a branch in -main's (catch Exception e ...) cond before :else: (when (:meme/user-error (ex-data e)) (binding [*out* *err*] (println (str "Error: " (ex-message e)))) (System/exit 1)). Alternative smaller change: move (registry/check-support l lang-name :run) INSIDE run's existing try (cli.clj:227) so the catch-Throwable + errors/format-error + (cli-exit! 1) path handles it, and wrap repl's body in an equivalent try that prints a clean message and (cli-exit! 1). Pick one approach; do not leave check-support outside the try.

---

### (b) 'Supported commands' lists carry non-command metadata keys (:form-shape, :extensions)  — **LOW**

- **Location:** src/meme/cli.clj:433 (inspect-lang) and src/meme/registry.clj:300 (check-support message)
- **Reproduce** (cli):
```clojure
bb meme inspect --lang clj   # and the check-support message from item (a)
```
  - **Expected:** Supported: format, to-clj  (only command keys)
  - **Actual:** Supported: format, to-clj, form-shape, extensions  (:form-shape and :extensions are NOT commands; lang maps carry :extensions :form-shape :format :repl :run :to-clj :to-m1clj)

- **Tests:**
  - `test/meme/cli_test.clj` → **inspect-lang-omits-non-command-keys**
    - Assert: (with-out-str (cli/inspect-lang {:lang "clj"})) => (is (str/includes? out "format")) (is (str/includes? out "to-clj")) (is (not (str/includes? out "form-shape"))) (is (not (str/includes? out "extensions")))
    - Gating: none (cli_test.clj is JVM-only; clj-lang api already required transitively via meme.cli)
  - `test/e2e/cli_test.clj` → **inspect-clj-omits-metadata-keys**
    - Assert: (bb-meme "inspect" "--lang" "clj") => (is (zero? exit)) (is (not (str/includes? out "form-shape"))) (is (not (str/includes? out "extensions"))) (is (str/includes? out "to-clj"))
    - Gating: none (.clj e2e)

- **Fix:** `src/meme/cli.clj` — inspect-lang line 433; mirror in src/meme/registry.clj line 300

  Replace (filter keyword? (keys l)) with a command-only filter. Define the rule once: either (filter keyword? (keys (dissoc l :extensions :form-shape))), or introduce registry/command-key? (a predicate excluding the known metadata keys #{:extension :extensions :form-shape}) and use it in BOTH cli.clj:433 and registry.clj:300 so the (a) error message and inspect agree. Keep name conversion via (map name …).

---

### (c) version prints trailing-space 'meme ' when version.txt is blank instead of 'meme (version unknown)'  — **LOW**

- **Location:** src/meme/cli.clj:438-439
- **Reproduce** (unit-repl):
```clojure
(require '[clojure.string :as str]) (let [v (some-> "" str/trim)] (if-let [vv v] (str "meme " vv) "meme (version unknown)"))
```
  - **Expected:** "meme (version unknown)"
  - **Actual:** "meme "  (str/trim "" = "" is truthy, so if-let binds v="")

- **Tests:**
  - `test/meme/cli_test.clj` → **version-blank-resource-falls-back**
    - Assert: With io/resource redefed to return a blank/empty stream (with-redefs [clojure.java.io/resource (fn [_] (java.io.ByteArrayInputStream. (.getBytes "   ")))] (with-out-str (cli/version nil))) => (is (str/includes? out "version unknown")) and (is (not (re-find #"meme \n" out))). Also keep existing version-prints-meme-prefix passing for the populated case.
    - Gating: none (cli_test.clj JVM-only). Note: io/resource returns a URL, not a stream; redefine slurp instead — (with-redefs [slurp (fn [_] "   ")] ...) is simpler and avoids URL plumbing.

- **Fix:** `src/meme/cli.clj` — version, lines 438-439

  Guard against blank: change (some-> (io/resource "meme/version.txt") slurp str/trim) so a blank result is falsy. E.g. (if-let [v (some-> (io/resource "meme/version.txt") slurp str/trim not-empty)] (str "meme " v) "meme (version unknown)"). not-empty turns "" into nil so the else branch fires.

---

### (d) Public input-state predicate omits step-evaluate-reader-conditionals, classifying a malformed reader conditional as :complete while the live REPL loop treats it as :invalid  — **LOW**

- **Location:** src/meme/tools/clj/repl.clj:26-29 (commons default run-fn uses stages/run) and m1clj-lang/src/m1clj_lang/repl.clj:14-15 (wrapper hardcodes stages/run); live loop uses repl-pipeline (repl.clj:45-53) which includes step-evaluate-reader-conditionals
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.repl :as repl]) (repl/input-state "#?(:clj)")
```
  - **Expected:** :invalid  (the live loop's pipeline throws "even number of forms" with no :incomplete, so the loop would reject it)
  - **Actual:** :complete

- **Tests:**
  - `m1clj-lang/test/m1clj_lang/repl_test.clj` → **input-state-malformed-reader-conditional-is-invalid**
    - Assert: (is (= :invalid (input-state "#?(:clj)")))  ; odd count, malformed. (is (= :complete (input-state "#?(:clj 1)")))  ; well-formed still complete. (is (= :complete (input-state "#?(:clj 1 :cljs 2)")))  ; multi-branch still complete.
    - Gating: none (.clj test, JVM/bb only; input-state is JVM/bb-tier). Add as a new deftest in repl_test.clj after input-state-incomplete-strings.

- **Fix:** `src/meme/tools/clj/repl.clj` — input-state default run-fn (lines 26-29); and m1clj-lang/src/m1clj_lang/repl.clj:14-15

  Make input-state's default pipeline match the live loop. In commons repl.clj, change the 2-arity default from (fn [s opts] (stages/run s opts)) to one that runs step-parse → step-read → step-evaluate-reader-conditionals (reuse repl-pipeline). In m1clj-lang/repl.clj:14-15, change the run-fn from (fn [s o] (stages/run (grammar/with-grammar o))) to the RC-aware pipeline (-> {:source s :opts (grammar/with-grammar o)} stages/step-parse stages/step-read stages/step-evaluate-reader-conditionals). step-evaluate-reader-conditionals defaults :platform to the compile-time platform, so no extra opt is needed and the even-count check fires before any platform match. Verify the m1clj-lang/repl_test 'unclosed' cases still classify :incomplete (RC eval is skipped because step-read throws :incomplete first). m2clj-lang/repl.clj: apply the same change if it carries the same hardcoded stages/run wrapper (sovereign — fix separately).

---

### (f) Duplicate-key error message prints the CljRaw wrapper record instead of the resolved/canonical key value  — **LOW**

- **Location:** src/meme/tools/clj/cst_reader.cljc:244 (map), also :251 (set) and :376 (namespaced map); first-duplicate at :46-52 returns the original notation-preserving element; canonical-key helper already exists at :39-44
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as api]) (try (api/m1clj->forms "{0x1 :a 1 :b}") (catch Exception e (ex-message e)))
```
  - **Expected:** "Duplicate key: 1 (line 1, col 1)"  (resolved value)
  - **Actual:** "Duplicate key: #meme.tools.clj.forms.CljRaw{:value 1, :raw \"0x1\"} (line 1, col 1)"

- **Tests:**
  - `test/meme/regression/errors_test.cljc` → **duplicate-key-message-unwraps-raw-notation**
    - Assert: (let [e (try (lang/m1clj->forms "{0x1 :a 1 :b}") (catch #?(:clj Exception :cljs js/Error) ex ex))] (is (re-find #"Duplicate key" (ex-message e))) (is (not (str/includes? (ex-message e) "CljRaw"))) (is (re-find #"Duplicate key: 1\b" (ex-message e))))
    - Gating: none for the hex case (hex resolves to CljRaw on both JVM and bb). For CLJS, hex/radix throw their own 'not supported' errors per cljs-unsupported-number-formats — so wrap the hex assertion in #?(:clj ...) OR use a unicode-escaped char key which CljRaw-wraps cross-platform: "{\\u0041 :a \\A :b}" reports CljRaw{:value \A}. Prefer #?(:clj ...) on the hex test for clarity, matching the file's existing gating style.

- **Fix:** `src/meme/tools/clj/cst_reader.cljc` — line 244 (and mirror at 251, 376)

  Run the duplicate through canonical-key before pr-str so the message shows the resolved value, not the wrapper. Change (str "Duplicate key: " (pr-str dup)) to (str "Duplicate key: " (pr-str (canonical-key dup))) at line 244; apply the same wrap at line 251 (set) and line 376 (namespaced-map qualified keys). canonical-key already unwraps CljRaw to :value and passes plain values through, so this is a one-token change per site with no other behavioral impact (detection still compares canonical keys).

---

### (g) ast/nodes.cljc pos field docstring promises :end-line/:end-col/:offset/:end-offset/:file keys that build never populates (only :line/:col), and the token's available :offset is dropped  — **LOW**

- **Location:** src/meme/tools/clj/ast/nodes.cljc:12-13 (docstring); src/meme/tools/clj/ast/build.cljc:28-29 (tok-pos = select-keys [:line :col]); tokens DO carry :offset at src/meme/tools/parser.cljc:189
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as api]) (:pos (first (api/clj->ast "(+ 1 2)")))  ; or m1clj->ast
```
  - **Expected:** Per the docstring, a map with :line :col :end-line :end-col :offset :end-offset :file
  - **Actual:** {:line 1 :col 1} — only two of the seven documented keys; :offset (present on the token) is dropped, :end-*/:file never computed

- **Tests:**
  - `DESIGN DECISION — no test until the choice is made` → **(decide first)**
    - Assert: If the decision is 'correct the docstring to {:line :col}': add test/meme/tools/clj/ast/nodes_test.cljc deftest pos-field-shape asserting (= #{:line :col} (set (keys (:pos node)))). If the decision is 'populate :offset (and optionally :end-*)': assert (:offset (:pos node)) is an int and (when end computed) :end-line/:end-col present. Gating: none (.cljc AST tier runs on all platforms; build is portable).
    - Gating: none if a test is added
  - `DESIGN DECISION` → **flag-only**
    - Assert: FLAG: choose (1) shrink the docstring to the truthful {:line :col}, fastest and zero risk; or (2) populate :offset in tok-pos (trivially available from the token) and optionally compute :end-line/:end-col/:end-offset/:file via parser/pos-at on the token's end — a real feature enabling span-based tooling (LSP ranges, refactors). Note (g) interacts with future span-tooling: if AST-based refactoring/LSP ranges are on the roadmap (form-shape docstring lists 'LSP semantic tokens' and 'position-attributed warnings' as consumers), prefer option (2) for at least :offset and :end-* on delimited nodes. Do NOT silently leave the docstring overpromising.
    - Gating: n/a

- **Fix:** `src/meme/tools/clj/ast/nodes.cljc and/or src/meme/tools/clj/ast/build.cljc` — nodes.cljc:12-13 docstring; build.cljc:28-29 tok-pos

  DECISION REQUIRED. Minimal (option 1): edit nodes.cljc:12-13 docstring to read 'pos — {:line :col} (nil on programmatically constructed nodes)'. Feature (option 2): in build.cljc tok-pos, add :offset (already on token): (select-keys tok [:line :col :offset]); to add :end-* would require make-token! to store :end-offset (parser.cljc:185 already computes end) and build.cljc to call parser/pos-at on it — larger, cross-module. Recommend option 1 unless span-tooling is being built now, in which case option 2 limited to :offset (cheap) plus a follow-up for :end-*.

---

### (h) cond->/cond->> decompose test/form pairs as flat :body slots, losing the pairing a formatter/refactorer would need  — **LOW**

- **Location:** m1clj-lang/src/m1clj_lang/form_shape.cljc:249-254 (decompose-threading) registered for cond->/cond->> at :302-303; identical code in m2clj-lang/src/m2clj_lang/form_shape.cljc:249-303 and clj-lang/src/clj_lang/form_shape.cljc:249-303
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.form-shape :as fs]) (fs/decompose fs/registry 'cond-> '[x (pos? y) (inc) (neg? z) (dec)])
```
  - **Expected:** (design) test/form pairs grouped, e.g. [[:expr x] [:clause [(pos? y) (inc)]] [:clause [(neg? z) (dec)]]] like decompose-cond
  - **Actual:** [[:expr x] [:body (pos? y)] [:body (inc)] [:body (neg? z)] [:body (dec)]] — flat :body slots, pairing lost

- **Tests:**
  - `DESIGN DECISION — flag, do not guess` → **(decide first)**
    - Assert: If a pair-aware cond-> decomposer is added: m1clj-lang/test/m1clj_lang/form_shape_test.cljc deftest decompose-cond-threading-pairs asserting the new slot shape; mirror in m2clj-lang/test/m2clj_lang/form_shape_test.cljc and clj-lang/test/clj_lang/form_shape_test.cljc (sovereign — each guest gets its own test). Cross-check the canon formatter slot-renderer for :clause handles the cond-> shape without misrendering plain ->/->> (which legitimately stay flat :body).
    - Gating: none (.cljc form-shape, all platforms)
  - `DESIGN DECISION` → **flag-only**
    - Assert: FLAG: ->/->>/some->/some->> are genuinely flat (one form per step) and MUST keep :body; only cond->/cond->> have (test form) pairs. Adding a pair-aware decomposer means splitting decompose-threading into two: keep the flat one for ->/->>/some->/some->>, add a cond->-specific one producing [:expr] + [:clause [test form]]+ (and handle dangling/odd tail like decompose-cond returns nil). Because the slot contract is consumed by the canon formatter's :clause renderer, verify columnar/pair rendering is desired before changing. SOVEREIGNTY: this code is duplicated verbatim across m1clj-lang, m2clj-lang, clj-lang — if adopted, fix all three SEPARATELY; do not extract to a shared module.
    - Gating: n/a

- **Fix:** `m1clj-lang/src/m1clj_lang/form_shape.cljc (and m2clj-lang, clj-lang separately)` — decompose-threading at :249-254; registry at :302-303

  DECISION REQUIRED. If adopting pair-awareness: register cond-> cond->> under a new decompose-cond-threading that emits [[:expr expr] [:clause [test form]] …] (partition the tail by 2, returning nil on odd count to fall back to plain-call rendering), and keep the existing decompose-threading registered only for -> ->> some-> some->>. Apply the identical edit independently in all three guests' form_shape.cljc.

---

### (i) api.cljc forms->clj docstring stale: claims (quote x) collapses to 'x; it actually emits (quote x)  — **LOW**

- **Location:** m1clj-lang/src/m1clj_lang/api.cljc:108-109
- **Reproduce** (unit-repl):
```clojure
(require '[m1clj-lang.api :as api]) (api/forms->clj [(list 'quote 'x)])
```
  - **Expected:** (per docstring) "'x"
  - **Actual:** "(quote x)"  — no collapse to the ' tick

- **Tests:**
  - `test/meme/regression/emit_test.cljc` → **forms->clj-quote-not-collapsed**
    - Assert: (is (= "(quote x)" (lang/forms->clj [(list 'quote 'x)])))  — pins actual behavior so the corrected docstring stays honest. (Optional companion: (is (= "quote(x)" (lang/forms->m1clj [(list 'quote 'x)]))).)
    - Gating: none (.cljc emit; forms->clj is portable). Confirm emit_test.cljc requires m1clj-lang.api as lang — if not, add it.

- **Fix:** `m1clj-lang/src/m1clj_lang/api.cljc` — forms->clj docstring, lines 107-111

  Correct the docstring. Replace 'sugar collapses (`(quote x)` still prints as `'x` because that is canonical Clojure), but `@x`, …' with text that matches reality: the plain-form path carries no notation, so `(quote x)` prints as `(quote x)` (not `'x`), and `@x`, `#'x`, `#()`, set source order, and namespaced-map prefixes are lost; for lossless / sugar-preserving output use m1clj->clj via the AST tier. Pure doc edit, no code change.

---

## B11 - Render layout O(n^2) + large-flat-input perf coverage

**Effort:** small · **Items:** 1

**Root cause:** In `meme.tools.render/layout`, the finite-width `DocGroup` branch (render.cljc:164-173) always calls `(fits? (- width col) flat-work)` where `flat-work` is the group body consed onto the ENTIRE remaining work-list (line 170). `fits?` (render.cljc:91-121) short-circuits only on `(neg? remaining)` (line 98 → false) or a break-mode `DocLine` (line 109 → true); every nested `DocGroup` it encounters is pushed in `:flat` mode (line 112) and every `DocLine` in `:flat` mode just decrements the budget and continues (line 108). For deeply nested groups that all fit flat within a LARGE finite budget, neither short-circuit fires, so each enclosing group re-traverses the whole already-fitting tail → O(depth^2). The `##Inf` fast-path (line 168) is the only mitigation and only covers infinite width. At realistic page widths (80/100/120) the `(neg? remaining)` guard caps each scan at ~width columns, so the common path is O(n*width) and linear in practice — the cliff is confined to large-finite-width callers with content much narrower than the width.

Empirically confirmed on a warmed JVM with a right-nested all-fitting chain `(reduce (fn [acc _] (group (doc-cat (text "a") line acc))) (text "z") (range n))` at width 1,000,000: n=800→272ms, n=1600→133ms(noise)/n=3200→541ms, n=6400→1712ms — quadrupling per doubling = O(n^2). Same chain at width 80 stays linear (~6/9/12ms); at ##Inf stays linear (~2/3.5/5ms). Pre-fix warmed n=8000→2481ms.

THE FIX (proven output-identical): in the `DocGroup` branch, also take the flat path WITHOUT running `fits?` when the work item's `mode` is already `:flat`. A group reached in `:flat` mode is inside an ancestor that already committed to flat layout, so it is necessarily flat too — re-checking it is redundant. Hardlines nested inside such a group still emit newlines (the `DocLine` branch at render.cljc:146-156 honors hardlines regardless of group decision), exactly as the existing `##Inf` path already does. I verified output-equivalence (patched == original) across width {1,3,5,40,1000,##Inf} for: the deep chain, a wide-breaking group, a nested-indent doc, AND the adversarial "hardline-nested-with-line-sibling" case. Patched perf is linear: n=800→2.5ms, n=1600→3.7ms, n=3200→7ms, n=6400→14ms.

REJECTED alternative — fix option (b) "treat width >= flat-total-length as ##Inf": DISPROVEN. A group containing a hardline alongside a `line` sibling renders differently under ##Inf (`"a x\ny b"` — outer group stays flat, `line`→space) vs finite width (`"a\nx\ny\nb"` — hardline propagates up via `fits?` returning false, so the outer group breaks and `line`→newline). So `width >= flat-total` is NOT equivalent to ##Inf and would corrupt output for the comment-hardline structures m1clj printers actually produce. Do NOT use option (b).

**Shared fix:** Single root cause, single one-line code change in src/meme/tools/render.cljc, plus two added tests (one correctness-invariant guard, one perf-budget guard) in test/meme/tools/render_test.cljc. The fix lives entirely in the language-agnostic toolkit tier (meme.tools.render) — it is NOT duplicated across guests, so guest-sovereignty does not apply here (render.cljc is shared toolkit, not per-guest). All three guests' canon formatters and the flat formatters benefit automatically with zero guest-side changes.

**Dependencies:** Independent of all other batches. render.cljc is touched by no other confirmed finding in the wider review (the columnar/comment-padding findings live in the per-guest printer.cljc files and call render.layout at ##Inf, which this change does not alter). The fix is output-preserving (verified against the canon + roundtrip suites, 335 assertions, 0 failures at baseline), so it cannot interact with any formatter-output finding. Can land in any order.

### fits? rescans the entire remaining work-list per DocGroup → O(n^2) layout at large finite widths  — **LOW**

- **Location:** src/meme/tools/render.cljc:164-173 (DocGroup branch of layout) calling fits? at line 171; fits? itself at lines 91-121; the ##Inf fast-path guard at line 168. Confirmed exact: layout defn starts at line 123, fits? defn at line 91, the finite-width fits? call is `(if (fits? (- width col) flat-work) ...)` at lines 171-173. CLI --width flag with no upper bound at src/meme/cli.clj:504 (`:width {:coerce :long}`); canon default-width 80 at m1clj-lang/src/m1clj_lang/formatter/canon.cljc:13; all flat formatters pass ##Inf (m1clj/m2clj/clj formatter/flat.cljc lines 16/32, printer doc-flat-width lines 200/206/193).
- **Reproduce** (unit-repl):
```clojure
(require '[meme.tools.render :as r])
(defn build [n] (loop [i 0 acc (r/text "z")] (if (>= i n) acc (recur (inc i) (r/group (r/doc-cat (r/text "a") r/line acc))))))
;; output identity holds (bug is timing-only): a deep flat-fitting chain at a huge finite width equals the ##Inf render
(let [doc (build 2000)] (= (r/layout doc 1000000) (r/layout doc ##Inf)))
;; timing: warmed JVM, width 1e6
(let [doc (build 8000)] (dotimes [_ 2] (r/layout doc 1000000)) (let [s (System/nanoTime)] (r/layout doc 1000000) (/ (- (System/nanoTime) s) 1e6)))
```
  - **Expected:** layout completes in linear time (~10-15ms warmed for n=8000 at width 1e6, matching the ##Inf render speed)
  - **Actual:** layout is O(n^2): ~2481ms warmed for n=8000 at width 1e6 (quadruples per doubling of n); ##Inf and width-80 renders of the same doc stay linear (~5ms)

- **Tests:**
  - `test/meme/tools/render_test.cljc` → **finite-large-width-flat-fit-matches-infinite**
    - Assert: Correctness-invariant guard (pins the exact property the fix relies on and traps the rejected option-(b) regression). Build a deep flat-fitting chain via a helper `(defn deep-flat-chain [n] (reduce (fn [acc _] (r/group (r/doc-cat (r/text "a") r/line acc))) (r/text "z") (range n)))`. (1) `(is (= (r/layout (deep-flat-chain 2000) 1000000) (r/layout (deep-flat-chain 2000) ##Inf)))` — large finite width on an all-fitting doc renders identically to ##Inf. (2) ADVERSARIAL hardline-vs-line guard that pins why option (b) is wrong and why the (= mode :flat) fix is right: `(let [inner (r/group (r/doc-cat (r/text "x") r/hardline (r/text "y"))) doc (r/group (r/doc-cat (r/text "a") r/line inner r/line (r/text "b")))] (is (= "a x\ny b" (r/layout doc ##Inf))) (is (= "a x\ny b" (r/layout doc 1000000))))` — at large finite width the outer group still fits flat (line→space) while the inner hardline still breaks; identical to ##Inf. Runs on JVM/bb/CLJS (no platform gating; pure value comparison).
    - Gating: None — pure string-equality assertions, portable across JVM/Babashka/ClojureScript.
  - `test/meme/tools/render_test.cljc` → **large-flat-input-layout-is-not-quadratic**
    - Assert: Perf-budget scar (the actual O(n^2) regression net; also closes the COVERAGE GAP — the suite has deep-nest correctness tests but no large-flat-input perf coverage). Use the same `deep-flat-chain` helper at n=8000. Warm once `(r/layout doc 1000000)`, then measure a single layout at width 1000000 and assert it completes well under a generous wall-clock budget: `(is (< elapsed-ms 1000))`. Patched is ~15ms (≈65x margin); pre-fix is ~2481ms warmed (trips reliably). Compute elapsed with a portable timer. JVM/bb only to avoid CLJS timing flakiness (Node warmup is noisy and CLJS test runner shares the same algorithm, already covered by the correctness test above).
    - Gating: #?(:clj ...) only — wrap the entire deftest body (or the timed assertion) in `#?(:clj ...)`; timer via `(/ (- (System/nanoTime) start) 1e6)`. Do not run the wall-clock assertion on :cljs (Node timing is flaky); the correctness test `finite-large-width-flat-fit-matches-infinite` provides the cross-platform guard.

- **Fix:** `src/meme/tools/render.cljc` — layout function, DocGroup branch, lines 164-173 (specifically the condition at line 168 `(if (infinite? width) ...)`)

  Extend the early-flat condition to also fire when the work item's mode is already :flat. Change line 168 from `(if (infinite? width)` to `(if (or (infinite? width) (= mode :flat))`. Rationale: a DocGroup reached in :flat mode is inside an ancestor group that already committed to flat layout, so it is necessarily flat — running fits? on it (and re-scanning the whole tail) is redundant work that produces the same decision. Hardlines nested inside it still break (handled by the DocLine branch at lines 146-156 independent of the group decision), preserving output exactly. Verified output-identical to the current code across widths {1,3,5,40,1000,##Inf} for deep chains, wide-breaking groups, nested-indent docs, and the adversarial hardline-with-line-sibling case; verified linear perf (n=6400 at width 1e6: 14ms patched vs 1712ms pre-fix). Update the comment block at lines 165-167 to note the mode==:flat short-circuit alongside the ##Inf one. Do NOT implement option (b) (width>=flat-total → ##Inf): disproven above — it corrupts output for groups holding a hardline beside a line sibling. Leave fits? (lines 91-121) unchanged; the :break-mode path still correctly runs fits? so an inner group can fit flat inside a broken parent.

---

## B12 - Cross-platform CI: convert the bb/native-image blind spot into real checks

**Effort:** large · **Items:** 6

**Root cause:** One structural root cause with several faces: the toolkit ships three execution tiers (JVM, Babashka/SCI-GraalVM, ClojureScript) but the .cljc-path coverage on the two non-JVM tiers is partial, so platform-specific behavior is exercised on only one tier. Concretely: (a) the only GraalVM/SCI tier in CI (the `test-babashka` job, ci.yml lines 35-43) checks out WITHOUT submodules and runs ONLY `bb test-meme` (bb.edn lines 5-8 -> meme.test-runner over .m1clj examples). The interop-sensitive .cljc namespaces (meme.tools.clj.resolve, meme.tools.clj.cst-reader, and the three sovereign guest printers' TaggedLiteral/ReaderConditional branches at m1clj-lang/src/m1clj_lang/printer.cljc:728/763, m2clj-lang/src/m2clj_lang/printer.cljc:783/818, clj-lang/src/clj_lang/printer.cljc:638/673) never run under Babashka in CI, and never run on actual native-image at all. (b) host_interop_guard_test.clj bans only the direct dot-field form via #\"\\(\\s*\\.-(?:tag|form|splicing)\\b\" (line 36) -- it would MISS the `(. x -tag)` dot-special form and `(.getTag/.getForm/.getSplicing x)` method-call interop, both of which also throw MissingReflectionRegistrationError on native-image. (c) the :cljs number-rejection branch (resolve.cljc:311-354) and the MAX_SAFE_INTEGER precision guard (resolve.cljc:369-373) have ZERO :cljs assertions in resolve_test.cljc. (d) the AST sugar-preservation transparency tests (emit_test.cljc:227-258, 309-343) are #?(:clj ...)-gated though they call portable lang/format-m1clj, so the headline syntactic-lens claim is unverified on CLJS. (e) the Jazzer fuzzers (bb fuzz-quick, bb.edn:24-31) never run in CI. (f) generative_cljs_test.cljc explicitly omits char/ratio/bigdec/hex/reader-cond/tagged/meta generators (lines 13-14, 40-54) and runs only 100 iterations. None of these are single-line code bugs; they are coverage/infra gaps that let a real native-image or CLJS regression ship invisibly. Confirmed evidence: the printer branches now use portable keyword access (:tag/:form) and are unguarded so they DO run on every tier when something invokes them -- but in CI nothing invokes them on the bb tier except the single .m1clj example 16_printer_host_interop.m1clj, which only touches the m1clj printer, not m2clj/clj-lang.

**Shared fix:** Items B12-1 and B12-2 share the native-image hardening theme but touch different files (CI/bb.edn task + a new bb-runnable test harness vs. the static guard regex) and must both land. B12-1's new `bb test-portable` task is the single linchpin that turns the bb tier into a real .cljc gate; it should require-and-run the interop-sensitive .cljc test namespaces under Babashka via clojure.test (confirmed bb bundles clojure.test and `run-tests` resolves: `bb -e \"(require '[clojure.test])\"` returned :ok true). bb does NOT bundle test.check or the cognitect runner, so `test-portable` must NOT pull in generative namespaces -- it should require ONLY plain-clojure.test .cljc namespaces: meme.tools.clj.resolve-test, meme.tools.clj.cst-reader-test, m1clj-lang.printer-test, m2clj-lang.printer-test, clj-lang.printer-test (and optionally meme.tools.clj.forms-test). Items B12-3 (CLJS number assertions) and B12-4 (un-gate canon-preserves) both widen CLJS .cljc coverage and are independent edits to two different test files. B12-5 (fuzz in CI) and B12-6 (broaden generative_cljs) are independent. There is no single code change that fixes multiple items; this batch is fundamentally additive test-infra work. IMPORTANT ordering inside the batch: add `bb test-portable` (B12-1) and the new :cljs assertions (B12-3) / un-gated tests (B12-4) FIRST and confirm green on JVM/CLJS, THEN wire them into CI, so a red CI job is never introduced before the asserting tests exist. The B12-3 CLJS assertions, when run under bb test-portable too, are a bonus second-tier check of the same code path.

**Dependencies:** Sequence AFTER all behavioral-bug batches that touch resolve.cljc number paths, the three guest printers' TaggedLiteral/ReaderConditional branches, and the cst-reader, because B12 adds the CI gates that will START enforcing those paths on the bb and CLJS tiers -- if a sibling batch leaves resolve.cljc or a printer branch broken on one tier, B12's new jobs will (correctly) go red and the failure will be attributed to B12. Specifically: (1) any batch fixing :cljs number rejection / MAX_SAFE_INTEGER behavior in resolve.cljc must land before B12-3's CLJS assertions are pinned; (2) any batch fixing a guest printer TaggedLiteral/ReaderConditional regression must land before B12-1's bb test-portable starts running those printer_test namespaces under Babashka; (3) any batch changing sugar-preservation in the AST/printer (deref/var/quote/anon-fn/namespaced-map/meta) must land before B12-4 un-gates the canon-preserves tests on CLJS. No code dependency the other way: B12 does not modify src/, only ci.yml, bb.edn, and test files. The new GraalVM native-image smoke job (B12-1) depends on a bb-native-image build step being feasible; if that proves heavy in CI, gate it behind the existing pattern (run on push/tag, not every PR) -- but the bb test-portable job (JVM-bb, no native-image) is the cheap, must-have part and has no external dependency.

### Babashka CI tier runs only .m1clj examples; the interop-sensitive .cljc namespaces (resolve, cst-reader, three guest printer Tagged/RC branches) are never exercised under GraalVM/SCI  — **HIGH**

- **Location:** .github/workflows/ci.yml:35-43 (test-babashka job: checkout w/o submodules, runs only `bb test-meme`); bb.edn:5-8 (test-meme -> meme.test-runner, .m1clj examples only); .cljc ns left uncovered on bb: src/meme/tools/clj/resolve.cljc, src/meme/tools/clj/cst_reader.cljc, printer branches m1clj-lang/src/m1clj_lang/printer.cljc:728 & :763, m2clj-lang/src/m2clj_lang/printer.cljc:783 & :818, clj-lang/src/clj_lang/printer.cljc:638 & :673
- **Reproduce** (cli):
```clojure
bb test-meme   # the ONLY bb-tier CI command; runs meme.test-runner over test/examples/tests/*.m1clj. Only 16_printer_host_interop.m1clj touches a printer Tagged branch, and only the m1clj one (via m1clj-lang.api). m2clj/clj-lang printer branches and resolve.cljc/cst-reader.cljc never run under Babashka in CI.
```
  - **Expected:** A bb-tier CI step that loads and runs meme.tools.clj.resolve-test, meme.tools.clj.cst-reader-test, and the three guest printer_test namespaces under Babashka, so a .cljc-path regression that crashes on GraalVM/SCI is caught.
  - **Actual:** No such step exists. The bb tier sees zero .cljc clojure.test assertions; every .cljc-path regression is invisible to native-image until it ships.

- **Tests:**
  - `bb.edn` → **(new bb task) test-portable**
    - Assert: Add a `test-portable` bb task that `(require ...)` the plain-clojure.test .cljc test namespaces -- meme.tools.clj.resolve-test, meme.tools.clj.cst-reader-test, m1clj-lang.printer-test, m2clj-lang.printer-test, clj-lang.printer-test (optionally meme.tools.clj.forms-test) -- then calls (clojure.test/run-tests <those ns symbols>) and (System/exit) nonzero if {:fail+:error} > 0. Must NOT require test.check/cognitect-runner namespaces (bb lacks them). Confirmed bb bundles clojure.test and resolves run-tests.
    - Gating: bb task body is EDN evaluated by Babashka; no #?() needed. The .cljc test namespaces it requires must already be bb-loadable (they are: they avoid clojure.lang.* field interop and use #?(:clj/:cljs) gating).
  - `test/examples/tests/17_printer_host_interop_all_guests.m1clj` → **(new .m1clj example, eval-based)**
    - Assert: Mirror 16_printer_host_interop.m1clj but exercise ALL THREE guests' forms->X plain-form Tagged branch under the bb/native-image tier: require m1clj-lang.api, m2clj-lang.api, clj-lang.api; def(tl tagged-literal('foo/bar [1 2])); assert that m/forms->m1clj([tl]), the m2clj forms->m2clj([tl]), and clj forms->clj([tl]) each return the expected string and DO NOT throw. This is the only tier that runs on real native-image, so it must touch all three sovereign printers (per guest-sovereignty: 16_ only covers m1clj).
    - Gating: n/a (.m1clj eval example, numeric-prefixed after 16_)

- **Fix:** `bb.edn (add test-portable task) AND .github/workflows/ci.yml (wire it in + optional native-image smoke job)` — bb.edn :tasks map (add `test-portable`); ci.yml test-babashka job lines 35-43, plus a new push/tag-gated native-image smoke job

  1) bb.edn: add `test-portable {:doc "Run interop-sensitive .cljc namespaces under Babashka (GraalVM/SCI tier)" :task (do (require '[clojure.test] 'meme.tools.clj.resolve-test 'meme.tools.clj.cst-reader-test 'm1clj-lang.printer-test 'm2clj-lang.printer-test 'clj-lang.printer-test) (let [{:keys [fail error]} (clojure.test/run-tests 'meme.tools.clj.resolve-test 'meme.tools.clj.cst-reader-test 'm1clj-lang.printer-test 'm2clj-lang.printer-test 'clj-lang.printer-test)] (System/exit (if (pos? (+ fail error)) 1 0))))}`. 2) ci.yml test-babashka: add `- run: bb test-portable` after the existing `bb test-meme` line. 3) Optionally add a `test-native-image` job (push/tag-gated, not per-PR) that builds a bb native-image and runs `bb meme run test/examples/tests/16_...m1clj` + the new 17_ example; if too heavy, defer it and rely on the JVM-bb test-portable step as the cheap 90% win. test-babashka is already in the deploy `needs` list (ci.yml:97).

- **Risk:** Low-moderate. Risk: a .cljc test namespace pulls in a require bb can't load (e.g. java.util.regex specifics) -- mitigate by requiring ONLY the five named namespaces and verifying `bb test-portable` is green locally before wiring CI. The native-image smoke job is the heaviest piece; if bb native-image build is too slow for every PR, ship only the JVM-bb `test-portable` step and defer the full native-image job to nightly/push.

---

### host_interop_guard_test regex bans only `(.-tag …)`; misses the `(. x -tag)` dot-special form and `(.getTag/.getForm/.getSplicing x)` method-call interop that also crash on native-image  — **MEDIUM**

- **Location:** test/meme/host_interop_guard_test.clj:32-36 (banned-interop = #"\(\s*\.-(?:tag|form|splicing)\b"); deftest no-host-field-interop-on-tagged-literal-or-reader-conditional at lines 56-64
- **Reproduce** (unit-repl):
```clojure
(re-find #"\(\s*\.-(?:tag|form|splicing)\b" "(. x -tag)")  ;; => nil  (MISS)
(re-find #"\(\s*\.-(?:tag|form|splicing)\b" "(.getTag x)")  ;; => nil  (MISS)
(re-find #"\(\s*\.-(?:tag|form|splicing)\b" "(.getForm rc)") ;; => nil  (MISS)
```
  - **Expected:** The guard should flag ALL three host-field access shapes that throw MissingReflectionRegistrationError on native-image: `(.-tag x)`, the dot-special `(. x -tag)`, and method-call `(.getTag x)`/`(.getForm x)`/`(.getSplicing x)`.
  - **Actual:** Only `(.-tag x)` is detected. A future regression using `(. x -tag)` or `(.getForm rc)` would pass the guard and ship a native-image crash. Confirmed: a grep for these shapes across src/m1clj-lang/m2clj-lang/clj-lang src returns nothing today, so hardening the regex stays GREEN now and catches the future regression class.

- **Tests:**
  - `test/meme/host_interop_guard_test.clj` → **banned-interop-regex-catches-all-host-access-shapes (NEW deftest, asserts the regex itself)**
    - Assert: Assert the (hardened) banned-interop pattern matches each forbidden shape and does NOT match prose / safe code: (is (re-find banned-interop "(.-tag x)")), (is (re-find banned-interop "(. x -tag)")), (is (re-find banned-interop "(.getTag x)")), (is (re-find banned-interop "(.getForm rc)")), (is (re-find banned-interop "(.getSplicing rc)")); negative cases proving no false positives: (is (not (re-find banned-interop ".-tag in a comment"))), (is (not (re-find banned-interop "(:tag x)"))), (is (not (re-find banned-interop "(.getTagline x)"))) -- the \b word boundary must keep getTag from matching getTagline-style names. Pins the regex contract so a future loosening is caught.
    - Gating: .clj file, JVM-only (already a JVM-only meta-test); no #?() needed.
  - `test/meme/host_interop_guard_test.clj` → **no-host-field-interop-on-tagged-literal-or-reader-conditional (EXTEND existing, lines 56-64)**
    - Assert: Keep the whole-tree scan but driven by the hardened banned-interop. After hardening, confirm it still reports zero hits across src/m1clj-lang/src/m2clj-lang/src/clj-lang/src (confirmed clean today). No assertion change beyond the regex swap; the existing (is (empty? hits) ...) now also guards the two new shapes.
    - Gating: .clj, JVM-only.

- **Fix:** `test/meme/host_interop_guard_test.clj` — the `banned-interop` def at lines 32-36 (and update the docstring at lines 1-24 to describe the broadened scope)

  Replace the single regex with a combined alternation covering all three shapes: `(def ^:private banned-interop #"\(\s*(?:\.-(?:tag|form|splicing)\b|\.\s+\S+\s+-(?:tag|form|splicing)\b|\.(?:getTag|getForm|getSplicing)\b)")`. Alternatives: (a) `\.-tag` dot-field; (b) `\. <target> -tag` dot-special form `(. x -tag)`; (c) `\.getTag`/`\.getForm`/`\.getSplicing` method-call. Keep trailing `\b` so getTagline-style names don't false-positive. Update the docstring scope paragraph (currently 'Scope: the direct field-access call form `(.-tag …)`') to enumerate all three banned shapes. The dot-special middle alternative is a heuristic; accept slight over-broadness because those accessors are never legitimately method-style on Tagged/RC.

- **Risk:** Low. The dot-special alternative is heuristic and could in theory match an unrelated `(. obj -tag-like)`; mitigate via the \b boundary and the negative-case assertions in the new deftest. Confirmed zero current hits, so hardening cannot turn the suite red on existing code.

---

### CLJS number-rejection branch (42N/1.5M/ratio/hex/radix/octal) and MAX_SAFE_INTEGER precision guard have ZERO CLJS assertions  — **HIGH**

- **Location:** src/meme/tools/clj/resolve.cljc:311-354 (the :cljs branch rejecting N/M/ratio/hex/radix/octal/invalid-octal) and :369-373 (the :cljs MAX_SAFE_INTEGER guard inside resolve-number's :else plain-integer arm); test/meme/tools/clj/resolve_test.cljc has NO :cljs number assertions (only :cljs refs are regex/char/inst/uuid/keyword at lines 68,69,85,115,121,130,140,155,167,171,175)
- **Reproduce** (unit-repl):
```clojure
;; under CLJS (cljs.test / node):
(resolve/resolve-number "42N" {:line 1 :col 1})    ;; expected: throws 'BigInt literals (N suffix) are not supported in ClojureScript'
(resolve/resolve-number "0xFF" {:line 1 :col 1})   ;; expected: throws 'Hex literals are not supported in ClojureScript'
(resolve/resolve-number "2r1010" {:line 1 :col 1}) ;; expected: throws 'Radix literals ...'
(resolve/resolve-number "010" {:line 1 :col 1})    ;; expected: throws 'Octal literals ...'
(resolve/resolve-number "9007199254740993" {:line 1 :col 1}) ;; expected: throws MAX_SAFE_INTEGER precision error
```
  - **Expected:** CLJS assertions that each of N/M/ratio/hex/radix/octal throws the specific message, and that an integer beyond Number.MAX_SAFE_INTEGER (9007199254740991) throws the precision-loss error while a value at/below the limit resolves to a plain number.
  - **Actual:** No CLJS assertions exist for any of these paths. The behavior in resolve.cljc:311-374 is entirely unverified on the platform it is written for; silent precision loss on a large int (if the guard regresses) would be undetectable.

- **Tests:**
  - `test/meme/tools/clj/resolve_test.cljc` → **resolve-number-cljs-rejections (NEW, :cljs-gated)**
    - Assert: Wrap in `#?(:cljs (deftest resolve-number-cljs-rejections ...))`. Assert each unsupported literal throws with the exact message via thrown-with-msg?, reusing the established `js/Error` matcher form from lines 167/171/175: (is (thrown-with-msg? js/Error #"BigInt literals" (resolve/resolve-number "42N" loc))); same for "1.5M" -> #"BigDecimal", "1/2" -> #"Ratio", "0xFF" -> #"Hex", "2r1010" -> #"Radix", "010" -> #"Octal", "08" -> #"Invalid number".
    - Gating: Whole deftest inside #?(:cljs ...). No :clj counterpart here -- the :clj number-format tests already exist as resolve-number-formats (lines 16-29).
  - `test/meme/tools/clj/resolve_test.cljc` → **resolve-number-cljs-precision-guard (NEW, :cljs-gated)**
    - Assert: #?(:cljs (deftest resolve-number-cljs-precision-guard ...)). Assert: (is (= 42 (resolve/resolve-number "42" loc))) sanity; (is (= 9007199254740991 (resolve/resolve-number "9007199254740991" loc))) the exact MAX_SAFE_INTEGER boundary resolves; (is (thrown-with-msg? js/Error #"safe integer range" (resolve/resolve-number "9007199254740993" loc))) -- one past the limit throws. Pins resolve.cljc:369-373 against silent-precision-loss regression.
    - Gating: Whole deftest inside #?(:cljs ...).

- **Fix:** `test/meme/tools/clj/resolve_test.cljc` — append after resolve-number-invalid (line 33), inside the Numbers section

  Add the two new #?(:cljs ...)-gated deftests above. No src/ change -- the behavior already exists in resolve.cljc:311-374; this finding is purely a coverage gap. The new tests are picked up by the :cljs-test runner (deps.edn:24-34, pattern .*-test$) and are no-ops under JVM (cognitect runner) and bb test-portable. Verify by running `clojure -M:cljs-test` (or `bb test-cljs`).

- **Risk:** Low. Pure additions of CLJS assertions over existing behavior. Only risk: choosing the wrong CLJS error-matcher form -- mitigate by copying the established `#?(:cljs js/Error)` thrown-with-msg? pattern already used at resolve_test.cljc:167/171/175. Must run on the actual CLJS tier (node) to confirm green.

---

### AST sugar-preservation transparency tests (canon-preserves-*) are #?(:clj ...)-gated though they call portable format-m1clj, so the syntactic-lens claim is unverified on CLJS  — **MEDIUM**

- **Location:** test/meme/regression/emit_test.cljc: canon-preserves-deref-sugar (227-236), canon-preserves-var-sugar (238-247), canon-preserves-quote-sugar (249-258), canon-preserves-anon-fn-sugar (309-317), canon-preserves-namespaced-map (319-329), canon-preserves-meta-chain (331-343) -- all wrapped in #?(:clj (deftest ...)) despite their first testing block calling only lang/format-m1clj (portable)
- **Reproduce** (format-roundtrip):
```clojure
;; portable, currently only asserted on JVM:
(lang/format-m1clj "@my-very-long-atom-name" {:width 10})  ;; expect starts-with "@", no "clojure.core/deref"
(lang/format-m1clj "#'some.ns/my-var" {:width 5})          ;; expect starts-with "#'", no "var("
(lang/format-m1clj "'my-long-symbol-name" {:width 5})      ;; expect starts-with "'", no "quote("
```
  - **Expected:** The format-m1clj (source-driven AST path) assertions -- which exercise the headline 'm1clj is a syntactic lens; notation survives' claim -- run on CLJS too, since format-m1clj is portable (.cljc) and CLJS is a first-class tier.
  - **Actual:** Every canon-preserves-* deftest is #?(:clj ...)-gated, so the lens claim is verified only on the JVM. The :cljs tier never checks that @-sugar/var-sugar/quote-sugar/anon-fn/namespaced-map/meta survive formatting. NOTE: the SECOND testing block in deref/var/quote (e.g. emit_test.cljc:233-236) uses fmt-canon/format-form on a plain form -- also portable -- so the whole deftest can move to portable; if any sub-assertion is CLJS-divergent, split rather than un-gate it.

- **Tests:**
  - `test/meme/regression/emit_test.cljc` → **canon-preserves-deref-sugar / -var-sugar / -quote-sugar / -anon-fn-sugar / -namespaced-map / -meta-chain (EXISTING -- un-gate)**
    - Assert: Remove the #?(:clj ...) wrapper so each deftest runs on JVM, bb, AND CLJS. Keep all existing assertions (str/starts-with?, not str/includes? "clojure.core/deref"/"var("/"quote(", etc.). For canon-preserves-namespaced-map (lines 319-329) confirm the #::foo auto-resolve case (line 327) behaves identically on CLJS -- if auto-resolve diverges, gate ONLY that inner testing block with #?(:clj ...) and leave the rest portable. These are RENDERED-STRING assertions (not value-equality), so they correctly catch notation corruption per the batch note.
    - Gating: Default un-gated (#?() removed). Fallback: if a specific inner testing block is CLJS-divergent, wrap just that block in #?(:clj ...) rather than re-gating the whole deftest.

- **Fix:** `test/meme/regression/emit_test.cljc` — lines 227, 238, 249, 309, 319, 331 (the `#?(:clj` opening of each canon-preserves-* deftest) and their matching closing parens

  Delete the `#?(:clj` ... `)` reader-conditional wrapper around each of the six canon-preserves-* deftests, leaving the bare `(deftest canon-preserves-... ...)`. This makes them run on every tier via the existing :cljs-test runner (deps.edn:24-34). Before un-gating, run `clojure -M:cljs-test` to confirm each passes on CLJS; if format-m1clj output differs on CLJS for the namespaced-map auto-resolve case, narrow the gate to that inner block only.

- **Risk:** Moderate -- un-gating could surface a real CLJS divergence in format-m1clj (e.g. namespaced-map auto-resolve, or width-driven layout). That is the POINT of the finding (the lens claim may not actually hold on CLJS), but it means landing this requires running the CLJS suite and possibly narrowing the gate to an inner block or filing a follow-up bug. Do not blindly un-gate without a green CLJS run.

---

### Jazzer fuzzers (bb fuzz-quick) never run in CI -- no automated detection of new crash-corpus entries  — **MEDIUM**

- **Location:** bb.edn:22-57 (fuzz-build, fuzz-quick, fuzz tasks; fuzz writes reproducers/artifacts to fuzz/corpus/crashes/ per lines 54-55); .github/workflows/ci.yml has no fuzz job; fuzz/corpus/ is gitignored (.gitignore contains `fuzz/corpus/`), fuzz/corpus/crashes exists but is empty
- **Reproduce** (cli):
```clojure
bb fuzz-build && bb fuzz-quick   # 7 targets x 50K runs; any crash writes a reproducer into fuzz/corpus/crashes/. Run only manually today; CI never runs it, so a fuzzer-discoverable crash can merge undetected.
```
  - **Expected:** A time-boxed CI step (nightly or per-PR) that builds the fuzzer uberjar, runs a short fuzz budget per target, and FAILS the job if any new file lands in fuzz/corpus/crashes/.
  - **Actual:** No fuzz job in ci.yml. The Jazzer harness exists and works locally but provides zero CI signal.

- **Tests:**
  - `bb.edn` → **(new bb task) fuzz-ci**
    - Assert: Add a `fuzz-ci` task that: (1) records the crash-dir file count at start (fuzz/corpus/crashes should be empty), (2) runs a SHORT budget per target (e.g. -max_total_time=30 -runs=20000, smaller than fuzz-quick's 60s to fit CI), (3) after the run, checks (babashka.fs/list-dir "fuzz/corpus/crashes") -- if any NEW entry appeared, prints the reproducer path and (System/exit 1). Assertion: crash-dir file count after == count before (0). Reuse the target list/class mapping from the existing `fuzz` task (bb.edn:32-56).
    - Gating: bb task; JVM-bb (Jazzer needs the JVM). No native-image.

- **Fix:** `bb.edn (add fuzz-ci task) AND .github/workflows/ci.yml (new test-fuzz job)` — bb.edn :tasks (add fuzz-ci); ci.yml (new test-fuzz job, schedule- or push-gated)

  1) bb.edn: add `fuzz-ci` wrapping the 7 targets with a small -max_total_time budget and a post-run check that fuzz/corpus/crashes gained no files (exit 1 if it did). 2) ci.yml: add a `test-fuzz` job (ubuntu, temurin 21, setup-clojure cli+bb) running `bb fuzz-build` then `bb fuzz-ci`. Gate it via a `schedule:` (nightly) OR push-on-main trigger to keep per-PR latency low. Do NOT add test-fuzz to the deploy `needs` list initially (fuzzing is probabilistic; a flaky timeout shouldn't block deploy) -- advisory/scheduled. Upload any crash reproducer as a CI artifact for triage. fuzz/corpus is gitignored, so check the working-tree dir after the run, not git.

- **Risk:** Moderate. Fuzzing is nondeterministic and time-bounded; a per-PR fuzz job risks flakiness/latency. Mitigate by (a) a small fixed budget, (b) scheduling nightly rather than per-PR, (c) NOT gating deploy on it. The crash-detection check is deterministic (file appeared or not), so the job only fails on a genuine new reproducer.

---

### CLJS generative subset is narrow: no char/ratio/bigdec/hex/reader-cond/tagged/meta generators, low run counts  — **LOW**

- **Location:** test/meme/generative_cljs_test.cljc:13-14 (header explicitly says 'no chars, ratios, BigDecimal, BigInt'), :40-54 (gen-number = small-int/large-int*/double only; gen-primitive omits char/regex/tagged/meta), defspec run counts all 100 (lines 139,143,147,165,177)
- **Reproduce** (eval-pipeline):
```clojure
;; The CLJS generative suite never generates: char literals (\a), CLJS-legal regex, tagged literals (#inst/#uuid), reader conditionals (#?), or metadata (^:foo). A CLJS-specific print->read roundtrip bug in any of those categories is never surfaced by generative_cljs_test.
```
  - **Expected:** A broadened CLJS generator set covering CLJS-legal char literals, regex, tagged literals (#uuid/#inst), and metadata-on-form, plus a modest run-count bump, so the cross-platform property net matches the JVM generative_test's breadth (minus genuinely JVM-only literals like ratio/bigdec/bigint, which CLJS rejects and are covered by B12-3's unit assertions).
  - **Actual:** Generators are limited to numbers/strings/keywords/symbols/booleans/nil and collections; 100 runs each. Whole categories of CLJS-specific reader/printer behavior go untested by property tests.

- **Tests:**
  - `test/meme/generative_cljs_test.cljc` → **(extend generators) gen-char-literal, gen-tagged-literal, gen-meta-form; bump defspec counts**
    - Assert: Add CLJS-portable leaf generators: (a) gen-char from a safe ASCII set (\a \space \newline \tab) -- chars roundtrip on CLJS; (b) gen-tagged for #uuid (gen/uuid -> tagged-literal 'uuid) and #inst, since resolve_test already proves these resolve on CLJS (lines 111-130); (c) gen-meta-form attaching ^{:k v} metadata to a symbol/collection. Fold into gen-primitive/gen-form. Keep roundtrip-ok? (print via fmt-flat, re-read via lang/m1clj->forms, assert =). For value-equality-blind categories (tagged literals reading back as the same type), ALSO add a dedicated property asserting the rendered string starts with the right dispatch (#uuid/#inst), per the batch note that value-equality can't catch notation/type corruption. Bump core roundtrip defspec counts from 100 to ~200-300. Explicitly DO NOT add ratio/bigdec/bigint/hex/radix/octal generators -- CLJS rejects those (resolve.cljc:311-354); they are covered by B12-3's targeted unit assertions.
    - Gating: File is .cljc run on JVM+CLJS via :cljs-test. New generators must be CLJS-legal (no ratio/bigint). The tagged/uuid generators rely on cljs.core/uuid + tagged-literal, both portable; gate any category that is JVM-only-legal with #?().

- **Fix:** `test/meme/generative_cljs_test.cljc` — gen-number/gen-primitive (lines 40-54), gen-form (lines 106-121), defspec counts (139,143,147,165,177); update the header docstring (lines 1-14) to reflect the broadened scope

  Add gen-char (safe ASCII chars), gen-tagged (#uuid via gen/uuid, optionally #inst), and gen-meta-form (^{:k v} on symbol/coll); include them in gen-primitive and gen-form. Add a dedicated rendered-string property for tagged literals (assert printed output begins with the correct #tag, not just value-equality). Bump core roundtrip defspecs to ~200-300 iterations. Keep ratio/bigdec/bigint OUT (CLJS-illegal). Purely additive test breadth; no src/ change.

- **Risk:** Low. Pure test-breadth addition. Risk: a newly-generated category surfaces a genuine CLJS roundtrip bug -- the intended outcome, but means landing this may require filing/fixing a follow-up bug (out of B12 scope) or temporarily narrowing the generator. Higher run counts add modest CLJS suite runtime; keep the bump <=300.

---

## B13 — Documentation / CLI-surface drift

**Effort:** small · **Items:** 6

**Root cause:** Six independent documentation-vs-code drifts, all confirmed against the current working tree. They share no single code root cause — the code is correct in every case; the docs lag behind it. Group cause: doc enumerations (CLI command tables, guest lists, pipeline stage names, platform-behavior notes) were not updated when the code added `to-m2clj`, the `from-meme`/`from-clj` aliases, CLJS tagged-literal resolution, the m2clj third guest, the independent clj-lang printer, and the renamed `strip-source-preamble` preamble step. NOTE: one sub-claim in the brief is itself stale — finding (e)'s "canon requires parser.api" is NOT present as a literal claim anywhere; the only false sentence is m1clj-lang/CLAUDE.md:46 ("reuses ... m1clj's printer in :clj mode"). CLAUDE.md:175 already scopes parser.api correctly to clj->m1clj/clj->m2clj converters. Also: finding (c) says the from-clj alias is documented in api.md while from-meme isn't — but in api.md NEITHER alias is documented (both appear only in CLI --help at cli.clj:451/497/499); both should be added.

**Shared fix:** All six are pure prose edits to Markdown files; no source code, no tests, no behavior changes. They are mutually independent — each can be applied/reverted alone. None require platform gating because no test code is produced. Authoritative sources to align against (all re-confirmed this session): (a) resolve.cljc:451-458 docstring + PRD.md:242-245; (b)/(c) live `bb meme` help output (m1clj, m2clj, clj langs; to-m2clj shown; from-meme/from-clj aliases shown) and cli.clj:264-270/451-454/497-500; (d) README.md:40; (e) clj-lang/CLAUDE.md:13,17 + clj-lang/src/clj_lang/printer.cljc (724 lines) + m1clj-lang canon ns require block (printer+form-shape+render only); (f) cli.clj:38, run.clj:109, parser/api.cljc:37 all call stages/strip-source-preamble, defined at stages.cljc:349-355 as (-> source strip-bom strip-shebang). Recommended verification after edits: re-run `bb meme | head` and confirm the api.md table/PRD rows match the help output verbatim; grep the four CLAUDE.md/README files for any residual "throws an error" / "m1clj's printer in :clj" / "strip-shebang" stage-name strings.

**Dependencies:** No code dependencies on any other batch (B1–B12) — these are doc-only edits and can land in any order, ideally LAST so the docs reflect whatever code fixes the other batches ship. One soft coupling: if a code batch changes CLI commands, the tagged-literal resolver, the pipeline stage names, or guest enumeration, re-confirm these doc edits against the post-fix code before merging. No ordering constraint among the six items themselves.

### (a) api.md falsely states CLJS resolve-tagged-literal throws; code resolves #inst/#uuid and falls back to TaggedLiteral  — **HIGH**

- **Location:** doc/api.md:580 (final sentence under '### resolve-tagged-literal'). Contradicted by src/meme/tools/clj/resolve.cljc:459-493 (CLJS branch: 'inst → js/Date, 'uuid → cljs.core/uuid, :else → tagged-literal) and its own docstring at resolve.cljc:451-458, AND by doc/PRD.md:242-245 which already documents the correct CLJS behavior.
- **Reproduce** (format-roundtrip):
```clojure
Read doc/api.md:580 -> 'JVM: produces a `TaggedLiteral` object via `clojure.core/tagged-literal`. CLJS: throws an error.' Compare to resolve.cljc:469-493 CLJS cond branch and PRD.md:242-245.
```
  - **Expected:** Doc should say CLJS resolves #inst -> js/Date and #uuid -> cljs.core/UUID at read time, and unknown tags fall back to a TaggedLiteral (cljs.core has no *data-readers* analogue, so user-registered CLJS tags are not consulted).
  - **Actual:** Doc says 'CLJS: throws an error.' which is factually wrong — no CLJS path throws for a well-formed tagged literal; only malformed #inst/#uuid values raise via errors/meme-error.

- **Tests:**

- **Fix:** `doc/api.md` — line 580 (sentence: 'Resolve a tagged literal. JVM: produces a `TaggedLiteral` object via `clojure.core/tagged-literal`. CLJS: throws an error.')

  Replace the whole sentence with: 'Resolve a tagged literal, mirroring `clojure.core/read-string`. JVM/Babashka: if the tag has a registered data-reader (`*data-readers*` or `default-data-readers`, which covers `#inst` → `java.util.Date` and `#uuid` → `java.util.UUID`), apply it; otherwise produce a `TaggedLiteral` via `clojure.core/tagged-literal`. CLJS: `#inst` resolves to `js/Date` and `#uuid` to `cljs.core/UUID` at read time; unknown tags fall back to a `TaggedLiteral` (cljs.core has no `*data-readers*` analogue, so user-registered CLJS tags are not consulted). Malformed `#inst`/`#uuid` values raise a parse error.' This now matches resolve.cljc:451-458 and PRD.md:242-245 verbatim in intent.

- **Risk:** None — prose only. Ensure wording stays consistent with PRD.md:242-245 so the two docs don't re-diverge.

---

### (b) `meme to-m2clj` command implemented but absent from api.md command table and PRD requirements table  — **MEDIUM**

- **Location:** Implemented at src/meme/cli.clj:264-270 (defn to-m2clj), dispatched at cli.clj:500 (:cmds ["to-m2clj"]), printed in help at cli.clj:453-454. Live `bb meme` help shows it. Missing from doc/api.md command table (lines 534-544) and from doc/PRD.md CLI requirements table (rows C3a/C3b at PRD.md:174-175).
- **Reproduce** (cli):
```clojure
bb meme   # observe help lists 'meme to-m2clj <file|dir> [--stdout]'. Then grep doc/api.md and doc/PRD.md for 'to-m2clj' -> no match in the api.md command table or PRD table.
```
  - **Expected:** to-m2clj appears in both the api.md '### Commands' table and the PRD CLI requirements table.
  - **Actual:** to-m2clj appears in neither; only to-clj and to-m1clj are documented.

- **Tests:**

- **Fix:** `doc/api.md` — command table at line 539 (row '| `meme to-m1clj <file\|dir>` | Convert `.clj`/`.cljc`/`.cljs` files to `.m1clj`. |'); ALSO doc/PRD.md after line 175 (C3b row).

  In doc/api.md: insert a new table row immediately after the to-m1clj row (after line 539): '| `meme to-m2clj <file\|dir>` | Convert `.clj`/`.cljc`/`.cljs` files to `.m2clj` (m2clj guest; bare-paren list syntax). |'. In doc/PRD.md: insert a new row after line 175 (the C3b row): '| C3c | `meme to-m2clj <file\|dir>` — convert .clj/.cljc/.cljs files to .m2clj | Done |'. (See also item (c) for updating the api.md:546 prose that enumerates which commands accept --stdout.)

- **Risk:** Low. Keep the PRD ID scheme consistent (C3a/C3b → add C3c, not a renumber). Do not touch the C5/C8 rows.

---

### (c) CLI aliases `from-meme` (for to-clj) and `from-clj` (for to-m1clj) are undocumented in api.md  — **LOW**

- **Location:** from-meme dispatched at src/meme/cli.clj:497, from-clj at cli.clj:499; both printed in CLI help at cli.clj:451 ('(alias: from-meme)') and 452 ('(alias: from-clj)'). doc/api.md mentions neither alias (table lines 534-544 and prose line 546 list to-clj/to-m1clj with no alias note). NOTE: the brief says from-clj is documented while from-meme isn't — in api.md NEITHER is; both live only in CLI --help.
- **Reproduce** (cli):
```clojure
bb meme   # help shows 'meme to-clj ... (alias: from-meme)' and 'meme to-m1clj ... (alias: from-clj)'. grep doc/api.md for 'from-meme'/'from-clj' -> no match.
```
  - **Expected:** api.md documents both aliases (or the decision is made to retire them in code — but they are live and symmetric, so document).
  - **Actual:** api.md omits both aliases entirely.

- **Tests:**

- **Fix:** `doc/api.md` — table rows at lines 538-539 (to-clj / to-m1clj) and the prose paragraph at line 546.

  Append an alias note to each table cell: line 538 to-clj row -> end the description with ' Alias: `from-meme`.'; line 539 to-m1clj row -> ' Alias: `from-clj`.'. Then update the prose at line 546 to read: 'All file commands accept directories (processed recursively) and multiple paths. `to-clj`, `to-m1clj`, `to-m2clj`, and `format` accept `--stdout` to print to stdout instead of writing files. `to-clj`/`to-m1clj` also accept the `from-meme`/`from-clj` aliases respectively. Use `--lang` to select a lang backend (default: m1clj).' (This single line-546 edit also covers the --stdout enumeration update needed by item (b).)

- **Risk:** Low. Decision per brief is 'document or retire' — recommend document, since both aliases are live and the symmetry (from-X mirrors to-Y) is intentional. No code change.

---

### (d) README enumerates only clj-lang as a 'second guest'; m2clj (third bundled guest) is never mentioned  — **LOW**

- **Location:** README.md:40 — 'A second guest, `clj-lang`, registers the native S-expression Clojure surface ...'. m2clj is a bundled, registered guest (live `bb meme` reports 'Langs: m1clj, m2clj, clj') but README never names it.
- **Reproduce** (cli):
```clojure
bb meme  # 'Langs: m1clj, m2clj, clj'. grep README.md for 'm2clj' -> no match.
```
  - **Expected:** README enumerates all three bundled guests (m1clj, m2clj, clj-lang).
  - **Actual:** README names only m1clj and clj-lang; m2clj invisible to a reader.

- **Tests:**

- **Fix:** `README.md` — lines 40-42 (the 'A second guest, `clj-lang`, ...' paragraph).

  Replace the paragraph with: 'Two more guests ship today. `m2clj` is m1clj plus one rule — a paren without head adjacency (`(x y z)`) becomes a list literal that lowers to `(quote (x y z))` instead of a parse error. `clj-lang` registers the native S-expression Clojure surface on the same toolkit — proving the parser, AST, and printer are language-agnostic. More guests are expected; the plural is the point.'

- **Risk:** Low. Keep wording aligned with CLAUDE.md glossary (m2clj = m1clj + bare-paren-as-list-literal) so the README and glossary agree.

---

### (e) m1clj-lang/CLAUDE.md falsely claims clj-lang reuses m1clj's printer in :clj mode; clj-lang owns an independent 724-line printer  — **LOW**

- **Location:** m1clj-lang/CLAUDE.md:46 — 'clj-lang ... is a thin registration shim that reuses `meme.tools.clj.parser.*` for parsing and m1clj's printer in `:clj` mode for emitting.' FALSE for the printer half: clj-lang/src/clj_lang/printer.cljc is a sovereign 724-line printer; clj-lang/CLAUDE.md:13,17 explicitly state clj-lang 'carries its own printer' and 'Print — `clj-lang.printer` (sovereign)'. The parse half (reuses meme.tools.clj.parser.api/clj->ast) IS correct. SUB-CLAIM CORRECTION: the brief's 'canon requires parser.api' is not a literal claim anywhere — CLAUDE.md:175 correctly scopes parser.api to the clj->m1clj/clj->m2clj converters, and the m1clj/clj-lang canon ns forms require only printer + form-shape + meme.tools.render. So no edit is needed for that sub-claim; only the printer-reuse sentence is wrong.
- **Reproduce** (format-roundtrip):
```clojure
Read m1clj-lang/CLAUDE.md:46. Then `wc -l clj-lang/src/clj_lang/printer.cljc` -> 724; read clj-lang/CLAUDE.md:13,17. Read m1clj-lang/src/m1clj_lang/formatter/canon.cljc ns block -> requires [m1clj-lang.printer][m1clj-lang.form-shape][meme.tools.render] only (no parser.api). Same shape in clj-lang/src/clj_lang/formatter/canon.cljc.
```
  - **Expected:** Doc says clj-lang reuses the shared parser (meme.tools.clj.parser.api/clj->ast) but OWNS its independent printer/form-shape/formatters (it does not depend on m1clj's printer or a ':clj output mode' of it).
  - **Actual:** Doc says clj-lang reuses 'm1clj's printer in :clj mode for emitting' — false; clj-lang has its own 724-line printer and never calls m1clj-lang.printer.

- **Tests:**

- **Fix:** `m1clj-lang/CLAUDE.md` — line 46 (the 'vs `clj-lang`' bullet under '## Divergence from sibling guests').

  Replace the sentence after 'no M-expression rule).' with: 'It reuses the shared native-Clojure parser (`meme.tools.clj.parser.api/clj->ast`) and the AST tier, but is sovereign for emission — it owns its own printer (`clj-lang.printer`), form-shape registry (`clj-lang.form-shape`), and formatters. It does NOT route through `m1clj-lang.printer`; m1clj's `:clj` output mode is m1clj's own, separate from clj-lang.' Make no edit for the 'canon requires parser.api' sub-claim — it is already correct (canon requires only printer + form-shape + render; CLAUDE.md:175 correctly attributes parser.api to the clj->m1clj/clj->m2clj converters).

- **Risk:** Low. Keep this consistent with clj-lang/CLAUDE.md:13-17 (already correct) and the substrate CLAUDE.md:122 (already correct: 'owns its own printer, form-shape registry, and formatters'). Only the m1clj-lang local doc is wrong; do not 'fix' the substrate CLAUDE.md printer wording (it is right).

---

### (f) PRD pipeline stage list names 'strip-shebang'; runtime calls 'strip-source-preamble' (BOM + shebang)  — **LOW**

- **Location:** doc/PRD.md:210-211 — stage 1 named 'strip-shebang — remove `#!` line from `:source` ... Defined in `meme.tools.clj.stages`, called by runtime before the core pipeline.' Runtime actually calls stages/strip-source-preamble: src/meme/cli.clj:38, src/meme/tools/clj/run.clj:109, src/meme/tools/clj/parser/api.cljc:37. Defined at stages.cljc:349-355 as (-> source strip-bom strip-shebang) — i.e. strip-source-preamble is the composite (BOM + shebang); strip-shebang exists but is the inner helper, not what the runtime invokes.
- **Reproduce** (format-roundtrip):
```clojure
grep -rn 'strip-source-preamble\|strip-shebang' src/  ->  cli.clj:38/run.clj:109/parser/api.cljc:37 call strip-source-preamble; stages.cljc:349 defines strip-source-preamble, :355 = (-> source strip-bom strip-shebang). PRD.md:210 names only 'strip-shebang'.
```
  - **Expected:** PRD stage 1 names 'strip-source-preamble' and describes it as stripping BOM then shebang.
  - **Actual:** PRD names 'strip-shebang' and describes only the shebang removal, omitting the BOM strip the runtime actually performs.

- **Tests:**

- **Fix:** `doc/PRD.md` — lines 210-211 (stage 1 of the numbered pipeline list under the architecture diagram).

  Replace lines 210-211 with: '1. **strip-source-preamble** — strip a leading UTF-8 BOM and a `#!` shebang line from `:source` (for executable scripts). Defined in `meme.tools.clj.stages` as `(-> source strip-bom strip-shebang)`; called by runtime (`meme.tools.clj.run`, `meme.cli`, `meme.tools.clj.parser.api`) before the core pipeline.'

- **Risk:** Low. strip-shebang still exists as the inner helper, so do not delete the name from the codebase — just stop presenting it as the runtime entry stage in the PRD.

---

