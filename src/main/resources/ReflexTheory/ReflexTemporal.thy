theory ReflexTemporal
  imports ReflexPatterns
begin

(* The Reflex-AL temporal operators as predicates over the program state.

   The annotation translator can write a temporal operator out as the quantifiers over
   states it stands for, or as an application of one of the operators below. Each
   definition is exactly what the translator writes out in the first case, so the two forms
   mean the same - what the second adds is a name to state lemmas about. The step lemmas at
   the end say how an operator stated at the end of a cycle is made of the same operator at
   the cycle's start and what happened in between, which is how an induction over cycles
   actually goes, rather than something a prover has to rediscover from the quantifiers.

   A scale says which states are boundaries and how far back history reaches: the cycles
   of the program, from the beginning, or the iterations of one run of a loop, from the
   state the run began at - which is itself a boundary of the run, as AnnTranslator has it.

   Operators reading a condition take it as a function of the state it is read at; those
   opening a window - during, on, within with a trigger - take the conditions read inside the
   window as functions of the window's start too, since timer measures from there. Durations
   are counted in boundaries and multiplied by u: the clock outside a loop, one inside. *)

datatype scale = Env | Loop state string

fun boundary :: "scale \<Rightarrow> state \<Rightarrow> bool" where
  "boundary Env s = toEnvP s"
| "boundary (Loop t0 k) s = (s = t0 \<or> toLoopP k s)"

(* Where history begins. emptyState is below every state, so for the program's scale it
   bounds nothing. *)
fun floorOf :: "scale \<Rightarrow> state" where
  "floorOf Env = emptyState"
| "floorOf (Loop t0 k) = t0"

fun scaleNum :: "scale \<Rightarrow> state \<Rightarrow> state \<Rightarrow> nat" where
  "scaleNum Env a b = toEnvNum a b"
| "scaleNum (Loop t0 k) a b = toLoopNum k a b"

(* a is the nearest boundary strictly before b. *)
definition Adj :: "scale \<Rightarrow> state \<Rightarrow> state \<Rightarrow> bool" where
  "Adj c a b \<equiv> ((substate a b \<and> a \<noteq> b) \<and> boundary c a) \<and>
     (\<forall>x. ((substate a x \<and> a \<noteq> x) \<and> (substate x b \<and> x \<noteq> b)) \<longrightarrow> \<not> boundary c x)"

definition Previously :: "scale \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> bool" where
  "Previously c P s \<equiv> \<exists>a. substate (floorOf c) a \<and> Adj c a s \<and> P a"

definition Next :: "scale \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> bool" where
  "Next c P s \<equiv> \<exists>a. Adj c s a \<and> P a"

definition Once :: "scale \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> bool" where
  "Once c P s \<equiv> \<exists>a. ((substate (floorOf c) a \<and> substate a s) \<and> boundary c a) \<and> P a"

