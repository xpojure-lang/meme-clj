# meme-clj — Remediation Plan (2026-09)

> Addresses the 22 confirmed findings in `doc/review-2026-09.md` (8 critical,
> 10 high, 4 medium), all reproduced at HEAD `926acd6`.
> Successor to `doc/review-remediation-plan.md` (2026-05, batches B1–B13).
>
> **Revision 2.** Revision 1 was written from seven design passes without its
> verification stage. This revision adds the RC7 design pass that was missing,
> decides all seven open questions against the tree, and carries the results of
> an adversarial validation that found eleven wrong claims and twelve new
> problems in revision 1. Where revision 1 was wrong, this document says so
> rather than quietly correcting it — the wrong version was circulated.
>
> **EXECUTED — all 22 findings closed**, on branch `phase0/test-tiers`, 13
> commits. Seven claims in this plan were measured false while executing;
> they are listed under *Corrections measured during execution* immediately
> below, in the same spirit as revision 2's own corrections to revision 1.

## Corrections measured during execution

Every item here was believed when this plan was written and is false. They are
recorded rather than silently fixed, because the plan was circulated and an
implementer reading it needs to know which of its assertions did not survive
contact with the tree.

1. **The fail-fast claim (RC1b) is FALSE.** The plan says splitting up front
   keeps syntax errors firing before anything evaluates, "pinned by
   `run-string-parse-error`". Measured: the parser is error-tolerant, so
   `parse` itself throws only `Maximum nesting depth exceeded`. Unclosed
   delimiters, bad char literals, invalid keywords, unterminated regexes and a
   stray `)` all become CST nodes and raise during the per-unit read — after
   earlier units have already run. That IS `clojure.core/load` parity; only the
   stated reason was wrong. Both orderings are now pinned separately.

2. **The downgraded data-reader claim (RC1b) is REAL.** The plan demoted it to
   a hypothesis because its validation used `alter-var-root`, which
   `clojure.main` shadows with a thread binding. Measured with `set!` against a
   caller-owned frame: before, `#f8tag [1 2]` was an unresolved `TaggedLiteral`;
   after, `[1 2]`.

3. **Q3's assertion that `~f` and `~@f` have no sound spelling is never
   argued, and is wrong.** `(clojure.core/unquote f)` is exactly what Clojure's
   own `LispReader` produces for `~f`, and `SyntaxQuoteReader` recognises that
   shape — verified, `` `((clojure.core/unquote f) x) `` and `` `(~f x) ``
   expand byte-identically. It did not work here because
   `meme.tools.clj.forms/unquote?` tested only meme's own record, an unfiled
   parity gap now closed by `sq-unquote?`. Re-spelling rather than refusing
   moves the ledger from the plan's 44-repaired / 51-refused to **74 / 21**,
   and keeps `to-m1clj` working on macro-heavy Clojure.

4. **Q3's CLI remedy names a flag the failing commands reject.** The refusal's
   hint and four documents said to convert with `--style clj`; `--style`
   belongs to `meme format` only, and `to-m1clj` answers "Unknown option:
   --style". The remedy is to move the notation off the head in the source.

5. **`#_::nosuch/kw` is not in RC5-discard's mechanism.** The plan files it
   there. Measured: it is about resolving atoms inside a *discarded* form,
   which the cst-reader filters before reading, and has nothing to do with the
   operand fetch. Closing it would change error behavior for every construct
   inside `#_`; it stays pinned as a known divergence.

