# CLAUDE.md — clj-lang

Sovereign guest of the meme-clj toolkit. The native S-expression Clojure surface, registered as `:clj`.

## What clj-lang is

A proof that the toolkit is genuinely language-agnostic. No new syntax — the surface is just Clojure as Clojure has always been written. What clj-lang adds is a registry entry that wires existing toolkit pieces together so the CLI's `format` and `to-clj` commands work on `.clj` and `.cljc` files, plus its own printer and formatter so it is fully independent of any other guest.

File extensions: `.clj`, `.cljc`. Registry key: `:clj`.

## What it owns

clj-lang carries its own printer, form-shape registry, and formatters. The parser and AST tier are shared toolkit-level infrastructure:

- **Parse** — `meme.tools.clj.parser.api/clj->ast` (shared toolkit)
- **AST** — `meme.tools.clj.ast.{nodes,build,lower}` (shared toolkit)
- **Print** — `clj-lang.printer` (sovereign)
- **Form-shape** — `clj-lang.form-shape` (sovereign)
- **Formatters** — `clj-lang.formatter.{flat,canon}` (sovereign)

The `:run` slot is intentionally absent — `meme.cli` already eval-loads `.clj` files via Clojure's standard mechanisms. clj-lang only handles surface conversions and formatting.

## Files

```
clj-lang/src/clj_lang/
├── api.cljc            Lang-map composition + self-registration as :clj.
├── form_shape.cljc     Special-form decomposition into named slots.
├── printer.cljc        Doc tree builder for native Clojure S-expressions.
└── formatter/
    ├── flat.cljc       Single-line format.
    └── canon.cljc      Canonical multi-line format.
```

That's the entire lang. Roughly 500 lines across 5 files.

## Why it exists

The first guest (m1clj) was a syntactic experiment. Adding clj-lang as a sibling proved the toolkit's seams are real — the parser, AST, stages, and printer don't presume M-expression syntax. Anything Clojure-flavored can sit on the same backbone.

The vendor cross-check parity gate (see `test/meme/vendor_cross_check_test.clj`) compares clj-lang's parse output to `clojure.core/read-string` on real-world Clojure libraries. All seven vendor projects sit at parity baseline 0 — full parity, any new divergence is a regression.

## Tests

Per-lang tests live under `clj-lang/test/clj_lang/`:

- `api_test.cljc` — surface tests for the lang's public API.
- `form_shape_test.cljc` — decomposition of special forms into slots.
- `printer_test.cljc` — printer-level seams (`:slot-renderers`, defaults, metadata).

The bulk of clj-lang's correctness is also covered by tests against the shared layers it reuses: `test/meme/tools/clj/parser/*`, `test/meme/tools/clj/ast/*`, and the vendor cross-check suite.
