package io.ledgerflow.ledger;

enum Side {
    DEBIT("D"),
    CREDIT("C");

    private final String code;

    Side(String code) {
        this.code = code;
    }

    String code() {
        return code;
    }

    static Side ofCode(String code) {
        return DEBIT.code.equals(code) ? DEBIT : CREDIT;
    }

    Side opposite() {
        return this == DEBIT ? CREDIT : DEBIT;
    }
}
