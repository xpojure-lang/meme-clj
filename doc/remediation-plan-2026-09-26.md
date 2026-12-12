# meme-clj — Remediation Plan (2026-09-26)

> This plan covers the findings of `doc/review-2026-09-26.md`: 6 critical,
> 13 high, 33 medium, plus lows. The review ran against `7344ba2` plus the
> uncommitted stacked-discard diff. It succeeds the 2026-09-17 plan, whose 14
> findings landed at `2edeeeb`.
>
> The previous three plans fixed findings one site at a time: 67 of them, all
> closed. This review then found 52 more, and most were the *same classes*
> recurring at sites nobody had looked at: twin-path splits, walkers blind to
> metadata, comments lost at a node the printer special-cases. So this plan
> is organised around **invariants that make each class impossible to
> write**, not around findings. Each invariant names:
> - the construction that enforces it,
> - the code it deletes,
> - the findings it closes,
> - the gate that keeps it closed.

## Status

| Phase | State | Commits |
|---|---|---|
| 0 | Landed: checkpoint (D-1, with T3), gates G1–G5, C1, C2, H8/M20/M21, T1/T2; its adversarial review's findings closed (item 8 below) | `c7519ff` checkpoint, `2143818` G1, `358579f` C1, `e79e8aa` C2, `5e38aec` H8/M20/M21, `da1079e` G5, `c2c5315` G2–G4, `f7ac9e6` review |
| 1 | Landed: one reader (`cst-reader` deleted; `step-read` is build → lower), P1-1, M5, M8, AST-10, AST-11 (by deletion), AST-12, READ-14, H1 in part, `:read-cond` refused by `clj->forms`; its adversarial review's findings closed (Phase 1 item 8 below) | `d1e7f07` one reader, `4380e4e` review |
| G6 | Landed between Phases 1 and 2: the structural differential gate (item below) | `037d794` |
| 2 | Landed: a discard is trivia (I2: H4, H5, M1, M2, M4, R6, C4, D4 and H1's residual, G1-1, G1-2), M6, M13, the I3 census in build; C5 closed ahead of Phase 7; its adversarial review's findings closed (Phase 2 item 9 below) | `bc4e90b` I2, `501bc9c` M13, `937cb96` I3, `ed8f066` review |
| 3 | Landed: evaluation is a mode of lowering (I1b: C3, M16, M17 by decision D-3, AST-12, G6-2…G6-6, G6-8, the JVM half of H11), H6, M22, H3's forms half, the form stage shares the reader's rule (D-4), G6-7 by design, the ClojureScript half of H11; G3-1 closed ahead of Phase 5; G3 reads both modes; the vendor gate reads the corpus as `eval` is handed it; its adversarial review's findings closed (Phase 3 item 14 below) | `25cd6bf` G6-5/G6-8, `9926409` G6-2/G6-3, `f6d472a` eval mode, `f83e3c0` H6, `c45eca7` + `18a39f0` M22, `6caec20` H3, `75f4ec0` D-4, `041c2a8` G6-7, `a61a4cf` H11 (cljs), `d543511` docs, `f3c38a2` vendor gate, `aa6cfad` review |
| 4 | Landed: evaluation is `load` (I5: C6, M24, H3's compiler side, H7, M19, M25, L11, L12), G6-1 by decision, D-6 measured; two of the three suspected items reproduced and fixed (P4-1, P4-2); G4's `known-bad` is empty; its adversarial review's regressions closed, three findings open (P4-R5 as D-9, P4-R10 as D-10, P4-R8 — Phase 4 item 10 below) | `d46ed35` load context, `7e83c3c` CLI run, `143827e` REPL, `8a27c96` G6-1, `09f13bc` loader, `bf387b4` docs, `e2dd552` review |
| 6 | Landed, ahead of Phase 5: the host's semantic is the host's (I7: H10, H13, M5's last part, M18, M23, SQ-7, DIFF-6); its adversarial review's five defects closed, the rest recorded (Phase 6 item 7 below, D-11) | `f68f880` DIFF-6, `5510ce9` M18/SQ-7, `558a9c8` H10, `e2fc9a7` M5, `94db92f` M23, `2437dee` H13, `49ec2a4` review |
| D-8…D-11 | Decided by the owner 2026-12-08 and executed, with an adversarial review (eight findings, all fixed; H12 closed with them): ClojureScript reads every number its reader reads (D-8, closes G3-2); a failed load throws what `Compiler.load` throws (D-9, closes P4-R5); a reader conditional is read where Clojure reads one (D-10, closes P4-R10); syntax-quote on Babashka stays Clojure's (D-11, no change). "Decisions taken 2026-12-08" below | `4265b42` D-8, `71c909c` H13 follow-up, `d750650` D-9, `0c966dc` D-10, and the `P7-R#` commits after them |
| 5, 7, 8 | Not started (H12 and G3-1, both Phase 5's, are closed, and PARSE-9's `#:` prefixes: `#:a/b{}`, `#:nil{}`, `#:1{}`, `#:::a{}`, `b180ff5`) | — |
| A | Landed: W1, W9, W2, W37. Its adversarial review had eight findings: two defects fixed (the links note, unreadable directories), three tests repaired or deleted, W66 and W67 recorded, and the file-link rule recorded as a decision ("Phase A" below) | `d76f77b`, `a829044`, `585b220`, `ff1d1d8`, `dafdf97`, `3418296` |
| B | Landed: W3, W54. Corrected: fork mode, the gensym and regex blind spots of the oracles. PARSE-9 and W65 (new) are known bad in the harness ("Phase B" below). Its adversarial review had ten findings: eight fixed, one in part, one noted ("Phase B" below) | `ff93ecf`, `cbe95d5`, `33e0910`, `ec13ad1`, `bec56ee`, `967a5a8`, `8931a1d` |
| C | Landed: W4, W5, W20, W16, W6, and W68 (new), with the G1 seed and the time guard. Its adversarial review had seven findings: converter output not always canon (two causes, fixed), four ways around W5's style check (fixed), the help and API docs (fixed), and G1 passing vacuously (fixed in part; two gaps recorded in "Phase C" below) | `342b0e4`, `b945420`, `888f666`, `bed6e38`, `a54f767`, `339f90c`, `1f680f1`, `d574252`, `5377d3a`, `6fbfb3e` |
| D | Landed: W41, W44, W8, W38, W43, W45, W36, W39, W40, W42, V5, W35, W66, W7, and D-17's slip. W36 also marks the depth error. Its adversarial review had ten findings and three notes: eight fixed, with one note (the walk's lang depended on argument order); W70 to decide (D-21); W71, W72 and W73 recorded ("Phase D" below). The end run also found two tests of Phase C's review that failed under ClojureScript (fixed) | `8c04305`, `fb63bfd`, `f1467d7`, `7125128`, `7f9cf57`, `7d42fc6`, `d8d96c3`, `72d9d79`, `40e6453`, `4181c33`, `944e021`, `786b4ec`, `a6b072a`, `15f752c`, `6879879`, `2674bd7`, `555a577`, `6e0c2d2`, `8637ff8`, `228c8ef`, `ca037f3`, `482b014`, `be31f92`, `6175261` |
| E | Landed: W10, W11, W12, W21, W22, W23, W28, W29, W32, W13, W14, W24, W25, W26, W53, W27, W69, W71, W72, and W74 and W75 (new). Gates first: G6 compares positions and classes, G4 probes what a macro is handed. The end run's Jolt tier named nine new gaps, JR-21 to JR-28 and JH-10, none filed upstream. Its adversarial review had seven findings and four notes: the seven fixed, one note fixed, W76 recorded for Phase 5, the `bb -x` route recorded ("Phase E" below). After the push CI's fuzz job found W77 (new, older than Phase E), fixed, and W78 was recorded for Phase 5 ("After the push" below) | `6a57433`, `5f5434e`, `940feeb`, `1e84689`, `a406234`, `ce4984c`, `326ee04`, `5004c65`, `623ab8c`, `ff97822`, `356d104`, `bc7e44b`, `a5d7cbe`, `f43b619`, `2073a71`, `8f01286`, `9cd27f5`, `79c582f`, `f4c7a5f`, `4281fd7`, `3af2af9`, `bfcee33`, `a076ba8`, `638efc5`, `0cf1662`, `e3f2ba3`, `a33908c`, `92d13b5`, `05975f2`, `cc1acd4`, `8d7b50a`, `d853c51`, `dd4eb9f`, `6069b6a`, `7addc62`, `6c884d1` |
| A–E, G | Planned 2026-12-11 for the 64 findings of `doc/review-2026-12-09.md` (W1–W64) and V4–V6: five new phases, and additions to 5, 7 and 8. The owner took the recommendations for D-12 to D-15, D-17 and D-20, and deferred D-16, D-18 and D-19. "The 2026-12-09 review" below | — |

Corrections measured while executing Phase 0, in the style of the earlier
plans. Each changes what a later phase has to do.

1. **The build-time trivia assertion (I3) is deferred to Phase 2.** Enabled
   now, it would throw on inputs whose comments build still drops (H4,
   G1-1, G1-2), and from Phase 1 on the eval path goes through build, so a
   valid program with a comment between stacked `#_` markers would stop
   running. G1 carries the census as a gate until Phase 2 closes those sites;
   Phase 2 then moves it into build.
2. **C1 pulled one I3 rule forward.** Once a node's trivia comes from its
   first token, a comment between `#?`/`#:ns` and the delimiter has no owner.
   Clojure allows only whitespace there (measured against `read-string`:
   commas and whitespace yes, comments and discards no), so the Clojure
   parselets now reject anything else with Clojure's messages. The generic
   `nud-prefixed-delimited` factory is unchanged.
3. **C2's single error site covers direct callers too, and reads the
   source.** The public `expand-syntax-quotes` runs the check, not only
   `expand-forms`. As landed, the check looked for unquote records that
   survived the expansion, and it descended into reader conditionals; the
   Phase 0 review showed that rejects `` `(foo #?(:clj ~x)) `` in tooling
   mode, where the conditional is quoted whole and its `~x` does have a
   backtick. The check now counts backtick levels on the source form, which
   is Clojure's pairing rule: a conditional's branches sit at its level, and
   a tagged literal starts again at level 0 because no syntax-quote looks
   inside one.
4. **G3 is one portable namespace** (`meme.host-differential-test`) with a
   per-platform oracle, not a JVM table in `resolve_test` plus a `.cljs`
   namespace: one table, two hosts. Known-bad rows are rules in the table's
   own terms (H12 is "an uppercase radix in a row the host reads"), not 480
   literal rows. Where `cljs.tools.reader` itself differs from Clojure —
   `:a/b/c`, `a/1`, `"\400"`, a comment ended by a lone CR — the toolkit
   follows Clojure, and those rows are labelled `:follows-clojure`.
5. **G4 runs every case in one fresh JVM**, each path in its own binding
   frame, rather than one JVM per case: a leak shows inside the frame and
   cannot reach the next path.
6. **Two reviewer harnesses wait for the phase that needs them.** G1's
   mutation tier replaces the printer mutation fuzz, and G3's table replaces
   the 60k-token differential. The AST-path differential (`ast/diff.clj`,
   8.4k inputs × 3 grammars) belongs to Phase 1, which deletes the second
   reader it compares against; the syntax-quote tables (`sq/`, 151 + 55
   rows) belong to Phase 3, which moves expansion into lowering. Both are
   kept outside the repo, in the gitignored `.claude/review-harness-2026-09-26/`.
7. **Four findings the review did not list**, found by the gates:

   | Id | Finding | Phase |
   |---|---|---|
   | G1-1 | m1clj/m2clj → clj drops the comment before a guest `#()` body's closing paren | 2 (with M6: `#(` ownership) |
   | G1-2 | `(#_x)` has no m1clj spelling while `#_` is a parsed node, so `to-m1clj` drops the discard | 2 (closes by construction when `#_` is trivia) |
   | G3-1 | ClojureScript rejects octal escapes both hosts accept: `\o101`, `"\101"` | 5 |
   | G3-2 | ClojureScript refuses hex, octal, radix, `N`, `M` and ratio literals that `cljs.tools.reader` reads | Closed by D-8 (`4265b42`): all are read |

8. **Phase 0's adversarial review** reproduced seven findings. Fixed in the
   review commit, each with a regression test measured failing on the
   Phase 0 tree unless noted:
   - **The C2 check rejected `~` inside a `#?` inside a backtick** (medium,
     a regression): see item 3.
   - **`transpile` and `to-clj` with `--lang path.edn` crashed** (medium, a
     regression): `host-path` looked the extension up in the registry,
     where an EDN lang never is. It takes the lang map now, like
     `guest-path`.
   - **G1's mutation tier kept one problem per [seed writer]**, so a pair
     already known-bad hid any second loss under it; a comment-stripping
     formatter passed for every `#(` seed. Known-bad rows are now one
     predicate per finding, checked per writer. The injected loss fails the
     tier (36 unclaimed problems).
   - **G2 covered M12 for `let` alone.** Every form the form-shape registry
     gives a `:bindings` slot loses that vector's metadata — twelve of them.
     The generator and the M12 predicate now read those forms off the
     registries, and the known-bad rows pin all twelve, so a `let`-only fix
     fails the gate.
   - **A stale loader-precedence sentence** in `doc/language-reference.md`.
   - **`to-clj` of a `.cljc` under clj-lang now rewrites it in place,** as a
     `.clj` always was; recorded in the CHANGELOG. No code change.
   - **The CST reader still reported namespaced-map positions at `{`**
     (low): the C1 rule reached only `build`. Not fixed separately, because
     Phase 1 deletes that reader.

   The review's own count was also wrong: C1 lost 40 comment lines in **13**
   files, measured on the tree before the fix (`2143818`) over the gate's
   corpus, not the 14 the review reported. core.async and hiccup were not
   among them.

9. **Phase 1 starts from a gap in its own step 2.** The eval path cannot
   switch to tooling-mode lowering as written: tooling mode rejects
   `{#?@(:clj [:a 1])}` as an odd map — Clojure's `:preserve` does the same
   — while evaluation must splice it first, as Clojure's `:allow` does. The
   same rejection already breaks `meme format`, `to-clj` and `to-m1clj` on
   valid `.cljc` files, including malli's `transform.cljc` (finding P1-1,
   not in the review; G1's corpus tier skipped the file because it did not
   read). See Phase 1.

Corrections measured while executing Phase 1.

1. **P1-1 reverses a decision, in tooling mode too.** Reading a map that
   holds a `#?@` in tooling mode used to throw, for parity with Clojure's
   `:read-cond :preserve`, and a scar pinned it. That rejection is what kept
   `meme format`, `to-clj` and `to-m1clj` off valid `.cljc` files. Tooling
   forms now hold the `CljDeferredMap` the eval path builds, and so does an
   even-count map (`{:k #?@(…)}`), which used to come back as a plain map
   with the conditional as a key. Phase 3 splices during lowering in eval
   mode only; tooling mode has no platform and keeps the record.
2. **The form printers had never printed a `CljDeferredMap`.** No tooling
   path produced one, so all three wrote it as a record's fields
   (`{:items […] :qual-ns nil}`). Each has a branch now.
3. **G1's corpus tier skipped what it could not read, silently.** Four P1-1
   files hid there through Phase 0. It now names the files it cannot read
   (one: a deliberately broken fixture) and fails on any other.
4. **H1 is closed in part.** `%` in metadata, and in a discard inside the
   body's calls, counts toward arity on every path. A discard written
   directly in the `#()` body is dropped by build before arity is counted —
   the D4 drop — and is pinned known-bad for Phase 2.
5. **M8 is a token, not a special case.** The end-of-input error node
   carries a zero-width `:eof` token; every consumer that reads a node's
   token gets a position without knowing about end of input.
6. **M5 was worse than reported**, as measured before planning: a single
   `##NaN` in a set crashed, on every path. Its first fix counted every NaN
   as one sentinel key and was wrong both ways (item 8, R4).
7. **L3 re-measured.** Three JVMs per tree on `async.clj`: parse 10.4–12.5
   ms, `cst-reader` 1.3–2.3 ms, build+lower 4.2–7.2 ms, the same in both
   trees. One reader costs 3–4 ms per 46 KB, as planned, but that is 20–25%
   of parse+read, not 12%: the planning run's parse was colder (19.3 ms).
   Under Babashka the reader went from 3.4 to 13.9 ms against a 105 ms parse,
   about +15% overall. Against a load it is small: on medley's `core.cljc`
   (24 KB) the toolkit's whole read takes 12.3 ms, and `Compiler/load` 28.3
   ms, 1.3 ms of it reading. The parser, not the reader, is the cost — about
   ten times Clojure's reader. No phase addresses that; it is recorded, not
   planned.
8. **Phase 1's adversarial review** found no eval-path regression: about
   9,150 corpus forms and 25,940 generated inputs read identically in both
   trees apart from the positions AST-11 and READ-14 change, and 161 of the
   generated rows moved toward Clojure. It reproduced six findings, fixed in
   the review commit, each with a regression test measured failing on
   `d1e7f07`:
   - **R1 — the formatter paired a map's items straight across a `#?@`**
     (medium). The splice's width set the value column, and every entry
     after it put its value in the key column: `m1clj_lang/api.cljc`
     formatted with 15 lines over 100 columns. P1-1 had made these files
     formattable. Build groups a map's items with `nodes/map-entries`, in
     which a splice is an entry of its own; the printers' forms path uses the
     same function, and only a key/value pair sets the column.
   - **R2 — `forms->clj` of a syntax-quoted deferred map** printed the
     record's fields as its entries. The expander quotes it whole, as it
     quotes a reader conditional in tooling mode. That is Clojure's
     `:preserve`, and it is not evaluation-faithful: the output evaluates to
     a map holding `(clojure.core/unquote x)`. Pushing the expansion into each
     branch would be, except for a `#:ns{…}` whose keys qualify after the
     splice; Phase 3 decides.
   - **R3 — materializing a spliced map dropped the user's `:line` and
     `:file`**: its position rode as `:line`/`:col` metadata, where the user's
     metadata lands too. It has a key of its own now.
   - **R4 — the M5 fix counted every NaN as one key, `::nan`**: a set of
     `##NaN` and that keyword was a duplicate, and `[##NaN]` twice was not.
     Clojure reads every `##NaN` as one boxed Double and compares keys
     identity first; the resolver returns one box, and `find-duplicate`
     compares through hash sets (an array map's lookup never tests
     identity). On ClojureScript two NaNs are two keys, as in
     `cljs.tools.reader`.
   - **R5 — stale text**: `design-decisions.md` and `PRD.md` still called a
     `#?@` in a map a read-time error; CI named `cst-reader`; test comments
     described two readers. `reader_test` defined the same helper twice.
   - **R6 — the CHANGELOG claimed more than the fix**: an error lowering
     raises inside a discard a prefix operator stepped over
     (`@#_ #{1 1} z`) is still dropped on every path, because that discard
     is trivia and never lowered. Phase 2's `lower-trivia-discards!` closes
     it.

   Also from the review: G1's corpus now comes from the registry's extension
   table (four guest-extension files it never read) and runs the m2clj
   writers over the m1clj files (they had never run on the corpus). Three
   findings predate Phase 1 and move to later phases: duplicate detection
   looks through notation only at the top level, so `{[\A] 1 [\u0041] 2}`
   loses a value (Phase 6); a `#?@` nested inside metadata reaches `eval`
   (C3, Phase 3); and the form printers drop metadata the user writes under a
   position key, `^{:line 5}`, which G2's generator excludes by design
   (Phase 7).

**G6, added after Phase 1.** Deleting `cst-reader` took away the check
reviews had used to find reader bugs: the two readers disagreeing. That check
was weak — agreeing readers could both be wrong, and a disagreement still
needed Clojure to settle it — and G3 compares tokens only. G6
(`meme.structural-differential-test`) compares structure with Clojure
directly: 36,789 generated sources (49 fragments in 16 contexts, alone and in
pairs, plus written rows for stacked discards) read the way the eval path
reads them and by `clojure.core/read`, in a clj and an m1clj column, in about
4 s. Every disagreement is explained by a rule that pins its row count, so a
fix shows as a count that drops. The rules name these findings, eight of them
new:

| Id | Finding | Phase |
|---|---|---|
| G6-1 | A top-level `#?@` splices; Clojure refuses it ("splicing not allowed at the top level") | 4 (decide: evaluation is `load`) |
| G6-2 | A syntax-quote or unquote written as metadata, `` ^`x y ``, is taken for a map: the record's fields become metadata | 3 |
| G6-3 | Metadata on a number written in a notation, `^:k 0xFF`, is accepted and dropped; Clojure refuses it | 3 (eval lowers plain values) |
| G6-4 | A syntax-quoted `%` inside `#()`, ``#(f `%)``, is qualified to `ns/%1`; Clojure gensyms it | 3 |
| G6-5 | Metadata on `()` inside a syntax-quote, `` `[^:k ()] ``, is dropped | 3 |
| G6-6 | A conditional with no branch for the platform is counted as a collection element before selection: `{#?(:cljs 1)}` is an odd map, `#{#?(:cljs 1) #?(:cljs 1)}` a duplicate; Clojure reads `{}` and `#{}` | 3 |
| G6-7 | Two identical `#()` are one key, `#{#(g %) #(g %)}`, because `(fn [%1] …)` has no gensym | 3 (decide) |
| G6-8 | A syntax-quote leaves a tagged value unquoted, `` `#inst "…" ``; Clojure quotes it | 3 |

The others were known: M1, H5 and D4 (Phase 2); M16, M17 (wider than the
review found: any prefix operator, and metadata, over a conditional with no
branch) and AST-12 (Phase 3); DIFF-6 and SQ-7 (Phase 6). One rule is not a
finding: a `~` that no backtick consumes is refused when read, by design,
where Clojure reads a call to the unbound `clojure.core/unquote`.

Corrections measured while executing Phase 2.

1. **G6 came first.** Built between Phases 1 and 2 at the owner's request,
   it guarded the phase: its M1, H5 and D4 rules explained 198 rows before
   and none after, and it caught a regression the work introduced (a `#()`
   hidden in a discard before a `#()`'s `)` was accepted).
2. **Where a discard is written back had to follow the source.** Placing a
   discard as trivia glued `#_(defn old …)` onto the next form. The printers
   follow the line breaks recorded after a discard — a space, a line break,
   or a blank line — counted through into the next discard's own leading
   trivia (review R1). The layout engine writes indentation only before
   text, so a blank line is empty at any depth.
3. **A head-first call's leading trivia lives on its head.** `f(x)` has no
   token before `f`, so build hangs a discard parked on a call on its head
   (`hang-leading`), and the printers hoist trivia from the whole head spine
   (`spine-trivia`). That also fixed a pre-existing layout break for a
   comment before a chained call, `f(x)(y)`.
4. **The root needed its own rule.** A discard after the last form rides on
   the root: `split-units` hands such discards to the runner and the REPL as
   units, `cst->ast` treats a top-level discard node as root trailing
   trivia, and the top-level writer prints them. A discard-only file is
   form-less, like a comment-only one.
5. **Visible changes**, announced in the CHANGELOG: `(#_a f x)` converts to
   m1clj as `#_a f(x)`, `(#_a)` keeps its discard, m1clj reads `(#_x)` as
   `()`, and `#_#_a b c` formats on one line.
6. **C5 closed here**, ahead of Phase 7: m2clj collapses a quote only when
   nothing written around it is lost, and its bare-paren spelling writes the
   list's leading trivia (review R3).
7. **M13 went further than planned.** A second `#!` line had worked only by
   accident — stripping line 1 slid it to offset 0 — so `#!` now starts a
   line comment anywhere, as in Clojure's reader, and the first one is the
   shebang. The library converters keep a shebang; `meme`'s converting
   commands drop it through one rule, `converted`, which `transpile`'s own
   write loop now shares. `strip-source-preamble` and `split-source-preamble`
   are removed. A BOM takes no column (review R6).
8. **The census found nothing** once Phase 2's sites were closed. It runs on
   every read the JVM suite makes, and counts duplicates since the review
   (G-2).
9. **Phase 2's adversarial review** found no discard error, `#()` arity,
   REPL or mid-file `#!` divergence from Clojure across 60+ positions, and
   reproduced six defects and two blind spots, fixed in the review commit,
   each with a scar measured failing on `937cb96`:
   - **R2 (high)** — m2clj wrote `(f #_x)` as `(f#_x)`, the symbol `f#_x`:
     its close-trivia spacing took a bare paren for a call, whose head sits
     outside the parens.
   - **R5** — `m1clj->clj` of a `#()` with a non-call body built `(fn …)`
     from the body alone, so a `%` in a discard, which the reader now counts,
     was not counted. `ast.lower/anon-fn-signature` is shared now.
   - **R1** — consecutive discards were joined onto one line (item 2).
   - **R3** — C5's last case (item 6).
   - **R4** — a form-less BOM-and-shebang file kept its shebang through the
     converters: the BOM was written as a line of its own.
   - **R6** — a BOM took a column (item 7).
   - **G-1** — G1 never inserted between a prefix operator and its operand
     and had no one-element quoted list; it does now, and fails with R2/R3's
     losses on `937cb96`. **G-2** — the census compared sets (item 8).

   Two pre-existing items move to Phase 5 (I6, lexing and incompleteness
   stated once): a char literal ends early at `#!` or `#_` — `\a#!c` reads
   `\a` then a comment, where Clojure's token rule makes it one invalid token
   — and `[#_]` is incomplete to the REPL where Clojure reports the stray
   `]`.

Corrections measured while executing Phase 3.

1. **The expander was fixed first, and the mode compared against it.** G6-5
   (`` `[^:k ()] `` lost the metadata) and G6-8 (`` `#inst "…" `` was left
   unquoted) are rules of the syntax-quote, not of evaluation, so they
   landed on the form-level expander (`25cd6bf`), with the shape rule
   narrowed to `fn*`. The eval mode then calls the same `expand-sq` on a
   form it has already lowered (`expand-syntax-quote`, which marks the form
   `::lowered` so an unquote's operand is not expanded twice). The
   reviewers' 137-row syntax-quote table and nested-backquote probes are
   byte-identical before and after `f6d472a`, gensym counters aside.
2. **Feature validation is at selection, not in build** (plan item 2).
   Clojure does not validate a conditional's features; it validates the ones
   it reaches. `#?(:clj 1 :else 2)` reads as `1`. `forms/select-branch`
   checks a feature when it is its turn, as `readCondDelimited` does, and
   tooling mode — which reaches none — checks none.
3. **The rule is positional, and the AST can follow it.** Selection pulls
   forms from the conditional's children one at a time: a feature that does
   not match discards one *form*, lowered under `::suppress` (validated,
   tags unresolved — H11), and a nested conditional that yields nothing
   shifts the pairing, as in Clojure. A collection lowers its children by
   `mapcat`, so `{#?(:cljs 1)}` is `{}` and a `#?@` lands in its map before
   the parity and duplicate checks (G6-6, READ-14); eval mode builds no
   `CljDeferredMap`. Tooling mode keeps building one (plan item 1's first
   choice).
4. **Syntax-quote over a conditional in tooling forms is unchanged** (plan
   item 1's second choice, open). `forms->clj` and the form-level expander
   still quote a conditional whole: `` `(f #?@(:clj [a b])) `` expands to
   `(… (list (quote #?@(:clj [a b]))))`, which is not what the source
   evaluates to. Nothing in the repository evaluates through that path any
   more, which removes the reason given for pushing the expansion into the
   branches; it is a defect of `forms->clj` output alone, and stays open.
5. **D-3 is wider than M17.** A conditional that yields no form, or a `#?@`,
   is refused as the operand of every prefix — `'`, `` ` ``, `~`, `~@`, `@`,
   `^`, `#'`, `#_` — and as a metadata target. 536 G6 rows, pinned
   `:by-design`. A stacked `#_#_` or a prefix inside a map meets the same
   refusal earlier, as a missing operand or an odd map, and the rule claims
   those by source.
6. **H6 is a set.** `forms/host-features` is `#{:bb :clj}` under Babashka;
   `:features` replaces the single `:platform`, which is still read.
7. **M22 needed G3 to read both modes, and that found a hole in `f6d472a`.**
   G3 read through `clj->forms` only, so it could not see what eval mode
   does with a tag. It reads every row twice now. The eval column failed on
   two rows nobody had written a test for: a string with a `\u` or octal
   escape keeps its `CljRaw` in the node's `:value`, and `lower-string`
   returned it — a record reached `eval`. Fixed in `c45eca7`.
8. **`c45eca7` broke `bb test-meme`.** Fixture 15 evaluated `'#foo/bar [1 2]`,
   the behaviour M22 removes; the tier was not run for that commit. The
   fixture installs `tagged-literal` as `*default-data-reader-fn*` now, as a
   Clojure file would have to (`18a39f0`). Two scars from `9926409` and
   `f6d472a` also used hex literals and failed on ClojureScript; they are
   portable since `c45eca7`. Every later commit ran all five tiers.
9. **H3: three G4 rows closed.** `:var-meta` and `:compile-error-line`
   through the loader, `:compile-error-line` through `run-file`. A list is
   positioned at the earlier of its `(` and its head, so `f(x)` is at `f`.
   `:var-meta` through `run-file` is M24 alone now.
10. **D-4: the kept stage had drifted, and three tests pinned the drift.**
    `step-evaluate-reader-conditionals` required an even count whichever
    feature matched; Clojure reads `#?(:clj 1 :cljs)` as `1`. It selects
    through `forms/select-branch` now. It still cannot reach metadata, and
    says so.
11. **G6-7 is by design.** It follows from `#()` parameters being plain
    `%1`. What would close it — gensyms in eval mode only — is written in
    `design-decisions.md` and not done.
12. **The ClojureScript half of H11 was a build-time refusal.** "Never
    lowering unselected branches" could not close it: `resolve-number`
    refused `1N` while the AST was built. The token is kept as a
    `CljUnsupported` and refused in `lower-number`. Deferring exposed that
    ClojureScript refused a radix literal and a ratio *before* validating
    them (`37r1`, `2r1N`, `1/0`); they are invalid now, as on the JVM.
    Octal escapes were not deferred but made portable, which closes G3-1
    ahead of Phase 5. D-8 is untouched: no value is given to `1N` or `0xFF`.
13. **The vendor gate did not cover the eval reader "for free".** It
    compares tooling forms through the form-level expander. A second column
    reads the corpus in `:mode :eval` against `read` with `:read-cond
    :allow`: 627 files equal, none diverged, 31 Clojure cannot read.
    G6's rules after this phase: `:unquote-outside-syntax-quote` 1708 and
    `:M17` 536 and `:G6-7` 2, by design; `:G6-1` 584 (Phase 4); `:DIFF-6`
    542 and `:SQ-7` 8 (Phase 6).
14. **Phase 3's adversarial review** compared eval-mode reading with
    `read` under `:read-cond :allow`, and evaluation with `Compiler/load`,
    over about 500 handwritten and 56,000 generated sources, 14,500
    conversions to m1clj and m2clj, and 330 programs. It found no
    difference in branch selection or syntax-quote expansion outside the
    documented divergences, and no internal exception. It reproduced six
    defects, all at the edges of the mode, fixed in the review commit with
    scars measured failing first (23 assertions on the JVM, 19 on
    ClojureScript):
    - **R-F1 (high)** — `{:mode :eval}` with no `:resolve-keyword` lowered
      `::a` to the call `(read-string "::a")`, right only where a keyword
      is evaluated: `(case :user/a ::a 1 2)` was `2`. The host's resolvers
      moved to `meme.tools.clj.resolve` and are eval mode's default on the
      JVM and Babashka. Only direct callers met it; the runner always
      passed resolvers.
    - **R-F2 (high, ClojureScript)** — an integer beyond 2^53 was still
      refused in build, which is item 12's defect for a literal that fix
      missed. It is deferred like the others.
    - **R-F3 (regression)** — `input-state` read the whole input in eval
      mode before any of it was evaluated, so a tag, record or alias an
      earlier form defines made the input `:invalid`. Resolution errors
      are typed (`:m1clj/resolver-error`, `:m1clj/unresolved-tag`) and the
      predicate leaves them to the loop. Phase 4 builds the REPL's `:read`
      on this predicate.
    - **R-F4 (ClojureScript, new with `a61a4cf`)** — whoever unwrapped a
      `CljRaw` got the `CljUnsupported`: `forms->clj` printed the record.
      The form-level expander keeps the wrapper when printing and refuses
      by name when asked for eval-ready forms.
    - **R-F5 (regression)** — lowering counted only `~` nodes toward the
      syntax-quote depth; the list spelling `(clojure.core/unquote …)`
      consumes a level too, and `` `(clojure.core/unquote ~x) `` evaluated
      to a `CljUnquote` record.
    - **R-F6 (ClojureScript)** — a `1N` inside a `#_` was refused; a
      discarded form's value is not asked for.
    - **R-F7, R-F8 (low)** — positions under `^` and in `#()` follow
      `MetaReader` and `FnReader`; `:mode` and `:features` are checked.

    Reported and not fixed here, none a regression: a data reader that
    returns nil is accepted (Clojure: "No dispatch macro"); inside a
    syntax-quote, user-written `:file` and `:col` metadata is stripped and
    `~@` in a metadata map is refused; U+2028 and U+2029 inside a string
    or comment count as line ends (H2, Phase 5).

    **One finding argues for moving DIFF-6 forward.** `` `#'~v `` — the
    idiom `(defmacro m [v] `(alter-var-root #'~v inc))` — is refused when
    read, because `#'` requires a symbol and gets an unquote. It is in
    Phase 6 as a reader divergence; it is a macro that works in Clojure
    and cannot be written here.

Corrections measured while executing Phase 4.

1. **Each guest path has its own oracle, and G4 had one.** The gate
   compared the loader and `run-file` with `load-file`. `run-string` is
   `load-string` and the loader's other branch is `require`, and they bind
   differently: `load-string` binds `*file*` to nil, `require` the
   classpath-relative name. G4 now pairs four guest paths with three
   oracles. Written before the fix it pinned 26 known-bad rows where the
   old gate had 6; all are deleted.
2. **`load-file` binds the absolute path (G4-1).** The loader's `load-file`
   branch bound the path as given, and its comment said that was what
   `load-file` does. It is not: `Compiler.loadFile` passes
   `getAbsolutePath`. The old gate compared base names and could not see
   it; the driver now runs in the fixture directory with relative names.
3. **A string has no file (G4-2).** The plan did not separate `run-string`
   from `run-file`. Under `load-string` `*file*` is nil and a var reports
   `NO_SOURCE_FILE`; `run-string` left the caller's file, with a line that
   indexed the string. Changed, so `:file`/`:source-name` are opts of
   `run-string`, and the loader and the CLI pass them: a lang's `:run`
   takes text, and received `{}`.
4. **The loader keeps a frame of its own.** "Three of the four frames are
   deleted" holds for the lists: there is one, `with-load-context`. But the
   loader calls it as well as `run-string`, because it is the replacement
   of `load` whatever a lang's `:run` does, and a `:run` that is
   `load-string` binds `*file*` to nil inside it. So the identity is stated
   twice there, as a frame and as opts.
5. **The verify step for Babashka held, with two exceptions that are the
   host's.** SCI honours `:line` on forms and every var in the list binds.
   But Babashka's own `load-file` leaves `*read-eval*` and `*source-path*`
   alone and its `load-string` keeps the caller's `*file*`, so the context
   binds less there: the oracle on Babashka is Babashka.
6. **D-6 is measured: no decision is needed.** Babashka's
   `clojure.main/repl` prints its banner from its default `:init` only.
   The guest REPL always passes `:init`.
7. **Two Babashka facts the plan could not have known.** `*1` and `*e`
   reach evaluated code only through the host's default `:eval`, so `:eval`
   is passed on only when a caller supplies one. And a `clojure.main/repl`
   started inside a `try … catch` never sets `*e` and loses error
   locations — measured on Babashka's own REPL — so `-main` resolves the
   REPL inside its handler and starts it after.
8. **The REPL reads on after an error.** `input-state` did not become the
   `:read`'s completeness test: the `:read` uses the splitter and the
   per-unit reader directly, which is what `input-state` wraps, and keeps
   the "prepare each unit once" property. And the old loop abandoned the
   rest of the input after an error, with a test that called this parity
   with `clojure.main/repl`. Measured, Clojure's REPL reads on, after an
   evaluation error and after a reader error. The guest does now.
9. **G6-1 is decided as the plan suggested, and the three suspicions were
   probed.** A selected top-level `#?@` is `load`'s error; 584 gate rows
   closed. Of the suspected items: `uninstall!` clobbering a later patch
   reproduces (P4-1, fixed); the loader re-evaluating source beside newer
   AOT classes reproduces (P4-2, fixed — it is `RT.load`'s own choice, and
   G4 has the case); `build` inheriting the Babashka classpath is true and
   by design, since that is how a project's dependencies reach the compile
   step.
10. **The adversarial review of Phase 4.** An independent reviewer, given the
    five commits and the claim — a guest source behaves as its twin does
    under `load`, the host's runner and the host's REPL — reproduced eleven
    findings against Clojure 1.12 and Babashka. What held: a five-file chain
    of nested loads through all four paths; 13 probes × 4 path pairs; 62
    sources read by `load-string` and by `clj-lang`'s `run-string`; 49
    command lines; 40 REPL transcripts; 52 top-level `#?@` texts × 3
    grammars; 12 arrangements of classes and sources. The load context
    itself drew no finding.

    Three were regressions of this phase, and are closed:

    - **P4-R1 — the REPL dropped a form.** `#_x #_(` + newline + `…) f()`
      never evaluated `f()`. The `:read` counts finished units and re-splits
      the growing input, on the stated invariant that a finished unit cannot
      move. It could: a discard after the last form was a unit, and became a
      passenger of the next form once a line added one. The old loop had the
      same defect; the rewrite kept it. `split-units` now makes every
      top-level discard a unit, which is what makes the invariant true.
    - **P4-R2 — a legacy `:run-fn` lost `:expand-forms`**, in the REPL here
      and in `run-string` since Phase 3. Restored on that arm only.
    - **P4-R3 — the loader could not be re-hooked.** P4-1's bookkeeping
      (`hooked`) recorded that the var held the loader; `with-redefs` around
      an `install!` takes it out without telling. Bookkeeping cannot know,
      so `install!` asks the var: a probe call through its root either
      arrives or does not. It asks on every call, so the next `run-string`
      repairs it.
    - **P4-R7 — `meme --lang m2clj run f`** took `m2clj` for the file.

    One was this phase applying one host's rule to the other:

    - **P4-R4 — Babashka reads a top-level `#?@` as `#?`.** G6-1 took
      `load`'s refusal for every host. Measured: `bb -e '#?@(:clj [1 2])'`
      is `[1 2]`. The reader follows the host it runs on (`#?(:bb …)` in
      `ast.lower`); the scar is in `ast.lower-test`, which `bb
      test-portable` runs. **Taken back by decision D-11 (2026-12-08):
      reading follows Clojure on every host.**

    Closed, though older than the phase: **P4-R6** (`meme run` showed a
    loaded file's read error over the script's line of that number — read
    errors now say which source they are in), **P4-R9** (unflushed output
    lost on error; `:babashka/exit` ignored), and from **P4-R11**: input
    ending inside a form was silent where both hosts report it, a rethrown
    read error was shown against the wrong input, `:verbose` printed
    nothing for a guest load. Verifying P4-R11 on Babashka found one more
    regression of this phase, which the review's value-only comparison
    there could not see: SCI wraps what a `:read` throws, so `:caught`
    took every reader error for an evaluation error and printed it without
    its source line. G4 now runs three of the guest reader's own behaviours
    on both hosts, comparing stderr.

    **Open, and not closed here. Three need a decision.**

    - **P4-R5 (D-9) — a failed load has no Clojure envelope.** `Compiler.
      load` wraps what a form throws in a `CompilerException` carrying
      `:clojure.error/phase`, `/source` and `/line`; a guest load throws
      the bare exception, and a read error has `{:line :col}` and now
      `:file`. `(ex-message e)` and `(class e)` differ from the twin's on
      all four paths, and `meme run` prints `Error: boom` where both hosts
      print the file and line. It is the one place I5 is still false.
      Wrapping in `run-string`'s loop, on the JVM only (Babashka does not
      wrap), is a day's work — and changes the exception type every
      embedder of `run-string` catches, which is why it is a decision and
      not a fix. *Recommendation: do it, in 6.0.0, which already breaks.*
      **Closed by D-9 (`d750650`).**
    - **P4-R10 (D-10) — `#?` in a `.m1clj`.** The host of `.m1clj` is
      `.clj`, where Clojure refuses a reader conditional; the guest reads
      it everywhere. So a `.m1clj` with `#?` runs under `meme run` and
      `require`, and `meme transpile` writes a `.clj` the JVM rejects.
      Either the eval reader refuses `#?` when the host extension is
      `.clj` (parity, and breaks such files), or transpile refuses or
      renames. *Recommendation: transpile and build refuse, naming
      `.m1cljc`; the reader stays permissive until 7.* **Closed by D-10
      (`0c966dc`), by the other answer: the reader refuses.**
    - **P4-R8 — `(compile 'guest.ns)` with the loader installed** reports
      success, writes no `__init.class`, and AOT-compiles whatever toolkit
      namespaces the load pulled in lazily into the caller's
      `*compile-path*`. `meme build` is the supported route and does not
      go through the loader. A loader that honours `*compile-files*` is a
      feature (transpile, then `Compiler/compile`), not a fix; until then
      it should refuse rather than half-succeed. Phase 8.

    By design, and documented: the guest REPL prompts again after a line
    that reads to no form (`#_x`), where Clojure waits silently; its
    `  .. ` continuation prompt is its own. `[1 2)` reads as unfinished and
    swallows the lines after it — the mismatched-closer class, Phase 5.

Corrections measured while executing Phase 6.

1. **DIFF-6 was pinned as correct by two tests.** `prop-errors-have-location`
   generated `#'a(x)` as an invalid source, and
   `read-var-quote-non-symbol-error` asserted the refusal. Both asserted the
   divergence the phase removes. G6's `:DIFF-6` rule (542 rows) is deleted.
   In m1clj `#'x(y)` is `(var (x y))`: the prefix takes the whole call, as
   `@f(x)` does.
2. **M18 was three rules remembered slightly wrong, and a fourth the review
   found.** A constructor or a method is one only with no namespace; a name
   with an interior dot is returned before aliases are looked at; only the
   symbol gensymmed in this step is exempt from qualification (SQ-7; G6's
   8 rows). The gensym is `x__N__auto__`, where it was `x__G__N__auto__`.
   The scar is a differential against `read-string` over a table, because
   expectations written from memory are how the rules went wrong. The
   table is a string split at spaces: ClojureScript's reader validates the
   tokens of a branch it does not select, and `String/1` is not a symbol
   there.
3. **H10: the repository's own tests used the spelling Clojure refuses.**
   `#m1clj-lang.run-test.RunTestRec{…}` is ClassNotFoundException in
   Clojure, and was the one spelling the resolver read; the class name,
   `m1clj_lang.run_test.RunTestRec`, was a `TaggedLiteral`. The tests are
   respelled. Two design decisions are reversed, and the document says so:
   record literals now respect `*read-eval*`, and in eval mode a dotted tag
   builds any class, as `CtorReader` does. Tooling is narrower on purpose —
   a formatter must not run `#java.io.FileOutputStream["x"]`. Measured and
   left: the form of a vector literal (`#R[1 2]`) is a record, and a
   record prints in map form, so `forms->m1clj` of it changes notation;
   the AST path (`format`, `to-clj`) keeps the text.
4. **M5: the fix is one call, and ClojureScript states other facts.**
   `canonical-key` unwraps at every depth. On ClojureScript `\A` is the
   string `"A"` and `[1]` equals `[1.0]`, so the scar asserts per host.
   Measured beside it, and by design: `forms->clj` writes `[\u0041]` as
   `[\A]` (it expands, and expansion unwraps), where `forms->m1clj` keeps
   the notation.
5. **M23 and H13 are the host's own readers.** `re-pattern` for a regex
   literal and `cljs.reader/read-date` / `read-uuid` for the two tags;
   `meme.tools.clj.resolve` requires `cljs.reader` on ClojureScript, the
   first namespace of the toolkit to. G3's ClojureScript rules `:M23` (1
   row) and `:H13` (4 rows) are deleted. `#uuid` was not in the finding
   and went with `#inst`: it took a non-string.
6. **Each commit's tiers ran on what the commit contains.** The five tiers
   run on a copy of the index (`git checkout-index`), so the working tree
   can hold the next item. It caught two things a working-tree run would
   have blamed on the wrong commit: the M18 test broke the ClojureScript
   build, and the M5 scar failed on ClojureScript for the reasons in 4.
7. **The adversarial review of Phase 6.** An independent reviewer, given
   the six commits and the claim, reproduced ten findings. What held: 45
   var-quote inputs against `read-string`, and print → read → format over
   25 sources in three guests; about 150 symbols × 130 templates in a
   namespace with aliases, imports, renames and shadowed classes; 165
   record literals in eval mode (94 equal values, 71 refused by both with
   the host's message); 6000 generated and 65 handwritten maps and sets
   in eval mode; 40 regexes against `re-pattern` and `cljs.tools.reader`;
   75 `#inst`/`#uuid` values against `cljs.reader`; and in JVM tooling, no
   non-record constructor and no static initialiser ran.

   Five were defects of this phase or beside it, and are closed (`49ec2a4`):

   - **P6-R1 — the resolver asked `ns-resolve`; Clojure asks the
     namespace's mappings.** `ns-resolve` is the compiler's lookup: it
     initialises a class named in full, knows `ns` and `in-ns` where
     nothing is referred, and takes an alias spelled like a class for the
     class. And a var was named from its metadata, which is the user's to
     change — a var given another's metadata (potemkin's `import-vars`)
     was named as the other. Older than the phase, but the phase claimed
     equality with `resolveSymbol` and M18's table had no such row.
   - **P6-R2 — tooling built a record from a deferred map**, the reader's
     own record, which satisfies `map?`: `Rec{:a nil, :items […],
     :qual-ns nil}`. H10's `create` takes any map.
   - **P6-R3 — tooling threw**, through a record's metadata-and-extmap
     constructors, which take anything; the factory var the old code
     called had refused the arity.
   - **P6-R4 — a constructor literal in a syntax-quote.** A record with
     primitive fields threw NullPointerException (older); an unquote
     inside a non-record class stayed in the value as a `CljUnquote`
     (H10 widened dotted tags to every class). Now refused, as an unquote
     inside any tag's data is.
   - **P6-R5 — Babashka tooling called any var named `->X`.** Older; the
     JVM side became safe in H10 and Babashka had not.

   **Open, recorded and not closed here.**

   - **P6-R10 (D-11) — on Babashka, syntax-quote follows the JVM's rule,
     not SCI's.** 24 of 86 templates read differently from Babashka's own
     `read-string`: `` `String/valueOf `` (Babashka leaves it), an alias
     that is also an import (the alias wins there), `` `a/b# `` (gensymmed
     there). Most are the shape of the expansion, not what it evaluates
     to. Phase 4 took the position that the reader follows the host it
     runs on (P4-R4); this is the same question for names. **Decided
     (D-11): not followed. Left as it is.**
   - **P6-R8 — a large literal map is quadratic.** `(apply array-map …)`
     in `lower-map`: 20,000 entries 1.3 s, 80,000 17.6 s, where Clojure
     takes 51 ms. `find-duplicate` is linear. Older than the remediation;
     the array map is how source order reaches the printer. Phase 7 or 8.
   - **P6-R9 — ClojureScript.** A regex only the JVM compiles
     (`#"(?x)a"`, `#"a(?i)b"`) is a read error there even in a branch not
     selected and on the lossless path — H11's class, for a token type
     H11 did not cover. `cljs.reader` reads a year below 100 as 19xx.
   - **P6-R7 — tooling forms cannot hold two equal keys of unknown
     value.** `#{#my.T[1] #my.T[1]}` (two objects in Clojure, two equal
     `TaggedLiteral`s here), `{#?(:cljs 2) 1 #?(:cljs 2) 2}`,
     `#{{:a 1} #::{:a 1}}` with no resolver: refused as duplicates. A
     host set cannot hold them; refusing is the honest outcome, and the
     AST path is unaffected. The deftype case is new with H10's narrower
     tooling.
   - **P6-R6 — identical `#()` in a set** is G6-7, by design; M5 adds
     nothing to it in eval mode, which has no wrappers.
   - Small, and Phase 5's: whitespace after `#` (`# inst "2020"`), and
     `(#'#_a)` reported as unclosed where Clojure says unmatched.
     Cosmetic: `` `#(f %) `` names its parameter `p1__N__auto__`
     (Clojure: `p1__N__M__auto__`). (A duplicate-key message showing a
     nested `CljUnsupported` went with the record, in D-8.)

Decisions taken 2026-12-08, and what executing them measured. D-8 to
D-11 had each a recommendation; the owner took three of the four another
way than recommended, or further.

1. **D-8, accept all — and the source had to be kept somewhere new.**
   Every notation is read on ClojureScript with `cljs.tools.reader`'s
   value (47 tokens, three reading paths). Integers past 2^53 are included
   though the decision's summary did not name them: they were refused by
   the same rule and the host reads them the same way. `CljUnsupported`,
   which Phase 3 added so a `1N` in a `:clj` branch would not break a
   file, is deleted with everything that carried it. What the plan did
   not foresee: `forms->clj` unwraps `CljRaw` by design, so on
   ClojureScript it wrote `1N` back as `1` and `0xFF` as `255` — 44 rows
   of the new test. The expander now keeps a number's wrapper when it is
   only printing (`:print-only`), on ClojureScript alone; the JVM's values
   print as Clojure reads them. What Clojure calls invalid stays invalid
   (`1/0`, `2r2`) though the host's reader reads it.
2. **H13 called private vars.** `cljs.reader/read-date` and `read-uuid`
   are private; the build warned and the tests passed. They are reached
   through `cljs.reader/*tag-table*` now (`71c909c`).
3. **D-9: the position is not the one the plan assumed.** P4-R5 said
   "phase, source and line"; the line `Compiler.load` reports for a
   form's own error is where the form *before* it ended, whitespace and
   commas skipped, a comment or a `#_` not — `LINE_BEFORE`. A `def`'s
   init is wrapped by the compiler's own `eval`, at the init's position
   and under the source's *name*; that half already matched, through the
   forms' metadata. The loop wraps the rest, and a lang says where a unit
   begins (`:unit-position`). 19 failing sources against `load-string`,
   five probes in G4 (12 of 20 rows failed before). `meme run` words the
   failure through `clojure.main/ex-triage`, identical to the host's text
   for the twin. 18 assertions in the repo's own tests expected the bare
   error. Babashka is unchanged: its loads do not wrap, and
   `bb meme run` still prints `Error: boom`.
4. **D-10: the name decides, and two paths did not know the name.**
   Measured: `Compiler.load` reads a conditional when the source *name*
   ends in `.cljc`, the REPL always, nothing else — and a discarded or
   quoted `#?` is refused like any other. The eval reader asks with
   Clojure's option, which un-retires `:read-cond` in exactly one use
   (`{:mode :eval :read-cond :allow}`); every other use is still
   refused. `run-file` computed its reader options before it knew the
   file, and a `--lang path.edn` lang is in no registry the runner could
   ask: both were found by the scars, not by reading. The transpile check
   reads the *output* (the CLI knows a lang only by its commands), so a
   `#?` in a string or a comment is text. One rule on both hosts, though
   Babashka reads `#?` in its own `.clj` files — which follows from D-11
   rather than from Phase 4's "each host is followed".
5. **D-11 leaves a question behind it.** Phase 4's P4-R4 made a top-level
   `#?@` read under Babashka as Babashka reads it (the branch, as one
   form), on the principle D-11 now declines for names. After D-10 it
   applies only to `.m1cljc`/`.cljc` sources. Whether to take it back was
   the owner's to say. **Taken back, 2026-12-08:** a top-level `#?@` that
   selects a branch is refused on every host. The scar in `ast.lower-test`
   now asserts the refusal under `bb test-portable` (it was `[[1 2]]`), and
   the `bb x.cljc` against `bb meme run x.m1cljc` row left G4 for a row
   that asserts the refusal: the two differ there, by decision.
6. **The adversarial review (`P7-R#`): eight findings, none severe; D-10
   and D-9's position rule held.** One independent reviewer on a snapshot,
   told what was already tested. It compared positions with `load-string`
   over 60 sources and three surfaces, the refusal of `#?` in 38 positions
   and by name over every extension, nested loads through the loader, the
   REPL against `clojure.main/repl`, and about 110 number tokens against
   `cljs.tools.reader`, and found those right. What it found wrong:

   **Fixed, each with a scar measured failing first.**

   - **P7-R1 — a missing namespace was reported at the loader's frame**:
     `at meme.loader/lang-load$fn$flush! (loader.clj:288)`. The exception
     was right; `ex-triage` names the first frame that is not Clojure's,
     and a replacement for `load` puts its own there. The loader takes its
     frames out of what a load throws. *The D-9 scar compared the CLI's
     text with the host's for a runtime error and a compile error, and not
     for the most common failure of all.*
   - **P7-R2 — a `ReaderException` raised by a form was `:execution`.**
     `Compiler.load`'s first catch clause is by type, not by what was
     being done: a program that `read`s malformed text is a read failure,
     at the inner reader's position, with the reader error's cause.
   - **P7-R3 — ClojureScript read `-0` and `-0N` as negative zero.** The
     47-token test compared with `=`, which does not tell them apart, and
     its comment said they were the same. `Object.is` now.
   - **P7-R4 — ClojureScript's form printers wrote `1.0` as `1`**, so
     `(/ 1.0 2)` came back a ratio. Older than D-8, and the same loss D-8
     closed for `1N` by the same argument; a float with no fraction keeps
     its token there. The D-8 entry's "the source is not rewritten" was
     false until this.
   - **P7-R5 and H12 — an upper-case radix.** The token gate took
     `[rR]` and the branches that read a radix took `r`: `2R101` was
     `Invalid number` on the JVM and 2 on ClojureScript, and D-8 had made
     `8R17N` — invalid — read as 8. Closed on every host, ahead of
     Phase 5; the `:H12` rule is deleted from G3.
   - **P7-R6 — a `.m1clj` prelude read its `#?` when the script was
     `.cljc`-hosted**: the string handler handed the prelude the script's
     options, and D-10 had made one of them a fact about a file.
   - **P7-R7 — `#inst` with no parser in `cljs.reader`'s tag table** was
     `Cannot read properties of null`, in tooling forms too (the H13
     follow-up called the lookup unconditionally). It is an unknown tag;
     and an unknown tag read for evaluation asks `cljs.reader`'s default
     parser, as the JVM asks `*default-data-reader-fn*`.
   - **P7-R8 — the program's own reader function's error was taken for
     the reader's**: a `:line` in its ex-data became the position, and the
     object a copy naming a `:file`. `*default-data-reader-fn*` is marked
     while a unit is read, and what it throws is the cause, untouched. A
     function in `*data-readers*` is still wrapped in the toolkit's
     `Tagged literal #t reader threw`, one level above where `load` has
     it; that is older and stays.
   - The example test runner lost the caret for a guest read error on the
     JVM, behind D-9's wrapper. It opens it.

   **Open, and older than these commits.**

   - **P7-R9 — `clojure -T:meme run` prints a second report after any
     failure**: `Execution error (ExceptionInfo) at meme.cli/cli-exit!`,
     which is how a `-T` tool's non-zero exit looks. It now sits directly
     under D-9's line. `bb meme run` does not have it.
   - Suspected by the reviewer and not run: a guest read error in a
     `require`d file is shown as `In ns/x.m1clj:` without the source line
     (the CLI slurps a classpath-relative path); a `--lang x.edn` whose
     symbol lives in a failing guest namespace reports `Error loading lang`
     around a `Syntax error macroexpanding`.

   After the fixes: JVM 1578/6354, e2e 92/498, CLJS 1201/4921,
   `bb test-portable` 200/918, `bb test-meme` 41 files.

## Contents

1. [Measured before planning](#measured-before-planning): the load-bearing facts, each checked.
2. [Eight invariants](#eight-invariants): the heart of the plan.
3. [The uncommitted diff](#the-uncommitted-diff)
4. [Phases and ordering](#phases-and-ordering)
5. [Per-phase detail](#per-phase-detail)
   - [The 2026-12-09 review](#the-2026-12-09-review): Phases A–E and G.
6. [Traceability](#traceability): every finding mapped to a phase.
7. [Open decisions](#open-decisions)
8. [Not in scope](#not-in-scope)
9. [Method](#method)

---

## Measured before planning

In the 2026-09 cycle, seven of the plan's assertions turned out false during
execution. The lesson recorded then: a plan written from design passes
encodes beliefs, not measurements. Every structural claim below was checked
against the working tree on 2026-09-27.

| # | Claim the plan rests on | How it was checked | Result |
|---|---|---|---|
| L1 | There are two complete readers: `m1clj->forms`, `clj->forms` and the vendor parity gate use build→lower; `run`, the REPL and the loader use `cst-reader` | Read `m1clj_lang/api.cljc:84`, `parser/api.cljc:78`, `stages.cljc:121`, `clj/run.clj:244`, `clj/repl.clj:31`, `test_util.clj:276` | **True** |
| L2 | The reader validated against Clojure (`vendor_cross_check`, 0 divergences) is the AST path, not the eval path | `test_util.clj:276` calls `clj-parser/clj->forms` | **True** |
| L3 | build→lower is fast enough to be the only reader | core.async `async.clj` (46 KB), 20 runs: parse 19.3 ms, cst-reader 4.2 ms, build+lower 7.0 ms; outputs `=` | **True**: +2.8 ms, about 12% of parse+read (20–25% re-measured in Phase 1; see Status) |
| L4 | Atoms (numbers, chars, regex, tags, `::kw`) are resolved in `lower`, not `build` | `lower.cljc:87-110, 263-266` | **True**: a branch never lowered is never resolved |
| L5 | The AST holds metadata as a child node (`CljMeta`), so any lowering recursion visits it | `lower.cljc:272` `lower-meta` lowers `:chain` | **True** |
| L6 | The parser already has a discard-transparent operand fetch | `parser.cljc:286-313` `parse-operand` with grammar `:transparent-nodes` | **True** |
| L7 | If `#_` fetches its operand with `parse-operand`, stacked discards need no special case | **Prototyped** in the scratchpad: replaced the ~30-line stacked loop (`parselets.cljc:125-157`) with a 10-line `#_` using `parse-operand`, loaded in memory | **True**: `[#_#_ a #_b c d]` → `[d]` (oracle `[d]`); `[#_ ;; keep\n #_ 1 2 3]` keeps the comment; all 8 cases re-read identical and format idempotently, with no build or printer change |
| L8 | The codebase already states the discard-as-trivia principle, for prefix operands only | `build.cljc:199-215` docstring of `attach-skipped-discards`: a discard child "shifts every key/value pairing … Trivia rides on the node and cannot disturb its siblings" | **True**. `without-discards` (`build.cljc:185`) is the patch needed where the principle wasn't applied |
| L9 | The expander is already innermost-first; C2 is only a legality flag not threaded through | `expander.cljc:142-149, 186, 275-283, 394-406` | **True** |
| L10 | Every eval path runs the final leftover-unquote check, so the flag can go | `stages.cljc:356` → `expander/expand-forms` → `check-no-leftover-unquotes!`; runner and REPL both reach it | **True** |
| L11 | Babashka's `clojure.main/repl` accepts a custom `:read` and maintains `*1`/`*e` | `bb -e` with a queue-backed `:read` | **True**: `3`, `4`, `ArithmeticException`. bb prints its own banner (see D-6) |
| L12 | There are four independent eval binding frames | `tools/run.clj:60`, `loader.clj:165`, `loader.clj:229`, `tools/repl.clj:172` | **True**. Each binds `*ns*` only (plus `*file*` in the loader) |
| L13 | The lexer's symbol rule is already Clojure's token rule; numbers and chars use whitelists | `lex.cljc:69-78` `symbol-char?` vs `:81-88` `number-char?` and `:187-201` | **True** |

**Designed but not prototyped** (a verification step is written into its
phase):
- parking a *trailing* discard on the close token;
- positions on bb forms being honoured by SCI;
- SQ expansion inside lowering matching today's expansions on the vendor
  corpus.

---

## Eight invariants

### I1 — One reader. Evaluation is a lowering mode, not a post-pass.

**First principle.** Clojure has one reader. The options change what it
*produces* (`:read-cond :preserve` vs `:allow`, `:features`), not *how it
reads*. meme-clj has two readers (L1), and the dominant bug class of all four
review cycles is the two disagreeing.

**Construction.**
- `source → CST → AST → lower` is the only read path. `cst_reader.cljc` (487
  lines) is deleted.
- `lower` takes a mode, and the two modes differ exactly where Clojure's
  reader takes an option:

| | `:tooling` (what `m1clj->forms` returns today) | `:eval` (what the runners consume) |
|---|---|---|
| `#?` / `#?@` | `ReaderConditional` records | the matching branch is selected **during lowering** (first feature in `:features`, else `:default`); unselected branches are never lowered |
| syntax-quote | `CljSyntaxQuote` records | expanded **during lowering**, bottom-up |
| numbers, chars, strings | notation wrappers (`CljRaw`) where tooling needs them | plain host values |
| unknown tag | `TaggedLiteral` | `*default-data-reader-fn*`, else `No reader function for tag` |
| positions | internal `:line`/`:col` | `{:line :column}` on lists, which is what `Compiler` reads |

**Why this is correct by construction.** Every eval-time transformation
happens inside the one AST recursion, where metadata is a child node (L5) and
an unselected branch is never visited (L4). There is no separate walker to
forget metadata, forget records, or resolve a branch it shouldn't.

**Deletes:**
- `cst_reader.cljc`
- the eval path's use of `walk-rc` (`stages.cljc:254-322`)
- the tree walk in `expand-syntax-quotes` (`expander.cljc:365-446`) for eval
- `CljRaw` in eval output

**Closes:** H1, C3, H11, H6, M2, M16, M17, M22, READ-14, AST-10/11/12, and the
forms side of H3.

**Gate:** the vendor parity gate (L2) becomes a gate on the eval reader too,
for free. Add G2 (metadata conservation) and G4 (load parity).

### I2 — A discard is trivia that carries a form.

**First principle.** `#_` is reader-transparent: Clojure reads the next form
in full (so errors in it are still errors), throws it away, and carries on as
if nothing were there. A discard is never a value, a child, a map key, a slot,
a head, or an argument.

**Construction.**
1. `#_` fetches its operand with `parse-operand`, like every other prefix.
   Stacking stops being a special case: `#_#_ a b` is `#_` whose operand `b`
   carries `#_a` (prototyped, L7).
2. `parse-until` and the top-level loop honour `:transparent-nodes` the same
   way. A discard is parked on the next real node. A trailing one goes on the
   close token (for a collection) or on the root's trailing trivia (at top
   level). One rule: *a grammar that declares a node transparent gets
   transparency everywhere an expression is fetched*.
3. As a result, `CljDiscard` never appears in `:children`, `:pairs` or `:form`.
   It lives only in trivia, which `attach-skipped-discards` already builds
   (L8).
4. `lower`, in both modes, lowers every discard payload it finds in trivia
   **for its errors** and then drops it. Anon-fn `%` collection walks those
   payloads, because Clojure counts `%` inside a discard.

**Deletes:**
- the stacked loop, `:extra-tokens` and `:discarded-forms` (`parselets.cljc:125-157`)
- `CljDiscard :stacked`
- the printers' N+1-marker code
- `without-discards` (`build.cljc:185`)
- `discard-node?` / `lower-discard!` / the discard branch of `lower-children`
  (`lower.cljc:52-80`)
- the `CljDiscard` filter in the `:anon-fn` branch (`build.cljc:363`)

**Closes:** H4, H5, M1, M4, C4 (via no-discard-in-children; verify), M2, the
`#(#_dead inc(%))` residual (D4), the discard half of H1, the "discard taken
as a form-shape slot" suspicion, and PARSE-10's `(#_x)`. R41 becomes true in
every position rather than most.

**Gate:** G1 (trivia and discard conservation).

### I3 — Every source character has exactly one owner. Source is never edited before parsing.

**First principle.**
- A lossless tier means the multiset of trivia items (comments, discards,
  whitespace runs) in the CST equals the multiset reachable from the AST.
- A node's leading trivia is the trivia of its **first token in source
  order**.
- Positions are only right if they index the text the user wrote.

**Construction.**
- In build, the leading token is the earliest of the node's own tokens by
  position, not a hand-ordered `(or token-tok open-tok (:ns node))`
  (`build.cljc:235`, and `node-pos` at `:33`, which carry the same wrong
  order).
- Where Clojure allows nothing between two tokens of one construct, the parser
  allows nothing either (Phase 5), so there is no second token whose trivia
  needs an owner:
  - `#?` must be followed directly by `(`;
  - `#:a` may be followed only by whitespace before `{`.
- Synthetic nodes own no tokens. The clj grammar's `#(` inner list currently
  re-uses the open and close tokens (`parselets.cljc:67-74`, `build.cljc:358`),
  the same guard `:bare-list` already has.
- Shebang and BOM are trivia tokens at offset 0:
  - The parser already recognises `#!` at 0 (`parselets.cljc:165-174`) and has
    a `bom-consumer`.
  - Printers re-emit root leading trivia.
  - `strip-source-preamble` / `split-source-preamble` (`stages.cljc:377-414`)
    and the CLI's re-attach step are deleted.
- An assertion in build, enabled in tests: trivia count in the CST == trivia
  count in the AST.

**Closes:** C1, M6, M13, and H4 together with I2. It also stops the class from
recurring: C1 survived four cycles because every gate compared forms, never
comments.

**Gate:** G1, plus the build-time conservation assertion running over every
corpus the test suite already parses.

### I4 — A printer changes notation only when nothing is lost.

**First principle.** The printer has one soundness seam today: `call-head-doc`
keeps a head's notation only if re-reading gives the same form. The same rule
applies to **every** notation choice.

**Construction** (in each sovereign printer):
- **One `collapsible?` predicate.** A notation rewrite that merges nodes
  (quote-tick, `~` `@` → `~@`, bare-paren collapse, metadata prefix) is legal
  only when the merged nodes carry no trivia. Otherwise the printer writes the
  explicit notation. Sites:
  - m2clj `printer.cljc:910, 1050-1060, 1087-1101`
  - m1clj `:851-857`
  - clj-lang `:524-531`
- **One metadata wrapper** that every plain-form child render passes through.
  The bindings-vector path (clj-lang `:312`, m1clj `:335`, m2clj `~:340`) and
  m2clj's quoted-list path (`:1212-1217`) currently go around it.
- **Refuse rather than emit text that re-reads differently.**
  - Delete the silent 10000-element truncation (`bounded-vec`, `:189-205`).
  - Align columns only when every key lays out flat within the width
    (`columnar-pairs-doc`, `:225-243`).
- **Emit trivia entries in their recorded order.** Comments and discards are
  currently emitted as separate groups; the L7 prototype showed a comment
  after an operand printed ahead of the parked discard.

**Closes:** C5, M7, M9, M10, M11, M12. C4 is closed by I2; this phase verifies
it.

**Gate:** G1 (conservation through format) and G2 (metadata survives
print→read).

### I5 — Evaluation is `clojure.core/load` with a different reader.

**First principle.** Users expect a `.m1clj` file to behave exactly like the
equivalent `.clj` file under `load`: the same dynamic-var isolation, `*file*`,
line numbers, starting namespace and REPL conveniences. `Compiler.load` pushes
thread bindings for `*ns*`, `*file*` (source path), the source name,
`*warn-on-reflection*`, `*unchecked-math*`, `*data-readers*` and
`*read-eval*`, and reads forms carrying `:line`/`:column`.

**Construction.**
- One `with-load-context`, derived from `Compiler.load`'s binding list (the
  portable subset on bb). It replaces the four frames (L12) and is used by
  `run-file`, `run-string`, the loader's `load` and `load-file` branches, CLI
  `run` and the REPL.
- CLI `run` calls `run-file`, not `run-string` on slurped text, so `*file*`
  and the deprecation warning come for free.
- The starting namespace is `user` on every host.
- Positions come from I1's eval lowering.
- The REPL **is** `clojure.main/repl` with a guest `:read` (L11). `input-state`
  becomes that `:read`'s completeness test. `*1`/`*2`/`*3`/`*e`, the standard
  bindings and `:caught` come from the host.
- CLI arguments after the script path become `*command-line-args*`; they are
  no longer parsed as runner options.

**Deletes:**
- three of the four binding frames
- the REPL's hand-rolled eval loop
- the prompt rewriting that hid H7 (`tools/repl.clj:180`)
- the `lang-opts` pass-through of unknown flags to the runner (`cli.clj:711-713`)

**Closes:** C6, H3 (compiler side), H7, M19, M24, M25.

**Gate:** G4 (load parity).

### I6 — Each fact is stated once.

**First principle.** Each finding below comes from a fact written down twice
that drifted.

| Fact | Today (stated twice, drifted) | After (stated once) |
|---|---|---|
| **Token boundary** | symbols use Clojure's rule (`symbol-char?`); numbers and char literals use whitelists (L13) | every atom token is a maximal run of token characters, classified afterwards; a malformed token is an error, never two forms |
| **Number grammar** | the whole-token gate accepts `[rR]`; the dispatch regexes know only `r` | Clojure's `intPat`/`ratioPat`/`floatPat` with capture groups; the gate *is* the dispatch, anchored for ClojureScript |
| **Line terminators** | comments stop at U+2028; `format-error` uses `split-lines`; the scanner uses a third set | one set, used by comment termination, positions and `format-error` (decision D-2) |
| **Incompleteness** | inferred in two places from "node has no `:close`" (`cst_reader.cljc:74-81`, `build.cljc:41-46`), so a missing opener or a stray closer is read as "incomplete" | decided only where the parser meets EOF inside an open construct; anything else is an error at the offending token, with its raw text |
| **Unquote legality** | an `:inside-sq` flag threaded by hand through ~10 call sites, 7 of them missed | the flag is deleted; unquote records are always preserved during expansion; the one final leftover check (L10) is the only error site |
| **Features** | one keyword, `:platform` | a feature set: `#{:clj}` on the JVM, `#{:bb :clj}` on bb, `#{:cljs}` on ClojureScript; `:platform` stays as sugar |
| **Extensions** | a string swap, `swap-ext` (`cli.clj:112`), plus a hard-coded search list in the loader (`loader.clj:65`) | a table in the lang map (guest ext → host ext, platform); transpile, build and loader search order all derive from it; output paths derive from the `ns` declaration |

**Closes:** C2, H2, H6, H8, H9, H12, M14, M15, M20, M21, M26, and the
PARSE-8/9/10 and READ-12/13 lows.

**Gate:** G3 (host differential tables), which runs the token space against
the oracle on both platforms.

### I7 — Where the host already has a semantic, delegate to it.

**First principle.** "No `read-string` delegation" is a design decision about
the *reader*, and it stays. Value construction and validation that the host
exposes as a plain function are not reading, and re-deriving them is where
parity breaks.

**Construction:**

| Fact | Delegate to |
|---|---|
| Record literals (JVM) | resolve the class and call its static `create` (map form) or constructor (vector form), as `LispReader` does, respecting `*read-eval*`. bb, where records aren't classes, keeps the var lookup with demunge candidates. |
| Duplicate keys and elements | the host's checking constructors (`PersistentArrayMap/createWithCheck`, `PersistentHashSet/createWithCheck`; on ClojureScript a count comparison). NaN-correct by construction. |
| Regex (ClojureScript) | `re-pattern`, which honours leading `(?i)`, and host printing of `.flags` |
| `#inst` (ClojureScript) | `cljs.reader`'s validated timestamp parser (part of ClojureScript itself; no new dependency) |
| `resolveSymbol` | a line-by-line transcription of Clojure's rules: the `ns == null` guards, the interior-dot rule, fresh `foo#` only |
| `#'` on a non-symbol | reads as `(var x)`, as in Clojure; the compiler rejects it later |

**Closes:** H10, H13, M5, M18, M23, SQ-7, DIFF-6.

### I8 — Every invariant has a conservation gate, written first.

These gates would have caught each class the first time. Each is a
characterization test. Rows asserting known-bad behaviour are tagged with the
finding id, as in the 2026-09 Phase 0, and the phase that fixes them flips
them.

| Gate | Asserts | Corpus |
|---|---|---|
| **G1 trivia conservation** | comment count, discard-marker count and forms unchanged through `format` / `to-*` in every guest, at several widths; the build-time trivia count assertion (I3) | vendor + repo sources, plus the printer reviewer's mutation generator (a comment and a `#_` inserted at every token boundary) |
| **G2 metadata conservation** | print → read with random metadata at random positions is metadata-equal; metadata containing `#?`, `` ` `` and `0xFF` survives eval with host values | test.check generator (JVM) + a CLJS subset |
| **G3 host differential** | a generated token table against `read-string` (JVM) and against `cljs.tools.reader` / `cljs.reader` (ClojureScript), both of which ship with ClojureScript; the whole table, not samples | numbers × terminators × case, chars, strings, keywords, symbols, namespaced-map prefixes, tags |
| **G4 load parity** | the same `.clj` fixture through `clojure.core/load` and through the clj-lang runner: `(meta #'f)` `:line`/`:file`, dynamic-var state after load, `*ns*` afterwards, results, error line in a compile error | a small fixture set, one per I5 clause |
| **G5 no vacuous passes** | the vendor gates fail on an empty corpus (T1); `fuzz-ci` fails when a target doesn't run (T2) | — |
| **G6 structural differential** (added after Phase 1) | the eval path's reading of generated sources equals `clojure.core/read`'s: structure, types, user metadata, `#?`/`#?@`, syntax-quote, `#()`; clj and m1clj columns | fragments × contexts, alone and in pairs, plus written rows |

---

## The uncommitted diff

**Recommendation: commit it as a checkpoint now, with three small corrections.
Then Phase 2 replaces its mechanism and keeps its tests.**

Why commit:
- It removes live data loss today: `[#_#_ 1 2 3]` → `[#_2 3]` on disk.
- Six of its tests fail at HEAD and pass now.
- Those tests are behavioural (text in, text and forms out), so they carry
  over unchanged to the I2 representation. They become Phase 2's
  specification.

The `:stacked` field is transitional. Phase 2 deletes it along with the
parselet's stacked loop, and L7 shows the tests still pass with that field
empty.

Corrections before committing:
1. Add `:stacked` to `child-bearing-keys` (`nodes.cljc:209`). This is M3, one
   line.
2. Move the "keep me" comment in `emit_test.cljc:1147` in front of the first
   operand, so the assertion fails at HEAD (T3).
3. Narrow R40, R41 and the CHANGELOG entry to what is true at this commit:
   - H4 (a comment between the markers) is still lost;
   - M1 (discards after a prefix operator) is not validated;
   - M2 (guest `#()` discards) differ between paths.
   Record all three as closing in Phase 2 (D3).

The alternative is to hold the diff and fold it into Phase 2. That avoids
committing code scheduled for deletion, at the cost of leaving the data loss
live on `main` until Phase 2 lands. See decision D-1.

---

## Phases and ordering

| Phase | Invariant | Findings (primary) | Size | Depends on |
|---|---|---|---|---|
| **0** | Checkpoint, gates, independent principled fixes | the diff; G1–G5; C1 (first-token rule); C2 (delete `:inside-sq`); H8, M20, M21 (extension table); T1, T2, T3 | M | — |
| **1** | I1a: one reader | delete `cst-reader`; `step-read` = build → lower `:tooling`; M5, M8, AST-10/11/12 | M | 0 |
| **2** | I2 + I3: transparent discards, one owner | H4, H5, M1, M2, M4, M6, M13, C4 (verify), D4 residual | L | 1 |
| **3** | I1b: eval is a lowering mode | C3, H6, H11, M16, M17, M22, H3 (forms), READ-14 | L | 1 (2 recommended) |
| **4** | I5: evaluation is `load` | C6, H3 (compiler), H7, M19, M24, M25 | M | 3 |
| **5** | I6: lexing stated once | H2, H9, H12, M14, M15, M26, lexical lows | M | 1 |
| **6** | I7: host delegation | H10, H13, M18, M23, SQ-7, DIFF-6 | S–M | 1 |
| **7** | I4: lossless notation | M7, M9, M10, M11, M12 (C5 closed in Phase 2) | M | 2 |
| **8** | Docs, tests, CI | D1, D2, D4, the DOC/TEST/CI lows, the RT lows | S | all |

Added 2026-12-11 for `doc/review-2026-12-09.md`, executed in the order listed,
ahead of Phases 5, 7 and 8, which also take the review's lexer, printer and
docs findings:

| Phase | Concern | Findings (primary) | Size | Depends on |
|---|---|---|---|---|
| **A** | Data safety and the hang | W1, W9, W2, W37 | S | — |
| **B** | The fuzz gate | W3, W54 | S | — |
| **C** | Formatter defects | W4, W5, W20, W16, W6 | M | B |
| **D** | CLI and runtime | W41, W44, W8, W38, W7, W36, W39, W40, W42, W43, W45, W35, V5 | M–L | A |
| **E** | Reader and AST parity | W10–W14, W21–W29, W32, W53 | M | B |
| **G** | Release and ecosystem | W61, W62, W64 (W60 waits on D-18) | S | outward: each step needs the owner |

Why this order:
- **Gates go first.** They measure blast radius, and each later phase proves
  itself by flipping the rows tagged with its findings.
- **Two criticals land in Phase 0,** C1 and C2, because each fix is already
  the principled one and is independent of the architecture: the first-token
  rule, and deleting a flag. They are not patches that a later phase undoes.
- **One reader precedes transparent discards,** so the CST shape change in
  Phase 2 has one consumer (build), not two.
- **Transparent discards precede the printers,** because C4 then closes by
  construction, and printer work shouldn't chase a representation about to
  change.
- **Eval lowering precedes the load context,** because positions (H3) come
  from lowering.
- **Phases 5, 6 and 7 are independent of each other** and can go in any order
  once their dependency has landed.

With that order, every critical is closed by the end of Phase 4.

---

## Per-phase detail

Every finding gets a scar test in the file the root CLAUDE.md table assigns,
**measured failing against the unfixed source before being kept**. Every
phase ends with all five tiers green:
- `-J-Xss4m -X:test`
- `-X:e2e`
- `bb test-cljs`
- `bb test-portable`
- `bb test-meme`

Every phase ends with an adversarial review of its own diff.

### Phase 0 — Checkpoint, gates, independent principled fixes

1. **Checkpoint** the diff with the three corrections above. Commit subject:
   "Keep every stacked discard and read what a discard holds".
2. **Gates G1–G5** as characterization tests:
   - G1 and G2 go in `test/meme/` (cross-lang).
   - G3's JVM table goes in `meme/tools/clj/resolve_test`; its ClojureScript
     table goes in a `.cljs`-only namespace under the cljs-test dirs.
   - G4 goes in `test/e2e/`: it needs a fresh JVM per case, as the
     embedder-registration test does.
   - Known-bad rows are tagged with finding ids.
   - Promote the reviewers' harnesses. They were written into the review
     session's temporary scratchpad (`ast/`, `printers/`, `read/`, `sq/`,
     `parser/`; about 75 scripts), so copy them out or rewrite them from this
     description. What exists:
     - `ast/diff.clj`: 8.4k inputs × 3 grammars
     - `printers/`: the mutation fuzz
     - `read/`: the 60k-token differential
     - `sq/`: 151 syntax-quote rows and 55 reader-conditional rows
3. **C1: the first-token rule.** Order `node-pos` (`:33`) and `leading-tok`
   (`:235`) by token position. Add the trivia-count assertion. The G1 rows for
   C1 flip: 40 comment lines in 13 files (measured; the review said 14).
4. **C2: delete `:inside-sq`.** In `expand-syntax-quotes`, the `unquote?` and
   `unquote-splicing?` branches (`expander.cljc:394-406`) always preserve,
   recursing into `:form`. Remove the flag at `:186`. The only error site is
   `check-no-leftover-unquotes!` (`:448`).
   - Tests: the `defconst` / `~~v` macro-writing macro, `once-only`, and
     `` `(a `(b ~(inc ~d))) `` in list, vector, map and set.
   - Keep the top-level `~x` error as a scar; only its message changes.
5. **H8, M20, M21: the extension table in the lang map.** `swap-ext` and the
   loader search order both derive from it. Transpiling a single file takes
   its output path from its `ns` form. Fix `cli_test.clj:57-60`, which pins
   the wrong mapping.
6. **T1:** add a `pos? total-files` guard. **T2:** `fuzz-ci` checks that the
   jar exists and treats a non-crash nonzero exit as a failure.

**Exit:** tiers green, C1 and C2 closed, gates in place with their known-bad
rows.

### Phase 1 — One reader

1. **Close the known lower-side gaps first.** The AST reviewer's harness
   enumerated every divergence between the two paths; the eval path is about
   to start using lower's side. Re-run on the Phase 0 tree it finds 2,119
   divergences in 47 classes (8.4k inputs × 3 grammars × 2 resolver
   settings), and they reduce to these causes:
   - **`#?@` in a map (P1-1, READ-14, AST-12).** Build rejects
     `{#?@(:clj [:a 1])}` as odd. Its entry count is unknown until a
     platform is chosen, so build stops checking parity where the map holds
     a `#?@`, and lower builds the `CljDeferredMap` the CST reader builds —
     one rule for tooling output and eval input until Phase 3 splices during
     lowering. Materializing one drops its position keys (READ-14), and
     `lower-meta` already rejects one in metadata (AST-12).
   - **M8** (end-of-input position): the parser's end-of-input error node
     has no token, so the CST path prints no position and the AST path
     `(line 1, col 1)`. It gets a zero-width token at the end of input.
   - **AST-10:** lower the metadata chain outermost first, each entry
     validated as it is lowered, then the target — Clojure's `MetaReader`
     order: `^{:a 1 :a 2} {:b 1 :b 2}` is a duplicate `:a`, and
     `^42 {:b 1 :b 2}` a metadata error.
   - **M5:** make `find-duplicate` NaN-safe. Worse than reported: a single
     `##NaN` in a set or as a map key crashes. Clojure accepts one and
     rejects two as a duplicate key. After this phase lower holds the only
     copy; Phase 6 moves it onto host constructors.
   - **AST-11** is the other way round: the AST path keeps a syntax-quote's
     position inside `#()` and the CST path drops it (772 of the 2,119).
     Deleting the CST path closes it; a scar pins the AST side.
   - **H1** (`%` inside metadata, or inside a discard within the body's
     calls, counts toward `#()` arity) and the positions of prefixed-delimiter
     nodes (C1's first-token rule) are right on the AST path already. A
     discard written directly in the `#()` body is not: build drops it before
     arity is counted — the drop that is D4 — so that case waits for Phase 2.
2. **`step-read` becomes** `(ast-lower/ast->forms (cst->ast cst opts) opts)`.
   - The runner and REPL keep composing the eval stages for now; Phase 3
     replaces them.
   - The stage walkers that borrowed `cst-reader/find-duplicate` and
     `canonical-key` (`stages.cljc:251-304`) use lower's.
3. **Delete `cst_reader.cljc`.**
   - Migrate `cst_reader_test` and the oracle-pinned rows of
     `ast/equivalence_test` (which compared the two readers) to a new
     `meme/tools/clj/ast/lower_test.cljc`.
   - Swap it into `bb test-portable` so the bb tier doesn't lose coverage
     (the bb tier only runs `.m1clj` examples and this list, so a `.cljc` regression is otherwise invisible there).
   - Update the CLAUDE.md namespace and test tables.
4. `clj->forms` starts throwing `deprecated-opt` on `:read-cond`, like its
   siblings.
5. **Verify:** READ-14 flips, and H1 for `%` in metadata and in discards
   within calls. `vendor_cross_check` stays at 0 divergences. Every
   divergence class the harness found is accounted for by a row above.
   Re-measure L3.

### Phase 2 — Discards are transparent; every token has one owner

1. **`#_` uses `parse-operand`** (the L7 prototype, promoted). Delete the
   stacked loop, the `:extra-tokens` / `:discarded-forms` keys, `CljDiscard`
   `:stacked`, its `-children`/`-rebuild` special case, its
   `child-bearing-keys` entry, and the printers' N+1-marker rendering.
2. **`parse-until` and the top-level loop honour `:transparent-nodes`.**
   - Park a discard on the next real node under `skipped-key`.
   - Park a trailing discard on the close token.
   - At top level, park it on the root's trailing trivia.
   - **Verify step:** this is designed, not prototyped. Parking on the close
     token needs build to carry the payload into `:close-trivia` as
     `{:type :discard …}` entries, and all three printers to render those
     entries. The comment branch of close-trivia already exists (from the C3
     close-trivia work).
3. **Build and lower.**
   - `CljDiscard` appears only in trivia.
   - Delete `without-discards` and the discard filtering in `lower-children`,
     `ast->forms` and the `:anon-fn` branch.
   - `lower` gains one `lower-trivia-discards!`, called for every node in both
     modes: it lowers each payload for its errors, then drops it.
   - Anon-fn `%` collection walks the payloads.
4. **Remaining ownership.**
   - Guard the clj `#(` synthetic list (M6).
   - Make shebang and BOM root trivia, and delete the preamble strip/split and
     the CLI re-attach (M13). Line numbers after a `#!` line become right by
     construction.
5. **Printers:** render trivia entries in recorded order (I4's last bullet).
   It lands here because this phase changes what trivia holds.
6. **Verify:**
   - Every stacked-discard test from the checkpoint still passes.
   - G1 is fully green.
   - C4 (`quote(#_ a)`) prints as `quote(#_ a)`, because the call now has zero
     arguments.
   - `#(#_dead inc(%))` round-trips (the D4 residual).
   - `[#_#_ a #_b c d]` → `[d]`.
   - `#(#_%2 vector(%1))` has arity 2 on every path.
   - `@#_ #{1 1} z` and `'#_ ::nosuch/k z` are errors, as in Clojure (R6).
   - G6's M1, H5 and D4 rules explain no rows; delete them.

### Phase 3 — Evaluation is a lowering mode

1. **`lower` takes `{:mode :tooling|:eval, :features #{…}}`,** with the
   defaults as in the I1 table. Branch selection, `#?@` splicing into the
   parent, syntax-quote expansion (call the expander's single-form
   `expand-sq` on the lowered inner form), plain values, tag resolution and
   list positions all live in the per-node lowering functions.
   - Eval mode splices a `#?@` into its map during lowering and never builds
     a `CljDeferredMap`. Tooling mode keeps building one (Phase 1), unless
     this phase decides to return to Clojure's `:preserve`, which rejects
     `{#?@(:clj [:a 1])}` as odd — at the cost of `meme format` refusing a
     file Clojure's `:allow` reads.
   - Tooling mode's syntax-quote expansion (`forms->clj`) quotes a
     conditional, or a deferred map, whole (R2). Decide whether to push the
     expansion into each branch instead, which evaluates as the source does;
     a `#:ns{…}` whose keys qualify after the splice is the case to solve.
2. **Feature-key validation happens in build,** because it is syntactic and
   Clojure checks it at read time: a key must be a keyword, and `:else` is
   reserved (M16).
3. **A no-match RC as the operand of a prefix** gets an explicit error (M17b,
   decision D-3). The matching case (M17a: `^#?(:clj String) s`, `#'#?(:clj v)`)
   is right by construction, because lowering the child selects the branch
   before the parent validates it.
4. **On ClojureScript in `:tooling` mode,** a JVM-only literal lowers to a
   notation wrapper instead of throwing. This is the tooling half of H11; the
   eval half is closed by never lowering unselected branches.
5. **The runner, REPL and loader** compose `step-parse` → eval lowering. The
   public `step-evaluate-reader-conditionals` and `step-expand-syntax-quotes`
   stay as documented form-level compatibility functions (decision D-4).
6. **Verify:**
   - Every eval expansion equals today's on the vendor corpus and on the
     reviewers' 151-row syntax-quote table, apart from rows tagged with a
     finding this phase fixes.
   - C3's three shapes, H6's `#?(:bb …)`, H11's `#?(:cljs #inst "bad" :clj 2)`
     → `2`, and M22 all flip.

### Phase 4 — Evaluation is `clojure.core/load`

1. **`with-load-context`** in `meme.tools.run`, one list derived from
   `Compiler.load`. On bb, bind the subset SCI honours. Replace the four
   frames (L12).
2. **CLI `run` goes through `run-file`,** and `*command-line-args*` receives
   everything after the script path (M19, M24). Bind `user` as the starting
   namespace (H7).
3. **REPL:** `clojure.main/repl` with `:read` built on `input-state` and the
   unit splitter, plus `:prompt` / `:need-prompt`. Suppressing bb's banner is
   decision D-6. Delete the hand-rolled loop and the prompt rewrite.
4. **Verify:**
   - G4 is green: `(meta #'f)` has the source line and `:file`; after
     `set!(*unchecked-math* true)` in a guest file, the caller's value is
     unchanged; a compile error names `file:line:col`.
   - **Verify step:** SCI honours `:line` metadata on forms for bb error
     locations. This is designed, not measured.

### Phase 5 — Lexing is Clojure's, stated once

1. **One token rule** (`lex.cljc`):
   - Numbers consume a maximal `symbol-char?` run and are classified
     afterwards; delete `number-char?`.
   - A char literal is `\`, one character, then a token continuation, then
     name validation. (`\a#!c` and `[\a#_x]` are one invalid token each, as
     in Clojure; today the literal ends at the `#` — Phase 2 review.)
   - Symbols and keywords validate the whole token, rejecting `a::b`, `:a/1`
     and `::a:`.
2. **One number grammar** with capture groups (`resolve.cljc:195` and the
   branches at `:261-272, :343, :386`). G3's uppercase-`R` rows flip on both
   platforms.
3. **One line model** (decision D-2): `consume-comment` (`:109`), the
   scanner's line starts (`parser.cljc:60-84`) and `source-context`
   (`errors.cljc:19`) all call it.
4. **Incompleteness only at EOF:**
   - `nud-prefixed-delimited` (`parser.cljc:354-371`) raises an error at the
     token when the opener is missing and input remains (H9).
   - `parse-expr` raises "Unmatched delimiter" with the raw character at a
     stray closer (`:494-513`) (M15).
   - `(` at EOF is incomplete (PARSE-10).
   - `[#_]` and `f(#_)` are an error at the closer, as Clojure reports the
     stray `]`, not incomplete (Phase 2 review).
   - Delete both `check-closed!` inferences.
5. **Clojure-parity lows** (decision D-5):
   - `#!` as a comment mid-file (done in Phase 2, with M13)
   - `#^` as metadata
   - `##` followed by trivia
   - rejecting `#nil`/`#true` tags and `#<`
   - strict string escapes
6. **From the 2026-12-09 review:**
   - W15, with item 3: G3 first gains a column read the way a load reads
     (`LineNumberingPushbackReader`). Then a raw `\r\n` or lone `\r` inside
     a string or regex token becomes `\n` in `:mode :eval`, as Clojure's
     load paths make it; tooling keeps it, as `read-string` does.
   - W30: a token whose first character, after an optional sign, is a
     non-ASCII digit (`Character/isDigit`) is `Invalid number`.
   - W31 (decision D-12): U+2007, U+202F and U+00A0 read as Clojure reads
     them, as symbol constituents. This ends the U+00A0 rejection and
     flips the scar at `scan_test.cljc:817`. The rest of `invisible-char?`
     is outside D-12 and is not changed.
   - W33: a regex at EOF ending in an odd run of backslashes is
     unterminated, `:incomplete`.
   - W34, with item 4: the innermost unclosed opener is the one reported.
   - W51: octal escapes are read by index, not by copying the rest of the
     string.
   - W52: one depth guard, with a position.
   - W65, found by the Phase B fuzzing: `#` followed by a character above
     U+00FF. The JVM's `read` throws (`ArrayIndexOutOfBoundsException`, its
     dispatch table has 256 entries); `cljs.tools.reader` reads a tag. Each
     platform reads it as its host does, and the fuzz rule goes.
   - W49's `resolve-number` branches and `saw-slash` go with item 2.
   - W76, from Phase E's review: a character literal's token runs as
     `LispReader`'s does, and a digit in one or in a string's octal escape
     is any digit `Character.digit` takes. `\u+041` reads as two forms, `[\u 33]`, where Clojure
     says `Invalid digit: +`; `\u٣٣٣٣` reads as `\u` and a symbol, where
     Clojure reads `\㌳`, and `\o١٢` likewise. `"\1٣"` reads as
     `"\u0001٣"`, Clojure's `"\u000b"`, and `"\٣"` is refused, Clojure's
     `"\u0003"`. W13 measured a string's `\u` only.
   - W78, found with W77 ("After the push", Phase E): `` `Foo/3 `` and
     `` `a/b/3 `` throw in Clojure, `ClassNotFoundException: Unable to
     resolve component classname: Foo`, because `resolveSymbol` asks
     `HostExpr.maybeArrayClass`, which looks the component up.
     `host-resolve-symbol` quotes the symbol as written. To match, the
     resolver looks a class up at read time, which it does not do today
     ("to look a class up is to load it"); Clojure looks it up without
     initialising it (`classForNameNonLoading`). That choice comes first.

### Phase 6 — Host delegation

Implement the I7 table:
- Records: `resolve.cljc:555-565` (H10).
- Duplicate checks: host constructors, replacing lower's `find-duplicate`
  (M5 is final here). A key compares through its notation at every depth:
  `{[\A] 1 [\u0041] 2}` and `#{{:a 0xFF} {:a 255}}` are duplicates in
  Clojure, and today lose an entry (Phase 1 review).
- ClojureScript regex: `resolve.cljc:448` and `values.cljc:10` (M23).
- ClojureScript `#inst`: `resolve.cljc:605` (H13).
- `default-resolve-symbol`: `run.clj:48-52` (M18) and the `__auto__`
  exemption at `expander.cljc:211` (SQ-7).
- `#'` on a non-symbol (DIFF-6).

Each change gets its G3 rows.

### Phase 7 — Printers change notation only when lossless

Implement I4 in each printer separately (sovereignty):
- `collapsible?` at the collapse sites: M7. (C5 closed in Phase 2: m2clj
  collapses a quote only when nothing written around it is lost.)
- The metadata wrapper at the two bypassing paths: M11, M12.
- Flat-only alignment: M9.
- No truncation: M10.
- Metadata under a position key: the form printers drop `^{:line 5}` and
  `^{:file "a"}` because `strip-internal-meta` cannot tell the user's
  `:line` from the reader's (Phase 1 review). G2 excludes those keys from its
  generator; the fix includes them.
- From the 2026-12-09 review:
  - W17: a Var as a call head is spelled `var(ns/name)(…)`, in both
    M-expression printers.
  - W18: m2clj collapses `quote` to `'` only when the `quote` symbol carries
    no user metadata.
  - M10's sharper trigger: the printers bind `*print-length*` and
    `*print-level*` to nil around their `pr-str` fallbacks; a REPL that set
    `*print-length*` truncates small calls today.
  - W19 waits on decision D-16 (display width).
- **Verify:** G1 and G2 are fully green.

### Phase 8 — Docs, tests, CI

1. **Docs:**
   - D1: remove `:parser` (decision D-7), from PRD PL6 and `registry.clj:150-160`.
   - D2: `language-reference.md:471`.
   - D4: record whatever residual remains, if any.
   - DOC-5 to DOC-12.
2. **Tests:** TEST-2 (`test-meme` loads every built-in lang; fails on an empty
   corpus), TEST-3 (`errors_test.cljc:45-62`).
3. **CI:** CI-2 (`test-all` includes `test-portable` and `-J-Xss4m`), CI-3
   (instrument `clj_lang.**`).
4. **RT lows:**
   - `format --check --stdout` exit code
   - `to-m1clj --lang`
   - a bare `Error:` on a bb NPE
5. **SQ-8:** the stage contract checks values, not only key presence.
6. Retire this plan and the review to git history once complete, the pattern
   set at `7344ba2`, and repoint any reference to them at the commit.
7. **From the 2026-12-09 review** (lands before item 6):
   - Docs: W46 (the ClojureScript claim), W47 (the glossary's
     `bb meme run foo.clj`), W48 (stale statements), `-X:meme` from W7,
     the `--lang` trust model from W40, W63 (m2clj's space hazard, decision
     D-15: documented, no reader warning), and V6 (a guide to building a
     guest language; `api.md` for `m2clj-lang.api`, `meme.tools.parser`,
     `meme.tools.render`).
   - W58: `CLAUDE.md` keeps architecture, invariants, commands, glossary and
     test placement; the per-namespace paraphrase that docstrings and
     `api.md` hold goes (I6).
   - W57 (decision D-17): source comments state the behaviour they protect,
     without finding ids; test names keep their ids, and each test
     namespace points at the commit that holds the retired plan and
     reviews.
   - W49 (decision D-20): delete `whole-record-data?`; the unused parser
     factories step over transparent nodes (`parse-operand`) and get tests,
     as toolkit surface; the `forms.cljc` `#()` family is deprecated.
   - W50: the stale comments.
   - W56: the deploy job checks the tag against `version.txt`.
   - W59: `bb bench` (reader and canon format against `clojure.core/read` on
     malli's `core.cljc`), its baseline in the PRD's known limits; no target.
   - G1's two gaps from Phase C's review: a file with one refused head is
     checked form by form, so the rest of it is not exempt; and a writer row
     runs through the CLI's `finish-output`, which drops a BOM and a shebang
     from a converter's output and decides the trailing newline.
   - W73, from Phase D's review: a binding vector's broken-off row is
     indented at the body's indent plus one, not under `[`
     (`(let [aaaaaaaaaa             1\n   bbbbbbbbbbbbbbbbbbbbbb 2 …`). It is a
     fixed point of canon, so G1 cannot see it; a layout test pins the
     column.

### The 2026-12-09 review

`doc/review-2026-12-09.md` read every subsystem line by line and found 64
findings, W1–W64: two high, fourteen medium, the rest low. None is in an
invariant this plan already enforces; they sit where the tool meets the file
system and other locks, in the printers' option plumbing and performance, and
at a few seams a macro can observe. Phases A–E and G below take them, with
V4–V6 of the 2026-12-07 review; the lexer, printer and docs findings join
Phases 5, 7 and 8.

The method is this plan's: each phase first closes the gate blind spot that
let its findings through (I8, W55); every finding gets a scar measured
failing first and a commit of its own; every phase ends with the five tiers
green — and `bb fuzz-ci` from Phase B on — and an adversarial review of its
diff. Each printer fix lands in every printer copy in one commit, its scar
run against every guest.

#### Phase A — Data safety and the hang

1. **One directory walker for the CLI** (W1, W9). It recurses with
   `.listFiles` and never descends a symbolic link (`Files/isSymbolicLink`,
   available on Babashka); a link met during a walk is skipped with a note
   on stderr, and a path named on the command line is taken as given.
   `delete-tree!` unlinks a link instead of entering it. It replaces the
   three `file-seq` walks: `find-files` (`cli.clj:37`), `delete-tree!`
   (`:87`) and `build`'s scan of the stage directory. e2e scars: a link
   inside `target/m1clj` leaves its target intact; a link out of a formatted
   tree is not touched; two self-links terminate.
2. **No lazy entry points** (W2). Both guests' `delay`s over
   `requiring-resolve` go; `:run` and `:repl` call `requiring-resolve` per
   call. It still yields the Var, so `with-redefs` holds, and it takes
   `REQUIRE_LOCK` only while the namespace is unloaded: one lock, in the
   host's order. The root `CLAUDE.md` paragraph on the delay changes with
   it. e2e scar in a fresh JVM: the two-thread repro for both guests under a
   timeout, with the `.clj` twin as its control.
3. **Re-hooking keeps the original** (W37). `install!` captures
   `original-load` only from the uninstalled state; going back in after a
   `with-redefs` restores the loader and keeps the original it holds.
4. Concurrency on `install!` leaves "Not in scope": W2 is a concurrency
   defect, so the loader tests gain a two-thread `require` stress.

Corrections measured while executing Phase A, most from its adversarial
review (eight findings, none a regression):

- **Item 4's stress caught nothing.** It passed on the code before W2:
  `m1clj-lang.run` is loaded in the test JVM, so `requiring-resolve` never
  takes `REQUIRE_LOCK` there, and a deadlock would have left the lock held
  and hung the suite. Deleted. W2's scar is the fresh-JVM one, which times
  out on the old code.
- **The links note** named a link to a directory the same run reads, and
  links to files no command reads (`README.md` in a `.m1clj` run). It now
  names a link only when it could hold input (a directory, or a file the
  command's extension test keeps) and its target lies outside what the run
  reads.
- **An unreadable directory** was skipped without a word, before Phase A and
  after: a `format --check` gate passed having checked none of it. It is now
  an error on stderr, counted in the summary, and the run exits 1.
- **A file link inside a walked directory is skipped**, as a directory link
  is. Before Phase A it was read: a `format --check` gate over a tree holding
  `src/s.m1clj -> ../shared/s.m1clj` failed and now passes, the link named
  on stderr. Reading it would let `format` rewrite a file outside the tree,
  the W9 case. `find -type f` agrees; `gofmt` reads such a file. Recorded
  here so the owner can revisit it; `doc/api.md` states the rule.
- **W66, recorded:** W37 closed the re-hook path only. `install!` from the
  uninstalled state still takes whatever the var holds as the original, and
  there a `with-redefs` stand-in cannot be told from a patch installed
  before the loader. After `uninstall!` with a delegating patch over the
  loader, or `uninstall!` then `install!` inside the scope, the stand-in
  stays the loader's delegate once the scope ends. Phase D item 15.
- **W67, recorded:** `transpile` writes through a link inside its output
  directory: `target/m1clj/demo -> elsewhere` replaced `elsewhere/core.clj`.
  `build` deletes its stage first and is not affected. It goes with V4,
  under deferred decision D-19.
- The W2 scar left two temporary directories per run; it removes them. The
  self-link scar matched `1 file(s) checked` as a substring, which
  `11 file(s) checked` satisfies; it matches the line.

#### Phase B — The fuzz gate

1. **W3:** both sides of `cross-check` resolve `::kw` against one namespace,
   passed explicitly, `user` by default.
2. **W54:** a JVM test in `-X:test` runs every seed through every target's
   function without Jazzer, so a broken harness fails the ordinary suite; a
   CI job runs `fuzz-build` and `fuzz-ci` at about a minute per target. The
   2026-05 deferral in "Not in scope" ends.

Corrections measured while executing Phase B:

- **`forms-to-clj` compared auto-gensyms literally.** `forms->clj` and
  `expand-forms` each mint their own, so every syntax-quote holding `x#`
  failed the target, a seed among them. It uses the cross-check's gensym
  rule (`tu/normalize-form`).
- **Fork mode.** `fuzz-ci` and `fuzz-quick` ran libFuzzer with `-fork=1`,
  which spends its budget starting a JVM per job: 9 to 18 inputs per target
  in 30 s. In process, 4,000 to 12,000. Both run in process; the CI job is
  `.github/workflows/ci.yml`'s `fuzz`: about four minutes of fuzzing after
  the build.
- **The first real fuzzing** found one more harness defect and two toolkit
  ones. A regex inside a tagged literal or a reader conditional made two
  equal forms unequal (a `Pattern` equals only itself): the harness's
  `deep-strip` and `tu/normalize-form` now go inside both. The toolkit
  defects are known bad, each a rule in the `forms-to-clj` target to delete
  with its fix: PARSE-9 (`cloj::footring`, `:a/1`; Phase 5 item 1), and W65,
  new: `#` followed by a character above U+00FF is a tag to the toolkit,
  and the JVM reader indexes its 256-entry dispatch table with it and throws
  `ArrayIndexOutOfBoundsException`. Phase 5 item 6. The three crash inputs
  are seeds, so the seed replay pins each fix.

Phase B's adversarial review had ten findings. The one of high severity:
the new CI job failed at HEAD, because in-process fuzzing reaches
divergences no rule named (`#true false`, Phase 5 item 5; and W69, new).
What changed:

- **`forms-to-clj` checks each form on its own** and leaves out only a form
  Clojure cannot write and read back itself (`pr-str`, then `read`). The
  named exception rules caught a whole input: a planted printer defect beside
  `:a/1` passed, "Invalid token" covered tokens the printer made, and `::1`,
  which Clojure reads and cannot read back, sat under PARSE-9's rule. The
  host rule covers PARSE-9, W65, `#true x` and `::1` alike.
- **Gensyms** compare up to a one-to-one renaming, by order of first
  appearance; collapsing them equated two gensyms with one. **A regex**
  compares as `[::regex pattern]`, not as a string a string equals.
- **`cross-check` compares form by form**, with one rule, W69: `#:ns{`:a 1}`
  is `{:ns/a 1}` to Clojure and to the eval path. Tooling forms keep the
  syntax-quote, and expanding them afterwards gives `:a`. Phase E item 13.
- **`fuzz-quick` and `fuzz-ci` share `fuzz-all!`.** It runs every target
  even after a crash (`fuzz-quick` stopped at the first), counts only
  libFuzzer's own artifacts (a crash counted twice, beside Jazzer's `.java`
  reproducer), and passes `-timeout=60` (libFuzzer's default gives a hung
  input 1200 s). The CI job has `timeout-minutes: 40`.
- **The seed replay** reports the throwable; one without a message passed.
- **The walk:** a directory that lists but cannot be searched (`r--`) was
  passed over; a broken link, or one to a file the run filters out, went
  unnamed; a directory reached by two spellings counted twice. All fixed,
  with scars.
- **The embedder scars** named their temp classpath roots at random, and the
  path is part of the `.cpcache` key: two cache files per run. Fixed names.
- Left as they are: the replay decodes seeds as UTF-8 where Jazzer decodes
  bytes its own way (identical for every seed, stated in its docstring); the
  `:test` alias's trivia census would make a census failure a no-op in the
  replay (no seed trips it); a root user skips the unreadable-directory
  scars.

#### Phase C — Formatter defects

Gates first: a G1 seed with a `quote(…)` call head carrying a comment and a
`#_` before its `)`, in every guest; and a guard that map keys nested 40 deep
format in every guest well inside a generous budget (exponential would not
finish).

1. **W4:** each key's doc is built once and its last line measured from that
   doc; if trivia cannot be split off, the width is memoized per key within
   the call. All three printers. The `distinct` in `throw-head-refusals!`,
   there because of the double build, goes.
2. **W5:** each guest's `format-*` removes the CLI's style name from the opts
   it hands canon; an unknown name is a CLI error, not canon. In clj-lang
   `--style clj` is canon. Scar: `--check --style canon` agrees with the
   default.
3. **W20:** `--style clj` is canon with `:mode :clj`, so `--width` holds.
4. **W16** (decision D-14): the CLI adapters `to-clj`, `to-m1clj` and
   `to-m2clj` emit canon at the default width; `--style flat` keeps the old
   output. The library's `clj->m1clj` and `m1clj->clj` are unchanged. G1
   already covers conservation; the write-path snapshots follow.
5. **W6:** `tick-quote-call-arg` declines when the head list has
   close-trivia, so `quote(…)` stays explicit, as in m1clj.

Corrections measured while executing Phase C:

- **The seed found a second loss, W68**, fixed in this phase. A comment or
  `#_` before a list head was dropped by `clj->m1clj` and `clj->m2clj`:
  `spine-trivia` hoisted the innermost head's trivia and dropped each list's
  own on the way. Both printers now gather it, outermost first.
- **"G1 already covers conservation" was not so.** G1's converter writers
  were the library functions; the CLI calls the adapters. Four writers cover
  the adapters now, at widths 30 and 80, and idempotence is checked only for
  a writer whose source and target guest are the same.
- **The time guard** runs the formatter in a future with a 30 s budget; on
  the old printers all three guests timed out. ClojureScript calls it
  directly.
- **W5:** the API refuses an unknown style name with "Unknown :style"; a
  style map from a library caller still reaches canon.
- **W16:** the converters' babashka.cli spec did not name `--style` or
  `--width`. The unit scar calls the command functions and passed; an e2e
  check through `bb meme` failed with "Unknown option". `transpile` calls the
  same adapter, so its output is canon too. `to-m1clj`'s help line loses the
  `--lang` it ignores.

Phase C's adversarial review had seven findings. The printer changes held,
and the outputs of every formatter over a 1,680-file corpus were byte-equal
to the old ones. What failed was what W16, W20 and W5 promise:

- **A converter's output was not always canon** (medium), so `format
  --check` failed on a file `to-m1clj` had just written. There were two
  causes. A columnar key was measured with the trivia its call hoisted from
  its head but without its own, and the two parsers park a `#_` before a
  call key on different nodes. And m2clj's `spine-trivia` stopped at a
  bare-paren quote head. Both are fixed: the key's trivia, its head's
  included, is taken off before it is measured, and the bare-paren head's
  is hoisted. Fixed in `5377d3a`.
- **G1 did not catch it, and could pass vacuously.** Its converters had no
  stability check, and any refusal counted as no problem. Every writer that
  takes a width is now checked to be a fixed point of canon in the guest it
  writes. Only an M-expression writer may refuse. Three seeds reach both
  causes; the old seeds reached neither. Two gaps are recorded, not fixed:
  one refused head still exempts a whole file (10 vendor files go unchecked
  for the M-expression writers), and G1 does not model `finish-output`.
  Both go to Phase 8, item 7.
- **W5 had four ways around it.** `:style nil` present, the forms
  formatters, a keyword or symbol style, and a refusal that named `"clj"`
  to `to-clj`. They are fixed, along with `--width` in `format`'s help line
  and the `:style` docs, in `6fbfb3e`.

#### Phase D — CLI and runtime

First, `transpile` and `process-files` share one loop (`cli.clj:617` names
the second site); W41 and W44, and half of W38, close with it.

1. **W41:** a write failure is a per-file error with the summary, as in
   `process-files`.
2. **W44:** the summary counts what was written and what failed.
3. **W8:** `expand-inputs` yields each file with the input that produced it,
   and the relative path comes from that input. Scar: three argument orders,
   one output tree.
4. **W38:** a file named on the command line picks its lang by extension,
   as `run` and `format` do; a named file no lang claims is an error; the
   empty-walk message names the lang's extensions.
5. **W7:** the docs say `-X:meme`, and why `-T` cannot see the project.
   `build` compiles with the project's basis (`clojure -Spath` in the
   working directory, when it holds a `deps.edn`), the inherited classpath
   and the stage directory, so `-T`, `-X` and bb all build. With V5,
   `meme.cli` gains public `format`, `transpile` and `inspect`, so the `-X`
   names are the `bb meme` names. e2e on a scratch project, one run per
   route.
6. **W36:** `meme-error` marks its ex-data as the reader's; the CLI shows an
   error against the script only with that mark.
7. **W39:** the string `:run` handler belongs to a lang, or is chosen by the
   prelude's extension.
8. **W40:** an EDN lang's paths resolve against the EDN file's directory; the
   `..` guard goes; the docs say an EDN lang runs code.
9. **W42:** `format` writes only what changed (V5's "formatted" for a
   canonical file becomes "unchanged"); input is decoded strictly, and a file
   that is not UTF-8 is refused by name.
10. **W43:** usage and errors go to stderr.
11. **W45:** registering an extension another lang holds throws, naming both.
12. **W35:** the REPL does not prepare an unfinished last unit, and re-splits
    only when the input is complete. The scar counts preparations for 500
    lines; it does not time them.
13. **V5:** `format -` reads stdin and writes stdout.
14. V4 waits on decision D-19, and W67 with it.
15. **W66**, found by Phase A's review: from the uninstalled state, `install!`
    takes a `with-redefs` stand-in for the original (Phase A's corrections
    give both repros). Measured first, then either the loader keeps the
    `load` it first replaced and lets a later patch in only through the
    re-hook path, or the limit goes into `doc/PRD.md`.

Corrections measured while executing Phase D:

- **W8: "the input that produced it" still depends on order.** `src
  src/app` and `src/app src` reach `util.m1clj` through different inputs.
  A walked file is placed relative to the outermost directory input that
  holds it, which gives one tree for every order. A file input's parent is
  no root for the others.
- **W38 reaches `transpile` too.** It resolves each named file's lang the
  way the other file commands do (`run-langs`), and the empty-walk message
  names the extensions it looked for.
- **W42 compares a converter's output with the file already there**, so
  `transpile` and the converters also skip what has not changed. The
  summary counts written, unchanged and failed.
- **W35 prepares the unfinished unit once, when it first appears**, not
  never: an error on that line is still shown at once, as the host's REPL
  shows it. An error on a later line of a form still open is shown when the
  form closes. That one difference is in `doc/PRD.md`'s known limitations.
- **W36 also marks the parser engine's depth error**, the one throw not
  made by `meme-error`. `naming-the-source` names only marked errors, so a
  data reader fn's error during reading is left as the program threw it.
- **W66 chose the first option.** The loader keeps the `load` it first
  replaced, and anything found over it later goes underneath through the
  re-hook path. No limit goes into the PRD.
- **W7: `build` takes the project's basis whether or not a `deps.edn` is
  there.** Without one, `clojure -Spath` gives the default basis. The
  compile runs through `clojure -Scp`, so `-X:meme build` no longer warns
  about external `:paths`.
- **V5's three parts closed in three places:** `format -` here, "unchanged"
  with W42, and the `-X` names with W7.
- **D-17 had slipped.** Four finding IDs from this plan were in source
  comments: W2 and W37 from Phase A, W8 and W38 from this phase. They were
  removed (`7f9cf57`).

Phase D's end run found two tests from Phase C's review that failed under
ClojureScript. They called `to-m1clj` and `to-m2clj`, which exist only on
the JVM. One of them also bound a `try` whose body ends in nil:
ClojureScript types a `try` by its body alone, and `str` then folded the
binding to "" without reading it. Shipped code has no such `try`
(`2674bd7`).

Phase D's adversarial review had ten findings. None was caught by a test.
Over 252 corpus files and about 47k trivia insertions, no writer's output
failed to be a fixed point of canon.

- **1, high: `transpile` placed a walked file by the run's lang.** A named
  `.m2clj` or `.clj` file with no `ns`, inside a directory input, got the
  output directory as its path. It is placed by its own lang now
  (`555a577`).
- **2–4: the REPL's scan held back a finished unit.**
  - A line that closed the pending form and opened another still ended
    "open" (medium).
  - `#!` inside a token, `:a#!b`, was taken for a comment (medium).
  - A comment ended only at LF, not at CR, U+2028 or U+2029 (low).

  The scan now records a closing anywhere along a line and follows the
  lexer's predicates (`6e0c2d2`).
- **5, medium: `to-clj` wrote over a named `.clj` file.** A converter no
  longer writes over its input (`8637ff8`).
- **6, low: an EDN lang's prelude in its own extension was refused** with a
  message that did not say why. The rule stays. The refusal now names the
  extensions a prelude may have (`ca037f3`).
- **7, low, older than this phase: W70, decision D-21 below.**
- **8, low:** `format - --check` prints `would reformat: <stdin>`. The docs
  say so now (`be31f92`).
- **9, low: a missing input was blamed on its extension.** It is named as
  missing (`482b014`).
- **10, low, older than this phase: W71, Phase E item 14.**
- **Notes:**
  - The walk's lang came from the first input, against the docs. It is
    `--lang`'s or the default now (`228c8ef`). Phase D's end run then
    caught `format a.clj --style clj` refused by the default's check: the
    run's lang now joins the run only when it walks a directory (`6175261`).
  - `format --check --stdout` exits 0 on a file that is not canonical:
    W72, Phase E item 15.
  - A broken-off binding row is indented at the body's indent plus one,
    not under `[`. It is a fixed point of canon, so G1 cannot see it: W73,
    Phase 8 item 7.

**D-21 (W70), for the owner.** Under Babashka, a reader error the program
raises itself, such as `m1clj->forms("[1 2 ::]")`, is marked and names no
source, so `meme run` shows it against the script's line. The JVM wraps
it, and shows it as an execution error. The same unmarked-source error
also comes from a lang whose `:run` is its own and does not go through
`meme.tools.run`, and `run-error-report` shows that one against the script
on purpose. Babashka gives no way to tell the two apart. The options:
- (a) keep it as it is;
- (b) show a reader error that names no source as its message only, and
  state the contract: a lang's `:run` puts `:file` in the ex-data of an
  error it read, `nil` for a string, as `meme.tools.run` does.

Recommended: (b). It is W36's rule, position only what the runner read,
and the JVM's behaviour.

#### Phase E — Reader and AST parity

Gates first: G6 reads its oracle through a `LineNumberingPushbackReader` and
compares `:line`/`:column` (W23), and its `describe` tells `list?` from
`seq?` (W28); G4 gains two probes of what a macro is handed, a map of more
than 8 entries (W11) and syntax-quoted metadata (W10).

1. **W10:** the expander wraps when the metadata less `:line`/`:column` is
   non-empty, and then quotes the user's whole map, the reader's position
   included, as `SyntaxQuoteReader` does.
2. **W11** (decision D-13): `RT.map`'s rule in both modes — past 8 entries a
   hash map. `design-decisions.md:958` is corrected; P6-R8's quadratic
   construction goes with it.
3. **W12:** in tooling mode a reader conditional's branches lower under
   `::suppress`, so tags stay tagged literals, as `:read-cond :preserve`
   keeps them; the scope is measured against the oracle first.
4. **W21:** discards lower without `::top-level`. One helper drops the
   position-scoped flags (`::top-level`, `::suppress`, `::sq-depth`) as
   lowering descends, so none can escape its scope again.
5. **W22:** whether a list spells an unquote is decided on its lowered head,
   whatever metadata or `#?` it carries, by one predicate shared with the
   expander.
6. **W23:** a call is at the start of its leftmost head.
7. **W28:** each reader-macro form takes the class `read` gives it (`Cons`
   for `'x`, `@x`, `#'x`, …), construct by construct, measured by G6's new
   column.
8. **W29:** `record-tag?` loses its `(nil? (namespace tag))`, as
   `CtorReader`.
9. **W32:** any `%`-initial symbol in `#()` is an argument literal,
   validated as `ArgReader` does; `%21` reads; the error is at the token.
10. **W13:** four hex digits are checked before parsing, on both platforms,
    with Clojure's message and a position; G3 rows for `\u-123`, `\u+0041`,
    `\u-000`.
11. **W14:** an escape error is at the escape: the token's start advanced
    through the raw text, newline-aware. Strings and regexes.
12. **AST contract** for tooling consumers: W24 (a string's `:value` is a
    string; `ast=` compares discards), W25 (`CljMeta` children in source
    order), W26 (lowering reads `:value`; `CljRaw` only while `:raw` still
    resolves to it), W27 (errors at the child), W53 (one key qualification,
    one duplicate check).
13. **W69**, found by Phase B's review: a namespaced map's syntax-quoted
    keyword key is qualified, `#:ns{`:a 1}` → `{:ns/a 1}`, in tooling forms
    and so through `expand-forms` and `forms->clj`, as the eval path and
    Clojure already do. The `cross-check` fuzz rule goes.

From Phase D's review, the CLI items it left:

14. **W71:** under `clojure -X:meme`, `cli-exit!` reaches `clojure.run.exec`
    as an exception. Every failure is printed as an execution error at
    `cli-exit!` with a "Full report" file, and its code collapses to 1, so
    `build`'s AOT exit code is lost. Options the command does not take are
    accepted: `to-clj :check true` reports "would reformat", and `transpile
    :stdout true` is ignored. The `-X` route exits with the command's code
    and checks its options against the same specs `bb meme` uses, without
    giving `meme.cli`'s functions a `System/exit` that their tests would
    meet.
15. **W72:** `format --check --stdout` exits 0 on a file that is not
    canonical. The two flags together are refused, or `--check` decides the
    exit, measured against what `--check` alone does.
16. **W70**, once D-21 is decided.

Corrections measured while executing Phase E:

- **The gates found a finding of their own, W74.** Once G6 compared
  positions, 7907 rows differed only in how a position is boxed: Clojure's
  `ListReader` and `MetaReader` write an `int`, so a form's `:line` and
  `:column` are `Integer`s on the JVM and on Babashka, and the toolkit's
  were `Long`s. One helper, `position`, writes them now (`ff97822`). G6
  keeps three rules, all by design: `:unquote-outside-syntax-quote`, M17
  and G6-7. G4's `known-bad` is empty again.
- **W21 drops only `::top-level`.** The plan named `::suppress` and
  `::sq-depth` with it. Measured, both must reach a discard: a discard
  inside a branch not selected is read under `*suppress-read*`, and a
  `~x` inside a syntax-quote's discard has a level. Both already agreed
  with Clojure. Whether a node is a form of the file is now an argument
  of the lowering, not an opt (`ce4984c`).
- **W12's scope, measured:** `:read-cond :preserve` keeps every tag inside
  a conditional as a `TaggedLiteral`, records and nested conditionals
  included, and reads tags outside one as usual (`a406234`).
- **W29 follows Clojure on Babashka too.** Babashka's reader sends
  `#a/b.c` to the data readers; the toolkit reads `CtorReader`'s rule
  there as well (D-11), and builds nothing from a namespaced tag
  (`356d104`).
- **W32's cap was the only guard against a huge arity.** `ArgReader` takes
  any `%N` that fits an `int`, and a fuzzer had exhausted the heap with
  `%99999999999`. The cap of 20 described as Clojure's is gone; past
  `forms/max-arg-literal`, 1000, a literal is refused at its token. The
  bound is recorded in `design-decisions.md` beside the depth limit
  (`bc7e44b`).
- **W14 places a regex error at the JVM compiler's index.** ClojureScript's
  error names none, and keeps the token's start (`f43b619`).
- **W27 also moved a duplicate key**, from the collection's start to the
  key written again, where W53's one check reports it (`79c582f`,
  `f4c7a5f`). That was not where Clojure reports it, the closing
  delimiter; Phase E's review found it, and it is there now (review 5
  below). The two scars first used JVM features, and failed nine
  assertions under ClojureScript; they use `:no-such` and `:default`
  (`4281fd7`).
- **W69 reached duplicates.** The same syntax-quote record was taken for
  another key by the duplicate check, so `{`:a 1 :a 2}`, a duplicate to
  Clojure and to the eval path, was accepted in tooling forms. A
  syntax-quoted keyword, number, character or string is compared as its
  value (`3af2af9`).
- **W71 detects the launcher by its frame.** `as-command` acts only when
  the first frame below `meme.cli`'s and `clojure.lang`'s is
  `clojure.run.exec/exec`, measured under `-X` and `-T`. Option specs are
  one table that `-main` reads too. Under `-X` an unquoted word is a
  string, as `:lang m2clj` already worked, and `:file` takes a vector of
  inputs (`bfcee33`).
- **W72 took the second option.** On stdin `--check` already won over
  `--stdout`, so it decides on files too, and `--check --stdout` is
  `--check` (`a076ba8`).
- **W75, found by the end run's fuzzing** (the `cross-check` target). A
  `^` written on a syntax-quote inside another is on the form the inner
  one reads to, as `MetaReader` puts it there, and the outer one quotes
  it: `` `^:a `x `` is `(with-meta … {:a true})`. `expand-forms` and
  `forms->clj` dropped it. Older than Phase E. The expander merges the
  record's metadata into the inner expansion; the fuzzer's input, reduced,
  is a seed (`638efc5`).
- **The end run's Jolt tier failed Phase E's scars**, 54 failures and 4
  errors: each compares the toolkit with the host's reader, and Jolt's
  reads these otherwise than Clojure. The toolkit's side gave Clojure's
  answer on Jolt too. Each row names its gap in `doc/jolt-gaps.md`,
  JR-21 to JR-27 and JH-10, and asserts that Jolt still differs, so it
  fails when Jolt is fixed (`0cf1662`). The commit, and `dd4eb9f`'s,
  number them JR-20 to JR-26: JR-20 was already a gap filed upstream, a
  radix's base, and the new ones moved up by one. The second end run
  found one more, JR-28: Jolt names a duplicate in a map of up to 8
  entries by the rule of a bigger one (review 6's scar). None is filed
  upstream: filing is the owner's go.

Phase E's adversarial review had seven findings and four notes. Three were
introduced by the phase (1, 5 and 7) and one is a docstring it added (6);
three are older code a W item had left in place (2, 3 and 4). None was
caught by a test.

- **1, medium: W12 broke the reader-conditional stage.** Tooling forms
  keep a tag inside a conditional, and the stage handed the selected
  branch back as it was: `#?(:clj #inst "…")` gave a `TaggedLiteral`,
  where `:read-cond :allow`, eval mode and the old stage gave a date. Its
  docstring and `api.md` said a tag in a branch not selected was already
  resolved. The stage reads the selected branch's tags (`e3f2ba3`).
- **2, medium: W10 left the tooling expander's path.** The expander took
  every `:file`, `:line` and `:col` on a syntax-quote record for the
  toolkit's own position, so `` `^{:file "gen.clj"} `x `` lost its
  `with-meta` through `forms->clj`. Lowering notes which of those keys a
  `^` wrote, and the expander keeps them (`a33908c`).
- **3, low to medium: W22 left the `#?@` spelling.** A `#?@` that gives a
  spelled unquote's head gives the forms after it too, and they were
  lowered at the level outside the unquote:
  `` `(#?@(:clj [clojure.core/unquote ~x])) `` evaluated to the
  `CljUnquote` record. They are lowered again with the level the unquote
  leaves, and refused as the plain spelling is (`92d13b5`).
- **4, low: W69 looked through one syntax-quote.** `#:n{``:a 1}` gave
  `{:a 1}` once expanded, and `{``:a 1 :a 2}` was accepted. Any number
  are looked through now (`05975f2`).
- **5, low: W27's duplicate line held only for its inputs.** Clojure
  reports a duplicate at the closing delimiter, and the scar's rows all
  closed on the duplicate's line; a spliced key was at its `#?@`. A map, a
  set and a namespaced map carry their closing position, `:close-pos`,
  and the reader reports a duplicate there. The compatibility stage keeps
  the collection's start: forms have no closing position (`cc1acd4`).
- **6, low: `find-duplicate`'s docstring**, added by W53, said it names
  the key Clojure names. That holds for a map of up to 8 entries; past 8,
  and in a set, Clojure names the first key that repeats one before it:
  `#{2 1 1 2}` is a duplicate `1`. The reader names the key as Clojure's
  builder does (`8d7b50a`).
- **7, low: W71 made `version` stricter under `-X`** than under `bb
  meme`, which takes any option for it and for the help. Both take any
  under `-X` too (`d853c51`).
- **Notes:**
  - Babashka's own reader builds a `PersistentList` for `'x`, `@x`, `#()`
    and a syntax-quote's lists. The toolkit builds Clojure's `Cons` there,
    as D-11 decided; `reader-list`'s docstring and the W28 commit said the
    `Cons` shape was Babashka's reader's. The docstring is corrected
    (`dd4eb9f`).
  - Under `bb -x meme.cli/format …`, babashka.cli's exec, a command's exit
    still reaches the caller as the `{:meme.cli/exit 1}` ex-info:
    `exec-launched?` knows only `clojure.run.exec`. The route is not
    documented, and Babashka's interpreted frames give nothing to test.
    Recorded, not fixed.
  - Character literals and string octal escapes with non-ASCII digits:
    W76, Phase 5 item 6.
  - `[#_#?@(:clj [1 2]) 3]` is refused, where Clojure reads `[2 3]`: D-3,
    by design, confirmed.

Phase E's second end run, after the review: JVM 1670 tests, 11360
assertions; ClojureScript 1255, 8447; e2e 104, 613; `bb test-portable` 223,
4088; `bb test-meme` 18 eval, 11 fixtures, 12 emit; the Jolt tier 1507
tests once JR-28 was named; `bb fuzz-ci` seven targets, no crash. All
green.

**After the push.** CI's fuzz job on Phase E's push failed in the
cross-check target, on `cle*/t-0Xrueޘ/3`, a random seed. The finding
was older than Phase E, and checking it found a second:

- **W77: a digit after a symbol's last `/`.** Clojure 1.12's
  `matchSymbol` takes such a token as no `symbolPat` symbol, and then
  tries `arraySymbolPat`, `([\D&&[^/:]].*)/([1-9])`: one digit is an
  array class of everything before the last `/` (`a/b/3` is `3` in
  `a/b`), and any other digit-led name is `Invalid token` (`a/0`,
  `a/12`, `a/1b`). The toolkit cut every such token at its first `/` and
  took every name. A tag is the same token, which `readTagged` reads with
  `read`: it was cut at its first `/` too, and the tags Clojure refuses as
  tokens (`#a:`, `#/a`, `#a/`) were taken. One function,
  `resolve/symbol-token`, now reads both (`7addc62`, `6c884d1`). Jolt
  reads as the toolkit did: JR-29 and JR-30, not filed. A keyword never
  matches `arraySymbolPat`, so `:a/1` stays PARSE-9's (Phase 5 item 1),
  and `#nil x` Phase 5 item 5's. The Jolt guest's dispatch-character
  test reads seven fewer sources (21 assertions): an undeclared `#/…`
  is a tag starting with `/`, refused.
- **W78: a syntax-quoted array class whose component names nothing.**
  Recorded for Phase 5 item 6.

The end run after W77: JVM 1672 tests, 11400 assertions; ClojureScript
1257, 8454; e2e 104, 613; `bb test-portable` 223, 4067; `bb test-meme`
18 eval, 11 fixtures, 12 emit; the Jolt tier 1509 tests, 9611
assertions; `bb fuzz-ci` seven targets, no crash. All green.

#### Phase G — Release and ecosystem

Each step leaves the repository or changes another project, so each needs the
owner's go.

1. **W61:** `tree-sitter-meme` registers the `.m1clj*` and `.m2clj*`
   extensions, m1clj and m2clj as two languages on one grammar (a bare list
   is data in m2clj); `vscode-meme` and `zed-meme` register both; their
   pending v1.0.0 commits are pushed.
2. **W62:** `meme-template` and `meme-web-demo` move to `.m1clj` and
   `-X:meme`; `meme-web-demo` gets a repository. Their version moves with
   W60.
3. **W64:** a private remote for `nova-clj`; repositories and remotes for
   `rule-sketch` and `meme-web-demo`.
4. **W60** waits on decision D-18.

---

## Traceability

Every finding in `doc/review-2026-09-26.md` maps to a phase.

| Finding | Phase | Finding | Phase | Finding | Phase |
|---|---|---|---|---|---|
| C1 | 0 (+2 gate) | H8 | 0 | M13 | 2 |
| C2 | 0 | H9 | 5 | M14 | 5 |
| C3 | 3 | H10 | 6 | M15 | 5 |
| C4 | 2 (verify 7) | H11 | 3 | M16 | 3 |
| C5 | 2 (planned 7) | H12 | 5 | M17 | 3 |
| C6 | 4 | H13 | 6 | M18 | 6 |
| H1 | 1 + 2 | M1 | 2 | M19 | 4 |
| H2 | 5 | M2 | 1 + 2 | M20 | 0 |
| H3 | 3 + 4 | M3 | 0 (deleted in 2) | M21 | 0 |
| H4 | 2 | M4 | 2 | M22 | 3 |
| H5 | 2 | M5 | 1 (final 6) | M23 | 6 |
| H6 | 3 | M6 | 2 | M24 | 4 |
| H7 | 4 | M7 | 7 | M25 | 4 |
| D1 | 8 | M8 | 1 | M26 | 5 |
| D2 | 8 | M9 | 7 | T1 | 0 |
| D3 | 0 (+8) | M10 | 7 | T2 | 0 |
| D4 | 2 (+8) | M11 | 7 | T3 | 0 |
| | | M12 | 7 | | |

Lows:

| Low | Phase |
|---|---|
| PARSE-8/9/10, READ-12/13 | 5 |
| AST-10/11/12, the `clj->forms` `:read-cond` gap | 1 |
| READ-14 | 1/3 |
| SQ-7, DIFF-6 | 6 |
| SQ-8, RT lows, DOC-5–12, TEST-2/3, CI-2/3, READ-15 | 8 |
| The `no-match` docstring | 1 (the file is deleted) |

`doc/review-2026-12-09.md`, the open items of `doc/review-2026-12-07.md`, and
W65–W78, found while executing Phases A to E:

| Finding | Phase | Finding | Phase | Finding | Phase |
|---|---|---|---|---|---|
| W1 | A | W23 | E | W45 | D |
| W2 | A | W24 | E | W46 | 8 |
| W3 | B | W25 | E | W47 | 8 |
| W4 | C | W26 | E | W48 | 8 |
| W5 | C | W27 | E | W49 | 5 + 8 (D-20) |
| W6 | C | W28 | E | W50 | 8 |
| W7 | D (+8 docs) | W29 | E | W51 | 5 |
| W8 | D | W30 | 5 | W52 | 5 |
| W9 | A | W31 | 5 (D-12) | W53 | E |
| W10 | E | W32 | E | W54 | B |
| W11 | E (D-13) | W33 | 5 | W55 | the gate-first step of A–E, 5, 7 |
| W12 | E | W34 | 5 | W56 | 8 |
| W13 | E | W35 | D | W57 | 8 (D-17) |
| W14 | E | W36 | D | W58 | 8 |
| W15 | 5 | W37 | A | W59 | 8 |
| W16 | C (D-14) | W38 | D | W60 | G, deferred (D-18) |
| W17 | 7 | W39 | D | W61 | G |
| W18 | 7 | W40 | D (+8 docs) | W62 | G |
| W19 | 7, deferred (D-16) | W41 | D | W63 | 8 (D-15) |
| W20 | C | W42 | D | W64 | G |
| W21 | E | W43 | D | V4 | D, deferred (D-19) |
| W22 | E | W44 | D | V5 | D |
| | | | | V6 | 8 |
| W65 | 5 | W66 | D | W67 | D, deferred (D-19) |
| W68 | C | W69 | E | W70 | E (D-21) |
| W71 | E | W72 | E | W73 | 8 |
| W74 | E | W75 | E | W76 | 5 |
| W77 | E, after the push | W78 | 5 | | |

---

## Open decisions

Each has a recommendation. D-1 is resolved: the diff was checkpointed at
`c7519ff` with its three corrections. D-8 to D-11 were decided by the owner
on 2026-12-08; their rows say how, and "Decisions taken 2026-12-08" in the
status section says what executing them turned up.

| # | Decision | Recommendation | Why |
|---|---|---|---|
| D-1 | Commit the uncommitted diff as a checkpoint, or fold it into Phase 2? | **Checkpoint** | It removes live data loss now, and its tests are the Phase 2 spec |
| D-2 | Line model: Clojure's (`\n`, `\r`, `\r\n`), or the editor's (adding U+2028/2029) for positions? | **Clojure's, everywhere** | Comment termination must be Clojure's for H2 in any case, and one model means `format-error` can't disagree with the scanner. The cost is that a U+2028 in source no longer starts a new display line in error messages |
| D-3 | A no-match RC as the operand of a prefix (`'#?(:cljs a) b`): emulate Clojure, whose operand fetch skips to `b`, or make it an explicit error? | **Explicit error** | Emulating it means structure depends on the platform at parse time. The error is honest, rare and actionable |
| D-4 | Public `step-evaluate-reader-conditionals` / `step-expand-syntax-quotes`: keep them as form-level compatibility, or deprecate them? | **Keep, as documented compatibility, built on one shared metadata- and record-aware walker. Runners stop using them** | They are library surface: `meme.tools.*` exports stand even without a current consumer |
| D-5 | Where the toolkit is stricter or looser than Clojure (`#'` on a non-symbol, `#^`, mid-file `#!`, `a::b`): match Clojure? | **Match** | clj-lang's parity claim, and G3's oracle, require it |
| D-6 | Babashka's `clojure.main/repl` prints its own banner | **Accept, or pass an `:init` that prints the guest banner instead**, whichever bb supports | Measure during Phase 4 |
| D-7 | The `:parser` option (PRD PL6): remove it, or make it an alias for `:grammar`? | **Remove** | It has never been read (`stages.cljc:97`); an alias adds a second name for one fact (I6) |
| D-8 | ClojureScript numeric literals the host reads and the toolkit refuses (G3-2): accept all as `cljs.tools.reader` does, or only the exact ones? | **Decided 2026-12-08: accept all.** Done, `4265b42` | The host's reading is the reading (I7). The source is not lost: the token rides beside the value and every printer writes it back |
| D-9 | A failed load: wrap what a form throws in a `CompilerException` with phase, source and line, as `Compiler.load` does (P4-R5)? | **Decided 2026-12-08: wrap the same way.** Done, `d750650`, on the JVM | It was the one place a guest load differed from its twin on every path |
| D-10 | `#?` in a `.m1clj`, whose host extension is `.clj`, where Clojure refuses a reader conditional (P4-R10) | **Decided 2026-12-08: maximal parity — the reader refuses it**, not only transpile. Done, `0c966dc` | A guest file is read as the host file it stands for. Breaks `.m1clj` files that hold one; they become `.m1cljc` |
| D-11 | On Babashka, should syntax-quote resolve names as SCI's reader does, rather than as Clojure's (P6-R10)? | **Decided 2026-12-08: no.** Clojure files are not read by Babashka's rules. A separate Babashka language with its own processing rules, maybe later | One language, one rule. Nothing changes; P6-R10 stays as measured |
| D-12 | Non-breaking spaces in a token (W31): U+2007 is a separator today, U+00A0 rejected, U+202F a symbol character | **Decided 2026-12-11: Clojure's reading for all three**, as symbol constituents; the U+00A0 rejection ends. The rest of `invisible-char?` (zero-width and bidi controls, variation selectors, `lex.cljc:43-53`), also refused where Clojure reads a symbol, is not covered by this decision and stays open | Parity (D-5); a separator Clojure does not have changes structure silently |
| D-13 | A map literal past 8 entries (W11): hash map in eval mode only, or in tooling too? | **Decided 2026-12-11: both modes** | Tooling forms are compared to `read` as well; formatting works from the AST, so source order survives it |
| D-14 | The CLI converters' output (W16) | **Decided 2026-12-11: canon in the CLI adapters**, `--style flat` for the old output; the library functions unchanged | The converters are the onboarding path |
| D-15 | m2clj's space hazard (W63): warn? | **Decided 2026-12-11: document it; no reader warning** | The reader stays a pure function; a lint may come later |
| D-16 | Layout width (W19): display columns, or document UTF-16 units? | **Deferred 2026-12-11.** Recommendation was display columns | — |
| D-17 | Finding ids in comments (W57) when the plan retires | **Decided 2026-12-11: source comments state the behaviour; tests keep ids**, each test namespace pointing at the commit that holds the retired documents | A comment should make sense without the plan |
| D-18 | When to release 6.0.0 (W60) | **Deferred 2026-12-11.** Recommendation was after Phases A–E and the doc corrections | — |
| D-19 | Converters overwriting an existing file (V4) | **Deferred 2026-12-11.** Recommendation was to refuse without `--force` | — |
| D-20 | Public toolkit vars with no caller (W49) | **Decided 2026-12-11: fix and keep the parser factories** (they step over transparent nodes, with tests); **deprecate the `forms.cljc` `#()` family** | Toolkit surface stands without a consumer (D-4); the `#()` helpers are superseded by lowering |

---

## Not in scope

- **CLJS eval.** The toolkit reads on ClojureScript; evaluation remains
  JVM/bb. The ClojureScript findings are reader findings.
- **Windows paths.** Unexamined in the review, not found clean. (Concurrency
  on `install!` was listed here too; W2 brought it into scope, Phase A.)
- **Suspected but unreproduced items:**
  - `uninstall!` clobbering a later patch
  - the loader re-evaluating source when AOT classes exist
  - `build` inheriting the bb test classpath

  Each gets a G4-style probe during Phase 4; if it reproduces, it gets a
  finding id.
- **GraalVM native-image CI.** Deferred in 2026-05 and still deferred. The
  fuzz CI job deferred with it is in scope since the 2026-12-09 review (W3,
  W54; Phase B).

---

## Method

These are carried over from the three previous cycles because each one paid.
- **Snapshot by path before experimenting** (`rsync -R`). Never
  `git checkout --` a file mid-experiment. Subagents did not touch the tree
  this cycle, but have run `git stash` before.
- **Prove each new test fails without its fix.** Run it with a plain
  `clojure -M -i` script against the reverted source, not the cognitect
  runner. The runner loads every test namespace, and one renamed var breaks
  compilation.
- **Sweep for the pattern, not the cited line.** A plan that names N sites
  usually means N+1. The invariants above exist so each phase deletes a
  mechanism rather than guards its call sites.
- **Treat the ClojureScript tier as a separate platform.** Every regex with
  alternation is anchored. G3 has a ClojureScript half because three
  high-severity findings are ClojureScript-only.
- **Settle parity on the JVM.** bb's reader is lenient (`{:a 1:b 2}` reads
  there).
- **Review each phase's finished diff adversarially.** It found 8 real defects
  in RC4 (2026-09) and 8 in this cycle's diff.
- **Split commits by snapshot surgery** when two phases' hunks interleave:
  snapshot, reconstruct the first commit, verify, commit, restore, commit.
