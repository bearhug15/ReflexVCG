; ReflexTemporal.thy in SMT-LIB: the temporal operators as predicates over the state.
;
; A condition an operator reads is a function of states in Isabelle. SMT-LIB is first order,
; so a condition is a value of Pred1 (read at one state) or Pred2 (read at a window's start
; and a state), applied through holds1 and holds2; each lambda a formula hands an operator
; becomes a function of what it captures, defined by an axiom of its own. Isabelle's
; functions are one interpretation of these sorts, so the definitions below, and the lemmas
; proved about them, hold here.
;
; Each operator is declared and given its definition as an axiom triggered by the operator
; applied: the solver unfolds an operator where it meets one, rather than everywhere.

(declare-datatypes ((Scale 0)) (((Env) (Loop (loopEntry State) (loopName String)))))

(define-fun boundary ((c Scale) (s State)) Bool
  (match c ((Env (toEnvP s)) ((Loop t0 k) (or (= s t0) (toLoopP k s))))))
(define-fun floorOf ((c Scale)) State
  (match c ((Env emptyState) ((Loop t0 k) t0))))

(define-fun scaleNum ((c Scale) (a State) (b State)) Int
  (match c ((Env (toEnvNum a b)) ((Loop t0 k) (toLoopNum k a b)))))

(declare-sort Pred1 0)
(declare-sort Pred2 0)
(declare-fun holds1 (Pred1 State) Bool)
(declare-fun holds2 (Pred2 State State) Bool)

(define-fun Adj ((c Scale) (a State) (b State)) Bool
  (and (and (and (substate a b) (not (= a b))) (boundary c a))
       (forall ((x State)) (=> (and (and (substate a x) (not (= a x))) (and (substate x b) (not (= x b))))
                               (not (boundary c x))))))

(declare-fun Previously (Scale Pred1 State) Bool)
(assert (forall ((c Scale) (P Pred1) (s State))
  (! (= (Previously c P s) (exists ((a State)) (and (substate (floorOf c) a) (Adj c a s) (holds1 P a))))
     :pattern ((Previously c P s)))))

(declare-fun Next (Scale Pred1 State) Bool)
(assert (forall ((c Scale) (P Pred1) (s State))
  (! (= (Next c P s) (exists ((a State)) (and (Adj c s a) (holds1 P a))))
     :pattern ((Next c P s)))))

(declare-fun Once (Scale Pred1 State) Bool)
(assert (forall ((c Scale) (P Pred1) (s State))
  (! (= (Once c P s) (exists ((a State)) (and (substate (floorOf c) a) (substate a s) (boundary c a) (holds1 P a))))
     :pattern ((Once c P s)))))

(declare-fun During (Scale State Pred1 Pred2 Pred2 State) Bool)
(assert (forall ((c Scale) (w0 State) (P Pred1) (F Pred2) (M Pred2) (s State))
  (! (= (During c w0 P F M s)
        (forall ((r1 State))
          (=> (and (substate w0 r1) (substate r1 s) (boundary c r1) (holds1 P r1))
              (=> (forall ((r2 State)) (=> (and (substate r1 r2) (not (= r1 r2)) (substate r2 s) (boundary c r2))
                                           (not (holds2 F r1 r2))))
                  (forall ((r3 State)) (=> (and (substate r1 r3) (substate r3 s) (boundary c r3))
                                           (holds2 M r1 r3)))))))
     :pattern ((During c w0 P F M s)))))

(declare-fun On (Scale State Pred1 Pred2 State) Bool)
(assert (forall ((c Scale) (w0 State) (P Pred1) (Q Pred2) (s State))
  (! (= (On c w0 P Q s)
        (forall ((r1 State)) (=> (and (substate w0 r1) (substate r1 s) (boundary c r1) (holds1 P r1))
                                 (holds2 Q r1 s))))
     :pattern ((On c w0 P Q s)))))

(declare-fun Cooldown (Scale Int State Pred1 Int State) Bool)
(assert (forall ((c Scale) (u Int) (w0 State) (P Pred1) (T Int) (s State))
  (! (= (Cooldown c u w0 P T s)
        (exists ((r State)) (and (substate w0 r) (substate r s) (boundary c r) (holds1 P r)
                                 (< (* (scaleNum c r s) u) T))))
     :pattern ((Cooldown c u w0 P T s)))))

(declare-fun Within (Scale Int State Pred1 Int State) Bool)
(assert (forall ((c Scale) (u Int) (w State) (P Pred1) (T Int) (s State))
  (! (= (Within c u w P T s)
        (or (exists ((r State)) (and (substate w r) (substate r s) (boundary c r) (holds1 P r)))
            (< (* (scaleNum c w s) u) T)))
     :pattern ((Within c u w P T s)))))

; within(P, T, F) = during(P, F, not timer(T)), written out as During's definition.
(declare-fun WithinSince (Scale Int State Pred1 Int Pred2 State) Bool)
(assert (forall ((c Scale) (u Int) (w0 State) (P Pred1) (T Int) (F Pred2) (s State))
  (! (= (WithinSince c u w0 P T F s)
        (forall ((r1 State))
          (=> (and (substate w0 r1) (substate r1 s) (boundary c r1) (holds1 P r1))
              (=> (forall ((r2 State)) (=> (and (substate r1 r2) (not (= r1 r2)) (substate r2 s) (boundary c r2))
                                           (not (holds2 F r1 r2))))
                  (forall ((r3 State)) (=> (and (substate r1 r3) (substate r3 s) (boundary c r3))
                                           (not (>= (* (scaleNum c r1 r3) u) T))))))))
     :pattern ((WithinSince c u w0 P T F s)))))

; SOME, as for every choice: a witness whenever there is one.
(declare-fun PrevState (Scale State) State)
(assert (forall ((c Scale) (s State))
  (! (=> (exists ((a State)) (and (substate (floorOf c) a) (Adj c a s)))
         (and (substate (floorOf c) (PrevState c s)) (Adj c (PrevState c s) s)))
     :pattern ((PrevState c s)))))

(declare-fun PastState (Scale Pred1 State) State)
(assert (forall ((c Scale) (P Pred1) (s State))
  (! (=> (exists ((w State)) (and (substate (floorOf c) w) (substate w s) (boundary c w) (holds1 P w)
                                  (forall ((l State)) (=> (and (substate w l) (not (= w l)) (substate l s) (boundary c l))
                                                          (not (holds1 P l))))))
         (let ((w (PastState c P s)))
           (and (substate (floorOf c) w) (substate w s) (boundary c w) (holds1 P w)
                (forall ((l State)) (=> (and (substate w l) (not (= w l)) (substate l s) (boundary c l))
                                        (not (holds1 P l)))))))
     :pattern ((PastState c P s)))))

(declare-fun Always (Pred1 Pred1 State) Bool)
(assert (forall ((G Pred1) (Q Pred1) (s State))
  (! (= (Always G Q s)
        (forall ((s1 State)) (=> (and (toEnvP s1) (substate s1 s) (holds1 G s1)) (holds1 Q s1))))
     :pattern ((Always G Q s)))))
