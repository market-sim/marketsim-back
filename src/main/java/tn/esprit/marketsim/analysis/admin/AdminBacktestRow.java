package tn.esprit.marketsim.analysis.admin;

import java.time.LocalDate;
import java.time.LocalDateTime;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.admin.AdminRows.Owner;

/**
 * Module 3, administration : backtest de n'importe quel utilisateur, sans courbes ni trades. Rempli directement
 * par les requetes de {@link AdminBacktestQueries}. Taux en fractions. {@code aiFilter} : vrai pour un backtest lance
 * avec le filtre IA (phase 7), null pour les autres.
 */
public record AdminBacktestRow(Long id, Long ownerId, String ownerFirstName, String ownerLastName, String ownerEmail,
                               Long strategyId, String strategyName, StrategyType strategyType, String symbol,
                               LocalDate from, LocalDate to, LocalDateTime createdAt, Double totalReturn,
                               Double annualizedReturn, Double sharpe, Double maxDrawdown, Integer tradeCount,
                               Double buyHoldReturn, Boolean aiFilter) {

    /** Backtest sans information sur le filtre IA (lignes construites avant la phase 8). */
    public AdminBacktestRow(Long id, Long ownerId, String ownerFirstName, String ownerLastName, String ownerEmail,
                            Long strategyId, String strategyName, StrategyType strategyType, String symbol,
                            LocalDate from, LocalDate to, LocalDateTime createdAt, Double totalReturn,
                            Double annualizedReturn, Double sharpe, Double maxDrawdown, Integer tradeCount,
                            Double buyHoldReturn) {
        this(id, ownerId, ownerFirstName, ownerLastName, ownerEmail, strategyId, strategyName, strategyType, symbol,
                from, to, createdAt, totalReturn, annualizedReturn, sharpe, maxDrawdown, tradeCount, buyHoldReturn, null);
    }

    public Owner owner() {
        return Owner.of(ownerId, ownerFirstName, ownerLastName, ownerEmail);
    }
}
