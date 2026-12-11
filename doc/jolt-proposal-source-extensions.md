# Proposal to Jolt: source extensions for `require`

A draft for the Jolt project (doc/jolt-plan-2026-12-11.md, J6). **Not sent.** Sending waits on the owner's go (the plan's ninth boundary). Measured against Jolt v0.8.34.

## The problem

Some languages read to Clojure forms and are otherwise Clojure: their macros, namespaces and libraries are Clojure's. meme-clj's m1clj (`f(x y)` for `(f x y)`) and m2clj are two. On Jolt today such a file can be run, but not required:

- `meme run app.m1clj` reads it with the guest's reader and evaluates each form.
- `require` of a namespace whose source is `app/core.m1clj` cannot find it. Jolt's loader looks for `.jolt`, `.clj` and `.cljc`, and `require` does not go through `clojure.core/load`, so it cannot be intercepted there. On the JVM, meme intercepts `load`. Babashka has the same limit as Jolt.

So a project in such a language can have one file, not namespaces that require each other.

## What Jolt has already

Most of what this needs is in place:

- **The loader reads a file one top-level form at a time.** It reads a form from an offset of the source and gets back the form and where it ended. It evaluates the form, then reads the next one, so a file's `ns` takes effect before the forms below it are read.
- **The raw tier of `jolt.reader/set-dispatch-macro!` has the same contract:** `(fn [src i] [form end-index])`.
- **meme-clj's guests read one form from an offset in that shape** (`read-m1clj`, `read-m2clj`: `[form end]`, or nil when only trivia is left). Inline m1clj through the raw tier works today: `#~defn(sq [x] *(x x)) (sq 3)` loads to 9.

## The proposal

A registry of source extensions in `jolt.loader`, beside the dispatch table in `jolt.reader`:

```clojure
(jolt.loader/register-source-extension!
  ".m1clj"
  {:host ".clj"                      ; the extension it stands for: ".jolt", ".clj" or ".cljc"
   :read (fn [src i] [form end])})   ; nil when only whitespace, comments, discards are left

(jolt.loader/remove-source-extension! ".m1clj")
(jolt.loader/source-extensions)      ; => {".m1clj" {:host ".clj" :read …}}
```

1. **Search order.** Take Jolt's host extensions in its order: `.jolt`, `.clj`, `.cljc`. Within each, look for the registered extensions that stand for it first, then the host extension itself. With `.m1clj` (for `.clj`) and `.m1cljc` (for `.cljc`) registered, a namespace resolves in this order:

   `.jolt`, `.m1clj`, `.clj`, `.m1cljc`, `.cljc`

   A guest source beats its own host's file, but a native `.clj` beats a guest `.m1cljc`, as `.clj` beats `.cljc` today. This is the rule meme-clj's loader follows on the JVM, so one project resolves the same way on both. It holds on every root, jars and embedded roots included, as `ldr-source-exts` does today.

2. **Reading.** For a file with a registered extension, the per-form loop calls `:read` where it calls Jolt's reader, with the same bindings: `*ns*`, `*file*`, `*source-path*`, the load wrap. It is called after the previous form has been evaluated, so `ns`, `require` and `alias` take effect before the next form is read. That matters for `::kw` and syntax-quote. `nil` ends the file.

3. **Positions.** The forms carry `{:line :column}` of the whole file, as Jolt's reader gives them. That is what `def`'s `:line` comes from. A read error is an exception with `:line` and `:col` in its ex-data, and Jolt reports it at that position of the file, as for its own reader's errors.

4. **Everything else as for the host extension**:
   - `*file*` and `*source-path*`;
   - var `:file` metadata;
   - `load-file` of a path with a registered extension;
   - the AOT cache, keyed on the source text as now;
   - `jolt build`, which loads the app from source;
   - the `#?` rule of the host extension. The reader function decides, since it knows its `:host`: meme reads `.m1clj` with reader conditionals refused and `.m1cljc` with them allowed.

   `data_readers.*` and `clojure.edn` are not affected.

5. **Registration is process-wide**, as `set-dispatch-macro!` is. A program registers before it requires a namespace in the language. For an entry point that is itself in the language (`jolt -M -m app.core`, with `app/core.m1clj`), something must register earlier. One way is a key in `deps.edn` naming a var:

   ```clojure
   {:jolt/source-extensions {".m1clj"  meme.jolt.loader/m1clj
                             ".m1cljc" meme.jolt.loader/m1cljc}}
   ```

   Jolt requires the var's namespace the first time a lookup reaches the extension. Whether this belongs in `deps.edn`, and under what key, is the maintainers' call.

## What meme-clj would ship

An adapter in meme-clj's `jolt-host/` (a `.jolt` file: Jolt-only code lives only there). Roughly:

```clojure
(ns meme.jolt.loader
  (:require [jolt.loader :as loader]
            [m1clj-lang.api :as m1clj]
            [meme.tools.clj.run :as run]))

(def ^:private eval-opts
  {:mode :eval
   :resolve-keyword run/default-resolve-keyword
   :resolve-symbol run/default-resolve-symbol})

(def m1clj  {:host ".clj"  :read #(m1clj/read-m1clj %1 %2 eval-opts)})
(def m1cljc {:host ".cljc" :read #(m1clj/read-m1clj %1 %2 (assoc eval-opts :read-cond :allow))})

(defn install! []
  (loader/register-source-extension! ".m1clj" m1clj)
  (loader/register-source-extension! ".m1cljc" m1cljc))
```

m2clj is the same. The readers are host-neutral and already run on Jolt: meme-clj's Jolt tier (1,476 tests) runs them there.

## Alternatives considered

- **Intercepting `clojure.core/load`**, as meme does on the JVM. `require` on Jolt does not call it.
- **Transpiling to `.clj` first** (`meme transpile`). This works today. The `.clj` files then become the source the cache and the errors name, and they must be kept in step.
- **A raw reader macro at the top of each file.** It reads one form, and needs the file to begin in Clojure. It cannot make `require` find the file.

## Not asked

No change to Jolt's reader, to `.jolt`, or to how `.clj` and `.cljc` resolve when nothing is registered. With nothing registered, everything reads as before.

## Questions for the maintainers

1. Is `jolt.loader` the right home, or `jolt.reader` beside the dispatch table?
2. Should `:read` get the file's path, or a context map, as well as `[src i]`? meme does not need either. A reader that picks rules by file might.
3. Should registration have the `deps.edn` route (point 5)? If so, which key?
4. Should the AOT cache key take the reader into account, or is the source text enough? meme's readers are pure functions of the text, but a registered reader need not be.

---

meme-clj is MIT-licensed. Nothing in this proposal or in meme-clj is taken from Jolt's source. The behaviour cited was measured by running Jolt.
