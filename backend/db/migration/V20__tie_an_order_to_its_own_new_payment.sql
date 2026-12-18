-- From the review of LF-013. An order could be tied to any payment of the same amount: one registered for another order
-- reference, or one that is captured already. The merchant would then be told another reference, and a payment
-- registered on its own could be split among sellers. An order's payment is new: same reference, nothing captured.
CREATE OR REPLACE FUNCTION orders.check_order_adds_up() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    checked_id uuid;
    checked    orders.customer_order%ROWTYPE;
    items      numeric;
    paid       payments.payment%ROWTYPE;
BEGIN
    -- Two statements, because PL/pgSQL checks every field that an expression names against the row it gets.
    IF TG_TABLE_NAME = 'customer_order' THEN
        checked_id := NEW.id;
    ELSE
        checked_id := NEW.order_id;
    END IF;
    SELECT o.* INTO STRICT checked FROM orders.customer_order o WHERE o.id = checked_id;

    SELECT sum(i.amount_minor) INTO items FROM orders.order_item i WHERE i.order_id = checked.id;
    IF items IS DISTINCT FROM checked.total_minor THEN
        RAISE EXCEPTION 'Order % has a total of % and items of %', checked.id, checked.total_minor, coalesce(items, 0)
            USING ERRCODE = 'check_violation', CONSTRAINT = 'customer_order_adds_up';
    END IF;

    SELECT p.* INTO STRICT paid FROM payments.payment p WHERE p.id = checked.payment_id;
    IF (paid.amount_minor, paid.currency, paid.order_reference)
            IS DISTINCT FROM (checked.total_minor, checked.currency, checked.order_reference) THEN
        RAISE EXCEPTION 'Order % does not match its payment %', checked.id, checked.payment_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'customer_order_matches_payment';
    END IF;
    -- Only when the order is written. Later, its payment is captured like any other.
    IF TG_TABLE_NAME = 'customer_order' AND paid.status <> 'PENDING' THEN
        RAISE EXCEPTION 'Order % names payment %, which the provider has reported on already', checked.id, paid.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'customer_order_payment_is_new';
    END IF;
    RETURN NULL;
END
$$;

-- Orders and items never change, also not by the owner in a migration: the ledger refuses that in the same way. Changes
-- after payment are refunds.
CREATE FUNCTION orders.reject_change() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION '% in % never changes', TG_TABLE_NAME, TG_TABLE_SCHEMA
        USING ERRCODE = 'restrict_violation', CONSTRAINT = TG_NAME;
END
$$;

CREATE TRIGGER customer_order_never_changes BEFORE UPDATE OR DELETE ON orders.customer_order
    FOR EACH ROW EXECUTE FUNCTION orders.reject_change();
CREATE TRIGGER customer_order_never_truncated BEFORE TRUNCATE ON orders.customer_order
    FOR EACH STATEMENT EXECUTE FUNCTION orders.reject_change();
CREATE TRIGGER order_item_never_changes BEFORE UPDATE OR DELETE ON orders.order_item
    FOR EACH ROW EXECUTE FUNCTION orders.reject_change();
CREATE TRIGGER order_item_never_truncated BEFORE TRUNCATE ON orders.order_item
    FOR EACH STATEMENT EXECUTE FUNCTION orders.reject_change();
