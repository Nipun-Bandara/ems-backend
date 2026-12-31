-- Databases for the disposable load-test stack (load-tests/compose.yml), named like
-- the development stack's db/init.sql, plus ems_load_guard: the load-test tooling refuses
-- to seed or query any server that does not have it.
CREATE DATABASE ems_load_guard;
CREATE DATABASE identity_db;
CREATE DATABASE org_db;
CREATE DATABASE employee_db;
CREATE DATABASE leave_db;
CREATE DATABASE engagement_db;
CREATE DATABASE notification_db;
