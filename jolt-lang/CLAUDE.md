# CLAUDE.md — jolt-lang

Sovereign guest of the meme-clj toolkit, for the surface of Jolt (Clojure on Chez Scheme). Tooling only.

## What it is

Jolt's surface is Clojure's plus three reader additions that Clojure refuses. This guest reads them, writes them back as written, and converts them to Clojure:

- **Digit separators.** `1_000_000` is `1000000`. The rule is Java's: an underscore sits between two digits of its part, never against the sign, `0x`, `NrDDD`'s `r`, the point, the exponent, the ratio slash, or `N`/`M`. A run of underscores is one separator. `jolt-lang.numbers`.
- **`#$"…"` interpolation.** core.incubator's `~{form}` / `~(form)` grammar, applied to the string's value: `#$"a ~{x}"` is `(clojure.core/str "a " x)`. A string with no marker is itself. `jolt-lang.interpolate`.
- **User dispatch macros.** Jolt opens `#` to the punctuation characters `$%&*+-./<>@[`|~` (`jolt.reader/set-dispatch-macro!`). A tooling reader cannot run their functions, so the caller declares them in `:dispatch-macros`, `{char tier}`:
  - `:default` is read as `#<char>` before a form. That is a `CljTagged` whose tag is the character, which is what the default tier is: a reader function given the next form.
  - `:raw` is refused, since only the function knows where its text ends.
  - An undeclared character is read as Clojure reads it: a tag. `jolt-lang.grammar`.

File extension: `.jolt`. Registry key: `:jolt`. It has no `:run`, so `meme.loader` never loads a `.jolt` file on any host. Running Jolt code is Jolt's job: see `jolt-host/` for the Jolt-only side.

Everything else is Clojure's, read by the toolkit on every host. That includes where Jolt's reader differs from Clojure's (`doc/jolt-gaps.md`, JR rows). The guest reads Jolt's additions, not its gaps.

## Where the rules come from

Written from Jolt's documented reader rules (its CHANGELOG), not from its source, which is EPL-2.0 (`doc/jolt-plan-2026-12-11.md`, the eighth boundary). The CHANGELOG leaves some cases open: which characters are open, and `#$`'s edge cases. Those were measured on Jolt v0.8.34. The tests' tables are those measurements. In the Jolt tier, Jolt's own reader reads each row again as an oracle. Two rows differ, each naming its gap:
- `0_x52`, which the documented rule refuses and Jolt reads (JX-2);
- `36rZ_N`, Clojure's digits, where Jolt reads `N` as a suffix (JR-4).

## Diff from clj-lang

The printer, form-shape and formatters are copies of clj-lang's, sovereign as every guest's are. **Do not lift them into shared modules.** The genuine divergence:

1. **`grammar.cljc`.** Clojure's grammar (`meme.tools.clj.parser.grammar`) with its own `#` scanlet for declared dispatch macros, one grammar per declaration set.
2. **`numbers.cljc`.** The number token's reading, passed to the toolkit as `:resolve-number`.
3. **`interpolate.cljc`.** The `#$` grammar, an AST→AST expansion. It runs on every read for its errors, since Jolt reads `#$` as it reads the file. It is applied for `:mode :eval` and for `jolt->clj`. Forms in it carry no positions, as on Jolt.
4. **`walk.cljc`.** A bottom-up AST walk that reaches discarded forms, since `#_` reads its form.
5. **`printer.cljc`, one branch (`tagged-separator`).** A dispatch character is written against a form that begins with a delimiter that ends a symbol: `#$"…"`, `#%[1]`. Before anything else it keeps the space, so the text reads back the same whether the character was declared or not. That includes a set (`#` is a symbol character, so `#%#{1}` is a tag `%#`) and a form with a comment or `#_` in front of it.

On Clojure text the two guests read alike, and format alike but for that branch: clj-lang writes Clojure's `#% [1]`. `meme.jolt-guest-parity-test` reads and formats the repo's sources in both, and compares.

## Files

```
jolt-lang/src/jolt_lang/
├── api.cljc            Public API + lang map. Self-registers as :jolt (no :run).
├── grammar.cljc        Clojure's grammar + declared dispatch macros.
├── numbers.cljc        Digit separators.
├── interpolate.cljc    #$ interpolation.
├── walk.cljc           AST walk through discards.
├── form_shape.cljc     Copy of clj-lang's.
├── printer.cljc        Copy of clj-lang's, plus tagged-separator.
└── formatter/
    ├── flat.cljc       Copy of clj-lang's.
    └── canon.cljc      Copy of clj-lang's.
```

## Public API

`jolt-lang.api`:

- `jolt->ast`, `jolt->forms`: read. Tooling forms keep `#$` as a tagged literal `$` and a separated number as a `CljRaw`. `:mode :eval` gives the forms Jolt's reader gives, a reader conditional read for Jolt's features, `#{:jolt :clj}`, on any host.
- `read-jolt`: one form from an offset, `[form end]` (J3's shape).
- `format-jolt`: lossless format.
- `jolt->clj`: Clojure text. `#$` is expanded, separators are taken out in the same notation (`0xFF_FF` becomes `0xFFFF`), and a declared macro is refused. Comments are kept.

Options: `:dispatch-macros`, plus the toolkit reader's (`:mode`, `:read-cond`, `:features`, `:resolve-keyword`, `:resolve-symbol`, `:grammar`).

## Tests

- `jolt-lang/test/jolt_lang/api_test.cljc`: the tables above, plus format, conversion, `read-jolt` and registration. Every host. On Jolt, the oracle.
- `test/meme/jolt_guest_parity_test.clj`: on Clojure text, the same forms and format as clj-lang. JVM only.