6. **RC7's dependency on RC2a no longer holds.** The dependency graph says RC7
   alone does not close F6, because `` `#(inc(#?(:clj % :cljs %2))) `` came
   back arity 0. That was the record-sentinel walker problem, and RC2a landed
   in Phase 1. Re-measured before RC7: `%` reaches the parameter vector, so
   RC7 closes F6 on its own.

7. **RC6's cold-require numbers do not reproduce.** The plan gives 1.75s →
   2.52s and flags them as unverified. Measured here, min of six runs: 0.96s →
   1.31s. The direction and rough proportion hold; the absolutes do not.

Three of the plan's own warnings were confirmed exactly, and were worth having.
RC7's gensym *shape* is the parity gate — reverting just that expression breaks
`vendor-parity-malli`, `-clj-http` and `-hiccup`, the three the plan names. F12
cannot ship without its printer half — all three printers rendered a record as
a plain map. And RC5-discard needs its printer half or it re-introduces F1.

Two decisions the plan left open were resolved by measurement, not preference.
RC5-discard parks skipped discards as **trivia, not siblings**: a spliced
positional child lands in the enclosing collection, and inside a map that
shifts every key/value pairing, so `{'#_a b 1}` would stop being a two-element
map. RC7's quoted-data divergence is **accepted and documented**: the forms
tier carries no marker — `#(inc(%))` and a hand-written `fn([%1] inc(%1))` are
byte-identical with nil metadata — so the rule must key on shape, and the
exposure is bounded by making that shape as narrow as the lowering itself.

**Discipline, unchanged.** Reproduce, add the test, then fix. Every behavioral
change ships a scar-tissue regression test placed per the test-placement table in
the root `CLAUDE.md`, and every test below cites the row it belongs to.

**Baseline at HEAD `926acd6`,** re-measured independently three times during
validation, all agreeing: JVM `clojure -J-Xss4m -X:test` → **1304 tests / 3669
assertions / 0 failures / 0 errors**, wall clock **13-18s** depending on machine warmth. ClojureScript
`clojure -M:cljs-test` → **1037 / 2581 / 0**. e2e `clojure -X:e2e` → **43 / 116 /
0**, wall clock **9.7s**. `bb test-portable` → **151 / 361 / 0**. `bb test-meme`
green. clj-kondo over the four source roots: 2 errors, 0 warnings.

> Revision 1 quoted a 1165/3218 JVM baseline in the RC7 section and blamed the
> gap on empty vendor submodules. That was wrong; see **RC7** below.

---

## What changed in revision 2

| Area | Revision 1 | Revision 2 |
|---|---|---|
| RC7 | No design pass, no prototype | Designed, prototyped, refuted by both verifiers, then corrected and re-measured green at HEAD |
| Hard dependencies | One (RC2b ← RC1) | **Three.** RC7 ← RC2a is new and was measured |
| Batch count | 7 | **14**, after splitting RC1, RC2 and RC5 and landing the two test tiers first |
| Test tiers | Shipped inside RC3a and RC3b | **Landed first as characterization suites**, in Phase 0 |
| Open questions | 7 carried forward | All 7 decided, each with a measurement |
| RC3a scope | 2 root bridges, "the AST is not at fault" | **3 root bridges**, and for stacked discards the AST *is* at fault |
| RC4 scope | F3 (deref) + F20 | Deref, quote sugar, var-quote sugar, syntax-quote, unquote, tagged literal, `^meta` — the review under-scoped it |
| RC5 | One batch, "medium" | Three batches; the largest is **large**, not medium |
| Commit plan | None | 22 commits, each independently revertible |
| Findings | 20 | **22** — two of the review's eight refutations were themselves wrong |
| Vendor counts | 658 files, "4:1 win" for RC4 | **252** distinct files; the ratio is ~1:1.2 **against**, and unquote heads were never counted |
| Effort | small/medium words | ~27 engineer-days with a stated basis per batch |

---

## Corrections to the review this plan depends on

These are errata in `doc/review-2026-09.md`, found by verifying every reference
in it. An implementer following the review as written will be misled by each one.
Commit C4.3 folds the substantive items into the review body.

**Substantive.**

1. **F3 is under-scoped, and the review's "Considered and refuted" table kills a
   true claim.** The table rejects "sugar call heads generally fail to
   round-trip" on the grounds that quote and var-quote heads are fine. That
   verification used the *explicit* spellings `(quote f)` and `(var f)`, which
   are `CljList` heads, not prefix-notation nodes. Measured on the *sugar*
   spellings through `clj->m1clj` → `m1clj->forms`, seven notations are unsound,
   not one:

   | input | emitted | re-reads as | sound? |
   |---|---|---|---|
   | `(@f x)` | `@f(x)` | `(deref (f x))` | no — this is F3 |
   | `('f x)` | `'f(x)` | `(quote (f x))` | **no — not in the review** |
   | `(#'f x)` | `#'f(x)` | throws on re-read | **no — not in the review** |
   | `` (`f x) `` | `` `f(x) `` | syntax-quote of the whole call | **no — not in the review** |
   | `(~f x)` | `~f(x)` | unquote of the whole call | **no — not in the review** |
   | `(#inst "…" x)` | `#inst "…"(x)` | throws on re-read | **no — not in the review** |
   | `(^{:tag String} f x)` | `^{:tag String} f(x)` | metadata **silently relocates** from the head to the enclosing list | **no — not in the review** |
   | `((quote f) x)`, `((var f) x)`, `#()`, `#{}`, `[]`, `{}` heads | | unchanged | yes |

   The `^meta` row is the worst of these: `pr-str` hides metadata, so the
   corruption is invisible to any assertion built on printed output — the same
   trap that produced the wrong refutation. Same results for m2clj.

   RC4's design already covers all seven rows; the *finding text* does not. Left
   uncorrected it invites a future implementer to narrow RC4 back to deref.

2. **F13 is not a twin-path defect.** The review attributes it to the form path.
   Measured: `m1clj->forms`, the raw `step-parse → step-read` chain over
   `meme.tools.clj.parser.grammar`, and `clj->forms` all reject identically with
   the same message. The fix is still right; the diagnosis is not. The review
   also mis-quotes the message — it is `Metadata must be a keyword, symbol,
   string, or map — got [long]`, with the comma before "or".

3. **F9 is filed under the wrong root-cause pattern.** The review lists it under
   pattern 1, "batch pipeline versus incremental evaluation". Measured: F9 is
   completely untouched by the RC1 fix (`#?(:clj nil :default 99)` yields `99`
   before and after). It is a branch-selection leaf. This plan files it
   correctly; the two documents ship together and must not disagree.

4. **F1's scope and the sovereignty tally are under-counted.** The review named
   two printers and said "the AST already carries the node; only the printer drops
   it". Measured: m2clj drops the discard identically, so it is **three**
   printers; and a second filter in each of the three api bridges drops
   *top-level* discards, so neutering the printers alone is not enough. Corrected
   in place in the review.

5. **Two refuted claims were wrongly refuted and are now findings F21 and F22.**
   Both refutations failed the same way C1 did — they exercised a different
   spelling than the claim was about. F22 is critical: `meme format` deletes
   trailing comments from binding vectors, on disk. Corrected in place in the
   review; batched here into RC2a and RC3a respectively.

6. **F20 makes m2clj's unsound-head set larger than m1clj's.** Measured:
   `((quote f) x)` is a sound control row in m1clj but emits `'f(x)` in m2clj,
   re-reading as `(quote (f x))`. Eight unsound notations for m2clj, seven for
   m1clj. RC4 already covers it; the asymmetry was not recorded anywhere.

**Line references, already applied.** Four wrong references were found in the
circulated review and have been **corrected in place** in
`doc/review-2026-09.md`; the review's own Corrections preamble records this. They
are listed here for the record only and need no further commit. Two more correct
this document's own predecessor.

| Where | Said | Now says | Status |
|---|---|---|---|
| review F8 | `tools/clj/run.clj:113` | `:114-123` | applied |
| review F11 | `cst_reader.cljc:216` | `:217-218` | applied |
| review F16 | `test/meme/loader_test.clj:8` | `:9-15` | applied |
| review F2 | `cli.clj:479` | `:513-516` is the cause; `:479-482` is collateral | applied |
| plan rev 1 | `repl.clj:36` | `:37-49` | this revision |
| plan rev 1 | `run_test.clj:95-106` "the B1 scar" | `:160-182`. Lines 95-106 are a different test that establishes no alias | this revision |

---

## The root causes

**RC1 — The eval loop is batch where Clojure's is incremental.**
`meme.tools.clj.run/clj-run-fn` (`src/meme/tools/clj/run.clj:114-123`) composes
all four stages over the whole source before `meme.tools.run/run-string`
evaluates anything, and nothing binds `*ns*`. A file's own `ns`, `require`,
`alias` and data-reader registrations are invisible to every form that follows
them, and the file's namespace leaks out to the caller. This is the 2026-05
review's twin-path divergence promoted from leaf functions to whole pipelines:
the REPL reads and evaluates one form at a time and is correct; the file runner
batches and is wrong. **Explains F8, F10**, and is the precondition for F7.

*Split in revision 2.* **RC1a** is the `(binding [*ns* *ns*] …)` frame — three
lines, near-zero blast radius, and the review's own entire suggested fix for F10.
**RC1b** is the incremental loop. Revision 1 bundled them, which parked the
cheapest fix for the finding that drove the 2/5 Developer Experience score behind
the riskiest rewrite in the programme.

**RC2 — Two different causes under one heading.**
*RC2a:* `CljAutoKeyword` (`forms.cljc:19`), `CljDeferredMap` (`forms.cljc:108`)
and the ClojureScript `CljReaderConditional` polyfill (`forms.cljc:58-59`) are
defrecords, so `map?` is true and generic walkers rebuild them as plain maps.
**Explains F4.**
*RC2b:* with no resolver, `::kw` is deferred to a literal
`(clojure.core/read-string "::hello")` form. The eval path supplies no resolver,
so that call survives into evaluated code and runs in the caller's namespace —
and under `quote` it is not a keyword at all. **Explains F7.**

These share nothing but a section heading: different mechanism, different fix
site, different dependency, different phase. Revision 1's single hard dependency
hung off half a batch, which is exactly what gets lost when batches are handed to
different implementers.

**RC3a — The printer deletes what the AST preserved.**
The AST is mostly not at fault: `ast/build.cljc:288` lifts every `:discard` CST
node to `CljDiscard`, and each printer already has a correct `#_` render branch
(m1clj:593, m2clj:615, clj-lang:512). An `effective-ast-children` filter in each
of the three printers makes those branches unreachable, and a second `CljDiscard`
filter in each of the **three** `ast-root->children-with-trailing` bridges drops
top-level discards. **Explains F1.** F19, the leading-comment geometry bug, is
bundled here for *scheduling* only — it edits the same `call-doc` — and is a
formatter-geometry leaf, the same species as the landed B9 fix.

> Revision 1 said "two root bridges". There are three: `m1clj_lang/api.cljc:189`,
> `m2clj_lang/api.cljc:184`, `clj_lang/api.cljc:22`. Measured: patching only the
> two M-expression bridges leaves a top-level `#_` still silently deleted from
> `.clj` files — inside F1's own repro surface, since F1's location line names
> clj-lang's printer.
>
> Revision 1 also said "the AST is not at fault". For **stacked** discards it is.
> `#_#_a b c` → `#_b c` in all three guests after RC3a, because
> `ast/build.cljc:287-288` drops the CST's `:extra-tokens` / `:discarded-forms`
> and `CljDiscard` (`nodes.cljc:149`) has only `[form pos trivia]`. Out of scope
> for RC3a; recorded here so it is not rediscovered as a regression.

**RC3b — Nothing between argv and `spit` is a pure function.**
Every write guard is a boolean consulted late, next to the writer. **Explains
F2, F14, F15, F18.**

> Revision 1 said all four "live in one 120-line stretch of `src/meme/cli.clj`".
> Measured: F18 at `:119` and F15 at `:129` are in `process-files` (106-154); F14
> at `:299` is in `format-files` (288-301); F2's cause is the `format` dispatch
> entry at `:513-516`. Four functions spanning ~400 of the file's 554 lines. The
> fix list is right; the framing that made them one batch is not.

**RC4 — A notation is preserved that re-reads as a different form.**
In m1clj and m2clj a call is written `HEAD(args)` and a prefix notation binds to
the next complete form *including its call suffix* — a documented reader rule
(`doc/design-decisions.md:151` and `:568`). Honouring syntactic transparency for
a prefix-notation node in head position therefore emits text whose documented
reading is a different form. **Explains F3 (all seven shapes above) and F20.**

**RC5 — Leaves encoding a plausible but wrong model of `clojure.core`.**
Each is a leaf in the read, lower or serialize chain, alive because no test ever
put that leaf next to `read-string` on an input that distinguishes them.
**Explains F5, F9, F11, F12, F13, F17** — now split three ways, because nine of
the thirteen files belong to F5 alone and two of the six are announced semantics
changes that must not share a revert handle with a `Ratio` formatting fix.

**RC6 — Registration is a load-time side effect of the wrong namespace.**
Self-registration happens only in each guest's api namespace
(`m1clj_lang/api.cljc:253` and twins). The loader is registry-driven, so with an
empty registry it installs and matches no extension. **Explains F16.**

**RC7 — The anon-fn parameter convention collides with syntax-quote.**
Clojure's reader lowers `#(inc %)` to `(fn* [p1__3#] (inc p1__3#))` — an
auto-gensym token — so syntax-quote gensyms it and the result compiles. Every
guest here deliberately lowers to `(fn [%1] (inc %1))` with `%1` as a *plain*
symbol, so the printer can reconstruct `#()`. The expander's symbol branch
(`expander.cljc:97-106`) gensyms only auto-gensym tokens and otherwise resolves,
so `%1` becomes `user/%1`, an illegal parameter name. **Explains F6.**

This is not a general Clojure-parity gap. Measured: `` `(fn [x] x) `` yields
byte-identical `(clojure.core/fn [user/x] user/x)` in real Clojure and in m1clj,
and fails to macroexpand in both. The gap is specific to `#()`.

---

## The dependency graph

**Three hard edges. Revision 1 claimed one and asserted "nothing else is hard".**

1. **RC2b ← RC1b.** Read-time `::kw` resolution only yields the right namespace
   once the runner has evaluated the file's own `ns`. Measured in both
   directions: RC2b alone fails precisely
   `m1clj-lang/test/m1clj_lang/run_test.clj:124` and nothing else; an RC1b
   simulation plus RC2b makes it pass, keeps the suite at 1304/3669/0, and turns
   both the F7 and F8 repros correct.
2. **RC1b ← RC1a.** Structural: the loop is built inside the frame.
3. **RC7 ← RC2a — new, and it means RC7 alone does not close F6.** Measured
   after the RC7 fix: `` `#(inc(#?(:clj % :cljs %2))) `` still yields
   `(clojure.core/fn [] (clojure.core/inc user/%))` — arity 0, still
   uncompilable. The `%` never reaches the parameter vector on the eval path,
   because that is the record-sentinel walker problem RC2a fixes. F6's headline
   claim therefore still reproduces on that input after RC7 alone.

**One edge revision 1 mislabelled as soft.** RC3b's write-path tier cannot be
green on its own discard fixtures before RC3a. Sequence accordingly, or tag those
rows as characterization (which Phase 0 does anyway).

**Two edges revision 1 asserted that do not exist.** RC1 ↔ RC6 is not an edge —
`m1clj_lang/run.clj` is 22 lines, never references `clj-run-fn`, and RC1 rewrites
`meme.tools.clj.run` internals only. And RC3a → RC5/F5 is far weaker than stated;
see the collision table.

**Collisions, which are scheduling problems, not dependencies.**

| Contested site | Batches | Note |
|---|---|---|
| Three sovereign printers (834 / 891 / 741 lines) | RC3a, RC4, RC5-discard, **RC5-leaves** | Rev 1 flagged the first three and wrongly described RC5-leaves as having "no printer contact" |
| `lower-meta` **`cond`** — `cst_reader.cljc:279-290` and `ast/lower.cljc:249-258` | RC2a, RC5-leaves/F13 | **Same `cond`.** RC2a teaches it about record sentinels (the `(map? m) m` clause is what swallows `CljAutoKeyword`); F13 adds a `(vector? m)` clause. Rev 1 missed this entirely |
| `<lang>-lang/api.cljc` ×3 | RC3a (bridge), RC3b (`format-*` form-less branch), RC6 (ns form + delays) | Different regions, three batches, unflagged in rev 1 |
| `src/meme/tools/clj/run.clj` | RC1b, RC2b | Sequenced anyway |

**The RC3a → F5 hand-off in revision 1 was mechanically wrong.** The shared
*invariant* is right — no printer path may drop a discard. The stated *mechanism*
is not: RC3a restores `CljDiscard` as a positional **child**; F5 parks skipped
discards as **trivia**. Measured: `:discard` is declared in the trivia vocabulary
at `ast/nodes.cljc:15` with **zero producers and zero consumers** — all three
printers filter trivia on `= :comment`. F5's printer work is net-new across three
sovereign rendering paths, not a rebase. An implementer reading "re-derive your
hunk against the new text" will under-scope it by three files.

---

## Findings to batch

| Finding | Sev | Batch | Phase |
|---|---|---|---|
| F1 format deletes `#_` discards | critical | RC3a | 1 |
| F2 `--check` ignored after 2nd positional, files rewritten | critical | RC3b | 1 |
| F3 sugar call heads re-read as a different form | critical | RC4 | 3 |
| F4 `::kw` inside `#()` becomes a plain map | critical | RC2a | 1 |
| F5 `#_` after a prefix macro eaten as its operand | critical | RC5-discard | 3 |
| F6 syntax-quoted `#()` emits uncompilable params | critical | RC7 | 4 |
| F7 `::kw` resolves in the caller's ns, not a keyword under quote | critical | RC2b | 2 |
| F8 runner expands all forms before evaluating any | high | RC1b | 2 |
| F9 reader conditional falls to `:default` on nil/false | high | RC5-rc | 1 |
| F10 runner leaks `*ns*`, `bb meme run` exits 1 | high | RC1a | 1 |
| F11 `:list` branch returns `()`, never checks closure | high | RC5-leaves | 3 |
| F12 record literals resolve to `TaggedLiteral` | high | RC5-leaves | 3 |
| F13 Clojure 1.12 param-tags rejected | high | RC5-leaves | 3 |
| F14 `--style clj` rewrites `.m1clj` in place | high | RC3b | 1 |
| F15 output-path collisions silently overwrite | high | RC3b | 1 |
| F16 embedder entry point does not register the lang | high | RC6 | 4 |
| F17 large Ratio serialized as `##Inf` | medium | RC5-leaves | 3 |
| F18 shebang duplicated on form-less files | medium | RC3b | 1 |
| F19 leading comment forces a call to explode | medium | RC3a | 1 |
| F20 m2clj re-sugars a `quote` call head | medium | RC4 | 3 |
| F21 `^tag` on bare `%` in `#()` dropped, causes reflection | high | RC2a | 1 |
| F22 format deletes trailing/pre-close comments from binding vectors | critical | RC3a | 1 |

All 22 appear exactly once.

**One adjacent defect found during validation, not in F1–F20.** `bb meme format
d1.m1clj d2.clj d3.clj d4.m1clj` prints `2 file(s), 2 formatted` and exits 0 — the
two `.clj` files are neither formatted nor mentioned. A CI gate over a mixed tree
reports success while checking half the files. RC3b's write-path tier already
lists "mixed-lang dirs" as a fixture; make it explicit scope.

---

## Execution sequence

| Phase | Units | Why here |
|---|---|---|
| **0** | T0.1 write-path tier, T0.2 cross-guest conformance table | Land both as **characterization**, asserting current behavior with every wrong row tagged by finding id |
| **1** | RC3b → RC3a → RC1a → RC2a → RC5-rc (F9) | Stop the bleeding. All independent of each other |
| **2** | RC1b → RC2b | Causes before symptoms. The one hard edge |
| **3** | RC4 → RC5-leaves → RC5-discard | All three rebase onto RC3a's printer edits |
| **4** | RC6 → RC7 → docs | RC7 also needs RC2a, landed in Phase 1 |
| optional | CI `format --check` job, then one mechanical reformat | Only if the project wants a canonical-format invariant. It does not have one today |

**Why the tiers go first.** The plan's own discipline is *reproduce, add the
test, then fix*. Revision 1 shipped the write-path tier inside RC3b and the
conformance tier inside RC3a. A tier that lands with the fix it defends can only
certify that fix; it can never have caught the bug, and it cannot show the fix is
complete rather than narrow. Landed first as characterization suites, every
subsequent fix shows up as a diff in a table — the cheapest reviewable artifact
in this repo. A characterization test of a bug is green, so the all-tiers-green
rule holds. The repo already does this in `test/meme/snapshot_test.cljc`, and
commit `f25e6e1` explicitly corrected a test that had pinned buggy behavior.

**The measurement that settles it.** A naive RC3a — all three printers' discard
filters neutered, both M-expression bridge filters removed — leaves the full JVM
suite at **1304 / 3669 / 0**, while making `clj->m1clj "(#_a f x)"` emit
`#_a(f x)`, text that re-reads as a discard of the *entire call*. The existing
suite gives RC3a no signal at all, in either direction. The conformance table is
a precondition of RC3a's step (A), not a parallel deliverable.

**Three changes from revision 1's order, each measured.**

1. **RC1a before RC1b.** F10 fires on every idiomatic program, is why Developer
   Experience scored 2/5, and its entire fix is a `binding` frame. It must not
   wait behind the `:split-units`/`:prepare-unit` rewrite.
2. **RC3b before RC3a.** RC3b carries four data-loss findings to RC3a's one and
   is the batch that turns the write path into a pure `render-output` function.
   Fix the bytes-producing seam structurally before asserting things about bytes.
   (Note: directory `--check` *does* exit 1 correctly today, so this is an
   argument from harm ordering and tier leverage, not from broken tooling.)
3. **RC4 before RC5.** Revision 1's reason for RC5-first — "RC5 must land knowing
   RC3a's discard work, RC4 conflicts textually with it" — is satisfied equally
   by RC4-first, since RC3a is already in Phase 1. Against it: RC4 establishes
   the soundness *rule* the conformance table encodes, converting it from
   characterization to a live invariant; RC4 carries churn (seven vendor
   roundtrip deftests, possible snapshot regeneration) you want landed before
   RC5 adds sixteen more tests; and only one of RC5's sub-items touches printers,
   so RC5-discard rebasing onto an existing `call-head-doc` seam is cheaper than
   RC4 rebasing onto F5's new trivia rendering.

**And F9 comes forward to Phase 1.** Measured at
`meme.tools.clj.stages/eval-rc`: `has-match?` (line 154) already keys on *key
presence*; only `matched` (line 152) uses `(or (some …) (some …))` truthiness.
Four lines in one file, closing a silent wrong-branch defect — `#?(:clj false
:cljs true)` takes the wrong branch today. No reason for it to sit three phases
behind a parser-engine rewrite.

---

# Per-batch detail

## T0.1 — Write-path test tier (new, characterization)

**Effort:** 1.5 days. **File:** `test/e2e/write_path_test.clj`, ns
`e2e.write-path-test`.

Write a fixture, run the *real* CLI, read the bytes back, compare **both** bytes
and parsed forms. Fixtures: discards, stacked discards, comments, shebang, BOM,
CRLF, empty, comment-only, mixed-lang directories. Properties: idempotence, form
equality, byte stability under `--check`, no partial write on mid-batch error,
failed file left byte-identical.

Every row that asserts buggy behavior is tagged `;; CHARACTERIZATION — F<n>`, and
the batch that fixes it flips the row in the same commit.

**Discovery, measured.** Matched only by the `:e2e` alias pattern
`"e2e\\..*-test"`; excluded from `clojure -X:test` (whose patterns are
`meme\.` / `m1clj-lang\.` / `m2clj-lang\.` / `clj-lang\.`) and from the cljs
runner (`-d test/meme`, `-d */test/*_lang`). `meme.meta-test` unions both alias
pattern sets, so it stays green with **no `deps.edn` change**. Add a row to the
root `CLAUDE.md` test-placement table — no existing row covers a non-CLI e2e file.

## T0.2 — Cross-guest conformance table (new, characterization)

**Effort:** 1 day. **File:** `test/meme/guest_conformance_test.cljc`, ns
`meme.guest-conformance-test`.

**One shared input table with a per-guest expected column**, asserted against
m1clj, m2clj and clj. No guest code is merged — sovereignty is policy; this is a
*test* that reads three guests, which is exactly what `test/meme/` is for.

The per-guest column is the point. The discard-collapse asymmetry — m1clj `()`,
m2clj `()`, clj-lang `(#_a #_b)` verbatim — becomes visible as data instead of
being buried in three files and rediscovered as a bug.

**Discovery, measured.** Matched by `:test`'s `"meme\\..*-test"` and inside
`-d test/meme`, so it runs on **JVM and ClojureScript**. No `deps.edn` change.

> Revision 1 had RC3a and RC4 each introduce this file, in different phases.
> Whoever wrote it second would have found it already there.

## Batch RC3b — The CLI must not write, and must write the right bytes

**Effort:** 3 days. **Closes:** F2, F14, F15, F18. **Prototype:** validated.

Six changes, almost all in `src/meme/cli.clj`:

1. Make flags position-independent: bind every positional with
   `:args->opts (repeat :file)` and `:coerce []` at the `format` and `transpile`
   dispatch entries. **Revision 1 named two of the nine and would have left the
   class open.** The bug is in `file-spec` (`:484-490`), which `to-clj`
   (`:508`), `from-meme` (`:509`), `to-m1clj` (`:510`), `from-clj` (`:511`) and
   `to-m2clj` (`:512`) all share, and separately in `run` (`:506`), `format`
   (`:513-516`), `transpile` (`:517-518`), `compile` (`:519-520`) and `build`
   (`:521-522`). Fix `file-spec` and all four standalone entries, and teach
   `collect-file-args` (`:479-482`) to accept a vector.

   Measured at HEAD, on a path that **writes files**:
   `bb meme to-clj a.m1clj a.m1clj --stdout` ignores `--stdout`, writes `a.clj`,
   prints `2 file(s), 2 converted` and exits 0. An implementer who fixes only
   `format` closes F2's repro and believes the class is gone. Add an e2e row
   asserting `to-clj a b --stdout` writes nothing.
2. **The structural fix.** Extract a pure `render-output` producing the exact
   bytes for one file, and route `--check`, `--stdout` and the writer through one
   `render` closure, so `--check` reaches no writer at all.
3. Derive preamble preservation from `(= path out-path)` rather than
   `(= cmd :format)`, and pass the preamble-stripped body to the transform so it
   cannot double-count. That is F18.
4. Pre-flight the whole batch for output-path collisions before any write, in
   both `process-files` and `transpile-m1clj`, de-duplicating expanded inputs by
   canonical path so overlapping inputs do not false-positive.
5. Refuse `--style clj` without `--stdout`.
6. Three sovereign one-line edits, one per guest, making `format-*`'s form-less
   branch return the stripped body, so embedders get the CLI's contract.

**Two additions from validation.** Print `path` at the `process-one` catch site —
today a directory run emits anonymous `Error:` blocks, which is a general hole,
not an RC4-specific one. And bring the mixed-lang silent-skip defect above into
scope.

**Tests (24)** across the new e2e tier, `test/meme/cli_test.clj`, the three guest
api tests and `test/meme/regression/emit_test.cljc`.

## Batch RC3a — The printer must not delete what the AST preserved

**Effort:** 3 days (code only; see the reformat note). **Closes:** F1, F19, F22.

**Fix.** Three sovereign printer fixes plus **three** root bridges, no shared
code:

- **(A)** Delete `effective-ast-children` from each printer (m1clj:489,
  m2clj:495, clj-lang:416) and pass raw `(:children node)`.
- **(A′) — the part revision 1 got dangerously wrong.** The `CljList` branch must
  **not** simply take `(first children)` as the head. Replace with an explicit
  three-way branch: (1) `(empty? children)` → `()` as today; (2) every child is a
  `CljDiscard` → emit `()` and drop the discards; (3) otherwise head = first
  **non-discard** child, and every discard that preceded it is re-seated as the
  call's first arguments, in order. Without (2) and (3) the printer emits
  `#_a(f x)` and `#_a(#_b)`, which the m1clj reader parses as a discard of the
  whole call — **three new critical silent-deletion bugs, strictly worse than the
  F1 this batch exists to fix**, and the existing suite stays green throughout.
- **(B)** Delete the `CljDiscard` filter from **all three**
  `ast-root->children-with-trailing` bridges. Note the
  `(if (empty? children) source …)` fallback immediately below each: once
  discards are kept, a discard-only file stops taking that branch, which
  interacts with F18's shebang handling. Verify `#_a` alone still emits `#_a`.
- **(C)** In m1clj and m2clj `call-doc`, hoist the head's leading comments out of
  the geometry group and build the head with comment-free `to-doc-form` — the
  same trick the landed B9 columnar fix used. That is F19.
- **(D)** In all three `bindings-slot-renderer`s, re-attach the binding vector's
  leading comments and thread its close **and trailing** comments through. This is
  **F22**, promoted from the review's refuted list: measured, `bb meme format` on
  `let([a 1 ;; trailing a` / `b 2 ;; trailing b` / `])` deletes `;; trailing b`
  from disk, and a comment before the closing bracket is deleted too. Leading
  comments already survive, which is what the original refutation tested. The
  printer docstring at `m1clj-lang/src/m1clj_lang/printer.cljc:396-399` documents
  close-trivia threading for **lists only**; bracket collections need the same.

**clj-lang needs no head logic and no collapse.** Measured: with the filter gone
it already prints `(#_a #_b)`, `(#_a)`, `(#_a f x)`, `#(#_x)` and `(f #_a x)`
verbatim, each re-reading to the oracle form. It has real parens.

**Do not touch** `ast/build.cljc:184-190` (`without-discards`) or `:330` (the
`#()` body filter). `without-discards` is semantic, not cosmetic — it keeps
`{:a 1 #_:b :c 2}` even, matching `read-string`, and removing it changes
*reading*, not printing.

> **Revision 2 correction: the `:330` rationale was wrong, and it leaves F1
> partly open.** That filter is applied to the children used to *build*
> `CljAnonFn`'s `:body`, so in m1clj and m2clj the discard never enters the AST
> and no printer change can bring it back. Measured at HEAD **and under a naive
> RC3a**: `format-m1clj "#(#_a inc(%))"` → `"#(inc(%))"` both before and after,
> in both M-expression guests. That is F1's exact symptom surviving the batch
> that exists to close it. clj-lang *does* recover it under RC3a, because `#(`
> there lifts to a `CljList` — so the asymmetry is invisible to anyone testing
> only clj-lang.
>
> **Decide before implementing.** Either (a) declare it out of scope with the
> other discard carve-out below — "discards inside `#()` are dropped at build
> time in m1clj and m2clj and are NOT restored by RC3a" — and say so in the
> changelog, or (b) bring `CljAnonFn`'s body into RC3a's scope, noting that
> keeping the discard makes `(count effective)` 2 and would wrongly trigger the
> implicit-`do` wrap at `build.cljc:335-340`. **Until one of these is done, RC3a
> does not fully close F1.**

**Blast radius, measured.** Zero existing tests fail when all six filters are
removed; five tiers stay green. That is the finding, not the good news — nothing
in `test/` today would catch a regression in either direction, which is why T0.2
is a precondition. Formatted output changes in
`test/examples/tests/07_reader_syntax.m1clj`,
`test/examples/fixtures-parse/reader_syntax.m1clj` and three fuzz seeds; the
parse fixtures compare forms, not text, so they stay green. Cosmetic churn worth
a changelog line: a top-level discard now gets a blank line after it, and a
discard among a special form's arguments drops that form to structural layout,
because decomposers index positionally.

**Out of scope, handed off explicitly.** Stacked discards still lose text after
RC3a in all three guests (`#_#_a b c` → `#_b c`). The information is on the CST
(`parselets.cljc:126`) but `ast/build.cljc:287-288` drops it and `CljDiscard`
(`nodes.cljc:149`) has no field for it. Fixing it means a new record field
threaded through build and all three printers.

**The reformat is not part of this batch.** See **The two admitted regressions**.

**Tests (11)** plus the T0.2 rows. The pinning assertion for the collapse
decision, with its rejected alternative recorded so it is not re-litigated:

```clojure
(deftest headless-discard-list-collapses-to-empty-list   ; RC3a decision, pinned
  ;; A CljList whose every child is a CljDiscard has no head. An M-expression
  ;; surface cannot put content inside a headless paren, so the discard SOURCE
  ;; TEXT is dropped while the FORM is preserved. This is a DECISION, not a
  ;; constraint: "#_a #_b ()" re-reads to [()] in m1clj and m2clj in every
  ;; placement, measured. It was rejected because the separating space would
  ;; then be load-bearing — "#_a #_b()" reads as [] and destroys the form — for
  ;; a shape that occurs 0 times in the 252 vendored real-world Clojure files.
  ;; clj-lang does NOT collapse; it has real parens.
  (testing "headless all-discard list collapses, form preserved"
    (is (= "()" (lang/clj->m1clj "(#_a #_b)")))
    (is (= "()" (lang/clj->m1clj "(#_a)")))
    (is (= (read-string "(#_a #_b)")
           (first (lang/m1clj->forms (lang/clj->m1clj "(#_a #_b)"))))))
  (testing "a discard is NEVER emitted in head position — it would swallow the call"
    (is (= "f(#_a x)" (lang/clj->m1clj "(#_a f x)")))
    (is (= [(list 'f 'x)] (lang/m1clj->forms (lang/clj->m1clj "(#_a f x)"))))
    (is (not (str/starts-with? (lang/clj->m1clj "(#_a f x)") "#_"))))
  (testing "a head that IS a headless list still works"
    (is (= [(list () 'x)] (lang/m1clj->forms (lang/clj->m1clj "((#_a #_b) x)")))))
  (testing "the collapse must not corrupt an enclosing map"
    (is (= [{:k ()}] (lang/m1clj->forms (lang/clj->m1clj "{:k (#_a #_b)}")))))
  (testing "a call WITH a head keeps every discard argument"
    (is (= "f(#_a #_b)" (lang/format-m1clj "f(#_a #_b)" nil)))
    (is (= [(list 'f)] (lang/m1clj->forms "f(#_a #_b)"))))
  (testing "F1 proper: a discard among real arguments survives formatting"
    (is (str/includes? (lang/format-m1clj "defn(f [x]\n  #_dead-code\n  inc(x))" nil)
                       "#_dead-code"))))
```

Row: `meme/regression/emit_test` — *"Scar tissue: printer and formatter bugs …"*.
Sovereign twins go in `m2clj_lang/printer_test` (the m2clj-only discrimination: a
node already `notation: :bare` keeps its discards; a `CljList` arriving from
Clojure source must **not** be re-spelled as a bare paren, or `()` becomes
`(quote ())`) and `clj_lang/printer_test` (assert the *absence* of any collapse,
so nobody copies the M-expression concession into the guest that does not need it).

## Batch RC1a — The runner must not leak the file's namespace

**Effort:** 0.5 days. **Closes:** F10.

Wrap eval — and the prelude, banner and loop in `meme.tools.repl/start` — in
`(binding [*ns* *ns*] …)`, leaving `slurp` outside the frame so a missing file
still throws as before. In-loop `ns` changes still persist across REPL inputs;
only the caller's namespace is restored on exit, matching `clojure.main/repl`.

**Also closes**, measured at HEAD: `bb meme repl` exits 1 after any `ns` form.

## Batch RC2a — Sentinels that survive walkers

**Effort:** 1.5 days. **Closes:** F4, F21.

Teach the anon-fn walker (`find-percent-params`, `walk-anon-fn-body`) and both
`:meta` decoders (`cst_reader.cljc:279-290`, `ast/lower.cljc:249-258`) about the
three record sentinels, and recurse into reader conditionals instead of treating
them as leaves.

**Measured — and the path matters, because revision 2 first got this wrong.**
On the **read** path both inputs are already correct at HEAD:
`m1clj->forms "#(inc(#?(:clj % :cljs %2)))"` → `[(fn [%1 %2] (inc #?(:clj %1
:cljs %2)))]`, and `m1clj->forms "#(assoc(% ::x 1))"` → `[(fn [%1] (assoc %1
#CljAutoKeyword{:raw "::x"} 1))]` with the record sentinel intact. The defect is
on the **eval** path, after `step-evaluate-reader-conditionals` and
`step-expand-syntax-quotes` have run: `run-string "#(assoc(% ::x 1))({})"` yields
`{{:raw "::x"} 1}` — the sentinel rebuilt as a plain map — and
`` run-string "`#(inc(#?(:clj % :cljs %2)))" `` yields
`(clojure.core/fn [] (clojure.core/inc user/%))`, arity 0.

This is why the review's un-retracted refuted row 2 ("`#(inc(#?(:clj % :cljs
%2)))` reads as `(fn [%1 %2] …)`, correctly collected") is **correct as stated
for the read path** and does not contradict this batch. Both documents were
asserting opposite behavior for the same literal input until this was measured.

**Also closes F21, same file, same helpers.** `normalize-bare-percent`
(`forms.cljc:339`) renames bare `%` to `%1` with `(symbol "%1")`, which carries no
metadata, so `#(.length ^String %)` loses its hint and reflects. Measured:
`(def g1 #(.length ^String %))` through `run-string` emits
`Reflection warning … reference to field length can't be resolved`, while the
`%1` spelling does not, and Clojure's own `#(.length ^String %)` does not. Fix:
`(with-meta (symbol "%1") (meta f))`, and the same in `normalize-bare-percent-deep`
(`:347`). Testing `%1` is what made the original refutation look right — the
rename only fires on bare `%`.

