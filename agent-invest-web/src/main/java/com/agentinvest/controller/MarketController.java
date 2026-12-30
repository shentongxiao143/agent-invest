package com.agentinvest.controller;

import com.agentinvest.common.exception.BusinessException;
import com.agentinvest.common.result.Result;
import com.agentinvest.common.result.ResultCode;
import com.agentinvest.common.util.InputValidator;
import com.agentinvest.common.util.StpUtils;
import com.agentinvest.form.market.NewsAnalyzeForm;
import com.agentinvest.market.MarketDataService;
import com.agentinvest.market.util.StockCodeNormalizer;
import com.agentinvest.vo.market.KLineResultVO;
import com.agentinvest.vo.market.MarketLimitPoolsVO;
import com.agentinvest.market.MarketNewsService;
import com.agentinvest.market.sentiment.MarketSentimentCacheService;
import com.agentinvest.market.sentiment.MarketSentimentSnapshot;
import com.agentinvest.vo.market.MarketNewsOverviewVO;
import com.agentinvest.vo.market.MarketNewsItemVO;
import com.stock.crawler.model.AnnouncementItem;
import com.stock.crawler.model.ConceptBlockResult;
import com.stock.crawler.model.DataResult;
import com.stock.crawler.model.FinancialIndicator;
import com.stock.crawler.model.FundFlowPoint;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.MarketHotBoard;
import com.stock.crawler.model.MarketNewsItem;
import com.stock.crawler.model.ResearchReport;
import com.stock.crawler.model.ShareholderConcentration;
import com.stock.crawler.model.StockBasicInfo;
import com.stock.crawler.model.StockCapabilitySnapshot;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.model.TechnicalIndicators;
import com.agentinvest.news.MarketNewsAnalysisService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

/**
 * 行情控制器
 */
@RestController
@RequestMapping("/api/market")
@RequiredArgsConstructor
public class MarketController {

    private static final int MAX_QUOTE_CODES = 200;

    private final MarketDataService marketDataService;
    private final MarketNewsService marketNewsService;
    private final MarketNewsAnalysisService marketNewsAnalysisService;
    private final MarketSentimentCacheService marketSentimentCacheService;

    /**
     * 获取实时行情
     */
    @GetMapping("/quote")
    public Result<List<StockQuote>> getQuotes(@RequestParam("codes") List<String> codes) {
        List<String> safeCodes = requireCodes(codes);
        List<StockQuote> quotes = marketDataService.getRealTimeQuotes(safeCodes);
        return Result.success(quotes);
    }

