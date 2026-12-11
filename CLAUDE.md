# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

**meme-clj** is a syntax-experimentation toolkit and research programme for
Clojure. The toolkit (parser engine, AST, stages, printer, formatter, loader,
registry, CLI) hosts a family of guest languages on a shared Clojure-surface
backbone.

**m1clj** is the first language built on the toolkit — M-expressions for
Clojure, in the spirit of McCarthy (1960). One rule:

**Call**: `f(x y)` → `(f x y)` — the head of a list is written outside the parens, adjacent to `(` (spacing significant: `f(x)` is a call, `f ()` is two forms)

Everything else (data literals, reader syntax, destructuring, commas-as-whitespace) is unchanged from Clojure. The CLI (`meme.cli`) is plain Clojure. Programs run on Babashka, Clojure JVM, or ClojureScript without modification.

Three more guests are bundled today:

- **`m2clj`** — m1clj plus one rule: bare-paren forms with no head adjacency
  (e.g. `(x y z)`) lower to `(quote (x y z))` instead of being parse errors.
  Calls still require head adjacency, so call vs data is structural at the
  reader layer.
- **`clj-lang`** — native S-expression Clojure surface, registered on the
  same toolkit. Demonstrates that the parser, AST, stages, and printer are
  language-agnostic; only the grammar and the few syntax-specific parselets
  differ between guests.
- **`jolt`** — the surface of Jolt (Clojure on Chez Scheme): Clojure's plus
  digit separators, `#$"…"` interpolation and declared `#<char>` dispatch
  macros. Tooling only: it formats `.jolt` files and converts them to
  Clojure, and registers no `:run`. See `jolt-lang/CLAUDE.md`.

> **Naming.** "meme-clj" is the toolkit / programme; "m1clj", "m2clj",
> "clj" and "jolt" are languages (each is its own bundled guest). The `meme` binary is
> the toolkit's CLI. Toolkit namespaces (`meme.tools.*`, `meme.registry`,
> `meme.loader`, `meme.cli`) keep the historic `meme` prefix. Each guest
> lives under its own `<lang>-lang.*` namespace tree (`m1clj-lang.*`,
> `m2clj-lang.*`, `clj-lang.*`, `jolt-lang.*`). See the **Glossary** section at the end
> of this file for the full vocabulary.

> **Direction.** Each guest is sovereign and lives in its own top-level
> directory: `m1clj-lang/`, `m2clj-lang/`, `clj-lang/`. The meme-clj
> substrate (toolkit + CLI as one artifact) lives at `src/meme/`. Today
> everything still resolves through one `deps.edn` with multiple `:paths`
> roots; the eventual move to one Clojars artifact per directory is
> additive from here. Don't dedupe across `<lang>-lang.*` directories —
> temporal similarity between sovereign langs is fine; shared code belongs
> in `meme.tools.*` / `meme.tools.clj.*` only when it's genuinely
> toolkit-level.

## Build & Test

```bash
# Unit tests (JVM Clojure) — CI uses -J-Xss4m for deep recursion tests
clojure -X:test

# .m1clj example tests (Babashka) — runs test/examples/tests/*.m1clj
bb test-meme

# ClojureScript tests (Node.js, cleans up build artifacts)
bb test-cljs

# All test suites (Babashka + JVM + ClojureScript)
bb test-all

# Coverage-guided fuzzing (requires Jazzer — see deps.edn :fuzzer alias)
bb fuzz-build          # Build fuzzer uberjar
bb fuzz-quick          # up to 60 s per target, in process (~8 min)
bb fuzz-ci             # 30 s per target; fails on a crash or a target that did not run (CI)

# Run a .m1clj file
bb meme run file.m1clj

# Start m1clj REPL
bb meme repl

# Convert between m1clj and Clojure
bb meme to-clj file.m1clj     # .m1clj → Clojure
bb meme to-m1clj file.clj     # .clj → .m1clj

# Format .m1clj files (normalize syntax via canonical formatter)
bb meme format file.m1clj     # in-place
bb meme format src/          # directory, recursive
bb meme format file.m1clj --stdout  # print to stdout

# Compile .m1clj to .clj (for classpath use without runtime patching)
bb meme transpile src/            # output to target/m1clj (default; alias: `compile`)
bb meme transpile src/ --out out/ # custom output directory

# Build to JVM bytecode (transpile + AOT compile)
bb meme build src/                # .class files in target/classes
```

No external runtime dependencies. Only requires Clojure or Babashka. The `:test`, `:cljs-test`, `:e2e`, and `:fuzzer` aliases in `deps.edn` pull in test-runner, clj-kondo, test.check, ClojureScript, cljs-test-runner, and Jazzer — those are dev-time only. ClojureScript tests require Node.js.

```bash
# Build JAR
clojure -T:build jar

# Deploy to Clojars
clojure -T:build deploy
```

## Architecture

```
.m1clj source ─► parser ─► CST ─► AST ─► forms (eval-ready)
                (step-parse)   (cst→ast)  (ast→form / step-read)
                                  ▲
                       lossless tier (trivia, pos, notation
                       on record fields — survives walkers)
```

The pipeline has two consumer-facing exits:
- **AST** (lossless) for tooling — formatters, refactorers, transpilers.
- **Forms** (structural) for evaluation.

Both `m1clj-lang` and `clj-lang` share the AST tier and the lowering pass;
only the parser grammar differs.

The codebase is organized by *kind* of code, with shared infrastructure that both language implementations and the CLI depend on:

