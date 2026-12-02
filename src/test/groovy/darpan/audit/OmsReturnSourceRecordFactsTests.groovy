package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-446 (Aditi 2026-12-02 on R2 F-100051, return 633014: "why the blanks for channel and customer"). A HotWax return's
 * card rows Customer, Sales channel and Channel, from what the returns read now carries. Pure: no Moqui.
 */
class OmsReturnSourceRecordFactsTests {

    /** 633014 as the read now stores it: no origin order, no channel, from HotWax's placeholder account. */
    private static final Map HAPPINESS_GUARANTEE = [returnId: "633014", statusId: "RETURN_COMPLETED", fromPartyId: "HAPPINESS_GUARANTEE",
                                                    returnFromAccount: "HAPPINESS_GUARANTEE", returnTotal: 221]

    @Test
    void aReturnWithNoChannelIsNamedByTheAccountItIsFrom() {
        assertEquals("HAPPINESS_GUARANTEE", AuditRecordFacts.recordFacts(HAPPINESS_GUARANTEE, "return").channel)
        assertEquals("AFTSHIP_RTN_CHANNEL", AuditRecordFacts.recordFacts(HAPPINESS_GUARANTEE + [returnChannelEnumId: "AFTSHIP_RTN_CHANNEL"], "return").channel,
                "its own channel first")
        assertNull(AuditRecordFacts.recordFacts([returnId: "633819", fromPartyId: "M505684"], "return").channel, "a customer is not a channel")
    }

    @Test
    void aReturnsSalesChannelIsItsOriginOrdersInWords() {
        Closure<String> of = { String code -> AuditRecordFacts.recordFacts([returnId: "M1", orderSalesChannelEnumId: code], "return").salesChannel }
        // gorjana's origin orders, 2026-12-02: POS 27, web 24, Fuego 5, CSR 2, Loop 1, AfterShip 1 of 60.
        assertEquals(["POS", "Web", "Csr", "Fuego", "Aftship", "Loop exch"],
                ["POS_SALES_CHANNEL", "WEB_SALES_CHANNEL", "CSR_SALES_CHANNEL", "FUEGO_SALES_CHNL", "AFTSHIP_SALES_CNL", "LOOP_EXCH"].collect(of))
        assertNull(of(null))
    }

    @Test
    void anOrderlessReturnsCustomerIsTheOneItIsFrom() {
        assertEquals("Cristina Mieth", AuditRecordFacts.recordFacts([returnId: "633819", customerName: "Cristina Mieth"], "return").customer)
    }
}
