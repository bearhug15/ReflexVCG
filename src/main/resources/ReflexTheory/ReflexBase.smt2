; ReflexBase.thy in SMT-LIB 2.6: the semantics verification conditions are stated against.
;
; A transcription, not a model of its own. Every datatype and function below is the one of
; the same name in ReflexBase.thy, and agrees with it on every value Isabelle can build -
; so any Isabelle model of a condition is also a model here, and an unsat answer is a proof
; of the Isabelle condition. Where SMT cannot say exactly what Isabelle says, it says less,
; never more:
;   - nat is Int. Isabelle's nats are the non-negative ones, on which the operations agree;
;     subtraction is truncated, as it is on nat.
;   - A struct or an array is a value of the uninterpreted sort Agg, read and written
;     through aget/aset - cvc5 cannot nest an array inside the datatype it belongs to.
;     Isabelle's functions are one interpretation of it.
;   - Names - of variables, processes and states - are strings, as they are in Isabelle.

(declare-sort Agg 0)

(declare-datatypes ((Access 0) (Path 0)) (
  ((AccessField (fieldOf String)) (AccessIndex (indexOf Int)))
  ((pnil) (pcons (phead Access) (ptail Path)))))

(declare-datatypes ((Val 0)) (
  ((ValBool (vBool Bool)) (ValInt (vInt Int)) (ValNat (vNat Int)) (ValReal (vReal Real))
   (ValStruct (vStruct Agg)) (ValArray (vArray Agg)) (Nil))))

(declare-datatypes ((State 0)) (
  ((emptyState)
   (setVar (setVarPrev State) (setVarName String) (setVarValue Val))
   (toEnv (toEnvPrev State))
   (setPstate (setPstatePrev State) (setPstateProcess String) (setPstateState String))
   (reset (resetPrev State) (resetProcess String))
   (toLoop (toLoopPrev State) (toLoopName String)))))

; ------------------------------------------------------------------ aggregates

(declare-fun aget (Agg Access) Val)
(declare-fun aset (Agg Access Val) Agg)
; \<lambda>_. Nil, what defaultVal gives a struct or an array.
(declare-const aNil Agg)
(assert (forall ((k Access)) (! (= (aget aNil k) Nil) :pattern ((aget aNil k)))))
(assert (forall ((a Agg) (k Access) (v Val))
  (! (= (aget (aset a k v) k) v) :pattern ((aset a k v)))))
(assert (forall ((a Agg) (k Access) (j Access) (v Val))
  (! (=> (not (= k j)) (= (aget (aset a k v) j) (aget a j))) :pattern ((aget (aset a k v) j)))))

; ------------------------------------------------------------------ arithmetic as in HOL

(define-fun isaNat ((i Int)) Int (ite (< i 0) 0 i))
; Subtraction on nat stops at zero.
(define-fun natMinus ((a Int) (b Int)) Int (ite (>= a b) (- a b) 0))
; HOL's div rounds towards minus infinity and divides by zero to zero; SMT-LIB's is
; Euclidean and leaves zero unspecified. They agree for a positive divisor.
(define-fun isaDiv ((a Int) (b Int)) Int
  (ite (= b 0) 0 (ite (> b 0) (div a b) (div (- a) (- b)))))
(define-fun isaMod ((a Int) (b Int)) Int (- a (* b (isaDiv a b))))
(define-fun isaRealDiv ((a Real) (b Real)) Real (ite (= b 0.0) 0.0 (/ a b)))
; Bit operations and shifts are left uninterpreted: what follows from them is not used,
; which costs proofs but never soundness.
(declare-fun bitAnd (Int Int) Int)
(declare-fun bitOr (Int Int) Int)
(declare-fun bitXor (Int Int) Int)
(declare-fun shiftLeft (Int Int) Int)
(declare-fun shiftRight (Int Int) Int)

; ------------------------------------------------------------------ values

