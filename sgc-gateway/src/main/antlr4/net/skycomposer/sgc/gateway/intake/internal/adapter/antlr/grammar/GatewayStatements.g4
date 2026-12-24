/*
 * The gateway's own statements (ADR-66), recognized before a statement reaches any database plugin, and the same for
 * every database: they list the declarations and registrations, show the outcome of an asynchronous transaction,
 * retry a dead letter of the transaction log, and
 * recognize the removed declaration statements only
 * to refuse them, since a schema needs no declaration (ADR-173); they submit, follow, fetch, and cancel long reads with
 * the functions of the schema sgc (ADR-144); they declare and end exclusive replicable virtual schemas (ADR-154).
 * Keywords are case-insensitive.
 */
grammar GatewayStatements;

options { caseInsensitive = true; }

statement
    : (createSchema | dropSchema | createExclusive | dropExclusive | showSchemas | showOutcome | retryDeadLetter
      | submitQuery
      | queryStatus | queryResult | cancelQuery)
      SEMI? EOF
    ;

createSchema
    : CREATE GATEWAY SCHEMA schema=name (USING database=name)? (AT reference=name)?
    ;

dropSchema
    : DROP GATEWAY SCHEMA schema=name
    ;

createExclusive
    : CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA schema=name USING POSTGRESQL AT databases+=name
      (COMMA databases+=name)* exclusiveOption?
    ;

exclusiveOption
    : WITH TRANSACTION_LOG EQ STRING
    | BASED ON ICEBERG name (DOT name)*
    | BASED ON POSTGRESQL SCHEMA name
    ;

dropExclusive
    : DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA schema=name
    ;

showSchemas
    : SHOW GATEWAY SCHEMAS
    ;

showOutcome
    : SHOW GATEWAY OUTCOME asked=STRING (WAIT duration=STRING)?
    ;

retryDeadLetter
    : RETRY GATEWAY DEAD LETTER transactionId=STRING
    ;

submitQuery
    : SELECT SGC DOT SUBMIT_QUERY LPAREN read=STRING COMMA key=STRING RPAREN
    ;

queryStatus
    : SELECT STAR FROM SGC DOT QUERY_STATUS LPAREN queryId=STRING RPAREN
    ;

queryResult
    : SELECT STAR FROM SGC DOT QUERY_RESULT LPAREN queryId=STRING RPAREN (LIMIT limit=INTEGER)? (OFFSET offset=INTEGER)?
    ;

cancelQuery
    : SELECT SGC DOT CANCEL_QUERY LPAREN queryId=STRING RPAREN
    ;

name
    : IDENTIFIER
    | QUOTED_IDENTIFIER
    | SGC
    | EXCLUSIVE
    | REPLICABLE
    | VIRTUAL
    | POSTGRESQL
    | TRANSACTION_LOG
    | BASED
    | ICEBERG
    ;

CREATE  : 'CREATE';
DROP    : 'DROP';
SHOW    : 'SHOW';
GATEWAY : 'GATEWAY';
SCHEMAS : 'SCHEMAS';
SCHEMA  : 'SCHEMA';
USING   : 'USING';
OUTCOME : 'OUTCOME';
WAIT    : 'WAIT';
RETRY   : 'RETRY';
DEAD    : 'DEAD';
LETTER  : 'LETTER';
AT      : 'AT';
SELECT  : 'SELECT';
FROM    : 'FROM';
LIMIT   : 'LIMIT';
OFFSET  : 'OFFSET';
SGC     : 'SGC';
EXCLUSIVE  : 'EXCLUSIVE';
REPLICABLE : 'REPLICABLE';
VIRTUAL    : 'VIRTUAL';
POSTGRESQL : 'POSTGRESQL';
WITH       : 'WITH';
TRANSACTION_LOG : 'TRANSACTION_LOG';
BASED      : 'BASED';
ON         : 'ON';
ICEBERG    : 'ICEBERG';
EQ         : '=';
SUBMIT_QUERY : 'SUBMIT_QUERY';
QUERY_STATUS : 'QUERY_STATUS';
QUERY_RESULT : 'QUERY_RESULT';
CANCEL_QUERY : 'CANCEL_QUERY';
DOT     : '.';
STAR    : '*';
COMMA   : ',';
LPAREN  : '(';
RPAREN  : ')';
INTEGER : [0-9]+;
SEMI    : ';';

IDENTIFIER        : [A-Z_] [A-Z_0-9$]*;
QUOTED_IDENTIFIER : '"' ('""' | ~'"')+ '"';
STRING            : '\'' ('\'\'' | ~'\'')* '\'';

WHITESPACE    : [ \t\r\n]+ -> skip;
LINE_COMMENT  : '--' ~[\r\n]* -> skip;
BLOCK_COMMENT : '/*' .*? '*/' -> skip;
