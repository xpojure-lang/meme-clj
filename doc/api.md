# meme-clj API Reference

Namespaces are organized in four tiers: `meme.tools.{parser,lexer,render}` (generic tools), `meme.tools.clj.*` (Clojure-surface commons shared across Clojure-flavored guests), `m1clj-lang.*` (the m1clj language), and `meme.*` (shared runtime infra — `meme.registry`, `meme.loader` — plus the `meme.cli` app).

> **Naming.** "meme-clj" is the toolkit; "m1clj" is the language. The
> public API of the language lives under `m1clj-lang.api`. See
> the Glossary section in `CLAUDE.md` for the full vocabulary.

## m1clj-lang.api

The public API for reading and printing m1clj syntax, organized in three tracks plus a lossless AST track:

```
         text-to-form          form-to-text
m1clj str ──→ m1clj->forms ──→ forms ──→ forms->m1clj ──→ m1clj str
clj str   ──→ clj->forms   ──→ forms ──→ forms->clj   ──→ clj str

         text-to-text (compositions)
m1clj str ──→ m1clj->clj  ──→ clj str
clj str   ──→ clj->m1clj  ──→ m1clj str

         text-to-AST (lossless tier — for tooling)
m1clj str ──→ m1clj->ast  ──→ CljRoot
clj str   ──→ clj->ast    ──→ CljRoot
```

### Text-to-form track

#### m1clj->forms

```clojure
(m1clj-lang.api/m1clj->forms s)
(m1clj-lang.api/m1clj->forms s opts)
```

Read an m1clj source string. Returns a vector of Clojure forms. All platforms.

Options:
- `:resolve-keyword` — function that resolves auto-resolve keyword strings (`"::foo"`) to keywords at read time. On JVM/Babashka, `run-string`/`run-file`/`start` inject a default that matches Clojure's `LispReader`: `::name` resolves against the live `*ns*`, `::alias/name` through `ns-aliases`, and an unregistered alias throws `Invalid token: ::alias/name`. `m1clj->forms` in its default tooling mode resolves nothing, so `::` keywords are deferred (a `CljAutoKeyword`, which the form-level expander turns into `(read-string "::foo")`); with `{:mode :eval}` the same default applies as in `run-string`. On CLJS no default is available and the deferral applies in both modes.
- `:resolve-symbol` — function that resolves symbols during syntax-quote expansion (e.g., `foo` → `my.ns/foo`). On JVM/Babashka, `run-string`/`run-file`/`start` inject a default that matches Clojure's `SyntaxQuoteReader` (inlined in `m1clj-lang.run`). When calling `m1clj->forms` directly, symbols in syntax-quote are left unqualified unless this option is provided or `{:mode :eval}` is given, which uses the same default. On CLJS, no default is available.

- `:mode` — `:tooling` (default) or `:eval`. See below. Anything else is an error.
- `:features` — with `:mode :eval`, the set of reader-conditional features to select for. Default: the host's — `#{:clj}`, `#{:bb :clj}` on Babashka, `#{:cljs}`. Must be a set.

With `:mode :eval` on JVM/Babashka, `:resolve-keyword` and `:resolve-symbol` default to the host's resolvers (`meme.tools.clj.resolve/host-resolve-keyword` and `host-resolve-symbol`, which `meme.tools.clj.run` re-exports as `default-resolve-*`): `::a` and `` `x `` are read against `*ns*`, as `clojure.core/read` reads them. In tooling mode, and on ClojureScript, a `::kw` read without a resolver stays deferred.

**Two kinds of forms.** By default `m1clj->forms` returns *tooling* forms, which keep what a printer needs: reader conditionals (`#?`, `#?@`) are reader-conditional records — native `clojure.lang.ReaderConditional` on JVM/Babashka, a `CljReaderConditional` polyfill on ClojureScript — a syntax-quote is a record, and a number or string written in a notation is a `CljRaw`. With `{:mode :eval}` it returns the forms `eval` takes, which is what `run-string`/`run-file`/`start` read: a reader conditional refused (`Conditional read not allowed`) unless `:read-cond :allow` is passed too, as `clojure.core/read` refuses one — and then the branch for `:features` selected by Clojure's rule, `#?@` spliced into its parent, syntax-quotes expanded, plain values, and `{:line :column}` on every non-empty list. A tag with no reader is a `TaggedLiteral` in tooling forms and an error in eval forms, after `*default-data-reader-fn*` has been asked. Inside a reader conditional in tooling forms no tag reader runs, as under `:read-cond :preserve`: every tag there, a record's included, is a `TaggedLiteral`. `:read-cond` has that one value in that one mode; any other use of it throws `:m1clj/deprecated-opt`, since the tooling reader always preserves reader conditionals.

```clojure
(m1clj->forms "#?(:clj f(0xFF) :cljs g())")
;=> [#?(:clj (f #CljRaw{:value 255 :raw "0xFF"}) :cljs (g))]

(m1clj->forms "#?(:clj f(0xFF) :cljs g())" {:mode :eval})
;=> [(f 255)]                              ; on the JVM

(m1clj->forms "#?(:clj f(0xFF) :cljs g())" {:mode :eval :features #{:cljs}})
;=> [(g)]
```

```clojure
(m1clj->forms "+(1 2 3)")
;=> [(+ 1 2 3)]

(m1clj->forms "def(x 42)\nprintln(x)")
;=> [(def x 42) (println x)]
```

**Note:** tooling forms may hold internal record types that preserve source notation: `CljRaw` (for hex numbers, unicode escapes, etc.) wraps a `:value` and `:raw` text; `CljAutoKeyword` (for `::` keywords) wraps a `:raw` string. If you need plain Clojure values, read with `{:mode :eval}`. On ClojureScript, where every number is a double, the `CljRaw` of `1N`, `1.5M`, a ratio or an integer past 2^53 holds the value ClojureScript's own reader gives the token (1, 1.5, the quotient, the nearest double) beside the token itself; `{:mode :eval}` returns the value, and every printer — `forms->clj` included — writes the token back.

#### read-m1clj

```clojure
(m1clj-lang.api/read-m1clj s pos)
(m1clj-lang.api/read-m1clj s pos opts)
```

Read one form of `s` from offset `pos`, as `clojure.core/read` reads one from a stream. It returns `[form end]`, where `end` is the offset just past the form, before any trivia after it. With only trivia and discards left, it returns `nil`. A read `nil` is `[nil end]`. Options are `m1clj->forms`'s.

- A discard before the form is read for its errors, then dropped.
- A `#?` with no branch for the features, in `:mode :eval`, is read past.
- An unfinished form throws, with `:incomplete` in its ex-data.
- Positions are the whole source's.

Reading from 0 until `nil` gives what `m1clj->forms` gives. `m2clj-lang.api/read-m2clj` and `clj-lang.api/read-clj` are the same for their guests. All three call `meme.tools.clj.parser.api/read-one`, which takes the guest's grammar as `:grammar`. The function works on every host. `[form end]` is the shape Jolt's raw reader macros take.

