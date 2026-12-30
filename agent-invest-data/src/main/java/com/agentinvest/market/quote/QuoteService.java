package com.agentinvest.market.quote;

import com.agentinvest.common.monitor.RuntimeObservations;
import com.agentinvest.common.monitor.RuntimeObservations.Signal;
import com.agentinvest.common.monitor.RuntimeObservations.Outcome;
import com.agentinvest.common.monitor.RuntimeObservations.Quality;
import static com.agentinvest.common.monitor.RuntimeObservations.outcome;
import static com.agentinvest.common.monitor.RuntimeObservations.source;

import com.agentinvest.market.health.DataSourceHealthService;
import com.agentinvest.market.calendar.MarketSessionService;
import com.agentinvest.market.infrastructure.RedisLeaseService;
import com.agentinvest.market.infrastructure.RedisProviderConcurrencyService;
import com.agentinvest.market.infrastructure.RedisTokenBucketService;
import com.agentinvest.market.infrastructure.ProviderBudget;
import com.agentinvest.market.util.StockCodeNormalizer;
import com.stock.crawler.datasource.MarketDataSource;
import com.stock.crawler.model.StockQuote;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 实时行情服务，负责批量读取缓存并以受控批次访问行情源。
 */
@Slf4j
@Service
public class QuoteService {
    private RuntimeObservations observations;
    @org.springframework.beans.factory.annotation.Autowired
    void setObservations(RuntimeObservations observations) { this.observations = observations; }

    private static final String CACHE_KEY_QUOTE = "market:quote:";
    private static final String CACHE_KEY_QUOTE_STALE = "market:quote:stale:";
    private static final long INDEX_TIMEOUT_SECONDS = 1;
    public static final int MAX_CODES_PER_REQUEST = 200;
    private static final int UPSTREAM_BATCH_SIZE = 50;
    private static final long QUOTE_CACHE_TTL_SECONDS = 10;
    private static final long QUOTE_CACHE_JITTER_SECONDS = 2;
    private static final long QUOTE_STALE_TTL_SECONDS = 8 * 24 * 60 * 60;
    private static final long QUOTE_STALE_MAX_AGE_MINUTES = 15;
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Shanghai");
    private static final ZoneId HK_MARKET_ZONE = ZoneId.of("Asia/Hong_Kong");
    private static final ZoneId US_MARKET_ZONE = ZoneId.of("America/New_York");
    private static final LocalTime MARKET_CLOSE_TIME = LocalTime.of(15, 0);
    private static final LocalTime POST_CLOSE_REFRESH_TIME = LocalTime.of(15, 5);
    private static final Duration REFRESH_LEASE_TTL = Duration.ofSeconds(10);

    private final List<MarketDataSource> dataSources;
    private final RedisTemplate<String, Object> redisTemplate;
    private final DataSourceHealthService healthService;
    private final RedisLeaseService leaseService;
    private final RedisTokenBucketService tokenBucketService;
    private final RedisProviderConcurrencyService concurrencyService;
    private final Clock clock;
    private final MarketSessionService marketSessionService;
    private Executor quoteExecutor = Runnable::run;
    private MeterRegistry meterRegistry;

    @Autowired
    void setQuoteExecutor(@Qualifier("marketQuoteExecutor") Executor quoteExecutor) {
        this.quoteExecutor = quoteExecutor;
    }

    @Autowired(required = false)
    void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Autowired
    public QuoteService(
            List<MarketDataSource> dataSources,
            RedisTemplate<String, Object> redisTemplate,
            DataSourceHealthService healthService,
            RedisLeaseService leaseService,
            RedisTokenBucketService tokenBucketService,
            RedisProviderConcurrencyService concurrencyService,
            Clock clock,
            MarketSessionService marketSessionService) {
        this.dataSources = dataSources.stream()
                .sorted(Comparator.comparingInt(MarketDataSource::getPriority))
                .toList();
        this.redisTemplate = redisTemplate;
        this.healthService = healthService;
        this.leaseService = leaseService;
        this.tokenBucketService = tokenBucketService;
        this.concurrencyService = concurrencyService;
        this.clock = clock;
        this.marketSessionService = marketSessionService;
    }

