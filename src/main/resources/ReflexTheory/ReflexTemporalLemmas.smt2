; The step lemmas of ReflexTemporal.thy, each proved there under the same name: how an
; operator stated at the end of a cycle is made of the same operator where the cycle began.
; With them a solver carries an operator across a cycle in one rewrite, instead of
; instantiating the quantifiers it stands for.
;
; Each step lemma is triggered only by the operator applied to a toEnv term - the end of the
; cycle a condition describes. Triggered by any application, a lemma that rewrites an
; operator at s into the same operator at predEnv s would fire again on that, and again,
; down a history nothing bounds: a matching loop, which cost conditions that proved without
; these lemmas at all. The boundary a cycle starts from is reached through Always_here.

; Always_here
(assert (forall ((G Pred1) (Q Pred1) (s State))
  (! (=> (and (Always G Q s) (toEnvP s) (holds1 G s)) (holds1 Q s))
     :pattern ((Always G Q s)))))

; Always_step
(assert (forall ((G Pred1) (Q Pred1) (x State))
  (! (= (Always G Q (toEnv x))
        (and (=> (holds1 G (toEnv x)) (holds1 Q (toEnv x))) (Always G Q (predEnv (toEnv x)))))
     :pattern ((Always G Q (toEnv x))))))

; Previously_Env_step
(assert (forall ((P Pred1) (x State))
  (! (= (Previously Env P (toEnv x))
        (and (toEnvP (predEnv (toEnv x))) (holds1 P (predEnv (toEnv x)))))
     :pattern ((Previously Env P (toEnv x))))))

; PrevState_Env_step
(assert (forall ((x State))
  (! (=> (toEnvP (predEnv (toEnv x))) (= (PrevState Env (toEnv x)) (predEnv (toEnv x))))
     :pattern ((PrevState Env (toEnv x))))))

; Once_Env_step
(assert (forall ((P Pred1) (x State))
  (! (= (Once Env P (toEnv x)) (or (holds1 P (toEnv x)) (Once Env P (predEnv (toEnv x)))))
     :pattern ((Once Env P (toEnv x))))))

; Cooldown_Env_step (T - u on nat stops at zero)
(assert (forall ((u Int) (w0 State) (P Pred1) (T Int) (x State))
  (! (=> (and (>= u 0) (>= T 0))
         (= (Cooldown Env u w0 P T (toEnv x))
            (or (and (substate w0 (toEnv x)) (holds1 P (toEnv x)) (< 0 T))
                (Cooldown Env u w0 P (natMinus T u) (predEnv (toEnv x))))))
     :pattern ((Cooldown Env u w0 P T (toEnv x))))))

; During_Env_step
(assert (forall ((w0 State) (P Pred1) (F Pred2) (M Pred2) (x State))
  (! (=> (and (During Env w0 P F M (predEnv (toEnv x)))
              (=> (and (substate w0 (toEnv x)) (holds1 P (toEnv x))) (holds2 M (toEnv x) (toEnv x)))
              (forall ((r1 State))
                (=> (and (substate w0 r1) (substate r1 (predEnv (toEnv x))) (toEnvP r1) (holds1 P r1)
                         (forall ((r2 State)) (=> (and (substate r1 r2) (not (= r1 r2)) (substate r2 (predEnv (toEnv x))) (toEnvP r2))
                                                  (not (holds2 F r1 r2))))
                         (not (holds2 F r1 (toEnv x))))
                    (holds2 M r1 (toEnv x)))))
         (During Env w0 P F M (toEnv x)))
     :pattern ((During Env w0 P F M (toEnv x))))))