```clojure
(read-m1clj "f(x) ;c\n g(y)" 0)  ;=> [(f x) 4]
(read-m1clj "f(x) ;c\n g(y)" 4)  ;=> [(g y) 13]
(read-m1clj " ;only a comment" 0) ;=> nil
(read-m1clj "#~f(x) (+ 1 2)" 2)  ;=> [(f x) 6], the rest left for the host
```

#### forms->m1clj

```clojure
(m1clj-lang.api/forms->m1clj forms)
```

Print a sequence of Clojure forms as m1clj text. All platforms.

**Note:** Reference types (atoms, refs, agents) print as `#object[...]` which cannot be round-tripped. This matches Clojure's own behavior.

**Throws `:m1clj/unrepresentable-head`** when a call head is written with a
notation that has no sound M-expression spelling — a syntax-quote, a tagged
literal, or a metadata-carrying head. In m1clj a prefix notation binds to the
next complete form *including* its call suffix, so `^String f(x)` would read
with the tag on the enclosing list rather than on `f`. Heads that do have an
exact spelling are re-spelled instead: `'f` → `quote(f)`, `@f` →
`clojure.core/deref(f)`, `#'f` → `var(f)`, `~f` → `clojure.core/unquote(f)`,
`~@f` → `clojure.core/unquote-splicing(f)`. Self-delimiting heads (`#()`,
`#{}`, `#:ns{}`, `#?()`, `#""`, `[]`, `{}`, nested calls, atoms) are
untouched, and so is every self-delimiting dispatch whose rendering starts
with `#` (`#{}`, `#""`, `#()`, `#:ns{}`, `#?()`) — a tag is a symbol, and the
character after the `#` is what tells them apart.

Metadata is checked before the re-spellings and for every head shape, because
a re-spelling is built from the head's inner form and would drop it silently.

Every offending site in one call is collected and reported together, with
duplicates removed: `:line`/`:col` name the first, `:sites` lists them all,
and `:secondary` carries the rest in the shape
`meme.tools.clj.errors/format-error` renders. See
`doc/design-decisions.md` → *Syntactic transparency*.

```clojure
(forms->m1clj ['(+ 1 2 3)])
;=> "+(1 2 3)"
```

### Form-to-text track

#### forms->clj

```clojure
(m1clj-lang.api/forms->clj forms)
```

Print Clojure forms as a Clojure source string. All platforms.

```clojure
(forms->clj ['(def x 42) '(println x)])
;=> "(def x 42)\n\n(println x)"
```

#### clj->forms

```clojure
(m1clj-lang.api/clj->forms clj-src)
```

Read a Clojure source string, return a vector of forms. All platforms — routes through the toolkit's native parser, no `read-string` dependency.

```clojure
(clj->forms "(defn f [x] (+ x 1))")
;=> [(defn f [x] (+ x 1))]
```

### Pretty-printing

#### format-m1clj-forms

```clojure
(m1clj-lang.api/format-m1clj-forms forms)
(m1clj-lang.api/format-m1clj-forms forms opts)
```

Format Clojure forms as canonical (width-aware, multi-line) m1clj text. Uses indented parenthesized form for calls that exceed the line width. The plain-form path is structural — comments, sugar, set source order, and namespaced-map prefixes only survive the source-driven `format-m1clj` path (which routes through the AST tier). All platforms.

Options:
- `:width` — target line width (default: 80)
- `:style` — as `format-m1clj` takes it

