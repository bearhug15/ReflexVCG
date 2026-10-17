; The base lemmas: facts about the state model that hold of every condition.
;
; Each one is a lemma of the same name proved in ReflexLemmas.thy, so assuming it adds
; nothing Isabelle does not already know. They are a separate layer because quantified
; facts cost the solver time: a condition is first tried without them.

; substate_refl
(assert (forall ((s State)) (! (substate s s) :pattern ((substate s s)))))
; substate_trans
(assert (forall ((a State) (b State) (c State))
  (! (=> (and (substate a b) (substate b c)) (substate a c))
     :pattern ((substate a b) (substate b c)))))
; substate_asym
(assert (forall ((a State) (b State))
  (! (=> (and (substate a b) (substate b a)) (= a b)) :pattern ((substate a b) (substate b a)))))
; substate_total
(assert (forall ((a State) (b State) (s State))
  (! (=> (and (substate a s) (substate b s)) (or (substate a b) (substate b a)))
     :pattern ((substate a s) (substate b s)))))
; emptyState_substate
(assert (forall ((s State)) (! (substate emptyState s) :pattern ((substate emptyState s)))))
; toEnvNum_id
(assert (forall ((s State)) (! (= (toEnvNum s s) 0) :pattern ((toEnvNum s s)))))
; toEnvNum3
(assert (forall ((a State) (b State) (c State))
  (! (=> (and (substate a b) (substate b c)) (= (toEnvNum a c) (+ (toEnvNum a b) (toEnvNum b c))))
     :pattern ((toEnvNum a c) (substate a b) (substate b c)))))
; predEnv_substate
(assert (forall ((s State)) (! (substate (predEnv s) s) :pattern ((predEnv s)))))
; substate_eq_or_predEnv
(assert (forall ((a State) (b State))
  (! (=> (and (substate a b) (toEnvP a)) (or (= a b) (substate a (predEnv b))))
     :pattern ((substate a b) (predEnv b)))))
; toEnvNum and ltime are nats.
(assert (forall ((a State) (b State)) (! (>= (toEnvNum a b) 0) :pattern ((toEnvNum a b)))))
