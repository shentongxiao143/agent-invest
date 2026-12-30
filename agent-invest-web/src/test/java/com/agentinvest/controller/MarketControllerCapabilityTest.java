package com.agentinvest.controller;

import com.agentinvest.market.MarketDataService;
import com.agentinvest.market.kline.KLineQueryResult;
import com.stock.crawler.model.KLineData;
import com.agentinvest.market.MarketNewsService;
import com.agentinvest.market.sentiment.MarketSentimentCacheService;
import com.agentinvest.market.sentiment.MarketSentimentComponents;
import com.agentinvest.market.sentiment.MarketSentimentSnapshot;
import com.agentinvest.market.sentiment.MarketSentimentStatus;
import com.agentinvest.news.MarketNewsAnalysisService;
import com.stock.crawler.model.ConceptBlock;
import com.stock.crawler.model.ConceptBlockResult;
import com.stock.crawler.model.DataResult;
import com.stock.crawler.model.MarketLimitPools;
import com.stock.crawler.model.MarketNewsItem;
import com.stock.crawler.model.StockQuote;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MarketControllerCapabilityTest {

    @Test
    void klineResultRejectsUnsupportedPeriodAndMalformedCodeBeforeCallingProvider() {
        var service = mock(MarketDataService.class);
        var controller = new MarketController(service, mock(MarketNewsService.class),
                mock(MarketNewsAnalysisService.class), mock(MarketSentimentCacheService.class));
        org.junit.jupiter.api.Assertions.assertThrows(com.agentinvest.common.exception.BusinessException.class,
                () -> controller.getKLineResult("600519", "minute", 90));
        org.junit.jupiter.api.Assertions.assertThrows(com.agentinvest.common.exception.BusinessException.class,
                () -> controller.getKLineResult("600519&extra=1", "day", 90));
        org.mockito.Mockito.verifyNoInteractions(service);
    }

    @Test
    void klineResultExposesFailuresWithoutChangingTheLegacyArrayContract() throws Exception {
        var service = mock(MarketDataService.class);
        var mvc = mockMvc(service);
        for (String outcome : List.of("empty", "error", "timeout", "rate_limited", "busy", "unavailable")) {
            when(service.getKLineDataResult("sh600519", "day", 90)).thenReturn(KLineQueryResult.empty(outcome));
            mvc.perform(get("/api/market/kline/600519/result"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value(outcome))
                    .andExpect(jsonPath("$.data.data").isArray())
                    .andExpect(jsonPath("$.data.coverage").value("EMPTY"));
        }
        when(service.getKLineData("600519", "day", 90)).thenReturn(List.of());
        mvc.perform(get("/api/market/kline/600519"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isArray());
    }

    @Test
    void klineResultReportsPartialWindowAndStaleProvenance() throws Exception {
        var service = mock(MarketDataService.class);
        var row = KLineData.builder().date(java.time.LocalDate.of(2026, 9, 30)).open(BigDecimal.TEN)
                .high(BigDecimal.TEN).low(BigDecimal.TEN).close(BigDecimal.TEN).build();
        Instant fetchedAt = Instant.parse("2026-09-30T08:00:00Z");
        when(service.getKLineDataResult("sh600519", "month", 360)).thenReturn(
                KLineQueryResult.stale(List.of(row), "Sina", fetchedAt, "rate_limited")
                        .withFailureDetails("upstream_cooldown", Instant.parse("2026-09-30T08:30:00Z")));
        mockMvc(service).perform(get("/api/market/kline/600519/result").param("period", "month").param("days", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stale").value(true))
                .andExpect(jsonPath("$.data.source").value("Sina"))
                .andExpect(jsonPath("$.data.fallbackReason").value("rate_limited"))
                .andExpect(jsonPath("$.data.failureReason").value("upstream_cooldown"))
                .andExpect(jsonPath("$.data.retryAt").value("2026-09-30T08:30:00Z"))
                .andExpect(jsonPath("$.data.fetchedAt").value("2026-09-30T08:00:00Z"))
                .andExpect(jsonPath("$.data.requestedBars").value(360))
                .andExpect(jsonPath("$.data.returnedBars").value(1))
                .andExpect(jsonPath("$.data.coverage").value("PARTIAL"))
                .andExpect(jsonPath("$.data.adjustment").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.volumeUnit").value("UNKNOWN"));
    }

    @Test
    void limitPoolDetailsAreReadOnlyAndMayBeUnavailable() throws Exception {
        var market = mock(MarketDataService.class);
        var cache = mock(MarketSentimentCacheService.class);
        var mvc = mockMvc(market, cache);
        var entry = new MarketLimitPools.Entry("sh600519", "样本", BigDecimal.TEN, 2);
        when(cache.getLimitPools()).thenReturn(new MarketLimitPools(java.time.LocalDate.parse("2026-12-25"),
                Instant.parse("2026-12-25T07:04:02Z"), List.of(), List.of(entry))).thenReturn(null);
        mvc.perform(get("/api/market/sentiment/limit-pools"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tradeDate").value("2026-12-25"))
                .andExpect(jsonPath("$.data.sampledAt").value("2026-12-25T07:04:02Z"))
                .andExpect(jsonPath("$.data.down[0].code").value("sh600519"))
                .andExpect(jsonPath("$.data.down[0].sealedAmount").value(10))
                .andExpect(jsonPath("$.data.down[0].consecutiveDays").value(2));
        mvc.perform(get("/api/market/sentiment/limit-pools"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
        org.mockito.Mockito.verifyNoInteractions(market);
    }

    @Test
    void marketSentimentEndpointReturnsTheLatestCachedSnapshot() throws Exception {
        MarketDataService marketDataService = mock(MarketDataService.class);
        MarketSentimentCacheService marketSentimentCacheService = mock(MarketSentimentCacheService.class);
        when(marketSentimentCacheService.getLatest()).thenReturn(new MarketSentimentSnapshot(
                MarketSentimentStatus.READY,
                68,
                "偏暖",
                0.86D,
                Instant.parse("2026-07-10T02:40:00Z"),
                "market-breadth:eastmoney-clist",
                null,
                new MarketSentimentComponents(0.2D, 0.64D, 0.29D, 0.57D, null)));
        MockMvc mockMvc = mockMvc(marketDataService, marketSentimentCacheService);

        mockMvc.perform(get("/api/market/sentiment"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("READY"))
                .andExpect(jsonPath("$.data.score").value(68))
                .andExpect(jsonPath("$.data.label").value("偏暖"));

        verify(marketSentimentCacheService).getLatest();
    }

    @Test
    void quoteEndpointNormalizesAndDeduplicatesCodesBeforeBatchLookup() throws Exception {
        MarketDataService marketDataService = mock(MarketDataService.class);
        when(marketDataService.getRealTimeQuotes(List.of("600519", "000001")))
                .thenReturn(List.of(StockQuote.builder().code("600519").build()));
        MockMvc mockMvc = mockMvc(marketDataService);

        mockMvc.perform(get("/api/market/quote")
                        .param("codes", " 600519 ", "600519", "000001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].code").value("600519"));

        verify(marketDataService).getRealTimeQuotes(List.of("600519", "000001"));
    }

    @Test
    void newsOverviewEndpointReturnsOnlyTheCachedLightweightSnapshot() throws Exception {
        MarketDataService marketDataService = mock(MarketDataService.class);
        MarketNewsService marketNewsService = mock(MarketNewsService.class);
        when(marketNewsService.getOverviewSnapshot(4)).thenReturn(
                new MarketNewsService.MarketNewsOverviewSnapshot(
                        "STALE",
                        Instant.parse("2026-07-12T01:30:00Z"),
                        List.of(MarketNewsItem.builder()
                                .title("政策发布")
                                .content("政策内容")
                                .time("09:30")
                                .url("https://example.com/news/1")
                                .source("财联社")
                                .build())));
        MockMvc mockMvc = mockMvc(
                marketDataService,
                mock(MarketSentimentCacheService.class),
                marketNewsService);

        mockMvc.perform(get("/api/market/news/overview").param("limit", "4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STALE"))
                .andExpect(jsonPath("$.data.asOf").value("2026-07-12T01:30:00Z"))
                .andExpect(jsonPath("$.data.items[0].title").value("政策发布"))
                .andExpect(jsonPath("$.data.items[0].content").value("政策内容"))
                .andExpect(jsonPath("$.data.items[0].time").value("09:30"))
                .andExpect(jsonPath("$.data.items[0].url").value("https://example.com/news/1"))
                .andExpect(jsonPath("$.data.items[0].source").value("财联社"));

        verify(marketNewsService).getOverviewSnapshot(4);
    }

    @Test
    void conceptsEndpointReturnsDataResultEnvelope() throws Exception {
        MarketDataService marketDataService = mock(MarketDataService.class);
        ConceptBlockResult conceptResult = new ConceptBlockResult();
        conceptResult.setTotal(1);
        conceptResult.setBoards(List.of(ConceptBlock.builder()
                .name("白酒")
                .code("BK0477")
                .changePercent(new BigDecimal("1.23"))
                .build()));
        when(marketDataService.getConceptBlocks("600519"))
                .thenReturn(DataResult.success(conceptResult, "concept-blocks:eastmoney-slist-limited", 1));
        MockMvc mockMvc = mockMvc(marketDataService);

        mockMvc.perform(get("/api/market/capabilities/concepts/600519"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.data.total").value(1))
                .andExpect(jsonPath("$.data.data.boards[0].name").value("白酒"));

        verify(marketDataService).getConceptBlocks("600519");
    }

    @Test
    void globalNewsEndpointClampsLimit() throws Exception {
        MarketDataService marketDataService = mock(MarketDataService.class);
        when(marketDataService.getGlobalNews(100)).thenReturn(DataResult.success(List.of(
                MarketNewsItem.builder()
                        .title("市场快讯")
                        .source("东方财富")
                        .build()
        ), "global-news:eastmoney-724-limited", 1));
        MockMvc mockMvc = mockMvc(marketDataService);

        mockMvc.perform(get("/api/market/capabilities/global-news").param("limit", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.data[0].source").value("东方财富"));

        verify(marketDataService).getGlobalNews(100);
    }

    @Test
    void klineEndpointAppliesPeriodSpecificLimits() throws Exception {
        MarketDataService marketDataService = mock(MarketDataService.class);
        MockMvc mockMvc = mockMvc(marketDataService);

        mockMvc.perform(get("/api/market/kline/sz300750")
                        .param("period", "day").param("days", "99999"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/market/kline/sz300750")
                        .param("period", "week").param("days", "99999"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/market/kline/sz300750")
                        .param("period", "month").param("days", "99999"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/market/kline/sz300750")
                        .param("period", "year").param("days", "99999"))
                .andExpect(status().isOk());

        verify(marketDataService).getKLineData("sz300750", "day", 3650);
        verify(marketDataService).getKLineData("sz300750", "week", 2600);
        verify(marketDataService).getKLineData("sz300750", "month", 360);
        verify(marketDataService).getKLineData("sz300750", "year", 50);
    }

    @Test
    void klineResultAcceptsAndNormalizesHongKongAndUsCodes() throws Exception {
        var service = mock(MarketDataService.class);
        when(service.getKLineDataResult(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(KLineQueryResult.empty("empty"));
        var mvc = mockMvc(service);

        mvc.perform(get("/api/market/kline/hk00700/result"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("hk00700"));
        mvc.perform(get("/api/market/kline/00700.HK/result"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("hk00700"));
        mvc.perform(get("/api/market/kline/usaapl/result"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("usaapl"));
        mvc.perform(get("/api/market/kline/usbrk.b/result"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("usbrk.b"));
        mvc.perform(get("/api/market/kline/AAPL.US/result"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("usaapl"));

        verify(service, org.mockito.Mockito.times(2))
                .getKLineDataResult("hk00700", "day", 90);
        verify(service, org.mockito.Mockito.times(2))
                .getKLineDataResult("usaapl", "day", 90);
        verify(service).getKLineDataResult("usbrk.b", "day", 90);
    }

    @Test
    void klineResultRejectsMalformedHongKongAndUsCodesBeforeCallingProvider() {
        var service = mock(MarketDataService.class);
        var controller = new MarketController(service, mock(MarketNewsService.class),
                mock(MarketNewsAnalysisService.class), mock(MarketSentimentCacheService.class));

        for (String invalid : List.of("hk123456", "us123", "600519.HK", "600519.US", "00700.HKX")) {
            org.junit.jupiter.api.Assertions.assertThrows(
                    com.agentinvest.common.exception.BusinessException.class,
                    () -> controller.getKLineResult(invalid, "day", 90),
                    invalid);
        }
        org.mockito.Mockito.verifyNoInteractions(service);
    }

    private MockMvc mockMvc(MarketDataService marketDataService) {
        return mockMvc(marketDataService, mock(MarketSentimentCacheService.class));
    }

    private MockMvc mockMvc(
            MarketDataService marketDataService,
            MarketSentimentCacheService marketSentimentCacheService) {
        return mockMvc(
                marketDataService,
                marketSentimentCacheService,
                mock(MarketNewsService.class));
    }

    private MockMvc mockMvc(
            MarketDataService marketDataService,
            MarketSentimentCacheService marketSentimentCacheService,
            MarketNewsService marketNewsService) {
        return MockMvcBuilders.standaloneSetup(new MarketController(
                marketDataService,
                marketNewsService,
                mock(MarketNewsAnalysisService.class),
                marketSentimentCacheService
        )).build();
    }
}