(define-fun theBool ((v Val)) Bool
  (match v (((ValBool b) b) ((ValInt i) (not (= i 0))) ((ValNat n) (not (= n 0))) (other false))))
(define-fun theInt ((v Val)) Int
  (match v (((ValInt i) i) ((ValNat n) n) ((ValBool b) (ite b 1 0)) (other 0))))
(define-fun theNat ((v Val)) Int
  (match v (((ValNat n) n) ((ValInt i) (isaNat i)) ((ValBool b) (ite b 1 0)) (other 0))))
(define-fun theReal ((v Val)) Real
  (match v (((ValReal r) r) ((ValInt i) (to_real i)) ((ValNat n) (to_real n)) (other 0.0))))

(define-fun defaultVal ((v Val)) Val
  (match v (((ValBool b) (ValBool false)) ((ValInt i) (ValInt 0)) ((ValNat n) (ValNat 0))
            ((ValReal r) (ValReal 0.0)) ((ValStruct a) (ValStruct aNil))
            ((ValArray a) (ValArray aNil)) (Nil Nil))))

; Recursive functions are given by their defining equations, one per constructor, each
; triggered only where the function meets that constructor - exactly the equations of the
; primrec in ReflexBase.thy. A function applied to a state whose shape is not known is not
; unfolded at all: define-fun-rec would unfold it on and on, before the solver learnt which
; state it is.

(declare-fun applyAccess (Val Path) Val)
(assert (forall ((v Val)) (! (= (applyAccess v pnil) v) :pattern ((applyAccess v pnil)))))
(assert (forall ((v Val) (k Access) (rest Path))
  (! (= (applyAccess v (pcons k rest))
        (ite (and ((_ is AccessField) k) ((_ is ValStruct) v)) (applyAccess (aget (vStruct v) k) rest)
        (ite (and ((_ is AccessIndex) k) ((_ is ValArray) v)) (applyAccess (aget (vArray v) k) rest)
             (defaultVal v))))
     :pattern ((applyAccess v (pcons k rest))))))

(declare-fun updValPath (Val Path Val) Val)
(assert (forall ((v Val) (w Val)) (! (= (updValPath v pnil w) w) :pattern ((updValPath v pnil w)))))
(assert (forall ((v Val) (k Access) (rest Path) (w Val))
  (! (= (updValPath v (pcons k rest) w)
        (ite (and ((_ is AccessField) k) ((_ is ValStruct) v))
             (ValStruct (aset (vStruct v) k (updValPath (aget (vStruct v) k) rest w)))
        (ite (and ((_ is AccessIndex) k) ((_ is ValArray) v))
             (ValArray (aset (vArray v) k (updValPath (aget (vArray v) k) rest w)))
             w)))
     :pattern ((updValPath v (pcons k rest) w)))))

; ------------------------------------------------------------------ states

(declare-fun getVarVal (State String Path) Val)
(assert (forall ((x String) (p Path)) (! (= (getVarVal emptyState x p) Nil) :pattern ((getVarVal emptyState x p)))))
(assert (forall ((s State) (v String) (w Val) (x String) (p Path))
  (! (= (getVarVal (setVar s v w) x p) (ite (= v x) (applyAccess w p) (getVarVal s x p)))
     :pattern ((getVarVal (setVar s v w) x p)))))
(assert (forall ((s State) (x String) (p Path))
  (! (= (getVarVal (toEnv s) x p) (getVarVal s x p)) :pattern ((getVarVal (toEnv s) x p)))))
(assert (forall ((s State) (q String) (r String) (x String) (p Path))
  (! (= (getVarVal (setPstate s q r) x p) (getVarVal s x p)) :pattern ((getVarVal (setPstate s q r) x p)))))
(assert (forall ((s State) (q String) (x String) (p Path))
  (! (= (getVarVal (reset s q) x p) (getVarVal s x p)) :pattern ((getVarVal (reset s q) x p)))))
(assert (forall ((s State) (q String) (x String) (p Path))
  (! (= (getVarVal (toLoop s q) x p) (getVarVal s x p)) :pattern ((getVarVal (toLoop s q) x p)))))

