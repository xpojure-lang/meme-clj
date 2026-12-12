# Where Jolt differs from Clojure

Measured with Jolt v0.8.34 against Clojure 1.12 on the JVM, 2026-12-11;
JR-21 to JR-28 and JH-10 on 2026-12-12, by Phase E's scars, and JR-29
and JR-30 the same day by W77's.
This list is the output of the Jolt tier (`bb test-jolt`,
`jolt-plan-2026-12-11.md`, J2) and of J5. Each test row that Jolt answers
otherwise than the JVM names one of these ids. A row fails when Jolt
starts to read as Clojure does, so the fix shows up and the row can be
deleted.

The toolkit follows Clojure on every host. It does not adopt any of these
behaviours, even on Jolt. Jolt's own additions to the syntax (JX) are read
only by the Jolt guest (J7).

Each repro is the Input column, evaluated in `user` by `jolt` and by
`clojure`. A JX row compares Jolt with its own documented rule, which the
Jolt guest follows. JR-8 needs `(require '[clojure.string :as s])` first. JR-10
and JH-4 need `(defrecord R [a])` and `(defrecord Dashed-Name [a])`.
JR-11 needs a record defined in the namespace `probe.rec-ns`.

## Status

The **To file** column says whether a gap is reported upstream, and where. A
"no" row is a design choice of Jolt's that is recorded here, not reported.
Jolt lists the differences it keeps on purpose in its
`test/conformance/known-divergences.edn`; checked on 2026-12-11, JR-4's
radix rows, JR-6, JR-12, JR-14 and JR-16 are there, so they are "no".
The "yes" rows were looked up in Jolt's issues and its pull requests since
v0.8.34 the same day: none is reported, and two rows are fixed on Jolt's
main, so they are "no" as well. The 18 left were filed on 2026-12-11 as
five issues, #2236 to #2240 (`jolt-issues-2026-12-11.md`); each row names its
issue. When Jolt closes one, its rows' tests show whether the fix reads as
Clojure does. JR-21 to JR-30 were found on 2026-12-12 and are not filed:
whether to report them is the owner's call.

## The reader

