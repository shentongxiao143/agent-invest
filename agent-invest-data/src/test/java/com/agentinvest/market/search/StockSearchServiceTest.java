package com.agentinvest.market.search;

import com.agentinvest.market.MarketDataService.StockBasicRow;
import com.agentinvest.market.mapper.StockBasicQueryMapper;
import com.stock.crawler.datasource.MarketDataSource;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.StockQuote;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StockSearchServiceTest {

    @Test
    void mergesDatabaseAndOnlineSuggestInsteadOfStoppingAtFirstDatabaseHit() {
        StockBasicQueryMapper mapper = mock(StockBasicQueryMapper.class);
        when(mapper.searchStocks(anyString(), anyString(), anyString()))
                .thenReturn(List.of(row("600519", "贵州茅台", "SSE", "600519.SH")));
        FakeDataSource online = new FakeDataSource("Sina", 10, () -> List.of(
                quote("hk00700", "腾讯控股", "Sina"),
                quote("usaapl", "苹果", "Sina"),
                quote("sh600519", "贵州茅台", "Sina")));
        StockSearchService service = new StockSearchService(List.of(online), mapper);

        List<StockQuote> results = service.searchStock("腾讯");

        assertThat(results).extracting(StockQuote::getCode)
                .containsExactly("sh600519", "hk00700", "usaapl");
        assertThat(results.getFirst().getSource()).isEqualTo("stock_basic");
        assertThat(online.calls.get()).isEqualTo(1);
    }

    @Test
    void normalizesAndDeduplicatesAcrossSourcesKeepingPriorityOrder() {
        StockBasicQueryMapper mapper = mock(StockBasicQueryMapper.class);
        when(mapper.searchStocks(anyString(), anyString(), anyString())).thenReturn(List.of());
        AtomicInteger lowCalls = new AtomicInteger();
        FakeDataSource lowPriority = new FakeDataSource("LowPriority", 200, () -> {
            lowCalls.incrementAndGet();
            return List.of(quote("00700.HK", "腾讯控股-低优先级", "LowPriority"));
        });
        FakeDataSource highPriority = new FakeDataSource("HighPriority", 10, () -> List.of(
                quote("00700", "腾讯控股", "HighPriority"),
                quote("AAPL.US", "苹果", "HighPriority"),
                quote("usaapl", "苹果重复", "HighPriority")));
        StockSearchService service = new StockSearchService(List.of(lowPriority, highPriority), mapper);

        List<StockQuote> results = service.searchStock("腾讯");

        assertThat(results).extracting(StockQuote::getCode).containsExactly("hk00700", "usaapl");
        assertThat(results).extracting(StockQuote::getName).containsExactly("腾讯控股", "苹果");
        assertThat(results).extracting(StockQuote::getSource).containsOnly("HighPriority");
        assertThat(lowCalls.get()).isEqualTo(1);
    }

    @Test
    void isolatesFailingOrUnavailableSourceFromOtherSources() {
        StockBasicQueryMapper mapper = mock(StockBasicQueryMapper.class);
        when(mapper.searchStocks(anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("db down"));
        FakeDataSource broken = new FakeDataSource("Broken", 10, () -> {
            throw new IllegalStateException("upstream down");
        });
        FakeDataSource unavailable = new FakeDataSource("Unavailable", 20, () -> List.of(
                quote("usmsft", "微软", "Unavailable")));
        unavailable.available = false;
        FakeDataSource healthy = new FakeDataSource("Healthy", 30, () -> List.of(
                quote("usaapl", "苹果", "Healthy")));
        StockSearchService service = new StockSearchService(
                Arrays.asList(broken, unavailable, healthy), mapper);

        List<StockQuote> results = service.searchStock("苹果");

        assertThat(results).extracting(StockQuote::getCode).containsExactly("usaapl");
        assertThat(unavailable.calls.get()).isZero();
    }

    @Test
    void blankKeywordSkipsDatabaseAndDataSources() {
        StockBasicQueryMapper mapper = mock(StockBasicQueryMapper.class);
        FakeDataSource source = new FakeDataSource("Sina", 10, List::of);
        StockSearchService service = new StockSearchService(List.of(source), mapper);

        assertThat(service.searchStock("   ")).isEmpty();
        verifyNoInteractions(mapper);
        assertThat(source.calls.get()).isZero();
    }

    private static StockBasicRow row(String symbol, String name, String exchange, String tsCode) {
        StockBasicRow row = new StockBasicRow();
        row.setSymbol(symbol);
        row.setName(name);
        row.setExchange(exchange);
        row.setTsCode(tsCode);
        return row;
    }

    private static StockQuote quote(String code, String name, String source) {
        return StockQuote.builder().code(code).name(name).source(source).build();
    }

    private static class FakeDataSource implements MarketDataSource {
        private final String name;
        private final int priority;
        private final Supplier<List<StockQuote>> results;
        private final AtomicInteger calls = new AtomicInteger();
        private boolean available = true;

        private FakeDataSource(String name, int priority, Supplier<List<StockQuote>> results) {
            this.name = name;
            this.priority = priority;
            this.results = results;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public int getPriority() {
            return priority;
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public List<StockQuote> searchStock(String keyword) {
            calls.incrementAndGet();
            return results.get();
        }

        @Override
        public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
            return List.of();
        }

        @Override
        public List<KLineData> getKLineData(String stockCode, String period, int days) {
            return List.of();
        }
    }
}