```clojure
(format-m1clj-forms ['(defn greet [name] (println (str "Hello " name)))])
;=> "defn( greet [name] println(str(\"Hello \" name)))"
;; (fits the default width 80 on one line; note the `defn( ` open-space
;;  convention. Pass {:width N} to force a narrower multi-line layout.)
```

#### format-m1clj

```clojure
(m1clj-lang.api/format-m1clj source opts)
```

Source-to-source convenience: parses an m1clj source string into the AST tier and re-emits it at the requested width. Lossless — comments, reader sugar (`'`, `@`, `#'`, `#()`), set source order, and namespaced-map prefixes all survive the round-trip. Used by the `meme format` CLI command. All platforms. `opts` is required (pass `{}` for defaults).

Options:
- `:width` — target line width (default: 80)
- `:style` — `"canon"` or unset for canon; `"flat"`, one line per form, which takes no width; `"clj"`, Clojure laid out by canon's `:clj` mode at `:width`; or a style map, canon with that style (see `m1clj-lang/CLAUDE.md`). Anything else, a keyword included, throws. The converters' adapters take `"canon"` and `"flat"`. m2clj's `format-m2clj` and `format-m2clj-forms` take the same; clj-lang's `format-clj` takes `"canon"`, `"clj"` (both canon), `"flat"` or a style map.

### Text-to-text track

#### m1clj->clj

```clojure
(m1clj-lang.api/m1clj->clj source)
(m1clj-lang.api/m1clj->clj source opts)
```

Convert m1clj source string to Clojure source string (lossless by default — routes through the AST tier and prints in `:clj` mode, preserving reader sugar, namespaced-map prefixes, set source order, and metadata). All platforms.

Reader conditionals are preserved as `#?(...)` in the output — faithful for `.cljc` conversion. For the eval-time value, use `run-string` instead.

Options: same as `m1clj->forms` (`:resolve-keyword`, `:resolve-symbol`).

```clojure
(m1clj->clj "println(\"hello\")")
;=> "(println \"hello\")"
```

#### clj->m1clj

```clojure
(m1clj-lang.api/clj->m1clj clj-src)
```

Convert a Clojure source string to m1clj source string. All platforms — routes through the AST tier (`clj->ast` then printer in `:m1clj` mode), so reader sugar, namespaced-map prefixes, and set source order are preserved.

**Throws `:m1clj/unrepresentable-head`** on a call head with no sound m1clj
spelling — see `forms->m1clj` above for the full rule. `m1clj->clj` and
`forms->clj` are unaffected: an S-expression delimits its own head, so every
notation is sound in `:clj` mode.

```clojure
(clj->m1clj "(defn f [x] (+ x 1))")
;=> "defn(f [x] +(x 1))"
```

### AST-tier track (lossless)

The AST tier preserves position, trivia, and notation as record fields,
making it the right entry point for tooling that must round-trip user
syntax (formatters, refactorers, transpilers, LSP servers). Records are
defined in `meme.tools.clj.ast.nodes`; all 25 implement the `AstNode`
protocol with `children` / `rebuild`.

#### m1clj->ast

```clojure
(m1clj-lang.api/m1clj->ast source)
(m1clj-lang.api/m1clj->ast source opts)
```

Parse an m1clj source string into a `CljRoot` AST. All platforms.

```clojure
(m1clj->ast "f(x)")
;=> #CljRoot{:children [#CljList{:children [#CljSymbol{:name "f" ...}
;                                           #CljSymbol{:name "x" ...}]
;                                :pos {...} :trivia {...}}]}
```

`m1clj->forms` is a thin shim: `(ast->forms (m1clj->ast s opts) opts)`.

#### clj->ast

```clojure
(m1clj-lang.api/clj->ast source)
(m1clj-lang.api/clj->ast source opts)
```

Parse a native Clojure source string into a `CljRoot` AST. All platforms —
uses `meme.tools.clj.parser.api/clj->ast` under the hood. The AST type is
the same as `m1clj->ast`; consumers do not need to know which surface a
tree came from.

### lang-map

```clojure
m1clj-lang.api/lang-map
```

The self-description map the CLI and registry consume. Keys: `:extension`, `:extensions` (additional variants), `:format`, `:to-clj`, `:form-shape`, and — JVM-only — `:run`, `:repl`. `:to-m1clj` (CLI alias `from-clj`) is optional — only present on langs that own a syntax printer. m1clj registers itself under `:m1clj` at ns-load via `meme.registry/register-builtin!`; other hosts can inspect or reference `lang-map` directly.

## m1clj-lang.form-shape

Semantic decomposition of Clojure special forms into named slots. See [`m1clj-lang/CLAUDE.md`](../m1clj-lang/CLAUDE.md#form-shape) for the slot vocabulary, extension patterns, and consumer sketches. The three slot layers — notation (printer), form-shape (this namespace), style (formatter) — are independently composable.

### registry

```clojure
m1clj-lang.form-shape/registry
```

The built-in registry of decomposers, a plain map `{head-symbol → (fn [args-vec] → slots)}`. Extend with `assoc`, compose with `merge`, or wrap with `with-structural-fallback`. Consumed by `lang-map`'s `:form-shape` key and threaded through formatters to the printer.

### decompose

```clojure
(m1clj-lang.form-shape/decompose registry head args)
```

Look up `head` in `registry` and apply its decomposer to `args`. Returns a vector of `[slot-name value]` pairs in source order, or `nil` if no decomposer matches (and no structural fallback is installed). A nil `registry` yields nil for every head — every form renders as a plain call.

When the registry carries a `::fallback-fn` in its metadata (see `with-structural-fallback`), a missed lookup consults the fallback; this lets user macros inherit layout from structural shape alone.

### with-structural-fallback

```clojure
(m1clj-lang.form-shape/with-structural-fallback registry)
```

Return a registry (same entries) that uses structural inference when no entry matches a given head. Two patterns are recognized:

- `(HEAD name [params] body*)` — inferred as defn-like
- `(HEAD [bindings] body*)` — inferred as let-like

A user macro matching either pattern inherits canonical layout without being registered. Other shapes return nil (plain-call rendering).

Opt-in: the built-in `registry` has no fallback by default, so existing code doesn't silently change layout for user macros.


## m1clj-lang.printer

Low-level Doc tree builder. Most callers should use `formatter.flat` or `formatter.canon` instead.

### to-doc

```clojure
(m1clj-lang.printer/to-doc form)
(m1clj-lang.printer/to-doc form mode)
(m1clj-lang.printer/to-doc form mode style)
(m1clj-lang.printer/to-doc form mode style form-shape)
```

Convert a Clojure form to a Wadler-Lindig Doc tree. The Doc tree is passed to `meme.tools.render/layout` for final string output.

- `mode` — `:m1clj` (call notation, default) or `:clj` (standard Clojure with reader sugar).
- `style` — layout policy map (nil = pass-through). Keyed by semantic slot names from `m1clj-lang.form-shape` (`:name`, `:params`, `:bindings`, etc.), not by form names. See `m1clj-lang.formatter.canon/style` for the canonical policy.
- `form-shape` — registry map `{head-symbol → decomposer-fn}`. When nil, no special-form decomposition runs and every call renders as a plain body sequence. Callers normally pass `m1clj-lang.form-shape/registry`; the lang's `lang-map` exposes its registry under `:form-shape`.

## m1clj-lang.formatter.flat

Flat (single-line) formatter. Composes printer + render at infinite width.

### format-form

```clojure
(m1clj-lang.formatter.flat/format-form form)
```

Format a single Clojure form as flat m1clj text (single-line).

```clojure
(format-form '(+ 1 2))
;=> "+(1 2)"

(format-form '(:balance account))
;=> ":balance(account)"

(format-form '(def x 42))
;=> "def(x 42)"
```

### format-forms

```clojure
(m1clj-lang.formatter.flat/format-forms forms)
```

Format a sequence of Clojure forms as flat m1clj text, separated by blank lines.

### format-clj

```clojure
(m1clj-lang.formatter.flat/format-clj forms)
```

Format Clojure forms as Clojure text with reader sugar (`'quote`, `@deref`, `#'var`).


## m1clj-lang.formatter.canon

Canonical (width-aware) formatter. Composes printer + render at target width. Used by `meme format` CLI.

### format-form

```clojure
(m1clj-lang.formatter.canon/format-form form)
(m1clj-lang.formatter.canon/format-form form opts)
```

Format a single Clojure form as canonical m1clj text. Width-aware — uses indented multi-line layout for forms that exceed the target width. Plain forms render structurally (no notation metadata); use `m1clj-lang.api/format-m1clj` (source-driven, AST-backed) for lossless round-trip including comments and sugar.

Options:
- `:width` — target line width (default: 80)
- `:form-shape` — form-shape registry (default: `m1clj-lang.form-shape/registry`). Override to add user-defined defining macros or to disable decomposition entirely (pass `nil` for plain-call layout). Wrap with `m1clj-lang.form-shape/with-structural-fallback` to enable structural inference for user macros that mirror `defn` (name + params vector) or `let` (leading bindings vector) shapes.
- `:style` — slot-keyed style map (default: `m1clj-lang.formatter.canon/style`). Override for project-level tweaks — e.g. a narrower `:head-line-slots` set, or a custom `:slot-renderers` map that replaces the printer defaults for `:bindings` or `:clause`. See [`m1clj-lang/CLAUDE.md`](../m1clj-lang/CLAUDE.md#form-shape) for the style map schema.

### format-forms

```clojure
(m1clj-lang.formatter.canon/format-forms forms)
(m1clj-lang.formatter.canon/format-forms forms opts)
```

Format a sequence of Clojure forms as canonical m1clj text, separated by blank lines. Plain forms render structurally; trailing comments are preserved when the input vec carries `:trailing-ws` metadata (e.g. as produced by the AST-aware bridge in `m1clj-lang.api/format-m1clj`).


## m1clj-lang.repl

### input-state

```clojure
(m1clj-lang.repl/input-state s)
(m1clj-lang.repl/input-state s opts)
```

Returns the parse state of an m1clj input string: `:complete` (parsed successfully), `:incomplete` (unclosed delimiter — keep reading), or `:invalid` (malformed, non-recoverable error). Used internally by the REPL for multi-line input handling; also useful for editor integration.

The optional `opts` map is forwarded to `stages/run` — useful for callers that need `::` keywords or custom parsers to be resolved during input validation.

```clojure
(input-state "+(1 2)")      ;=> :complete
(input-state "f(")          ;=> :incomplete
(input-state "(bare parens)") ;=> :invalid
```

### start

```clojure
(m1clj-lang.repl/start)
(m1clj-lang.repl/start opts)
```

Start the m1clj REPL: the host's `clojure.main/repl`, reading m1clj syntax. `*1`, `*2`, `*3` and `*e` are set; an `ns` or a `set!(*warn-on-reflection* true)` typed at the prompt holds for the session and ends with it; after an error the rest of the line is still read and evaluated, as in Clojure's REPL. A reader error is shown against the input with a caret; an evaluation error is printed by the host. Input that ends inside a form is reported before the session ends. Two things are the guest's own: an unfinished input gets a `  .. ` continuation prompt, and a line that reads to no form (`#_x`) gets a new prompt.

`m1clj-lang.repl/start` is JVM/Babashka only (`m1clj-lang.repl` is a `.clj`
namespace — there is no shipped ClojureScript REPL entry point). Options:
- `:read-line` — custom line reader function (default: `read-line`)
- `:eval` — custom eval function (default: the host REPL's own). Under Babashka, `*1` and `*e` are visible only to the default.
- `:resolve-keyword` — function to resolve `::` keywords at read time (default resolves aliases via the current namespace)
- `:prelude` — vector of forms to eval before the first prompt (e.g., guest language standard library)

`:resolve-symbol` is automatically injected (matching Clojure's syntax-quote resolution, inlined in `m1clj-lang.run`) unless explicitly provided.

```
$ bb meme repl
m1clj REPL. Type m1clj expressions, balanced input to eval. Ctrl-D to exit.
user=> +(1 2)
3
user=> map(inc [1 2 3])
(2 3 4)
```

The prompt shows the current namespace (e.g., `user=>`). `meme repl` starts in `user`.


## m1clj-lang.run

Run `.m1clj` files or m1clj source strings.

### run-string

```clojure
(m1clj-lang.run/run-string s)
(m1clj-lang.run/run-string s eval-fn)
(m1clj-lang.run/run-string s opts)
```

Read m1clj source string, eval each form, return the last result. A leading `#!` shebang line is trivia, so line numbers count it. The second argument can be an eval function (backward compatible) or an opts map.

It is `load-string` with a different reader, and reads what `load-string` reads: a reader conditional in the string is `Conditional read not allowed`, unless `:file` names a `.cljc`-hosted source or `:read-cond :allow` is passed. The source's `ns`, and its `set!` of `*warn-on-reflection*`, `*unchecked-math*` or `*data-readers*`, end with it; `*file*` is nil and a var defined from the string reports `NO_SOURCE_FILE`; `*read-eval*` is true. (Babashka's own `load-string` keeps the caller's `*file*` and `*read-eval*`, and so does this, there.) A `#?@` at the top level that selects a branch is an error, as under `load` — except under Babashka, which reads it as `#?` (the branch, as one form), and so does this, there. An error raised while reading carries `:file` in its ex-data: the `:file` option, nil for a string.

Options (when passing a map):
- `:eval` — eval function (default: `eval`; required on CLJS)
- `:resolve-keyword` — function to resolve `::` keywords at read time. Pass one to override the default; see below.
- `:prelude` — vector of forms to eval before user code (e.g., guest language standard library)
- `:file`, `:source-name` — the source's path and name, when the text came from a file. Bound to `*file*` and to the name stack frames show. `run-file`, the loader and the CLI pass them.

On JVM/Babashka, both `:resolve-symbol` and `:resolve-keyword` are automatically injected unless explicitly provided: `meme.tools.clj.run/default-resolve-symbol` matches Clojure's syntax-quote resolution, and `meme.tools.clj.run/default-resolve-keyword` matches its `LispReader` — `::name` against the live `*ns*`, `::alias/name` through `ns-aliases`, and an unregistered alias throws `Invalid token: ::alias/name`. Evaluation is incremental (one top-level form read, then evaluated, then the next), so a file's own `ns` is in effect for the `::` keywords below it.

```clojure
(run-string "def(x 42)\n+(x 1)")
;=> 43
```

**What a failed load throws.** On the JVM, what `load-string` throws: a `clojure.lang.Compiler$CompilerException` whose cause is the error.

| The failure | `:clojure.error/phase` | `:clojure.error/line`, `/column` | The cause |
|---|---|---|---|
| A form raised an error when it ran | `:execution` | where the form before it ended — whitespace skipped, a comment or a `#_` not | the error, untouched |
| The source could not be read | `:read-source` | where the reader says | the toolkit's error: `:line`, `:col` and `:file` in its `ex-data` |
| The compiler refused a form | the compiler's own (`:compile-syntax-check`, `:macro-syntax-check`, …) | the compiler's | the compiler's |

`:clojure.error/source` is `:file` when one was passed, and absent for a string. A load inside a load is not wrapped twice. The `:prelude` is the caller's code and is not wrapped. So an embedder gets at the program's error with `(ex-cause e)`, and `(-> e Throwable->map clojure.main/ex-triage clojure.main/ex-str)` words it as the Clojure REPL would — which is what `meme run` prints. Babashka's own loads do not wrap, and neither does this, there: the error arrives as it was raised.

### run-file

```clojure
(m1clj-lang.run/run-file path)
(m1clj-lang.run/run-file path eval-fn)
(m1clj-lang.run/run-file path opts)
```

Read and eval a `.m1clj` file, as `load-file` does: `*file*` is the file's absolute path, a var defined in it reports that path and its line, and a stack frame of its code names the file. Returns the last result. Uses `slurp` internally (JVM/Babashka only). Second argument follows the same convention as `run-string`.

By default runs the file as m1clj and installs `meme.loader` so `require`/`load-file` of `.m1clj` namespaces work from within. Optional opts:

- `:install-loader?` — default `true`. Pass `false` to skip installing the loader (for hosts that own their own `clojure.core/load` interception).
- `:resolve-lang-for-path` — `(fn [path opts] → run-fn-or-nil)` for extension-based lang dispatch. When non-nil return value handles the file; otherwise falls through to m1clj. The returned function is called with the source and opts holding `:file` and `:source-name`. (The CLI does not use this option: it resolves the lang itself and calls its `:run`.)

```clojure
;; Default — always runs as m1clj
(run-file "test/examples/tests/01_core_rules.m1clj")

;; With registry-driven dispatch (e.g. to run a sibling lang by extension)
(run-file "app.sibling"
          {:resolve-lang-for-path
           (fn [p _] (when-let [[_n l] (registry/resolve-by-extension p)]
                      (:run l)))})
```


## jolt-lang.api

The surface of Jolt (Clojure on Chez Scheme), as a tooling-only guest: registry key `:jolt`, extension `.jolt`, no `:run`. It reads Clojure plus Jolt's documented additions: digit separators, `#$"…"` interpolation, and the `#<char>` dispatch macros the caller declares. See `jolt-lang/CLAUDE.md`.

```clojure
(jolt-lang.api/jolt->forms s)       (jolt-lang.api/jolt->forms s opts)
(jolt-lang.api/jolt->ast s opts)
(jolt-lang.api/read-jolt s pos opts)
(jolt-lang.api/format-jolt s opts)
(jolt-lang.api/jolt->clj s opts)
```

- **`jolt->forms`.** Tooling forms keep what is Jolt's as written: `1_000` is a `CljRaw` of `1000` with its spelling, and `#$"a ~{x}"` is a tagged literal `$`. With `{:mode :eval}`, the forms Jolt's reader gives: `1000` and `(clojure.core/str "a " x)`. Forms in an interpolation carry no position, as on Jolt.
- **`:dispatch-macros`.** `{char tier}` for the reader macros a program registers beyond Jolt's `#$`. `:default` reads `#<char>` before a form, as a tag of that character. `:raw` is refused, since only its function knows where its text ends. A character Jolt does not open is refused.
- **`format-jolt`.** Lossless. A dispatch character is written against a form that begins with a delimiter (`#$"…"`), and with a space before anything else.
- **`jolt->clj`.** Clojure text, comments kept. `#$` is expanded, separators are taken out in the same notation (`0xFF_FF` becomes `0xFFFF`), and a declared macro is refused.
- **`read-jolt`.** One form from an offset, as `read-m1clj` reads one.

```clojure
(jolt->forms "(def n 1_000) #$\"n=~{n}\"" {:mode :eval})
;=> [(def n 1000) (clojure.core/str "n=" n)]
(jolt->clj "#$\"n=~{n}\"")   ;=> "(clojure.core/str \"n=\" n)"
```

## meme.tools.clj.stages

Explicit pipeline composition. Each stage is a `ctx → ctx` function operating on a shared context map with keys `:source`, `:opts`, `:cst`, `:forms`.

Each stage validates its required keys at entry against `stage-contracts` — miscomposed pipelines (e.g. calling `step-read` before `step-parse`) throw a clear `:m1clj/pipeline-error` with the missing key(s) and the actual ctx keys present, instead of surfacing a deep-inside NPE.

### stage-contracts

```clojure
meme.tools.clj.stages/stage-contracts
;=> {:step-parse                         {:requires #{:source} :requires-opts #{:grammar} :produces #{:cst}}
;    :step-read                          {:requires #{:cst}    :produces #{:forms}}
;    :step-evaluate-reader-conditionals  {:requires #{:forms}  :produces #{:forms}}
;    :step-expand-syntax-quotes          {:requires #{:forms}  :produces #{:forms}}}
```

Machine-readable pipeline contract.  Tools that compose custom stages can extend their own contracts in the same shape.

Pipelines:
- **Tooling** (`m1clj->forms`, `m1clj->clj`, `format-m1clj`): `step-parse → step-read`.
- **Eval** (`run-string`, `run-file`, REPL, loader): `step-parse → step-read`, with `:mode :eval` in `:opts`.

`step-evaluate-reader-conditionals` and `step-expand-syntax-quotes` are form-level compatibility functions, for callers that already hold tooling forms. Until 6.0 the eval pipeline was those two passes over tooling forms; a pass over forms cannot see metadata, so a reader conditional written in metadata reached `eval` as a record.

### step-parse

```clojure
(meme.tools.clj.stages/step-parse ctx)
```

Parse source string into a lossless CST via the unified Pratt parser. Scanning (character dispatch, trivia) and parsing (structure) are handled in a single pass. Requires `:grammar` in `:opts` — no implicit default; each lang passes its own grammar (e.g. `m1clj-lang.grammar/grammar`). Reads `:source`, assocs `:cst`.

### step-read

```clojure
(meme.tools.clj.stages/step-read ctx)
```

Lower CST to Clojure forms. Reads `:cst`, `:opts`, assocs `:forms`. `:read-cond` in `:opts` throws `:m1clj/deprecated-opt` unless it is `:allow` with `:mode :eval`.

Opts (via `:opts`):
- `:mode` — `:tooling` (default): reader conditionals are preserved as reader-conditional records (native `clojure.lang.ReaderConditional` on JVM/Babashka, a `CljReaderConditional` polyfill on ClojureScript), syntax-quotes as records, notations in `CljRaw`. `:eval`: the forms `eval` takes — branch selected, `#?@` spliced, syntax-quotes expanded, plain values, `{:line :column}` on lists.
- `:read-cond` — with `:mode :eval`, `:allow` reads reader conditionals; without it a `#?` or `#?@` anywhere in the source — in a discard, under a quote — is the error `Conditional read not allowed`. This is `clojure.core/read`'s option and its default. `run-file`, `load-file` and `require` pass it for a source whose host extension is `.cljc` (`.m1cljc`, `.m2cljc`, `.cljc`), which is when `Compiler.load` does; the REPL always does; `run-string` does when its `:file` or `:source-name` names such a source, or when the caller passes `:read-cond :allow` itself.
- `:features` — with `:mode :eval`, a set of feature keywords. Default: the host's (`#{:bb :clj}` on Babashka). The retired single `:platform` keyword is read when `:features` is absent.
- `:resolve-keyword`, `:resolve-symbol` — as for `m1clj->forms`.

Selection follows `clojure.core/read` with `:read-cond :allow`: features are checked in the order written until one matches, `:default` is a feature, `:else` and `:none` are reserved, a feature must be a keyword, and a branch that is not selected is validated without resolving its tags. Two refusals are the toolkit's own: a `#?@` at the top level splices (Clojure refuses it), and a conditional that yields no form where exactly one is required — the operand of `'`, `` ` ``, `~`, `@`, `^`, `#'`, `#_` — is an error (Clojure takes the next form in its place).

### step-evaluate-reader-conditionals

```clojure
(meme.tools.clj.stages/step-evaluate-reader-conditionals ctx)
```

*Compatibility.* Evaluate `#?` / `#?@` records in tooling `:forms` a caller already holds. To read source for evaluation, use `step-read` with `:mode :eval`. `#?` is replaced by the matched branch (or removed if no branch matches); `#?@` splices its matched sequence into the containing collection. Recurses into syntax-quote / unquote / unquote-splicing interiors. Branch selection is the reader's own rule.

A pass over forms cannot do everything the reader does: it does not reach a conditional written in **metadata**; and a conditional that yields no form is dropped where it stands, rather than shifting an enclosing conditional's pairing. A tag inside a conditional is a tagged literal in tooling forms, as `:read-cond :preserve` keeps it; the branch selected here has its tags read, as `:read-cond :allow` reads them.

Opts (via `:opts`):
- `:features` — a set of feature keywords. Default: the host's.
- `:platform` — one keyword, read when `:features` is absent. Retired name.

### step-expand-syntax-quotes

```clojure
(meme.tools.clj.stages/step-expand-syntax-quotes ctx)
```

*Compatibility.* Expand syntax-quote records (`CljSyntaxQuote`) in tooling forms into plain Clojure forms (`seq`/`concat`/`list`). Also unwraps `CljRaw` values. Source read with `:mode :eval` is already expanded. A reader conditional still inside a syntax-quote is quoted whole, branches and all; evaluate conditionals first, or read with `:mode :eval`.

### expand-syntax-quotes (convenience wrapper)

```clojure
(meme.tools.clj.stages/expand-syntax-quotes forms opts)
```

Plain-forms convenience wrapper around `step-expand-syntax-quotes` that doesn't require building a ctx map. Takes a vector of forms plus an opts map, returns the expanded forms. Use this when you already have a tooling forms vector in hand; to get eval-ready forms from source, pass `{:mode :eval}` to the reader instead.

### strip-shebang

```clojure
(meme.tools.clj.stages/strip-shebang source)
```

Remove a leading `#!` line from a string. The reader never calls it: a shebang is trivia, and `#!` anywhere starts a line comment, as in Clojure. A writer dropping the interpreter line from its output uses it — `meme`'s converters do, since a new extension makes the line wrong. Handles both `\n` and `\r\n` line endings. Returns the string unchanged if it does not start with `#!`.

### strip-bom

```clojure
(meme.tools.clj.stages/strip-bom source)
```

Remove a single leading UTF-8 BOM (`﻿`) from a string. The reader never calls it: a BOM at the start of the source is trivia. A writer dropping it from its output uses it, before `strip-shebang`. Returns the string unchanged when no BOM is present.

### run

```clojure
(meme.tools.clj.stages/run source opts)
```

Run the pipeline: `step-parse → step-read`. `opts` must include `:grammar` (each lang supplies its own; e.g. `m1clj-lang.grammar/grammar`). Returns the complete context map. By default the forms are tooling forms and hold records (`CljSyntaxQuote`, `CljRaw`, reader conditionals). Pass `:mode :eval` in `opts` for eval-ready forms.


## meme.cli

Unified CLI for the toolkit. JVM/Babashka only.

### Commands

| Command | Description |
|---------|-------------|
| `meme run [--lang name] <file> [args...]` | Run a guest file as the host runs a `.clj` file: it starts in `user`, `*file*` is the file, and everything after the file's path is the program's — `*command-line-args*`, verbatim (nil when there is none). `--lang` goes before the file; any other option there is an error. |
| `meme repl [--lang name]` | Start the REPL, in `user` |
| `meme to-clj <file\|dir>` | Convert `.m1clj` files to `.clj` (in-place). Alias: `from-meme`. |
| `meme to-m1clj <file\|dir>` | Convert `.clj`/`.cljc`/`.cljs` files to `.m1clj`. Alias: `from-clj`. |
| `meme to-m2clj <file\|dir>` | Convert `.clj`/`.cljc`/`.cljs` files to `.m2clj` (m2clj guest; bare-paren list syntax). |
| `meme format <file\|dir\|->` | Format `.m1clj` files via canonical formatter (in-place by default, `--stdout` to print, `--check` for CI). `meme format -` reads stdin and writes stdout, in `--lang`'s guest or m1clj; with `--check` it writes no formatted text: it prints `would reformat: <stdin>` and exits 1 when stdin is not canonical. `--check` writes no formatted text, on files as on stdin: with it, `--stdout` changes nothing |
| `meme transpile <dir\|file...>` | Transpile guest files to Clojure in a separate output directory (`--out target/m1clj` by default). Each file gets the host extension its lang map names: `.m1clj` → `.clj`, `.m1cljc` → `.cljc`, `.m1cljs` → `.cljs`. A directory input keeps its relative paths; a file input lands on the path of the namespace it declares. A file that holds a reader conditional and would become anything but a `.cljc` is refused, with the name to give it: Clojure would not load the output. Add the output dir to `:paths` in deps.edn for standard `require` without runtime patching. Alias: `compile`. |
| `meme build <dir\|file...>` | Transpile then AOT-compile to JVM bytecode. Staging in `target/m1clj` (implementation detail), output `.class` files to `--out target/classes`. Spawns `clojure` with the staging dir on the classpath and runs `clojure.core/compile` per namespace. Stops at bytecode; use your own tools.build for JAR packaging. See `doc/language-reference.md` for `build.clj`-integrated recipes. |
| `meme inspect [--lang]` | Show lang info and supported commands |
| `meme version` | Print version |

All file commands accept directories (processed recursively) and multiple paths. A file named on the command line is read by the lang its extension names; with `--lang`, or for `to-m1clj`/`to-m2clj`, whose source is Clojure, that lang must read it, and a named file no lang reads is an error. A directory is walked for the files of one lang: `--lang`'s, else the default's. A directory walk does not follow a symbolic link, to a file or a directory: it names on stderr each link that could have held input whose target the run does not otherwise read, and a link named on the command line is taken as given. A directory that cannot be listed is reported and fails the run. `to-clj`, `to-m1clj`, `to-m2clj`, and `format` accept `--stdout` to print to stdout instead of writing files. A file whose output equals what is already on disk is not written, and is reported as unchanged. A converter does not write over its input: a named file already in the language it converts to, such as a `.clj` file under `to-clj`, is an error naming it, unless `--stdout` or `--check` is given. Input is read as strict UTF-8: a file that is not UTF-8 is an error naming it, and is left as it is. The converters lay their output out as canon does, at `--width` (default 80); `--style flat` writes each top-level form on one line instead. `to-clj` and `to-m1clj` also accept the `from-meme` and `from-clj` aliases respectively. Use `--lang` to select a lang backend (default: m1clj).

`--lang` also takes the path of a lang's EDN file (`--lang lang/mine.edn`). **Loading one runs code**: each symbol in it is loaded with `requiring-resolve`, and a string `:run` is a prelude that runs before the program. Use only an EDN file you trust, as you would a `.clj` file. A relative path in it is resolved against the EDN file's directory, not the working directory.

Entry point: `-main` dispatches via `babashka.cli`. For Clojure JVM, use `-X:meme` (e.g., `clojure -X:meme run :file '"hello.m1clj"'`), with an alias that adds meme-clj and sets `:ns-default meme.cli`:

```clojure
:aliases {:meme {:extra-deps {io.github.xpojure-lang/meme-clj {:git/sha "…"}}
                 :ns-default meme.cli}}
```

Not `-T`: tool mode runs with the tool's classpath alone, without the project's `:paths` and `:deps`, so a program that requires the project's own namespaces fails there. `build` takes its classpath from the project (`clojure -Spath` in the working directory), so it works under `-X`, `-T` and `bb meme`. Each `bb meme` command has a function of the same name in `meme.cli` (`run`, `repl`, `to-clj`, `to-m1clj`, `to-m2clj`, `format`, `transpile`, `build`, `inspect`, `version`); the aliases `compile`, `from-meme` and `from-clj` are `bb meme`'s only. Options are EDN: `:file '"src"'`, `:width 60`, `:stdout true`. A command takes the options `bb meme` gives it, and no others: `clojure -X:meme to-clj … :check true` is refused, as `bb meme to-clj --check` is. An unquoted word is taken for a string (`:lang m2clj`), and `:file` takes a vector of inputs (`:file '["a.m1clj" "src"]'`). A failure prints its message and exits with the command's code, as `bb meme` does. Called from your own code, these functions throw where the command would exit: the exit is the `-X` route's alone.


## meme.tools.clj.resolve

Native value resolution. Converts raw token text to Clojure values — no `read-string` delegation. Consistent error wrapping and location info.

### Resolver functions

All resolvers take the raw token text and a `loc` map (`{:line N :col M}`) for error reporting:

```clojure
(meme.tools.clj.resolve/resolve-number raw loc)        ;; "42" → 42
(meme.tools.clj.resolve/resolve-string raw loc)        ;; "\"hi\"" → "hi"
(meme.tools.clj.resolve/resolve-char raw loc)          ;; "\\newline" → \newline
(meme.tools.clj.resolve/resolve-regex raw loc)         ;; "#\"\\d+\"" → #"\d+"
(meme.tools.clj.resolve/symbol-token raw loc)          ;; "a/b/3" → ["a/b" "3"], as `matchSymbol` reads a symbol or a tag
```

### resolve-auto-keyword

```clojure
(meme.tools.clj.resolve/resolve-auto-keyword raw loc resolve-fn)
```

Resolve an auto-resolve keyword (`::foo`). If `resolve-fn` is provided, resolves at read time. Otherwise, defers to eval time via `(read-string "::foo")`.

A `resolve-fn` that throws an `ex-info` whose `ex-data` carries `:type :m1clj/resolver-error` is treated as a reader diagnostic: its message is re-thrown verbatim with `:line`/`:col` appended and its `ex-data` carried through, rather than being wrapped in a `Failed to resolve keyword …` sentence. Any other exception gets the wrapping sentence.

### resolve-tagged-literal

```clojure
(meme.tools.clj.resolve/resolve-tagged-literal tag data loc)
```

Resolve a tagged literal, mirroring `clojure.core/read-string`.

A tag whose **name contains a dot** and has no namespace is a record literal, and never reaches the data readers — the same routing Clojure's `TaggedReader` uses, so `#foo.bar/baz 1` (name `baz`, no dot) goes to the data readers while `#my.ns.Rec{…}` constructs. The tag is the record's **class name**, as `pr-str` writes it: `#my_app.core.Rec{…}` for a record in `my-app.core`. On the JVM the class is found and built as Clojure's reader builds it — its `create` for a map, its constructor for a vector — and a missing key is `nil`. Read with `:mode :eval` this is Clojure's reader in full: any class with a constructor of that arity, `*read-eval*` required, the host's error when it refuses. As tooling forms only a record's class is built, only from a map or a vector of one argument a field, and nothing throws: **where Clojure raises `ClassNotFoundException` for an unknown class, this falls back to a `TaggedLiteral`** — a deliberate divergence, recorded in `doc/design-decisions.md`. Under Babashka, whose records are not classes, the factory var is looked up instead. ClojureScript has no runtime resolution, so a record literal stays a `TaggedLiteral` there.

For every other tag: on JVM/Babashka, if the tag has a registered data-reader (via `*data-readers*` or `default-data-readers` — which covers `#inst` → `java.util.Date` and `#uuid` → `java.util.UUID`), it is applied and the resolved value returned; otherwise a `TaggedLiteral` is produced via `clojure.core/tagged-literal`. On ClojureScript, `#inst` resolves to `js/Date` and `#uuid` to `cljs.core/UUID`, read by the parsers `cljs.reader` has in its tag table for them — a timestamp with no offset is UTC, as in Clojure, and every field is validated (by `cljs.reader`'s rules: a year below 100 is taken as 19xx there, where the JVM reads the year as written); `cljs.core` carries no `*data-readers*` analogue, so user-registered CLJS tags are not consulted, and unknown tags fall back to a `TaggedLiteral`. A malformed value (e.g. an invalid `#inst` string) or a data-reader that throws raises an error.


## Error Handling

The toolkit reader fails fast on invalid input. Parse errors are thrown as `ex-info` exceptions with `:line` and `:col` data when available.

Common errors:

| Error message | Cause |
|---------------|-------|
| `Expected :close-paren but got EOF` | Unclosed `(` |
| `Unquote (~) outside syntax-quote` | `~` only valid inside `` ` `` |

```clojure
(try
  (m1clj-lang.api/m1clj->forms "foo(")
  (catch Exception e
    (ex-data e)))
;=> {:line 1, :col 4}
```

Error recovery is not supported — the reader stops at the first error. This is documented as future work in the PRD.

## meme.loader

Namespace loader for `.m1clj` files. Intercepts `clojure.core/load` and `clojure.core/load-file` to handle `.m1clj` files transparently. JVM/Babashka only.

### install! / uninstall!

```clojure
(meme.loader/install!)    ;; => :installed
(meme.loader/uninstall!)  ;; => :uninstalled
```

`install!` is idempotent — safe to call multiple times and safe to call concurrently from multiple threads. Each call checks that a call through `clojure.core/load` still reaches the loader, and puts it back if something (`with-redefs`, a patcher restoring an earlier value) took it out.

`uninstall!` restores `clojure.core/load` and `load-file` only while the loader's function is still what they hold. If something patched `load` after `install!`, that patch is left in place and the loader passes calls through until the next `install!`.

`uninstall!` throws `ex-info` with `{:reason :active-load, :in-flight N}` if any thread — including the calling thread — is currently inside a lang-load when uninstall is requested. This prevents tearing down the `clojure.core/load`/`load-file` overrides while another thread is still dispatching through them. `install!` and `uninstall!` serialize on a shared monitor, so concurrent calls are safe.

### What gets intercepted

| Function | Effect | JVM | Babashka |
|----------|--------|-----|----------|
| `require` | `(require 'my.ns)` searches for `my/ns.m1clj` on the classpath | Yes | No (SCI bypasses `clojure.core/load`) |
| `load-file` | `(load-file "path/to/file.m1clj")` runs through the toolkit pipeline | Yes | Yes |

**Automatic installation:** `m1clj-lang.run/run-string`, `run-file`, and `m1clj-lang.repl/start` install the loader by default. The CLI (`bb meme run`, `bb meme repl`) goes through these, so the loader is up before any user code runs. Opt out with `:install-loader? false` (e.g. when embedding the toolkit in a host that owns its own `clojure.core/load` interception).

**Precedence:** the search goes host extension by host extension, in Clojure's own order — `.clj`, then `.cljc` — and within one host extension a guest source beats the native one. So `my/ns.m1clj` beats `my/ns.clj`, a native `my/ns.clj` beats `my/ns.m1cljc` (as `.clj` beats `.cljc` in Clojure), and a `.m1cljs` source — hosted by `.cljs` — is never loaded on the JVM. Each guest extension's host extension comes from its lang map's `:host-extensions`.

**The load context.** A guest source is loaded inside the thread bindings `Compiler.load` pushes (`meme.tools.run/with-load-context`): its `ns` and its `set!` of a compiler var end with it, and `*file*` is the classpath-relative name under `require` and the absolute path under `load-file`, as for a `.clj` file. A lang's `:run` receives `{:file … :source-name …}` as its opts.

**Compiled classes.** When a `<ns>__init.class` newer than the guest source is on the classpath, the class is loaded and the source is not read — `RT.load`'s rule.

**Babashka limitation:** Babashka's SCI interpreter does not dispatch `require` through `clojure.core/load`, so `require` of `.m1clj` namespaces is JVM-only. `load-file` works on both platforms. For Babashka projects that need `require`, use `meme transpile` to precompile `.m1clj` to `.clj`.

## meme.tools.clj.errors

Error infrastructure used by the scanner, reader, and resolver. Portable (.cljc).

### source-context

```clojure
(meme.tools.clj.errors/source-context source line)
```

Extract the source line at a 1-indexed line number from `source` (a string). Returns the line text, or `nil` if out of range.

### meme-error

```clojure
(meme.tools.clj.errors/meme-error message opts)
```

Throw `ex-info` with a consistent error structure. `opts` is a map with:
- `:line`, `:col` — source location (appended to message as `(line N, col M)`)
- `:cause` — optional upstream exception
- `:incomplete` — when `true`, signals the REPL that more input may complete the form

All scanner, reader, and resolver errors go through this function.

### format-error

```clojure
(meme.tools.clj.errors/format-error exception source)
```

Format an exception for display. Produces a multi-line string with:
1. The error message (prefixed with `"Error: "`)
2. The source line at the error location (with line-number gutter)
3. A caret (`^`) or span underline (`~~~`) pointing at the column(s) — uses `^` for single-column errors, `~` for multi-column spans when `:end-col` is present in ex-data
4. Secondary source locations with labels (when `:secondary` is present in ex-data — a sequence of `{:line :col :label}` maps)
5. A hint line (when `:hint` is present in ex-data)

If `source` is `nil`/blank or the exception lacks `:line`/`:col`, only the prefixed message is returned.


## meme.registry — Lang registration

The registry is generic infrastructure: it imports no concrete langs.  Each lang's api namespace calls `register-builtin!` at its own load time; the CLI (or any host application) triggers this by explicitly requiring the langs it ships with.  User langs use `register!`, which goes through EDN resolution and guards against overriding built-ins.

### register-builtin!

```clojure
(meme.registry/register-builtin! lang-name lang-map)
```

Register a built-in lang with a pre-resolved `lang-map`.  Called at ns-load time from each lang's own api namespace — the registry itself imports no langs to avoid a circular dependency:

```clojure
;; src/my_lang/api.cljc
(def lang-map
  {:extension ".mylang"
   :to-clj    to-clj
   #?@(:clj [:run  run-string
             :repl start])})

#?(:clj (registry/register-builtin! :my-lang lang-map))
```

Then the host app (e.g. `meme.cli`) explicitly `(:require [my-lang.api])` — the require side-effects the registration.  The lang is then available via `registry/resolve-lang` and `registry/resolve-by-extension`.

An extension another lang already holds is refused with an `ex-info` naming both langs, as `register!` refuses one, so loading an api namespace whose extension a user lang took first throws. Registering the same lang again under its own name is not a collision.

Tags the lang with `:builtin? true` metadata so `register!` can refuse user attempts to shadow it.

### register!

```clojure
(meme.registry/register! lang-name config)
```

Register a user lang. `lang-name` is a keyword. `config` is an EDN-style map — the same format as `.edn` lang files. Symbols are resolved via `requiring-resolve`, strings and keywords follow the same rules as `load-edn`, except that a relative path is taken as given: there is no EDN file to resolve it against. Pre-resolved functions are also accepted. Thread-safe — extension conflict checks are atomic.

Both `:extension` (string) and `:extensions` (vector) are accepted. Both are normalized to a single `:extensions` vector. The `:extension` key is removed after normalization.

`:host-extensions` maps an extension to the host extension it compiles to; an extension not listed compiles to `.clj`. Keys and values are dot-prefixed like `:extensions`. Transpile and `to-clj` output paths (`host-path`), `to-<guest>` output paths (`guest-path`) and the loader's search order all derive from it.

```clojure
;; Single extension — prelude file path
(registry/register! :my-lang {:extension ".ml"
                              :run "path/to/prelude.m1clj"})

;; Multiple extensions — pre-resolved run fn
(registry/register! :my-lang {:extensions [".ml" ".mlx"]
                              :run 'my-lang.run/run-string})

;; Mixed — both forms merged
(registry/register! :hybrid {:extension ".hyb"
                             :extensions [".hybx"]
                             :run 'my-lang.run/run-string})
;; Normalizes to :extensions [".hyb" ".hybx"]
```

### register-string-handler!

```clojure
(meme.registry/register-string-handler! command handler)
```

Install a handler for resolving string values in the given command slot. `handler` is `(fn [string-value] → command-fn)` and is called once per `register!`/`load-edn` for each string value in that slot.

The registry itself is lang-agnostic: it does not know how to interpret a string path. Each M-expression guest installs a `:run` handler at load time (the first to load wins), which treats the string as the path of a prelude. The prelude, and the source run after it, are read by the lang the prelude's extension names: a `.m2clj` prelude is m2clj whichever guest loaded first. A prelude whose extension no lang with a `:run` claims is refused, naming it and the extensions a prelude may have. That includes a prelude in the extension of the lang it defines: the lang is registered after its prelude is resolved, so a prelude is written in a lang that already exists. The handler, in outline:

```clojure
;; m1clj-lang.api (JVM only)
(registry/register-string-handler! :run
  (fn [prelude-path]
    (fn [source opts]
      (run/run-string (slurp prelude-path) (dissoc opts :prelude :lang))
      (run/run-string source opts))))
```

A sibling lang with different string conventions can install its own handler — but registration is **first-wins**: subsequent calls for the same command are no-ops. Whichever lang's api ns loads first owns the convention. Today all bundled Clojure-surface langs install structurally identical `:run` handlers (slurp prelude, run before user source), so the choice is benign. Once a lang needs a genuinely divergent string convention, scope handlers per-lang here. Without a handler, string values for that command throw with a clear error.

### resolve-by-extension

```clojure
(meme.registry/resolve-by-extension path)
```

Given a file path, find the lang whose `:extensions` (plural, normalized) include a match for the file's suffix. Returns `[lang-name lang-map]` or `nil`. Covers both built-in and user-registered langs. Built-in coverage: `.m1clj` / `.m1cljc` / `.m1cljj` / `.m1cljs` (plus soft-deprecated `.meme*` variants), `.m2clj` / `.m2cljc` / `.m2cljj` / `.m2cljs`, and `.clj` / `.cljc`.

### host-extension, host-path, guest-path

```clojure
(meme.registry/host-extension lang-map ext)   ;=> ".cljc" for ".m1cljc"
(meme.registry/host-path lang-map path)       ;=> "app/port.cljc" for "app/port.m1cljc"
(meme.registry/guest-path lang-map path)      ;=> "app/port.m1cljc" for "app/port.cljc"
```

The extension table, read three ways. `host-extension` is the host extension one of a lang's extensions compiles to — its `:host-extensions` entry, else `.clj`. `host-path` replaces a path's guest extension with that host extension, for a given lang; `nil` when the lang claims none of the path's extensions. It takes the lang rather than resolving one by extension because the lang is whichever one the caller resolved — a `--lang path.edn` lang is never registered. `guest-path` goes the other way for a given lang: the lang's first extension whose host extension matches the path's, or the lang's primary extension when none does.

### registered-langs

```clojure
(meme.registry/registered-langs)
```

List all registered **user** lang names (keywords). Excludes built-ins (`:m1clj`, `:m2clj`, `:clj`).

### available-langs

```clojure
(meme.registry/available-langs)
```

List all registered lang names (keywords) — built-ins and user-registered combined. Useful for CLI enumeration or diagnostics.

