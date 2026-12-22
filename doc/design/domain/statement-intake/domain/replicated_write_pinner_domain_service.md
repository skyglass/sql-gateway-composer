# Replicated Write Pinner Domain Service

`dom~replicated-write-pinner-domain-service~1`

The Replicated Write Pinner decides a write into an exclusive replicable virtual schema from the rewrite its database
provider made (ADR-154, ADR-214, `keep-replicated-writes-the-same-on-every-database`). A write the provider cannot pin,
because it is no single INSERT, UPDATE, DELETE, or MERGE, is refused (`0A000`, `E-SGC-165`); a value the provider
cannot keep the same is refused with the provider's own rule and message; and a write that reads a relation outside the
schema is refused (`0A000`, `E-SGC-164`), since its rows may differ on each database, while a name without a schema
is found in the session's schema. A pinned write keeps one slot per value, and a value it reads from the session takes
the client's own: the login for `current_user`, the session's schema for `current_schema`; and the pinned write keeps
its route into the schema's transaction log and the session's settings, which every database applies it with. Its
drawn numbers and UUIDs are drawn once at intake and its acceptance time is left to the transaction log, so the
gateway decides those slots, and a resend of the same transaction may have other values in them. A client may write only as
a member, without the role's privileges, of a role that holds the write's privileges on its table: otherwise the write
is refused (`42501`, `E-SGC-166`, whose mitigation asks the DBA for the membership), and when the database cannot be
asked, it is refused too (`08001`, `E-SGC-167`). Each refusal names its rule, by which it is counted. Its rules are
the scenarios of [replicated_write_pinner_domain_service.feature](replicated_write_pinner_domain_service.feature), run
by `ReplicatedWritePinnerDomainServiceDomainAcceptanceTest`.

Needs: scn
