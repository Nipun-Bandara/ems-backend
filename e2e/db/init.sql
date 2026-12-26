-- Databases for the disposable e2e stack (e2e/compose.yml). Same names as the
-- development stack's db/init.sql, plus ems_e2e_guard: the reset tooling checks
-- for it and refuses to touch any server that does not have it.
CREATE DATABASE ems_e2e_guard;
CREATE DATABASE identity_db;
CREATE DATABASE org_db;
CREATE DATABASE employee_db;
CREATE DATABASE leave_db;
CREATE DATABASE timesheet_db;
CREATE DATABASE claim_db;
CREATE DATABASE recruitment_db;
CREATE DATABASE engagement_db;
CREATE DATABASE document_db;
CREATE DATABASE notification_db;
