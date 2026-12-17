-- Serves the operator: the list of notifications that could not be delivered.
CREATE INDEX outbox_event_dead ON messaging.outbox_event (created_at) WHERE status = 'DEAD';
