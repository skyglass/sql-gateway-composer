-- Every declaration of an exclusive replicable virtual schema has its own log identity, which each of its logged
-- transactions carries: a DROP ends that log, and a new declaration starts a log of its own (ADR-154).
ALTER TABLE sgc.sgc_gateway_schema ADD COLUMN log_identity TEXT;
UPDATE sgc.sgc_gateway_schema SET log_identity = gen_random_uuid()::text WHERE mode = 'EXCLUSIVE_REPLICABLE';