(define-fun setVarVal ((s State) (v String) (p Path) (w Val)) State
  (setVar s v (updValPath (getVarVal s v pnil) p w)))

(declare-fun getPstate (State String) String)
(assert (forall ((p String)) (! (= (getPstate emptyState p) "stop") :pattern ((getPstate emptyState p)))))
(assert (forall ((s State) (v String) (w Val) (p String))
  (! (= (getPstate (setVar s v w) p) (getPstate s p)) :pattern ((getPstate (setVar s v w) p)))))
(assert (forall ((s State) (p String))
  (! (= (getPstate (toEnv s) p) (getPstate s p)) :pattern ((getPstate (toEnv s) p)))))
(assert (forall ((s State) (q String) (r String) (p String))
  (! (= (getPstate (setPstate s q r) p) (ite (= p q) r (getPstate s p))) :pattern ((getPstate (setPstate s q r) p)))))
(assert (forall ((s State) (q String) (p String))
  (! (= (getPstate (reset s q) p) (getPstate s p)) :pattern ((getPstate (reset s q) p)))))
(assert (forall ((s State) (q String) (p String))
  (! (= (getPstate (toLoop s q) p) (getPstate s p)) :pattern ((getPstate (toLoop s q) p)))))

(declare-fun substate (State State) Bool)
(assert (forall ((a State)) (! (= (substate a emptyState) (= a emptyState)) :pattern ((substate a emptyState)))))
(assert (forall ((a State) (s State) (v String) (w Val))
  (! (= (substate a (setVar s v w)) (or (= a (setVar s v w)) (substate a s))) :pattern ((substate a (setVar s v w))))))
(assert (forall ((a State) (s State))
  (! (= (substate a (toEnv s)) (or (= a (toEnv s)) (substate a s))) :pattern ((substate a (toEnv s))))))
(assert (forall ((a State) (s State) (q String) (r String))
  (! (= (substate a (setPstate s q r)) (or (= a (setPstate s q r)) (substate a s))) :pattern ((substate a (setPstate s q r))))))
(assert (forall ((a State) (s State) (q String))
  (! (= (substate a (reset s q)) (or (= a (reset s q)) (substate a s))) :pattern ((substate a (reset s q))))))
(assert (forall ((a State) (s State) (q String))
  (! (= (substate a (toLoop s q)) (or (= a (toLoop s q)) (substate a s))) :pattern ((substate a (toLoop s q))))))

(declare-fun toEnvNum (State State) Int)
(assert (forall ((a State)) (! (= (toEnvNum a emptyState) 0) :pattern ((toEnvNum a emptyState)))))
(assert (forall ((a State) (s State) (v String) (w Val))
  (! (= (toEnvNum a (setVar s v w)) (ite (= a (setVar s v w)) 0 (toEnvNum a s))) :pattern ((toEnvNum a (setVar s v w))))))
(assert (forall ((a State) (s State))
  (! (= (toEnvNum a (toEnv s)) (ite (= a (toEnv s)) 0 (+ (toEnvNum a s) 1))) :pattern ((toEnvNum a (toEnv s))))))
(assert (forall ((a State) (s State) (q String) (r String))
  (! (= (toEnvNum a (setPstate s q r)) (ite (= a (setPstate s q r)) 0 (toEnvNum a s))) :pattern ((toEnvNum a (setPstate s q r))))))
(assert (forall ((a State) (s State) (q String))
  (! (= (toEnvNum a (reset s q)) (ite (= a (reset s q)) 0 (toEnvNum a s))) :pattern ((toEnvNum a (reset s q))))))
(assert (forall ((a State) (s State) (q String))
  (! (= (toEnvNum a (toLoop s q)) (ite (= a (toLoop s q)) 0 (toEnvNum a s))) :pattern ((toEnvNum a (toLoop s q))))))