**Collision.** F13 adds a `(vector? m)` clause to the same `cond`. Whoever lands
second owns the rebase; neither direction is harder.

**Risk.** Anon-fn arity can now grow when a body contains `#?`, matching Clojure
and the AST tier but visible. Reading inside reader conditionals gets stricter:
`#(inc(#?(:clj %1 :cljs %foo)))` now raises at read time where HEAD accepted it.

## Batch RC5-rc — Select reader-conditional branches by presence

**Effort:** 0.5 days. **Closes:** F9.

In `meme.tools.clj.stages/eval-rc`, derive `matched` (line 152) from the first
pair whose key is the platform, then `:default`, rather than from `(or (some …)
(some …))` truthiness. `has-match?` at line 154 already does exactly this — the
two lines disagree today.

**Risk.** This changes evaluation results for real programs: any source
containing `#?(:clj false …)` or `#?(:clj nil …)` starts taking the other branch.
Correct, but a semantics change that belongs in the changelog under its own
bullet.

## Batch RC1b — Read one form, evaluate it, then read the next

**Effort:** 4 days — the riskiest batch in the plan. **Closes:** F8.
**Prototype:** validated, 18 back-compat assertions plus both review repros.

Three source edits, all toolkit tier, no guest changes:

1. `src/meme/tools/run.clj` — `run-string` gains two injected operations:
   `:split-units` (source → opaque units, purely syntactic, runs once) and
   `:prepare-unit` (one unit → eval-ready forms, runs inside the loop). The old
   `:run-fn` contract survives as a derived shorthand: whole source as one
   already-prepared unit.
