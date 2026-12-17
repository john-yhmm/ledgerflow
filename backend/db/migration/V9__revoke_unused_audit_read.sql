-- The application writes the audit log and never reads it.
REVOKE SELECT ON audit.operator_action FROM ledgerflow_app;
