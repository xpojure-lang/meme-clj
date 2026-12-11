(ns meme.tools.repl
  "The host's REPL — `clojure.main/repl` — with a guest reader. Language-
   agnostic.

   The loop, `*1` `*2` `*3` `*e`, the thread bindings an `ns` or a `set!`
   typed at the prompt lands in, and the printing of an evaluation error are
   the host's. What is supplied here is the `:read`: it takes lines until the
   input is complete, and hands the loop one form at a time.

   All language-specific behavior is injected via opts:
     :split-units   — (fn [source opts] → [unit ...]) — purely syntactic
     :prepare-unit  — (fn [unit opts] → [form ...])   — runs inside the loop
     :run-fn        — (fn [source opts] → ctx-with-:forms) — legacy shorthand
     :expand-forms  — (fn [forms opts] → expanded-forms)
     :format-error  — (fn [exception input] → error-string), for an error
                      raised while READING; evaluation errors are printed
                      by the host
     :eval          — eval function (default: clojure.core/eval)
     :read-line     — line reader fn (default: read-line)
     :banner        — REPL banner string
     :reader-opts   — opts map passed to the injected operations
     :prelude       — vector of forms to eval before REPL loop

   A caller supplies EITHER the two-operation pair or the single `:run-fn`.
   The pair is what lets a line's own `ns`/`require`/`alias` reach the forms
   typed after it on the SAME line; `:run-fn` is the batch shorthand, expressed
   below as one already-prepared unit — the same derivation
   `meme.tools.run/run-string` uses.
   JVM/Babashka only."
  (:require [clojure.main :as main]
            [clojure.string :as str]))

(defn input-state
  "Returns :complete, :incomplete, or :invalid for the given input string.
   run-fn: (fn [source opts] → ctx-with-:forms)"
  ([s run-fn] (input-state s run-fn nil))
  ([s run-fn opts]
   (try
     (run-fn s opts)
     :complete
     (catch Throwable e
       (if (:incomplete (ex-data e))
         :incomplete
         :invalid)))))

(defn- incomplete?
  "Does this error mean \"keep reading\" rather than \"this input is wrong\"?"
  [e]
  (boolean (:incomplete (ex-data e))))

;; ---------------------------------------------------------------------------
;; The guest `:read`
;; ---------------------------------------------------------------------------
;;
;; `clojure.main/repl` calls `:read` for ONE form, evaluates it, and calls
;; again. Between two calls the form just returned has been evaluated, which
;; is what makes the reader incremental without a loop of its own: a unit is
;; prepared — lowered, its `::kw` and syntax-quotes resolved, its data readers
;; called — only when the loop asks for it, after everything typed before it
;; has run.
;;
;; The state is the input being consumed:
;;   :lines     the lines of the current input
;;   :input     the same, joined — what an error is shown against
;;   :units     the input split into top-level units; re-split on each line
;;   :i         units below this index are done with
;;   :forms     forms of unit i-1 the loop has not taken yet
;;   :prompted? the loop has printed a prompt nothing has answered yet
;;   :read-error the last error raised here, so `:caught` can tell it from
;;              an evaluation error; :error-input is the input it was in
;;   :scan      what the guest's `:scan-step` has made of the input so far
;;   :pending   the error the unfinished last unit gave when it was prepared
;;
;; A unit that was prepared is closed: appending a line cannot change where
;; it ends, only the last, unfinished unit can move. So `:i` survives a
;; re-split, and each unit is prepared exactly once however many lines the
;; input spans.
;;
;; The unfinished last unit is prepared once, when it first appears, so an
;; error on that line is shown at once, as the host's REPL shows it. Then,
;; while the guest's scan says the last unit stayed open through a line — a
;; delimiter, a string — the line is only appended: nothing before the last
;; unit can change, and the last unit cannot be finished. A line that closes
;; it is split again, even one that opens another unit after it. Re-splitting and preparing
;; it on every line made a form of n lines cost n² (500 lines: 28.7 s on
;; Babashka). Without a scan the input is split, and the last unit
;; prepared, on every line.