2. `src/meme/tools/clj/run.clj` — replace `clj-run-fn` with `clj-split-units`
   (strip preamble, `step-parse`, return the CST node vector) and
   `clj-prepare-unit` (the three later stages over `{:cst [node]}`).
3. `src/meme/tools/repl.clj` — already framed by RC1a.

**State the `:pre` predicate, do not just state the conclusion.** Revision 1 said
`test/meme/tools/run_test.clj` needs no edits. That holds for exactly one
formulation. Measured: relaxing the `:pre` to drop `(fn? (:run-fn opts))` turns
`run-string-requires-run-fn` (`run_test.clj:40-43`) from a passing
`AssertionError` assertion into an NPE error. The predicate must be:

```clojure
{:pre [(string? s)
       (fn? (:expand-forms opts))
       (or (fn? (:run-fn opts))
           (and (fn? (:split-units opts)) (fn? (:prepare-unit opts))))]}
```

**Why not incremental parsing.** Nothing in `meme.tools.parser` or either grammar
consults `*ns*`, `*data-readers*` or the resolver opts; every namespace-sensitive
lookup happens at `step-read` or later. A resumable form-at-a-time reader would
mean a second scanner entry point and a new class of position bugs, and would buy
only one thing: earlier forms still running when a later form has a syntax error.
That is not a finding, and fail-fast on parse is already pinned by
`run-string-parse-error` (`run_test.clj:24`).

