package com.agentinvest.market.search;

import com.agentinvest.market.mapper.StockBasicQueryMapper;
import com.agentinvest.market.util.StockCodeNormalizer;
import com.stock.crawler.datasource.MarketDataSource;
import com.stock.crawler.model.StockQuote;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 股票搜索服务
 * 负责股票代码/名称搜索，优先从数据库查询，降级到数据源
 */
@Slf4j
@Service
public class StockSearchService {

    private final List<MarketDataSource> dataSources;
    private final StockBasicQueryMapper stockBasicQueryMapper;

    public StockSearchService(
            List<MarketDataSource> dataSources,
            StockBasicQueryMapper stockBasicQueryMapper) {
        this.dataSources = dataSources.stream()
                .sorted(Comparator.comparingInt(MarketDataSource::getPriority))
                .toList();
        this.stockBasicQueryMapper = stockBasicQueryMapper;
    }

    /**
     * 搜索股票
     *
     * @param keyword 搜索关键词（股票代码或名称）
     * @return 匹配的股票列表
     */
    public List<StockQuote> searchStock(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return new ArrayList<>();
        }
        // 合并数据库与在线 Suggest：数据库只覆盖 A 股，不能因为 A 股命中就截断港美股。
        Map<String, StockQuote> merged = new LinkedHashMap<>();
        mergeResults(merged, searchStockFromDatabase(keyword));
        for (MarketDataSource dataSource : dataSources) {
            if (!dataSource.isAvailable()) {
                continue;
            }
            try {
                mergeResults(merged, dataSource.searchStock(keyword));
            } catch (RuntimeException ex) {
                log.warn("market_data_source_search_failed source={} keyword={} message={}",
                        dataSource.getName(), keyword, ex.getMessage(), ex);
            }
        }
        return new ArrayList<>(merged.values());
    }

    private void mergeResults(Map<String, StockQuote> merged, List<StockQuote> results) {
        if (results == null || results.isEmpty()) {
            return;
        }
        for (StockQuote quote : results) {
            if (quote == null || quote.getCode() == null || quote.getCode().isBlank()) {
                continue;
            }
            String code = StockCodeNormalizer.normalizeStockCode(quote.getCode());
            if (code.isBlank() || merged.containsKey(code)) {
                continue;
            }
            StockQuote snapshot = quote.copy();
            snapshot.setCode(code);
            merged.put(code, snapshot);
        }
    }

    private List<StockQuote> searchStockFromDatabase(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return new ArrayList<>();
        }
        String normalizedKeyword = keyword.trim();
        String likeKeyword = "%" + normalizedKeyword + "%";
        try {
            return stockBasicQueryMapper.searchStocks(likeKeyword, normalizedKeyword, normalizedKeyword + ".%")
                    .stream()
                    .map(row -> StockQuote.builder()
                            .code(StockCodeNormalizer.toExchangePrefixedCode(
                                    row.getSymbol(), row.getExchange(), row.getTsCode()))
                            .name(row.getName())
                            .source("stock_basic")
                            .build())
                    .toList();
        } catch (RuntimeException ex) {
            log.warn("market_search_database_failed keyword={} message={}", normalizedKeyword, ex.getMessage(), ex);
            return new ArrayList<>();
        }
    }

}
