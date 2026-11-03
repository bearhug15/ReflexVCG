theory LoopSum_VC1
	imports LoopSumTheory Requirements
begin
lemma
assumes base_inv:"inv(st0)"
	and st0_state:"getPstate st0 ''Summing''=''summing''"
	and st1:"st1=(setVarVal st0 ''#total'' [] (ValInt 0))"
	and st2:"toEnvP st2 \<and> substate st1 st2"
	and st2_invariant:"((theInt (getVarVal st2 ''#total'' [])) \<ge> (theInt (getVarVal st2 ''#i'' [])))"
	and st2_condition_0:"(\<not> ((theInt (getVarVal st2 ''#i'' [])) < (theInt (getVarVal st2 ''#COUNT'' []))))"
	and st3:"st3=setPstate st2 ''Summing'' ''done''"
	and st4:"st4=reset st3 ''Summing''"
	and st5:"st5=toEnv st4"
	and st_final:"st_final=st5"
shows "inv(st_final)"
end