(define-fun toEnvP ((s State)) Bool ((_ is toEnv) s))

(declare-fun predEnv (State) State)
(assert (= (predEnv emptyState) emptyState))
(assert (forall ((s State) (v String) (w Val))
  (! (= (predEnv (setVar s v w)) (ite (toEnvP s) s (predEnv s))) :pattern ((predEnv (setVar s v w))))))
(assert (forall ((s State))
  (! (= (predEnv (toEnv s)) (ite (toEnvP s) s (predEnv s))) :pattern ((predEnv (toEnv s))))))
(assert (forall ((s State) (q String) (r String))
  (! (= (predEnv (setPstate s q r)) (ite (toEnvP s) s (predEnv s))) :pattern ((predEnv (setPstate s q r))))))
(assert (forall ((s State) (q String))
  (! (= (predEnv (reset s q)) (ite (toEnvP s) s (predEnv s))) :pattern ((predEnv (reset s q))))))
(assert (forall ((s State) (q String))
  (! (= (predEnv (toLoop s q)) (ite (toEnvP s) s (predEnv s))) :pattern ((predEnv (toLoop s q))))))

(declare-fun prevProcState (State String) State)
(assert (forall ((p String)) (! (= (prevProcState emptyState p) emptyState) :pattern ((prevProcState emptyState p)))))
(assert (forall ((s State) (v String) (w Val) (p String))
  (! (= (prevProcState (setVar s v w) p) (prevProcState s p)) :pattern ((prevProcState (setVar s v w) p)))))
(assert (forall ((s State) (p String))
  (! (= (prevProcState (toEnv s) p) (prevProcState s p)) :pattern ((prevProcState (toEnv s) p)))))
(assert (forall ((s State) (q String) (r String) (p String))
  (! (= (prevProcState (setPstate s q r) p)
        (ite (and (= p q) (not (= (getPstate s p) r))) s (prevProcState s p)))
     :pattern ((prevProcState (setPstate s q r) p)))))
(assert (forall ((s State) (q String) (p String))
  (! (= (prevProcState (reset s q) p) (prevProcState s p)) :pattern ((prevProcState (reset s q) p)))))
(assert (forall ((s State) (q String) (p String))
  (! (= (prevProcState (toLoop s q) p) (prevProcState s p)) :pattern ((prevProcState (toLoop s q) p)))))

(define-fun toLoopP ((k String) (s State)) Bool (and ((_ is toLoop) s) (= (toLoopName s) k)))
(declare-fun toLoopNum (String State State) Int)
(assert (forall ((k String) (a State)) (! (= (toLoopNum k a emptyState) 0) :pattern ((toLoopNum k a emptyState)))))
(assert (forall ((k String) (a State) (s State) (v String) (w Val)) (! (= (toLoopNum k a (setVar s v w)) (ite (= a (setVar s v w)) 0 (toLoopNum k a s))) :pattern ((toLoopNum k a (setVar s v w))))))
(assert (forall ((k String) (a State) (s State) (p String) (q String)) (! (= (toLoopNum k a (setPstate s p q)) (ite (= a (setPstate s p q)) 0 (toLoopNum k a s))) :pattern ((toLoopNum k a (setPstate s p q))))))
(assert (forall ((k String) (a State) (s State) (p String)) (! (= (toLoopNum k a (reset s p)) (ite (= a (reset s p)) 0 (toLoopNum k a s))) :pattern ((toLoopNum k a (reset s p))))))
(assert (forall ((k String) (a State) (s State) ) (! (= (toLoopNum k a (toEnv s)) (ite (= a (toEnv s)) 0 (toLoopNum k a s))) :pattern ((toLoopNum k a (toEnv s))))))
(assert (forall ((k String) (a State) (s State) (j String)) (! (= (toLoopNum k a (toLoop s j)) (ite (= a (toLoop s j)) 0 (+ (toLoopNum k a s) (ite (= k j) 1 0)))) :pattern ((toLoopNum k a (toLoop s j))))))