**Why not a fork.** Both reviews name twin-path divergence as the dominant defect
class, so an `(if incremental? …)` branch inside `run-string` was rejected.
Expressing the legacy contract as a degenerate single unit keeps exactly one loop.

**Blast radius.** A file's own `ns`, `in-ns`, `require`, `alias`, `import` and
data-reader registrations become visible to every later form. Failure ordering
changes: a read error in form N now fires after forms 1..N-1 have run their side
effects, matching `clojure.core/load`. clj-lang is unaffected (registers no
`:run`). ClojureScript is unaffected: all four files are `.clj`.

**One claim downgraded.** Revision 1 listed "a data reader registered earlier in
the same file is not honoured by a later tagged literal" as a second extra defect
closed. Validation could not confirm it: `clojure.main` thread-binds
`*data-readers*`, so an `alter-var-root` on the root var is shadowed and neither
HEAD nor the RC1 tree honoured the tag. The mechanism is plausible given
`resolve.cljc:464` reads `*data-readers*` at read time, but it is **not
confirmed**. Treat it as a hypothesis to verify during implementation, not a
promised outcome.

**Escape hatch: remove it.** See the decision on Q5.

**Tests (14).** `run-string-interleaves-prepare-and-eval`,
`run-string-restores-caller-namespace`,
`run-string-unit-yielding-no-forms-keeps-previous-result` in
`test/meme/tools/run_test.clj`; `run-string-sees-in-file-ns-for-syntax-quote`,
`run-string-sees-in-file-require-alias-for-syntax-quote` in
`m1clj-lang/test/m1clj_lang/run_test.clj`;
`repl-start-restores-caller-namespace` in `m1clj_lang/repl_test.clj`;
`run-file-with-ns-form-exits-zero` and `repl-with-ns-form-exits-zero` in
`test/e2e/cli_test.clj`.

**Read before starting:** `m1clj-lang/test/m1clj_lang/run_test.clj:160-182` — the
actual B1 scar. It establishes its alias in the *calling* namespace, which is
exactly why B1 looked fixed while F8 was live.

## Batch RC2b — Read-time auto-keywords

**Effort:** 1 day. **Closes:** F7. **Hard-gated on RC1b.**

Promote the REPL's private `default-resolve-keyword`
(`src/meme/tools/clj/repl.clj:37-49`) to `meme.tools.clj.run` and have
`default-reader-opts` supply it, so every eval path resolves `::kw` at read time
exactly as Clojure's `LispReader` does — **with the strictness fix from Q1
applied in the same commit**, not inherited.

**Why this is safe for the documented CLJS constraint.** `resolve.cljc:419-421`
defers `::kw` so a keyword in a non-matching reader-conditional branch cannot
error on ClojureScript. Resolver-less tooling paths keep that deferral unchanged,
and `meme.tools.clj.run` is a `.clj` file, JVM and Babashka only, so it cannot
reach the CLJS tier. Independently confirmed: `#?(:clj ::a :cljs ::b)` and
`#?(:cljs ::only-cljs :clj 42)` both select the correct branch under the
prototype.

## Batch RC4 — A notation may be preserved only if re-reading it yields the same form

**Effort:** 3.5 days; most likely batch to overrun. **Closes:** F3 (all seven
shapes), F20.

**The rule.** A notation may be preserved only when re-reading the emitted text
yields the same form. Soundness beats transparency where they conflict:
transparency is a convenience for the reader of the output, soundness is a
correctness property of a conversion the project advertises as lossless.

**Fix.** A `call-head-doc` seam in each M-expression guest's printer — sovereign
copies, no shared module. In `:clj` mode it passes through. In `:m1clj` /
`:m2clj` mode it:

- **(a)** rewrites the three prefix notations that have an exact explicit-call
  spelling: `CljQuote` → `quote(x)`, `CljDeref` → `clojure.core/deref(x)`,
  `CljVar` → `var(x)`;
- **(b)** leaves every self-delimiting notation untouched: `#()`, `#{}`,
  `#:ns{}`, `#::{}`, `#?()`, `#?@()`, `#""`, vectors, maps, nested calls, atoms,
  and m2clj's bare parens;
- **(c)** throws `:m1clj/unrepresentable-head` for notations with no sound
  spelling in an M-expression surface — syntax-quote, unquote, unquote-splicing,
  `^meta`, `#tag` — instead of emitting text that means something else.

**The seam must cover the plain-form path as well as the AST path.** The metadata
relocation reproduces on both, and `try-roundtrip-form` goes through
`fmt-flat/format-form`, the plain-form path.

m2clj additionally stops its `(quote x)` → `'x` canonicaliser in head position,
which is F20. **clj-lang is correctly excluded**: measured, it round-trips
`(@f x)`, `((quote f) x)` and `((var f) x)` unchanged, so the seam would be dead
code there. (RC3a touches all three printers and all three bridges; RC4 touches
only the two M-expression printers. Revision 1's soft-ordering heading said
"three sovereign printers" while its body named two.)

**Hand-off from RC3a, corrected.** Revision 1 told the RC4 implementer that
"RC3a reshapes the `call-doc` let-header immediately adjacent to the `CljDeref`
branch you are changing." There is no `CljDeref` branch inside `call-doc` — it is
at `m1clj printer.cljc:542-543`, inside `to-doc-ast-node`, ~140 lines away. What
RC4 changes in `call-doc` is the `head-doc` binding at **line 404** (m2clj:
408-411). The second half of the instruction was sound and the hazard is real:
verify `(#_a f x)` still picks `f` as the head.

**Tests (12)** plus T0.2 rows. A **metadata-aware** identity assertion in
`test/meme/roundtrip_test.cljc` is mandatory — plain `=` misses this entirely,
because `pr-str` hides metadata, which is exactly what let F3's family survive.
Cover `(^long [x] x)`, `(^String f x)`, `(^:kw foo x)`, `(^long f)`, and pin the
control `([x] x)` as still sound so the refusal cannot widen silently.

**Mandatory co-landing.** `meme.test-util/try-roundtrip-form` and
`test/meme/vendor_roundtrip_test.clj` must change in the **same commit** or the
per-project deftests go red. Classify `:m1clj/unrepresentable-head` as a **third
bucket**, not `:error`, and pin a baseline count so the gate can ratchet — the
same idiom `vendor_cross_check_test` already uses.

## Batch RC5-leaves — Four reader and stage leaves

**Effort:** 2 days. **Closes:** F11, F12, F13, F17. **Seven files** — four
reader/stage leaves plus F12's three sovereign printer `record?` branches. No
dependency on any other batch, but it **does** contend for the three printers
with RC3a, RC4 and RC5-discard; see the collision table.

| Sub-item | Fix |
|---|---|
| F11 | `cst_reader.cljc:217-218` is literally `:list` → `(list)`. Replace with the `:vector` branch shape: `read-children` + `check-closed!`. Also closes the native-grammar × form-path coverage cell that let it hide |
| F12 | Route dotted tags to a record path resolving the defrecord factory var, portable to Babashka (which has neither `RT/classForNameNonLoading` nor `Reflector`) |
| F13 | Accept a vector in metadata position as `:param-tags` in both twins. This **relaxes** a validation to match Clojure 1.12 exactly — resist adding validation Clojure does not have |
| F17 | Handle `ratio?` before the NaN and Infinity checks (`values.cljc:37`) |

**F12 ships a printer half or it trades one bug for another.** Measured: the fix
changes what `m1clj->forms` returns, and none of the three printers has a
`record?` branch — so `m1clj->forms` → `forms->m1clj` goes from emitting
`#user.Rec {:a 1}` to emitting `{:a 1}`. That is silent, permanent loss of the
record tag on a documented public round-trip: **the same class as F1, introduced
by the fix for F12**. Per sovereignty this is three separate printer edits.

**F12 must fall back, never throw,** when the factory var is absent.
`test/vendor/malli/test/malli/parser_test.cljc` carries 10+ `#malli.core.Tag{…}`
literals; the parity gate skips that file today only because `read-string` errors
first, so a throwing resolver is an unexploded charge under any future tightening.

**Out of scope, per the original planner.** A file that defines a record and then
uses `#my.ns.Rec{…}` later in the *same* file still fails even after RC1b,
because the factory var does not exist at read time.

**Collision.** F13 shares the `lower-meta` `cond` with RC2a.

## Batch RC5-discard — Skip discards when a prefix parselet fetches its operand

**Effort:** 3.5 days. **Closes:** F5. Nine of RC5's thirteen files.

Add `parse-operand` to the Pratt engine (`meme.tools.parser`), driven by a new
grammar key `:transparent-nodes #{:discard}`. Skipped discards ride on the
operand CST node under `::pratt/skipped` and are re-hung by `ast/build` as
`:discard` leading-trivia entries, which the printers must re-emit so formatting
never deletes them.

**Where the third grammar declaration goes — revision 1 was wrong.** It said
"each of the three guests' grammars". clj-lang **has no grammar**: its source
tree is `api.cljc`, `form_shape.cljc`, `formatter/{canon,flat}.cljc`,
`printer.cljc`. The third declaration must go in the **toolkit** file
`src/meme/tools/clj/parser/grammar.cljc`, which is shared by clj-lang *and* by
every guest's `clj->…` converter. That is a toolkit edit with cross-guest blast
radius, not a third sovereign edit, and revision 1's sovereignty framing hid it.