(def ^:private fresh
  {:lines [] :input "" :units [] :i 0 :forms [] :prompted? false
   :read-error nil :error-input nil :scan nil :pending nil})

(defn- drained?
  "Nothing of the current input is left to read or to hand over."
  [{:keys [forms units i]}]
  (and (empty? forms) (>= i (count units))))

(defn- guest-read
  [{:keys [read-line-fn split-units prepare-unit reader-opts scan-step scan-open?]} state]
  (letfn [(abandon! []
            (swap! state merge (select-keys fresh [:lines :units :i :forms :scan :pending])))
          (fail! [e]
            ;; With the input it was read from: the error may be shown again
            ;; later — `throw(*e)` — when the input is another (P4-R11).
            (swap! state assoc :read-error e :error-input (:input @state))
            (throw e))
          (add-line!
            ;; Append a line and re-split. Returns nil, or the error that says
            ;; the text cannot be split yet, or is still unfinished; throws
            ;; what the splitter refuses, abandoning the input.
            [line]
            (let [{old-lines :lines old-scan :scan pending :pending} @state
                  lines (conj old-lines line)
                  input (str/join "\n" lines)
                  scan (when scan-step
                         (scan-step old-scan (if (seq old-lines) (str "\n" line) line)))]
              (swap! state assoc :lines lines :input input :scan scan)
              (if (and pending scan-step (scan-open? scan))
                ;; Still open: the last unit is unfinished as it was.
                pending
                (let [split (try {:units (vec (split-units input reader-opts))}
                                 (catch Throwable e {:error e}))]
                  (cond
                    (:units split) (do (swap! state assoc :units (:units split) :pending nil) nil)
                    (incomplete? (:error split)) (:error split)
                    :else (do (abandon!) (fail! (:error split))))))))
          (continue!
            ;; The input is unfinished — `e` says how: take lines until it
            ;; splits. When there are no more, the input ends inside a form,
            ;; and that is `e`, reported as both hosts report it (P4-R11).
            [e]
            (print "  .. ")
            (flush)
            (if-let [line (read-line-fn)]
              (when-let [e (add-line! line)] (recur e))
              (do (abandon!) (fail! e))))]
    (fn [request-prompt request-exit]
      (loop []
        (let [{:keys [forms units i prompted?]} @state]
          (cond
            (seq forms)
            (do (swap! state update :forms subvec 1)
                (first forms))

            (< i (count units))
            (let [r (try {:forms (vec (prepare-unit (nth units i) reader-opts))}
                         (catch Throwable e {:error e}))]
              (cond
                (:forms r)
                (do (swap! state assoc :forms (:forms r) :i (inc i))
                    (recur))

                (incomplete? (:error r))
                (do (swap! state assoc :pending (:error r))
                    (continue! (:error r))
                    (recur))

                ;; This unit is wrong; the ones after it are still read, as
                ;; the host's REPL reads on after a reader error.
                :else
                (do (swap! state assoc :i (inc i))
                    (fail! (:error r)))))

            ;; The input is used up, and the loop has not prompted since: it
            ;; yielded nothing to evaluate (`#_x`), or ended in an error.
            (not prompted?)
            (do (abandon!)
                request-prompt)

            :else
            (let [line (read-line-fn)]
              (abandon!)
              (swap! state assoc :prompted? false)
              (cond
                (nil? line) request-exit
                (str/blank? line) request-prompt
                :else (do (when-let [e (add-line! line)] (continue! e))
                          (recur))))))))))

