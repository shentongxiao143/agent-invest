package com.agentinvest.common.util;

import com.agentinvest.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StockCodeValidatorTest {

    @Test
    void keepsMainlandNormalizationBehavior() {
        assertEquals("sh600519", StockCodeValidator.validate("600519"));
        assertEquals("sh600519", StockCodeValidator.validate("SH600519"));
        assertEquals("sz000001", StockCodeValidator.validate("000001"));
        assertEquals("sz300750", StockCodeValidator.validate("300750"));
        assertEquals("bj430047", StockCodeValidator.validate("430047"));
        assertEquals("bj920001", StockCodeValidator.validate("920001"));
        assertEquals("bj430047", StockCodeValidator.validate("bj430047"));
    }

    @Test
    void acceptsAndNormalizesHongKongCodes() {
        assertEquals("hk00700", StockCodeValidator.validate("hk00700"));
        assertEquals("hk00700", StockCodeValidator.validate("HK700"));
        assertEquals("hk00700", StockCodeValidator.validate("00700.HK"));
        assertEquals("hk00005", StockCodeValidator.validate("5.hk"));
        assertTrue(StockCodeValidator.isValid("hk00700"));
        assertTrue(StockCodeValidator.isValid("00700.HK"));
    }

    @Test
    void acceptsAndNormalizesUsCodes() {
        assertEquals("usaapl", StockCodeValidator.validate("usaapl"));
        assertEquals("usaapl", StockCodeValidator.validate("usAAPL"));
        assertEquals("usaapl", StockCodeValidator.validate("AAPL.US"));
        assertEquals("usbrk.b", StockCodeValidator.validate("usBRK.B"));
        assertEquals("usbrk.b", StockCodeValidator.validate("brk.b.us"));
        assertTrue(StockCodeValidator.isValid("usaapl"));
        assertTrue(StockCodeValidator.isValid("AAPL.US"));
    }

    @Test
    void rejectsMalformedOrDangerousCodes() {
        assertFalse(StockCodeValidator.isValid("hk123456"));
        assertFalse(StockCodeValidator.isValid("hk"));
        assertFalse(StockCodeValidator.isValid("us"));
        assertFalse(StockCodeValidator.isValid("us123"));
        assertFalse(StockCodeValidator.isValid("00700.HKX"));
        assertFalse(StockCodeValidator.isValid("usaapl;drop"));
        assertFalse(StockCodeValidator.isValid("hk00700'"));
        assertFalse(StockCodeValidator.isValid("us" + "a".repeat(20)));
        assertThrows(BusinessException.class, () -> StockCodeValidator.validate("00700.HKX"));
        assertThrows(BusinessException.class, () -> StockCodeValidator.validate("usaapl;drop"));
    }

    @Test
    void bareHkAndUsTickersRemainUnsupportedByValidator() {
        assertFalse(StockCodeValidator.isValid("00700"));
        assertFalse(StockCodeValidator.isValid("AAPL"));
        assertFalse(StockCodeValidator.isValid("BRK.B"));
    }
}
