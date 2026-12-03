package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.analysis.StrategyParams;
import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.backtest.BacktestService;
import tn.esprit.marketsim.analysis.backtest.BacktestSettings;
import tn.esprit.marketsim.analysis.backtest.PerformanceMetrics.Metrics;

/**
 * Module 3, donnees de recherche : backtest d'une strategie sur un instrument d'un instantane fige, SANS rien
 * enregistrer (ni entite Backtest, ni utilisateur). Le moteur est celui de l'application, reutilise tel quel :
 * {@link BacktestService#simulate} sur les clotures ajustees de l'instantane, normalisees comme dans l'application
 * ({@link SnapshotSeries#closeSeries()}).
 *
 * <p>Reglages d'etiquetage fixes ({@link #RESEARCH_SETTINGS}), independants des parametres par defaut de
 * l'administrateur : les resultats ne dependent que de l'instantane, de la strategie et de ses parametres.
 */
@Service
@RequiredArgsConstructor
public class ResearchBacktestService {

    /** Capital 10 000 $, frais 0,1 %, glissement 0, ni stop-loss ni take-profit, 100 % du capital, taux sans risque 0. */
    public static final BacktestSettings RESEARCH_SETTINGS = new BacktestSettings(10_000, 0.001, 0, null, null, 1.0, 0.0);

    private final SnapshotSeriesLoader loader;

    /** Demande : type obligatoire ; parametres absents = valeurs par defaut ; periode facultative. */
    public record Request(String symbol, StrategyType type, StrategyParams params, LocalDate from, LocalDate to) {
    }

    /**
     * Resultat, sans les courbes.
     *
     * @param from premiere seance de la periode testee
     * @param to   derniere seance
     */
    public record Result(Long snapshotId, String snapshotName, String snapshotSha256, String symbol, StrategyType type,
                         StrategyParams params, BacktestSettings settings, LocalDate from, LocalDate to, int bars,
                         int periodsPerYear, Metrics metrics, List<Trade> trades) {
    }

    /**
     * @throws IllegalArgumentException type absent, parametres invalides, periode trop courte (400)
     * @throws tn.esprit.marketsim.common.NotFoundException instantane ou instrument introuvable (404)
     */
    @Transactional(readOnly = true)
    public Result run(Long snapshotId, Request request) {
        if (request == null || request.type() == null) {
            throw new IllegalArgumentException("type : la stratégie est obligatoire (SMA_CROSS, EMA_CROSS, RSI, MACD, "
                    + "BOLLINGER ou BUY_AND_HOLD).");
        }
        SnapshotSeries series = loader.load(snapshotId, request.symbol());
        return run(series, request.type(), request.params(), request.from(), request.to());
    }

    /** Backtest sur une serie deja chargee (sans base). */
    static Result run(SnapshotSeries series, StrategyType type, StrategyParams rawParams, LocalDate from,
                      LocalDate to) {
        StrategyParams params = StrategyRules.normalize(type, rawParams);
        BacktestResult result = BacktestService.simulate(series.closeSeries(), type, params, RESEARCH_SETTINGS, from,
                to, null);
        LocalDate[] dates = result.curves().dates();
        return new Result(series.snapshotId(), series.snapshotName(), series.snapshotSha256(), series.symbol(), type,
                params, RESEARCH_SETTINGS, dates[0], dates[dates.length - 1], dates.length, result.periodsPerYear(),
                result.metrics(), result.trades());
    }
}