**The printer work is net-new, not a rebase.** Measured: `:discard` trivia has
zero producers and zero consumers today; all three printers filter trivia on
`= :comment` (m1clj:80,101; m2clj:86,107; clj-lang:80,101). F5 creates the first
producer and must create three sovereign consumers.

**Worth one design question before starting** (unverified — the Pratt engine may
not permit it): could F5 emit skipped discards as ordinary preceding *siblings*
at the enclosing level, reusing the child rendering RC3a restores, and avoid
creating a trivia consumer in three printers at all?

## Batch RC6 — Entry points must establish the registry

**Effort:** 1 day — the smallest real code change in the plan, over-called as
"medium" in revision 1. **Closes:** F16.

Invert the `api → run/repl` edge inside each guest that has entry points.
`<lang>-lang.run` and `.repl` gain a bare `[<lang>-lang.api]` require. To break
the resulting cycle, `<lang>-lang.api` drops its `:clj` requires of `run` and
`repl` and fills the lang-map's `:run` and `:repl` slots through two private
`delay`s over `requiring-resolve`, holding the Var so `with-redefs` still works.
Applied twice, once per sovereign guest. clj-lang needs no change.

**Four sites per guest, not two.** Each api namespace *also* calls
`registry/register-string-handler!` at load time with a closure referencing the
same alias twice — `m1clj_lang/api.cljc:258-263` and the identical block at
`m2clj_lang/api.cljc:247-252`. Dropping the `run` require without rewriting those
closures leaves an unresolvable symbol. Revision 1 missed this.

**Risks.** Requiring `<lang>-lang.run` now transitively loads the guest's
formatters, so cold require goes from a plan-asserted 1.75s to 2.52s — *not*
independently verified. A future reviewer will be tempted to extract the shared
`delay` shape into `meme.registry`; per the sovereignty policy, do not, and say
so in a comment.

**Tests.** Four `fresh-jvm` subprocess tests — in-process tests inherit whatever
earlier tests required, which is exactly what masked this. Location decided under
Q6: `test/e2e/embedder_registration_test.clj`, not `test/meme/loader_test.clj`.
Plus a vacuity guard on `meme.emit-fixtures-test`, which the reviewing agents
flagged as capable of passing with zero assertions.

## Batch RC7 — Anon-fn parameters must not be namespace-qualified

**Effort:** 1 day implementation. **Closes:** F6, **with RC2a**.
**Status: designed and prototyped, then refuted by both verifiers, then
corrected and re-measured green at HEAD.** Read this section before touching it.

### What happened

The design pass built a working prototype and reported green. Both adversarial
verifiers refuted it, and both converged on the same root cause: **the prototype
was built in a worktree at commit `3206a8a`, 24 commits behind HEAD.** Verified
independently — `git rev-list --count 3206a8a..HEAD` → 24. Every number in the
original design is void, including its 1165/3218 baseline, which it wrongly
blamed on empty vendor submodules.

Three consequences, each measured by a verifier at real HEAD:

1. **The diff does not apply.** `git apply --check` fails; 2 of 5 expander hunks
   fail on re-indented context, and three test hunks target EOFs of files that
   have since grown.
2. **One proposed scar test cannot compile.** It calls `clj-lang.api/to-m1clj`,
   deleted at HEAD by commit `7602e84`. Verified: that var does not exist;
   `clj_lang/api.cljc` exports `format-clj`, `to-clj` and `lang-map` only.
   Because the file is `.cljc` this is a hard namespace-load failure on **both**
   the JVM and CLJS tiers, not one red assertion.
