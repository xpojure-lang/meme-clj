# m1clj Language Reference

Complete syntax reference for writing `.m1clj` code.

> **Naming.** "m1clj" is the language; "meme-clj" is the toolkit it
> runs on. The CLI binary is `meme`. See the Glossary section in `CLAUDE.md`.


## The Rule

Parentheses **immediately** after any form create a call.
The preceding element becomes the head of a Clojure list.

```
f(x y)     →  (f x y)
+(1 2 3)   →  (+ 1 2 3)
```

**Adjacency required**: `foo(x)` is a call — the head is outside the parens. `foo (x)` is NOT a call — the space makes them separate forms.

The rule is purely syntactic — any value can be a head:
- Symbols: `f(x)` → `(f x)`
- Keywords: `:active(m)` → `(:active m)`
- Vectors: `[x](body)` → `([x] body)` (multi-arity clauses)
- Maps/sets: `{:a 1}(:a)` → `({:a 1} :a)`
- Literals: `nil(1 2)` → `(nil 1 2)`, `true(:a)` → `(true :a)`

### Adjacency required

The head of a list is written outside the parens, directly adjacent to `(`. Whitespace prevents call formation:

```
foo(x)    ;; call: (foo x)
foo ()    ;; NOT a call — symbol foo, then empty list ()
```

This makes `()` (the empty list) unambiguous in all positions:

```
{:value ()}    ;; map with two entries: :value and ()
[x ()]         ;; vector with two elements: x and ()
```

## Binding

### def

```
def(x 42)
def(state atom({:count 0}))
```

### let

```
let([x 1, y +(x 1)] 
  *(x y)
)
```

Produces: `(let [x 1 y (+ x 1)] (* x y))`

Destructuring works:

```
let(
  [{:keys [id name]} person] 
  
  println(id name)
)
```


## Functions

### defn

Single arity:

```
defn(greet [name] 
  println(str("Hello " name))
)
```

Multiple body forms:

```
defn(greet [name] 
  println(str("Hello " name)) 
  name
)
```

With docstring:

```
defn(greet 
  "Greets a person" 
  [name] 
  
  println(str("Hello " name))
)
```

Multi-arity:

```
defn(greet
  [name](
    greet(name "!")
  )
  [name punct](
    println(str("Hello " name punct))
  )
)
```

### fn

```
fn([x] 
  +(x 1)
)

fn([x y] 
  *(x y)
)

fn([acc item] 
  assoc(acc :id(item) :balance(item))
)
```

Multi-arity anonymous function (vector-as-head for each clause):

```
fn(
  [x](
    +(x 1)
  )
  [x y](
    +(x y)
  )
)
```

### defn- (private)

```
defn-(helper [x] +(x 1))
```

### defmacro

