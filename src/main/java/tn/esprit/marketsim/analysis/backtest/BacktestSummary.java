package tn.esprit.marketsim.analysis.backtest;

import java.time.LocalDate;
import java.time.LocalDateTime;

import tn.esprit.marketsim.analysis.StrategyType;

/**
 * Module 3 : resume d'un backtest pour la liste (sans les courbes ni les trades, qui sont volumineux).
 * Rempli directement par la requete de {@link BacktestRepository#summaries}. Taux en fractions.
 *
 * @param aiFilter vrai pour un backtest filtre par l'IA (phase 7) ; faux ou null (avant la phase 7) sinon
 */
public record BacktestSummary(Long id, Long strategyId, String strategyName, StrategyType strategyType,
                              String symbol, LocalDate from, LocalDate to, LocalDate splitDate,
                              LocalDateTime createdAt, Double totalReturn, Double annualizedReturn, Double sharpe,
                              Double maxDrawdown, Integer tradeCount, Double winRate, Double buyHoldReturn,
                              Double excessReturn, Boolean aiFilter) {

    /** Resume sans l'information du filtre IA (comme avant la phase 7). */
    public BacktestSummary(Long id, Long strategyId, String strategyName, StrategyType strategyType, String symbol,
                           LocalDate from, LocalDate to, LocalDate splitDate, LocalDateTime createdAt,
                           Double totalReturn, Double annualizedReturn, Double sharpe, Double maxDrawdown,
                           Integer tradeCount, Double winRate, Double buyHoldReturn, Double excessReturn) {
        this(id, strategyId, strategyName, strategyType, symbol, from, to, splitDate, createdAt, totalReturn,
                annualizedReturn, sharpe, maxDrawdown, tradeCount, winRate, buyHoldReturn, excessReturn, null);
    }
}
