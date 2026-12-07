theory LoopBoundaryTest
  imports ReflexTemporal
begin

lemma loop_boundary_is_not_a_cycle:
  "\<not> toEnvP (toLoop s k) \<and>
   getVarVal (toLoop s k) x p = getVarVal s x p \<and>
   getPstate (toLoop s k) q = getPstate s q \<and>
   toEnvNum emptyState (toLoop s k) = toEnvNum emptyState s"
  by simp

lemma nested_iteration_counts_only_for_its_loop:
  assumes "outer \<noteq> inner"
  shows "\<not> toLoopP outer (toLoop s inner)"
    and "toLoopNum outer s (toLoop (toLoop s inner) outer) = 1"
    and "toLoopNum inner s (toLoop (toLoop s inner) outer) = 1"
  using assms by auto

lemma zero_iterations_at_entry:
  "boundary (Loop s k) s \<and> scaleNum (Loop s k) s s = 0"
  by (cases s) auto

end
