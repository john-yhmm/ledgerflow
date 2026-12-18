-- What was sold, by whom, and the one payment that pays for it. An order and its items never change: changes after
-- payment are refunds. See ADR 0015.
CREATE SCHEMA orders;
GRANT USAGE ON SCHEMA orders TO ledgerflow_app;

CREATE TABLE orders.seller (
    id         uuid        PRIMARY KEY,
    name       text        NOT NULL CONSTRAINT seller_name_length CHECK (length(name) BETWEEN 1 AND 200),
    created_at timestamptz NOT NULL DEFAULT now()
);

-- "order" is a reserved word in SQL.
CREATE TABLE orders.customer_order (
    id              uuid        PRIMARY KEY,
    order_reference text        NOT NULL CONSTRAINT customer_order_one_per_reference UNIQUE
                                         CONSTRAINT customer_order_reference_length
                                         CHECK (length(order_reference) BETWEEN 1 AND 64),
    -- One expected payment for the whole order. payments knows nothing about orders; the reference points this way.
    payment_id      uuid        NOT NULL CONSTRAINT customer_order_one_per_payment UNIQUE
                                         CONSTRAINT customer_order_payment_exists REFERENCES payments.payment (id),
    total_minor     bigint      NOT NULL CONSTRAINT customer_order_total_positive CHECK (total_minor > 0),
    currency        char(3)     NOT NULL CONSTRAINT customer_order_currency_supported CHECK (currency = 'THB'),
    created_at      timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE orders.order_item (
    order_id         uuid     NOT NULL CONSTRAINT order_item_order_exists REFERENCES orders.customer_order (id),
    line_no          smallint NOT NULL CONSTRAINT order_item_line_no_range CHECK (line_no BETWEEN 1 AND 100),
    seller_id        uuid     NOT NULL CONSTRAINT order_item_seller_exists REFERENCES orders.seller (id),
    description      text     NOT NULL CONSTRAINT order_item_description_length
                                       CHECK (length(description) BETWEEN 1 AND 200),
    quantity         integer  NOT NULL CONSTRAINT order_item_quantity_positive CHECK (quantity > 0),
    unit_price_minor bigint   NOT NULL CONSTRAINT order_item_unit_price_positive CHECK (unit_price_minor > 0),
    amount_minor     bigint   NOT NULL,
    PRIMARY KEY (order_id, line_no),
    -- numeric, because a bigint product that overflows would be an error of its own and not this one.
    CONSTRAINT order_item_amount_is_quantity_times_price CHECK (amount_minor = quantity::numeric * unit_price_minor)
);

-- An order adds up: its total is the sum of its items, and its payment expects exactly that. Deferred, because the
-- items are written after the order. Every inserted item queues the check again, so an item added after an early run
-- of it, or in a later transaction, is checked as well.
CREATE FUNCTION orders.check_order_adds_up() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    checked_id    uuid;
    checked       orders.customer_order%ROWTYPE;
    items         numeric;
    paid_amount   bigint;
    paid_currency char(3);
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

    SELECT p.amount_minor, p.currency INTO STRICT paid_amount, paid_currency
    FROM payments.payment p WHERE p.id = checked.payment_id;
    IF (paid_amount, paid_currency) IS DISTINCT FROM (checked.total_minor, checked.currency) THEN
        RAISE EXCEPTION 'Order % does not match the amount of its payment %', checked.id, checked.payment_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'customer_order_matches_payment';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER customer_order_adds_up
    AFTER INSERT ON orders.customer_order
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION orders.check_order_adds_up();

CREATE CONSTRAINT TRIGGER order_item_adds_up
    AFTER INSERT ON orders.order_item
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION orders.check_order_adds_up();

-- Read and insert only: nothing here is ever changed or deleted by the application.
GRANT SELECT ON orders.seller, orders.customer_order, orders.order_item TO ledgerflow_app;
GRANT INSERT (id, name) ON orders.seller TO ledgerflow_app;
GRANT INSERT (id, order_reference, payment_id, total_minor, currency) ON orders.customer_order TO ledgerflow_app;
GRANT INSERT (order_id, line_no, seller_id, description, quantity, unit_price_minor, amount_minor)
    ON orders.order_item TO ledgerflow_app;

-- Registering a seller or an order needs no reason, like registering a payment.
ALTER TABLE audit.operator_action DROP CONSTRAINT operator_action_known;
ALTER TABLE audit.operator_action ADD CONSTRAINT operator_action_known CHECK (action IN (
    'PAYMENT_REGISTERED', 'PROVIDER_EVENT_REQUEUED', 'OUTBOX_EVENT_REQUEUED', 'CAPTURE_ENTRY_CORRECTED',
    'CAPTURE_ACCEPTED', 'PROVIDER_EVENT_CLOSED', 'SELLER_REGISTERED', 'ORDER_CREATED'));
ALTER TABLE audit.operator_action DROP CONSTRAINT operator_action_reason_given;
ALTER TABLE audit.operator_action ADD CONSTRAINT operator_action_reason_given
    CHECK (action IN ('PAYMENT_REGISTERED', 'SELLER_REGISTERED', 'ORDER_CREATED')
           OR length(trim(coalesce(reason, ''))) > 0);