- **`meme.tools.*`** — Generic, language-agnostic building blocks (parser engine, scanlet builders, render engine).
- **`meme.tools.clj.*`** — Clojure-surface commons shared across any Clojure-flavored frontend: lexical conventions, the reader (CST → AST → forms), stages framework, error infrastructure, atom resolution, syntax-quote expander, the `Clj*` AST records, value serialization, eval pipeline, and REPL harness. Sits inside the toolkit tier but carries Clojure bias explicitly in the path.
- **`m1clj-lang.*`** — m1clj language implementation. The *syntactic* surface lives here (grammar, parselets, printer, form-shape, formatters). Infrastructure files like `m1clj-lang.lexlets`, `m1clj-lang.run`, `m1clj-lang.repl` are thin shims that inject m1clj's grammar/banner and delegate to `meme.tools.clj.*`.
- **`clj-lang.*`** — Native Clojure surface as a sibling guest. Registers `:clj` with the registry; reuses `meme.tools.clj.parser.*` for parsing and owns its own printer, form-shape registry, and formatters.
- **`meme.registry`, `meme.loader`** — Shared runtime infrastructure, peer to `meme.tools.*`. Both langs and the CLI depend on them: langs push themselves into the registry at load time and rely on the loader for `require`/`load-file`; the CLI dispatches through the registry. The `api → run/repl` edge is inverted inside each guest so that ANY entry point registers the lang: `<lang>-lang.{run,repl}` require `<lang>-lang.api` for its side effect, and the api reaches back through `requiring-resolve`, called on each use (a `delay` there deadlocked against `RT/REQUIRE_LOCK`), which yields the Var. Without that, requiring only an entry point left the registry empty and the registry-driven loader matched no extension.
- **`meme.cli`** — App tier. Only consumer-facing code lives here.

This is a "kinds + infrastructure" layout, not a strict top-down tiered architecture. `m1clj-lang.api` requiring `meme.registry` (for self-registration) and `m1clj-lang.run` requiring `meme.loader` (for auto-install) are intentional — the infrastructure is shared. The real layering rule is: **`m1clj-lang.*` must not require `meme.cli`**, and **`meme.tools.{parser,lexer,render}` plus `meme.tools.clj.*` must not require anything from `m1clj-lang.*` or `meme.*`** — with one carve-out: `meme.tools.clj.run` and `meme.tools.clj.repl` depend on `meme.loader` so embedders get `.m1clj` `require`/`load-file` for free. That coupling is intentional and narrow: each calls `loader/install!`, plus `meme.tools.clj.run` calls `loader/warn-deprecated-extension!` for the soft-deprecated `.meme*` extensions and `loader/host-extension`, which says whether a guest source stands for a `.cljc` and so may hold reader conditionals. No other `meme.tools.*` ns reaches into `meme.*`.

