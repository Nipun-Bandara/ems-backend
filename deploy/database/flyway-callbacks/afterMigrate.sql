-- Runs as the service's migrator role at the end of every successful pre-rollout migration Job
-- (deploy/database/migrate.sh). Gives the runtime role data access to every table and sequence
-- that exists now, including those this release just created, so the new pods start with the
-- privileges they need and nothing more. Idempotent. Not a versioned migration: it is never
-- recorded in the schema history and never runs in the application pods.
GRANT USAGE ON SCHEMA ${flyway:defaultSchema} TO ${ems_app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA ${flyway:defaultSchema} TO ${ems_app_role};
GRANT USAGE, SELECT, UPDATE ON ALL SEQUENCES IN SCHEMA ${flyway:defaultSchema} TO ${ems_app_role};
-- The schema history belongs to the migrator alone.
REVOKE ALL ON ${flyway:defaultSchema}.${flyway:table} FROM ${ems_app_role};
GRANT SELECT ON ${flyway:defaultSchema}.${flyway:table} TO ${ems_app_role};
