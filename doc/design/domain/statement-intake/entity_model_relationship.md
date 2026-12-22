# Statement Intake Entity Model

```mermaid
erDiagram
    REFERENCEDATABASE {
        string name
        string host
        int port
        string database
        string provider
    }
    DATABASEPROVIDERCATALOG {
        string names
    }
    PROVIDERDISCOVERY {
        string name
        string source
        string reason
    }
    CLIENTSESSION {
        string reference
        string schema
    }
    WIREPROTOCOLSERVER {
        string name
    }
    STATEMENTFORWARDER {
        string name
    }
    SCHEMACONFIGURATION {
        string schema
        string mode
        string reference
    }
    SCHEMADECLARATION {
        string schema
        string mode
        string reference
        string declaredBy
        timestamp declaredAt
    }
    DATABASEINSPECTION {
        string database
        boolean answered
        boolean schemaHeld
        boolean declarerMayDeclare
        int tables
        string otherWriters
        string captureProblems
    }
    DATABASESTATE {
        string database
        string state
    }
    EXCLUSIVEDECLARATION {
        string schema
        string outcome
        string warnings
    }
    GATEWAYSTATEMENT {
        string kind
        string schema
    }
    SESSIONFACTS {
        string role
        boolean inTransaction
        string usableSchemas
    }
    LISTEDSCHEMA {
        string schema
        string mode
        string reference
        string declaredBy
        timestamp declaredAt
    }
    SCHEMADECLARATIONDOMAINSERVICE {
        string name
    }
    STATEMENTANALYSIS {
        string kind
        string relations
    }
    STATEMENTROUTERDOMAINSERVICE {
        string name
    }
    ROUTEDECISION {
        string route
        string reference
        string refusal
    }
    LONGREAD {
        string queryId
        string key
        string login
        string sql
        string state
        timestamp startedAt
        timestamp endedAt
        long rowCount
        string leaseHolder
    }
    PROTOCOLSESSIONS {
        int sessionLimit
        duration drainTimeout
    }
    PROTOCOLSESSIONS ||--o{ CLIENTSESSION : "bounds and drains"
    CLIENTSESSION ||--o{ LONGREAD : "submits, with its own login"
    REFERENCEDATABASE ||--o{ LONGREAD : "runs"
    DATABASEPROVIDERCATALOG ||--o{ PROVIDERDISCOVERY : "decides from"
    REFERENCEDATABASE }o--|| DATABASEPROVIDERCATALOG : "names a provider of"
    WIREPROTOCOLSERVER ||--o{ CLIENTSESSION : "serves, with the client's own login"
    REFERENCEDATABASE ||--o{ CLIENTSESSION : "is the database of"
    CLIENTSESSION ||--o{ STATEMENTANALYSIS : "sends statements analyzed as"
    STATEMENTFORWARDER ||--o{ ROUTEDECISION : "admits a statement by"
    STATEMENTROUTERDOMAINSERVICE ||--o{ ROUTEDECISION : "decides"
    STATEMENTANALYSIS ||--|| ROUTEDECISION : "is routed by"
    SCHEMACONFIGURATION }o--o{ ROUTEDECISION : "decides the mode of"
    SCHEMACONFIGURATION }o--|| REFERENCEDATABASE : "names"
    CLIENTSESSION ||--o{ GATEWAYSTATEMENT : "sends"
    CLIENTSESSION ||--|| SESSIONFACTS : "tells"
    SCHEMADECLARATIONDOMAINSERVICE ||--o{ LISTEDSCHEMA : "lists, by the session facts"
    SCHEMADECLARATION ||--|| SCHEMACONFIGURATION : "holds"
    SCHEMADECLARATION ||--o| LISTEDSCHEMA : "is shown to one client as"
    SCHEMADECLARATIONDOMAINSERVICE ||--o{ EXCLUSIVEDECLARATION : "decides, from the inspections"
    EXCLUSIVEDECLARATION ||--|{ DATABASEINSPECTION : "is decided from one per database"
    SCHEMADECLARATION ||--o{ DATABASESTATE : "has one per database"
```
