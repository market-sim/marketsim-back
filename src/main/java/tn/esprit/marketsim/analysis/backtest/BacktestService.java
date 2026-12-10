package tn.esprit.marketsim.analysis.backtest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.agent.realdata.MarketDataService;
import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.Prices;
import tn.esprit.marketsim.analysis.Strategy;
import tn.esprit.marketsim.analysis.StrategyParams;
import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyService;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestDetail;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestRequest;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.CompareRequest;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.ComparisonCurve;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.ComparisonResult;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.Curves;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.DataCheckResult;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.Segment;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.StrategyComparison;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.StoredSettings;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Run;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.backtest.PerformanceMetrics.Metrics;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3 : lance, enregistre et relit les backtests d'un utilisateur.
 *
 * <p>Chaine complete : strategie (type + parametres) -> historique reel (module 6) -> signaux
 * ({@link Signals}) -> simulation ({@link BacktestEngine}) -> metriques ({@link PerformanceMetrics}) -> base.
 * Une {@link IllegalArgumentException} devient un HTTP 400, une {@link NotFoundException} un HTTP 404.
 */
@Service
@RequiredArgsConstructor
public class BacktestService {

    /** Nombre minimum de seances pour qu'un backtest (ou une sous-periode) ait un sens. */
    static final int MIN_BARS = 30;

    /**
     * Pas assez d'historique avant la periode pour la chauffe des indicateurs d'une strategie.
     * C'est une IllegalArgumentException (donc un HTTP 400) ; un type a part permet a la comparaison
     * d'ajouter le nom de la strategie en cause, les autres erreurs etant communes a toutes les strategies.
     */
    static final class InsufficientHistoryException extends IllegalArgumentException {
        InsufficientHistoryException(String message) {
            super(message);
        }
    }

    private final BacktestRepository repository;
    private final StrategyService strategies;
    private final MarketDataService marketData;
    private final JsonMapper json;
    /** parametres par defaut des simulations (modifiables par l'administrateur) */
    private final SimulationDefaultsService defaults;

    /**
     * Filtre IA (phase 7), implemente dans analysis.research.ai. Hors du constructeur (injection facultative) : le
     * service se construit toujours avec ses cinq dependances, et sans filtre rien ne change.
     */
    private AiBacktestFilter aiFilter;

    @Autowired(required = false)
    public void setAiFilter(AiBacktestFilter aiFilter) {
        this.aiFilter = aiFilter;
    }

    // ===================== Lancer =====================