| Id | Input | Clojure | Jolt | To file | Rows |
|---|---|---|---|---|---|
| JR-1 | `(read-string "[1#]")` | error | `[10.0]` (R4RS's `#` digit placeholder) | filed: #2236 | G3 |
| JR-2 | `(read-string "[1%]")` | `[1 %]` | error, `Invalid number: 1%` | filed: #2236 | G3 |
| JR-3 | `(read-string "0x1F.")` | error, `Invalid number` | `31.0` | filed: #2236 | G3 |
| JR-4 | `(read-string "08N")` | error | `8`: `N` read as a suffix | filed: #2236 | G3, number tokens |
| JR-4 | `(read-string "2r101N")`, `"8r77N"` | error | `5`, `63`: `N` read as a suffix | no: a superset Jolt documents | G3, number tokens |
| JR-4 | `(read-string "36rZZN")` | `46643`: `N` is a digit in radix 36 | `1295` | no: Jolt's #2171, fixed after v0.8.34 | G3 |
| JR-5 | `(read-string "[\\12]")`, `"[\\a-b]"` | error, `Unsupported character` | `[\1 2]`, `[\a -b]`: the char token ends early | filed: #2236 | G3 |
| JR-6 | `(read-string "#foo 1")` | error, `No reader function for tag foo` | a `TaggedLiteral` | no: Jolt documents it | G3 |
| JR-6 | `(read-string "#nil 1")` | error, `Reader tag must be a symbol` | a `TaggedLiteral` tagged `nil` | no: the same design | G3 |
| JR-7 | `(read-string ":a/1")` | error, `Invalid token` | `:a/1` | filed: #2236 | G3 |
| JR-8 | `` (read-string "`s/String.") `` with `s` an alias | `(quote s/String.)` | `(quote clojure.string/String.)` | filed: #2237 | syntax-quote |
| JR-8 | `` (read-string "`foo.bar") `` | `(quote foo.bar)`: a dotted name is a class's | `(quote user/foo.bar)` | filed: #2237 | syntax-quote |
| JR-9 | `(read-string "#java.util.Date[0]")` | a `Date` | error: `java.util/->Date` is unbound | filed: #2239 | constructor literal |
| JR-10 | `(read-string "#user.R{\"a\" 1}")` | error: a record's key must be a keyword | `#user.R{:a nil, "a" 1}` | filed: #2239 | constructor literal |
| JR-11 | `#probe.rec-ns.Plain{:a 1}`, the namespace's own spelling | error: no such class | the record | no: #2161 makes both spellings of a record's class name resolve, on purpose | record tag |
| JR-12 | `` (load-string "`(a `(b))") `` | `(user/a (clojure.core/seq (clojure.core/concat (clojure.core/list (quote user/b)))))` | `(user/a (clojure.core/__sqcat (clojure.core/__sq1 (quote user/b))))`: the load path expands with helpers of its own, where `read-string` expands as Clojure does | no: Jolt documents it | m1clj run (left out) |
| JR-13 | `(load-string "(meta (#(identity ^{:k %} []) 5))")`, `"(#(vector %1 #_%&) 1 2 3)"` | `{:k 5}`, `[1]`: `#()` counts a `%` in metadata and under `#_` | error: `%` unresolved; an `ArityException` | filed: #2238 | m1clj run (left out); arg literals, where `(read-string "#(f %3 #_%5)")` takes 5 parameters in Clojure, 3 in Jolt |
| JR-14 | `(load-string "#?(:clj 1 :cljs 2)")` | error: `Conditional read not allowed` | `1` | no: Jolt documents it | m1clj run (left out) |
| JR-15 | `(read-string "#(f %1 %&)")` | `(fn* [p1__3# & rest__4#] …)`: the position in the name | `(fn* [p__1# & p__2#] …)` | no | the corpus normalizer |
| JR-16 | `` (read-string "`(a true nil)") `` | `… (clojure.core/list (quote true)) (clojure.core/list (quote nil))` | `… (clojure.core/list true) (clojure.core/list nil)` | no: Jolt documents it | the corpus normalizer, metadata on a syntax-quote |
| JR-17 | `` (read-string "`(^:once fn* [])") `` | `(clojure.core/with-meta (quote fn*) …)`: the metadata kept | `(quote fn*)`: dropped | filed: #2237 | the corpus normalizer; metadata on a syntax-quoted form, nested syntax-quotes |
| JR-18 | `` (read-string "`File") ``, `` "`Locale/getDefault" ``, no import | `(quote user/File)`, `(quote Locale/getDefault)` | `(quote java.io.File)`, `(quote java.util.Locale/getDefault)`, though `(resolve 'File)` is nil | filed: #2237 | 14 corpus files |
| JR-19 | `(read-string {:read-cond :preserve} "#(#?(:clj (f %)))")` | `(fn* [p1__3#] (#?(:clj (f p1__3#))))` | `(fn* [] (#?(:clj (f %))))`: a `%` in a preserved `#?` is not a parameter | filed: #2238 | 1 corpus file |
| JR-20 | `(read-string "010r10")`, `"1e1r1"`, `"01e1r0"` | error, `Invalid number` | `10`, `1`, `0`: a radix's base read as any number, `010`, `1e1` | filed: #2236 | the Jolt guest's numbers |
| JR-21 | `(class (read-string "'x"))`, likewise `@x`, `#'x`, `#()` and the lists of a syntax-quote's expansion | `clojure.lang.Cons`: `RT.list` | `clojure.lang.PersistentList` | yes, not yet filed | reader macros' lists |
| JR-22 | `(class (read-string "{:a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8 :i 9}"))` | `clojure.lang.PersistentHashMap`: past 8 entries, `RT.map` | `clojure.lang.PersistentArrayMap`, in the order written | yes, not yet filed | a map past 8 entries |
| JR-23 | `(read-string {:read-cond :preserve} "#?(:cljs #inst \"bad\" :clj 1)")` | `#?(:cljs #inst "bad" :clj 1)`: a tag inside a preserved conditional is a `TaggedLiteral` | error, `Unrecognized date/time syntax: bad`: a known tag is read | yes, not yet filed | a tag in a preserved conditional |
| JR-24 | `(read-string "#(f %a/b)")`, likewise `%/a`, `%1/2`, `%foo/bar` | error, `arg literal must be %, %& or %integer` | `(fn* [] (f %a/b))` | yes, not yet filed | arg literals |
| JR-25 | `(meta (read (LineNumberingPushbackReader. (StringReader. "^:k ()"))))` | `{:k true, :line 1, :column 1}`: `MetaReader` places a seq | `{:k true}` | yes, not yet filed | positions |
| JR-26 | `(read (LineNumberingPushbackReader. (StringReader. "{:a 1\n :a 2}")))`, likewise a bad marker or a reserved feature on line 2 | error at line 2: a duplicate's closing delimiter, a marker's or a feature's own line | error at line 1, the form's | yes, not yet filed | a lowering error's line |
| JR-27 | `(read-string {:read-cond :allow} "#?(:no-such 1 \"bad\" 2)")` | error, `Feature should be a keyword: bad` | error, `EOF while reading` | yes, not yet filed | a lowering error's line |
| JR-28 | `(read-string "{:b 1 :a 2 :a 3 :b 4}")` | error, `Duplicate key: :b`: up to 8 entries `PersistentArrayMap.createWithCheck` names the first key written again later | error, `Duplicate key: :a`: the first key that repeats one, as in a bigger map or a set | yes, not yet filed | a duplicate's name |
| JR-29 | `(read-string "a/b/3")`, likewise `x//3`, `a/0`, `a/12`, `a/1b`, and a tag: `#a/b/3 x` | `a/b/3` in `a/b`, named `3`: a digit after the last `/` fails `symbolPat`, and `arraySymbolPat`, `([\D&&[^/:]].*)/([1-9])`, reads one digit as an array class of what is before it; any other digit-led name is `Invalid token` | `b/3` in `a`, cut at the first `/`, and every digit-led name a symbol; `a/::b/3` is `Invalid token`, where Clojure reads it in `a/::b` | yes, not yet filed | array-class symbols |
| JR-30 | `(read-string "#a: x")`, likewise `#/a x`, `#a/ x`, with `*default-data-reader-fn*` `tagged-literal` | error, `Invalid token: a:`: `readTagged` reads its tag with `read`, a symbol token | a `TaggedLiteral` tagged `a:`; `#/a` is tagged `a` in the namespace `""`, `#a/` the name `""` in `a` | yes, not yet filed | tags |

## The corpus (J5)

The vendored corpus is 658 files. Each is read by Jolt's reader and by the
clj guest, on Jolt, in both reading modes (`meme.vendor-cross-check-test`,
in the tier). The same 31 files are unreadable on both hosts (an
`::alias/kw` with no alias, a record literal under `*read-eval*` false).
Of the 627 left, 613 read alike.

JR-15, JR-16 and JR-17 are normalized away on Jolt, both sides to Jolt's
spelling, because each is a whole-file pattern and the forms are the same
otherwise. JR-18 and JR-19 are rows: the 15 files are listed, and each
must still diverge.

Where the toolkit leaves Clojure as well, the rows agree on Jolt. JR-5's
`\a-b` is the toolkit's M14, JR-7 its PARSE-9, and JR-6's `#nil` its
READ-13, in tooling forms.

## Jolt's additions

| Id | Input | Clojure | Jolt | To file | Rows |
|---|---|---|---|---|---|
| JX-1 | `(read-string "1_000")` | error | `1000`: digit separators | no | number tokens; the Jolt guest reads them |
| JX-2 | `(read-string "0_x52")` | error | `82`, though Jolt's CHANGELOG says a separator never touches the `0x` marker | filed: #2236 | the Jolt guest (`jolt-lang.api-test`) |

## The runtime

| Id | Input | Clojure | Jolt | To file | Rows |
|---|---|---|---|---|---|
| JH-1 | `(class 42N)` | `clojure.lang.BigInt` | `java.lang.Long`: one integer type | no | printer, values |
| JH-2 | `(read-string "{##NaN 1 ##NaN 2}")` | error, `Duplicate key: NaN`: one box is one key | `{##NaN 1, ##NaN 2}` | no | NaN keys, `find-duplicate` |
| JH-3 | `((default-data-readers 'inst) "2020-02-30")` | error, as `read-string` of `#inst "2020-02-30"` | `#inst "2020-03-01…"`, where Jolt's own `read-string` refuses it; `uuid` likewise takes `"x"` | filed: #2240 | G3 |
| JH-4 | `(.getName (class (->Dashed-Name 1)))` | `"user.Dashed-Name"` | `"user.Dashed_Name"`, and `pr-str` writes it so | no: Jolt's #2161, fixed after v0.8.34 | the printers' record tests |
| JH-5 | `(eval (list 'quote (java.util.ArrayList. [1 2])))` | `[1 2]` | error, `emit-quoted: unsupported quoted form` | filed: #2240 | constructor in a syntax-quote |
| JH-6 | `clojure.asm.ClassWriter` | a class | none: Jolt defines no JVM classes | no | class initialisation |
| JH-7 | `(defn f [] (f)) (f)` | `StackOverflowError` | never returns: Chez makes the tail call a loop | no | m1clj run (left out) |
| JH-8 | `(set! *warn-on-reflection* true) (fn [x] (.length x))` | `Reflection warning …` | nothing: no reflection | no | m1clj run (left out) |
| JH-9 | in a file being loaded, `(binding [*file* "/x/y.clj"] (eval '(defn f [])))`, then `(:file (meta #'f))` | `"/x/y.clj"` | the path of the file Jolt is loading; through `load-string`, `"/x/y.clj"` | filed: #2240 | m1clj run (left out) |
| JH-10 | `(class (int 1))`, and so `(class (:line (meta (read-string "(f x)"))))` through a `LineNumberingPushbackReader` | `java.lang.Integer` | `java.lang.Long`: one integer box, as JH-1. The toolkit boxes a position as `int` does, a `Long` there | no | positions |
