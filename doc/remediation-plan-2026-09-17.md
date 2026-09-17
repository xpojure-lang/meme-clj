# meme-clj — Remediation Plan (2026-09-17)

> Plan for the 14 findings of the 2026-09-17 review of `54c475a`, written
> after independently reproducing every one of them. Successor to
> `doc/remediation-plan-2026-09.md`, whose 22 findings landed in `54c475a`.
>
> **All 14 findings are real.** No false positives. The verification pass
> also produced four corrections to the review — three of them widen a
> finding's scope, and a plan that fixed only the cited sites would leave
> the defect alive. They are recorded first, because they change the work.

## Status — COMPLETE

All ten batches landed; all 14 findings measured closed at `26794d1`.

| Batch | Findings | Commit | Subject |
|---|---|---|---|
| B1 | F1, F2 | `b9d1662` | Emit the discards and close comments the AST preserved |
| B2 | F3 | `8c20595` | Rebuild records as records in every walker |
| B3 | F6 | `2667868` | Return presence, not the duplicate value |
| B4 | F14 | `09390b1` | Hand data readers decoded values, not notation wrappers |
| B5 | F13 | `f70d848` | A qualified symbol is never an anonymous-function parameter |
| B6 | F5 | `8a21e8a` | Validate the whole numeric token on both platforms |
| B7 | F7 | `1bc7f06` | Syntax quote names the var it resolved |
| B8 | F8, F9 | `e4d2c78` | Read one unit, evaluate it, then read the next (REPL) |
| B9 | F10, F11, F12 | `1f09d77` | The guest load branch is a faithful clojure.core/load |
| B10 | F4 | `26794d1` | The head-line split preserves slot order |

Final tiers, all green: `-J-Xss4m -X:test` 1457/5212, `-X:e2e` 82/355,
`bb test-cljs` 1125/3676, `bb test-portable` 189/860, `bb test-meme` 12/12
emit fixtures. Baseline at `54c475a` was 1423/4735 on the JVM tier.

Every new assertion was measured failing against the unfixed source before
being kept.

## Corrections measured during execution

Read these before trusting the per-batch detail below — three of them change
what the fix has to touch.

**E1 — F13 has THREE namespace-blind sites, not two.** C3 names
`percent-param-type` and `invalid-percent-symbol?`. Guarding both still left
the eval path wrong: `run-string "#(identity('user/%))()"` failed with "Wrong
number of args". The third site is `forms/rename-bare-percent`, which REWRITES
rather than classifies — it renamed `user/%` to `%1`, which the now-correct
classifier then counted. The AST twin (`ast.lower/normalize-bare-percent-ast`)
has always carried the `(nil? (:ns node))` guard, which is why `m1clj->forms`
was right while the CST path was not.

**E2 — B6's patterns must be explicitly anchored, and the JVM tier cannot
catch it.** `re-matches` anchors implicitly on the JVM (`Matcher.matches`), but
on ClojureScript it calls `.exec` and compares the result to the input, and an
unanchored JS alternation returns its FIRST success rather than backtracking
for a whole-string match. Unanchored, `0xFF` matched only the leading `0`
alternative and the new gate rejected a valid literal — on the one platform it
exists to protect. JVM stayed green; the CLJS tier caught it.

**E3 — F14's trigger set is wider than "escaped strings and e-notation".**
Measured with an instrumented reader: hex (`#foo 0xFF`), octal and radix
integers and escaped chars all arrive wrapped, and wrappers nest
(`#foo [1e3]`, `#foo {:k 0xFF}`). The unwrap has to be a full walker, and the
record branch is a callback too — `#user.R{:a 0xFF}` was building a record
holding a CljRaw in a field.

**E4 — B6 changes one pinned error message.** `0x` now reports
`Invalid number: 0x` rather than `Empty hex literal`. That is character for
character what `clojure.core/read-string` says for the same input, so the scar
in `meme.regression.scan-test` was updated to pin the parity while keeping its
real guarantee: no host exception leaks.

**E5 — open decision 4 is resolved as parity.** B8's error semantics are
pinned: units above an error have already run. This matches `clojure.main/repl`
and what `clj-split-units` already pinned for the file runner. The other three
open decisions were taken as the plan recommended — throw on a walked record
key (B2), delete `first-duplicate` rather than shim it (B3), toolkit-tier
differential tables (B5/B6).

## Verification status

