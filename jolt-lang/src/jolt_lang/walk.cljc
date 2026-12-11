(ns jolt-lang.walk
  "A bottom-up walk of a `Clj*` AST that reaches discarded forms too.

   A `#_` form is trivia, not a child: it hangs on the node after it, on a
   close delimiter, or on the root. The reader still reads it, as Clojure's
   does, so what Jolt adds is read there too: a `#$` under `#_` expands,
   and a separated number under `#_` is converted."
  (:require [meme.tools.clj.ast.nodes :as nodes]))

(declare postwalk)

(defn- walk-trivia [entries f]
  (if (some #(= :discard (:type %)) entries)
    (mapv #(if (= :discard (:type %)) (update % :node postwalk f) %) entries)
    entries))

(defn postwalk
  "`f` applied to every node of `ast`, children and discarded forms first."
  [ast f]
  (let [cs (nodes/children ast)
        ast (if (seq cs) (nodes/rebuild ast (mapv #(postwalk % f) cs)) ast)
        ast (reduce (fn [node k]
                      (if (seq (get node k)) (update node k walk-trivia f) node))
                    ast
                    [:trivia :close-trivia :trailing-trivia])]
    (f ast)))