(defn- guest-caught
  "An error raised while reading is shown against the input, by the lang's
   `:format-error`. Anything else was raised by evaluation and is the host's
   to print (`clojure.main/repl-caught`)."
  [format-error-fn state]
  (fn [e]
    (let [{:keys [read-error error-input]} @state]
      ;; `e`, or what it wraps: under Babashka an exception thrown by the
      ;; `:read` arrives inside SCI's own, and matched on `e` alone every
      ;; reader error there was printed as an evaluation error.
      (if (and format-error-fn read-error
               (some #(identical? % read-error) (take-while some? (iterate ex-cause e))))
        (binding [*out* *err*] (println (format-error-fn read-error error-input)))
        (main/repl-caught e)))))

(defn start
  "Start a REPL: `clojure.main/repl`, reading the guest's syntax.
   All language-specific behavior injected via opts.
   opts:
     :split-units   — (fn [source opts] → [unit ...]); with :prepare-unit,
                      REQUIRED as a pair
     :prepare-unit  — (fn [unit opts] → [form ...]); runs when the loop asks
                      for the unit's forms, after what precedes it has run
     :run-fn        — (fn [source opts] → {:forms [...]}); legacy single-unit
                      shorthand, supply this OR the pair above
     :expand-forms  — REQUIRED (fn [forms opts] → expanded-forms), for the
                      prelude and for what a `:run-fn` returns
     :format-error  — (fn [exception input] → error-string), for an error
                      raised while reading
     :eval          — eval fn (default: eval)
     :read-line     — line reader fn (default: read-line)
     :banner        — banner string
     :reader-opts   — opts passed to the injected operations
     :prelude       — forms to eval before the first prompt
     :scan-step     — optional (fn [scan text] → scan), `scan` nil at the
                      start of an input: what is open after `text`, the
                      input so far being carried across lines
     :scan-open?    — with :scan-step: (fn [scan] → bool), true only when
                      the last text scanned finished no unit — a delimiter
                      or string open before it stayed open throughout.
                      Never true when one could be finished: the loop then
                      holds it back, or waits for a line it does not need

   From the host, as in any `clojure.main/repl`: `*1`, `*2`, `*3` and `*e`;
   a frame of thread bindings, so an `ns` or a `set!(*warn-on-reflection* …)`
   typed at the prompt holds for the session and ends with it; and after an
   error, the rest of the line is still read and evaluated."
  [opts]
  {:pre [(fn? (:expand-forms opts))
         (or (fn? (:run-fn opts))
             (and (fn? (:split-units opts)) (fn? (:prepare-unit opts))))]}
  (let [eval-fn (or (:eval opts) eval)
        run-fn (:run-fn opts)
        expand-fn (:expand-forms opts)
        reader-opts (or (:reader-opts opts) {})
        state (atom fresh)]
    (when-let [banner (:banner opts)]
      (println banner))
    (apply main/repl
      ;; `:init` is always given: Babashka's default one prints Babashka's
      ;; banner under the guest's (D-6).
      :init (fn []
              (doseq [form (expand-fn (:prelude opts) reader-opts)]
                (eval-fn form)))
      :read (guest-read {:read-line-fn (or (:read-line opts) read-line)
                         :split-units (or (:split-units opts) (fn [src _opts] [src]))
                         ;; A `:run-fn` returns what a reader makes; the
                         ;; pair's units are prepared for `eval` already.
                         :prepare-unit (or (:prepare-unit opts)
                                           (fn [unit ropts]
                                             (expand-fn (:forms (run-fn unit ropts)) ropts)))
                         :reader-opts reader-opts
                         :scan-step (:scan-step opts)
                         :scan-open? (:scan-open? opts)}
                        state)
      :need-prompt #(drained? @state)
      :prompt (fn []
                (swap! state assoc :prompted? true)
                (print (str (ns-name *ns*) "=> ")))
      :caught (guest-caught (:format-error opts) state)
      ;; `:eval` only when the caller has one. Under Babashka the host's own
      ;; evaluator is the only one that sees the loop's `*1` and `*e`: handed
      ;; even `clojure.core/eval`, `inc(*1)` is an NPE again (M25).
      (when-let [e (:eval opts)] [:eval e]))))
