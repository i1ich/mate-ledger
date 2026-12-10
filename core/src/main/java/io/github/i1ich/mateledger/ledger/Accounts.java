package io.github.i1ich.mateledger.ledger;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Creates and finds ledger accounts. Account rows belong to the ledger package, like postings. */
@Repository
public class Accounts {

    private final JdbcClient jdbc;

    public Accounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public CustomerAccounts createCustomerAccounts(UUID customerId, String currency) {
        return new CustomerAccounts(
                insert("CUSTOMER_PENDING", "LIABILITY", "CUSTOMER", customerId, currency),
                insert("CUSTOMER_AVAILABLE", "LIABILITY", "CUSTOMER", customerId, currency),
                insert("CUSTOMER_HELD", "LIABILITY", "CUSTOMER", customerId, currency));
    }

    public long createMerchantPayable(UUID merchantId, String currency) {
        return insert("MERCHANT_PAYABLE", "LIABILITY", "MERCHANT", merchantId, currency);
    }

    public CustomerAccounts customerAccounts(UUID customerId, String currency) {
        return new CustomerAccounts(
                owned("CUSTOMER_PENDING", "CUSTOMER", customerId, currency),
                owned("CUSTOMER_AVAILABLE", "CUSTOMER", customerId, currency),
                owned("CUSTOMER_HELD", "CUSTOMER", customerId, currency));
    }

    public long merchantPayable(UUID merchantId, String currency) {
        return owned("MERCHANT_PAYABLE", "MERCHANT", merchantId, currency);
    }

    /** Platform accounts are seeded by migration, one per code and currency. */
    public long platform(String code, String currency) {
        return jdbc.sql("SELECT id FROM core.account WHERE code = ? AND owner_type = 'PLATFORM' AND currency = ?")
                .params(code, currency)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("platform account %s/%s is not seeded".formatted(code, currency)));
    }

    /** True if the account is the merchant's own or belongs to one of its customers. */
    public boolean visibleToMerchant(long accountId, UUID merchantId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM core.account a
                    WHERE a.id = :accountId
                      AND ((a.owner_type = 'MERCHANT' AND a.owner_id = :merchantId)
                        OR (a.owner_type = 'CUSTOMER' AND a.owner_id IN (
                               SELECT c.id FROM core.customer c WHERE c.merchant_id = :merchantId))))
                """)
                .param("accountId", accountId)
                .param("merchantId", merchantId)
                .query(Boolean.class)
                .single();
    }

    private long insert(String code, String type, String ownerType, UUID ownerId, String currency) {
        return jdbc.sql("""
                INSERT INTO core.account (code, type, owner_type, owner_id, currency)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id
                """)
                .params(code, type, ownerType, ownerId, currency)
                .query(Long.class)
                .single();
    }

    private long owned(String code, String ownerType, UUID ownerId, String currency) {
        return jdbc.sql("SELECT id FROM core.account WHERE code = ? AND owner_type = ? AND owner_id = ? AND currency = ?")
                .params(code, ownerType, ownerId, currency)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "no %s account for %s %s in %s".formatted(code, ownerType, ownerId, currency)));
    }
}