    /**
     * 获取单个股票行情
     */
    @GetMapping("/quote/{code}")
    public Result<StockQuote> getQuote(@PathVariable("code") String code) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        StockQuote quote = marketDataService.getQuote(safeCode);
        if (quote == null) {
            throw new BusinessException(ResultCode.STOCK_NOT_FOUND, "股票不存在或数据获取失败");
        }
        return Result.success(quote);
    }

    /**
     * 获取 K 线数据
     */
    @GetMapping("/kline/{code}")
    public Result<List<KLineData>> getKLineData(
            @PathVariable("code") String code,
            @RequestParam(value = "period", defaultValue = "day") String period,
            @RequestParam(value = "days", defaultValue = "90") int days
    ) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        String safePeriod = requirePeriod(period);
        int safeDays = normalizeKlineDays(safePeriod, days);
        List<KLineData> klineData = marketDataService.getKLineData(safeCode, safePeriod, safeDays);
        return Result.success(klineData);
    }

    /** 保留来源、缓存时效、失败原因及实际窗口；旧数组接口继续兼容。 */
    @GetMapping("/kline/{code}/result")
    public Result<KLineResultVO> getKLineResult(
            @PathVariable("code") String code,
            @RequestParam(value = "period", defaultValue = "day") String period,
            @RequestParam(value = "days", defaultValue = "90") int days) {
        String safeCode = StockCodeNormalizer.normalizeStockCode(InputValidator.requireNonBlank(code, "股票代码"));
        if (!StockCodeNormalizer.isMainlandCode(safeCode)
                && !StockCodeNormalizer.isHkCode(safeCode)
                && !StockCodeNormalizer.isUsCode(safeCode)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "股票代码格式无效");
        }
        String safePeriod = requirePeriod(period);
        int safeDays = normalizeKlineDays(safePeriod, days);
        return Result.success(KLineResultVO.from(safeCode, safePeriod, safeDays,
                marketDataService.getKLineDataResult(safeCode, safePeriod, safeDays)));
    }

    /**
     * 获取技术指标
     */
    @GetMapping("/indicators/{code}")
    public Result<TechnicalIndicators> getIndicators(
            @PathVariable("code") String code,
            @RequestParam(value = "days", defaultValue = "90") int days
    ) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        int safeDays = normalizeDays(days);
        TechnicalIndicators indicators = marketDataService.getTechnicalIndicators(safeCode, safeDays);
        if (indicators == null) {
            throw new BusinessException(ResultCode.STOCK_DATA_ERROR, "无法计算技术指标");
        }
        return Result.success(indicators);
    }

    /**
     * 搜索股票
     */
    @GetMapping("/search")
    public Result<List<StockQuote>> searchStock(@RequestParam("keyword") String keyword) {
        String safeKeyword = InputValidator.requireNonBlank(keyword, "关键词");
        List<StockQuote> results = marketDataService.searchStock(safeKeyword);
        return Result.success(results);
    }

    /**
     * 当前市场状态
     */
    @GetMapping("/status")
    public Result<Map<String, String>> getMarketStatus() {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"));
        String status = resolveMarketStatus(now);
        return Result.success(Map.of(
                "status", status,
                "time", now.toLocalDateTime().toString()
        ));
    }

    /**
     * 获取最新市场情绪快照。
     */
    @GetMapping("/sentiment/limit-pools")
    public Result<MarketLimitPoolsVO> getLimitPools() {
        return Result.success(MarketLimitPoolsVO.from(marketSentimentCacheService.getLimitPools()));
    }

    @GetMapping("/sentiment")
    public Result<MarketSentimentSnapshot> getMarketSentiment() {
        return Result.success(marketSentimentCacheService.getLatest());
    }

    /**
     * 获取实时快讯
     */
    @GetMapping("/news")
    public Result<List<MarketNewsItem>> listHotNews(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "limit", required = false) Integer limit
    ) {
        return Result.success(marketNewsService.listHotNews(keyword, limit));
    }

    /** Returns the lightweight, snapshot-only news payload used by the market overview. */
    @GetMapping("/news/overview")
    public Result<MarketNewsOverviewVO> getNewsOverview(
            @RequestParam(value = "limit", defaultValue = "4") int limit) {
        int safeLimit = Math.clamp(limit, 1, 20);
        MarketNewsService.MarketNewsOverviewSnapshot snapshot =
                marketNewsService.getOverviewSnapshot(safeLimit);
        return Result.success(new MarketNewsOverviewVO(
                snapshot.status(), snapshot.asOf(), snapshot.items().stream()
                        .map(item -> new MarketNewsItemVO(item.getTitle(), item.getContent(), item.getTime(),
                                item.getUrl(), item.getSource()))
                        .toList()));
    }

    /**
     * 获取多源热榜
     */
    @GetMapping("/news/boards")
    public Result<List<MarketHotBoard>> listHotBoards(
            @RequestParam(value = "limit", required = false) Integer limit
    ) {
        return Result.success(marketNewsService.listHotBoards(limit));
    }

    /**
     * AI 分析快讯
     */
    @PostMapping("/news/analyze")
    public Result<String> analyzeNews(@Valid @RequestBody NewsAnalyzeForm form) {
        String insight = marketNewsAnalysisService.analyze(StpUtils.getUserId(), form.getTitle(), form.getContent());
        return Result.success(insight);
    }

    /**
     * 获取个股综合能力快照。
     */
    @GetMapping("/capabilities/snapshot/{code}")
    public Result<DataResult<StockCapabilitySnapshot>> getCapabilitySnapshot(@PathVariable("code") String code) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getCapabilitySnapshot(safeCode));
    }

    /**
     * 获取个股基本面资料。
     */
    @GetMapping("/capabilities/basic/{code}")
    public Result<DataResult<StockBasicInfo>> getStockBasicInfo(@PathVariable("code") String code) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getStockBasicInfo(safeCode));
    }

    /**
     * 获取个股板块/概念归属。
     */
    @GetMapping("/capabilities/concepts/{code}")
    public Result<DataResult<ConceptBlockResult>> getConceptBlocks(@PathVariable("code") String code) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getConceptBlocks(safeCode));
    }

    /**
     * 获取个股分钟级资金流。
     */
    @GetMapping("/capabilities/fund-flow/minute/{code}")
    public Result<DataResult<List<FundFlowPoint>>> getFundFlowMinute(@PathVariable("code") String code) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getFundFlowMinute(safeCode));
    }

    /**
     * 获取个股日级资金流。
     */
    @GetMapping("/capabilities/fund-flow/daily/{code}")
    public Result<DataResult<List<FundFlowPoint>>> getFundFlowDaily(
            @PathVariable("code") String code,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getFundFlowDaily(safeCode, normalizeLimit(limit, 120)));
    }

    /**
     * 获取主要财务指标。
     */
    @GetMapping("/capabilities/financial/{code}")
    public Result<DataResult<List<FinancialIndicator>>> getFinancialIndicators(
            @PathVariable("code") String code,
            @RequestParam(value = "count", defaultValue = "6") int count) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getFinancialIndicators(safeCode, normalizeLimit(count, 20)));
    }

    /**
     * 获取股东户数变化。
     */
    @GetMapping("/capabilities/shareholders/{code}")
    public Result<DataResult<List<ShareholderConcentration>>> getShareholderConcentration(
            @PathVariable("code") String code,
            @RequestParam(value = "count", defaultValue = "6") int count) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getShareholderConcentration(safeCode, normalizeLimit(count, 20)));
    }

    /**
     * 获取个股研报。
     */
    @GetMapping("/capabilities/research/{code}")
    public Result<DataResult<List<ResearchReport>>> getResearchReports(
            @PathVariable("code") String code,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getResearchReports(safeCode, normalizeLimit(limit, 50)));
    }

    /**
     * 获取个股新闻。
     */
    @GetMapping("/capabilities/stock-news/{code}")
    public Result<DataResult<List<MarketNewsItem>>> getStockNews(
            @PathVariable("code") String code,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getStockNews(safeCode, normalizeLimit(limit, 50)));
    }

    /**
     * 获取东财 7x24 全球快讯。
     */
    @GetMapping("/capabilities/global-news")
    public Result<DataResult<List<MarketNewsItem>>> getGlobalNews(
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return Result.success(marketDataService.getGlobalNews(normalizeLimit(limit, 100)));
    }

    /**
     * 获取巨潮公告。
     */
    @GetMapping("/capabilities/announcements/{code}")
    public Result<DataResult<List<AnnouncementItem>>> getAnnouncements(
            @PathVariable("code") String code,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        String safeCode = InputValidator.requireNonBlank(code, "股票代码");
        return Result.success(marketDataService.getAnnouncements(safeCode, normalizeLimit(limit, 50)));
    }

    private String resolveMarketStatus(ZonedDateTime now) {
        DayOfWeek dayOfWeek = now.getDayOfWeek();
        if (dayOfWeek == DayOfWeek.SATURDAY || dayOfWeek == DayOfWeek.SUNDAY) {
            return "休市";
        }
        LocalTime localTime = now.toLocalTime();
        if (localTime.isBefore(LocalTime.of(9, 15))) {
            return "盘前";
        }
        if (localTime.isBefore(LocalTime.of(11, 30))) {
            return "交易中";
        }
        if (localTime.isBefore(LocalTime.of(13, 0))) {
            return "午间休市";
        }
        if (localTime.isBefore(LocalTime.of(15, 0))) {
            return "交易中";
        }
        return "盘后";
    }

    private List<String> requireCodes(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "股票代码列表不能为空");
        }
        List<String> normalized = codes.stream()
                .filter(code -> code != null && !code.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "股票代码列表不能为空");
        }
        if (normalized.size() > MAX_QUOTE_CODES) {
            throw new BusinessException(
                    ResultCode.BAD_REQUEST,
                    "单次最多查询 " + MAX_QUOTE_CODES + " 只股票");
        }
        return normalized;
    }

    private int normalizeDays(int days) {
        if (days <= 0) {
            return 90;
        }
        return Math.min(days, 3650);
    }

    private String requirePeriod(String period) {
        if (!StockCodeNormalizer.isSupportedPeriod(period)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "K 线周期不支持");
        }
        return StockCodeNormalizer.normalizePeriod(period);
    }

    private int normalizeKlineDays(String period, int days) {
        int requestedDays = days <= 0 ? 90 : days;
        int maxDays = switch (StockCodeNormalizer.normalizePeriod(period)) {
            case "week" -> 2600;
            case "month" -> 360;
            case "year" -> 50;
            default -> 3650;
        };
        return Math.min(requestedDays, maxDays);
    }

    private int normalizeLimit(int limit, int maxLimit) {
        if (limit <= 0) {
            return Math.min(10, maxLimit);
        }
        return Math.min(limit, maxLimit);
    }
}
