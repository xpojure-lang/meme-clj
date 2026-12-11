# Issues for Jolt

Five issues for <https://github.com/jolt-lang/jolt>, from the "yes" rows of
`jolt-gaps.md`. **Filed on 2026-12-11**, on the user's go
(`jolt-plan-2026-12-11.md`, rule 9), as written here:
[#2236](https://github.com/jolt-lang/jolt/issues/2236) (1),
[#2237](https://github.com/jolt-lang/jolt/issues/2237) (2),
[#2238](https://github.com/jolt-lang/jolt/issues/2238) (3),
[#2239](https://github.com/jolt-lang/jolt/issues/2239) (4),
[#2240](https://github.com/jolt-lang/jolt/issues/2240) (5).

How they were checked, 2026-12-11:

- Every row was run again that day: jolt v0.8.34 (Homebrew, macOS aarch64)
  against Clojure 1.12.8 on JDK 25.
- None is in Jolt's `test/conformance/known-divergences.edn`, the list of
  differences Jolt keeps on purpose.
- None is in Jolt's 406 issues, open or closed, or in the 74 pull requests
  merged since v0.8.34.
- Two rows were fixed on Jolt's main after v0.8.34 and are left out: JR-4's
  `36rZZN` (#2171) and JH-4 (#2161). JR-11 is left out too: #2161 makes both
  spellings of a record's class name resolve, on purpose.
- Jolt's main was not built. #2172 changed radix reading after v0.8.34, so
  issue 1 says its radix rows were measured on v0.8.34.

The form follows Jolt's own reports of JVM differences (#2045, #2173): one
issue per area, a table, then a note on each row.

---

## 1. Number and token reading

**Title:** Reader: eight number and token spellings the JVM refuses or reads otherwise

**Body:**

Found while running a Clojure reader's test suite on jolt, with jolt's
reader as the oracle (<https://github.com/xpojure-lang/meme-clj>). Measured on
jolt v0.8.34 against Clojure 1.12.8 on JDK 25. None is in
`known-divergences.edn`, and I found no issue for any of them.

| # | Form | JVM | jolt v0.8.34 |
|---|------|-----|--------------|
| 1 | `(read-string "1#")` | `1` | `10.0` |
| 2 | `(read-string "[1%]")` | `[1 %]` | throws `Invalid number: 1%` |
| 3 | `(read-string "0x1F.")` | throws `Invalid number: 0x1F.` | `31.0` |
| 4 | `(read-string "08N")` | throws `Invalid number: 08N` | `8` |
| 5 | `(read-string "[\\12]")`, `(read-string "[\\a-b]")` | throws `Unsupported character: \12`, `\a-b` | `[\1 2]`, `[\a -b]` |
| 6 | `(read-string ":a/1")` | throws `Invalid token: :a/1` | `:a/1` |
| 7 | `(read-string "010r10")`, `"1e1r1"`, `"01e1r0"` | throws `Invalid number` | `10`, `1`, `0` |
| 8 | `(read-string "0_x52")` | throws `Invalid number: 0_x52` | `82` |

Notes:

1. The JVM ends a number token at any macro character, `#` included, so
   `1#` is `1` and then a dispatch. jolt reads R4RS's `#` digit placeholder,
   and `1#` is `10.0`. In `[1#]` the JVM throws, and jolt reads `[10.0]`.
2. The same rule: `%` ends the number on the JVM.
3. A hex literal with a trailing dot reads as a double.
4. `08` throws on both. `08N` reads as `8` on jolt. This is not the radix
   `N` suffix `known-divergences.edn` documents (`2r1010N`), because there is
   no radix here.
5. The JVM reads a character token up to the next terminator and refuses it
   whole. jolt ends the character after one letter and reads the rest as a
   new form, so a typo becomes two forms with no error.
6. The JVM refuses a keyword whose name, after the namespace, starts with a
   digit.
7. The JVM's radix pattern takes the base as `[1-9][0-9]?`. jolt reads the
   base as any number: `010`, or the double `1e1`. Measured on v0.8.34;
   #2172 changed radix reading since.
8. The 0.7.28 entry for digit separators (#389) says an underscore never
   sits "against the sign, the `0x` / `NrDDD` radix marker", and `0x_52`
   throws as it says. `0_x52`, with the underscore before the `x`, reads as
   `82`.

---

## 2. Syntax-quote

**Title:** Syntax-quote: dotted and class names qualified otherwise than on the JVM, and `^:once` dropped

**Body:**

Found while running a Clojure reader's test suite on jolt, with jolt's
reader as the oracle (<https://github.com/xpojure-lang/meme-clj>). Measured on
jolt v0.8.34 against Clojure 1.12.8 on JDK 25. None is in
`known-divergences.edn`, and I found no issue for any of them.

| # | Form | JVM | jolt v0.8.34 |
|---|------|-----|--------------|
| 1 | ``(read-string "`s/String.")``, after `(require '[clojure.string :as s])` | `(quote s/String.)` | `(quote clojure.string/String.)` |
| 2 | ``(read-string "`foo.bar")`` | `(quote foo.bar)` | `(quote user/foo.bar)` |
| 3 | ``(read-string "`(^:once fn* [])")`` | `(clojure.core/seq (clojure.core/concat (clojure.core/list (clojure.core/with-meta (quote fn*) …)) …))` | `(clojure.core/seq (clojure.core/concat (clojure.core/list (quote fn*)) …))` |
| 4 | ``(read-string "`File")``, ``(read-string "`Locale/getDefault")``, nothing imported | `(quote user/File)`, `(quote Locale/getDefault)` | `(quote java.io.File)`, `(quote java.util.Locale/getDefault)` |

Notes:

1. A symbol that ends in `.` names a constructor. The JVM's syntax-quote
   leaves it as written; jolt expands the alias.
2. The JVM takes a name with a `.` in it, and no namespace, for a class, and
   leaves it unqualified. jolt qualifies it to the current namespace.
3. The `^:once` metadata on `fn*` is dropped. On the JVM it tells the
   compiler that the fn runs once, so the fn may clear what it closes over:
   `lazy-seq` and `delay` expand to it. A macro that syntax-quotes
   `(^:once fn* …)` loses the hint. A program that walks the expansion
   sees the difference too.
4. The JVM imports only `java.lang` by default, so a bare `File` in a
   syntax-quote is qualified to the current namespace. jolt resolves it to
   `java.io.File`, though `(resolve 'File)` is nil on both. A macro written
   on jolt can then expand to something else on the JVM.

---

## 3. `#()` parameters

**Title:** `#()` misses a `%` in metadata, under `#_`, and in a preserved `#?`

**Body:**

Found while running a Clojure reader's test suite on jolt, with jolt's
reader as the oracle (<https://github.com/xpojure-lang/meme-clj>). Measured on
jolt v0.8.34 against Clojure 1.12.8 on JDK 25. None is in
`known-divergences.edn`, and I found no issue for any of them.

| # | Form | JVM | jolt v0.8.34 |
|---|------|-----|--------------|
| 1 | `(meta (#(identity ^{:k %} []) 5))` | `{:k 5}` | throws `Unable to resolve symbol: % in this context` |
| 2 | `(#(vector %1 #_%&) 1 2 3)` | `[1]` | throws `Wrong number of args (3)` |
| 3 | `(read-string {:read-cond :preserve} "#(#?(:clj (f %)))")` | `(fn* [p1__N#] (#?(:clj (f p1__N#))))` | `(fn* [] (#?(:clj (f %))))` |

Notes:

1. The JVM's `#()` reader records a parameter when it reads the `%`,
   wherever the `%` is: in metadata as well.
2. That includes a form `#_` discards: `#_%&` makes the fn take any number
   of arguments, and ignore those it does not name. Code that uses this
   compiles on the JVM and fails to compile on jolt.
3. With `:read-cond :preserve`, a `%` inside the kept `#?` still counts as
   a parameter on the JVM. jolt reads the fn with no parameters.

---

## 4. Constructor literals and record literals

**Title:** `#java.util.Date[0]` fails, and a record literal takes a non-keyword key

**Body:**

Found while running a Clojure reader's test suite on jolt, with jolt's
reader as the oracle (<https://github.com/xpojure-lang/meme-clj>). Measured on
jolt v0.8.34 against Clojure 1.12.8 on JDK 25. Neither is in
`known-divergences.edn`, and I found no issue for either.

| # | Form | JVM | jolt v0.8.34 |
|---|------|-----|--------------|
| 1 | `(read-string "#java.util.Date[0]")` | `#inst "1970-01-01T00:00:00.000-00:00"` | throws `attempt to apply non-procedure … Unbound: #'java.util/->Date` |
| 2 | `(defrecord R [a])`, then `(read-string "#user.R{\"a\" 1}")` | throws `Unreadable defrecord form: key must be of type clojure.lang.Keyword, got a` | `#user.R{:a nil, "a" 1}` |

Notes:

1. On the JVM, `#Class[args]` calls a constructor of any class. jolt takes
   the literal for a record's and looks for `java.util/->Date`, so the
   literal fails even for a class jolt provides: `(java.util.Date. 0)` works.
2. On the JVM, a record literal's keys must be keywords. jolt accepts a
   string key: the field `:a` is nil and `"a"` becomes an extra key.

---

## 5. Runtime: data readers, quoted objects, `*file*`

**Title:** `default-data-readers` accepts what the reader refuses; `eval` of a quoted host object; `*file*` bound around `eval` in a loaded file

**Body:**

Found while running a Clojure test suite on jolt
(<https://github.com/xpojure-lang/meme-clj>). Measured on jolt v0.8.34
against Clojure 1.12.8 on JDK 25. None is in `known-divergences.edn`, and I
found no issue for any of them.

| # | Form | JVM | jolt v0.8.34 |
|---|------|-----|--------------|
| 1 | `((default-data-readers 'inst) "2020-02-30")` | throws `failed: (<= 1 days (days-in-month months (leap-year? years)))` | `#inst "2020-03-01T00:00:00.000-00:00"` |
| 1 | `((default-data-readers 'uuid) "x")` | throws `Invalid UUID string: x` | `#uuid "x"` |
| 2 | `(eval (list 'quote (java.util.ArrayList. [1 2])))` | `[1 2]` | throws `emit-quoted: unsupported quoted form [1 2]` |
| 3 | In a file being loaded: `(binding [*file* "/x/y.clj"] (eval '(defn f [])))`, then `(:file (meta #'f))` | `"/x/y.clj"` | the path of the file being loaded |

Notes:

1. jolt's own reader refuses both: `(read-string "#inst \"2020-02-30\"")`
   throws `Unrecognized date/time syntax`, and so do `clojure.edn/read-string`
   and `clojure.instant/read-instant-date`. Only the functions in
   `default-data-readers` take them, so code that calls one directly, or
   passes the map to a reader of its own, gets a day that does not exist
   moved into the next month, and a uuid that is not one.
2. A macro or `eval` that embeds a host object in quoted code works on the
   JVM, which evaluates it to an equal object. `(java.util.Date. 0)` works on
   jolt; quoting a list object is what fails.
3. The binding only goes unseen while jolt is loading a file. Through
   `load-string`, jolt answers `"/x/y.clj"`, as the JVM does. So code that
   evaluates under a bound `*file*` gets a different `:file` depending on
   whether it runs from a file or from a string.