Macros work in `.m1clj` files. Syntax-quote (`` ` ``) is parsed natively —
m1clj call syntax applies inside backtick. `~` (unquote) and `~@` (unquote-splicing)
work as prefix operators.

```
defmacro(my-log [tag expr] list('println tag expr))

defmacro(unless [test & body] 
  `if(~test nil do(~@body))
)
```


## Control Flow

### if

```
if(>(x 0) "positive" "negative")
if(>(x 0) "positive")
```

### when

```
when(>(x 0) println("positive"))
when(>(x 0) println("positive") do-something(x))
```

### cond

```
cond(
  >(x 0)   "positive"
  ==(x 0)  "zero"
  :else    "negative")
```

### case

```
case(x
  1 "one"
  2 "two"
  "default"
)
```

### loop/recur

```
loop([i 0, acc []]
  if(>=(i 10)
    acc
    recur(inc(i) conj(acc i))
  )
)
```

### for

```
for([x xs, y ys, :when >(x y)] 
  [x y]
)
```

Produces: `(for [x xs y ys :when (> x y)] [x y])`

Modifiers `:when`, `:while`, and `:let` are passed through:

```
for([ x xs, 
      :let [y *(x 10)], 
      :while <(y 100)] 
y)
```

### doseq

Same binding syntax as `for`, but for side effects:

```
doseq([x items, :when active?(x)] 
  println(x)
)
```


## Error Handling

```
try(
  dangerous-operation()
  
  catch(Exception e log/error("Failed:" e) default-value)
  
  finally(cleanup())
)
```

`catch` and `finally` are regular calls inside `try`'s arguments.


## Threading

Threading macros are just calls:

```
->(account update(:balance *(1.05)) assoc(:status :processed))

->>(accounts filter(:active) map(:balance) reduce(+))
```

Multi-line:

```
->>(accounts
  filter(:active)
  map(fn([a] update(a :balance *(:balance(a) 1.05))))
  remove(
    fn([a] neg?(:balance(a)))
  )
  reduce(+ 0)
)
```


## Namespace

```
ns(my.accounts
  :require(
    [clojure.string :as str]
    [clojure.set :as set]
    [my.db :refer [query connect]])
  :import(
    [java.util Date UUID]))
```


## Java Interop

```
.toUpperCase("hello")           ;; method call
Math/abs(-1)                    ;; static method
java.util.Date.()               ;; constructor
.-x(point)                      ;; field access
```


## Concurrency

```
def(state atom({:count 0}))
swap!(state update(:count inc))
@state
```


## Protocols and Records

```
defprotocol(Drawable 
  draw([this canvas]) 
  bounds([this])
)

defrecord(Circle [center radius])

defrecord(Circle [center radius]
  Drawable
  draw([this canvas] 
    draw-circle(canvas this)
  )
  bounds([this] 
    get-bounds(this)
  )
)
```

## Types

```
deftype(Point [x y])

deftype(Point [x y]
  Drawable
  draw([this canvas] 
    render(canvas .-x(this) .-y(this))
  )
)
```

## Reify

```
reify(Object toString([this] "hello"))
```

## Multimethods

```
defmulti(area :shape)

defmethod(area :circle [{:keys [radius]}] *(Math/PI radius radius))
```


## Unchanged from Clojure

All of these work exactly as in Clojure:

- Data literals: `[1 2 3]`, `{:a 1}`, `#{1 2 3}`, `:keyword`, `"string"`
- Reader macros: `@deref`, `^metadata`, `#'var`, `#_discard`, `'quote`
- `#_` is transparent to a prefix reader macro: `'#_a b` is `(quote b)`, `@#_a b` is `(deref b)`, and `^:m #_a b` puts the metadata on `b` — a discard is not a value, so the prefix binds past it, exactly as in Clojure. It takes no place anywhere else either: `{#_#_ :k v :a 1}` is `{:a 1}`, `#_#_ a b` discards both, and `(#_a)` is the empty list. The discarded form is read, so an error in it is an error, and its text is written back where it was written
- Anonymous functions: `#(inc(%))` → `(fn* [%1] (inc %1))`, `#(rand())` → `(fn* [] (rand))`. Body must be a single expression. Uses m1clj syntax inside.
- Regex: `#"pattern"`
- Character literals: `\a`, `\newline`, `\space`
- Tagged literals: `#inst`, `#uuid`, and user tags via `*data-readers*`
- Record literals: `#my.ns.Rec{:a 1}` and `#my.ns.Rec[1 2]` read back as record instances. The tag is the class name, as `pr-str` writes it — `#my_app.core.Rec{…}` for a record defined in `my-app.core`. A tag counts as a record tag when its name contains a dot and it has no namespace — the same rule Clojure uses, so `#foo.bar/baz` is an ordinary tag. An unknown record class falls back to a tagged literal rather than throwing. JVM/Babashka only; ClojureScript has no runtime var resolution, so the literal stays a tagged literal there
- Auto-resolve keywords: `::foo` — resolved at read time against the live namespace on every eval path (file runner and REPL alike), exactly as Clojure's reader does, so `::foo` in a file is the file's keyword regardless of who calls into it. An unregistered alias (`::nosuch/kw`) throws `Invalid token`, and `#::nosuch{...}` throws `Unknown auto-resolved namespace alias`, matching `clojure.core`. When using `m1clj->forms` directly without `:resolve-keyword` there is no namespace to resolve against, so resolution is deferred to eval time via `(read-string "::foo")`. On CLJS the same deferral applies
- Reader conditionals: `#?(:clj x :cljs y)` and splicing `#?@(:clj [x y] :cljs [z])` — parsed natively. Tooling paths (`m1clj->forms`, `m1clj->clj`, `format-m1clj-forms`) preserve them as opaque `CljReaderConditional` records so `.cljc` sources roundtrip losslessly. **Where they are read is Clojure's rule:** in a source that stands for a `.cljc` — `.m1cljc`, `.m2cljc`, `.cljc` — and at the REPL. In a `.m1clj`, which stands for a `.clj`, a reader conditional is `Conditional read not allowed`, as it is in the `.clj`; so it is in a string given to `run-string`, as under `load-string`. Rename the file `.m1cljc`. Eval paths (`run-file`, REPL, `require`) then select the branch for the host's features as they read, by Clojure's rule: features are tried in the order written, `:default` counts as one, and Babashka's are `:bb` and `:clj`. A conditional that yields no form cannot be the operand of a prefix (`'#?(:cljs x)` is an error on the JVM, where Clojure would quote the next form instead). m1clj call syntax applies inside: `#?(:clj println("jvm") :cljs js/console.log("browser"))`
- Namespaced maps: `#:ns{}`
- Destructuring in all binding positions
- Commas are whitespace
- Line comments: `; comment`
- Quote: `'x` quotes the next m1clj form. `'f(x y)` produces `(quote (f x y))`. `'()` is `(quote ())`. `'nil(1 2)` produces `(quote (nil 1 2))`. Note: `'(1 2)` is an error — bare parentheses need a head


## What's Different from Clojure

| Clojure | m1clj | Notes |
|---------|-----|-------|
| `(f x y)` | `f(x y)` | Parens follow the callable |
| `'(f x)` | `'f(x)` | Quote applies to the next m1clj form |


## Design Boundaries

- **Quote applies to the next m1clj form.** `'f(x)` produces `(quote (f x))`.
  `'foo`, `'42`, `':kw`, `'()` all work. Any value can be a head inside quote:
  `'nil(1 2)` produces `(quote (nil 1 2))`. Bare parentheses without a head
  remain an error: `'(1 2)` fails — write `'list(1 2)` or `list(1 2)` instead.

- **A prefix notation cannot name a call head.** The rule above is the
  reader's, and it is unchanged: `@f(x)` *is* `@(f x)`. What follows from it
  is a rule for the printer. To write a call whose head is `@f`, the head
  must be spelled as a call of its own — `clojure.core/deref(f)(x)` — and
  that is what `bb meme to-m1clj` emits. The same holds for `'f` →
  `quote(f)`, `#'f` → `var(f)`, `~f` → `clojure.core/unquote(f)` and `~@f` →
  `clojure.core/unquote-splicing(f)`.

  Three notations have no such spelling — a syntax-quoted head (`` `f ``), a
  tagged-literal head (`#inst "2020" f`), and a metadata-carrying head
  (`^String f`). Converting Clojure that contains one reports the file and
  line and refuses, rather than emitting text that means something else. The
  fix is in the source: move the notation off the head. No converter flag
  changes it — `--style clj` is an option of `meme format`, which emits
  Clojure and so never hits the rule. Heads that delimit themselves —
  `#()`, `#{}`, `#:ns{}`, `#?()`, `#""`, `[]`, `{}`, a nested call, or any
  atom — are written exactly as they are.

- **Backtick uses m1clj syntax inside.** Syntax-quote (`` ` ``) is parsed natively.
  `~` (unquote) and `~@` (unquote-splicing) work as prefix operators.
  An `#()` inside a syntax-quote gets gensymmed parameters, so the emitted
  form compiles — `` `#(inc(%)) `` yields `(fn [p1__123__auto__] ...)`, not
  a namespace-qualified parameter. Each `#()` gets its own; a bare `%1`
  written outside any `#()` still resolves like any other symbol.
  Example: `` `if(~test do(~@body)) ``

- **`#()` uses m1clj syntax inside.** `#(inc(%))` is `(fn* [%1] (inc %1))`.
  The call rule applies normally within `#()`. Use `%`, `%1`, `%2` for
  params.


## Guest Languages

meme-clj is a syntax-experimentation toolkit hosting a family of guest
languages on a shared Clojure-surface backbone. Three guests ship as
built-ins:

- **`m1clj`** — M-expressions for Clojure (the dominant surface; CLI default).
- **`m2clj`** — m1clj plus bare-paren-as-list-literal.
- **`clj`** — native S-expression Clojure surface, registered as a
  sibling guest to demonstrate the toolkit is language-agnostic.

A guest provides:
1. **A grammar spec** — character dispatch, scanlets, parselets — fed
   to the shared Pratt parser engine in `meme.tools.parser`.
2. Optionally a **prelude** — forms eval'd before user code.
3. Optionally a **format / printer / form-shape** — for tooling
   support; clj-lang reuses m1clj's printer in `:clj` mode rather
   than carrying its own.

Built-in guests register themselves at namespace-load time via
`meme.registry/register-builtin!` (each lang's `api` ns calls it; the
registry imports no langs). User langs register at runtime via
`meme.registry/register!` with EDN-style config maps. The CLI
dispatches on file extension.

### Extension registration

A lang registers one or more file extensions. Both `:extension` (string) and `:extensions` (vector) are accepted; both are normalized to a single `:extensions` vector:

```clojure
;; EDN file — single extension
{:extension ".ml"
 :run "path/to/prelude.m1clj"}

;; Runtime — multiple extensions
(registry/register! :my-lang {:extensions [".ml" ".mlx"]
                              :run 'my-lang.run/run-string})
```

The CLI auto-detects the lang from file extension: `meme run app.ml` resolves to the `:my-lang` lang. `run-file` does the same. When multiple extensions are registered, all are recognized.

### Namespace loader

After `install!` (called automatically by `run-string`, `run-file`, the REPL, and the CLI), `require` and `load-file` handle `.m1clj` files transparently:

```
;; In the m1clj REPL or a running .m1clj file:
require('[my-lib.core :as lib])   ; finds my_lib/core.m1clj on classpath (JVM only)
load-file("examples/demo.m1clj")   ; loads by filesystem path (JVM + Babashka)
```

The search follows Clojure's own order of host extensions, `.clj` then `.cljc`, and within one host extension a guest file comes before a native one: `my_lib/core.m1clj` beats `my_lib/core.clj`, but a native `core.clj` beats `core.m1cljc`, and a `.m1cljs` is never loaded on the JVM. The loader does not reserve any namespace prefix — keeping your lang files under your own namespace is your responsibility.

**Babashka limitation:** `require` of `.m1clj` namespaces is JVM-only (Babashka's SCI bypasses `clojure.core/load`). `load-file` works on both platforms.

### Precompilation

For environments where runtime loading isn't available (Babashka `require`, nREPL, CI), transpile `.m1clj` to `.clj` — and `.m1cljc` to `.cljc`, `.m1cljs` to `.cljs`:

```bash
bb meme transpile src/                       # default: target/m1clj
bb meme transpile src/ --out target/classes  # or override
```

`compile` is accepted as an alias. Add the output directory to `:paths` in `deps.edn` or `bb.edn`. Standard `require` then works without any runtime patching.

### Building to JVM bytecode

One-shot:

```bash
bb meme build src/                         # default: transpile-staged in target/m1clj,
                                           #          bytecode in target/classes
bb meme build src/ --out out/classes       # custom output
```

`meme build` transpiles then spawns `clojure` to AOT-compile each namespace. It stops at `.class` files — JAR packaging stays in whatever build layer you already own.

For more control (different staging layout, no intermediate `.clj`, integration with an existing `build.clj`), skip the CLI and compose directly:

**Via transpile + tools.build** (zero meme-clj runtime dep in your build.clj):

```clojure
;; build.clj
(require '[clojure.tools.build.api :as b])

(defn compile-clj [_]
  ;; Shell out to `meme transpile`, then AOT the result.
  (b/process {:command-args ["bb" "meme" "transpile" "src"]})
  (b/compile-clj {:basis     (b/create-basis {:project "deps.edn"})
                  :src-dirs  ["target/m1clj"]
                  :class-dir "target/classes"}))
```

**Directly via the toolkit loader** (no intermediate `.clj` files on disk):

```clojure
;; build.clj
(require '[meme.loader :as loader]
         '[clojure.tools.build.api :as b])

(defn compile-clj [_]
  (loader/install!)
  (b/compile-clj {:basis     (b/create-basis {:project "deps.edn"})
                  :src-dirs  ["src"]
                  :class-dir "target/classes"
                  :ns-compile '[my.ns]}))  ; list .m1clj namespaces explicitly
```

Both produce identical bytecode. The first leaves a readable `.clj` staging dir (useful for debugging); the second skips it and requires meme-clj on the build classpath. Pick whichever fits your pipeline.