(* during(P, F, M) from w0: from every boundary where P held, if F has not held since, M has
   held throughout. F and M read the window's start as well as their own state. *)
definition During :: "scale \<Rightarrow> state \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> (state \<Rightarrow> state \<Rightarrow> bool)
                      \<Rightarrow> (state \<Rightarrow> state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> bool" where
  "During c w0 P F M s \<equiv> \<forall>r1. (((substate w0 r1 \<and> substate r1 s) \<and> boundary c r1) \<and> P r1) \<longrightarrow>
     ((\<forall>r2. (((substate r1 r2 \<and> r1 \<noteq> r2) \<and> substate r2 s) \<and> boundary c r2) \<longrightarrow> \<not> F r1 r2) \<longrightarrow>
      (\<forall>r3. ((substate r1 r3 \<and> substate r3 s) \<and> boundary c r3) \<longrightarrow> M r1 r3))"

(* on(P, Q): wherever P held, Q holds here, measured from there. *)
definition On :: "scale \<Rightarrow> state \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> (state \<Rightarrow> state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> bool" where
  "On c w0 P Q s \<equiv> \<forall>r1. (((substate w0 r1 \<and> substate r1 s) \<and> boundary c r1) \<and> P r1) \<longrightarrow> Q r1 s"

(* cooldown(P, T): P held at some boundary less than T ago. *)
definition Cooldown :: "scale \<Rightarrow> nat \<Rightarrow> state \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> nat \<Rightarrow> state \<Rightarrow> bool" where
  "Cooldown c u w0 P T s \<equiv> \<exists>r. (((substate w0 r \<and> substate r s) \<and> boundary c r) \<and> P r) \<and> scaleNum c r s * u < T"

(* within(T, P) inside a window opened at w: P has held in it, or there is still time. *)
definition Within :: "scale \<Rightarrow> nat \<Rightarrow> state \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> nat \<Rightarrow> state \<Rightarrow> bool" where
  "Within c u w P T s \<equiv> (\<exists>r. ((substate w r \<and> substate r s) \<and> boundary c r) \<and> P r) \<or> scaleNum c w s * u < T"

(* within(P, T, F): during(P, F, \<not>timer(T)) - once P has held, F comes before T is up. *)
definition WithinSince :: "scale \<Rightarrow> nat \<Rightarrow> state \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> nat
                           \<Rightarrow> (state \<Rightarrow> state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> bool" where
  "WithinSince c u w0 P T F s \<equiv> During c w0 P F (\<lambda>w r. \<not> (scaleNum c w r * u \<ge> T)) s"

(* scope(prev) and scope(past(P)): the state they read an expression in. *)
definition PrevState :: "scale \<Rightarrow> state \<Rightarrow> state" where
  "PrevState c s \<equiv> SOME a. substate (floorOf c) a \<and> Adj c a s"

definition PastState :: "scale \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> state" where
  "PastState c P s \<equiv> SOME w. (((substate (floorOf c) w \<and> substate w s) \<and> boundary c w) \<and> P w) \<and>
     (\<forall>l. (((substate w l \<and> w \<noteq> l) \<and> substate l s) \<and> boundary c l) \<longrightarrow> \<not> P l)"

(* The wrap every invariant is stated in: at every boundary up to s where the scope holds. *)
definition Always :: "(state \<Rightarrow> bool) \<Rightarrow> (state \<Rightarrow> bool) \<Rightarrow> state \<Rightarrow> bool" where
  "Always G Q s \<equiv> \<forall>s1. ((toEnvP s1 \<and> substate s1 s) \<and> G s1) \<longrightarrow> Q s1"

(* ------------------------------------------------------------------ the boundary before *)

lemma predEnv_size: "s \<noteq> emptyState \<Longrightarrow> size (predEnv s) < size s"
proof (induction s)
  case emptyState then show ?case by simp
next
  case (setVar s v u) then show ?case by (cases "s = emptyState") auto
next
  case (toEnv s) then show ?case by (cases "s = emptyState") auto
next
  case (setPstate s p q) then show ?case by (cases "s = emptyState") auto
next
  case (reset s p) then show ?case by (cases "s = emptyState") auto
next
  case (toLoop s k) then show ?case by (cases "s = emptyState") auto
qed

lemma predEnv_neq: "toEnvP s \<Longrightarrow> predEnv s \<noteq> s"
proof -
  assume "toEnvP s"
  then have "s \<noteq> emptyState" by auto
  then have "size (predEnv s) < size s" by (rule predEnv_size)
  then show ?thesis by auto
qed

lemma predEnv_toEnvP_or_empty: "toEnvP (predEnv s) \<or> predEnv s = emptyState"
  by (induction s) auto

lemma below_boundary: "toEnvP s \<Longrightarrow> substate r s \<Longrightarrow> toEnvP r \<Longrightarrow> r = s \<or> substate r (predEnv s)"
  using substate_eq_or_predEnv by blast

lemma predEnv_below: "substate r (predEnv s) \<Longrightarrow> substate r s"
  using predEnv_substate substate_trans by blast

lemma predEnv_strictly_below: "toEnvP s \<Longrightarrow> substate r (predEnv s) \<Longrightarrow> r \<noteq> s"
  using predEnv_substate substate_asym predEnv_neq by metis

lemma toEnvNum_across: "toEnvP s \<Longrightarrow> substate r (predEnv s) \<Longrightarrow> toEnvP r \<Longrightarrow>
    toEnvNum r s = toEnvNum r (predEnv s) + 1"
proof -
  assume s: "toEnvP s" and r: "substate r (predEnv s)" and b: "toEnvP r"
  have "toEnvP (predEnv s)"
    using predEnv_toEnvP_or_empty r b by (metis substate.simps(1) toEnvP.simps(2))
  then have "toEnvNum (predEnv s) s = 1"
    using s predEnv_toEnvNum predEnv_substate by blast
  then show ?thesis using toEnvNum3 r predEnv_substate by metis
qed

(* ------------------------------------------------------------------ steps across a cycle *)

lemma Adj_Env_predEnv:
  assumes "toEnvP s"
  shows "Adj Env a s = (toEnvP (predEnv s) \<and> a = predEnv s)"
proof
  assume adj: "Adj Env a s"
  then have a: "substate a s" "a \<noteq> s" "toEnvP a"
    and none: "\<forall>x. ((substate a x \<and> a \<noteq> x) \<and> (substate x s \<and> x \<noteq> s)) \<longrightarrow> \<not> toEnvP x"
    unfolding Adj_def by auto
  have below: "substate a (predEnv s)" using a assms below_boundary by blast
  have "toEnvP (predEnv s)"
    using predEnv_toEnvP_or_empty below a(3) by (metis substate.simps(1) toEnvP.simps(2))
  moreover have "a = predEnv s"
  proof (rule ccontr)
    assume "a \<noteq> predEnv s"
    moreover have "substate (predEnv s) s" "predEnv s \<noteq> s"
      using predEnv_substate predEnv_neq assms by blast+
    ultimately show False using none below \<open>toEnvP (predEnv s)\<close> by blast
  qed
  ultimately show "toEnvP (predEnv s) \<and> a = predEnv s" by blast
next
  assume "toEnvP (predEnv s) \<and> a = predEnv s"
  then have b: "toEnvP (predEnv s)" and a: "a = predEnv s" by auto
  have "\<And>x. substate (predEnv s) x \<Longrightarrow> predEnv s \<noteq> x \<Longrightarrow> substate x s \<Longrightarrow> x \<noteq> s \<Longrightarrow> toEnvP x \<Longrightarrow> False"
  proof -
    fix x assume "substate (predEnv s) x" "predEnv s \<noteq> x" "substate x s" "x \<noteq> s" "toEnvP x"
    then have "substate x (predEnv s)" using below_boundary assms by blast
    then show False using \<open>substate (predEnv s) x\<close> \<open>predEnv s \<noteq> x\<close> substate_asym by blast
  qed
  then show "Adj Env a s" unfolding Adj_def using a b assms predEnv_substate predEnv_neq by auto
qed

(* previously, at the end of a cycle, reads the boundary the cycle started from. *)
lemma Previously_Env_step:
  "toEnvP s \<Longrightarrow> Previously Env P s = (toEnvP (predEnv s) \<and> P (predEnv s))"
  unfolding Previously_def using Adj_Env_predEnv emptyState_substate by auto

lemma PrevState_Env_step:
  "toEnvP s \<Longrightarrow> toEnvP (predEnv s) \<Longrightarrow> PrevState Env s = predEnv s"
  unfolding PrevState_def using Adj_Env_predEnv emptyState_substate by auto

(* once: here, or by the boundary the cycle started from. *)
lemma Once_Env_step:
  assumes "toEnvP s"
  shows "Once Env P s = (P s \<or> Once Env P (predEnv s))"
proof
  assume "Once Env P s"
  then obtain a where "substate a s" "toEnvP a" "P a" unfolding Once_def by auto
  then show "P s \<or> Once Env P (predEnv s)"
    using below_boundary assms unfolding Once_def using emptyState_substate by fastforce
next
  assume "P s \<or> Once Env P (predEnv s)"
  then show "Once Env P s"
    unfolding Once_def using assms substate_refl emptyState_substate predEnv_below by fastforce
qed

(* The wrap: here, and up to the boundary the cycle started from - wrapped_step. *)
lemma Always_step:
  assumes "toEnvP s"
  shows "Always G Q s = ((G s \<longrightarrow> Q s) \<and> Always G Q (predEnv s))"
  unfolding Always_def using assms substate_refl below_boundary predEnv_below by blast

(* Below the start there is no boundary, so the wrap holds there - wrapped_empty. *)
lemma Always_emptyState: "Always G Q emptyState"
  unfolding Always_def by simp

(* The wrap read at the boundary it is stated about - wrapped_here. *)
lemma Always_here:
  "Always G Q s \<Longrightarrow> toEnvP s \<Longrightarrow> G s \<Longrightarrow> Q s"
  unfolding Always_def using substate_refl by blast

(* cooldown: here, or before with one cycle less to spare. *)
lemma Cooldown_Env_step:
  assumes "toEnvP s"
  shows "Cooldown Env u w0 P T s =
         (((substate w0 s \<and> P s) \<and> 0 < T) \<or> Cooldown Env u w0 P (T - u) (predEnv s))"
proof
  assume "Cooldown Env u w0 P T s"
  then obtain r where r: "substate w0 r" "substate r s" "toEnvP r" "P r" "toEnvNum r s * u < T"
    unfolding Cooldown_def by auto
  show "((substate w0 s \<and> P s) \<and> 0 < T) \<or> Cooldown Env u w0 P (T - u) (predEnv s)"
  proof (cases "r = s")
    case True then show ?thesis using r by auto
  next
    case False
    then have below: "substate r (predEnv s)" using r assms below_boundary by blast
    then have "toEnvNum r s = toEnvNum r (predEnv s) + 1" using toEnvNum_across assms r(3) by blast
    then have "toEnvNum r (predEnv s) * u < T - u" using r(5) by (simp add: algebra_simps)
    then show ?thesis unfolding Cooldown_def using r below by auto
  qed
next
  assume "((substate w0 s \<and> P s) \<and> 0 < T) \<or> Cooldown Env u w0 P (T - u) (predEnv s)"
  then show "Cooldown Env u w0 P T s"
  proof
    assume "(substate w0 s \<and> P s) \<and> 0 < T"
    then show ?thesis unfolding Cooldown_def using assms substate_refl toEnvNum_id by fastforce
  next
    assume "Cooldown Env u w0 P (T - u) (predEnv s)"
    then obtain r where r: "substate w0 r" "substate r (predEnv s)" "toEnvP r" "P r"
        "toEnvNum r (predEnv s) * u < T - u"
      unfolding Cooldown_def by auto
    have "toEnvNum r s = toEnvNum r (predEnv s) + 1" using toEnvNum_across assms r(2,3) by blast
    then have "toEnvNum r s * u < T" using r(5) by (simp add: algebra_simps)
    then show ?thesis unfolding Cooldown_def using r predEnv_below by auto
  qed
qed

(* during, carried across a cycle: it held up to where the cycle started, a window opened at
   the end owes M there, and a window still uninterrupted keeps M at the end. *)
lemma During_Env_step:
  assumes s: "toEnvP s"
    and before: "During Env w0 P F M (predEnv s)"
    and here: "substate w0 s \<Longrightarrow> P s \<Longrightarrow> M s s"
    and step: "\<And>r1. substate w0 r1 \<Longrightarrow> substate r1 (predEnv s) \<Longrightarrow> toEnvP r1 \<Longrightarrow> P r1 \<Longrightarrow>
                 (\<forall>r2. (((substate r1 r2 \<and> r1 \<noteq> r2) \<and> substate r2 (predEnv s)) \<and> toEnvP r2) \<longrightarrow> \<not> F r1 r2) \<Longrightarrow>
                 \<not> F r1 s \<Longrightarrow> M r1 s"
  shows "During Env w0 P F M s"
  unfolding During_def boundary.simps
proof (intro allI impI)
  fix r1 r3
  assume r1: "((substate w0 r1 \<and> substate r1 s) \<and> toEnvP r1) \<and> P r1"
     and noF: "\<forall>r2. (((substate r1 r2 \<and> r1 \<noteq> r2) \<and> substate r2 s) \<and> toEnvP r2) \<longrightarrow> \<not> F r1 r2"
     and r3: "(substate r1 r3 \<and> substate r3 s) \<and> toEnvP r3"
  show "M r1 r3"
  proof (cases "r1 = s")
    case True
    then have "r3 = s" using r3 substate_asym by blast
    then show ?thesis using True here r1 by simp
  next
    case False
    then have r1p: "substate r1 (predEnv s)" using r1 s below_boundary by blast
    have noF0: "\<forall>r2. (((substate r1 r2 \<and> r1 \<noteq> r2) \<and> substate r2 (predEnv s)) \<and> toEnvP r2) \<longrightarrow> \<not> F r1 r2"
      using noF predEnv_below by blast
    show ?thesis
    proof (cases "r3 = s")
      case True
      have "\<not> F r1 s" using noF r1 False s substate_refl by blast
      then show ?thesis using True step r1 r1p noF0 by blast
    next
      case False
      then have "substate r3 (predEnv s)" using r3 s below_boundary by blast
      then show ?thesis using before r1 r1p noF0 r3 unfolding During_def boundary.simps by blast
    qed
  qed
qed

end