Composable stages (`meme.tools.clj.stages`), each a `ctx → ctx` function. Every path composes 1–2: tooling with the reader's default `:mode :tooling`, eval paths (`run-string`, `run-file`, REPL, loader) with `:mode :eval`. Stages 3–4 are form-level compatibility functions that no path in the repository composes. `step-parse` requires `:grammar` in opts (no implicit default) — each lang passes its own grammar explicitly:
1. **step-parse** (`meme.tools.parser` driven by a lang-supplied grammar) — Unified scanlet-parselet Pratt parser. Reads directly from source string. Scanning (character dispatch, trivia) and parsing (structure) are both defined in the grammar spec as scanlets and parselets. Produces a lossless CST preserving every token.
2. **step-read** (`meme.tools.clj.ast.build` → `meme.tools.clj.ast.lower`) — lowers CST to Clojure forms through the AST, the one reader every path uses: `m1clj->forms`, `clj->forms`, the runner, the REPL and the loader. Reader conditionals (`#?`, `#?@`) are preserved as reader-conditional records — native `clojure.lang.ReaderConditional` on JVM/Babashka, a `CljReaderConditional` polyfill on ClojureScript. (The AST tier uses its own `CljReaderCond` record.) A map literal holding a `#?@` lowers to a `CljDeferredMap`, because its entry count waits on the platform. That is `:mode :tooling`, the default. With **`:mode :eval`** the same lowering yields the forms `eval` takes: a `#?` refused (`Conditional read not allowed`) unless `:read-cond :allow` is passed, as `read` refuses one — the runner passes it for a source whose host extension is `.cljc`, the REPL always — and then the branch for `:features` selected (a set; default the host's — `#{:clj}`, `#{:bb :clj}` on Babashka, `#{:cljs}`) by Clojure's positional rule, `#?@` spliced into its parent, syntax-quotes expanded, unknown tags refused unless `*default-data-reader-fn*` takes them, no `CljRaw`, and `{:line :column}` on every non-empty list. Evaluation is a mode of the reader, not passes over its output, because a pass over forms cannot see metadata or tell a discarded branch from a kept one.
3. **step-evaluate-reader-conditionals** (`meme.tools.clj.stages`) — *compatibility.* Materializes a branch of each `#?`/`#?@` in tooling forms a caller already holds. Selects with the reader's own rule (`forms/select-branch`); takes `:features`, or the retired `:platform`. It walks forms, so it does not reach metadata — read with `:mode :eval` instead.
4. **step-expand-syntax-quotes** (`meme.tools.clj.expander`) — *compatibility.* Syntax-quote records in tooling forms → plain Clojure forms. `forms->clj` and the runner's prelude use the expander this way; source read for evaluation is expanded as it is lowered.

The pipeline is lossless (CST preserves all tokens including delimiters and trivia) and data-driven (the Pratt parser is generic — m1clj syntax is defined by a grammar spec in `m1clj-lang.grammar`; native Clojure syntax is defined by `meme.tools.clj.parser.grammar`).

The generic parser engine, scanlet builders, and render engine live in `meme.tools.*` — they are language-agnostic and reusable. m1clj-specific grammar, scanlets (lexlets), parselets, and form-shape live in `m1clj-lang.*`.

### Formatter architecture — three layers

The printer/formatter split follows a three-layer model. Each layer owns one concern; they compose via plain data:

1. **Notation** (`m1clj-lang.printer`) — how a call renders (parens, delimiter placement, `:m1clj` vs `:clj` output mode). Knows nothing about form names or slot semantics beyond the fallback recursion. Bounded by soundness at one seam: `call-head-doc` may preserve a head's notation only when re-reading the emitted text yields the same form, so a prefix head is re-spelled as an explicit call (`@f` → `clojure.core/deref(f)`) or refused with `:m1clj/unrepresentable-head`. Sovereign copy per M-expression guest; clj-lang needs none, since an S-expression delimits its own head.
2. **Form-shape** (`m1clj-lang.form-shape`) — what the parts of a special form *mean*. A registry maps head symbols to decomposers; each decomposer produces `[[slot-name value] ...]`. Lang-owned: each lang carries its own registry. See `m1clj-lang/CLAUDE.md` for the slot vocabulary.
3. **Style** (`m1clj-lang.formatter.canon/style` and alternatives) — opinions *per slot name*, not per form. `:head-line-slots` keeps named slots with the call head on break; `:force-open-space-for` controls the `head( ` convention; `:slot-renderers` overrides the printer defaults for `:bindings`/`:clause`/custom slots.

All four extension axes compose via `assoc`/`merge` on plain maps: swap a style, extend a registry, opt into structural fallback (`with-structural-fallback`), override one slot's rendering. No printer changes required for any of them.

- The reader is a **pure function** from m1clj text to Clojure forms. No runtime dependency. No `read-string` delegation — everything is parsed natively.
- A printer (`m1clj-lang.printer`) converts Clojure forms back to m1clj syntax (also pure). Supports `:m1clj` and `:clj` output modes.
- **Syntactic transparency:** m1clj is a syntactic lens — the AST tier must preserve the user's syntax choices. When two notations produce the same Clojure form (e.g., `'x` sugar vs `quote(x)` call), the AST records the distinction on a node field so the printer can reconstruct the original notation. See `doc/design-decisions.md` for the full principle. Any new syntax feature with multiple representations MUST preserve the distinction in the AST.
- File extension: `.m1clj`
- `()` is the empty list. Every `(content)` requires a head: `head(content)`. Any value can be a head — `nil(1 2)` → `(nil 1 2)`, `true(:a)` → `(true :a)`.
- All `#` dispatch forms (`#?`, `#?@`, `#:ns{}`, `#{}`, `#""`, `#'`, `#_`, `#()`, tagged literals) and syntax-quote (`` ` ``) are parsed natively with m1clj rules inside. No opaque regions.

### Key namespaces

**Generic tools** (`meme.tools.*`) — language-agnostic, reusable:

- `meme.tools.parser` (.cljc) — Unified scanlet-parselet Pratt parser engine. Reads directly from a source string. The grammar spec defines character dispatch (scanlets), trivia classification, prefix parselets (nud), and postfix rules (led). Parselet factories (`nud-atom`, `nud-prefix`, `nud-delimited`, `led-call`, `led-infix`) generate common patterns. `parse` takes source + grammar spec, produces a CST; `parse-one` parses the one top-level node at an offset and says where it ended. A node the grammar lists in `:transparent-nodes` (`#{:discard}` for every Clojure surface, since `#_` is not a value) is stepped over wherever an expression is fetched — `parse-operand` for prefix operands, `parse-until` for a collection's children, and the top level — and parked under `skipped-key` on what follows: the next node, the close token, or the root. The AST builder re-hangs parked discards as trivia; a transparent node takes no postfix. Portable.
- `meme.tools.lexer` (.cljc) — Generic scanlet builders. Wraps language-specific consume functions into scanlets that the grammar spec can reference. Bridges "consume characters from source" to "produce a CST node". Portable.
- `meme.tools.render` (.cljc) — Wadler-Lindig document algebra and layout engine: `DocText`, `DocLine`, `DocCat`, `DocNest`, `DocGroup`, `DocIfBreak`, `layout` (Doc tree → string at given width). Pure, no language-specific logic. Portable.
- `meme.tools.repl` (.clj) — The REPL: `clojure.main/repl` with a guest `:read`. The loop, `*1`/`*2`/`*3`/`*e`, the session's bindings and the printing of evaluation errors are the host's; this namespace supplies the reader (lines until the input is complete, then one form per call, each unit prepared only when the loop asks for it), `:need-prompt`/`:prompt`, and a `:caught` that shows reader errors against the input they were read from (matched through the cause chain: SCI wraps what a `:read` throws). `:eval` is passed to the host only when the caller supplies one (under Babashka the default evaluator is the only one that sees `*1`/`*e`). Lang implementations wire into `start` via their lang map `:repl` entry. JVM/Babashka only.
- `meme.tools.run` (.clj) — Shared eval pipeline: split source into top-level units, then per unit prepare-and-eval, so a source's own `ns`/`require`/`alias` reach the forms below them. Owns `with-load-context`, the one statement of what a load binds (`*ns*`, `*warn-on-reflection*`, `*unchecked-math*`, `*data-readers*`, `*read-eval*`, `*file*`, the source name — `Compiler.load`'s list; less on Babashka, following SCI), used by `run-string`, `run-file` and `meme.loader`; and `source-identity` (`{:file :source-name}` of a path, as `Compiler.loadFile` names it). `run-string` is `load-string` — `*file*` nil unless `:file` is passed. An error raised while reading is rethrown with `:file` in its ex-data (nil for a string), so a caller can show it against the right text. On the JVM a failed load throws what `Compiler.load` throws — a `CompilerException` around the error, phase `:read-source` or `:execution`, at the position `load` reports (for a form's own error, where the form before it ended: the lang's `:unit-position`). Parameterizable via the `:split-units` + `:prepare-unit` pair (the legacy single `:run-fn` is the degenerate one-unit case), plus `:expand-forms`, `:eval`, `:prelude`. Lang implementations wire into `run-string` and `run-file` via their lang map `:run` entry. JVM/Babashka only.

**Clojure-surface commons** (`meme.tools.clj.*`) — inside the toolkit tier, but with Clojure-specific decisions baked in. Intended for Clojure-flavored langs; langs with non-Clojure lexical conventions should bring their own lexlets.

