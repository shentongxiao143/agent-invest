package com.agentinvest.common.util;

import com.agentinvest.common.exception.BusinessException;
import com.agentinvest.common.result.ResultCode;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 股票代码校验工具
 * 防止注入攻击和无效输入
 */
public final class StockCodeValidator {

    private StockCodeValidator() {
    }

    // A 股代码模式（带前缀）
    private static final Pattern A_SHARE_WITH_PREFIX = Pattern.compile("^(sh|sz|bj)\\d{6}$");
    // A 股代码模式（不带前缀）
    private static final Pattern A_SHARE_WITHOUT_PREFIX = Pattern.compile("^\\d{6}$");
    // 港股代码模式（允许 hk700 / hk00700 / 00700.HK）
    private static final Pattern HK_SHARE = Pattern.compile("^hk(\\d{1,5})$");
    private static final Pattern HK_SUFFIX = Pattern.compile("^(\\d{1,5})\\.hk$");
    // 美股代码模式（允许 usaapl / usbrk.b / aapl.us）
    private static final Pattern US_SHARE = Pattern.compile("^us([a-z][a-z0-9.\\-]{0,14})$");
    private static final Pattern US_SUFFIX = Pattern.compile("^([a-z][a-z0-9.\\-]{0,14})\\.us$");
    // 指数代码模式
    private static final Pattern INDEX_CODE = Pattern.compile("^(sh|sz)\\d{6}$");

    // 敏感字符检测（防止 SQL 注入等）
    private static final Pattern DANGEROUS_CHARS = Pattern.compile("[;'\"\\\\<>{}()\\[\\]|&$`]");

    // 最大批量查询数量
    private static final int MAX_BATCH_SIZE = 100;

    /**
     * 校验单个股票代码
     * 
     * @param stockCode 股票代码
     * @return 规范化的股票代码
     * @throws BusinessException 如果代码无效
     */
    public static String validate(String stockCode) {
        if (stockCode == null || stockCode.isBlank()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "股票代码不能为空");
        }

        String normalized = stockCode.trim().toLowerCase();

        // 检查危险字符
        if (containsDangerousChars(normalized)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "股票代码包含非法字符");
        }

        // 长度检查（美股 ticker 最长约 15 个字符，加 us 前缀后 17）
        if (normalized.length() > 20) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "股票代码格式无效");
        }

        // 格式校验
        if (isValidStockCode(normalized)) {
            return normalizeCode(normalized);
        }

        throw new BusinessException(ResultCode.BAD_REQUEST, "无效的股票代码格式: " + stockCode);
    }

    /**
     * 校验批量股票代码
     * 
     * @param stockCodes 股票代码列表
     * @return 规范化的股票代码列表
     */
    public static List<String> validateBatch(List<String> stockCodes) {
        if (stockCodes == null || stockCodes.isEmpty()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "股票代码列表不能为空");
        }

        if (stockCodes.size() > MAX_BATCH_SIZE) {
            throw new BusinessException(ResultCode.BAD_REQUEST, 
                    "批量查询数量超过限制，最大允许 " + MAX_BATCH_SIZE + " 个");
        }

        return stockCodes.stream()
                .filter(code -> code != null && !code.isBlank())
                .map(StockCodeValidator::validate)
                .distinct()
                .toList();
    }

    /**
     * 检查是否为有效的股票代码格式（不抛出异常）
     */
    public static boolean isValid(String stockCode) {
        if (stockCode == null || stockCode.isBlank()) {
            return false;
        }
        String normalized = stockCode.trim().toLowerCase();
        if (containsDangerousChars(normalized)) {
            return false;
        }
        return isValidStockCode(normalized);
    }

    /**
     * 判断是否为有效股票代码格式
     */
    private static boolean isValidStockCode(String code) {
        return A_SHARE_WITH_PREFIX.matcher(code).matches()
                || A_SHARE_WITHOUT_PREFIX.matcher(code).matches()
                || HK_SHARE.matcher(code).matches()
                || HK_SUFFIX.matcher(code).matches()
                || US_SHARE.matcher(code).matches()
                || US_SUFFIX.matcher(code).matches()
                || INDEX_CODE.matcher(code).matches();
    }

    /**
     * 规范化股票代码
     */
    private static String normalizeCode(String code) {
        // 如果已有前缀
        if (A_SHARE_WITH_PREFIX.matcher(code).matches() || US_SHARE.matcher(code).matches()) {
            return code;
        }

        var hkPrefix = HK_SHARE.matcher(code);
        if (hkPrefix.matches()) {
            return "hk" + padHkDigits(hkPrefix.group(1));
        }
        var hkSuffix = HK_SUFFIX.matcher(code);
        if (hkSuffix.matches()) {
            return "hk" + padHkDigits(hkSuffix.group(1));
        }
        var usSuffix = US_SUFFIX.matcher(code);
        if (usSuffix.matches()) {
            return "us" + usSuffix.group(1);
        }

        // 自动添加前缀
        if (A_SHARE_WITHOUT_PREFIX.matcher(code).matches()) {
            if (code.startsWith("6")) {
                return "sh" + code;
            } else if (code.startsWith("4") || code.startsWith("8") || code.startsWith("920")) {
                return "bj" + code;
            } else {
                return "sz" + code;
            }
        }

        return code;
    }

    private static String padHkDigits(String digits) {
        return "0".repeat(Math.max(0, 5 - digits.length())) + digits;
    }

    /**
     * 检查是否包含危险字符
     */
    private static boolean containsDangerousChars(String input) {
        return DANGEROUS_CHARS.matcher(input).find();
    }
}
