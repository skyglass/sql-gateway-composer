# Unapplied Entry Age Domain Service

`dom~unapplied-entry-age-domain-service~1`

The Unapplied Entry Age Domain Service watches how long the oldest unapplied log transaction of each schema has waited,
measured from the time the instance group accepted it, so an operator sees a stuck apply before its clients ask. A
schema whose age passes `sgc.gateway.buffer.apply.unapplied-age-limit` is warned of once with `W-SGC-178`, and again
only after its age came back within the limit; a limit that is not positive is refused with `E-SGC-179`. Its rules are
the scenarios of [unapplied_entry_age_domain_service.feature](unapplied_entry_age_domain_service.feature), run by
`UnappliedEntryAgeDomainServiceDomainAcceptanceTest`.

Needs: scn
