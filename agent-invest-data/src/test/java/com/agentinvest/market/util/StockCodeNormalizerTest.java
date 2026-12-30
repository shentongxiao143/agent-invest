package com.agentinvest.market.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StockCodeNormalizerTest {

    @Test
    void normalizesHongKongFormatsToFiveDigitPrefixedCode() {
        assertEquals("hk00700", StockCodeNormalizer.normalizeStockCode("hk00700"));
        assertEquals("hk00700", StockCodeNormalizer.normalizeStockCode("hk700"));
        assertEquals("hk00700", StockCodeNormalizer.normalizeStockCode("00700.HK"));
        assertEquals("hk00700", StockCodeNormalizer.normalizeStockCode("00700"));
        assertEquals("hk00005", StockCodeNormalizer.normalizeStockCode("5"));
        assertTrue(StockCodeNormalizer.isHkCode("00700.HK"));
        assertFalse(StockCodeNormalizer.isHkCode("hk123456"));
        assertFalse(StockCodeNormalizer.isHkCode("600519.HK"));
    }

    @Test
    void normalizesUsFormatsToLowercasePrefixedTicker() {
        assertEquals("usaapl", StockCodeNormalizer.normalizeStockCode("usaapl"));
        assertEquals("usaapl", StockCodeNormalizer.normalizeStockCode("usAAPL"));
        assertEquals("usaapl", StockCodeNormalizer.normalizeStockCode("AAPL.US"));
        assertEquals("usaapl", StockCodeNormalizer.normalizeStockCode("AAPL"));
        assertEquals("usbrk.b", StockCodeNormalizer.normalizeStockCode("BRK.B"));
        assertEquals("usbrk.b", StockCodeNormalizer.normalizeStockCode("usBRK.B"));
        assertTrue(StockCodeNormalizer.isUsCode("AAPL.US"));
        assertFalse(StockCodeNormalizer.isUsCode("us123"));
        assertFalse(StockCodeNormalizer.isUsCode("600519.US"));
    }

    @Test
    void keepsMainlandDetectionStrict() {
        assertTrue(StockCodeNormalizer.isMainlandCode("600519"));
        assertTrue(StockCodeNormalizer.isMainlandCode("000001.SZ"));
        assertTrue(StockCodeNormalizer.isMainlandCode("BJ430047"));
        assertFalse(StockCodeNormalizer.isMainlandCode("hk00700"));
        assertFalse(StockCodeNormalizer.isMainlandCode("usaapl"));
    }

    @Test
    void rejectsInvalidSuffixFormsInsteadOfCoercingThem() {
        assertEquals("600519.hk", StockCodeNormalizer.normalizeStockCode("600519.HK"));
        assertFalse(StockCodeNormalizer.isHkCode("600519.HK"));
        assertEquals("600519.us", StockCodeNormalizer.normalizeStockCode("600519.US"));
        assertFalse(StockCodeNormalizer.isUsCode("600519.US"));
        assertEquals("hk123456", StockCodeNormalizer.normalizeStockCode("hk123456"));
        assertFalse(StockCodeNormalizer.isHkCode("hk123456"));
    }
}
