-- One schema per module. The application may use them but not create anything in them.
-- Each later migration grants the exact privileges for the tables it creates.
CREATE SCHEMA ledger;
CREATE SCHEMA payments;
CREATE SCHEMA messaging;
CREATE SCHEMA audit;

GRANT USAGE ON SCHEMA ledger, payments, messaging, audit TO ledgerflow_app;