    @Transactional
    public BacktestDetail run(BacktestRequest req, User user) {
        if (req.strategyId() == null) {
            throw new IllegalArgumentException("strategyId : la stratégie à tester est obligatoire");
        }
        if (req.symbol() == null || req.symbol().isBlank()) {
            throw new IllegalArgumentException("symbol : l'actif est obligatoire");
        }
        Strategy strategy = strategies.findOne(req.strategyId(), user);   // 404 si elle n'est pas a moi
        if (strategy.getType() == null) {
            throw new IllegalArgumentException("Cette stratégie n'a pas de type : choisissez-en un "
                    + "(croisement de moyennes, RSI, MACD, Bollinger, buy & hold) avant de lancer un backtest");
        }
        StrategyParams params = StrategyRules.normalize(strategy.getType(), strategy.getParams());
        BacktestSettings settings = settings(req, defaults.current());    // valide avant de telecharger
        boolean filtered = Boolean.TRUE.equals(req.aiFilter());
        PriceSeries series;
        BacktestResult result;
        if (filtered) {
            // filtre IA (phase 7) : barres de recherche si l'actif en a ; service arrete = 503, jamais de repli
            if (aiFilter == null) {
                throw new IllegalArgumentException("aiFilter : le filtre IA n'est pas disponible sur ce serveur");
            }
            AiBacktestFilter.Filtered f = aiFilter.backtest(req.symbol(), strategy.getType(), params, settings,
                    req.from(), req.to(), req.splitDate(), () -> prices(req.symbol()));
            series = f.series();
            result = f.result();
        } else {
            series = prices(req.symbol());                                // 404 si l'actif est inconnu
            result = simulate(series, strategy.getType(), params, settings, req.from(), req.to(), req.splitDate());
        }
        Metrics m = result.metrics();
        LocalDate[] dates = result.curves().dates();

        Backtest b = new Backtest();
        b.setOwner(user);
        b.setStrategy(strategy);
        b.setStrategyName(strategy.getName());
        b.setStrategyType(strategy.getType());
        b.setSymbol(series.symbol());
        b.setFromDate(dates[0]);
        b.setToDate(dates[dates.length - 1]);
        b.setSplitDate(req.splitDate());
        b.setTotalReturn(m.totalReturn());
        b.setAnnualizedReturn(m.annualizedReturn());
        b.setSharpe(m.sharpe());
        b.setMaxDrawdown(m.maxDrawdown());
        b.setTrades(m.tradeCount());
        b.setWinRate(m.winRate());
        b.setBuyHoldReturn(m.buyHoldReturn());
        b.setExcessReturn(m.excessReturn());
        b.setDataSource(series.source());
        b.setDataHash(series.hash());
        b.setPeriodHash(Prices.periodHash(series, dates[0], dates[dates.length - 1]));
        b.setSettingsJson(json.writeValueAsString(new StoredSettings(params, settings)));
        b.setResultJson(json.writeValueAsString(result));
        b.setAiFilter(filtered);
        if (filtered && result.aiFilter() != null && result.aiFilter().model() != null) {
            b.setAiModelCardSha256(result.aiFilter().model().modelCardSha256());
            b.setAiThreshold(result.aiFilter().model().threshold());
        }
        repository.save(b);

        updateStrategySummary(strategy, b);
        return detail(b, params, settings, result);
    }

    /** Compare deux a cinq strategies sur une seule serie de cours, sans enregistrer les resultats. */
    public ComparisonResult compare(CompareRequest req, User user) {
        if (req == null) {
            throw new IllegalArgumentException("La demande de comparaison est obligatoire");
        }
        if (req.strategyIds() == null || req.strategyIds().size() < 2 || req.strategyIds().size() > 5) {
            throw new IllegalArgumentException("strategyIds : choisissez entre 2 et 5 stratégies");
        }
        if (req.strategyIds().stream().anyMatch(id -> id == null || id <= 0)) {
            throw new IllegalArgumentException("strategyIds : chaque identifiant doit être strictement positif");
        }
        if (req.strategyIds().stream().distinct().count() != req.strategyIds().size()) {
            throw new IllegalArgumentException("strategyIds : les stratégies doivent être distinctes");
        }
        if (req.symbol() == null || req.symbol().isBlank()) {
            throw new IllegalArgumentException("symbol : l'actif est obligatoire");
        }

        Long firstId = req.strategyIds().get(0);
        BacktestSettings settings = settings(new BacktestRequest(firstId, req.symbol(), req.from(), req.to(),
                req.initialCapital(), req.feeRate(), req.slippage(), req.stopLoss(), req.takeProfit(),
                req.positionFraction(), req.splitDate(), req.riskFreeRate()), defaults.current());

        List<Strategy> selected = new ArrayList<>(req.strategyIds().size());
        List<StrategyParams> params = new ArrayList<>(req.strategyIds().size());
        for (Long id : req.strategyIds()) {
            Strategy strategy = strategies.findOne(id, user);
            if (strategy.getType() == null) {
                throw new IllegalArgumentException("La stratégie « " + strategy.getName()
                        + " » n'a pas de type : choisissez sa règle avant de la comparer");
            }
            selected.add(strategy);
            params.add(StrategyRules.normalize(strategy.getType(), strategy.getParams()));
        }

        PriceSeries series = prices(req.symbol());   // charge une seule fois pour toutes les strategies
        List<StrategyComparison> results = new ArrayList<>(selected.size());
        Curves referenceCurves = null;
        Integer periodsPerYear = null;
        for (int i = 0; i < selected.size(); i++) {
            Strategy strategy = selected.get(i);
            BacktestResult result;
            try {
                result = simulate(series, strategy.getType(), params.get(i), settings,
                        req.from(), req.to(), req.splitDate());
            } catch (InsufficientHistoryException e) {
                // seule erreur qui depend de la strategie (sa periode de chauffe) : on dit laquelle est en cause
                throw new IllegalArgumentException("« " + strategy.getName() + " » — " + e.getMessage(), e);
            }
            Curves curves = result.curves();
            // meme serie et meme periode : toutes les strategies ont les memes dates, le meme buy & hold
            // et le meme nombre de seances par an
            if (referenceCurves == null) {
                referenceCurves = curves;
                periodsPerYear = result.periodsPerYear();
            }
            results.add(new StrategyComparison(strategy.getId(), strategy.getName(), strategy.getType(),
                    params.get(i), result.metrics(), result.train(), result.test(),
                    new ComparisonCurve(curves.equity(), curves.drawdown())));
        }

        LocalDate[] dates = referenceCurves.dates();
        LocalDate from = dates[0];
        LocalDate to = dates[dates.length - 1];
        return new ComparisonResult(series.symbol(), from, to, req.splitDate(), series.source(), series.hash(),
                settings, dates, referenceCurves.buyHold(), results, periodsPerYear,
                Prices.periodHash(series, from, to));
    }

