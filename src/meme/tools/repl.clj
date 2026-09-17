(ns meme.tools.repl
  "Generic interactive eval loop. Language-agnostic.
   All language-specific behavior is injected via opts:
     :split-units   — (fn [source opts] → [unit ...]) — purely syntactic
     :prepare-unit  — (fn [unit opts] → [form ...])   — runs inside the loop
     :run-fn        — (fn [source opts] → ctx-with-:forms) — legacy shorthand
     :expand-forms  — (fn [forms opts] → expanded-forms)
     :format-error  — (fn [exception input] → error-string)
     :eval          — eval function (default: clojure.core/eval)
     :read-line     — line reader fn (default: read-line)
     :banner        — REPL banner string
     :reader-opts   — opts map passed to the injected operations
     :prelude       — vector of forms to eval before REPL loop

   A caller supplies EITHER the two-operation pair or the single `:run-fn`.
   The pair is what lets a line's own `ns`/`require`/`alias` reach the forms
   typed after it on the SAME line; `:run-fn` is the batch shorthand, expressed
   below as one already-prepared unit — the same derivation
   `meme.tools.run/run-string` uses, so there is one loop here and not two.
   JVM/Babashka only."
  (:require [clojure.string :as str]))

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

(defn- print-error
  [e input format-error-fn]
  (let [msg (if format-error-fn
              (format-error-fn e input)
              (if (ex-message e)
                (ex-message e)
                (str "Error: " (pr-str e))))]
    (binding [*out* *err*] (println msg))))

(defn- incomplete?
  "Does this error mean \"keep reading\" rather than \"this input is wrong\"?"
  [e]
  (boolean (:incomplete (ex-data e))))

(defn- eval-unit-forms!
  "Expand and eval one unit's forms, printing each result. Returns true when
   the unit ran to completion, false when it raised — in which case the rest
   of the buffer is abandoned, as it was before and as `clojure.core/load` does."
  [forms expand-fn eval-fn reader-opts input format-error-fn]
  (try
    (doseq [form (expand-fn forms reader-opts)]
      (prn (eval-fn form)))
    true
    (catch Throwable e
      (print-error e input format-error-fn)
      false)))

(defn- process-buffer
  "Prepare and evaluate every unit of `input` from index `evaluated` on.

   Returns `{:state :incomplete :evaluated i}` when unit i needs more input —
   the caller reads another line and comes back with the same count — or
   `{:state :done}` when the buffer is finished or abandoned."
  [input evaluated reader-opts split-units prepare-unit expand-fn eval-fn
   format-error-fn]
  (let [split (try {:units (vec (split-units input reader-opts))}
                   (catch Throwable e {:error e}))]
    (cond
      (and (:error split) (incomplete? (:error split)))
      {:state :incomplete :evaluated evaluated}

      (:error split)
      (do (print-error (:error split) input format-error-fn) {:state :done})

      :else
      (let [units (:units split)]
        (loop [i evaluated]
          (if (>= i (count units))
            {:state :done}
            (let [prepared (try {:forms (prepare-unit (nth units i) reader-opts)}
                                (catch Throwable e {:error e}))]
              (cond
                (and (:error prepared) (incomplete? (:error prepared)))
                {:state :incomplete :evaluated i}

                (:error prepared)
                (do (print-error (:error prepared) input format-error-fn)
                    {:state :done})

                :else
                (if (eval-unit-forms! (:forms prepared) expand-fn eval-fn
                                      reader-opts input format-error-fn)
                  (recur (inc i))
                  {:state :done})))))))))

(defn- read-eval-input
  "Read one input — possibly spanning several lines — and evaluate it unit by
   unit, the way the file runner does.

   The loop carries a count of units already evaluated. On each new line the
   whole buffer is re-split (splitting is purely syntactic and consults no
   namespace state, which is what makes it safe to do before anything has
   run), and only units at or past that count are prepared and evaluated. A
   unit that `prepare-unit` accepted is closed, and appending text cannot
   change a closed unit's extent — only the final, unterminated unit can move,
   and it is never counted as evaluated.

   That is also why this is cheaper than the whole-buffer re-read it replaces:
   `prepare-unit` is what invokes data readers, and each unit is prepared
   exactly once no matter how many lines the input spans.

   Returns :eof at end of input, :done otherwise."
  [prompt read-line-fn reader-opts split-units prepare-unit expand-fn eval-fn
   format-error-fn]
  (print prompt)
  (flush)
  (loop [lines [] evaluated 0]
    (let [line (read-line-fn)]
      (if (nil? line)
        :eof
        (let [all-lines (conj lines line)
              input (str/join "\n" all-lines)]
          (if (and (= 1 (count all-lines)) (str/blank? input))
            :done
            (let [{:keys [state] :as outcome}
                  (process-buffer input evaluated reader-opts split-units
                                  prepare-unit expand-fn eval-fn format-error-fn)]
              (if (= :incomplete state)
                (do (print "  .. ")
                    (flush)
                    (recur all-lines (:evaluated outcome)))
                :done))))))))

(defn start
  "Start a REPL. All language-specific behavior injected via opts.
   opts:
     :split-units   — (fn [source opts] → [unit ...]); with :prepare-unit,
                      REQUIRED as a pair
     :prepare-unit  — (fn [unit opts] → [form ...]); runs inside the eval loop
     :run-fn        — (fn [source opts] → {:forms [...]}); legacy single-unit
                      shorthand, supply this OR the pair above
     :expand-forms  — REQUIRED (fn [forms opts] → expanded-forms)
     :format-error  — (fn [exception input] → error-string)
     :eval          — eval fn (default: eval)
     :read-line     — line reader fn (default: read-line)
     :banner        — banner string
     :reader-opts   — opts passed to the injected operations
     :prelude       — forms to eval before REPL loop"
  [opts]
  {:pre [(fn? (:expand-forms opts))
         (or (fn? (:run-fn opts))
             (and (fn? (:split-units opts)) (fn? (:prepare-unit opts))))]}
  (let [read-line-fn (or (:read-line opts) read-line)
        eval-fn (or (:eval opts) eval)
        run-fn (:run-fn opts)
        expand-fn (:expand-forms opts)
        format-error-fn (:format-error opts)
        reader-opts (or (:reader-opts opts) {})
        split-units (or (:split-units opts) (fn [src _opts] [src]))
        prepare-unit (or (:prepare-unit opts)
                         (fn [unit ropts] (:forms (run-fn unit ropts))))]
    ;; One frame around the prelude, the banner and the whole loop. An `ns`
    ;; typed at the prompt still persists across inputs — it is a `set!` of
    ;; the thread-local binding this frame establishes — but the caller's
    ;; namespace is restored when the REPL exits. Same contract as
    ;; `clojure.main/repl`.
    (binding [*ns* *ns*]
      (when-let [prelude (seq (:prelude opts))]
        (doseq [form (expand-fn prelude reader-opts)]
          (eval-fn form)))
      (when-let [banner (:banner opts)]
        (println banner))
      (loop []
        (let [ns-str (let [n (str (ns-name *ns*))]
                       (if (re-find #"^user-[0-9a-f]{8}-" n) "user" n))
              prompt (str ns-str "=> ")]
          (when-not (= :eof (read-eval-input prompt read-line-fn reader-opts
                                             split-units prepare-unit expand-fn
                                             eval-fn format-error-fn))
            (recur)))))))