3. **It breaks the vendor parity ratchet.** With only `expander.cljc` patched at
   HEAD, the JVM suite goes from 1304/3669/**0** to **3 failures** in
   `meme.vendor-cross-check-test` — `vendor-parity-malli`,
   `vendor-parity-clj-http`, `vendor-parity-hiccup` — each breaching the
   zero-divergence baseline on ordinary production macros.

### The design that survives

**Keep the core idea; it is better than what revision 1 proposed.** Scope the
gensym **per anon-fn form**, not per syntax-quote. Both verifiers independently
endorsed this. Revision 1's literal wording — "auto-gensymming consistently
within one syntax-quote" — gets two measured cases wrong that per-fn scoping gets
right: two `#()` in one syntax-quote would share a gensym (Clojure gives them
different ones), and a user-written `%1` outside any `#()` would be swept up
(Clojure resolves it to `user/%1`).

Single site, `src/meme/tools/clj/expander.cljc`: a `*percent-env*` dynamic var
beside the existing `*gensym-env*`; a `percent-gensym-base` mapping `%`/`%1` →
`p1`, `%N` → `pN`, `%&` → `rest`, delegating classification to the already-shared
`forms/percent-param-type`; an `anon-fn-param-vector` shape test; an
`extend-percent-scope` that **merges** onto the enclosing scope so a nested fn
shadows only what its own vector binds; a `binding` in the seq branch of
`expand-sq` that deliberately does **not** cover `maybe-with-meta`; a lookup
ahead of `sq-resolve-symbol` in the symbol branch; and `*percent-env*` reset to
nil wherever `*gensym-env*` is rebound for a fresh syntax-quote level.

**Sovereignty.** This is one edit in `meme.tools.clj.expander`, genuinely
toolkit-tier and already shared by all three guests, keyed on a convention that
already lives in `meme.tools.clj.forms/percent-param-type`. There is no per-guest
code to fix three times.

### The one-line correction, measured green

The parity breach is caused entirely by the **shape of the generated name**.
`meme.test-util/normalize-symbol` is the parity oracle; its
`gensym-arg-rs-pattern` is `#"p(\d+)__\d+(?:__\d+)?(?:#|__auto__)?"`. The
prototype built `(symbol (str base "__" (gensym) "__auto__"))`, and `(gensym)`
returns `G__NNNN`, so the emitted `p1__G__3735__auto__` has a *letter* after
`p1__`, misses the pattern, and normalizes differently from the `read-string`
side. Revision 1's design called this "purely cosmetic". It is the parity gate.

```clojure
;; instead of  (symbol (str base "__" (gensym) "__auto__"))
(symbol (str (gensym (str base "__")) "__auto__"))   ; => p1__1234__auto__
```

**Measured at HEAD with that change:** vendor cross-check 7/7 green, 0
divergences everywhere; JVM **1314 / 3716 / 0**; CLJS **1042 / 2602 / 0**; e2e
**43 / 116 / 0**; `bb test-portable` **151 / 361 / 0**; `bb test-meme` green.

Note that the design's own proposed scar regexes (`#"^p1__.*__auto__$"`) match
*both* the broken and the correct shape. **Pin the name against
`normalize-form`, not against a permissive regex** — otherwise the scar cannot
catch the defect it exists for.

### Two things still to decide

1. **The quoted-data divergence — must be decided, not deferred.** The rule keys
   on *shape*, so it fires on an anon-fn-shaped list that the reader classified
   as **data**. Measured: in m2clj, whose whole distinguishing rule is that a
   bare paren *is* a data list, `` `(fn [%1] %1) `` → `(quote (clojure.core/fn
   [p1__G__1523__auto__] p1__G__1523__auto__))` where Clojure gives `user/%1`.
   Same for m1clj's explicit `` `'fn([%1] %1) ``, for a hand-written
   `` `fn([%1] inc(%1)) ``, and for `fn*`. Each was at **exact parity with
   clojure.core at HEAD** and is a new divergence. A macro emitting such a list
   as a value now yields an expansion-time-varying symbol instead of a stable
   one. Either exempt data positions, or accept and document — but no proposed
   scar currently constrains it either way.
2. **F6 is not fully closed by RC7 alone.** See the dependency graph: RC7 needs
   RC2a. State the dependency in the batch or re-scope the finding.

**Tests (9).** A unit scar in `test/meme/tools/clj/expander_test.cljc` — row:
*"Syntax-quote expansion: `expand-forms` passthrough, `CljSyntaxQuote` expansion,
`CljRaw` unwrapping"* — plus end-to-end scars in
`m1clj-lang/test/m1clj_lang/run_test.clj`. Revision 1 said "plus the m2clj twin",
implying `m2clj-lang/test/m2clj_lang/run_test.clj`; **that file does not exist**
(m2clj-lang/test holds only `api_test.cljc`, `printer_test.cljc` and
`reader/bare_paren_test.cljc`) and the root `CLAUDE.md` table has no row for it.
Create both the file and the row, or place the m2clj scar in `api_test.cljc`.
Drop or rewrite the clj-lang scar around `format-clj` / `to-clj`.

---

## Decisions on the seven open questions

**Q1 — the lenient unknown-alias fallback. → MATCH CLOJURE, and land it *with*
RC2b, not after.**

`default-resolve-keyword` falls back to `(keyword alias-str kw-name)` for an
unregistered alias where Clojure throws `Invalid token`. Revision 1 framed RC2b
as "spreading the divergence from one path to two". That understates it: **on the
eval path the lenient resolver would replace a currently-correct throw with a
silently-wrong keyword.** Make it throw; re-throw a structured resolver error
without double-wrapping; give `resolve-namespaced-map-alias` its own message so
the synthetic `::alias/_` probe does not leak. Measured blast radius on existing
tests: **zero** — all five tiers stay green. Error shape:
message `"Invalid token: ::nosuch/kw (line 2, col 4)"`, ex-data
`{:line 2 :col 4 :token "::nosuch/kw" :alias "nosuch"}`. No `:incomplete` key, so
`meme.tools.repl/input-state` classifies it `:invalid` and the REPL re-prompts
rather than hanging — confirmed live.

**Q2 — `(#_a #_b)` collapsing to `()`. → PIN THE COLLAPSE, but revision 1's
framing and justification were both wrong.** Four corrections, all folded into
RC3a above: the shape is a `CljList` whose *first child* is a discard (not "every
argument"); `f(#_a #_b)` has a head and is already fine; the collapse is a
**choice**, not unavoidable data loss (`#_a #_b ()` re-reads correctly in every
placement — it was rejected because the separating space becomes load-bearing);
and clj-lang needs no collapse at all. Real-world exposure: **0 all-discard lists
and 0 discard-head lists in the 252 distinct vendored files.** It is a correctness boundary,
not a user-visible one — which is exactly why it must be pinned rather than
rediscovered.

**Q3 — refusing `^meta` call heads. → KEEP THE HARD THROW at the printer/API
layer, and let the CLI's existing per-file catch turn it into a report.** These
are not alternatives; they are two layers of one mechanism and the CLI already
implements the report half. Two upgrades, not a new subsystem: **collect every
site** into an atom carried on the printer `ctx` during the walk it already does,
then throw once at the end with the first site's `:line`/`:col` and the rest in
`:secondary` (`meme.tools.clj.errors/format-error` already renders `:secondary`
and `:hint`); and **make the diagnostic name the file**, at the one
`process-one` catch site.

CLI contract for a directory where 3 of 40 files hit it: **exit 1**; one stderr
block per failing file, path-prefixed, naming every offending line; stdout gets
the `src → out` lines for the 37 that converted, then `40 file(s), 37 converted,
3 failed`; 37 outputs land on disk; the 3 failing inputs are left byte-identical.
**Do not abort the batch.** Single-file is the same contract. `--stdout`
single-file is already right. `--stdout` over multiple inputs needs one extra
fix: emit a `;; ==> <path>` banner before each file's output, so the
concatenation names its parts. A banner is ordinary comment trivia, so the output
stays parseable.

### The coverage numbers, recounted — and they reverse the argument

> **Revision 2 correction, twice over.** Revision 1 measured only `^meta`,
> although RC4 clause (c) refuses **five** notations. And every vendor count in
> both documents was inflated: the walker followed the Leiningen checkout
> symlinks under `test/vendor/ring/checkouts/`, which re-counts the four ring
> modules, turning **252** distinct `.clj`/`.cljc` files into 658.

Recounted over the 252 distinct files, walking every `CljList` and classifying
its first non-discard child (1 file fails to parse):

| Head notation | Sites | Files | RC4 does |
|---|---|---|---|
| `CljDeref` (`@f`) | 33 | 10 | **repairs** — rewrites to `clojure.core/deref(f)` |
| `CljVar` (`#'f`) | 11 | 5 | **repairs** — rewrites to `var(f)` |
| `CljQuote` sugar (`'f`) | 0 | 0 | repairs |
| `CljUnquote` (`` `(~f …) ``) | **29** | **12** | **refuses** |
| `CljMeta` (`^t f`) | 21 | 7 | **refuses** |
| `CljUnquoteSplicing` | 1 | 1 | **refuses** |
| `CljSyntaxQuote`, `CljTagged` | 0 | 0 | refuses |

**44 sites repaired against 51 refused.** Revision 1 claimed "a 4:1 win"; the
real ledger is roughly **1:1.2 against**. That does not by itself make RC4 wrong
— a loud refusal beats a silent mis-conversion — but the justification has to
stand on soundness, not on a ratio that runs the other way.

**The unquote head is the problem, and neither document counted it.** It is the
largest refused class and it is bread-and-butter macro code:
`` `(~f ~@args) `` — a computed function symbol in head position inside a
syntax-quote. core.async `impl/go.clj`, specter, malli and hiccup all use it.
Measured at HEAD: `clj->m1clj "(defmacro m [f & args] `(~f ~@args))"` emits
`` "defmacro(m [f & args] `~f(~@args))" ``, which re-reads as an unquote of the
whole call — so it is genuinely unsound today and RC4 is right that it cannot be
preserved. But refusing it outright makes `to-m1clj` fail on most macro-heavy
Clojure.

**Therefore Q3 is re-opened, narrowed.** Before implementing RC4, decide whether
unquote and unquote-splicing heads move from clause (c) to clause (a) with an
explicit spelling, rather than throwing. `clojure.core/unquote(f)(x)` is one
candidate; nobody has checked whether it re-reads soundly. The plan asserts these
notations have "no sound spelling in an M-expression surface" and that assertion
is **never argued** — it licenses the largest behavior change in the batch.

**A counter-example revision 1 got wrong in the other direction.** Plain
`(defn f (^String [x] x) ([x y] x))` does **not** round-trip correctly today.
Measured: `clj->m1clj` emits `defn(f ^String [x](x) [x y](x))`; the arity list
renders as a call whose head is the hinted vector, so on re-read `{:tag String}`
silently relocates from `[x]` (meta path `[2 0]`) to the enclosing arity list
(meta path `[2]`). `=` returns true and `pr-str` is byte-identical — the exact
trap both documents warn about. The same applies to
`(reify P (^String m [this] …))` and `(defprotocol P (^String m [this]))`. So
RC4's refusal **does** land on ordinary hinted multi-arity code, and the shapes
listed above — ring servlet arity bodies, hiccup protocol method names, malli
schema-annotated arity bodies, core.async `^{:once true} fn*` — are that shape,
not an exotic corner.

Communicate it in the changelog as a *newly-visible pre-existing defect* with the
recounted numbers and one worked example, not as a new limitation.

**Q4 — is F12 a breaking change? → NO. Unambiguous bug fix.** No existing test
asserts the `TaggedLiteral` shape; `#inst`, `#uuid`, `#foo/bar` and unknown
non-dotted tags are unchanged; every AST tooling path is unchanged. It needs a
CHANGELOG bullet under the existing `[Unreleased] ### Fixed` (**not** a
`### Breaking Changes` section), a **mandatory** `doc/api.md:581` correction, and
— by the repo's own rule in the root `CLAUDE.md` — one new PRD requirements-table
row (R32) plus an addition to the CLJS-limitations bullet at
`doc/PRD.md:244-253`, because there is no runtime var resolution on ClojureScript
so record literals stay a `TaggedLiteral` there. Also extend
`doc/language-reference.md:374`. No edit needed to README, any guest CLAUDE.md,
or the test-placement table. **The load-bearing part of this answer is not the
doc list — it is the new printer defect in RC5-leaves above.**

**Q5 — the `:stages {:run-fn …}` escape hatch. → REMOVE IT, and replace it with a
loud rejection.** Delete the four `:stages` reads in `meme.tools.clj.{run,repl}`
and throw `:m1clj/deprecated-opt` so a caller who passes it is told, rather than
silently downgraded to pre-RC1 batch semantics. Documenting a switch whose only
effect is to re-enable four known findings converts an accident into a supported
configuration the project would then owe tests and a deprecation cycle.
**Do not touch** the generic `meme.tools.run` / `meme.tools.repl` `:run-fn` +
`:expand-forms` injection contract — that is a different, legitimate,
docstring-documented seam at the language-agnostic tier, `:pre`-enforced, with
real tests. Removing `:stages` removes only the Clojure-surface tier's private
re-exposure of it.

**Q6 — where the subprocess tests go. → `test/e2e/embedder_registration_test.clj`,
ns `e2e.embedder-registration-test`.** The plan asked whether +6.7s in
`clojure -X:test` is acceptable. Measured on this machine: the JVM suite is
**13.1s** and the e2e tier is **9.7s** — so +6.7s is roughly +51% on the JVM tier
and +69% on e2e.

> **Revision 2 correction.** Revision 1 justified the move with a percentage
> argument built on a wrong number (it had e2e at 41s, making the move look like
> +16%). Recounted, e2e is the *worse* tier by percentage. The percentage
> argument was never the real one and is withdrawn.

The decision stands on a categorical argument instead: subprocess and
classpath-isolation testing is what the e2e tier exists for, and `clojure -X:test`
is the fast inner-loop suite that should not grow by half for four probes that
shell out. Absolute cost is the same wherever they land; what matters is which
loop pays it. **No `deps.edn`
change, no CI change, no `meta_test` change** — `:e2e` already has `:dirs
["test"]` and `:patterns ["e2e\\..*-test"]`, and `meme.meta-test` unions both
alias pattern sets. Two caveats: add `"test/resources"` to `:e2e :extra-paths` if
the subprocess needs the classpath `.m1clj` probes — better, have a
clean-classpath test build its own temp classpath entry, which it should anyway;
and add a table row, since no existing row covers a non-CLI e2e file. **Reject
the separate-alias option outright**: it is the only one that forces an edit to
the discovery guard itself.

**Q7 — RC7's design pass. → DONE.** See the RC7 section. Two decisions remain
open there and are carried below.

---

## The two admitted regressions

### "38 of 110 `.m1clj` files reformat" — verified, mis-attributed, and largely phantom

**Denominator exact:** `git ls-files '*.m1clj' | wc -l` → **110**, independently
confirmed. 102 format successfully at HEAD; 8 throw (6 deliberately-malformed
fuzz seeds plus two known-broken fixtures), and the error set is **identical
before and after** the F19 fix.

**Numerator right, attribution wrong.** F19 alone changes **33** files; the other
**5** are discard files fixed by F1. 33 + 5 = 38. All 33 get *shorter*
(`03_bindings.m1clj` 139 → 103 lines). Formatter idempotence holds both before
and after (0/110 non-idempotent in each run), so `--check` converges.

**The reformat is not required at all.** Measured: **87 of 110 tracked `.m1clj`
files are already not formatter fixed points at HEAD** — and the same 87 after
the fix. No CI job runs `bb meme format --check` (grep over `.github/workflows/`
and `bb.edn`). **The repo has no canonical-format invariant**, so "38 files
format differently" is a statement about the tool's output, not about any file
that must change. **RC3a forces zero bytes of reformat.**

If the project wants the invariant, run it as a separate three-step initiative
*after* Phase 3, never inside RC3a: land a `format --check` CI job; land **one**
mechanical reformat commit produced by the tool alone, zero hand edits, command
named in the body; create `.git-blame-ignore-revs` (the repo has none) with that
SHA and document `blame.ignoreRevsFile`. **Exclude `fuzz/seed-corpus/`** — 19 of
the 38 live there, and canonicalizing fuzz seeds narrows the corpus and
specifically degrades the `format`, `idempotent` and `clj-idempotent` Jazzer
targets, whose value depends on seeds that are *not* already canonical. That
drops 38 → 19, of which 17 are `test/examples/tests/*.m1clj` eval fixtures. **No
source file, no user-facing example, and `examples/stars.m1clj` is unaffected.**

**Dogfood impact: none.** Measured — `test/meme/dogfood_test.clj` reads exactly
one `.m1clj` path, `examples/stars.m1clj` (line 215), which is not among the 38.
Revision 1's premise that the reformat perturbs dogfood is false. What *does*
need gating is `bb test-meme`, since 17 of the 19 are the self-asserting eval
examples it runs, plus confirming the paired `.edn` for
`fixtures-parse/reader_syntax.m1clj` stays valid.

### RC4's coverage loss — not a regression from working behavior

See Q3. It converts silent mis-conversions into loud refusals at a measured 4:1
ratio against the deref sites the same batch repairs.

---

## Cross-cutting: the test tiers

| Tier | Where | Covers | Defends |
|---|---|---|---|
| Write path | `test/e2e/write_path_test.clj` **(Phase 0)** | Write a fixture, run the real CLI, read bytes back, compare bytes and forms | RC3a, RC3b |
| Cross-guest conformance | `test/meme/guest_conformance_test.cljc` **(Phase 0)** | One shared input table, per-guest expected column. No guest code merged | RC3a, RC4, RC5 |
| Print-then-re-read soundness | `meme/regression/emit_test.cljc`, `meme/roundtrip_test.cljc` | Re-reading emitted text yields the same form, **metadata included**, in the clj→m1clj direction the existing suite misses | RC4 |
| Clean-classpath registration | `test/e2e/embedder_registration_test.clj` (new) | A fresh JVM requiring only the documented embedder entry point | RC6 |
| Native grammar × form path | `meme/tools/clj/cst_reader_test.cljc` | The coverage cell that let F11 hide | RC5-leaves |

The first two are the durable work. Every critical in this review lives in a
class one of them would have made visible.

**Per-commit green gate — one correction.** Measured: `bb test-all` runs
`test-meme`, `-X:test`, `test-cljs` and `-X:e2e` but **not `bb test-portable`** —
which is exactly the Babashka/GraalVM tier covering the three printers' `.cljc`
code, and the tier this project's own notes flag as a known blind spot. Every
printer-touching commit must run `bb test-portable` explicitly.

**ClojureScript gates, under-enumerated in revision 1.** It named RC2's polyfill
and RC3a's trivia helpers as "the two places where CLJS risk is highest". Two
more carry equal or greater risk: **RC5-leaves/F12** (`resolve.cljc` resolving a
defrecord factory var by symbol at runtime — there is no ClojureScript analogue
of runtime `resolve`, so it must be `#?(:clj …)`-guarded) and **RC5-discard/F5**
(`parser.cljc`, the portable Pratt engine every platform runs). Both need
`clojure -M:cljs-test` called out by name. RC4's printers are `.cljc` and its
plain-form branch uses a `#?(:clj instance? IObj :cljs satisfies? IWithMeta)`
guard exercised on the JVM only.

---

## Commit plan

22 commits. Style matched to `git log -10`: imperative subject, no
conventional-commit prefix, optional parenthetical tag; body of prose plus
bullets naming files and deviations; a closing tier-count line. The 2026-05
remediation shipped 31 findings in 4 commits (10–32 files each); the
revertibility constraint here demands finer grain.

| # | Subject | Contents |
|---|---|---|
| C0.1 | Add a write-path test tier that asserts the bytes on disk | New `test/e2e/write_path_test.clj`. Characterization; wrong rows tagged by finding id |
| C0.2 | Add a cross-guest conformance table over the three registered guests | New `test/meme/guest_conformance_test.cljc`. Per-guest expected column |
| C1.1 | Route every CLI write through one pure render step, and make `--check` open no writer | cli.clj items 1, 2, 5 |
| C1.2 | Detect output-path collisions before writing and fail the batch | cli.clj item 4, both `process-files` and `transpile-m1clj` |
| C1.3 | Derive preamble preservation from the output path, not the command | cli.clj item 3 + the three sovereign `format-*` edits. Closes F18 |
| C1.4 | Print `CljDiscard` nodes instead of filtering them, in all three printers | RC3a (A), (A′), (B). **The head re-seating is the load-bearing part** |
| C1.5 | Measure call-group fit on the comment-free head, and thread binding-vector trivia | RC3a (C), (D). Closes F19, F22 |
| C1.6 | Bind `*ns*` around evaluation in the runner and the REPL | RC1a. Closes F10 |
| C1.7 | Teach the anon-fn walker and both meta decoders about record sentinels, and keep `^tag` through the `%` rename | RC2a. Closes F4, F21 |
| C1.8 | Select reader-conditional branches by key presence, not truthiness | RC5-rc. Closes F9. Announced semantics change |
| C2.1 | Read one top-level form, evaluate it, then read the next | RC1b. Closes F8. State the `:pre` predicate in the body |
| C2.2 | Resolve auto-keywords at read time against the live namespace | RC2b + the Q1 strictness fix. Closes F7 |
| C3.1 | Print a call head only when re-reading the emitted text yields the same form | RC4 + the mandatory `test_util` / `vendor_roundtrip_test` co-landing. Closes F3, F20 |
| C3.2 | Report unsupported constructs instead of aborting a to-m1clj batch | Q3's collect-and-report upgrade + the path prefix + the `--stdout` banner |
| C3.3 | Accept a vector in metadata position as `:param-tags` in both twins | F13. Own commit because it **relaxes** a validation |
| C3.4 | Read `:children` and check closure in the form path's `:list` branch | F11 |
| C3.5 | Resolve record literals to record instances, portable to Babashka | F12 **plus the three sovereign printer `record?` branches** |
| C3.6 | Handle Ratio before the infinity check in `emit-number-str` | F17 |
| C3.7 | Skip discard nodes when a prefix parselet fetches its operand | RC5-discard. Closes F5. 9 files |
| C4.1 | Require the registering namespace from each guest's run and repl entry points | RC6, four sites per guest. Closes F16 |
| C4.2 | Gensym anon-fn parameters inside syntax-quote expansion | RC7, with the corrected gensym shape. Closes F6 **given C1.7** |
| C4.3 | Refresh the changelog and correct the 2026-09 review | `[Unreleased]` has not moved in 22 commits and must absorb 22 findings plus three announced semantics changes; plus the F3/F13/F9 corrections, the F1 scope correction, and the two promoted findings F21/F22. The four review line references are already applied in place |
| — | *(optional)* Gate `.m1clj` formatting in CI, then reformat mechanically | Only if the project wants the invariant. Two commits |

---

## Effort

~**27.5 engineer-days** excluding the optional format initiative, about 5.5 weeks solo.

| Unit | Days | Basis |
|---|---|---|
| Phase 0 tiers | 2.5 | Two new files, harness plus fixtures, no source risk |
| RC3b | 3 | Four functions across ~400 lines of cli.clj, 24 tests, prototype validated |
| RC3a code | 3 | 3 printers + 3 bridges, 11 tests, and the head re-seating is subtle |
| RC1a | 0.5 | Three lines plus two e2e scars |
| RC2a | 1.5 | Two walkers, two decoders, 9 tests, shares a `cond` with F13 |
| RC5-rc (F9) | 0.5 | Four lines in one file |
| RC1b | 4 | New injected contract, changed failure ordering, changed embedder semantics. Riskiest batch |
| RC2b | 1 | One promotion plus the Q1 strictness fix; hard-gated |
| RC4 | 3.5 | Two printers + two apis, mandatory vendor co-landing, possible snapshot regen. Most likely to overrun |
| RC5-leaves | 2 | Four files; F12 is the only non-trivial one, and it now carries three printer edits |
| RC5-discard | 3.5 | 9 files, a public parser-engine addition, net-new rendering in three sovereign printers |
| RC6 | 1 | Two guests × two shims + two api edits; prototype validated |
| RC7 | 1 | Design now done; re-derive the diff at HEAD and fix the gensym shape |
| Docs, changelog, review corrections | 0.5 | No code |
| *(optional)* format initiative | 1 | CI job + one mechanical commit |

**Size words revision 1 got wrong.** RC5 "medium" → **large** (13 files, largest
in the plan). RC6 "medium" → **small** (smallest real code change). RC7 "small" →
right on edit size, **wrong as a risk signal** — it was the only batch with no
prototype, and it changes syntax-quote semantics for a symbol class the printer
and `forms->m1clj` both depend on. RC1 "medium" → **hid two different things**;
RC1a is hours, RC1b is the riskiest batch in the plan.

---

## Not in scope

**The 121 unverified leads** in Appendix A of `doc/review-2026-09.md`. Hand
verification refuted 8 of the claims it examined, including two rated high by
their finder. Triage cheaply: critical and high first, run the stated reproduce,
discard anything that does not reproduce at HEAD. The cluster worth doing first
is the test and CI machinery itself, where several leads suggest tests that pass
vacuously and a fuzz job that gives no signal.

**The six cross-cutting sweeps that never ran:** high-volume differential parity
against `read-string`, ClojureScript runtime parity, systematic error-path and
EOF classification, formatter fidelity across whole vendor projects, a full
public-API contract sweep, and all performance and robustness measurement.

**Stacked-discard source text** (`#_#_a b c`). Needs a new `CljDiscard` field
threaded through build and three printers. Recorded in RC3a.

**The same-file record-literal case.** A file defining a record and using
`#my.ns.Rec{…}` later in the same file still fails after RC1b.

---

## Remaining open questions

Everything revision 1 carried is now decided. Two new ones, both from RC7:

1. **RC7's quoted-data divergence.** Does an anon-fn-*shaped* list sitting under
   `quote` — m2clj's bare paren, m1clj's explicit `'fn([%1] %1)`, a hand-written
   `fn([%1] …)` — get exempted from the gensym scope, or is the divergence
   accepted and documented? Each of these was at exact parity with `clojure.core`
   at HEAD. The rule keys on shape, so it cannot tell `#()`-lowered code from a
   look-alike literal; the metadata-tagging alternative that could was rejected
   during design. **No proposed scar constrains it either way.**
2. **Does RC7 state its RC2a dependency, or does F6 get re-scoped?** RC7 alone
   leaves `` `#(inc(#?(:clj % :cljs %2))) `` uncompilable.

And one carried from RC5-discard: **could F5 emit skipped discards as ordinary
preceding siblings** at the enclosing level, reusing the child rendering RC3a
restores, instead of creating a trivia consumer in three sovereign printers? The
Pratt engine may not permit it; nobody has checked.

---

## Provenance

**Two rounds.** Round one produced revision 2's content; round two reviewed both
documents before they were committed and found 101 issues, 19 of them blocking.
Everything material from round two is folded in above. The corrections that
mattered most: a prescribed `:pre` predicate that would have broken two existing
deftests, a commit id that did not exist, an RC4 cost argument built on a corpus
count inflated 2.6× by symlink recursion, an RC3a instruction that leaves F1 open
for `#()` bodies, an RC3b instruction that reaches 2 of 9 CLI dispatch entries,
and two wrongly-refuted claims that are real bugs — one of them critical data
loss. Three round-two claims were themselves wrong and were rejected after I
measured them: the e2e tier is 9.7s (not 41s, which inverts Q6's percentage
argument — the decision stands on a categorical argument instead), the review's
"no test asserts what ends up on disk" is too strong (`format-inplace-test` does
assert exact bytes), and one agent's unquote-head count did not reproduce (29
sites, not 49, by my own traversal).

Round one was produced by eight agents: one RC7 design pass with a prototype in
an isolated worktree, two adversarial verifiers attacking it through correctness
and Clojure-parity lenses, three question-resolvers, one adversarial validator
over every structural claim and file reference, and one independent sequencing
derivation. The reference tree was never modified; `git status` shows only the
two untracked documents.

**What went wrong, recorded because it affects how much to trust what.** The RC7
design agent's worktree was created 24 commits behind HEAD and it did not notice,
so it reported measurements from a tree that lacked eight test files and had
empty vendor submodules — and then explained the discrepancy with a wrong theory
instead of investigating it. Both verifiers caught it independently. The
sequencing agent separately detected that a concurrent agent had written into its
scratch tree, discarded that tree, and re-ran every number from a copy it verified
byte-identical to the reference.

**Claims in this document are labelled measured or inferred.** Three remain
unverified and are marked in place: RC1b's data-reader claim (confounded probe),
RC4's "four of seven vendor deftests fail" (needs RC4 implemented), and RC6's
cold-require timings.