- `meme.tools.clj.lex` (.cljc) — Clojure-surface lexical conventions: character predicates (`symbol-start?`, `symbol-char?`, `whitespace-char?`, `newline-char?`, `digit?`), consume helpers (`consume-keyword`, `consume-number`, `consume-char-literal`, `consume-string`, `consume-symbol`), and trivia consumers (`ws-consumer`, `newline-consumer`, `comment-consumer`, `bom-consumer`). Handles comma-as-whitespace, invisible-char rejection in identifiers, `::` auto-resolve keyword syntax, `\uXXXX`/`\oNNN`/named char literals. Portable.
- `meme.tools.clj.errors` (.cljc) — Error infrastructure: `meme-error` (throw with consistent `:line`/`:col` ex-data), `format-error` (display with source context and caret), `source-context`. Uses the **display line model** (`str/split-lines` — splits on `\n` and `\r\n`). `format-error` bridges scanner positions to display: clamps carets when scanner col exceeds display line length (CRLF). Portable.
- `meme.tools.clj.forms` (.cljc) — Shared AST records (`CljSyntaxQuote`, `CljUnquote`, `CljUnquoteSplicing`, `CljRaw`, `CljAutoKeyword`, `CljReaderConditional` polyfill), reader-conditional selection shared by the reader and the compatibility stage (`host-features`, `features-for`, `select-branch`), anonymous-function helpers (`find-percent-params`, `normalize-bare-percent`, `walk-anon-fn-body`), and the internal metadata vocabulary (`:m1clj/leading-trivia`, `:m1clj/sugar`, etc.). Portable.
- `meme.tools.clj.resolve` (.cljc) — Native atom resolution: raw token text → Clojure values. Numbers, strings, chars, regex, keywords, tagged literals all resolved natively (no `read-string` delegation). Handles JVM/CLJS asymmetries. Portable.
- `meme.tools.clj.expander` (.cljc) — Syntax-quote expansion: `CljSyntaxQuote` AST nodes → plain Clojure forms (`seq`/`concat`/`list`). Auto-gensym (`foo#`). `expand-syntax-quote` is the single-form entry eval-mode lowering calls on an already-lowered form; `expand-forms` walks tooling forms (`forms->clj`, the compatibility stage) and also unwraps `CljRaw`. Portable.
- `meme.tools.clj.stages` (.cljc) — Composable pipeline stages: `step-parse`, `step-read`, `step-evaluate-reader-conditionals`, `step-expand-syntax-quotes`. Each is `ctx → ctx`. `run` composes parse+read; `:mode :eval` in opts makes that the eval pipeline. `stage-contracts` (public data) declares required ctx keys and opts keys per stage; each stage validates its ctx against the contract at entry and throws `:m1clj/pipeline-error` on miscomposition via an internal `check-contract!`. `step-parse` requires `:grammar` in opts (no implicit default). Portable.
- `meme.tools.clj.values` (.cljc) — Value → string serialization for the printer: atomic Clojure values (strings, numbers, chars, regex, tagged literals). Portable.
- `meme.tools.clj.parser.api` (.cljc) — Public surface for the native Clojure parser: `clj->ast`, `clj->forms`, and `read-one`, one form from an offset as `[form end]` for any guest's grammar (each guest's `read-<lang>` calls it). Used by `clj-lang` and as the implementation behind every guest's `clj->m1clj` / `clj->m2clj` lossless converter. Portable.
- `meme.tools.clj.parser.grammar` (.cljc) — Native Clojure grammar spec for the Pratt parser. Defines the S-expression `(...)` list parselet and the shared dispatch behaviors. Portable.
- `meme.tools.clj.parser.parselets` (.cljc) — Shared compound parselets reused by every Clojure-surface guest: `#` sub-routing (reader macros), tilde dispatch (unquote/unquote-splicing), syntax-quote expansion entry. Portable.
- `meme.tools.clj.ast.nodes` (.cljc) — The lossless `Clj*` AST record types — position, leading/trailing trivia, and notation as record fields (so they survive walkers). Includes `CljRoot`, `CljList`, `CljVector`, `CljMap`, `CljSet`, `CljQuote`, `CljSyntaxQuote`, `CljMeta`, `CljAnonFn`, `CljNamespacedMap`, `CljReaderCond`, `CljTagged`, `CljDiscard`, etc. Portable.
- `meme.tools.clj.ast.build` (.cljc) — CST → AST: lifts the lossless CST into `Clj*` records, attaching position and trivia as fields. A number token is read by `resolve/resolve-number` unless the opts carry a guest's own `:resolve-number` (the Jolt guest's digit separators); lowering to tooling forms reads the spelling again for its notation, with the same one, so a caller lowering such an AST passes it (eval forms take the value). A trivia census (every comment, shebang, BOM and `#_` marker, CST against AST) runs on every read when the `meme.trivia-census` system property is set, which the `:test` alias does. Lang-agnostic — the `:bare-list` CST node lifts to `CljQuote{form: CljList, notation: :bare}` for any guest that produces it. Portable.
- `meme.tools.clj.ast.lower` (.cljc) — AST → forms: lowers `Clj*` records to plain Clojure values for eval. The structural exit point of the pipeline; tooling consumers stop at the AST. With `ast.build`, the one reader: `stages/step-read` is build → lower. Owns `find-duplicate` / `canonical-key`, which the reader-conditional stage reuses. Portable.
- `meme.tools.clj.run` (.clj) — Clojure-surface eval pipeline: source → split into top-level units (a BOM and a shebang line are trivia, so positions index the text as written) → per unit, `step-read` with `:mode :eval` → eval. Incremental, so a source's own `ns`/`require`/`alias` reach the forms below them. Grammar-agnostic (caller passes `:grammar`). `default-resolve-symbol` matches Clojure's `SyntaxQuoteReader` and `default-resolve-keyword` its `LispReader`; both are injected on every eval path. Installs `meme.loader` unless `:install-loader? false`. JVM/Babashka only.
- `meme.tools.clj.repl` (.clj) — Clojure-surface REPL harness: `input-state` (complete/incomplete/invalid detection), `start`. Uses `meme.tools.clj.run/default-resolve-keyword` for `::kw`. Grammar-agnostic. JVM/Babashka only.

**Per-guest documentation** — each lang owns its own contract, file map, and divergence notes:

- `m1clj-lang/CLAUDE.md` — m1clj (M-expressions for Clojure). Includes the syntax quick reference for writing `.m1clj` code.
- `m2clj-lang/CLAUDE.md` — m2clj (m1clj plus bare-paren-as-list-literal). The surgical diff from m1clj is concentrated in three files; do not lift the rest into shared modules.
- `clj-lang/CLAUDE.md` — clj-lang (native S-expression Clojure surface as a sibling guest; owns its own printer and form-shape).
- `jolt-lang/CLAUDE.md` — jolt-lang (Jolt's surface, tooling only; clj-lang's printer copied, plus Jolt's reader additions).

When working in a single lang's tree, treat that lang's `CLAUDE.md` as the local source of truth — it covers the per-guest invariants and divergence points without dragging the others into context.

**Shared infrastructure** (`meme.*`, peer to `meme.tools.*`):

- `meme.registry` (.clj) — Lang registry: registration, resolution, and EDN loading. `default-lang`, `resolve-lang`, `supports?`, `check-support`, `load-edn`, `register!`, `register-builtin!`, `register-string-handler!`, `resolve-by-extension`, `host-extension`, `host-path`, `guest-path`, `registered-langs`, `available-langs`, `builtin-langs`. The registry imports no langs directly — each lang's api ns calls `register-builtin!` on its own load. The CLI is the "app" that triggers built-in registration by explicitly requiring each lang's api namespace. JVM/Babashka only.
- `meme.loader` (.clj) — Namespace loader: intercepts `clojure.core/load` (JVM only) and `clojure.core/load-file` (JVM + Babashka) to handle `.m1clj` files transparently. Installed automatically by `run-file`, REPL `start`, and the CLI `run` command. `require` finds `.m1clj` namespaces on the classpath (JVM only — Babashka's SCI bypasses `clojure.core/load`). `load-file` handles `.m1clj` files by filesystem path on both platforms. Both load inside `meme.tools.run/with-load-context` and hand the lang's `:run` the file's identity as opts. A `<ns>__init.class` newer than the guest source wins, as in `RT.load`. `uninstall!` leaves a later patch of `load` in place; `install!` checks on every call, by a probe call through the var, that `load` still leads to the loader, and goes back in if it was taken out (`with-redefs`). The search goes host extension by host extension in Clojure's order (`.clj`, then `.cljc`), guest before native within one: `.m1clj` beats `.clj`, a native `.clj` beats `.m1cljc`, and a `.m1cljs` is never loaded on the JVM. Each lang map's `:host-extensions` names the host extension of each guest extension; transpile output paths derive from the same table. `install!`/`uninstall!` for manual control. JVM/Babashka only.

**App tier** (`meme.*`):

- `meme.tools.host` (.cljc) — The host meme-clj runs on (`:jvm`, `:bb`, `:jolt`, `:cljs`, picked by each host's reader) and what it does where the toolkit has to know: reader-conditional features, what a load binds, whether a failed load can be wrapped as `Compiler.load` wraps it, whether `require` comes through `load`. Every host branch asks it, or is a `#?(:bb …)`/`#?(:jolt …)` it lists; `meme.host-boundary-test` checks. Pure data.
- `meme.jolt.inline` (`jolt-host/src`, a `.jolt` file: Jolt only) — Guest code inline in Jolt source: `(register! \~ :m1clj)` makes `#~f(x)` read one m1clj form through Jolt's raw reader-macro tier and `read-m1clj`. Process-wide, so nothing registers on require; the caller names the character and the guest. Nothing in the toolkit or the guests requires it. See `doc/jolt-plan-2026-12-11.md`.
- `meme.cli` (.clj) — Unified CLI: `run`, `repl`, `to-clj`, `to-m1clj`, `format`, `transpile` (alias: `compile`), `build`, `inspect`, `version`. Generic dispatcher — commands delegate to lang map functions. Babashka entry point via `bb.edn`. `run` and `repl` start in `user`. On the JVM `run` words a failed load as `clojure.main` does for a `.clj` script (`Execution error (ExceptionInfo) at user/f (app.m1clj:3).`), except a guest reader's error, which is shown against the source with a caret. `run` is parsed by hand (`parse-run-args`): `--lang` before the file is the CLI's, the file and everything after it is the program's. `-main` starts the REPL after leaving its `try … catch` (a Babashka REPL started inside one never sets `*e`).
- `meme.test-runner` (.clj) — Eval + fixture test runner. Lives in `test/`, not `src/`. JVM only.

### Platform tiers

| Tier | Modules | Platforms |
|------|---------|-----------|
| Generic tools | meme.tools.{parser, lexer, render} | JVM, Babashka, ClojureScript |
| Clojure-surface commons | meme.tools.clj.{lex, errors, forms, resolve, expander, stages, values}, meme.tools.clj.parser.{api, grammar, parselets}, meme.tools.clj.ast.{nodes, build, lower} | JVM, Babashka, ClojureScript |
| Core translation (per guest) | m1clj-lang.{api, grammar, parselets, lexlets, form-shape, printer, formatter.flat, formatter.canon}, m2clj-lang.{api, grammar, parselets, lexlets, form-shape, printer, formatter.flat, formatter.canon}, clj-lang.{api, form-shape, printer, formatter.flat, formatter.canon}, jolt-lang.{api, grammar, numbers, interpolate, walk, form-shape, printer, formatter.flat, formatter.canon} | JVM, Babashka, ClojureScript, Jolt |
| Runtime infra | meme.tools.{run, repl}, meme.tools.clj.{run, repl}, m1clj-lang.{run, repl}, m2clj-lang.{run, repl}, meme.{registry, loader} | JVM, Babashka |
| App | meme.cli | JVM, Babashka |
| Jolt host | meme.jolt.inline (`.jolt` files under `jolt-host/`) | Jolt only |
| Test infra | meme.test-runner, dogfood-test, vendor-roundtrip-test | JVM only |

## Documentation

- `doc/PRD.md` — Product requirements, requirements table, known limitations, and future work. Update the requirements table when adding or changing reader/printer behavior.
- `doc/language-reference.md` — Complete syntax reference for writing .m1clj code.
- `doc/design-decisions.md` — Rationale for each design choice.
- `doc/api.md` — Public API reference.
- `m1clj-lang/CLAUDE.md` — Slot vocabulary, three-layer formatter architecture, and extension patterns (custom decomposers, structural fallback, slot renderers).

## Testing conventions

- Every bug fix or behavioral change must include a **scar tissue test** — a regression test in the appropriate `test/meme/regression/*_test.cljc` file that prevents the specific issue from recurring.
- Roundtrip tests (read → print → re-read) go in `test/meme/roundtrip_test.cljc`.
- `.m1clj` example files in `test/examples/tests/` are eval-based (self-asserting). Numeric prefixes (`01_`, `02_`, ...) control execution order — the test runner sorts alphabetically, so fundamentals (core rules, definitions) run before features that build on them. New files should continue the numbering sequence.
- Fixture pairs in `test/examples/fixtures/` compare parsed output against `.edn` expected forms.
- **Vendor roundtrip tests** use git submodules in `test/vendor/` (core.async, specter, malli, ring, clj-http, medley, hiccup). Each `.clj`/`.cljc` file is roundtripped per-form (clj→m1clj→clj) using `:read-cond :preserve` so `ReaderConditional` objects survive the roundtrip. Initialize with `git submodule update --init`. Read errors (Clojure reader limitations) don't fail the test; roundtrip failures do.

### Test file placement

Tests follow the directory split. Each guest owns its own tests; the meme-clj substrate (toolkit + CLI) and cross-lang tests share `test/`:

- `<lang>-lang/test/` — language-specific tests (one tree per guest: `m1clj-lang/test/m1clj_lang/`, `m2clj-lang/test/m2clj_lang/`, `clj-lang/test/clj_lang/`).
- `test/meme/` — meme-clj substrate unit tests (`registry_test`, `loader_test`, `tools/*`), CLI tests (`cli_test`, `test_runner`), and cross-lang integration (dogfood, vendor, examples, snapshot, roundtrip, generative, regression scars). `test_util` is the shared helper.
- `test/e2e/` — end-to-end CLI tests (shell out to `bb meme`).

Do not put cross-lang tests under a single guest's directory.

| File | What belongs here |
|------|-------------------|
| `m1clj_lang/stages_test` | Pipeline stages: parse → read, syntax-quote expansion |
| `m1clj_lang/reader/call_syntax_test` | M-expression call syntax: head type x spacing x arity matrix |
| `m1clj_lang/reader/calls_test` | All Clojure forms as calls: def, defn, fn, let, loop, for, if, when, cond, try, threading, ns, protocols, records, multimethods, concurrency, "everything is a call" |
| `m1clj_lang/reader/interop_test` | Java interop: .method, Class/static, .-field, constructors |
| `m1clj_lang/reader/data_literals_test` | Data literal passthrough: vectors, maps, sets, keywords, numbers |
| `m1clj_lang/reader/dispatch_test` | Reader macros and dispatch: @, ^, ', #', #_, #(), regex, char, tagged literals, reader conditionals, namespaced maps |
| `m1clj_lang/reader/errors_test` | Error cases, rejected forms (unquote outside backtick), error messages with locations, CLJS-specific errors |
| `meme/tools/clj/expander_test` | Syntax-quote expansion: `expand-forms` passthrough, `CljSyntaxQuote` expansion, `CljRaw` unwrapping |
| `meme/tools/clj/resolve_test` | Value resolution: numbers, strings, chars, regex, keywords, tagged literals |
| `m1clj_lang/form_shape_test` | Form-shape decomposition: per-form decomposer output, structural fallback, registry extension |
| `m1clj_lang/printer_test` | Printer-level seams: `:slot-renderers` override, default slot renderers, unknown-slot fallback |
| `m1clj_lang/formatter/flat_test` | Flat formatter: single-line `:m1clj`/`:clj` output, reader sugar, individual form cases |
| `m1clj_lang/formatter/canon_test` | Canonical formatter: width-aware formatting, multi-line layout, comments |
| `meme/tools/render_test` | Doc algebra and layout engine |
| `meme/tools/clj/values_test` | Value serialization: regex, chars, numbers, strings |
| `meme/tools/clj/forms_test` | Form predicates and contracts: AST nodes, metadata, reader conditionals |
| `meme/tools/clj/errors_test` | Error infrastructure: `source-context`, `meme-error`, `format-error` |
| `meme/roundtrip_test` | Read → print → re-read identity. Structural invariant tests. |
| `meme/host_boundary_test` | The host boundary: no source looks for its host by system property, every `#?(:bb …)`/`#?(:jolt …)` is listed in `meme.tools.host` (metadata included), no source calls a Jolt-only namespace (`jolt.*`, `grenadine.*`, by symbol or by string) or names `meme.jolt.*`, `.jolt` files only under `jolt-host/`. JVM only. |
| `meme/jolt_tier` | Not a test: the Jolt tier's runner (`bb test-jolt`, `jolt -M:jolt-test`). Runs every `.cljc` test namespace, the `.clj` ones it lists, and `jolt-host/`'s tests. Differences that stay are `#?(:jolt …)` rows naming an id in `doc/jolt-gaps.md`. |
| `jolt-host/test/meme/jolt/inline_test` | `#~` registered, read, and taken off, for m1clj and m2clj. Jolt only. |
| `jolt_lang/api_test` | The Jolt guest: digit separators, `#$`, declared dispatch macros, format, `jolt->clj`, `read-jolt`, tooling-only registration. Tables measured on Jolt; in the Jolt tier, Jolt's own reader is the oracle. |
| `meme/jolt_guest_parity_test` | On Clojure text the Jolt guest is the clj guest: the repo's sources read to the same forms (both modes) and format to the same text in both (they would not with a one-character punctuation tag, `#%[1]`, the printer's one branch). JVM only. |
| `meme/read_one_test` | The one-form reader: `read-m1clj`, `read-m2clj`, `read-clj` from an offset, `[form end]`, one at a time equal to the whole source's forms. Every host, Babashka and Jolt included. |
| `meme/guest_conformance_test` | Cross-guest conformance table: one shared input table, a per-guest expected column, asserted against m1clj, m2clj and clj. No guest code is merged — it is a test that reads three guests. Characterization tier. |
| `meme/regression/scan_test` | Scar tissue: scanner bugs (bracket depth, char/string in syntax-quote, symbol parsing, EOF handling, keyword validation, unterminated literals) |
| `meme/regression/reader_test` | Scar tissue: parser bugs (discard sentinel, depth limits, head types, spacing, duplicates, metadata) |
| `meme/regression/emit_test` | Scar tissue: printer and formatter bugs (regex escaping, reader-sugar formatting, deferred auto-keywords, metadata, comments, width) |
| `meme/regression/errors_test` | Scar tissue: error infrastructure and resolve error-wrapping bugs (source-context, gutter width, CLJS guards) |
| `m1clj_lang/api_test` | Language API (`m1clj->forms`, `forms->m1clj`, `format-m1clj-forms`, etc.) |
| `meme/registry_test` | Lang registry: command maps, EDN loading, extension dispatch, user lang registration. JVM only. |
| `meme/cli_test` | CLI unit tests: file type checking, extension swapping |
| `e2e/cli_test` | End-to-end CLI integration tests. JVM only. |
| `e2e/embedder_registration_test` | End-to-end embedder contract: each guest entry point registers its lang, in a FRESH JVM per case. Subprocess, because the thing under test is a namespace's load-time side effect. JVM only. |
| `e2e/write_path_test` | End-to-end write path: run the real CLI, read the bytes back, compare bytes and forms. Characterization tier — rows asserting known-bad behavior are tagged by finding id. JVM only. |
| `e2e/load_parity_test` | G4 gate: a guest source behaves as its `.clj` twin does on the host. Four guest paths, each against the Clojure path it claims to be (`load-file` through the loader and `run-file` vs `load-file`; `run-string` vs `load-string`; `require` vs `require`), over fourteen probes — var `:line`/`:file`, compiler-var isolation, `*ns*`, result, compile-error location, `*file*`, a stack frame, `*read-eval*`, a raw-thread load, and what a failed load throws (a runtime error, one after a comment, one in a `def`, one in a macro, a read error) — in one fresh JVM. Then `bb meme run x.m1clj …` vs `bb x.clj …` over six command lines; one REPL session vs `clojure.main/repl` (exactly) and Babashka's (values); and compiled classes newer and older than their sources. `known-bad` is empty. JVM only. |
| `m1clj_lang/repl_test` | REPL: `input-state`, and sessions through the real `start` (injected `:read-line`) — multi-line input, the exact prompt transcript, result vars, session bindings, errors. JVM only. |
| `m1clj_lang/run_test` | File runner: `run-string`, `run-file`, shebang handling, custom eval-fn |
| `meme/loader_test` | Namespace loader: `load` interception, classpath `.m1clj` discovery, `install!`/`uninstall!` lifecycle. JVM/Babashka. |
| `meme/examples_test` | Integration scenarios, multi-feature examples |
| `meme/emit_fixtures_test` | m1clj↔clj conversion fixture validation. JVM only. |
| `meme/dogfood_test` | Meta: m1clj roundtrips its own source files |
| `meme/meta_test` | Meta: guards `deps.edn` test-discovery drift — every test file is matched by a `:patterns` regex / `-d` arg, and every configured dir exists. JVM only. |
| `meme/host_interop_guard_test` | Meta: static scan banning host `.-tag`/`.-form`/`.-splicing` interop on TaggedLiteral/ReaderConditional in shippable source (crashes under bb GraalVM native-image). JVM only. |
| `meme/snapshot_test` | Characterization tests: exact token and form snapshots. Regression net for stage refactoring. |
| `meme/generative_test` | Property-based tests with test.check. Print→read roundtrip on generated forms. JVM only. |
| `meme/generative_cljs_test` | Cross-platform property-based tests. |
| `meme/vendor_roundtrip_test` | Vendor roundtrip: real-world Clojure libraries (git submodules in `test/vendor/`) roundtripped per-form through clj→m1clj→clj. JVM only. |
| `meme/vendor_cross_check_test` | Vendor parity gate: clj-lang's parse output compared against `clojure.core/read-string` on the vendored libraries; baseline 0 divergences. Also the eval reader: every file read with `:mode :eval` against `read` with `:read-cond :allow`, zero divergences over 627 files. JVM only. |
| `meme/trivia_conservation_test` | G1 gate: every writer (format, to-clj, to-m1clj, to-m2clj) in every guest conserves comments, `#_` markers and forms — over the vendor corpus and repo sources, and over seeds with trivia inserted at every token boundary. Characterization tier: known losses are rows tagged by finding id. JVM only. |
| `meme/metadata_conservation_test` | G2 gate: random metadata at random positions (special-form slots included) survives every guest's form printer, and metadata holding `#?`, a syntax-quote or `0xFF` reaches `eval` as the host value (JVM). Characterization tier: known losses are excluded by named predicate and pinned by explicit rows. |
| `meme/host_differential_test` | G3 gate: one generated token table (numbers × terminators, chars, strings, keywords, symbols, namespaced maps, tags, regexes, comment terminators) read by the toolkit and by the host — `clojure.core/read` on the JVM, `cljs.tools.reader` on ClojureScript. Characterization tier: disagreements are rules tagged by finding id. |
| `meme/structural_differential_test` | G6 gate: generated sources (fragments × contexts, alone and in pairs) read the way the eval path reads them and by `clojure.core/read` with `:read-cond :allow`, in a clj and an m1clj column; structure, types and user metadata compared. Characterization tier: each rule names a finding and pins its row count. JVM only. |
| `meme/tools/parser_test` | Generic Pratt parser engine: grammar-driven scanning, precedence, depth guards. |
| `meme/tools/lexer_test` | Scanlet builders (wrappers that turn consume-fns into scanlet nodes). |
| `meme/tools/run_test` | Generic run pipeline (grammar-agnostic): the split-units/prepare-unit loop, error paths, custom eval-fn halt semantics. |
| `meme/tools/clj/lex_test` | Clojure-surface lexical conventions: char predicates, consume helpers, trivia consumers. |
| `meme/tools/clj/parser/api_test` | Native Clojure parser public surface: `clj->ast`, `clj->forms`. |
| `meme/tools/clj/parser/grammar_test` | Native Clojure grammar spec: list parselet, dispatch routing. |
| `meme/tools/clj/ast/nodes_test` | AST record types: field round-trip, predicates, equality. |
| `meme/tools/clj/ast/lower_test` | The reader, driven directly (parse → build → lower): node types (atom/call/list/vector/map/set/bare-list/meta/anon-fn/namespaced-map/reader-cond/tagged), metadata propagation, error positions, `find-duplicate`'s presence contract. Runs under `bb test-portable` too. |
| `m2clj_lang/api_test` | m2clj language API surface (mirrors `m1clj_lang/api_test`). |
| `m2clj_lang/printer_test` | m2clj printer seams — bare-paren rendering of `CljQuote{notation: :bare}` and `(quote …)` canonicalization. |
| `m2clj_lang/run_test` | m2clj file runner: runtime scars for the m2clj eval path. JVM/Babashka. |
| `m2clj_lang/reader/bare_paren_test` | The distinguishing m2clj rule: bare-paren forms lower to `(quote …)`; head-adjacency still required for calls. |
| `clj_lang/api_test` | clj-lang surface: native S-expression parsing and formatting through the toolkit's pipeline. |
| `clj_lang/form_shape_test` | clj-lang form-shape decomposition: per-form decomposer output, structural fallback, registry extension. |
| `clj_lang/printer_test` | clj-lang printer seams: `:slot-renderers` override, default slot renderers, unknown-slot fallback. |

## Development tools

### clojure-lsp

clojure-lsp (with clj-kondo) provides useful static analysis for development, testing, and debugging:

- **Symbol navigation**: `documentSymbol` lists all defs/defns in a file; `workspaceSymbol` searches across the entire codebase.
- **Cross-references**: `findReferences` traces usage across all source and test files.
- **Go to definition / hover**: Jump to any symbol's source or get inline docs.
- **Call hierarchy**: `incomingCalls`/`outgoingCalls` map the call graph between namespaces.
- **Diagnostics (clj-kondo)**: Catches unused requires, unresolved symbols, unused bindings. Known noise to ignore:
  - `generative_test.clj` "unresolved symbol" errors — macro-generated `deftest` names from `defspec`.
  - `.cljc` files with `#?` reader conditionals — clj-kondo analyzes one platform branch and flags requires/vars used only in the other branch as unused. Affects `meme/tools/clj/resolve.cljc`, `m1clj_lang/repl_test.cljc`, `meme/tools/clj/errors_test.cljc`, `meme/regression/errors_test.cljc`, `m1clj_lang/reader/dispatch_test.cljc`, `meme/regression/scan_test.cljc`.
  - `repl.clj` "unused public var `start`" / `test_runner.clj` "unused public var `run-all-meme-tests`" — entry points called externally (bb.edn, CLI), not from Clojure source.

clojure-lsp is configured via the `.claude-plugin/` directory for Claude Code integration. Requires `clojure-lsp` on PATH (`brew install clojure-lsp/brew/clojure-lsp`).

## Per-lang syntax quick references

Each guest's syntax cheatsheet lives next to its source:

- `m1clj-lang/CLAUDE.md` — m1clj M-expression syntax (the dominant surface; CLI default).
- `m2clj-lang/CLAUDE.md` — m2clj's surgical diff from m1clj (bare-paren-as-list).
- `clj-lang/CLAUDE.md` — clj-lang (native Clojure, no surface changes).
- `jolt-lang/CLAUDE.md` — jolt-lang (Jolt's reader additions over Clojure).

For the full m1clj language spec, see `doc/language-reference.md`.

## Glossary

Source of truth for the names this project uses. Every doc, docstring, and prose line should mean exactly what this section says — no drift, no aliases.

The point is to fix the **programme / language / toolkit** distinction so the prose stops conflating them.

### The programme

**meme-clj** — a syntax-experimentation toolkit and research programme for Clojure. The repo, the Clojars artifact, the GitHub project. *Not* a language. The programme's claim is that a Clojure host can carry alternative surface syntaxes without giving up macros, semantics, or ecosystem. The toolkit is the durable artifact; specific languages are experiments built on top of it.

### The languages

- **m1clj** — the **first** language of the programme. M-expressions for Clojure, in the spirit of McCarthy (1960). One rule: `f(x y)` → `(f x y)`. File extension: `.m1clj`. Registry key: `:m1clj`.
- **m2clj** — m1clj plus one rule: a paren without head adjacency (`(x y z)`) is a list literal that lowers to `(quote (x y z))` instead of being a parse error. Calls still require head adjacency (`f(x y)`), so call-vs-data remains structural at the reader layer. File extension: `.m2clj`. Registry key: `:m2clj`.
- **clj** (lang) — native Clojure surface (S-expressions) registered with the toolkit as a sibling guest. Proves the toolkit is genuinely language-agnostic. Registry key: `:clj`. File extensions: `.clj` / `.cljc`.
- **jolt** (lang) — the surface of Jolt, a Clojure on Chez Scheme: Clojure's plus Jolt's documented reader additions. Tooling only (formats and converts; no `:run`). Registry key: `:jolt`. File extension: `.jolt`. Not Jolt itself, and not affiliated with it: Jolt-only code that runs on Jolt lives in `jolt-host/`.

Future guests are expected. The plural is the whole point. Each guest is **sovereign**: even when two langs look temporally similar (m1clj and m2clj share most of their printer and form-shape today), the duplication is intentional — langs may diverge, and the architectural direction is one Clojars artifact per lang.

### The toolkit (`meme.*`)

These are programme-level names — they refer to the toolkit, never to a specific language.

| Name | What it is |
|---|---|
| `meme-clj` | The repo / Clojars artifact / programme |
| `meme` (binary) | The CLI of the toolkit (`bb meme …`) |
| `meme.tools.*` | Generic, lang-agnostic toolkit: Pratt engine, render, lex builders |
| `meme.tools.clj.*` | Clojure-surface commons: AST, stages, expander, resolver — shared by every Clojure-flavored guest |
| `meme.registry` | Lang registry: registration, resolution, EDN loading |
| `meme.loader` | Namespace loader: intercepts `load` / `load-file` for guest extensions |
| `meme.cli` | App tier — the CLI dispatch |
| `meme.fuzz.*` | Fuzz targets (Jazzer) |
| `meme.test-runner` | Babashka eval-test driver for `.m1clj` examples |

The CLI binary is called `meme` because it dispatches on behalf of the toolkit to whichever lang is registered for the input. `bb meme run foo.m1clj` runs through the m1clj lang; `bb meme run foo.clj` runs through clj. The binary name belongs to the programme.

### The languages' implementations

| Name | What it is |
|---|---|
| `m1clj-lang.*` | The m1clj language: grammar, parselets, printer, formatter, form-shape |
| `m2clj-lang.*` | The m2clj language: same shape as m1clj-lang, sovereign tree |
| `clj-lang/src/clj_lang/api.cljc` | The clj language registration shim (parser comes from `meme.tools.clj.parser.*`) |
| `jolt-lang.*` | Jolt's surface: Clojure's grammar plus Jolt's additions; printer and formatters copied from clj-lang |

Each `<lang>-lang.*` tree is the language's home and its public name in the source. The lang-specific parselets, printer, and form-shape live there; the shared backbone they sit on lives in `meme.tools.clj.*`.

### Editor packages

These predate the language rename and have not followed it: they recognise the soft-deprecated `.meme` extension, not `.m1clj` or `.m2clj`. Their names follow the toolkit, not the language they highlight.

- `tree-sitter-meme` — Tree-sitter grammar
- `vscode-meme` — VS Code extension
- `zed-meme` — Zed extension
