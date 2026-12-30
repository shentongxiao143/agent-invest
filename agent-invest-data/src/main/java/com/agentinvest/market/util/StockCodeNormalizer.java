package com.agentinvest.market.util;

import lombok.experimental.UtilityClass;

import java.util.regex.Pattern;

/**
 * 股票代码标准化工具类
 * 处理不同格式的股票代码，转换为统一的交易所前缀格式（如 sh600519、sz000001）
 */
@UtilityClass
public class StockCodeNormalizer {

    private static final Pattern PATTERN_SH_CODE = Pattern.compile("^sh\\d{6}$");
    private static final Pattern PATTERN_SZ_CODE = Pattern.compile("^sz\\d{6}$");
    private static final Pattern PATTERN_BJ_CODE = Pattern.compile("^bj\\d{6}$");
    private static final Pattern PATTERN_HK_CODE = Pattern.compile("^hk\\d{5}$");
    private static final Pattern PATTERN_HK_LOOSE = Pattern.compile("^hk(\\d{1,5})$");
    private static final Pattern PATTERN_HK_SUFFIX = Pattern.compile("^(\\d{1,5})\\.hk$");
    private static final Pattern PATTERN_US_CODE = Pattern.compile("^us([a-z][a-z0-9.\\-]{0,14})$");
    private static final Pattern PATTERN_US_SUFFIX = Pattern.compile("^([a-z][a-z0-9.\\-]{0,14})\\.us$");
    private static final Pattern PATTERN_US_TICKER = Pattern.compile("^[a-z][a-z0-9.\\-]{0,14}$");
    private static final Pattern PATTERN_BARE_HK = Pattern.compile("^\\d{1,5}$");
    private static final Pattern PATTERN_BARE_SH = Pattern.compile("^6\\d{5}$");
    private static final Pattern PATTERN_BARE_SZ = Pattern.compile("^[03]\\d{5}$");
    private static final Pattern PATTERN_BARE_BJ = Pattern.compile("^[48]\\d{5}$|^920\\d{3}$");

    /**
     * 标准化股票代码
     * 支持多种输入格式：
     * - 600519.SH -> sh600519
     * - 000001.SZ -> sz000001
     * - sh600519 -> sh600519 (不变)
     * - 600519 -> sh600519 (自动识别上海)
     * - 000001 -> sz000001 (自动识别深圳)
     * - 00700.HK / hk700 / 00700 -> hk00700 (港股，补足五位)
     * - AAPL.US / usAAPL / AAPL / BRK.B -> usaapl / usbrk.b (美股)
     *
     * @param stockCode 原始股票代码
     * @return 标准化后的代码（小写交易所前缀 + 代码）
     */
    public static String normalizeStockCode(String stockCode) {
        if (stockCode == null) {
            return "";
        }
        String code = stockCode.trim().toLowerCase();
        if (code.isEmpty()) {
            return "";
        }
        if (code.endsWith(".sh")) {
            return "sh" + code.substring(0, code.length() - 3);
        }
        if (code.endsWith(".sz")) {
            return "sz" + code.substring(0, code.length() - 3);
        }
        if (code.endsWith(".bj")) {
            return "bj" + code.substring(0, code.length() - 3);
        }
        if (PATTERN_HK_SUFFIX.matcher(code).matches()) {
            return "hk" + padHkDigits(code.substring(0, code.length() - 3));
        }
        if (PATTERN_US_SUFFIX.matcher(code).matches()) {
            return "us" + code.substring(0, code.length() - 3);
        }
        if (PATTERN_SH_CODE.matcher(code).matches()
                || PATTERN_SZ_CODE.matcher(code).matches()
                || PATTERN_BJ_CODE.matcher(code).matches()
                || PATTERN_HK_CODE.matcher(code).matches()
                || PATTERN_US_CODE.matcher(code).matches()) {
            return code;
        }
        var hkLoose = PATTERN_HK_LOOSE.matcher(code);
        if (hkLoose.matches()) {
            return "hk" + padHkDigits(hkLoose.group(1));
        }
        // 带交易所示意（前缀/后缀）但格式不完整的代码保持原样，避免被误判为美股 ticker。
        if (code.startsWith("hk") || code.startsWith("us")
                || code.endsWith(".hk") || code.endsWith(".us")) {
            return code;
        }
        if (PATTERN_US_TICKER.matcher(code).matches()) {
            return "us" + code;
        }
        if (PATTERN_BARE_SH.matcher(code).matches()) {
            return "sh" + code;
        }
        if (PATTERN_BARE_SZ.matcher(code).matches()) {
            return "sz" + code;
        }
        if (PATTERN_BARE_BJ.matcher(code).matches()) {
            return "bj" + code;
        }
        if (PATTERN_BARE_HK.matcher(code).matches()) {
            return "hk" + padHkDigits(code);
        }
        return code;
    }

