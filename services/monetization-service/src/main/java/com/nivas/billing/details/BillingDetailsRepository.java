package com.nivas.billing.details;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@code billing_details}, one row per user (V11). */
@Repository
public class BillingDetailsRepository {

    private final JdbcClient jdbc;

    public BillingDetailsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<BillingDetails> find(UUID userId) {
        return jdbc.sql("""
                SELECT user_id, legal_name, gstin, address_line1, address_line2, city, state_code, pincode
                FROM billing_details WHERE user_id = :user
                """)
                .param("user", userId)
                .query((rs, n) -> new BillingDetails(rs.getObject("user_id", UUID.class), rs.getString("legal_name"),
                        rs.getString("gstin"), rs.getString("address_line1"), rs.getString("address_line2"),
                        rs.getString("city"), rs.getString("state_code"), rs.getString("pincode")))
                .optional();
    }

    public void save(BillingDetails details) {
        jdbc.sql("""
                INSERT INTO billing_details
                    (user_id, legal_name, gstin, address_line1, address_line2, city, state_code, pincode)
                VALUES (:user, :legalName, :gstin, :line1, :line2, :city, :state, :pincode)
                ON CONFLICT (user_id) DO UPDATE SET
                    legal_name = EXCLUDED.legal_name, gstin = EXCLUDED.gstin,
                    address_line1 = EXCLUDED.address_line1, address_line2 = EXCLUDED.address_line2,
                    city = EXCLUDED.city, state_code = EXCLUDED.state_code, pincode = EXCLUDED.pincode,
                    updated_at = now()
                """)
                .param("user", details.userId())
                .param("legalName", details.legalName())
                .param("gstin", details.gstin())
                .param("line1", details.addressLine1())
                .param("line2", details.addressLine2())
                .param("city", details.city())
                .param("state", details.stateCode())
                .param("pincode", details.pincode())
                .update();
    }
}
