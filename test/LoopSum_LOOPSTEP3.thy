theory LoopSum_LOOPSTEP3
	imports LoopSumTheory Requirements
begin
(* loop invariant preserved, line 20 *)
lemma
assumes loop_invariant:"(\<forall> sa1. (((toEnvP sa1) \<and> (substate sa1 st1)) \<longrightarrow> ((theInt (getVarVal sa1 ''#total'' [])) \<ge> (theInt (getVarVal sa1 ''#i'' [])))))"
	and st0_condition_0:"((theInt (getVarVal st0 ''#i'' [])) < (theInt (getVarVal st0 ''#COUNT'' [])))"
	and st1:"st1=(setVarVal st0 ''#total'' [] (ValInt ((theInt (getVarVal st0 ''#total'' [])) + 2)))"
	and st_final:"st_final=st1"
shows "(\<forall> sa2. (((toEnvP sa2) \<and> (substate sa2 (toEnv stb1))) \<longrightarrow> ((theInt (getVarVal sa2 ''#total'' [])) \<ge> (theInt (getVarVal sa2 ''#i'' [])))))"
end