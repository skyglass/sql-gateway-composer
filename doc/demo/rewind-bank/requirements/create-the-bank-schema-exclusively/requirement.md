# Create the Bank Schema Exclusively

`req~rewind-bank.create-the-bank-schema-exclusively~1`

Dana, Rewind Bank's DBA, must be able to declare the empty schema `bank` on the reference and one subscriber as an
exclusive replicable virtual schema through the gateway, see both databases `ready`, and be told that a table can be
created in it only once its transaction log is written.

Status: proposed

Covers:
- `feat~rewind-bank~1`

Needs: scn
