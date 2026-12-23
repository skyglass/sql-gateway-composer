# Buffered Apply Batch

`dom~buffered-apply-batch~1`

The Buffered Apply Batch is the run of a buffered schema's unapplied log transactions that one database commit applies
(ADR-210): the longest run from the start that stays within `sgc.gateway.buffer.apply.max-transactions`,
`max-statements`, and `max-bytes`, and always at least one transaction, so a transaction larger than a limit is still
applied, alone. The limits bound a batch and refuse nothing; a limit below one is refused with `E-SGC-113`. The
limit of changed rows, `max-changed-rows`, belongs with them: it bounds one log transaction, not the batch, and a
transaction over it is kept as a dead letter at apply. Its rules
are the scenarios of [buffered_apply_batch.feature](buffered_apply_batch.feature), run by
`BufferedApplyBatchDomainAcceptanceTest`.

Needs: scn
