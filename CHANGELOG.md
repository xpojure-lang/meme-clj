# Changelog

All notable changes to **meme-clj** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/).

> **Pre-5.0 history lives in the git log only** — the previous
> `CHANGELOG-archive.md` was deleted because it described a renamed
> codebase (`meme` → `mclj` → `m1clj`) whose API names no longer
> exist; archaeology is better served by `git log` against the
> 5.0.0 tag. The codebase now uses **m1clj** for the language and
> keeps **meme** / **meme-clj** for the toolkit, the CLI binary,
> and the project. See the Glossary section in
> [CLAUDE.md](CLAUDE.md#glossary) for the current vocabulary.

## [Unreleased]

Post-5.0.0 work, in four threads: an **AST tier** (lossless intermediate
between CST and Clojure forms), a **native-Clojure parser** registered as
a sibling guest (`clj-lang`), a **fuzzing + cross-check parity gate** that
drove both to convergence with `clojure.core/read-string`, and a **third
guest language `m2clj`** seeded as a sovereign sibling to `m1clj`.

### Added

- **`m2clj` language.** A sovereign sibling to `m1clj`: same M-expression
  call rule, plus one extra — a paren without head adjacency (`(x y z)`)
  is a list literal that lowers to `(quote (x y z))` instead of being a
  parse error. Calls still require head adjacency, so call-vs-data
  remains structural at the reader layer. Full lang implementation under
  `m2clj-lang/src/m2clj_lang/*` (api, grammar, parselets, lexlets, form-shape,
  printer, formatter.flat, formatter.canon, run, repl) — sovereign tree,
  not a refactor of m1clj. Self-registers as `:m2clj` builtin via
  `meme.cli` (built-in alongside `:m1clj` and `:clj`). File extension:
  `.m2clj`.

- **`CljQuote{notation}` field.** The AST tier's `CljQuote` record gained
  a `:notation` field (`:tick` for `'x` sugar, `:bare` for m2clj's
  bare-paren list literal, `:call` for `(quote x)`). The printer
  dispatches on notation to reconstruct the original surface, preserving
  syntactic transparency across all three guests.

- **`:bare-list` CST node.** The parser's bare-paren branch produces a
  `:bare-list` CST node, which the AST builder lifts to
  `CljQuote{notation: :bare}` and lowering turns into `(quote (…))`.

- **AST tier (`meme.tools.clj.ast.*`).** A lossless representation between
  CST and plain Clojure forms. Notation, position, and trivia live on
  record fields rather than form metadata, so they survive arbitrary
  walkers. 25 record types covering atoms (`CljSymbol`, `CljKeyword`,
  `CljNumber`, `CljString`, `CljChar`, `CljRegex`, `CljNil`, `CljBool`),
  collections (`CljList`, `CljVector`, `CljMap`, `CljSet`), reader-macro
  nodes (`CljQuote`, `CljDeref`, `CljVar`, `CljSyntaxQuote`,
  `CljUnquote`, `CljUnquoteSplicing`, `CljAnonFn`, `CljDiscard`),
  compound forms (`CljTagged`, `CljReaderCond`, `CljMeta`,
  `CljNamespacedMap`), and a top-level `CljRoot`. Each implements the
  `AstNode` protocol with `children` / `rebuild`. `ast=` is structural
  equality without notation; `defrecord =` stays strict.

- **`m1clj-lang.api/m1clj->ast` and `clj->ast`** — public entry points
  for the AST tier. Tooling that needs round-trip fidelity (formatters,
  refactorers, transpilers) consumes these directly. `m1clj->forms` is
  now a thin shim over `m1clj->ast` followed by `ast->forms`.

- **Native Clojure parser (`meme.tools.clj.parser.*`).** Parses native
  S-expression Clojure source through the same engine as m1clj —
  `parse-string` (CST), `clj->ast` (lossless AST), `clj->forms` (lossy
  forms). Reuses the parser engine, lex layer, AST builder, and
  lowering pipeline; only the call rule and `#(...)` body shape differ
  from m1clj's grammar.

- **`:clj` lang registered (`clj-lang.api`).** `meme format file.clj`
  now formats native Clojure source via the native parser; `meme
  to-m1clj file.clj` converts losslessly. The lang exposes `:format`,
  `:to-clj`, `:to-m1clj` and is registered as a built-in alongside
  `:m1clj`. `m1clj-lang.formatter.canon/format-form` gained a `:mode`
  opt (default `:m1clj`) so the canonical formatter renders both
  surfaces from one implementation.

- **`m1clj->clj` and `clj->m1clj` are lossless.** Both route through the
  AST tier. Reader sugar (`'`, `@`, `#'`, `#()`), namespaced-map
  prefixes, set source order, multi-tier metadata chains, and bare `%`
  notation all survive cross-surface conversion. `clj->forms` and
  `clj->m1clj` now also work on ClojureScript (no `read-string`
  dependency).

- **Vendor cross-check parity gate.** `test/meme/vendor_cross_check_test.clj`
  compares native parser output to `clojure.core/read-string` on each
  `.clj`/`.cljc` file across all 7 vendor projects (core.async, specter,
  malli, ring, clj-http, medley, hiccup), normalising cosmetic
  differences (`fn*`/`fn`, gensym suffixes, regex `Pattern` vs string,
  `##NaN` sentinel, `%&` → `<rest>`). Per-project parity baselines
  encode current state and act as a ratchet. **All seven projects sit
  at baseline 0** — full parity, any new divergence is a regression.

- **Fuzzer expanded to 7 targets.** Coverage-guided exploration of the
  toolkit, including the AST tier and native parser:
  - `RoundtripTarget` — m1clj parse → print → re-parse identity.
  - `FormatTarget` — formatter exception safety.
  - `IdempotentTarget` — `format(format(s)) == format(s)`.
  - `FormsToCljTarget` — m1clj→Clojure boundary differential.
  - `NativeCljTarget` — `clj->forms` round-trip.
  - `CrossCheckTarget` — promotes vendor cross-check to a property.
  - `CljModeIdempotentTarget` — `:clj`-mode formatter idempotence.
  Seed corpus of 18 hand-curated files (1140 lines), 92-entry
  `meme.dict`, 377 coverage-guided cases. `bb fuzz-quick` runs all
  seven at 50K runs each (~7 min).

### Changed

- **`main` reports itself as `6.0.0-SNAPSHOT`** (V1 of the 2026-12-07 review).
  `version.txt` still said `5.0.0`, the release that predates the m1clj
  rename, so `meme version` on `main` could not be told from it and a deploy
  would have aimed at a version already taken. The README's install section
  now says what 5.0.0 contains and how to depend on `main`.

- **A BOM and a shebang are trivia** (Phase 2 of the 2026-09-26 remediation,
  M13). The reader no longer strips them before parsing, and the writers keep
  them like any other trivia: `format` writes a shebang back itself, and the
  CLI no longer re-attaches it. The library converters (`m1clj->clj`,
  `clj->m1clj`, …) now keep a shebang too; `meme`'s converting commands
  (`to-clj`, `to-m1clj`, `transpile`) still drop it from their output, since
  the new extension makes the interpreter line wrong. `#!` starts a line
  comment wherever it is written, as in Clojure's reader — it was an error
  anywhere but the start of a file. **Announced change:**
  `meme.tools.clj.stages/strip-source-preamble` and `split-source-preamble`
  are removed; `strip-bom` and `strip-shebang` remain, for writers.

- **Where a discard is written back** (Phase 2 of the 2026-09-26
  remediation). A discard is followed by what followed it in the source — a
  space, a line break, or a blank line — instead of always standing apart:
  `#_#_ a b c` formats on one line, and `#_(defn old …)` on lines of its own
  keeps them. In m1clj and m2clj a discard written before a call's head goes
  in front of the call (`(#_a f x)` → `#_a f(x)`), where it was re-seated as
  an argument (`f(#_a x)`), and `(#_a)` keeps its discard instead of
  collapsing to `()`. A comment or discard before a chained call, `f(x)(y)`,
  is written in front of the whole call; it used to break the call's layout
  from inside. A file of nothing but discards is returned unchanged by
  `format`, like a comment-only file. The layout engine no longer ends a line
  in whitespace: a blank line inside a nested form is empty.

- **One reader** (Phase 1 of the 2026-09-26 remediation). The runner, the
  REPL and the loader read through their own reader,
  `meme.tools.clj.cst-reader`, while `m1clj->forms`, `clj->forms` and the
  formatter read through the AST; the dominant bug class of four review
  cycles was the two disagreeing. `stages/step-read` is now build → lower and
  `cst-reader` is deleted. What changes where the two disagreed, each time
  toward Clojure:
  - `#()` arity counts a `%` inside metadata and inside a discard within the
    body's calls, on the eval path too (H1). A discard written directly in
    the `#()` body is still dropped before arity is counted (Phase 2).
  - A syntax-quote inside `#()` keeps its position on the eval path.
  - Errors on `#?(`/`#:ns{` forms point at the prefix, not the delimiter, on
    the eval path too (the C1 rule).
  - An error that build raises inside a discard a prefix operator stepped
    over (`@#_ (f 'x) z` in m1clj) is an error on the eval path too. One
    that lowering raises — a duplicate key, `@#_ #{1 1} z` — is still
    dropped on every path: the stepped-over discard is trivia and is never
    lowered (Phase 2).

- **A map literal holding a `#?@` reads everywhere as a `CljDeferredMap`**
  (P1-1). Build rejected `{#?@(:clj [:a 1])}` as an odd map, so `meme
  format`, `to-clj` and `to-m1clj` refused valid `.cljc` files — malli's
  `transform.cljc`, this repo's own `m1clj_lang/api.cljc` — that `meme run`
  read. Build no longer checks the parity of such a map, and tooling-mode
  forms (`m1clj->forms`, `clj->forms`) hold the `CljDeferredMap` the eval path
  already built; evaluation splices it and then checks it. **Announced
  change:** tooling-mode reading used to reject these maps, for parity with
  Clojure's `:read-cond :preserve`, and a map holding a `#?@` with an even
  count (`{:k #?@(…)}`) used to come back as a plain map with the conditional
  inside. The form printers write the record back as `{…}` / `#:ns{…}`; they
  used to print its fields. Inside a map, a `#?@` is an entry of its own: the
  formatter pairs the items around it, never across it, and aligns values on
  the real keys only. Inside a syntax-quote, `forms->clj` quotes the record
  whole, as it quotes a reader conditional. A `#?@` inside metadata
  (`^{:a #?@(…)} y`) is now refused on every path, as the eval path already
  did (AST-12).

- **`clj->forms` and `clj->ast` refuse the retired `:read-cond` option**,
  as `m1clj->forms` and `step-read` did. The check sits in
  `ast.build/cst->ast`, where every read passes.

- **Only whitespace may separate `#?` / `#?@` / `#:ns` from its delimiter**,
  as in Clojure. `#? (:clj 1)` and `#:a ,{:b 1}` still read. A comment there —
  `#? ;c` + newline + `(:clj 1)` — is now "read-cond body must be a list" or
  "Namespaced map must specify a map", Clojure's messages. It used to be
  accepted and moved in front of the prefix; with the node's trivia taken from
  its first token, it would have had no owner at all.

- **Reader-conditional branches are selected by key presence and position**
  (F9). **Announced semantics change.** The matched value was derived with
  `or`, which returns nil for a branch whose value IS `nil` or `false`, so the
  `:default` branch ran instead: `#?(:clj nil :default 99)` read as 99 and
  `#?(:clj false :cljs true)` read as nil. Selection is also POSITIONAL in
  Clojure — it scans pairs in order and takes the first whose key is an active
  feature, `:default` included — so `#?(:default 1 :clj 2)` reads as 1, where
  both the old code and the plan's prescribed fix preferred the platform key
  regardless of position. Any source containing `#?(:clj false …)` or
  `#?(:clj nil …)` now takes a different branch.

- **The `:stages {:run-fn …}` escape hatch is removed.** It silently downgraded
  the Clojure-surface tier to pre-incremental batch semantics — re-enabling
  four known findings — so passing it now throws `:m1clj/deprecated-opt`. The
  generic `meme.tools.run` / `meme.tools.repl` injection contract is untouched:
  that is a different, documented seam at the language-agnostic tier.

### Fixed

*From the 2026-12-07 review (`doc/review-2026-12-07.md`).*

- **`#()` lowers to `fn*`, not `fn`** (V2). `fn` is a macro and resolves like
  any symbol, so a namespace that excluded it and defined its own, or a local
  named `fn`, captured every `#()` written under it:
  `let([fn identity] #(inc(%))(1))` did not compile, where Clojure gives `2`.
  Every guest now emits the special form Clojure's own reader emits.
  **Visible:** `m1clj->forms "#(inc(%))"` is `(fn* [%1] (inc %1))`, and the
  clj writers spell a `#()` whose body is not a call as `(fn* [] 42)`. Inside
  a syntax-quote the head stays `fn*`, as in Clojure, where it used to resolve
  to `clojure.core/fn`. The vendor parity oracle and G6 no longer equate `fn`
  with `fn*`: the head is compared.

*Decisions D-8 to D-11 of the 2026-09-26 remediation, taken 2026-12-08.*

- **ClojureScript reads every number its own reader reads** (D-8). Hex
  (`0xFF`), octal (`017`), radix (`2r101`), `1N`, `1.5M`, ratios and
  integers past 2^53 were refused there, by name. **Changed:** each is
  read, with the value ClojureScript's reader gives it — which for `1N`,
  `1M`, `1/2` and a large integer is a double: 1, 1, 0.5 and the nearest
  double. The source is not rewritten: a tooling form keeps the token, so
  `forms->m1clj`, `forms->clj` and every AST path write `1N` back as `1N`.
  What Clojure calls invalid stays invalid though ClojureScript's reader
  reads it (`1/0`, `2r2`, `8R17N`). **Removed:** `meme.tools.clj.forms/CljUnsupported`
  and `unsupported?`, which stood for a literal with no value; there is no
  such literal now.

- **A failed load throws what `Compiler.load` throws** (D-9). A guest
  load let an error out as it was raised: `meme run` printed `Error: boom`
  with no file or line, and code catching what `load-file` throws caught
  nothing. **Changed, breaking for embedders:** on the JVM, `run-string`,
  `run-file`, and `require` and `load-file` of a guest file throw a
  `clojure.lang.Compiler$CompilerException` whose cause is the error —
  `:clojure.error/phase` `:execution` for an error a form raised,
  `:read-source` for one of the reader, with the source's path and the
  position `load` reports. Code that caught `ExceptionInfo` from
  `run-string` now finds it at `(ex-cause e)`; the toolkit's read error
  keeps its `:line`, `:col` and `:file` there. Compared with `load-string`
  over 19 failing sources — class, ex-data, cause — and with `load-file`,
  `load-string` and `require` in the load-parity gate, which gains five
  probes. `meme run` words such a failure as `clojure.main` does —
  `Execution error (ExceptionInfo) at user/f (app.m1clj:3).` and the
  message — identical to the host's output for the `.clj` twin. A guest
  reader's error is still shown against the source with a caret.
  `meme.tools.run/run-string` takes `:unit-position`, and
  `meme.tools.clj.run/unit-position` is public. Babashka's loads do not
  wrap and neither does a guest load there; `bb meme run` still prints
  `Error: boom`.

- **A reader conditional is read where Clojure reads one** (D-10,
  maximal parity). The guest reader took `#?` and `#?@` wherever they were
  written, so a `.m1clj` that held one ran under `meme run` and `require`,
  and `meme transpile` wrote from it a `.clj` the JVM refuses to load.
  **Changed, breaking:** a guest source is read as the host file it stands
  for. In a `.m1clj` / `.m2clj` / `.clj` — and in a string given to
  `run-string`, as under `load-string` — a reader conditional is the error
  `Conditional read not allowed`, in a discard and under a quote as
  anywhere else; in a `.m1cljc` / `.m2cljc` / `.cljc` and at the REPL it
  is read as before. **To migrate:** rename a guest file that holds one to
  its `…cljc` extension. The rule is the same under Babashka, which does
  read `#?` in its own `.clj` files. `meme transpile` and `meme build`
  refuse such a file, naming the extension to use. The eval reader asks
  with Clojure's option: `{:mode :eval :read-cond :allow}` reads
  conditionals and `{:mode :eval}` alone refuses them; `run-string` takes
  `:read-cond :allow` too. `:read-cond` remains refused everywhere else.
  `format`, `to-clj` and `to-m1clj` are unaffected. Compared with
  `load-file`, `load-string` and `require` in the load-parity gate (two
  probes, eight rows). `meme.loader/host-extension` is new.
  `test/examples/tests/15_reader_conditionals` is now a `.m1cljc`.

- **Reading follows Clojure on every host** (D-11). Asked whether
  syntax-quote under Babashka should name symbols as SCI does, the owner
  declined: a guest file is not read by Babashka's rules. Nothing changes
  there. **Changed, by the same decision:** a top-level `#?@` that selects
  a branch is refused under Babashka as under Clojure (`Reader conditional
  splicing not allowed at the top level`). Phase 4's review had made the
  guest read it there as Babashka does, the branch as one form (P4-R4); a
  `.m1cljc` or `.cljc` script that relied on that under `bb meme run`
  stops with the error.

*After the adversarial review of D-8 to D-10 (eight findings, P7-R1 to R8).*

- **A missing namespace is reported at the form that required it**
  (P7-R1). `meme run` and the REPL said `Execution error
  (FileNotFoundException) at meme.loader/lang-load$fn$flush!
  (loader.clj:288)`: the loader stands in for `clojure.core/load`, and its
  frames were the first in the trace that were not Clojure's. They are
  taken out of what a load throws; the report names `user/eval… (app.m1clj:2)`,
  as the host's does for the twin.
- **A `ReaderException` a form raises is a read failure** (P7-R2), as
  `Compiler.load` has it: a program that `read`s malformed text gets
  `:read-source`, the inner reader's position and the reader error's cause
  — it was `:execution`, with the `ReaderException` as the cause.
- **What `*default-data-reader-fn*` throws is the cause, untouched**
  (P7-R8). A `:line` in the program's own ex-data was taken for the
  position of the failure, and the object replaced by a copy.
- **An upper-case radix is a radix** (H12, P7-R5): `2R101` is 5, on every
  host. It was `Invalid number` on the JVM and Babashka, and 2 on
  ClojureScript, where D-8 had also made `8R17N` — invalid — read as 8.
- **ClojureScript: `-0` is zero, and `1.0` stays `1.0`** (P7-R3, P7-R4).
  `-0` and `-0N` read as negative zero. A float with no fraction is the
  integer there, and the form printers wrote `(/ 1.0 2)` back as
  `(/ 1 2)` — a ratio to Clojure; such a token is kept beside its value,
  as `1N` is. **Changed on ClojureScript:** `(clj->forms "1.0")` is a
  `CljRaw` holding 1 and `"1.0"` where it was the number; `:mode :eval`
  gives the number.
- **A prelude is read as the file it is** (P7-R6): a `.m1clj` prelude
  read its `#?` whenever the script it ran before was `.cljc`-hosted.
- **ClojureScript: `#inst` or `#uuid` with no parser registered is an
  unknown tag** (P7-R7), kept as a `TaggedLiteral` in tooling forms and,
  for evaluation, given to `cljs.reader`'s default parser or refused by
  name — it was `Cannot read properties of null`. An unknown tag read for
  evaluation asks that default parser now, as `cljs.reader` does.
- The example test runner shows a guest read error against its source on
  the JVM again; D-9's wrapper had hidden the position from it.

*Phase 6 of the 2026-09-26 remediation — where the host has the semantic,
it is the host's.*

- **`#'` takes any form** (DIFF-6). `` `#'~v `` — how a macro names the var
  its argument names, as in `` (defmacro bump [v] `(alter-var-root #'~v inc)) ``
  — was a read error: `#'` was refused before anything but a symbol.
  Clojure's reader does not look; the compiler does. **Changed:**
  `#'foo(bar)` reads `(var (foo bar))`, where it was "requires a symbol".
- **Syntax-quote resolves a symbol as Clojure does** (M18, SQ-7).
  `` `Date/.getTime `` is `java.util.Date/.getTime` (it was left
  unresolved); `` `s/String. `` keeps its namespace (it became
  `java.lang.String.`); `` `s/a.b `` is left alone (the alias was
  expanded); and a symbol that merely ends in `__auto__` is qualified like
  any other — only one the reader gensymmed itself is exempt. An
  auto-gensym is named `x__12__auto__`, as in Clojure, not
  `x__G__12__auto__`.
- **A record literal from a hyphenated namespace reads back** (H10).
  `(pr-str (->Rec 1))` in `my-app.core` writes `#my_app.core.Rec{:a 1}`,
  and that was a `TaggedLiteral` in tooling forms and an error in eval
  mode. On the JVM the class is now found and built as `LispReader` builds
  it. **Changed, on the JVM:** the tag is the class name only —
  `#my-app.core.Rec{…}`, which Clojure does not read, no longer does
  either; read with `:mode :eval`, any class with a constructor of that
  arity is built (`#java.util.Date[0]`), as in Clojure, and `*read-eval*`
  false refuses the syntax; an error carries the host's message. Tooling
  forms build only records, and nothing when `*read-eval*` is false.
  Babashka reads both spellings of the map form, as its own reader does.
- **ClojureScript: `#"(?i)a"` reads, and prints back** (M23). It was a read
  error — JavaScript has no `(?i)` group — and a RegExp that carried flags
  printed without them, so a case-insensitive regex came back
  case-sensitive. A regex literal is now `re-pattern`'s, which lifts a
  leading `(?flags)` into the RegExp's flags, and the printer writes them
  back as that group.
- **ClojureScript: `#inst` and `#uuid` are `cljs.reader`'s** (H13). `#inst`
  went through `js/Date.`, JavaScript's date parser: a timestamp with no
  offset was local time, so one source was two instants in two time zones.
  **Changed:** `#inst "2020-01-01T00:00:00"` is UTC, as in Clojure;
  `#inst "2020-02-30"`, `#inst "1"` and `#inst 0` are errors, where they
  read as the 1st of March, the year 2001 and the epoch; `#uuid` takes only
  a string and lower-cases it. `meme.tools.clj.resolve` now requires
  `cljs.reader` on ClojureScript.

*From the adversarial review of Phase 6.*

- **Syntax-quote asks the namespace's mappings, not `ns-resolve`** (P6-R1).
  A var whose metadata was copied from another (potemkin's `import-vars`)
  was named as the other var; `` `java.util.Date `` loaded and initialised
  the class; `` `ns `` in a namespace that refers nothing became
  `clojure.core/ns`; and `` `java.util.Map/entry ``, with `java.util.Map`
  an alias, was taken for a class member. All four now read as Clojure
  reads them.
- **Tooling builds a record only from whole data** (P6-R2, P6-R3).
  `#my.Rec{#?@(:clj [:a 1])}` was built from the reader's own deferred-map
  record, and `#my.Rec[1 1 1]` through a constructor that takes metadata,
  giving a value that threw when printed. Both stay a `TaggedLiteral`.
- **Babashka: a tag `ns.X` calls a factory only when `ns` holds the record
  type `X`** (P6-R5). Any function named `->X` or `map->X` was called.
- **A record with primitive fields inside a syntax-quote** no longer throws
  `NullPointerException`, and an unquote inside a non-record constructor
  literal is refused instead of leaving a `CljUnquote` in the value
  (P6-R4).

*Phase 4 of the 2026-09-26 remediation — evaluation is `clojure.core/load`
with a different reader. A guest source now behaves as its Clojure twin does
under `load`, `load-file` and `load-string`.*

- **A guest source's `set!` of a compiler var no longer reaches its caller**
  (C6). After `(run-string "set!(*unchecked-math* true)")`, or a `require`
  of a guest namespace that opens with `set!(*warn-on-reflection* true)`,
  the caller's value was changed: its arithmetic silently wrapped. On a
  thread with no bindings the same load threw `Can't change/establish root
  binding`. Every path — `run-string`, `run-file`, `require` and `load-file`
  through the loader — now loads inside one
  `meme.tools.run/with-load-context`, which binds what `Compiler.load`
  binds: `*ns*`, `*warn-on-reflection*`, `*unchecked-math*`,
  `*data-readers*`, `*read-eval*`, `*file*` and the source name. There were
  four hand-written frames, each a different subset.
- **A guest file is its own `*file*`** (M24, H3). `run-file` left the
  caller's `*file*`, so a `defn` in `app.m1clj` reported whoever called
  `run-file` as its `:file`, and a compile error named the caller. It is the
  file's absolute path now, as under `load-file`, and a stack frame of the
  file's code names it (`app.m1clj:12`) where it named the caller's file.
  **Changed:** `load-file` of a guest file binds the absolute path too, where
  it bound the path as given; and `run-string` binds `*file*` to nil, as
  `load-string` does, where it left the caller's — a var defined from a
  string reports `NO_SOURCE_FILE`. Pass `:file` and `:source-name` to
  `run-string` when the text came from a file. A lang's `:run` receives both
  from the loader, where it received `{}`.

- **`meme run` runs a file as the host runs one** (H7, M19, M24).
  - Under Babashka it evaluated in the task namespace `user-<uuid>`, new on
    every run, so a `::kw` a script wrote out differed each time. It starts
    in `user`, as `bb x.clj` and `clojure -M x.clj` do.
  - `*file*` is the script, and a var's `:file` with it; it was
    `NO_SOURCE_PATH`.
  - Everything after the script's path is the program's, verbatim.
    `meme run f.m1clj --platform cljs` gave the program no arguments and
    silently ran the `:cljs` branch of every reader conditional; `--lang`
    after the file was taken by the CLI; `--` was dropped.
    `*command-line-args*` is nil when there are none, where it was `[]`.
  - **Changed:** the usage is `meme run [--lang name] <file> [args...]`.
    `--lang` goes before the file, and any other option there is an error.
    `-T:meme run` no longer forwards unknown keys to the reader.

- **The REPL is the host's** (M25, H7). It was a hand-rolled loop; it is
  `clojure.main/repl` with a guest reader.
  - `*1`, `*2`, `*3` and `*e` are set. `inc(*1)` was a NullPointerException.
  - A `set!(*warn-on-reflection* true)` typed at the prompt holds for the
    session and ends with it; it changed the caller's value.
  - `bb meme repl` starts in `user`. It evaluated in Babashka's task
    namespace `user-<uuid>` while the prompt, rewritten, said `user`.
  - **Changed:** after an error the rest of the line is still read and
    evaluated, as in Clojure's REPL (`/(1 0) println(:after)` prints the
    error, then `:after`); the rest was abandoned. An evaluation error is
    printed by the host (`Execution error (ArithmeticException) at …`), a
    reader error against the input with a caret, as before. A `:prelude`
    that throws is reported and the session goes on.

- **A `#?@` at the top level is refused, as `load` refuses it** (G6-1).
  A file is read form by form, and a splice has nothing to splice into
  there: Clojure's error is "Reader conditional splicing not allowed at the
  top level". The eval reader spliced the branch in as top-level forms, so
  a guest file ran where its Clojure twin does not load. **Changed:** it is
  that error now, in `run-string`, `run-file`, the loader, the REPL and
  `{:mode :eval}`, when a branch is selected; with no branch for the
  platform nothing is read, as before. Tooling forms keep the conditional.

- **A compiled guest namespace loads its classes** (P4-2). With the loader
  installed, `require` read a guest source whenever it found one — also
  when a newer `__init.class` sat beside it, which Clojure loads instead.
  An application built with `meme build` and run with its sources still on
  the classpath evaluated every guest namespace again at startup. The
  loader now makes `RT.load`'s choice: the class when it is newer than the
  source, the source otherwise.
- **`meme.loader/uninstall!` no longer removes someone else's patch**
  (P4-1). It restored `clojure.core/load` to what it was before `install!`,
  silently dropping anything that patched `load` in between. A later patch
  is left in place now, and the loader's function passes calls through
  until the next `install!`.

From the adversarial review of Phase 4:

- **The REPL dropped a form typed after a discard that spanned lines**
  (P4-R1). `#_println("a") #_println(` then `"b") println("c")` evaluated
  nothing; `1 #_2 #_` then `3 4 5` gave `1 5`. A discard after the last form
  was a unit of its own, and rode on the next form once a line added one;
  the reader's count of finished units then pointed one too far. Every
  top-level discard is a unit of its own now.
- **A legacy `:run-fn` has its forms expanded again** (P4-R2), in
  `meme.tools.run/run-string` and `meme.tools.repl/start`. The
  `:split-units` / `:prepare-unit` pair is unaffected.
- **The loader comes back after being taken out of the var** (P4-R3).
  `with-redefs` around anything that installs the loader — `run-string`
  does — restores `load` to its earlier value. The loader then counted as
  installed and was not there; `install!`, and `uninstall!` + `install!`,
  both left it so. `install!` now checks, on every call, whether a call
  through the var reaches it.
- *(P4-R4, which made a top-level `#?@` read under Babashka as Babashka
  reads it, was taken back by decision D-11; see above.)*
- **`meme run` shows an error against the text it came from** (P4-R6). A
  read error in a file the script loaded was printed with the script's own
  line of that number underneath. Read errors now carry `:file` in their
  ex-data (nil for a string), set by `meme.tools.run/run-string`; the CLI
  shows the script's against the script, another file's against that file
  under its name, and a string's without a source line.
- **`meme --lang m2clj run f` works again** (P4-R7): an option written
  before the command.
- **`meme run` flushes what the script printed before it failed, and under
  Babashka honours `:babashka/exit`** (P4-R9), as `bb x.clj` does.
- **REPL** (P4-R11): input that ends inside a form is reported, as both
  hosts report it, where the session ended silently; a read error thrown
  again (`throw(*e)`) is shown against the input it was read from; under
  Babashka a read error is shown with its source line and caret again — it
  arrives wrapped by SCI and was printed as an evaluation error.
  `(require 'guest.ns :verbose)` prints its `(clojure.core/load …)` line.

*Phase 3 of the 2026-09-26 remediation — evaluation is a lowering mode. The
runner, the REPL and the loader read with `:mode :eval`: the reader selects
reader-conditional branches and expands syntax-quotes as it lowers each node,
where two passes over finished forms used to. `m1clj->forms` and the other
tooling readers are unchanged.*

- **Metadata is evaluated like everything else** (C3). The two passes never
  walked metadata, so `def(^{:private #?(:clj false :cljs true)} v 1)` made a
  private var (the conditional record is truthy), `^{:k 0xFF}` carried a
  `CljRaw`, `^{:tag #?(:clj String)}` failed to compile and a syntax-quote in
  metadata stayed a record. All four now give what Clojure gives. A `#?@`
  inside a metadata map is spliced (AST-12), and `^#?(:clj String) s` and
  `#'#?(:clj v)` work (M17).
- **A reader conditional's features are checked as Clojure checks them**
  (M16): in order, until one matches. `[#?(:cljs 1 :else 2)]` is an error on
  the JVM — it read as `[]`, silently dropping the branch — and so is a
  feature that is not a keyword. `#?(:clj 1 :cljs)` and `[#?(:cljs)]` are
  accepted, as in Clojure, where every odd conditional used to be refused.
- **A branch that is not selected does not run data readers** (H11):
  `#?(:cljs #inst "bad" :clj 2)` is `2`. Everything else in such a branch is
  still checked, as under Clojure's `*suppress-read*`.
- **Babashka takes a `:bb` branch** (H6). `bb meme run` selected for `:clj`
  alone, so `#?(:bb println("bb") :clj println("clj"))` printed `clj` where
  the same form in a `.cljc` run by `bb` prints `bb`. The reader selects for
  the host's feature set — `#{:bb :clj}` on Babashka — in source order.
  `:features` in the reader opts names another set; the single `:platform`
  keyword is still read.
- *Found by Phase 3's adversarial review, in this phase's own work:*
  - **`{:mode :eval}` read `::a` as a call** when the caller named no
    resolver: `(case :user/a ::a 1 2)` evaluated to `2`, `'[::a]` held a
    list, `#::{:a 1}` lost its namespace. On JVM/Babashka eval mode now
    resolves `::kw` and syntax-quoted symbols against `*ns*` by default, as
    Clojure's reader does. `run-string`, the REPL and the loader always
    passed resolvers and were not affected.
  - **An unquote spelled as a list let a `~` through**:
    `` `(clojure.core/unquote ~x) `` evaluated to the internal record
    `CljUnquote`. It is the located error it was before Phase 3.
  - **`input-state` called complete input `:invalid`** when a later form
    used a tag, record or alias that an earlier form of the same input
    defines. A name that does not resolve is the loop's to report; the
    input is `:complete`. (Changed: a lone `::nosuch/kw` is `:complete`,
    was `:invalid`; it was never `:incomplete`.)
  - **A list's position follows Clojure's reader**: `^:m (a)` is at its
    `^`, `^:m ()` and `^:m #(…)` have a position, and the body of `#(f %)`
    is at its paren.
  - **Reader options are checked**: an unknown `:mode` and a `:features`
    that is not a set are errors. `{:mode :evaluate}` read as tooling and
    `{:features [:clj]}` selected the wrong branch, silently.
  - **ClojureScript**: an integer beyond 2^53 in a branch that is not
    selected, and a `1N` inside a `#_` discard, no longer make a file
    unreadable; `forms->clj` writes `1N` back instead of printing the
    internal record; a duplicate `1N` key is reported as `1N`.
- **ClojureScript: one `1N` no longer makes a file unreadable** (H11). A
  literal ClojureScript has no value for — `1N`, `1.5M`, a ratio, hex,
  octal, radix — was refused while the AST was built, so
  `#?(:clj 0xFF :cljs 255)` could be neither formatted nor read for
  `:cljs`. The token is now kept. `m1clj->clj`, `clj->m1clj` and the
  formatters write it back as written; a tooling form holds it as a
  `CljRaw` whose value is a `CljUnsupported`, never a number; and reading it
  with `:mode :eval`, in a branch that is selected, is the same error as
  before, by name. **Changed:** `m1clj->forms "42N"` on ClojureScript
  returns that `CljRaw` where it threw.
- **ClojureScript reads octal escapes** (G3-1): `\o101` and `"\101"` are
  `A`, as on the JVM and in `cljs.tools.reader`. They were refused.
- **ClojureScript: an invalid radix literal or a zero denominator is
  invalid**, as on the JVM — `37r1`, `2r2`, `2r1N`, `1/0`. They were
  reported as unsupported, which they are not: Clojure refuses them.
- *By design, now documented* (G6-7): two `#()` with the same text in one
  set, or as two keys of one map, are refused as a duplicate key, where
  Clojure reads two functions. `#()` lowers to `(fn* [%1] …)` with plain
  parameters; see "Anon-fn parameters inside syntax-quote" in
  `doc/design-decisions.md`.
- **`step-evaluate-reader-conditionals` selects as the reader does** (D-4).
  The stage is kept for callers that hold tooling forms, and had its own
  rule: one `:platform` keyword, no check of a feature, and a count that
  had to be even. It now takes `:features` (a set; `:platform` is still
  read), defaults to the host's features, refuses `#?(:else 1)` and
  `#?(1 2)`, and reads `#?(:clj 1 :cljs)` as `1` on the JVM, as Clojure
  does. Its docstring lists what a pass over forms cannot do — it does not
  reach metadata — and `m1clj->forms`, `m2clj->forms` and `clj->forms`
  document `:mode :eval` in its place.
- **Evaluated code knows its line** (H3, the forms half). A list read for
  evaluation carries `{:line :column}`, as one Clojure's reader reads does,
  so a var's `:line` is the line of its `defn` and a compile error is
  reported where it is: `Syntax error compiling at (5:1)` for an unresolved
  symbol on line 5, which was reported at the caller's position. A call
  written `f(x)` is at its head. Tooling forms (`m1clj->forms`) carry no
  position, as before. `run-file` still binds no `*file*` (M24, Phase 4).
- **An unknown tag is an error when code is evaluated** (M22):
  `run-string "#foo 1"` returned a `TaggedLiteral`. It now throws `No reader
  function for tag foo`, as Clojure does, after asking
  `*default-data-reader-fn*` when one is bound; a record literal whose class
  does not exist is an error too. `m1clj->forms` and the other tooling
  readers still return the `TaggedLiteral`, which a printer writes back.
- **A collection counts what its conditionals yield** (G6-6): `{#?(:cljs 1)}`
  is `{}` and `#{#?(:cljs 1) #?(:cljs 1)}` is `#{}` on the JVM, where they
  were an odd map and a duplicate key. The same holds inside a conditional's
  own body, so a nested `#?@` shifts the pairing as it does in Clojure.
  `meme format` no longer refuses `{:a #?(:clj 1) #?(:cljs 2)}`.
- **A conditional that yields no form cannot be the operand of a prefix**
  (M17, decision D-3). `'#?(:cljs a) b` evaluated `(quote)` and
  `[#_#?(:cljs 1) 2 3]` gave `[2 3]`; Clojure reads `(quote b)` and `[3]`,
  because its prefix readers take the next form instead. Both are now an
  error that says so, and so is a `#?@` in that position.
- **``#(f `%)`` quotes a gensym** (G6-4), as in Clojure, not `ns/%1`.
- **`~x` inside a discard or metadata needs a syntax-quote too.** The check
  moved into the reader, which sees both; it used to walk forms only.

- **A syntax-quote quotes what does not evaluate to itself** (G6-8):
  `` `#inst "2020-01-01" `` expands to `(quote #inst "…")`, as in Clojure, and
  so does a `#uuid` or an unknown tag's `TaggedLiteral`. It was returned bare.
  A keyword, a number, a character and a string are still written as they are.
- **Metadata on `()` survives a syntax-quote** (G6-5): `` `[^:k ()] `` keeps
  the `^:k`. Every other collection already did.
- **A syntax-quote or an unquote is not a metadata map** (G6-2): `` ^`x y ``
  gave `y` the metadata `{:form x}`, the fields of the record that stands for
  the syntax-quote in tooling forms. It is refused, as in Clojure.
- **Metadata cannot be applied to a number in any notation** (G6-3):
  `^:k 0xFF`, `^:k 1e3` and `^:k A` were accepted and the metadata
  dropped, where `^:k 255` was refused. All are refused now, and so is
  `^:k ::kw` read without a keyword resolver.
- **Only `(fn* [%1] …)` is taken for a `#()` inside a syntax-quote.** The
  shape rule that gensyms a `#()`'s parameters also matched `fn`,
  `clojure.core/fn` and `cljs.core/fn`, from when `#()` lowered to `fn`. A
  hand-written `` `(fn [%1] …) `` is qualified to `ns/%1` again, as Clojure
  qualifies it.

*Phase 2 of the 2026-09-26 remediation — a discard is trivia that carries a
form. `#_` fetches its operand like any prefix, and wherever an expression is
fetched a discard is stepped over and parked on what follows it; it is never a
child.*

- **A `#_` among a stacked discard's operands is one more discard** (H5):
  `[#_#_ a #_b c d]` is `[d]`, as in Clojure. It was `[c d]` on every path.
- **An error inside a discard is an error wherever the discard is written**
  (M1, M2, R6): behind a prefix operator (`'#_{:a 1 :a 2} y`), inside a guest
  `#()` (`#(#_{:a 1 :a 2} inc(%))`), before a closing delimiter and at the end
  of a file. The discard behind a prefix and the one in a guest `#()` were
  never lowered.
- **`#()` arity counts a `%` in a discard written directly in the body**
  (H1, D4): `#(#_%2 vector(%1))` takes two arguments, and so does a discard
  before the `#()`'s `)`. `m1clj->clj` of a `#()` whose body is not a call
  writes `(fn …)` from the same signature the reader builds, with its
  discards and comments: `#(% #_%2)` is `(fn [%1 %2] %1 #_%2)`.
- **A comment between stacked `#_` markers is kept** (H4) by every writer:
  `[#_ ;; keep` + newline + `#_ 1 2 3]` lost the comment.
- **A discard no longer shifts a pairing** (M4): `{:aa 1 #_#_ :k v :b 2}`
  formatted `:b` into the value column, and a discard in `#?(…)` or `#:ns{…}`
  did the same.
- **m2clj keeps `quote(#_ a)` a call** (C4): it was written back as `'#_a`,
  which quotes the next form.
- **The comment before a guest `#()` body call's `)` reaches Clojure** (G1-1),
  and **a discard at the start of a guest `#()` body does too** (D4):
  `m1clj->clj` of `#(#_a inc(%))` is `#(#_a inc %)`.
- **`(#_x)` converts to m1clj and m2clj with its discard** (G1-2): it was
  written as `()`. m1clj now reads `(#_x)` as the empty list.
- **A comment at a clj `#(`'s open or close paren is written once** (M6):
  `to-m1clj` wrote it twice, because the `#()` body list reused the anon-fn's
  tokens.
- **m2clj's quote collapse keeps what was written around the quote** (C5,
  planned for Phase 7): `(#_a quote x)` stays a call, and a comment or
  discard before `x` goes before it in `'x`.
- **A `#()` inside a discard inside a `#()` is refused as nested**, as in
  Clojure.
- **Line numbers after a shebang are right** (M13): the reader stripped the
  `#!` line, newline included, before parsing, so every read error and caret
  after it was one line early, in `run`, `format` and `to-clj` alike. A BOM
  and a shebang are trivia now; nothing is edited before parsing, and a BOM
  takes no column. (Var `:line` metadata is H3, still open for Phase 4.)

*Phase 1 of the 2026-09-26 remediation — where the one reader disagreed with
Clojure.*

- **`##NaN` in a set or as a map key reads** (M5). Duplicate detection
  counted keys and looked each up again, and NaN is not equal to itself, so
  even a single `##NaN` threw a NullPointerException, on every path. Clojure
  reads every `##NaN` as one boxed Double and compares keys identity first,
  so `#{##NaN}` reads and `#{##NaN ##NaN}` and `#{[##NaN] [##NaN]}` are
  duplicate keys; the toolkit's resolver now returns one box too. On
  ClojureScript, as in `cljs.tools.reader`, two NaNs are two keys.
- **Metadata is read before its target** (AST-10), as Clojure's reader does,
  outermost marker first: `^{:a 1 :a 2} {:b 1 :b 2}` is a duplicate `:a`,
  and `^42 {:b 1 :b 2}` a metadata error. The target's error came first.
- **An error at end of input has a position** (M8). The parser's error node
  had no token, so the eval path printed none and the AST path said
  `(line 1, col 1)`; the node now carries a zero-width `:eof` token.
- **A map a `#?@` was spliced into carries no reader position** (READ-14);
  the metadata the user wrote stays, `:line` and `:file` included.

*Phase 0 of the 2026-09-26 remediation (`doc/remediation-plan-2026-09-26.md`).*

- **A comment directly before `#?(`, `#?@(`, `#:ns{` or `#::{` is no longer
  deleted** (C1). Every writer did it — `format`, `to-clj`, `to-m1clj`, in all
  three guests — and `meme format` writes in place: 40 comment lines in 13
  files of the vendored libraries and this repo's own sources. These nodes are
  spelled with two tokens, and the comment rides on the first, the prefix;
  `ast/build` took the node's trivia from the delimiter because it tried the
  fields in a fixed order. Trivia and position now come from the node's first
  token by source offset, so the node's `:pos` is the `#?`, not the `(`.

- **Macro-writing macros and `once-only` compile** (C2). A `~` or `~@` that
  was an ITEM of a nested backtick — `` `(defmacro ~nm [] `(identity ~~v)) ``
  — threw "Unquote (~) not in syntax-quote". The expander decided locally
  whether an unquote was legal, from an `:inside-sq` flag that one call site
  set and the item-position call sites did not. The flag is gone: the walker
  keeps every unquote for the enclosing level to consume, and
  `expand-syntax-quotes` checks once, by counting backtick levels on the
  source form, for an unquote that no level consumes. A top-level `~x` is
  still an error; its message is now "Unquote (~) has no matching enclosing
  syntax-quote". Counting on the source rather than looking for survivors in
  the expansion is what keeps `` `(foo #?(:clj ~x)) `` converting: tooling
  mode quotes the conditional whole, and its `~x` does have a backtick.

- **`.m1cljc` transpiles to `.cljc` and `.m1cljs` to `.cljs`** (H8). Every
  guest extension became `.clj`, so a `.m1cljc` holding `#?(…)` turned into a
  `.clj` that `require` rejects ("Conditional read not allowed"), and `meme
  build` could not compile it. Each lang map now carries `:host-extensions`,
  the host extension each guest extension compiles to (unlisted means
  `.clj`); `transpile`, `to-clj`, `to-m1clj` and `to-m2clj` derive their
  output paths from it, so `to-m1clj` of a `.cljc` now writes a `.m1cljc`.
  `build` AOT-compiles `.clj` and `.cljc` outputs and leaves `.cljs` alone,
  and reads a `.cljc` `ns` form with reader conditionals allowed. The table is
  read through `meme.registry/host-extension`, `host-path` and `guest-path`,
  each taking the lang map, so a `--lang path.edn` lang's own table is used.
  One consequence for native Clojure: clj-lang's table maps `.cljc` to
  `.cljc`, so `to-clj` of a `.cljc` under clj-lang rewrites that file in
  place, reformatted, as `to-clj` of a `.clj` always has. It used to write a
  `.clj` beside it, which then shadowed the `.cljc` on the classpath.

- **A single file passed to `transpile` or `build` lands on its namespace's
  path** (M20). `transpile src/app/core.m1clj --out out` wrote
  `out/core.clj` — off the classpath path of `app.core`. A file input now
  takes its output path from the `ns` it declares (`out/app/core.clj`); a file
  with no `ns` form keeps its name. A directory input still mirrors the
  directory.

- **The JVM loader follows Clojure's extension precedence** (M21). It tried
  every guest extension before native loading, so `require` loaded a
  ClojureScript `.m1cljs` source on the JVM, and a `.m1cljc` beat a native
  `.clj`. It now searches host extension by host extension, `.clj` then
  `.cljc`, guest before native within one: `.m1clj` still beats `.clj`.

*Tier 1 of the 2026-09-17 second-opinion review — the two data-loss findings.*

- **The formatter no longer deletes stacked discards.** `[#_#_ 1 2 3]`
  formatted to `[#_2 3]` in all three guests, losing the first discarded form
  and any comment written inside it. `meme format` is in-place by default, so
  the loss went to disk. The parselet had always recorded the stacking on the
  CST (`:extra-tokens` / `:discarded-forms`), but `ast/build`'s `:discard`
  branch built `CljDiscard` from `:form` alone and `CljDiscard` had nowhere to
  put the rest. The node gained a `:stacked` FIELD — a field, not trivia,
  because these are parsed operands that a walker has to be able to rebuild —
  and each guest's printer renders N+1 markers followed by the operands in
  source order. A comment on any operand now survives. A comment *between*
  the markers (`#_ ;; c` + newline + `#_ 1 2`) is still deleted; it closes
  with the discard redesign in the 2026-09-26 remediation plan.

- **A discarded form is read before it is thrown away**, as `clojure.core`
  reads it. Both `cst-reader/read-forms` and `ast/lower/ast->forms` dropped
  `:discard` nodes *before* anything read their contents. The visible cost was
  in the REPL: `#_do(` classified as complete, the prompt came back, and the
  next line — written by the user inside the discard — was read as a top-level
  form of its own and EVALUATED. `println("discarded")` printed. Errors inside
  a discard now surface too, so `#_{:a 1 :a 2}` is a duplicate-key error and
  `#_::nosuch/kw` an invalid-token error, matching Clojure; the `::alias/kw`
  divergence recorded in `doc/design-decisions.md` is closed by the same
  change. The drop is by node type, never by a nil return — `nil` is a
  perfectly good child. Three kinds of discard are still not read: one
  stepped over by a prefix operator (`'#_{:a 1 :a 2} y`), one directly inside
  a guest `#()` on the `m1clj->forms` path, and errors raised after reading
  (`` #_`~@x ``). `doc/PRD.md` lists them under Known limitations.

*The 14 findings of the 2026-09-17 review. The review and its remediation
plan were removed from `doc/` once the work landed; both are in git history
at `2edeeeb`, and the ten batch commits between `b9d1662` and `26794d1` are
the batch-by-batch record.*

- **The formatter no longer deletes disabled source.** `^#_dead :m x`
  formatted to `^:m x`, and `^:m #_one ^:n #_two x` to `^:m ^:n #_two x`.
  The AST preserved the discards; the metadata renderer emitted only the
  marker nodes' comments. Confirmed through `bb meme format` rewriting a file
  on disk. m2clj's quote collapse lost closing comments the same way —
  `quote(x ;keep\n)` became `'x` — and now declines to collapse when
  anything would be lost.

- **Record literals survive evaluation.** `run-string
  "record?(#user.R{:a 1})"` returned `false`: four walkers matched records
  through `map?` and rebuilt them as plain maps, losing the runtime type and
  every protocol implementation.

- **Duplicate `nil` and `false` keys are rejected**, as Clojure rejects them.
  `{nil 1 nil 2}` read as `{nil 2}`, `#{false false}` as `#{false}`. The
  duplicate detector returned the duplicate VALUE and all nine call sites
  tested it with `when-let`, so a falsy duplicate read as no duplicate.

- **Data readers receive decoded values, not notation wrappers.**
  `#inst "\u0032026-01-01"` — valid Clojure — threw `CljRaw cannot be cast to
  CharSequence`. Every token type the resolver wraps was affected: escaped
  strings, e-notation, hex, octal, radix, escaped chars, at any nesting depth,
  including a record literal's field values.

- **A qualified symbol is never an anonymous-function parameter.**
  `#(identity user/%)` read as a one-argument function where Clojure reads a
  zero-argument one, and `#(user/%foo)` was rejected although Clojure accepts
  it. Three namespace-blind sites, all fixed together.

- **The whole numeric token is validated, on both platforms.** ClojureScript
  read `1x` as 1, `1.5.5` as 1.5, `0b101` as 0 and `123abc` as 123 —
  `js/parseInt` and `js/parseFloat` consume a valid prefix and return. A
  shared gate now applies Clojure's own LispReader patterns. `0x` reports
  `Invalid number: 0x`, matching `read-string`, where it previously said
  `Empty hex literal`.

- **A syntax quote names the var it resolved.** After
  `:refer [join] :rename {join combine}`, a macro body `` `combine `` expanded
  to the nonexistent `clojure.string/combine` and failed with "No such var".

- **The REPL reads one unit, evaluates it, then reads the next.**
  `ns(probe) ::x` printed `:user/x` while moving the prompt to `probe`; a
  require followed by `::alias/x` on the same line failed before the require
  could run. The REPL now drives the file runner's own
  `split-units`/`prepare-unit` pair. **Behaviour change:** units above an
  error have already run, matching `clojure.main/repl`. A supplied
  `:resolve-symbol` is now actually installed — passing it used to disable the
  default and install nothing.

- **The guest `load` branch is a faithful `clojure.core/load`.** A relative
  `load("part")` inside a required `.m1clj` file could not find its sibling;
  a required file inherited the caller's `*file*` (and its `defn`s inherited
  the caller's path in their `:file` meta); and two mutually-requiring
  `.m1clj` namespaces recursed to `StackOverflowError` instead of reporting
  `Cyclic load dependency`. Cross-language `.clj` ↔ `.m1clj` cycles are caught
  too.

- **`:head-line-slots` no longer reorders arguments.** A custom
  `{:head-line-slots #{:params}}` turned `defn(f [x] x)` into `defn([x] f x)`,
  which re-reads as a different form. No shipped style triggered it; the
  documented extension axis did. Fixed in all three guest printers.

- **A file's own `ns`, `require` and `alias` reach the forms below them**
  (F8). `clj-run-fn` composed all four stages over the whole source before
  anything was evaluated, so by the time the first form ran the last had
  already been read and its syntax-quotes expanded against the CALLER's
  namespace. `ns(review.fresh)` then `` `my-var `` yielded `user/my-var`; a
  file requiring `[clojure.string :as strx2]` and then writing `` `strx2/join ``
  yielded `strx2/join`. Now `review.fresh/my-var` and `clojure.string/join`.
  `meme.tools.run/run-string` takes an injected `:split-units` + `:prepare-unit`
  pair — split once, then read-and-evaluate one top-level form at a time, as
  `clojure.core/load` does. The REPL was always the control: it read one input
  at a time and was right throughout. Data readers registered earlier in a file
  are honoured below that point as well.

- **`::kw` resolves at read time against the live namespace on every eval
  path** (F7). With no resolver, `::hello` was deferred to a literal
  `(clojure.core/read-string "::hello")` that survived into evaluated code, so
  it resolved wherever the enclosing form was *evaluated*:
  `defn(get-kw [] ::hello)` defined in `review.origin` and called from `user`
  returned `:user/hello`, and under `quote` the value was a two-element list
  rather than a keyword. Both now yield `:review.origin/hello`.
  `default-resolve-keyword` moved to `meme.tools.clj.run` and is injected on
  every eval path, so the runner and the REPL resolve through one function.

- **An unregistered auto-resolve alias throws, as in `clojure.core`.**
  `::nosuch/kw` fell back to `(keyword "nosuch" "kw")` — on the eval path that
  would have replaced a correct throw with a silently wrong keyword. Measured
  against the oracle: Clojure resolves `::alias/kw` through `ns-aliases` only
  (`::clojure.string/x` throws even with the namespace loaded) and throws for
  an unknown alias even in a reader-conditional branch it does not select.
  `#::nosuch{…}` gets its own "Unknown auto-resolved namespace alias" message,
  so the synthetic probe keyword never leaks into the error.

- **The runner and the REPL no longer leak a file's namespace to the caller**
  (F10). Nothing bound `*ns*` in the eval pipeline, so after
  `(run-file "app.m1clj")` the caller's `*ns*` pointed at app's namespace and
  every later unqualified resolve in the caller went there. `slurp` in
  `run-file` stays outside the frame, so a missing file still throws from the
  same place. An `ns` typed at the REPL prompt still persists across inputs —
  the same contract as `clojure.main/repl`.

- **`meme format` no longer deletes `#_` discard forms from disk** (F1). Every
  printer already had a correct `#_` branch; an `effective-ast-children` filter
  in each of the three printers made it unreachable, and a second filter in
  each of the three api bridges dropped top-level discards. A discard that
  precedes a call's head is re-seated as a leading argument, in order —
  `(#_a f x)` becomes `f(#_a x)` — because a discard emitted as the head would
  swallow the whole call. A headless paren whose children are all discards
  collapses to `()`: the form is preserved, the text is not, and the shape
  occurs zero times in the 252 vendored files.

- **A leading comment no longer explodes a call that fits** (F19), and
  **binding vectors keep their trailing and pre-close comments** (F22). The
  head's comments are hoisted out of the geometry group and the width is
  measured on the comment-free head; a bracket collection reached through a
  slot renderer now gets its close-trivia threaded the way lists always did.

- **`--check`, `--stdout` and `--out` are honoured after a second filename**
  (F2). `:args->opts [:file]` made babashka.cli stop parsing options once the
  positional slot was full, so the flags were silently dropped and the command
  wrote when told not to — exiting 0. All nine dispatch entries bind
  `(repeat :file)`; `run` keeps `[:file]` deliberately, since it forwards the
  rest to the program as `*command-line-args*`.

- **`format --style clj` no longer rewrites a `.m1clj` file into
  S-expressions in place** (F14), and **output-path collisions are detected
  before the first write** (F15). Several inputs mapping to one output used to
  destroy all but the last while reporting each as converted; both write loops
  pre-flight the whole batch, de-duplicating by canonical path first.

- **`meme format` no longer duplicates the shebang on a file with no forms**
  (F18). Preamble preservation is derived from `(= path out-path)` rather than
  from which command is running. The defect was larger than filed: it hit
  `--stdout` too, applied to BOMs as well as shebangs, and grew the file by one
  preamble per run without bound.

- **An auto-resolved keyword inside `#()` survives** (F4), and **a type hint on
  a bare `%` is kept through the rename** (F21). `CljAutoKeyword`,
  `CljDeferredMap` and the ClojureScript `CljReaderConditional` polyfill are
  defrecords, so `map?` is true and a generic walker rebuilt them as plain
  maps, losing the sentinel every later stage keys on. A reader conditional is
  a container, not a leaf: Clojure's `#()` reader reads every feature/form
  pair, selected or not, so a `%` in any branch registers an argument, and
  treating `#?` as a leaf under-counted the arity.

- **A call head keeps its notation only when the text re-reads to the same
  form** (F3, F20). In m1clj and m2clj a prefix notation binds to the next
  complete form *including* its call suffix, so `(@f x)` printed as `@f(x)`,
  which re-reads as `(clojure.core/deref (f x))` — a conversion advertised
  as lossless was changing what the program does. The printer now emits the
  explicit-call spelling for `'f` → `quote(f)`, `@f` →
  `clojure.core/deref(f)`, `#'f` → `var(f)`, and for `~f` / `~@f` the list
  form Clojure's own reader produces, `clojure.core/unquote(f)` /
  `clojure.core/unquote-splicing(f)`. m2clj additionally stops re-sugaring
  an explicit `(quote f)` head back to `'f`, a case m1clj already passed
  (F20). Self-delimiting heads — `#()`, `#{}`, `#:ns{}`, `#?()`, `#""`,
  `[]`, `{}`, nested calls, atoms, and m2clj's bare parens — are untouched.

- **A syntax-quoted, tagged, or metadata-carrying call head is now refused
  rather than mis-converted** (F3). These have no spelling in an
  M-expression surface that names the head alone, so `clj->m1clj`,
  `forms->m1clj` and `format-m1clj-forms` throw
  `:m1clj/unrepresentable-head`. **This surfaces a pre-existing defect; it
  does not withdraw working behaviour.** `(defn f (^String [x] x) …)`,
  `(reify P (^String m [this] …))` and `^{:once true} fn*` never
  round-tripped: the tag relocated silently from the head onto the
  enclosing list, and both `=` and `pr-str` reported success, which is why
  it went unnoticed. Measured over the 252 distinct vendored files, 13
  top-level forms refuse against 44 deref and var heads the same rule
  repairs. `bb meme to-m1clj` reports the file and every offending line at
  once, converts the rest of the batch, and exits 1. The remedy is to move
  the notation off the head in the source; no converter flag changes it.

  Worked example — before, this converted silently and wrongly:

  ```
  (defn f (^String [x] x) ([x y] x))
    → defn(f ^String [x](x) [x y](x))
    → (defn f ([x] x) ([x y] x))   ;; ^String moved from [x] to the arity list
  ```

- **`(clojure.core/unquote x)` written out by hand is an unquote inside a
  syntax-quote**, matching `LispReader/isUnquote`. meme's reader lowers
  `~x` to a `CljUnquote` record so the printer can restore the `~`;
  Clojure's lowers it to that list. Both are the same form, and the
  expander now tests for both (`meme.tools.clj.forms/sq-unquote?`,
  `sq-unquote-splicing?`). The standalone-splice check moved above the
  collection branches to keep Clojure's order, so
  `` `(clojure.core/unquote-splicing f) `` raises "splice not in list" as
  it does in Clojure instead of expanding as an ordinary list.

- **A syntax-quoted `#()` compiles** (F6). Inside a syntax-quote the generated
  `%1` parameter was namespace-qualified along with everything else, producing
  `user/%1` in the parameter vector — a parameter symbol may not be qualified,
  so the emitted form failed to macroexpand. Parameters are now gensymmed per
  anon-fn form, matching what Clojure's reader achieves by lowering `#()` to an
  auto-gensym token. Per-form rather than per-syntax-quote, so two `#()` in one
  syntax-quote get different parameters and a bare `%1` written outside any
  `#()` still resolves, both as in Clojure.

  The rule keys on the parameter vector's shape, because the forms tier carries
  no marker distinguishing a reader-generated `%1` from a hand-written one —
  measured, `#(inc(%))` and `fn([%1] inc(%1))` produce byte-identical forms. So
  a hand-written `(fn [%1] …)` inside a syntax-quote is gensymmed too, where
  `clojure.core` gives `user/%1`. Recorded in `doc/design-decisions.md`, and
  bounded by how narrow the shape test is: `(fn [x %1] …)` and `(fn [%2] …)`
  are untouched.

- **Requiring a guest's entry point registers the lang** (F16). Self-registration
  lived only in each guest's `api` namespace, so an embedder who required
  `m1clj-lang.run` alone got an empty registry — and `meme.loader` is
  registry-driven, so it installed and then matched no extension, and `require`
  of a `.m1clj` namespace failed with "Could not locate". The README's
  "auto-installed" paragraph promised otherwise. The CLI was unaffected because
  it requires the api namespaces itself, and the existing loader test masked it
  by requiring `m1clj-lang.api` at the top, with a comment saying the suite
  broke without it.

  `<lang>-lang.run` and `<lang>-lang.repl` now require `<lang>-lang.api` for its
  load-time side effect, and the api reaches back through a `delay` over
  `requiring-resolve` that holds the Var, so the lang map stays redefinable.
  Measured cost: cold `require` of `m1clj-lang.run` goes from 0.96s to 1.31s
  (min of six), because the entry point now transitively loads the guest's
  printer and formatters.

- **`#_` is transparent to a prefix reader macro's operand** (F5). `'#_a b`
  read as `(quote nil)` followed by a stranded `b`; `#'#_a b` and `^:m #_a b`
  threw outright. A discard is not a value, so the prefix binds past it —
  `(quote b)`, `(var b)`, and the metadata on `b`, as in Clojure. Fixed in the
  Pratt engine via `parse-operand` and a new grammar key `:transparent-nodes`,
  so all eight prefix notations in all three guests are covered at one seam.
  The discarded text is preserved and written back in place, as leading
  `:discard` trivia on the operand — `'#_a b` formats to `'#_a b`.

  One input changes shape: `` `[~#_ x] `` now raises "Unclosed vector" instead
  of quietly producing a form, because `~` binds past the discard and nothing
  is left in the vector for it. `clojure.core/read-string` raises "EOF while
  reading, expected ]" on the same input, so this is parity.

- **Record literals read back as records** (F12). `#my.ns.Rec{:a 1}` and
  `#my.ns.Rec[1 2]` produced a `TaggedLiteral`; they now call the record's
  map and positional factories, as `clojure.core/read-string` does. A tag
  counts as a record tag when its name contains a dot and it has no
  namespace — Clojure's own routing, so `#foo.bar/baz` remains an ordinary
  tag and never reaches the record path. An unknown record class falls back
  to a `TaggedLiteral` instead of throwing, a deliberate divergence recorded
  in `doc/design-decisions.md`. JVM/Babashka only.

- **Records print as their tagged literal in all three guests.** A record
  satisfies `map?`, so it was rendering as a plain `{:a 1}` — and with F12
  making record literals read back as records, `m1clj->forms` →
  `forms->m1clj` would have gone from emitting `#user.Rec {:a 1}` to
  emitting `{:a 1}`: silent, permanent loss of the record tag on a
  documented round trip, the same class as F1 and introduced by the fix for
  F12. Three sovereign printer branches, since the guests do not share one.
  The tag is read off `pr-str` rather than the class name, because under
  Babashka every record is a `sci.impl.records.SciRecord`. A record in call
  head position is refused, like any other tagged head.

- **A vector in metadata position is Clojure 1.12 `:param-tags`** (F13).
  `^[long] f` was rejected with "Metadata must be a keyword, symbol, string,
  or map", on both the form path and the AST path, so modern Clojure using
  the new interop feature could not be read at all. This relaxes a
  validation to match the reader: Clojure checks neither the target's type
  nor the vector's contents.

- **The form-path `:list` branch reads its children and checks for closure**
  (F11). It was literally `:list (list)` — the one delimited branch that did
  neither. Under m1clj the node is produced only for an empty `()`, which is
  why it survived; under the native Clojure grammar `:list` is every list, so
  `(+ 1 2)` read as `()`, and an unclosed `(` classified as complete. That
  second half is why the m2clj REPL evaluated a lone `(` instead of waiting
  for the rest of the literal.

- **A large exact ratio is no longer serialized as `##Inf`** (F17).
  `emit-number-str` tested `Double/isInfinite` on the double conversion
  before handling ratios, so any ratio past `Double/MAX_VALUE` was written
  out as infinity and the value was gone. `decimal?` and BigInt escaped only
  because they are checked above it.

- **`--stdout` over several inputs names each part.** The outputs were
  concatenated with nothing between them, so the result was a blob that
  identified none of its sources — and with one file refusing conversion,
  no way to tell which of the remaining outputs was which. Each file's
  output is now preceded by a `;; ==> <path>` banner. A banner is ordinary
  comment trivia, so the stream stays parseable. Single-file `--stdout` is
  unchanged, since one input is not a concatenation and the command is a
  pipe target.

- **`expand-sq` collection branches recurse into the unquoted form** —
  nested syntax-quotes inside `~`/`~@` items in lists/vectors/maps/sets
  no longer leak `CljSyntaxQuote` records past the expander. Cleared
  14 of 14 expander-error files in vendor cross-check (hiccup compiler,
  core.async ioc-macros, malli util/cljs).
- **`expand-sq-meta` wraps `concat` in `seq`** to match Clojure's
  `SyntaxQuoteReader` exactly under cross-check parity.
- **`expand-sq` quotes `ReaderConditional` records** when expanding
  `` `#?(:clj a :cljs b) `` under `:read-cond :preserve`.
- **`default-resolve-symbol` handles static methods, constructors, and
  fully-qualified class symbols** the way Clojure's `SyntaxQuoteReader`
  does. `Foo.` → `pkg.Foo.`; `Class/member` → `pkg.Class/member`;
  dotted FQN class names left unprefixed.
- **`#()` percent-param scoping handles nested user `(fn …)` bodies.**
  A `%` inside a user-written `(fn …)` that lives inside `#()` now
  correctly belongs to the outer `#()` (Clojure semantics). The form
  walker had been confusing user `fn` with already-lowered nested
  `#()`. Fixed at the AST tier (`CljAnonFn`) before lowering.
- **`resolve-tagged-literal` consults `*data-readers*` and
  `default-data-readers`.** `#uuid "…"` and `#inst "…"` resolve to
  `java.util.UUID` and `java.util.Date` at read time, matching
  `clojure.core/read-string`.
- **Tagged literals on ClojureScript no longer error.** `#inst`
  resolves to `js/Date`, `#uuid` to `cljs.core/UUID`; unknown tags fall
  back to a `TaggedLiteral` matching the JVM shape.
- **Duplicate-key detection across notations.** `{0xFF 1 255 2}` and
  `{A 1 \A 2}` no longer accept two keys that resolve to the same
  value — `CljRaw` is unwrapped before duplicate detection.
- **`cli/run` double-slurp** — file is now read once and reused.
- **`with-load-tracking` counter imbalance** when `swap! inc` throws.
- **Leftover unquote errors carry source location** through expansion.
- **`loader/uninstall!` dispatch-gap race** — concurrent
  install/uninstall during in-flight loads is now serialised under
  `install-lock`; stale references remain safe to deref.
- **`cli` bad-flag error matched structurally** via `(:type (ex-data e))`
  instead of regex on the message.
- **`columnar-pairs-doc` empty-input crash** — falls back to width 0
  when there are no key widths.
- **`registry/resolve-symbol` non-invocable result** rejects at
  resolution time with a clear message.
- **CLJS test suite is now green** (was 313 errors). Root cause:
  `(instance? meme.tools.clj.ast.nodes.CljSymbol x)` (dotted JVM FQN)
  doesn't resolve on ClojureScript — defrecord types are JS exports
  referenced by namespace path. Fixed across `m1clj-lang.printer`,
  `m1clj-lang.form-shape`, `meme.tools.clj.ast.lower`, and
  `clj-lang.api` by `:refer`-ing the record types on CLJS and using
  bare names at every call site.
- **Test discovery covered all guest langs.** `clojure -X:test`
  patterns omitted `clj-lang\..*-test`, so `clj-lang.api-test` (5
  tests) silently never ran. `bb test-cljs` `-d` args omitted
  `m2clj-lang/test/m2clj_lang` and `clj-lang/test/clj_lang`, so
  three CLJS test namespaces were also skipped. Both fixed in
  `deps.edn`. (#4)
- **Reserved-extension guard covers every built-in.** The
  `register!` validator hard-coded `#{".m1clj" ".meme"}` as
  reserved; `.m2clj` and `.clj` were unprotected against a user
  registration racing the built-in load. The reserved set is now
  derived from the snapshot's built-in langs, so adding a new
  built-in lang automatically reserves its extensions. (#5)
- **`to-m1clj` / `to-m2clj` 2-arity forwards opts.** The CLI-dispatch
  adapters silently dropped any opt threaded by the CLI: the 2-arity
  body called `(to-m1clj source)` / `(to-m2clj source)` instead of
  forwarding to `clj->m1clj` / `clj->m2clj`. Symmetric with the
  existing `to-clj` adapter, which already forwarded.
- **CLI commands filter inputs to the resolved lang's extensions.**
  `to-clj`, `transpile`, `build`, and `format` previously walked
  directories with a generic any-guest predicate, then routed every
  match through the single resolved lang's converter — silently
  misparsing sibling-guest content (e.g. `.m2clj` files piped through
  `m1clj`'s `:to-clj`). Every CLI invocation is single-lang; the
  predicate now matches only the resolved lang's own extensions
  (default, `--lang`, or single-file extension dispatch). Mixed-guest
  directories require separate invocations.

### Internal

- **`cst_reader_test` and `ast/equivalence_test` become
  `ast/lower_test`**, driving parse → build → lower directly, in `bb
  test-portable` too. The oracle-pinned rows of the equivalence test moved
  with it; its reader-against-reader comparisons had nothing left to
  compare. G3 reads its table through the one reader. G1's corpus tier
  lists the files it cannot read instead of skipping them silently: four
  hid there through Phase 0, all P1-1. It takes its files from the
  registry's extension table, which adds the `.m1cljc`, `.m1cljs` and
  `.meme` files, and runs the m2clj writers over the m1clj files, which
  never ran on the corpus before.

- **Build checks its own trivia** (I3): with the `meme.trivia-census`
  system property set, `cst->ast` asserts that every comment, shebang, BOM
  and `#_` marker in the CST is in the AST. The JVM test tier sets it, so
  every source the suite reads is checked; it found nothing after Phase 2.

- **G1's mutation tier has no known-bad rows left** after Phase 2 (H4, G1-1,
  G1-2, C4, C5, M6 and D4 closed), and G6's M1, H5 and D4 rules are deleted.

- **G6: the structural differential gate** (`meme.structural-differential-test`).
  With one reader, nothing compared the eval path's reading of structure with
  Clojure's; G3 compares tokens. G6 reads 36,789 generated sources —
  fragments in contexts, alone and in pairs — through the eval path's stages
  and through `clojure.core/read`, in a clj and an m1clj column, and compares
  structure, types and user metadata. Each disagreement is explained by a
  rule naming its finding, with a pinned row count. Eight findings are new
  (G6-1 to G6-8, in the remediation plan).

- **G2, G3, G4: the metadata, host and load gates.** G2
  (`meme.metadata-conservation-test`) puts random metadata at random
  positions — a `let` bindings vector, a `defn` name, a quoted form — through
  every guest's form printer and back, and checks that metadata holding `#?`,
  a syntax-quote or `0xFF` reaches `eval` as host values. G3
  (`meme.host-differential-test`) reads one generated table of 4,000+ tokens
  with both toolkit readers and with the host's own reader, on the JVM and
  on ClojureScript. G4 (`e2e.load-parity-test`) loads a guest file and its
  `.clj` twin in a fresh JVM and compares what `clojure.core/load` would
  have established. All three are characterization tiers: today's
  disagreements are named by finding id (C3, C6, H2, H3, H7, H12, H13, M11,
  M12, M14, M22, M23, M24 and the lexical lows) and must flip when fixed.
  G3 found two ClojureScript divergences the review had not listed: octal
  escapes (`\o101`, `"\101"`) are rejected (G3-1), and hex, octal, radix,
  `N`, `M` and ratio literals are refused where ClojureScript's reader reads
  them (G3-2).

- **G5: no gate passes having tested nothing** (T1, T2). The vendor parity
  gate passed with zero files — an uninitialised submodule in a fresh clone
  or a git worktree — so it was green while checking nothing; a missing or
  empty project directory now fails it, as the vendor roundtrip test already
  did. `bb fuzz-ci` swallowed every nonzero exit as "a finding" and gated only
  on new crash files, so with no `target/fuzzer.jar` it printed seven
  findings and exited 0. It now refuses to start without the jar, and a
  target that exits nonzero without writing a reproducer fails the run.

- **G1, the trivia conservation gate** (`meme.trivia-conservation-test`).
  Every writer in every guest must hand back every comment and every `#_`
  marker, and the same forms, over the vendored libraries and this repo's
  sources, and over small seeds with a comment, a discard and a stacked
  discard inserted at every token boundary. The census is taken from the CST
  on both sides. The vendor gates compare forms, not comments, which is how
  C1 survived four review cycles. Known losses are rows tagged by finding id;
  a row that stops failing fails the test.

- **`registry/register-string-handler!` is now first-wins.** Previously
  later registrations silently overrode earlier ones — once `m2clj-lang`
  registered an identical `:run` string handler, load order across guests
  determined which won. The slot is now idempotent: the first lang to
  register wins, subsequent calls for the same command are no-ops.
  `m1clj-lang` loads first in `meme.cli`, so its handler is authoritative;
  `m2clj-lang`'s call is a no-op when bundled, but kept so the lang is
  self-sufficient when loaded standalone. Once a lang needs a genuinely
  divergent string convention, scope handlers per-lang (post-split
  shape: `{lang-name {command handler}}`).
- **`with-m1clj-grammar` triplication lifted into
  `m1clj-lang.grammar/with-grammar`** — single shared definition; all
  three call sites delegate.
- **BOM + shebang stripping consolidated** in `meme.tools.clj.stages`
  (`strip-bom`, `strip-source-preamble`).
- **`clear-user-langs!` moved out of production** to
  `test/meme/test_registry.clj`.
- **Tombstoned scar comments** in `test/meme/regression/reader_test.cljc`
  inlined as real `deftest` assertions so the regression net is
  locally guaranteed.
- **Dogfood roundtrip expanded** to include `meme.tools.parser`,
  `meme.tools.render`, `m1clj-lang.grammar`, `m1clj-lang.form-shape`,
  and `m1clj-lang.formatter.canon`.
- **Direct unit tests for `meme.tools.clj.lex`** —
  `consume-char-literal`, `consume-symbol`, `consume-keyword`,
  `consume-number`, `consume-string`, plus the `whitespace-char?` /
  `symbol-start?` predicates.
- **`registry_test.clj` flake-prone `Thread/sleep`** replaced with
  `future`s + `(run! deref futures)`.
- **Vendor roundtrip failure messages** show truncated `pr-str` for
  non-seq forms instead of `?`.
- **CLI `--out` validation deduplicated** behind `validate-out-dir!`.
- **Meta-test for deps.edn test-discovery drift.**
  `test/meme/meta_test.clj` asserts that every `*_test.{clj,cljc}`
  file under a configured test directory has a namespace name
  matched by at least one `:patterns` regex (for `:test`/`:e2e`)
  and sits under at least one `-d` arg (for `:cljs-test`). Vendored
  submodules under `test/vendor/` are excluded. Catches both
  bug classes that shipped before fix.
- **`doc/api.md` platform tags corrected.** `clj->forms`,
  `clj->m1clj`, and `clj->ast` route through the portable
  `meme.tools.clj.parser.api` and AST printer; updated from
  "JVM/Babashka only" to "All platforms". (#6)
- **`clj-lang/CLAUDE.md` coupling note.** Explicit reminder that
  `clj-lang.api` requires four `m1clj-lang.*` namespaces — relevant
  for the eventual Clojars split. (#6)
- **`meme.cli/-main` lazy-load comment.** Documents why
  `babashka.cli` is loaded via runtime `require` + `resolve` rather
  than `ns :require` (so programmatic embedders don't pay the dep
  cost). (#6)

## [5.0.0] — 2026-04-19

Reader-conditional handling becomes a pipeline stage instead of a reader
flag. Tooling-path APIs (`m1clj->forms`, `m1clj->clj`) are lossless by
default for `.cljc` sources.

### Breaking Changes

- **The `:read-cond` option is removed** from the read API and the
  `step-read` pipeline stage. Reader conditionals (`#?`, `#?@`) are
  always returned as `CljReaderConditional` records. Passing
  `:read-cond` throws `:m1clj/deprecated-opt` with migration text.

  **Migration:**
  - If you used `{:read-cond :preserve}`: remove it. Records are the default now.
  - If you relied on `:eval` (platform materialization at read time):
    compose `meme.tools.clj.stages/step-evaluate-reader-conditionals`
    after `step-read`, or use `run-string`/`run-file`/REPL — all of
    which do so automatically.

- **`m1clj->clj` is lossless by default.** Previously it evaluated `#?`
  for the current platform, silently dropping off-platform branches.
  Both branches are now preserved in the emitted Clojure text. Use
  `run-string` for eval-time behavior.

- **`meme compile` renamed to `meme transpile`.** The command is a
  same-level surface-syntax transform, not a lowering to bytecode —
  `transpile` is the accurate term. `compile` still works as an alias.

- **Default `--out` directory** for `transpile` changed to `target/m1clj`
  (was `target/classes`). Avoids collision with `tools.build` / AOT
  output. Either pass `--out target/classes` explicitly or update
  `:paths` in `deps.edn`.

- **Scanner / reader strictness.** Several malformed inputs that
  previously read silently now error at read time, matching Clojure's
  reader:
  - `//`, `//a`, `/foo` rejected (`/`, `ns//`, `foo/bar/baz` stay valid).
  - `\uNNNN` followed by any alphanumeric rejected.
  - Bare `` `~~x `` errors at expander time.
  - Variation selectors U+FE00–U+FE0F inside symbols rejected
    (stricter than Clojure; blocks look-alike-symbol attacks).
  - U+2028 / U+2029 count as line terminators in error positions.

### Added

- **`step-evaluate-reader-conditionals`** — pipeline stage in
  `meme.tools.clj.stages` that evaluates `#?`/`#?@` records for a
  target platform. Supports `:platform` opt (default: compile-time
  platform), `:default` fallback, and recurses into syntax-quote
  interiors matching native Clojure's reader-time evaluation order.
  Tooling paths skip the stage and preserve records.

- **`:default` fallback in reader conditionals.**
  `#?(:cljs 1 :default 99)` on JVM now returns `99`.

- **`from-clj` CLI alias** for users who prefer source-based naming.

- **`meme build` CLI command** — transpile + AOT-compile to JVM
  bytecode in one step. Stops at `.class` files; JAR packaging stays
  in the user's tools.build layer.

### Changed

- **`run-string`, `run-file`, REPL** — `step-evaluate-reader-conditionals`
  inserted automatically between `step-read` and
  `step-expand-syntax-quotes`.
- **Pipeline contract map** gains an entry for the new stage; four
  entries instead of three.

### Fixed

- **`m1clj->clj` silently dropped off-platform branches** of `#?` on
  `.cljc` sources. The asymmetry between library and CLI conversion
  paths is gone — both preserve faithfully.
- **`clj->forms` depth guard off-by-one** — both entry points now
  reject at exactly `max-parse-depth`.
- **`meme.loader/uninstall!` thread-safety** — replaced thread-local
  `*loading*` with a `load-counter` atom and `install-lock` monitor.
- **Bare `:/` reads as `(keyword "/")`** instead of erroring.
- **Bare `~~x` no longer leaks** an unquote record to eval.
- **`meme transpile` Windows path bug** — uses
  `java.io.File/separator` instead of hardcoded `/`.
- **`meme transpile --out ""`** fails fast.

### Known Limitation

- **`#?@` inside a map literal fails at read time** (odd-count children).
  Matches Clojure's `:read-cond :preserve` behavior.
