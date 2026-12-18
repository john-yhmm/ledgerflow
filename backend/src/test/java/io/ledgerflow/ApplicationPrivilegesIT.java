package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.testing.DatabaseTest;
import org.junit.jupiter.api.Test;

/**
 * Everything the application's role may do, as PostgreSQL sees it. A migration that grants more, or forgets to, fails
 * here. Whoever changes this list decides it on purpose, together with docs/security/authorization-matrix.md.
 */
class ApplicationPrivilegesIT extends DatabaseTest {

    @Test
    void the_application_has_exactly_these_privileges() {
        assertThat(asSuperuser("""
                        SELECT table_schema || '.' || table_name || ' ' || privilege_type || ' '
                                   || string_agg(column_name, ',' ORDER BY column_name) AS privilege
                        FROM information_schema.column_privileges
                        WHERE grantee IN ('ledgerflow_app', 'PUBLIC')
                          AND table_schema NOT IN ('pg_catalog', 'information_schema')
                        GROUP BY table_schema, table_name, privilege_type
                        HAVING privilege_type <> 'SELECT'
                        ORDER BY 1"""))
                .extracting(row -> row.get("privilege"))
                .containsExactly(
                        "audit.operator_action INSERT action,operator,reason,subject_id",
                        "ledger.journal_entry INSERT accounting_date,correlation_id,currency,effective_at,id,"
                                + "posting_type,revision,source_id,total_minor",
                        "ledger.journal_line INSERT account_code,amount_minor,entry_id,line_no,payment_id,side",
                        "messaging.outbox_event INSERT correlation_id,id,payload,subject_id,type",
                        "messaging.outbox_event UPDATE attempt_limit,attempts,finished_at,last_error,next_attempt_at,"
                                + "status",
                        "orders.customer_order INSERT currency,id,order_reference,payment_id,total_minor",
                        "orders.order_item INSERT amount_minor,description,line_no,order_id,quantity,seller_id,"
                                + "unit_price_minor",
                        "orders.seller INSERT id,name",
                        "payments.payment INSERT amount_minor,currency,id,order_reference,provider,"
                                + "provider_payment_id,status,version",
                        "payments.payment UPDATE captured_amount_minor,captured_at,status,version",
                        "payments.provider_event INSERT body,correlation_id,id,key_id,provider,sent_at,signature,"
                                + "webhook_id",
                        "payments.provider_event UPDATE attempt_limit,attempts,event_type,finished_at,last_error,"
                                + "next_attempt_at,occurred_at,provider_payment_id,reason_code,reported_amount_minor,"
                                + "reported_currency,status",
                        "payments.unmatched_capture INSERT amount_minor,currency,id,occurred_at,provider,"
                                + "provider_payment_id,unreadable_in_event",
                        "payments.unmatched_capture UPDATE released_at");
    }

    @Test
    void the_application_can_read_everything_except_the_audit_log_and_delete_nothing() {
        assertThat(asSuperuser("""
                        SELECT table_schema || '.' || table_name || ' ' || privilege_type AS privilege
                        FROM information_schema.table_privileges
                        WHERE grantee IN ('ledgerflow_app', 'PUBLIC')
                          AND table_schema NOT IN ('pg_catalog', 'information_schema')
                        ORDER BY 1"""))
                .extracting(row -> row.get("privilege"))
                .containsExactly(
                        "ledger.journal_entry SELECT",
                        "ledger.journal_line SELECT",
                        "ledger.ledger_account SELECT",
                        "messaging.outbox_event SELECT",
                        "orders.customer_order SELECT",
                        "orders.order_item SELECT",
                        "orders.seller SELECT",
                        "payments.payment SELECT",
                        "payments.provider_event SELECT",
                        "payments.unmatched_capture SELECT");
    }
}
