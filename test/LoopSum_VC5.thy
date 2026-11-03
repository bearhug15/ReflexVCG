theory LoopSum_VC5
	imports LoopSumTheory Requirements
begin
lemma
assumes base_inv:"inv(st0)"
	and st0_state:"getPstate st0 ''Summing''=''stop''"
	and st1:"st1=toEnv st0"
	and st_final:"st_final=st1"
shows "inv(st_final)"
end