    /** 是否为境内 A 股代码（sh/sz/bj 六位）。 */
    public static boolean isMainlandCode(String stockCode) {
        String code = normalizeStockCode(stockCode);
        return PATTERN_SH_CODE.matcher(code).matches()
                || PATTERN_SZ_CODE.matcher(code).matches()
                || PATTERN_BJ_CODE.matcher(code).matches();
    }

    /** 是否为港股代码（标准化后 hk + 五位数字）。 */
    public static boolean isHkCode(String stockCode) {
        return PATTERN_HK_CODE.matcher(normalizeStockCode(stockCode)).matches();
    }

    /** 是否为美股代码（标准化后 us + ticker）。 */
    public static boolean isUsCode(String stockCode) {
        return PATTERN_US_CODE.matcher(normalizeStockCode(stockCode)).matches();
    }

    private static String padHkDigits(String digits) {
        return "0".repeat(Math.max(0, 5 - digits.length())) + digits;
    }

    /**
     * 标准化 K 线周期
     *
     * @param period 原始周期（day/daily/d, week/weekly/w, month/monthly/m, year/yearly/y）
     * @return 标准化周期（day/week/month/year）
     */
    public static boolean isSupportedPeriod(String period) {
        return period != null && java.util.Set.of("day", "daily", "d", "week", "weekly", "w",
                "month", "monthly", "m", "year", "yearly", "y")
                .contains(period.trim().toLowerCase(java.util.Locale.ROOT));
    }

    public static String normalizePeriod(String period) {
        if (period == null) {
            return "day";
        }
        String normalized = period.trim().toLowerCase();
        return switch (normalized) {
            case "day", "daily", "d" -> "day";
            case "week", "weekly", "w" -> "week";
            case "month", "monthly", "m" -> "month";
            case "year", "yearly", "y" -> "year";
            default -> "day";
        };
    }

    /**
     * 去掉交易所前缀（sh/sz），返回纯数字代码。
     * 若无前缀则原样返回。
     *
     * @param stockCode 带前缀的股票代码（如 sh600519）
     * @return 纯数字代码（如 600519）
     */
    public static String stripExchangePrefix(String stockCode) {
        if (stockCode == null) {
            return "";
        }
        String code = stockCode.trim().toLowerCase();
        if (code.startsWith("sh") || code.startsWith("sz")) {
            return code.substring(2);
        }
        return code;
    }

    /**
     * 将数据库中的股票信息转换为带交易所前缀的代码
     *
     * @param symbol   股票符号（如 600519）
     * @param exchange 交易所（SSE/SZSE）
     * @param tsCode   tushare 代码（如 600519.SH）
     * @return 标准化代码（如 sh600519）
     */
    public static String toExchangePrefixedCode(String symbol, String exchange, String tsCode) {
        if (symbol == null || symbol.isBlank()) {
            return normalizeStockCode(tsCode);
        }
        String normalizedExchange = exchange == null ? "" : exchange.trim().toUpperCase();
        if ("SSE".equals(normalizedExchange) || symbol.startsWith("6")) {
            return "sh" + symbol;
        }
        if ("SZSE".equals(normalizedExchange) || symbol.startsWith("0") || symbol.startsWith("3")) {
            return "sz" + symbol;
        }
        return normalizeStockCode(tsCode != null ? tsCode : symbol);
    }
}