    /**
     * Historique de l'actif (module 6), clotures arrondies a 6 decimales : le resultat est le meme que les cours
     * viennent d'un telechargement ou du cache ({@link Prices#normalized}).
     */
    PriceSeries prices(String symbol) {
        return Prices.normalized(marketData.series(symbol));
    }

    /**
     * Les cours de la periode d'un backtest enregistre sont-ils encore les memes ? (voir {@link DataCheck}).
     * Les cours actuels sont charges ici, a part de la lecture du detail : si la source ne repond pas, le detail
     * reste lisible et la verification dit seulement « indisponible ».
     */
    @Transactional(readOnly = true)
    public DataCheckResult dataCheck(Long id, User user) {
        Backtest b = mine(id, user);
        PriceSeries current = AiBacktestFilter.RESEARCH_SOURCE.equals(b.getDataSource())
                ? currentResearchPrices(b.getSymbol(), b.getPeriodHash())       // backtest filtre (phase 7)
                : currentPrices(b.getSymbol(), b.getPeriodHash());
        return DataCheck.check(b.getPeriodHash(), b.getFromDate(), b.getToDate(), current);
    }

    /** Barres de recherche actuelles d'un backtest filtre enregistre ; null si elles ne peuvent pas etre lues. */
    private PriceSeries currentResearchPrices(String symbol, String savedPeriodHash) {
        if (savedPeriodHash == null || aiFilter == null) return null;
        try {
            return aiFilter.researchPrices(symbol);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Cours actuels pour une verification ; null s'ils ne peuvent pas etre charges (ou si rien n'est a verifier). */
    public PriceSeries currentPrices(String symbol, String savedPeriodHash) {
        if (savedPeriodHash == null) return null;   // ancien enregistrement : inutile de telecharger
        try {
            return prices(symbol);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Simulation complete sur une serie deja chargee (methode statique : testable sans base ni reseau).
     * Avec une date de coupure, le moteur tourne trois fois, chaque fois depuis le capital initial et sans
     * position : periode entiere, entrainement (avant la coupure), test (a partir de la coupure).
     * Publique depuis le 2026-12-03 : reutilisee telle quelle par les backtests de recherche
     * ({@code analysis.research}), sans dupliquer sa logique.
     */
    public static BacktestResult simulate(PriceSeries series, StrategyType type, StrategyParams params,
                                   BacktestSettings settings, LocalDate from, LocalDate to, LocalDate split) {
        return simulateWithFilter(series, type, params, settings, from, to, split, null).result();
    }

    /**
     * Simulation et entrees examinees de la periode entiere.
     *
     * @param examined entrees examinees par le filtre sur la periode entiere (vide sans filtre), indices dans toute la
     *                 serie : {@code series.dates()[signalIndex]} est le jour du signal
     */
    public record Simulation(BacktestResult result, List<BacktestEngine.Examined> examined) {
    }

    /**
     * Meme simulation avec un filtre d'entree (phase 7) ; {@code filter} null = {@link #simulate}, resultat identique.
     * Avec une date de coupure, le filtre est consulte dans chacun des trois passages du moteur (periode entiere,
     * entrainement, test), chaque fois aux entrees du moteur sans filtre de ce passage.
     */
    public static Simulation simulateWithFilter(PriceSeries series, StrategyType type, StrategyParams params,
                                                BacktestSettings settings, LocalDate from, LocalDate to,
                                                LocalDate split, BacktestEngine.EntryFilter filter) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new IllegalArgumentException("La date de début doit précéder la date de fin");
        }
        LocalDate[] dates = series.dates();
        int lo = 0;
        while (lo < dates.length && from != null && dates[lo].isBefore(from)) lo++;
        int hi = dates.length - 1;
        while (hi >= 0 && to != null && dates[hi].isAfter(to)) hi--;
        if (lo > hi) {
            throw new IllegalArgumentException("Aucune donnée pour " + series.symbol() + " sur la période demandée");
        }

        // seances par an estimees sur tout l'historique de l'actif (son calendrier de cotation) : ~252 ou ~365
        int perYear = PerformanceMetrics.periodsPerYear(dates);
        double riskFree = settings.riskFreeRate();

        Run run = runOn(series, type, params, settings, lo, hi, "Période", filter);
        Segment train = null;
        Segment test = null;
        if (split != null) {
            if (!split.isAfter(dates[lo]) || split.isAfter(dates[hi])) {
                throw new IllegalArgumentException("La date de coupure (splitDate) doit être comprise dans la période du "
                        + "backtest, entre le " + dates[lo] + " et le " + dates[hi]);
            }
            int k = lo;                                  // premiere seance de la periode de test
            while (dates[k].isBefore(split)) k++;
            train = segment(runOn(series, type, params, settings, lo, k - 1, "Période d'entraînement", filter),
                    perYear, riskFree);
            test = segment(runOn(series, type, params, settings, k, hi, "Période de test", filter), perYear, riskFree);
        }

        Curves curves = new Curves(run.dates(), Rounding.round(run.equity(), 2), Rounding.round(run.buyHold(), 2),
                Rounding.round(PerformanceMetrics.drawdownCurve(run.equity()), 6));
        List<Trade> trades = run.trades().stream().map(Trade::rounded).toList();
        return new Simulation(new BacktestResult(PerformanceMetrics.compute(run, perYear, riskFree).rounded(), train,
                test, curves, trades, perYear), run.examined());
    }

    /** Verifie que la fenetre [lo, hi] est exploitable, calcule les signaux et lance le moteur. */
    private static Run runOn(PriceSeries series, StrategyType type, StrategyParams params, BacktestSettings settings,
                             int lo, int hi, String label, BacktestEngine.EntryFilter filter) {
        LocalDate[] dates = series.dates();
        int bars = hi - lo + 1;
        if (bars < MIN_BARS) {
            throw new IllegalArgumentException(label + " trop courte : " + bars + " séance(s)"
                    + (bars > 0 ? " du " + dates[lo] + " au " + dates[hi] : "")
                    + ", il en faut au moins " + MIN_BARS);
        }
        // Le premier signal possible est au jour d'indice warmup-1 (compte depuis le debut de l'historique)
        int warmup = Signals.warmup(type, params);
        int usable = hi - Math.max(lo, warmup - 1) + 1;
        if (usable < MIN_BARS) {
            throw new InsufficientHistoryException(label + " : historique insuffisant. Cette stratégie a besoin de "
                    + warmup + " séances avant son premier signal ; il n'en reste que " + Math.max(usable, 0)
                    + " exploitable(s), il en faut au moins " + MIN_BARS);
        }
        Signal[] signals = Signals.compute(type, params, series.closes(), lo);
        return BacktestEngine.run(dates, series.closes(), signals, lo, hi, settings, filter);
    }

    private static Segment segment(Run run, int periodsPerYear, double riskFreeRate) {
        LocalDate[] d = run.dates();
        return new Segment(d[0], d[d.length - 1], PerformanceMetrics.compute(run, periodsPerYear, riskFreeRate).rounded());
    }

    /** Reglages du backtest avec les valeurs par defaut d'origine ({@link BacktestSettings#BUILT_IN}). */
    static BacktestSettings settings(BacktestRequest req) {
        return settings(req, BacktestSettings.BUILT_IN);
    }

    /**
     * Reglages du backtest : une valeur absente prend celle des parametres par defaut ({@code defaults}), puis
     * controle des bornes. Pour le stop-loss et le take-profit, 0 veut dire « aucun » : c'est ainsi qu'on en
     * desactive un que les parametres par defaut activent. Public : la meme regle valide les parametres par
     * defaut eux-memes ({@link SimulationDefaultsService}).
     */
    public static BacktestSettings settings(BacktestRequest req, BacktestSettings defaults) {
        double capital = req.initialCapital() == null ? defaults.initialCapital() : req.initialCapital();
        double fee = req.feeRate() == null ? defaults.feeRate() : req.feeRate();
        double slippage = req.slippage() == null ? defaults.slippage() : req.slippage();
        double fraction = req.positionFraction() == null ? defaults.positionFraction() : req.positionFraction();
        Double stopLoss = optionalRate(req.stopLoss(), defaults.stopLoss());
        Double takeProfit = optionalRate(req.takeProfit(), defaults.takeProfit());
        // ecriture en "!(...)" pour refuser aussi NaN
        if (!(capital > 0 && capital <= 1e12)) {
            throw new IllegalArgumentException("initialCapital : le capital initial doit être strictement positif");
        }
        if (!(fee >= 0 && fee <= 0.05)) {
            throw new IllegalArgumentException("feeRate : les frais doivent être entre 0 et 0.05 (5 %) ; 0.001 = 0,1 %");
        }
        if (!(slippage >= 0 && slippage <= 0.05)) {
            throw new IllegalArgumentException("slippage : le glissement doit être entre 0 et 0.05 (5 %)");
        }
        if (stopLoss != null && !(stopLoss > 0 && stopLoss < 1)) {
            throw new IllegalArgumentException("stopLoss : le stop-loss doit être entre 0 et 1 (0.05 = 5 % ; 0 = aucun)");
        }
        if (takeProfit != null && !(takeProfit > 0 && takeProfit <= 10)) {
            throw new IllegalArgumentException("takeProfit : le take-profit doit être entre 0 et 10 (0.10 = 10 % ; 0 = aucun)");
        }
        if (!(fraction > 0 && fraction <= 1)) {
            throw new IllegalArgumentException(
                    "positionFraction : la part du capital engagée doit être supérieure à 0 et au plus 1 (1 = 100 %)");
        }
        double riskFree = req.riskFreeRate() == null ? defaults.riskFreeRate() : req.riskFreeRate();
        if (!(riskFree >= 0 && riskFree <= BacktestSettings.MAX_RISK_FREE_RATE)) {
            throw new IllegalArgumentException(
                    "riskFreeRate : le taux sans risque doit être entre 0 et 0.20 (20 % par an) ; 0.02 = 2 %");
        }
        return new BacktestSettings(capital, fee, slippage, stopLoss, takeProfit, fraction, riskFree);
    }

    /** Stop-loss ou take-profit : absent = valeur par defaut ; 0 = aucun (null). */
    private static Double optionalRate(Double requested, Double defaultValue) {
        Double value = requested == null ? defaultValue : requested;
        return value != null && value == 0 ? null : value;
    }

    // ===================== Lire =====================

    /** Mes backtests, du plus recent au plus ancien ; {@code strategyId} (facultatif) filtre sur une strategie. */
    public List<BacktestSummary> findMine(User user, Long strategyId) {
        return repository.summaries(user.getId()).stream()
                .filter(s -> strategyId == null || strategyId.equals(s.strategyId()))
                .toList();
    }

    @Transactional(readOnly = true)
    public BacktestDetail findOne(Long id, User user) {
        Backtest b = mine(id, user);
        StoredSettings stored = json.readValue(b.getSettingsJson(), StoredSettings.class);
        BacktestResult result = json.readValue(b.getResultJson(), BacktestResult.class);
        return detail(b, stored.params(), stored.settings(), result);
    }

    // ===================== Supprimer =====================

    /** Supprime un backtest, puis remet le resume de la strategie sur son backtest restant le plus recent. */
    @Transactional
    public void delete(Long id, User user) {
        remove(mine(id, user));
    }

    // ===================== Administration (routes reservees a l'ADMIN) =====================

    /** Un backtest de n'importe quel utilisateur, en lecture seule (meme format que pour son proprietaire). */
    @Transactional(readOnly = true)
    public BacktestDetail findAny(Long id) {
        Backtest b = any(id);
        StoredSettings stored = json.readValue(b.getSettingsJson(), StoredSettings.class);
        BacktestResult result = json.readValue(b.getResultJson(), BacktestResult.class);
        return detail(b, stored.params(), stored.settings(), result);
    }

    /** Supprime le backtest de n'importe quel utilisateur ; le resume de sa strategie est remis a jour. */
    @Transactional
    public void deleteAny(Long id) {
        remove(any(id));
    }

    private Backtest any(Long id) {
        return repository.findById(id).orElseThrow(() -> new NotFoundException("Backtest introuvable"));
    }

    private void remove(Backtest b) {
        Strategy strategy = b.getStrategy();
        repository.delete(b);
        Backtest latest = repository.findFirstByStrategyIdOrderByCreatedAtDescIdDesc(strategy.getId()).orElse(null);
        updateStrategySummary(strategy, latest);
    }

    // ===================== Outils =====================

    /** Un utilisateur ne voit que ses propres backtests : celui d'un autre est "introuvable". */
    private Backtest mine(Long id, User user) {
        return repository.findByIdAndOwnerId(id, user.getId())
                .orElseThrow(() -> new NotFoundException("Backtest introuvable"));
    }

    /**
     * Recopie dans la strategie le resume de son dernier backtest (null = plus aucun backtest).
     * winRate et maxDrawdown y sont en pourcentage, arrondis a 2 decimales (affichage de la liste).
     */
    private void updateStrategySummary(Strategy strategy, Backtest last) {
        if (last == null) {
            strategies.recordBacktest(strategy, null, null, null, null);
            return;
        }
        strategies.recordBacktest(strategy,
                Rounding.round(last.getSharpe(), 2),
                last.getWinRate() == null ? null : Rounding.round(last.getWinRate() * 100, 2),
                last.getMaxDrawdown() == null ? null : Rounding.round(last.getMaxDrawdown() * 100, 2),
                last.getTrades());
    }

    private static BacktestDetail detail(Backtest b, StrategyParams params, BacktestSettings settings,
                                         BacktestResult r) {
        return new BacktestDetail(b.getId(), b.getStrategy().getId(), b.getStrategyName(), b.getStrategyType(),
                params, b.getSymbol(), b.getFromDate(), b.getToDate(), b.getSplitDate(), b.getCreatedAt(),
                b.getDataSource(), b.getDataHash(), settings, r.metrics(), r.train(), r.test(), r.curves(), r.trades(),
                r.periodsPerYear(), r.aiFilter());
    }
}