    public QuoteService(
            List<MarketDataSource> dataSources,
            RedisTemplate<String, Object> redisTemplate,
            DataSourceHealthService healthService,
            RedisLeaseService leaseService,
            RedisTokenBucketService tokenBucketService) {
        this(
                dataSources,
                redisTemplate,
                healthService,
                leaseService,
                tokenBucketService,
                null,
                Clock.system(MARKET_ZONE),
                new MarketSessionService(null, Clock.system(MARKET_ZONE)));
    }

    public QuoteService(
            List<MarketDataSource> dataSources,
            RedisTemplate<String, Object> redisTemplate,
            DataSourceHealthService healthService,
            RedisLeaseService leaseService,
            RedisTokenBucketService tokenBucketService,
            Clock clock) {
        this(
                dataSources,
                redisTemplate,
                healthService,
                leaseService,
                tokenBucketService,
                null,
                clock,
                new MarketSessionService(null, clock));
    }

    public QuoteService(
            List<MarketDataSource> dataSources,
            RedisTemplate<String, Object> redisTemplate,
            DataSourceHealthService healthService) {
        this(dataSources, redisTemplate, healthService, null, null);
    }

    /**
     * 获取实时行情。输入会先标准化和去重，单次最多接受 200 个唯一代码。
     *
     * @param stockCodes 股票代码列表
     * @return 按标准化输入顺序排列的可用行情
     */
    public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
        long start = System.nanoTime();
        try {
            List<StockQuote> result = queryQuotes(stockCodes);
            int requested = normalizeCodes(stockCodes).size();
            boolean stale = result.stream().anyMatch(StockQuote::isStale);
            Outcome status = result.isEmpty() ? (requested == 0 ? Outcome.SKIPPED : Outcome.FAILED)
                    : result.size() < requested ? Outcome.PARTIAL : stale ? Outcome.STALE : Outcome.SUCCESS;
            if (observations != null) observations.record(Signal.QUOTE, status,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), 0,
                    new Quality(clock.instant(), result.stream().map(StockQuote::getTime)
                            .filter(Objects::nonNull).min(Comparator.naturalOrder()).map(Object::toString).orElse(null),
                            null, "mixed", "realtime", "mixed", "UNKNOWN", "UNKNOWN", result.size(), stale));
            return result;
        } catch (RuntimeException ex) {
            if (observations != null) observations.record(Signal.QUOTE,
                    ex instanceof IllegalArgumentException ? Outcome.REJECTED : Outcome.FAILED,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            throw ex;
        }
    }

    private List<StockQuote> queryQuotes(List<String> stockCodes) {
        List<String> normalizedCodes = normalizeCodes(stockCodes);
        if (normalizedCodes.isEmpty()) {
            return List.of();
        }
        if (normalizedCodes.size() > MAX_CODES_PER_REQUEST) {
            throw new IllegalArgumentException(
                    "a quote request supports at most " + MAX_CODES_PER_REQUEST + " unique stock codes");
        }
        if (meterRegistry != null) {
            meterRegistry.summary("agentinvest.market.quote.batch.size")
                    .record(normalizedCodes.size());
        }

        Map<String, StockQuote> resultByCode = new LinkedHashMap<>();
        List<String> cacheMissCodes = readFreshQuotes(normalizedCodes, resultByCode);
        LocalDateTime marketNow = LocalDateTime.now(clock.withZone(MARKET_ZONE));
        if (!marketSessionService.isTradingSession(marketNow)) {
            cacheMissCodes.removeIf(code -> {
                // A 股交易日历只用于境内代码；港股/美股继续走各自市场的 stale 兜底判断。
                if (!StockCodeNormalizer.isMainlandCode(code)) {
                    return false;
                }
                StockQuote staleQuote = getStaleQuote(code);
                if (staleQuote == null || shouldRefreshOffHoursStale(marketNow, staleQuote)) {
                    return false;
                }
                resultByCode.put(code, staleQuote);
                return true;
            });
        }
        for (int start = 0; start < cacheMissCodes.size(); start += UPSTREAM_BATCH_SIZE) {
            int end = Math.min(start + UPSTREAM_BATCH_SIZE, cacheMissCodes.size());
            List<String> candidates = cacheMissCodes.subList(start, end);
            Map<String, RedisLeaseService.Lease> leasesByCode = acquireRefreshLeases(
                    candidates, resultByCode);
            List<String> ownedCodes = leaseService == null
                    ? candidates
                    : List.copyOf(leasesByCode.keySet());
            try {
                Map<String, StockQuote> fetched = fetchBatchWithBudget(ownedCodes);
                writeFetchedQuotes(fetched);
                resultByCode.putAll(fetched);
                addStaleFallbacks(ownedCodes, resultByCode);
            } finally {
                releaseRefreshLeases(ownedCodes, leasesByCode);
            }
        }
        recordCache("terminal_miss", normalizedCodes.size() - resultByCode.size());
        return normalizedCodes.stream()
                .map(resultByCode::get)
                .filter(Objects::nonNull)
                .toList();
    }

    public StockQuote getQuote(String stockCode) {
        List<StockQuote> quotes = getRealTimeQuotes(List.of(stockCode));
        return quotes.isEmpty() ? null : quotes.getFirst();
    }

    private List<String> normalizeCodes(List<String> stockCodes) {
        if (stockCodes == null || stockCodes.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> uniqueCodes = new LinkedHashSet<>();
        for (String stockCode : stockCodes) {
            if (stockCode == null) {
                continue;
            }
            String normalized = StockCodeNormalizer.normalizeStockCode(stockCode);
            if (!normalized.isBlank()) {
                uniqueCodes.add(normalized);
            }
        }
        return List.copyOf(uniqueCodes);
    }

    private List<String> readFreshQuotes(
            List<String> normalizedCodes, Map<String, StockQuote> resultByCode) {
        List<String> keys = normalizedCodes.stream().map(CACHE_KEY_QUOTE::concat).toList();
        List<Object> cachedValues = safeRedisMultiGet(keys);
        List<String> misses = new ArrayList<>();
        for (int index = 0; index < normalizedCodes.size(); index++) {
            Object cached = index < cachedValues.size() ? cachedValues.get(index) : null;
            if (cached instanceof StockQuote quote) {
                resultByCode.put(normalizedCodes.get(index), quote);
            } else {
                misses.add(normalizedCodes.get(index));
            }
        }
        recordCache("fresh_hit", normalizedCodes.size() - misses.size());
        recordCache("fresh_miss", misses.size());
        return misses;
    }

    private Map<String, RedisLeaseService.Lease> acquireRefreshLeases(
            List<String> stockCodes, Map<String, StockQuote> resultByCode) {
        if (leaseService == null) {
            return Map.of();
        }
        Map<String, RedisLeaseService.Lease> leasesByCode = new LinkedHashMap<>();
        for (String stockCode : stockCodes) {
            var lease = leaseService.tryAcquire(
                    "lease:market:quote:refresh:" + stockCode, REFRESH_LEASE_TTL);
            if (lease.isPresent()) {
                leasesByCode.put(stockCode, lease.orElseThrow());
                continue;
            }
            log.debug("market_quote_refresh_lease_skipped stockCode={}", stockCode);
            recordCache("lease_skipped", 1);
            StockQuote staleQuote = getStaleQuote(stockCode);
            if (staleQuote != null) {
                resultByCode.put(stockCode, staleQuote);
            }
        }
        return leasesByCode;
    }

    private void addStaleFallbacks(
            List<String> stockCodes, Map<String, StockQuote> resultByCode) {
        for (String stockCode : stockCodes) {
            if (resultByCode.containsKey(stockCode)) {
                continue;
            }
            StockQuote staleQuote = getStaleQuote(stockCode);
            if (staleQuote != null) {
                resultByCode.put(stockCode, staleQuote);
            }
        }
    }

    private void releaseRefreshLeases(
            List<String> stockCodes, Map<String, RedisLeaseService.Lease> leasesByCode) {
        for (String stockCode : stockCodes) {
            RedisLeaseService.Lease lease = leasesByCode.get(stockCode);
            if (lease != null) {
                lease.close();
            }
        }
    }

    private Map<String, StockQuote> fetchBatchWithBudget(List<String> stockCodes) {
        if (stockCodes.isEmpty()) {
            return Map.of();
        }
        List<MarketDataSource> availableSources = healthService.getAvailableQuoteSources();
        if (availableSources.isEmpty()) {
            availableSources = dataSources.stream()
                    .filter(MarketDataSource::supportsRealTimeQuotes)
                    .toList();
        }
        Map<String, StockQuote> quotesByCode = new LinkedHashMap<>();
        List<String> remainingCodes = new ArrayList<>(stockCodes);
        for (MarketDataSource source : availableSources) {
            if (remainingCodes.isEmpty() || Thread.currentThread().isInterrupted()) {
                break;
            }
            if (!source.isAvailable()) {
                continue;
            }
            if (source instanceof EastMoneyIndexQuoteDataSource
                    && remainingCodes.stream().noneMatch(EastMoneyIndexQuoteDataSource::isIndexCode)) {
                continue;
            }
            ProviderBudget budget = budgetFor(source.getName());
            RedisProviderConcurrencyService.Permit permit = null;
            if (concurrencyService != null) {
                var acquired = concurrencyService.tryAcquire(
                        budget.provider(), providerConcurrency(budget.provider()), Duration.ofSeconds(10));
                if (acquired.isEmpty()) {
                    log.debug("market_quote_provider_concurrency_rejected provider={}", budget.provider());
                    continue;
                }
                permit = acquired.orElseThrow();
            }
            try (RedisProviderConcurrencyService.Permit _ = permit) {
                if (tokenBucketService != null
                        && !tokenBucketService.tryAcquire(
                                budget.provider(), budget.refillPeriod(), budget.burst())) {
                    log.debug("market_quote_provider_budget_rejected provider={}", budget.provider());
                    continue;
                }
                fetchSourceQuotes(source, budget.provider(), remainingCodes, quotesByCode);
            }
        }
        return quotesByCode;
    }

    private void fetchSourceQuotes(
            MarketDataSource source,
            String provider,
            List<String> remainingCodes,
            Map<String, StockQuote> quotesByCode) {
        long start = System.currentTimeMillis();
        FutureTask<List<StockQuote>> request = new FutureTask<>(
                () -> source.getRealTimeQuotes(List.copyOf(remainingCodes)));
        try {
            quoteExecutor.execute(request);
            long timeout = source instanceof EastMoneyIndexQuoteDataSource ? INDEX_TIMEOUT_SECONDS : 6;
            List<StockQuote> quotes = request.get(timeout, TimeUnit.SECONDS);
            long latency = System.currentTimeMillis() - start;
            if (quotes == null || quotes.isEmpty()) {
                if (source instanceof EastMoneyIndexQuoteDataSource && !source.isAvailable()) {
                    healthService.markQuoteFailure(source.getName(), "Index endpoint in cooldown");
                    recordUpstream(provider, "failure", latency);
                    return;
                }
                recordUpstream(provider, "empty", latency);
                return;
            }
            int before = quotesByCode.size();
            addValidQuotes(remainingCodes, quotes, quotesByCode);
            int accepted = quotesByCode.size() - before;
            if (accepted > 0) healthService.markQuoteSuccess(source.getName(), latency);
            recordUpstream(provider, accepted == 0 ? "failure" : accepted < remainingCodes.size() ? "partial" : "success", latency);
            remainingCodes.removeIf(quotesByCode::containsKey);
        } catch (TimeoutException ex) {
            request.cancel(true);
            if (source instanceof EastMoneyIndexQuoteDataSource index) {
                index.startCooldown();
            }
            recordSourceFailure(source, provider, remainingCodes.size(), ex);
        } catch (InterruptedException ex) {
            request.cancel(true);
            Thread.currentThread().interrupt();
            recordSourceFailure(source, provider, remainingCodes.size(), ex);
        } catch (ExecutionException | RejectedExecutionException ex) {
            recordSourceFailure(source, provider, remainingCodes.size(), ex);
        }
    }

    private void recordSourceFailure(
            MarketDataSource source, String provider, int batchSize, Throwable ex) {
        if (tokenBucketService != null) {
            tokenBucketService.suspendIfRateLimited(provider, ex);
        }
        healthService.markQuoteFailure(source.getName(), ex.getMessage());
        log.warn("market_data_source_quote_failed source={} batchSize={} message={}",
                source.getName(), batchSize, ex.getMessage(), ex);
        recordUpstream(provider, RuntimeObservations.failure(ex).name().toLowerCase(java.util.Locale.ROOT), -1L);
    }

    private void recordUpstream(String provider, String outcome, long elapsedMillis) {
        if (observations != null) observations.record(source("quote", provider), outcome(outcome), elapsedMillis);
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter(
                "agentinvest.market.upstream.calls",
                "provider", provider,
                "operation", "quote",
                "outcome", outcome).increment();
        if (elapsedMillis > 0L) {
            Timer.builder("agentinvest.market.upstream.duration")
                    .tag("provider", provider)
                    .tag("operation", "quote")
                    .register(meterRegistry)
                    .record(Duration.ofMillis(elapsedMillis));
        }
    }

    private void recordCache(String outcome, int count) {
        if (meterRegistry != null && count > 0) {
            meterRegistry.counter(
                    "agentinvest.market.quote.cache",
                    "outcome", outcome).increment(count);
        }
    }

    private int providerConcurrency(String provider) {
        return "tencent".equals(provider) ? 2 : 1;
    }

    private ProviderBudget budgetFor(String sourceName) {
        return ProviderBudget.forSource(sourceName);
    }

    private void addValidQuotes(
            List<String> requestedCodes,
            List<StockQuote> quotes,
            Map<String, StockQuote> quotesByCode) {
        for (StockQuote quote : quotes) {
            if (quote == null || quote.getCode() == null) {
                continue;
            }
            String code = StockCodeNormalizer.normalizeStockCode(quote.getCode());
            if (!requestedCodes.contains(code)) {
                continue;
            }
            // 过滤无效行情（price 为 0，如新浪对部分指数返回全 0），避免被采纳并污染 stale 缓存
            if (quote.getPrice() != null && quote.getPrice().signum() <= 0) {
                continue;
            }
            quote.setCode(code);
            quote.setStale(false);
            quotesByCode.putIfAbsent(code, quote);
        }
    }

    private void writeFetchedQuotes(Map<String, StockQuote> fetched) {
        if (fetched.isEmpty()) {
            return;
        }
        Duration freshTtl = Duration.ofSeconds(QUOTE_CACHE_TTL_SECONDS
                + ThreadLocalRandom.current().nextLong(QUOTE_CACHE_JITTER_SECONDS + 1));
        try {
            redisTemplate.executePipelined(new SessionCallback<>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Object execute(RedisOperations<K, V> operations) {
                    RedisOperations<String, Object> typed =
                            (RedisOperations<String, Object>) operations;
                    fetched.forEach((code, quote) -> {
                        typed.opsForValue().set(CACHE_KEY_QUOTE + code, quote, freshTtl);
                        typed.opsForValue().set(
                                CACHE_KEY_QUOTE_STALE + code,
                                quote,
                                Duration.ofSeconds(QUOTE_STALE_TTL_SECONDS));
                    });
                    return null;
                }
            });
        } catch (RuntimeException ex) {
            log.warn("redis_quote_pipeline_write_failed quoteCount={} message={}",
                    fetched.size(), ex.getMessage(), ex);
        }
    }

    private StockQuote getStaleQuote(String stockCode) {
        Object stale = safeRedisGet(CACHE_KEY_QUOTE_STALE + stockCode);
        if (!(stale instanceof StockQuote quote) || isQuoteTooOld(quote)) {
            return null;
        }
        // 无效 stale（price 为 0）视为缺失，盘后回退会重新抓取而非返回全 0
        if (quote.getPrice() != null && quote.getPrice().signum() <= 0) {
            return null;
        }
        quote.setStale(true);
        recordCache("stale_fallback", 1);
        log.info("market_stale_quote_used stockCode={} quoteTime={}", stockCode, quote.getTime());
        return quote;
    }

    private boolean isQuoteTooOld(StockQuote quote) {
        if (quote.getTime() == null) {
            return true;
        }
        String code = StockCodeNormalizer.normalizeStockCode(quote.getCode());
        if (StockCodeNormalizer.isHkCode(code) || StockCodeNormalizer.isUsCode(code)) {
            // 港美股没有接入本地交易日历，按各自时区的本地日期 + 7 天保守兜底。
            ZoneId zone = StockCodeNormalizer.isUsCode(code) ? US_MARKET_ZONE : HK_MARKET_ZONE;
            LocalDateTime marketNow = LocalDateTime.now(clock.withZone(zone));
            return quote.getTime().toLocalDate().isBefore(marketNow.toLocalDate().minusDays(7));
        }
        LocalDateTime marketNow = LocalDateTime.now(clock.withZone(MARKET_ZONE));
        if (!marketSessionService.isTradingSession(marketNow)) {
            return quote.getTime().toLocalDate().isBefore(marketNow.toLocalDate().minusDays(7));
        }
        return quote.getTime().isBefore(marketNow.minusMinutes(QUOTE_STALE_MAX_AGE_MINUTES));
    }

    private boolean shouldRefreshOffHoursStale(LocalDateTime marketNow, StockQuote staleQuote) {
        return isSameDayIntradayQuoteBeforePostClose(marketNow, staleQuote.getTime())
                || isStaleFromPreviousTradingDay(marketNow, staleQuote)
                || shouldRefreshIndexQuote(marketNow, staleQuote);
    }

    /**
     * 若当前日历日为交易日且当前不在交易时段（盘前/盘后），stale 缓存仍停留在上一交易日，
     * 则应重新抓取，避免页面在新交易日早晨仍显示前一日收盘价。
     */
    private boolean isStaleFromPreviousTradingDay(LocalDateTime marketNow, StockQuote staleQuote) {
        if (staleQuote.getTime() == null) {
            return true;
        }
        if (marketSessionService.isTradingSession(marketNow)) {
            return false;
        }
        if (!marketSessionService.isTradingDay(marketNow.toLocalDate())) {
            return false;
        }
        return staleQuote.getTime().toLocalDate().isBefore(marketNow.toLocalDate());
    }

    private boolean isSameDayIntradayQuoteBeforePostClose(
            LocalDateTime marketNow, LocalDateTime quoteTime) {
        return quoteTime != null
                && marketNow.toLocalDate().equals(quoteTime.toLocalDate())
                && !marketNow.toLocalTime().isBefore(POST_CLOSE_REFRESH_TIME)
                && quoteTime.toLocalTime().isBefore(MARKET_CLOSE_TIME);
    }

    private boolean shouldRefreshIndexQuote(LocalDateTime marketNow, StockQuote quote) {
        if (quote == null || EastMoneyIndexQuoteDataSource.SOURCE_NAME.equals(quote.getSource())) {
            return false;
        }
        String code = StockCodeNormalizer.normalizeStockCode(quote.getCode());
        if (!EastMoneyIndexQuoteDataSource.isIndexCode(code)) return false;
        // Keep a complete Tencent close during an outage. Trading-day and post-close checks still take precedence.
        boolean validTencentClose = "Tencent".equals(quote.getSource())
                && quote.getTime() != null && !quote.getTime().toLocalTime().isBefore(MARKET_CLOSE_TIME)
                && quote.getPrice() != null && quote.getPrice().signum() > 0
                && quote.getPreClose() != null && quote.getPreClose().signum() > 0
                && quote.getChangePercent() != null;
        if (!validTencentClose || dataSources.stream().noneMatch(
                source -> source instanceof EastMoneyIndexQuoteDataSource && !source.isAvailable())) {
            return true;
        }
        // On holidays only reuse the most recent trading day's close, not an older cached close.
        var quoteDate = quote.getTime().toLocalDate();
        if (quoteDate.isAfter(marketNow.toLocalDate()) || !marketSessionService.isTradingDay(quoteDate)) return true;
        for (var day = quoteDate.plusDays(1); day.isBefore(marketNow.toLocalDate()); day = day.plusDays(1)) {
            if (marketSessionService.isTradingDay(day)) return true;
        }
        return false;
    }

    private List<Object> safeRedisMultiGet(List<String> keys) {
        try {
            List<Object> values = redisTemplate.opsForValue().multiGet(keys);
            return values == null ? List.of() : values;
        } catch (RuntimeException ex) {
            log.warn("redis_quote_multi_get_failed keyCount={} message={}", keys.size(), ex.getMessage(), ex);
            return List.of();
        }
    }

    private Object safeRedisGet(String key) {
        try {
            return redisTemplate.opsForValue().get(key);
        } catch (RuntimeException ex) {
            log.warn("redis_get_failed key={} message={}", key, ex.getMessage(), ex);
            return null;
        }
    }

}
