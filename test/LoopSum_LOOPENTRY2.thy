theory LoopSum_LOOPENTRY2
	imports LoopSumTheory Requirements
begin
(* loop invariant on entry, line 20 *)
lemma
assumes base_inv:"inv(st0)"
	and st0_state:"getPstate st0 ''Summing''=''summing''"
	and st1:"st1=(setVarVal st0 ''#total'' [] (ValInt 0))"
shows "((theInt (getVarVal st1 ''#total'' [])) \<ge> (theInt (getVarVal st1 ''#i'' [])))"
end