Reproduced on JVM; F1, F2, F3, F4, F6, F13 also reproduced on Babashka;
F5 reproduced against a freshly compiled ClojureScript bundle under Node.
Baseline suite measured green at `54c475a` — `clojure -J-Xss4m -X:test`,
1,423 tests / 4,735 assertions, 0 failures, 0 errors — so **no existing
test covers any of these**. Each batch below therefore ships its own scar.

F1 and F2 were confirmed through the real CLI write path, not just the
library API: `bb meme format` on a file rewrote it on disk with the
discarded source and the comment gone.

## Corrections to the review

These were measured while planning. Three widen scope; one narrows it.

**C1 — F3 reaches four walkers, not two.** The review names
`stages.cljc:263` and `expander.cljc:400`. A sweep for `(map? form)`
rebuild branches in shippable source finds four:

| Site | Walker | Measured |
|---|---|---|
| `stages.cljc:263` | `walk-rc` | `record?` → false |
| `expander.cljc:400` | `expand-syntax-quotes` | `record?` → false |
| `expander.cljc:293` | `expand-sq` (inside `` ` ``) | `record?(eval(`#user.RR{:a 1}))` → false |
| `forms.cljc:320` | `walk-anon-fn-body*` | `map(#(record?(%)) [#user.RR{:a 1}])` → `(false)` |

The review's own warning — "repairing only one leaves the other failure
intact" — holds one degree further than it states. `expander.cljc:435` is
a `run!` and rebuilds nothing; the three printer `(map? form)` branches
are form→Doc and are out of scope.

**C2 — F6 has nine call sites, not two.** The `when-let` + `first-duplicate`
pattern appears at `cst_reader.cljc:257,264,430`, `ast/lower.cljc:100,106,328`
and `stages.cljc:251,272,284`. The `:430`/`:328` pair is the namespaced-map
path, which the review does not mention.

**C3 — F13 also rejects source Clojure accepts.** The review reports the
wrong-arity direction. The same root cause produces a false *rejection*:

```
#(user/%foo)    native → (fn* [] (user/%foo))   ours → throws "Invalid % parameter: %foo"
#(a/%1)         native → (fn* [] (a/%1))        ours → (fn [%1] (a/%1))     ← arity 0 vs 1
```

`invalid-percent-symbol?` shares `percent-param-type`'s namespace blindness,
so guarding only `percent-param-type` converts the arity bug into a *new*
false rejection of `#(user/%foo)`. Both predicates must move together.

**C4 — F4 does not fire under any shipped style.** Decomposing all sixteen
registered forms against `canon/style` shows every one has its head-set
slots as a contiguous prefix, and default-style round-trips are
form-identical. The defect is confined to a custom `:head-line-slots`.
That does not demote it: `canon.cljc:56` and `doc/api.md:349` both
advertise "a narrower `:head-line-slots` set" as supported, which is
exactly the shape that breaks. But it is a defect in the documented
extension axis, not in the default write path — which is why it sequences
last rather than first.

## The root causes

Eight, and they are not evenly distributed. Twin-path divergence — the
class both prior reviews name as dominant — accounts for five findings.

1. **A walker rebuilds a collection with the wrong constructor.** (F3)
   `(map? form)` matches a record; `into {}` / `apply array-map` returns a
   map. The sentinel records already have branches above `map?`; ordinary
   user records have none.

2. **A falsy value is used as a presence signal.** (F6) `first-duplicate`
   returns the duplicate *value*, and `when-let` cannot distinguish "the
   duplicate is `nil`" from "there is no duplicate".

3. **The printer drops trivia the AST preserved.** (F1, F2) The metadata
   chain renders markers through `emit-meta-prefix-doc`, which consults
   `ast-comments` only — never `leading-discards`, which the sibling
   `to-doc-inner` path already calls. m2clj's quote collapse discards the
   outer node's close-trivia and substitutes it for the inner's.

4. **A notation wrapper escapes the tooling tier into a runtime callback.**
   (F14) `resolve-tagged-literal` hands `CljRaw` straight to a data reader.
   `expand-syntax-quotes` already deep-unwraps `CljRaw` — but it runs
   *after* the tagged-literal reader has been invoked.

5. **A classifier ignores a symbol's namespace.** (F13)

6. **A platform branch validates less than its sibling.** (F5) `Long/parseLong`
   rejects a trailing suffix; `js/parseInt` consumes a prefix and returns.

7. **A resolver uses the local spelling of what it resolved.** (F7)

8. **A replacement is not faithful to what it replaces.** (F8, F9, F10, F11,
   F12) The REPL pipeline is not the runner pipeline, and `lang-load` is not
   `clojure.core/load`. Every one of these five is the same shape: a
   second implementation of something that already exists and is correct.

## Ordering

Only two hard constraints:

- **B2 before B3.** Both edit `stages.cljc`'s map branch.
- **B1 and B10 adjacent.** Both touch all three sovereign printers in the
  same neighbourhood; interleaving them with unrelated work invites
  conflicts across three files that must not be deduped.

Everything else is independent. The sequence below is by *severity of what
happens if we stop early*, not by dependency.

| Order | Batch | Findings | Why here |
|---|---|---|---|
| 1 | B1 | F1, F2 | The only findings that destroy the user's source on disk |
| 2 | B2 | F3 | Silent loss of runtime type and protocol dispatch |
| 3 | B3 | F6 | Accepts source Clojure rejects |
| 4 | B4 | F14 | Valid source crashes |
| 5 | B5 | F13 | Wrong arity + false rejection |
| 6 | B6 | F5 | CLJS accepts garbage |
| 7 | B7 | F7 | Macro expands to a nonexistent var |
| 8 | B8 | F8, F9 | REPL parity with the runner |
| 9 | B9 | F10, F11, F12 | Loader parity with `load` |
| 10 | B10 | F4 | Documented extension axis; no default path affected (C4) |

---

# Per-batch detail

## B1 — The printer must not drop trivia the AST kept (F1, F2)

### F1 — metadata chains

**Measured.** `^#_dead :m x` → `^:m x`; `^:m #_one ^:n #_two x` →
`^:m ^:n #_two x`. All three guests, JVM and Babashka, and through
`bb meme format` in place on disk.

**The AST is not the problem.** `m1clj->ast "^#_dead :m x"` carries
`{:type :discard :node CljDiscard{...dead}}` in the chain marker's
`:trivia`. And the printers *already know how to emit that*: each has a
`leading-discards` helper (`m1clj:1129`, `m2clj:1247`, `clj-lang:775`)
which `to-doc-inner` calls. That is precisely why `#_two` — which hangs on
the `:target` — survives while `#_dead` and `#_one` — which hang on chain
markers — do not. Chain markers are rendered by `emit-meta-prefix-doc` /
`to-doc-ast-node`, which never route through `to-doc-inner`.

**Fix.** In each guest's `CljMeta` branch, the `prefix-docs` mapping
already prepends `(comment-doc cs)` when `(ast-comments m)` is non-empty.
Prepend the discards the same way, using the existing `leading-discards`
helper and the existing `#_` emission idiom — one space, no hardline,
matching `to-doc-inner`'s stated convention that a discard does not end a
line the way a comment does.

Three sovereign edits. Do not lift them into a shared helper — the guests
are sovereign by policy and the three printers are allowed to diverge.

### F2 — m2clj quote canonicalization

**Measured.** `quote(x ;keep\n)` → `'x`. `quote(f(x ;keep\n))` → `(f x)`.
And the substitution: `quote(f(x ;inner\n) ;outer\n)` → `(f x ;outer )` —
`;inner` deleted, `;outer` emitted at the inner list's close.

**Fix — and the house idiom is already there.** The `quote-call?` guard at
`m2clj/printer.cljc:1000` is already counted on *raw* children precisely so
that `(quote #_a x)` falls through to the plain-call branch "which preserves
the discard text". Extend the same guard with `(nil? cc)`: when the outer
node carries close comments, do not collapse — render the explicit
`quote( … )` call, which is lossless and still valid m2clj.

Then, inside the collapsed list branch, replace the outer `cc` handed to
`collection-doc` with `(close-comment-doc arg)`, so the inner list's own
close comments ride with the `)` that actually gets emitted.

This is the same soundness seam RC4 established for `call-head-doc`:
*a notation may be collapsed only when nothing is lost.*

### Tests

- `meme/regression/emit_test` — F1, one row per guest, metadata chains with
  discards in leading, middle and trailing chain position.
- `m2clj_lang/printer_test` — F2, the three measured cases including the
  substitution case, which is the one a naive fix leaves broken.
- `e2e/write_path_test` — one row each for F1 and F2: run the real CLI,
  read the bytes back. These are the findings that reach disk; the library
  assertion alone does not pin that.

Both are `.cljc` where the tier allows, because the bb tier only runs
`.m1clj` examples and would not see an m2clj or clj-lang regression.

## B2 — Records must survive every walker (F3)

**Measured.** With `(defrecord RR [a])` in `user`: `m1clj->forms` reads
`#user.RR{:a 1}` as a record, but `run-string "record?(#user.RR{:a 1})"`
returns `false` and `identity(…)` returns `{:a 1}`. Isolated per walker —
all four rebuild sites in C1 degrade a live record independently.

**Fix.** Add a `(record? form)` branch immediately above `(map? form)` in
each of the four sites, rebuilding onto the record itself:

```clojure
(reduce-kv (fn [acc k v] (assoc acc k (walk v))) form form)
```

**Trap — branch order.** It must sit *below* every sentinel-record branch
(`raw?`, `deferred-auto-keyword?`, `deferred-map?`, `clj-reader-conditional?`,
`syntax-quote?`, `unquote?`, `unquote-splicing?`), which are themselves
records and are already ordered above `map?` for exactly this reason. Each
file's existing "must be before map? because defrecords satisfy map?"
comments mark the boundary. A sentinel added later must go above the new
branch; say so in the comment.

**Trap — walked keys.** The rebuild above walks values only. Walking a key
to a *different* key cannot preserve the record type: `dissoc` of a basis
key degrades a record to a map, so there is no faithful rebuild. Rather
than degrade silently — which is the bug we are fixing — throw
`:m1clj/record-key-rewrite-unsupported` when a walked key differs from its
original. **Open decision:** throwing is my recommendation (an error beats
silent type loss), but it converts a currently-silent degradation into a
failure for `#user.RR{`foo 1}`. Flagging rather than assuming.

**Trap — `walk-rc` returns a seq.** `walk-rc` is a multi-out walker
(`#?@` may splice 0-N); the record branch returns `[record]`, not `record`.

### Tests

- `m1clj_lang/run_test` — the review's own probe, JVM and bb.
- `meme/tools/clj/expander_test` — `expand-syntax-quotes` and `expand-sq`
  on a live record.
- `meme/tools/clj/forms_test` — `walk-anon-fn-body` on a live record (the
  site the review does not name).
- `meme/regression/reader_test` — a `.cljc` scar so the CLJS tier sees it.

## B3 — Presence must not be a truthy test (F6)

**Measured.** `{nil 1 nil 2}` → `{nil 2}`, `{false 1 false 2}` → `{false 2}`,
`#{false false}` → `#{false}`, `#{nil nil}` → `#{nil}`, through
`m1clj->forms`, `clj->forms` and `run-string`. Native `read-string` throws
`Duplicate key: null` for all of them. `{:a 1 :a 2}` correctly throws,
which isolates falsiness as the cause.

**Fix.** Replace `first-duplicate` with `find-duplicate`, returning a
one-element vector or `nil`:

```clojure
(defn find-duplicate [coll] ...)   ; → [dup] | nil
;; call sites:
(when-let [[dup] (find-duplicate ks)] ...)
```

**Why rename rather than patch in place.** `first-duplicate` is public
(`cst_reader`'s docstring says so explicitly, because `stages/walk-rc`
reuses it). Renaming turns a missed call site into an unresolved-var load
failure instead of a silently-still-broken path — and there are nine of
them across three files. That compile-time guarantee is the point; keeping
the old name and changing its contract gives none.

`meme.tools.clj.*` is library surface, so deleting a public fn is a real
API change. Pre-1.0 and with no external consumer, I recommend deleting
rather than keeping a deprecated shim — a shim with the old falsy contract
is a live trap.

### Tests

`meme/regression/reader_test` — the four measured literals through both
reader APIs and `run-string`, asserted as *throws*, plus the namespaced-map
path (`#:ns{nil 1 nil 2}`) that C2 adds. `meme/tools/clj/cst_reader_test` —
`find-duplicate` returning `[nil]` and `[false]` directly.

## B4 — Reader callbacks get values, not notation (F14)

**Measured.** `#inst "2026-01-01"` reads as 2026-01-01 natively;
through `clj->forms`, `m1clj->forms` and eval it throws
`CljRaw cannot be cast to CharSequence`. Broader than the review states:
with an instrumented reader, `#foo "aAb"` **and `#foo 1e3`** both
arrive as `CljRaw`. Plain strings, `\n`/`\t`/`\\` escapes, plain integers,
chars, keywords and collections all arrive as ordinary values. So the
trigger is `\uXXXX`-escaped strings *and* `e`/`E`-notation numbers — every
token type the resolver wraps to preserve notation.

**Fix.** In `resolve-tagged-literal`, deep-unwrap `CljRaw` in `data` before
invoking `reader` (and before `record-literal`). Keep the *unresolved*
`(tagged-literal tag data)` fallback on the original, wrapped `data`:
an unknown tag's notation is preserved on the forms path today and there is
no reason to lose it. Only the value handed to a callback needs unwrapping,
because the callback's output is opaque to the printer anyway.

`expander` already has a deep `CljRaw` unwrap; put the shared walker in
`meme.tools.clj.forms` (which both `resolve` and `expander` already
require) rather than growing a second one.

**Tests.** `meme/tools/clj/resolve_test` — `#inst`, `#uuid` and a
registered custom tag, over both trigger shapes; `meme/regression/reader_test`
for the eval path. `.cljc`, so CLJS sees it.

## B5 — A qualified symbol is not a % parameter (F13)

**Fix.** Add `(nil? (namespace sym))` to **both** `percent-param-type` and
`invalid-percent-symbol?` in `meme.tools.clj.forms`. Per C3, guarding only
the first converts the arity bug into a false rejection of `#(user/%foo)`.

Five call sites downstream (`expander` ×3, `ast/lower` ×2) need no change —
they consume the predicates' results.

**Tests.** `meme/tools/clj/forms_test` for the predicates;
`meme/regression/reader_test` as a differential table against
`read-string` — `#(identity user/%)`, `#(a/%1)`, `#(user/%foo)`, `#(%foo)`
(which must *still* throw), `#(list % user/%)` (arity 1, not 2).

## B6 — One number grammar, validated on both platforms (F5)

**Measured.** Compiled CLJS under Node: `1x`→`[1]`, `1.5.5`→`[1.5]`,
`0b101`→`[0]`, `123abc`→`[123]`, via `m1clj->forms` and `clj->forms`. JVM
rejects all four, because `Long/parseLong` validates the whole token and
`js/parseInt` does not.

**Fix — shared, not CLJS-only.** A `:cljs`-only guard would be a fifth
twin path in the file that already carries the platform asymmetry. Add a
`valid-number-token?` predicate applied on **both** platforms, after the
existing CLJS-specific rejections (hex / radix / octal) and before parsing,
mirroring Clojure's `LispReader` patterns:

```
int    ([-+]?)(?:(0)|([1-9][0-9]*)|0[xX]([0-9A-Fa-f]+)|0([0-7]+)|([1-9][0-9]?)[rR]([0-9A-Za-z]+)|0[0-9]+)(N)?
float  ([-+]?[0-9]+(\.[0-9]*)?([eE][-+]?[0-9]+)?)(M)?
ratio  ([-+]?[0-9]+)/([0-9]+)
```

**This is safe for the JVM's existing messages — measured.** Every test
that pins a numeric error pins the prefix `#"Invalid number"` only
(`resolve_test.cljc:54`, `reader_test.cljc:1119,1121,1164,1166`,
`errors_test.cljc:51`); none pins `"For input string"`. So a uniform
`Invalid number: <raw>` keeps the suite green while removing the divergence.

**Tests.** `meme/tools/clj/resolve_test` — a differential table: on JVM,
accept/reject must match `clojure.core/read-string` token for token; on
CLJS, reject exactly the JVM's rejections plus the documented
CLJS-unsupported set. This is the tier that would have caught F5 and did
not exist.

## B7 — The resolver names the Var it resolved (F7)

**Measured.** After `:refer [join] :rename {join combine}`, a guest macro
body `` `combine("-" ~xs) `` expands to `clojure.string/combine` and fails
with `No such var`. Native expands to `clojure.string/join` and returns
`"a-b"`.

**Fix.** `run.clj:88` takes the resolved Var's *namespace* but the local
*symbol's* name. Take both from the Var:

```clojure
(symbol (name (ns-name (:ns (meta resolved))))
        (name (:name (meta resolved))))
```

**Use `meta`, not `.-ns`.** The current line uses `.-ns` interop. Var meta
carries both `:ns` and `:name`, is portable, and removes an interop site
from a file that runs on Babashka — measured working on bb
(`(:name (meta (resolve 'clojure.string/join)))` → `join`). This is the
same class as the standing host-interop hazard that `host_interop_guard_test`
polices.

**Tests.** `m1clj_lang/run_test` — rename through a macro, asserted against
the native control's expansion, JVM and bb.

## B8 — The REPL evaluates the way the runner does (F8, F9)

### F9 first — it is one line

`meme.tools.clj.repl:68` assocs the default resolver only
`(not (:resolve-symbol opts))`, and never installs a supplied one.
Measured: an instrumented resolver is called **zero** times and `` `x ``
prints bare `x` instead of `user/x`. Fix: `(assoc :resolve-symbol
(or (:resolve-symbol opts) clj-run/default-resolve-symbol))`. Ship it
independently of F8; it is unrelated except by file.

### F8 — the real work

**Measured.** `ns(probe.repl) ::x` on one line prints `:user/x` *after* the
prompt has moved to `probe.repl`. A require followed by `::alias/x` on the
same line fails with `Invalid token` before the require can run.

**The runner already solved this.** `meme.tools.run/run-string` takes a
`:split-units` / `:prepare-unit` pair: split is purely syntactic, prepare
runs *inside* the eval loop so each unit sees everything above it. The
REPL lowers the whole buffer first. This is twin-path divergence in the
one place where it is most visible to a user.

**Design.** Give `meme.tools.repl` the same injected pair, and drive it
with a skip counter:

```
loop [lines [], evaluated 0]
  line   ← read-line
  buffer ← join (conj lines line)
  units  ← split-units buffer            ; parse only; consults no ns state
  for i, unit in units, i >= evaluated:
     forms ← prepare-unit unit           ; ns state is live here
       on :incomplete  → print "  .. ", recur with evaluated = i
       on other error  → print error, abandon the rest of the buffer
     for form in forms: print (eval form)
```

**Why the skip counter, and not a separate completeness probe.** A probe
that reads the whole buffer and is then thrown away would invoke data
readers twice on every input. Measured status quo: `#probe [1] vector(1`
over two lines invokes the reader **2** times, over three lines **3** times
— today's `read-input` already re-reads the growing buffer. The skip
counter reduces that to **1**: unit 0 evaluates on line 1 and is skipped
thereafter. So this design is strictly better on the axis a probe would
make worse.

**Why splitting first is sound.** Confirmed by grep: every `:incomplete`
producer lives in `cst_reader` (delimited node with no close), `ast/build`,
or `resolve` (unterminated string / regex / char). **None** consults `*ns*`,
`ns-aliases` or the resolver opts. So incompleteness is a purely syntactic
property and cannot be misjudged by splitting before any unit has run —
the same argument `clj-split-units`' docstring already makes for the runner.

**Trap — unit boundaries must be stable under append.** They are: a unit
that `prepare-unit` accepted is closed, and appending text cannot change a
closed unit's extent. Only the final, unterminated unit can move, and it is
never counted as evaluated.

**Trap — error semantics change.** Today an error anywhere in the buffer
suppresses evaluation of the whole buffer. After this, units above the
error have already run. That is `clojure.main/repl` parity and matches what
`clj-split-units` already pinned for the runner — pin it as parity, with a
test, rather than leaving it to be discovered as a regression.

**Tests.** `m1clj_lang/repl_test` (JVM only) — the two F8 cases, the F9
resolver-call count, the abandon-on-error ordering, and a data-reader
invocation count asserting exactly 1 for the multi-line case above.

## B9 — The loader is a faithful `load` (F10, F11, F12)

All three are the same defect: `lang-load` replaces `clojure.core/load`
without doing what `load` does. `load`'s body is four steps; `lang-load`
implements one of them.

```clojure
(defn load [& paths]
  (doseq [path paths]
    (let [path (if (.startsWith path "/") path
                   (str (root-directory (ns-name *ns*)) \/ path))]   ; ← F10
      (check-cyclic-dependency path)                                  ; ← F12
      (when-not (= path (first *pending-paths*))
        (binding [*pending-paths* (conj *pending-paths* path)]        ; ← F12
          (clojure.lang.RT/load (.substring path 1)))))))             ;   (and RT/load binds *file* ← F11)
```

**F10 — measured.** `probe/rel.m1clj` containing `load("part")` cannot find
an existing `probe/part.m1clj`; guest lookup probes root `part.m1clj`, then
native fallback probes `probe/part.clj` and fails. A `.clj` control resolves
relative and loads. An *absolute* guest path (`load("/probe/part")`) works —
which isolates relative resolution as the whole of the defect.

**F11 — measured.** Native `require` sets `*file*` to the classpath-relative
path (`probe/fileid_native.clj`); native `load-file` sets it to the absolute
path as given. The guest branch sets neither: a required `.m1clj` file sees
the *driver's* `*file*`, and a `defn` there gets the driver's path in its
Var's `:file` meta. Same for `load-file`.

**F12 — measured.** Two mutually-requiring `.m1clj` namespaces →
`StackOverflowError`. The `.clj` equivalents →
`Cyclic load dependency: [ /native/cyc_a ]->/native/cyc_b->[ /native/cyc_a ]`.

**Fix.** In `lang-load`, per path:

1. Resolve relative → absolute using the same rule (`root-directory` of
   `*ns*`), *before* probing extensions.
2. `find-lang-resource` on the resolved path.
3. **Guest hit:** `check-cyclic-dependency`, push `*pending-paths*`, bind
   `*ns*` (as today) **and** `*file*` to the classpath-relative path, run.
4. **Miss:** hand the **original, unresolved** path to `original-load`,
   batched exactly as today. Do *not* pre-bind `*pending-paths*` on this
   branch — `load`'s own `(when-not (= path (first *pending-paths*)))`
   guard would then skip the real `RT/load` and native loading would
   silently stop working.

In `lang-load-file`, bind `*file*` to the given path (absolute), matching
native `load-file`.

**Binding the real `*pending-paths*` is what buys cross-language cycle
detection** — a `.clj` ↔ `.m1clj` cycle is caught because native's
`check-cyclic-dependency` reads the same var. A private loader-local set
would not do that.

**Trap — Babashka.** Measured: `clojure.core/*pending-paths*` and
`clojure.core/root-directory` do **not** resolve under bb. That is
consistent — `lang-load` is only installed on JVM (`install!` guards it
with `(when-not (babashka?) …)`, because SCI bypasses `clojure.core/load`).
But `loader.clj` is *loaded* by bb, so resolve both dynamically at
`install!` time into atoms; do not write `#'clojure.core/*pending-paths*`
or `(binding [clojure.core/*pending-paths* …])` in a body bb will analyze.
Use `with-bindings*` / `push-thread-bindings` on the resolved var, and
`(#'clojure.core/root-directory lib)` via the same stored resolution.

The `lang-load-file` `*file*` half (F11) *does* run on bb and must be
tested there.

**Tests.** `meme/loader_test` — F10 relative vs absolute vs native control;
F11 `*file*` and `:file` meta for both `require` and `load-file`, with the
native control's exact shape (relative for require, absolute for load-file);
F12 asserting a `Cyclic load dependency` message, not a `StackOverflowError`,
under a bounded stack. JVM for F10/F12; JVM **and** bb for F11's
`load-file` half.

## B10 — Slot partition preserves source order (F4)

**Measured.** `format-m1clj "defn(f [x] x)" {:style {:head-line-slots #{:params}}}`
→ `defn([x] f x)`, which re-reads as `(defn [x] f x)`. Same in all three
guests, JVM and bb.

**Fix.** `group-by` at `m1clj:665` / `m2clj:718` / `clj:364` emits every
selected slot before every unselected one. Replace with an order-preserving
split — take the **leading contiguous run** of head-set slots as the head
docs, everything from the first non-head slot onward as the body:

```clojure
head-slots (vec (take-while #(contains? head-set (first %)) slots))
body-slots (vec (drop-while #(contains? head-set (first %)) slots))
```

**This is behaviour-preserving for every shipped style — measured.** All
sixteen registered forms have their head-set slots as a contiguous prefix
under `canon/style` (C4), so `take-while` and `group-by` produce identical
partitions today. `case` → `[:expr :clause :clause :default]` with only
`:expr` in the head set, `cond` → `[:clause :clause]` with none: both
already agree.

Three sovereign edits; do not share the helper.

**Tests.** `m1clj_lang/printer_test`, `m2clj_lang/printer_test`,
`clj_lang/printer_test` — the review's case plus a
re-read-equals-original-forms assertion, which is the property that
actually matters.

---

## Cross-cutting: where the tests go

Per `CLAUDE.md`'s placement table. The recurring hazard is the bb tier:
it runs only `.m1clj` examples, so an m2clj or clj-lang regression is
invisible there, and a `.cljc`-path regression is invisible to it entirely.

| Batch | Tier that would have caught it | New test lives in |
|---|---|---|
| B1 | none | `meme/regression/emit_test`, `m2clj_lang/printer_test`, `e2e/write_path_test` |
| B2 | none | `m1clj_lang/run_test`, `meme/tools/clj/{expander,forms}_test`, `meme/regression/reader_test` |
| B3 | none | `meme/regression/reader_test`, `meme/tools/clj/cst_reader_test` |
| B4 | none | `meme/tools/clj/resolve_test`, `meme/regression/reader_test` |
| B5 | none | `meme/tools/clj/forms_test`, `meme/regression/reader_test` |
| B6 | CLJS only | `meme/tools/clj/resolve_test` (.cljc — differential vs `read-string`) |
| B7 | none | `m1clj_lang/run_test` |
| B8 | none | `m1clj_lang/repl_test` (JVM) |
| B9 | none | `meme/loader_test` |
| B10 | none | three `*_lang/printer_test` |

Two differential tables are worth building as infrastructure rather than as
one-off cases, because both findings they cover are "we accept what Clojure
rejects" and neither has any existing net:

- **B6** — numeric tokens vs `clojure.core/read-string`.
- **B5** — `#()` bodies vs `clojure.core/read-string`.

`meme/guest_conformance_test` is the natural home if they should run
per-guest; `meme/tools/clj/*_test` if they are toolkit-tier. My
recommendation is toolkit-tier: both defects are in `meme.tools.clj.*` and
are guest-independent.

## Commit plan

One commit per batch, each green on all four tiers before the next starts.
B1 and B10 both touch three printers — land B1, run the tiers, then B10.

```
B1  Emit the discards and close comments the AST preserved
B2  Rebuild records as records in every walker
B3  Return presence, not the duplicate value
B4  Hand data readers decoded values, not notation wrappers
B5  A qualified symbol is never an anonymous-function parameter
B6  Validate the whole numeric token on both platforms
B7  Syntax quote names the var it resolved
B8  Read one unit, evaluate it, then read the next (REPL)
B9  The guest load branch is a faithful clojure.core/load
B10 The head-line split preserves slot order
```

Four tiers per commit: `clojure -J-Xss4m -X:test`, `bb test-meme`,
`bb test-cljs`, `clojure -X:e2e`. B9 additionally needs a bb run of the
`load-file` half; B6 is only meaningfully verified by the CLJS tier.

## Effort

| Batch | Files | Shape | Size |
|---|---|---|---|
| B1 | 3 printers | Reuse existing `leading-discards`; one guard clause in m2clj | small |
| B2 | 3 | Four parallel branches + a decision on walked keys | small–medium |
| B3 | 3 | Rename + 9 mechanical call sites | small |
| B4 | 2 | Unwrap before callback; shared walker | small |
| B5 | 1 | Two predicates | trivial |
| B6 | 1 | Three regexes + differential table | medium |
| B7 | 1 | One expression | trivial |
| B8 | 2 | Restructures the generic REPL loop | **medium–large** |
| B9 | 1 | Three behaviours, JVM-only, bb-safe resolution | medium |
| B10 | 3 printers | `group-by` → `take-while`/`drop-while` | trivial |

B8 is the only batch with real design risk. Everything else is bounded and
has its linchpin confirmed above.

## Not in scope

- **The two documented residuals.** `#_ #_a b c` → `#_b c` and
  `#(#_dead inc(%))` → `#(inc(%))` both reproduce, and both are lost at
  *build* time (`ast/build.cljc:287-288` and `:330`) — not recoverable by
  any printer change, which is what `doc/review-2026-09.md:180-189` already
  records. They are a separate, larger piece of work. Note in passing that
  the new review's framing is slightly harsh here: those residuals are
  disclosed in that document's own correction block; the contrast is with
  its summary line, not with an undisclosed gap.
- **Printing a record form back as `#ns.R{…}`.** The three printers'
  `(map? form)` branches render a record as a map on the forms path. Real,
  but a notation question, not the type loss B2 fixes.
- **Fuzzing and performance.** The review did not run them; neither does
  this plan change them.

## Open decisions

1. **B2 walked keys** — throw `:m1clj/record-key-rewrite-unsupported`, or
   keep degrading to a map? Recommending throw.
2. **B3 shim** — delete `first-duplicate` outright, or keep a deprecated
   alias? Recommending delete; the old contract is the trap.
3. **B5/B6 differential tables** — toolkit-tier or guest-conformance-tier?
   Recommending toolkit.
4. **B8 error semantics** — confirm that "units above the error have already
   run" is the intended parity before pinning it in a test.

## Provenance

Every "measured" claim above was reproduced in this session against
`54c475a` with a clean working tree, on JVM (Temurin), Babashka, and — for
B6 — a ClojureScript bundle compiled fresh with
`cljs.main -t node -O simple`. Baseline: 1,423 tests / 4,735 assertions,
0 failures, 0 errors.
