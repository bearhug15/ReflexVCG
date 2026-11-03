theory LoopSum_VC4
	imports LoopSumTheory Requirements
begin
lemma
assumes base_inv:"inv(st0)"
	and st0_state:"getPstate st0 ''Summing''=''done''"
	and st1:"st1=setPstate st0 ''Summing'' ''stop''"
	and st2:"st2=reset st1 ''Summing''"
	and st3:"st3=toEnv st2"
	and st_final:"st_final=st3"
shows "inv(st_final)"
end