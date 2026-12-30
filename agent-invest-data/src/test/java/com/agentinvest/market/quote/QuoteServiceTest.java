package com.agentinvest.market.quote;

import com.agentinvest.market.health.DataSourceHealthService;
import com.agentinvest.market.infrastructure.RedisLeaseService;
import com.agentinvest.market.infrastructure.RedisTokenBucketService;
import com.stock.crawler.datasource.MarketDataSource;
import com.stock.crawler.datasource.TencentDataSource;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.HttpUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.client.ResourceAccessException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class QuoteServiceTest {

    private RedisTemplate<String, Object> redisTemplate;
    private ValueOperations<String, Object> valueOperations;
    private DataSourceHealthService healthService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(RedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        healthService = mock(DataSourceHealthService.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void deduplicatesCodesAndFetchesAtMostFiftyQuotesPerBatch() {
        RecordingDataSource source = new RecordingDataSource();
        when(valueOperations.multiGet(anyList())).thenAnswer(invocation -> {
            List<?> keys = invocation.getArgument(0);
            return new ArrayList<>(java.util.Collections.nCopies(keys.size(), null));
        });
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        QuoteService service = new QuoteService(List.of(source), redisTemplate, healthService);
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            codes.add(String.format("sh%06d", 600000 + i));
        }
        codes.add("600000.SH");

        List<StockQuote> quotes = service.getRealTimeQuotes(codes);

        assertThat(quotes).hasSize(100).allMatch(quote -> !quote.isStale());
        assertThat(source.batches).hasSize(2).allSatisfy(batch -> assertThat(batch).hasSize(50));
        verify(valueOperations).multiGet(anyList());
        verify(redisTemplate, times(2)).executePipelined(any(SessionCallback.class));
    }

    @Test
    void rejectsMoreThanTwoHundredUniqueCodesBeforeCallingUpstream() {
        RecordingDataSource source = new RecordingDataSource();
        QuoteService service = new QuoteService(List.of(source), redisTemplate, healthService);
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            codes.add(String.format("sh%06d", 600000 + i));
        }

        assertThatThrownBy(() -> service.getRealTimeQuotes(codes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("200");
        assertThat(source.batches).isEmpty();
    }

    @Test
    void returnsStaleWithoutCallingUpstreamWhenProviderBudgetIsUnavailable() {
        Clock tradingClock = Clock.fixed(
                Instant.parse("2026-07-10T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
        RecordingDataSource source = new RecordingDataSource();
        RedisLeaseService leaseService = mock(RedisLeaseService.class);
        RedisLeaseService.Lease lease = mock(RedisLeaseService.Lease.class);
        RedisTokenBucketService tokenBucketService = mock(RedisTokenBucketService.class);
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:sh600000"))
                .thenReturn(StockQuote.builder()
                        .code("sh600000")
                        .price(new BigDecimal("10.00"))
                        .time(LocalDateTime.now(tradingClock).minusMinutes(1))
                        .build());
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        when(leaseService.tryAcquire(any(String.class), eq(Duration.ofSeconds(10))))
                .thenReturn(java.util.Optional.of(lease));
        when(tokenBucketService.tryAcquire("tencent", Duration.ofMillis(500), 2))
                .thenReturn(false);
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, leaseService, tokenBucketService, tradingClock);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("sh600000"));

        verify(tokenBucketService).tryAcquire("tencent", Duration.ofMillis(500), 2);
        assertThat(quotes).hasSize(1);
        assertThat(quotes.getFirst().isStale()).isTrue();
        assertThat(source.batches).isEmpty();
    }

    @Test
    void overlappingRequestsOnlyRefreshCodesWhosePerCodeLeaseWasAcquired() {
        RecordingDataSource source = new RecordingDataSource();
        RedisLeaseService leaseService = mock(RedisLeaseService.class);
        RedisTokenBucketService tokenBucketService = mock(RedisTokenBucketService.class);
        Map<String, Integer> acquisitionCount = new HashMap<>();
        when(valueOperations.multiGet(anyList())).thenAnswer(invocation -> {
            List<?> keys = invocation.getArgument(0);
            return new ArrayList<>(java.util.Collections.nCopies(keys.size(), null));
        });
        when(valueOperations.get(any(String.class))).thenReturn(null);
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        when(tokenBucketService.tryAcquire("tencent", Duration.ofMillis(500), 2))
                .thenReturn(true);
        when(leaseService.tryAcquire(any(String.class), eq(Duration.ofSeconds(10))))
                .thenAnswer(invocation -> {
                    String key = invocation.getArgument(0);
                    int count = acquisitionCount.merge(key, 1, Integer::sum);
                    return count == 1
                            ? Optional.of(mock(RedisLeaseService.Lease.class))
                            : Optional.empty();
                });
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, leaseService, tokenBucketService);

        service.getRealTimeQuotes(List.of("sh600000", "sh600001"));
        service.getRealTimeQuotes(List.of("sh600002", "sh600000"));

        assertThat(source.batches).containsExactly(
                List.of("sh600000", "sh600001"),
                List.of("sh600002"));
        assertThat(source.batches.stream()
                        .flatMap(List::stream)
                        .filter("sh600000"::equals))
                .hasSize(1);
    }

    @Test
    void offHoursFreshMissReturnsLastCloseWithoutCallingProvider() {
        RecordingDataSource source = new RecordingDataSource();
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:sh600000"))
                .thenReturn(StockQuote.builder()
                        .code("sh600000")
                        .time(LocalDateTime.of(2026, 7, 10, 15, 0))
                        .build());
        Clock offHours = Clock.fixed(
                Instant.parse("2026-07-10T10:00:00Z"), ZoneId.of("Asia/Shanghai"));
        QuoteService service = new QuoteService(
                List.of(source),
                redisTemplate,
                healthService,
                mock(RedisLeaseService.class),
                mock(RedisTokenBucketService.class),
                offHours);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("sh600000"));

        assertThat(quotes).hasSize(1);
        assertThat(quotes.getFirst().isStale()).isTrue();
        assertThat(source.batches).isEmpty();
    }

    @Test
    void postCloseFreshMissRefreshesSameDayIntradayStaleQuote() {
        RecordingDataSource source = new RecordingDataSource(List.of(StockQuote.builder()
                .code("sh000001")
                .name("上证指数")
                .price(new BigDecimal("3967.13"))
                .changePercent(new BigDecimal("1.36"))
                .time(LocalDateTime.of(2026, 7, 10, 15, 1))
                .source("EastMoneyIndex")
                .build()));
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:sh000001"))
                .thenReturn(StockQuote.builder()
                        .code("sh000001")
                        .price(new BigDecimal("3955.18"))
                        .changePercent(new BigDecimal("1.06"))
                        .time(LocalDateTime.of(2026, 7, 10, 14, 30))
                        .build());
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        Clock postClose = Clock.fixed(
                Instant.parse("2026-07-10T10:00:00Z"), ZoneId.of("Asia/Shanghai"));
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, null, null, postClose);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("sh000001"));

        assertThat(source.batches).containsExactly(List.of("sh000001"));
        assertThat(quotes).hasSize(1);
        assertThat(quotes.getFirst().isStale()).isFalse();
        assertThat(quotes.getFirst().getPrice()).isEqualByComparingTo(new BigDecimal("3967.13"));
    }

    @Test
    void postCloseRefreshesWangnengEnvironmentInsteadOfReturningMorningSnapshot() {
        RecordingDataSource source = new RecordingDataSource(List.of(StockQuote.builder()
                .code("sz002034")
                .name("旺能环境")
                .price(new BigDecimal("14.22"))
                .preClose(new BigDecimal("13.90"))
                .high(new BigDecimal("14.38"))
                .low(new BigDecimal("13.74"))
                .volume(6_916_500L)
                .amount(new BigDecimal("97623454.37"))
                .changePercent(new BigDecimal("2.30"))
                .time(LocalDateTime.of(2026, 7, 15, 16, 14, 51))
                .source("Tencent")
                .build()));
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:sz002034"))
                .thenReturn(StockQuote.builder()
                        .code("sz002034")
                        .name("旺能环境")
                        .price(new BigDecimal("14.12"))
                        .preClose(new BigDecimal("13.90"))
                        .high(new BigDecimal("14.16"))
                        .low(new BigDecimal("13.74"))
                        .volume(2_346_500L)
                        .amount(new BigDecimal("32840000"))
                        .changePercent(new BigDecimal("1.58"))
                        .time(LocalDateTime.of(2026, 7, 15, 10, 11, 24))
                        .source("Tencent")
                        .build());
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        Clock postClose = Clock.fixed(
                Instant.parse("2026-07-15T08:15:00Z"), ZoneId.of("Asia/Shanghai"));
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, null, null, postClose);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("sz002034"));

        assertThat(source.batches).containsExactly(List.of("sz002034"));
        assertThat(quotes).singleElement().satisfies(quote -> {
            assertThat(quote.isStale()).isFalse();
            assertThat(quote.getPrice()).isEqualByComparingTo("14.22");
            assertThat(quote.getChangePercent()).isEqualByComparingTo("2.30");
            assertThat(quote.getVolume()).isEqualTo(6_916_500L);
            assertThat(quote.getAmount()).isEqualByComparingTo("97623454.37");
        });
    }

    @Test
    void preMarketOnTradingDayRefreshesStaleQuoteFromPreviousTradingDay() {
        RecordingDataSource source = new RecordingDataSource(List.of(StockQuote.builder()
                .code("sh000001")
                .name("上证指数")
                .price(new BigDecimal("3967.13"))
                .changePercent(new BigDecimal("1.36"))
                .time(LocalDateTime.of(2026, 7, 13, 9, 6))
                .source("EastMoneyIndex")
                .build()));
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:sh000001"))
                .thenReturn(StockQuote.builder()
                        .code("sh000001")
                        .price(new BigDecimal("3955.18"))
                        .changePercent(new BigDecimal("1.06"))
                        .time(LocalDateTime.of(2026, 7, 10, 15, 0))
                        .source("EastMoneyIndex")
                        .build());
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        Clock preMarket = Clock.fixed(
                Instant.parse("2026-07-13T01:06:00Z"), ZoneId.of("Asia/Shanghai"));
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, null, null, preMarket);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("sh000001"));

        assertThat(source.batches).containsExactly(List.of("sh000001"));
        assertThat(quotes).hasSize(1);
        assertThat(quotes.getFirst().isStale()).isFalse();
        assertThat(quotes.getFirst().getPrice()).isEqualByComparingTo(new BigDecimal("3967.13"));
    }

    @Test
    void offHoursFreshMissRefreshesIndexStaleQuoteFromLegacySource() {
        RecordingDataSource source = new RecordingDataSource(List.of(StockQuote.builder()
                .code("sh000001")
                .name("上证指数")
                .price(new BigDecimal("3967.13"))
                .changePercent(new BigDecimal("1.36"))
                .time(LocalDateTime.of(2026, 7, 10, 15, 1))
                .source("EastMoneyIndex")
                .build()));
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:sh000001"))
                .thenReturn(StockQuote.builder()
                        .code("sh000001")
                        .price(new BigDecimal("3955.18"))
                        .changePercent(new BigDecimal("1.06"))
                        .time(LocalDateTime.of(2026, 7, 10, 15, 1))
                        .source("Tencent")
                        .build());
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        Clock postClose = Clock.fixed(
                Instant.parse("2026-07-10T10:00:00Z"), ZoneId.of("Asia/Shanghai"));
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, null, null, postClose);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("sh000001"));

        assertThat(source.batches).containsExactly(List.of("sh000001"));
        assertThat(quotes).hasSize(1);
        assertThat(quotes.getFirst().getSource()).isEqualTo("EastMoneyIndex");
        assertThat(quotes.getFirst().getPrice()).isEqualByComparingTo(new BigDecimal("3967.13"));
    }

    @Test
    void disconnectedIndexFallsBackInTheSameBatchAndSkipsEastMoneyDuringCooldown() {
        AtomicInteger attempts = new AtomicInteger();
        var index = new EastMoneyIndexQuoteDataSource(url -> {
            attempts.incrementAndGet();
            throw new ResourceAccessException("HTTP/1.1 header parser received no bytes");
        });
        List<MarketDataSource> sources = List.of(index, new TencentDataSource());
        when(healthService.getAvailableQuoteSources()).thenReturn(sources);
        var budget = mock(RedisTokenBucketService.class);
        when(budget.tryAcquire("eastmoney", Duration.ofSeconds(2), 1)).thenReturn(true);
        when(budget.tryAcquire("tencent", Duration.ofMillis(500), 2)).thenReturn(true);
        var service = new QuoteService(sources, redisTemplate, healthService, null, budget);

        // Only mock the transport. Exercise the crawler's JVM HTTP classes and real Tencent parser.
        try (var http = mockStatic(HttpUtils.class)) {
            String url = "https://qt.gtimg.cn/q=sh000001";
            String row = "v_sh000001=\"1~上证指数~000001~3967.13~3913.71~3915~534812345"
                    + "~".repeat(24) + "20260710150100~53.42~1.36~3970~3910\";";
            http.when(() -> HttpUtils.getWithCharset(url, HttpUtils.GBK, CrawlerRequestPolicy.interactive()))
                    .thenReturn(row);
            for (int i = 0; i < 2; i++) {
                var quote = service.getQuote("000001.SH");
                assertThat(quote.getSource()).isEqualTo("Tencent");
                assertThat(quote.getPrice()).isEqualByComparingTo("3967.13");
                assertThat(quote.getChangePercent()).isEqualByComparingTo("1.36");
                assertThat(quote.getVolume()).isEqualTo(53_481_234_500L);
                assertThat(quote.getTime()).isEqualTo(LocalDateTime.of(2026, 7, 10, 15, 1));
                assertThat(quote.isStale()).isFalse();
            }
            http.verify(() -> HttpUtils.getWithCharset(url, HttpUtils.GBK, CrawlerRequestPolicy.interactive()), times(2));
        }
        assertThat(attempts.get()).isOne();
        verify(healthService).markQuoteFailure(eq("EastMoneyIndex"), any(String.class));
        verify(budget).tryAcquire("eastmoney", Duration.ofSeconds(2), 1);
        verify(budget, times(2)).tryAcquire("tencent", Duration.ofMillis(500), 2);
    }

    @Test
    void slowIndexIsCancelledBeforeTencentFallback() {
        var cancelled = new CountDownLatch(1);
        var index = new EastMoneyIndexQuoteDataSource(url -> {
            try {
                cancelled.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException expected) {
                cancelled.countDown();
                Thread.currentThread().interrupt();
            }
            return "";
        });
        var tencent = new RecordingDataSource(List.of(tencentClose()));
        List<MarketDataSource> sources = List.of(index, tencent);
        when(healthService.getAvailableQuoteSources()).thenReturn(sources);
        var service = new QuoteService(sources, redisTemplate, healthService);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            service.setQuoteExecutor(executor);
            assertThat(service.getQuote("sh000001").getSource()).isEqualTo("Tencent");
        }
        assertThat(cancelled.getCount()).isZero();
        assertThat(index.isAvailable()).isFalse();
        assertThat(tencent.batches).containsExactly(List.of("sh000001"));
    }

    @Test
    void healthyPrimaryAvoidsExtraCallsAndOnlyMissingCodesGoToTencent() {
        var index = new EastMoneyIndexQuoteDataSource(url -> """
                {"data":{"diff":[{"f12":"000001","f13":1,"f2":3967.13,"f3":1.36}]}}
                """);
        var tencent = new RecordingDataSource();
        List<MarketDataSource> sources = List.of(index, tencent);
        when(healthService.getAvailableQuoteSources()).thenReturn(sources);
        var service = new QuoteService(sources, redisTemplate, healthService);

        assertThat(service.getQuote("sh000001").getSource()).isEqualTo("EastMoneyIndex");
        assertThat(tencent.batches).isEmpty();
        var quotes = service.getRealTimeQuotes(List.of("000001", "000001.SH", "399006.SZ", "sh000001"));
        assertThat(quotes).extracting(StockQuote::getCode).containsExactly("sz000001", "sh000001", "sz399006");
        assertThat(quotes).extracting(StockQuote::getSource).containsExactly("Tencent", "EastMoneyIndex", "Tencent");
        assertThat(tencent.batches).containsExactly(List.of("sz000001", "sz399006"));
    }

    @Test
    void ordinaryStocksDoNotConsumeTheIndexBudget() {
        var index = new EastMoneyIndexQuoteDataSource(url -> { throw new AssertionError(url); });
        var tencent = new RecordingDataSource();
        List<MarketDataSource> sources = List.of(index, tencent);
        when(healthService.getAvailableQuoteSources()).thenReturn(sources);
        var budget = mock(RedisTokenBucketService.class);
        when(budget.tryAcquire("tencent", Duration.ofMillis(500), 2)).thenReturn(true);
        var service = new QuoteService(sources, redisTemplate, healthService, null, budget);

        service.getRealTimeQuotes(List.of("000001", "600519"));
        verify(budget, never()).tryAcquire("eastmoney", Duration.ofSeconds(2), 1);
        assertThat(tencent.batches).containsExactly(List.of("sz000001", "sh600519"));
    }

    @Test
    void cooldownReusesCompleteTencentCloseButStillRefreshesIntradayAndPreviousDaySnapshots() {
        var index = new EastMoneyIndexQuoteDataSource(url -> { throw new AssertionError(url); });
        index.startCooldown();
        var tencent = new RecordingDataSource(List.of(tencentClose()));
        List<MarketDataSource> sources = List.of(index, tencent);
        when(healthService.getAvailableQuoteSources()).thenReturn(sources);
        var intraday = tencentClose();
        intraday.setTime(LocalDateTime.of(2026, 7, 10, 14, 59));
        var previousDay = tencentClose();
        previousDay.setTime(LocalDateTime.of(2026, 7, 9, 15, 1));
        when(valueOperations.get("market:quote:stale:sh000001"))
                .thenReturn(tencentClose(), intraday, previousDay);
        var postClose = Clock.fixed(Instant.parse("2026-07-10T10:00:00Z"), ZoneId.of("Asia/Shanghai"));
        var service = new QuoteService(sources, redisTemplate, healthService, null, null, postClose);

        assertThat(service.getQuote("sh000001").isStale()).isTrue();
        assertThat(tencent.batches).isEmpty();
        assertThat(service.getQuote("sh000001").isStale()).isFalse();
        assertThat(service.getQuote("sh000001").isStale()).isFalse();
        assertThat(tencent.batches).hasSize(2);
    }

    @Test
    void weekendCooldownOnlyReusesTheMostRecentTradingDayClose() {
        var index = new EastMoneyIndexQuoteDataSource(url -> { throw new AssertionError(url); });
        index.startCooldown();
        var tencent = new RecordingDataSource(List.of(tencentClose()));
        List<MarketDataSource> sources = List.of(index, tencent);
        when(healthService.getAvailableQuoteSources()).thenReturn(sources);
        var thursday = tencentClose();
        thursday.setTime(LocalDateTime.of(2026, 7, 9, 15, 1));
        when(valueOperations.get("market:quote:stale:sh000001")).thenReturn(tencentClose(), thursday);
        var saturday = Clock.fixed(Instant.parse("2026-07-11T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
        var service = new QuoteService(sources, redisTemplate, healthService, null, null, saturday);

        assertThat(service.getQuote("sh000001").isStale()).isTrue();
        assertThat(tencent.batches).isEmpty();
        assertThat(service.getQuote("sh000001").isStale()).isFalse();
        assertThat(tencent.batches).containsExactly(List.of("sh000001"));
    }

    @Test
    void offHoursStillRefreshesHongKongQuoteInsteadOfUsingAShareCalendarShortcut() {
        var refreshed = StockQuote.builder()
                .code("hk00700").name("腾讯控股")
                .price(new BigDecimal("373.00"))
                .time(LocalDateTime.of(2026, 7, 10, 16, 8))
                .source("Tencent")
                .build();
        RecordingDataSource source = new RecordingDataSource(List.of(refreshed));
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:hk00700"))
                .thenReturn(StockQuote.builder()
                        .code("hk00700").name("腾讯控股")
                        .price(new BigDecimal("371.00"))
                        .time(LocalDateTime.of(2026, 7, 10, 16, 8))
                        .source("Tencent")
                        .build());
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        Clock offHours = Clock.fixed(
                Instant.parse("2026-07-10T10:00:00Z"), ZoneId.of("Asia/Shanghai"));
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, null, null, offHours);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("00700.HK"));

        assertThat(source.batches).containsExactly(List.of("hk00700"));
        assertThat(quotes).singleElement().satisfies(quote -> {
            assertThat(quote.getCode()).isEqualTo("hk00700");
            assertThat(quote.isStale()).isFalse();
            assertThat(quote.getPrice()).isEqualByComparingTo("373.00");
        });
    }

    @Test
    void usStaleQuoteAgeUsesNewYorkLocalDateRatherThanShanghaiDate() {
        EmptyQuoteDataSource source = new EmptyQuoteDataSource();
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get("market:quote:stale:usaapl"))
                .thenReturn(StockQuote.builder()
                        .code("usaapl").name("苹果")
                        .price(new BigDecimal("213.25"))
                        .time(LocalDateTime.of(2026, 7, 3, 16, 0))
                        .source("Sina")
                        .build());
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of(source));
        // 上海已是 7/11 10:00（周六），纽约仍是 7/10 22:00（周五）：按纽约本地日期 7/3 未超过 7 天。
        Clock weekendInShanghai = Clock.fixed(
                Instant.parse("2026-07-11T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
        QuoteService service = new QuoteService(
                List.of(source), redisTemplate, healthService, null, null, weekendInShanghai);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("AAPL"));

        assertThat(source.batches).containsExactly(List.of("usaapl"));
        assertThat(quotes).singleElement().satisfies(quote -> {
            assertThat(quote.getCode()).isEqualTo("usaapl");
            assertThat(quote.isStale()).isTrue();
            assertThat(quote.getTime()).isEqualTo(LocalDateTime.of(2026, 7, 3, 16, 0));
        });
    }

    private static StockQuote tencentClose() {
        return StockQuote.builder().code("sh000001").source("Tencent")
                .price(new BigDecimal("3967.13")).preClose(new BigDecimal("3913.71"))
                .changePercent(new BigDecimal("1.36"))
                .time(LocalDateTime.of(2026, 7, 10, 15, 1)).build();
    }

    @Test
    void recordsTerminalMissWhenNoFreshOrStaleQuoteCanBeReturned() {
        when(valueOperations.multiGet(anyList()))
                .thenReturn(new ArrayList<>(java.util.Collections.singletonList(null)));
        when(valueOperations.get(any(String.class))).thenReturn(null);
        when(healthService.getAvailableQuoteSources()).thenReturn(List.of());
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        QuoteService service = new QuoteService(
                List.of(), redisTemplate, healthService, null, null);
        service.setMeterRegistry(meterRegistry);

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("sh600000"));

        assertThat(quotes).isEmpty();
        assertThat(meterRegistry.counter(
                "agentinvest.market.quote.cache", "outcome", "terminal_miss").count()).isEqualTo(1D);
    }

    private static class EmptyQuoteDataSource implements MarketDataSource {

        private final List<List<String>> batches = new ArrayList<>();

        @Override
        public String getName() {
            return "Tencent";
        }

        @Override
        public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
            batches.add(List.copyOf(stockCodes));
            return List.of();
        }

        @Override
        public List<KLineData> getKLineData(String stockCode, String period, int days) {
            return List.of();
        }

        @Override
        public List<StockQuote> searchStock(String keyword) {
            return List.of();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }

    private static class RecordingDataSource implements MarketDataSource {

        private final List<List<String>> batches = new ArrayList<>();
        private final List<StockQuote> fixedQuotes;

        private RecordingDataSource() {
            this(List.of());
        }

        private RecordingDataSource(List<StockQuote> fixedQuotes) {
            this.fixedQuotes = fixedQuotes;
        }

        @Override
        public String getName() {
            return "Tencent";
        }

        @Override
        public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
            batches.add(List.copyOf(stockCodes));
            if (!fixedQuotes.isEmpty()) {
                return fixedQuotes;
            }
            return stockCodes.stream()
                    .map(code -> StockQuote.builder()
                            .code(code)
                            .time(LocalDateTime.now())
                            .source(getName())
                            .stale(true)
                            .build())
                    .toList();
        }

        @Override
        public List<KLineData> getKLineData(String stockCode, String period, int days) {
            return List.of();
        }

        @Override
        public List<StockQuote> searchStock(String keyword) {
            return List.of();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }
}
