package tn.esprit.marketsim.analysis.research.ai;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.Prices;
import tn.esprit.marketsim.analysis.StrategyParams;
import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.AiBacktestFilter;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport.Contribution;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport.Decision;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport.ExaminedSignal;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.ComparisonCurve;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Examined;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.backtest.BacktestService;
import tn.esprit.marketsim.analysis.backtest.BacktestService.Simulation;
import tn.esprit.marketsim.analysis.backtest.BacktestSettings;
import tn.esprit.marketsim.analysis.backtest.PerformanceMetrics.Metrics;
import tn.esprit.marketsim.analysis.research.ResearchBacktestService;
import tn.esprit.marketsim.analysis.research.ResearchCategory;
import tn.esprit.marketsim.analysis.research.ResearchConflictException;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService;
import tn.esprit.marketsim.analysis.research.ResearchFeatures;
import tn.esprit.marketsim.analysis.research.ResearchInstrument;
import tn.esprit.marketsim.analysis.research.ResearchInstrumentRepository;
import tn.esprit.marketsim.analysis.research.ResearchLiveSeriesLoader;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.ModelView;
import tn.esprit.marketsim.analysis.research.SnapshotSeries;
import tn.esprit.marketsim.analysis.research.SnapshotSeriesLoader;
import tools.jackson.databind.JsonNode;

/**
 * Module 3, filtre IA (phase 7) : a chaque entree d'une strategie, le service IA (modele v1, EXPLORATOIRE) dit s'il
 * faut prendre ou ignorer le trade.
 *
 * <h2>Deroulement d'un backtest filtre</h2>
 * <ol>
 *   <li>Fiche du modele (GET /model) : service arrete ou trop lent = 503, jamais de repli sur un backtest non
 *       filtre.</li>
 *   <li>Donnees : barres de recherche Tiingo de l'actif (ouverture, plus haut, plus bas, cloture ajustes) ; sans
 *       barres de recherche, donnees habituelles (module 6, clotures seulement) et filtre sans effet.</li>
 *   <li>Moteur SANS filtre ({@link BacktestService#simulateWithFilter} avec un filtre qui accepte tout et note les
 *       jours consultes) : ses entrees sont exactement celles que le filtre examinera.</li>
 *   <li>Variables de chaque jour de signal, par la meme fonction que l'export du jeu de donnees
 *       ({@link ResearchFeatures#compute} sur toute la serie, puis {@link ResearchDatasetService#numericFeaturesAt}) :
 *       la valeur du jour J n'utilise que les seances 0 a J. Hors du domaine (strategie ou categorie jamais vue a
 *       l'entrainement, variable non calculable qui ne peut pas etre vide) : l'entree passe sans filtre, avec un
 *       avertissement.</li>
 *   <li>Appels groupes : /predict puis /explain par lots de {@value #BATCH}. La decision d'un jour ne depend que de
 *       ses variables (service sans etat, somme exacte du log-odds) : grouper donne le meme resultat qu'un appel par
 *       signal ({@code oneAtATime}, compare dans les tests et la route de parite).</li>
 *   <li>Moteur AVEC filtre : il accepte ou refuse les trades du moteur sans filtre (regle decrite dans
 *       {@link BacktestEngine}).</li>
 * </ol>
 */
@Service
public class AiBacktestFilterService implements AiBacktestFilter {

    static final int BATCH = 1000;
    static final int TOP_CONTRIBUTIONS = 3;

    static final String RULE = "Le filtre accepte ou refuse les trades du backtest sans filtre : il n'examine que les "
            + "entrées que le moteur sans filtre ouvrirait. Une entrée ignorée n'ouvre aucune position, et rien n'est "
            + "réexaminé avant la sortie du trade qu'elle aurait donné (ni la suite du même signal, ni un nouveau "
            + "signal). Les sorties, les frais, le stop-loss et le take-profit ne changent pas.";
    static final String YAHOO_NOTE = "Les métriques sans filtre de ce bloc peuvent différer du backtest habituel sur "
            + "Yahoo (module 6) : autre source de prix (Tiingo) et, sans date de début, tout l'historique des barres de "
            + "recherche au lieu de 10 ans.";
    static final String APP_DATA_NOTE = "Sans barres de recherche, l'ouverture, le plus haut et le plus bas manquent : "
            + "atr_14_pct, close_location et gap_open ne sont pas calculables, toutes les entrées passent sans filtre.";

    private final IaServiceClient client;
    private final ResearchRegistryService registry;
    private final ResearchLiveSeriesLoader live;
    private final SnapshotSeriesLoader snapshots;
    private final ResearchInstrumentRepository instruments;

    public AiBacktestFilterService(IaServiceClient client, ResearchRegistryService registry,
                                   ResearchLiveSeriesLoader live, SnapshotSeriesLoader snapshots,
                                   ResearchInstrumentRepository instruments) {
        this.client = client;
        this.registry = registry;
        this.live = live;
        this.snapshots = snapshots;
        this.instruments = instruments;
    }

    // ===================== Modele =====================

    /**
     * Modele servi, lu une fois par backtest.
     *
     * @param nullable            variables que le pipeline remplace quand elles sont absentes
     * @param outOfDomainWhenOne  indicatrices jamais a 1 a l'entrainement (crypto, buy &amp; hold)
     * @param trainingInstruments instruments de l'entrainement (fiche du modele)
     * @param frontier            frontiere de l'entrainement : trades fermes avant cette date (fiche du modele)
     */
    record ModelContext(double threshold, int maxSignals, Set<String> nullable, List<String> outOfDomainWhenOne,
                        Set<String> trainingInstruments, LocalDate frontier, AiFilterReport.Model block,
                        List<String> warnings) {
    }

    /** GET /model du service (503 s'il est arrete) et modele du registre retrouve par l'empreinte de sa fiche. */
    ModelContext modelContext() {
        IaApi.ModelInfo info = client.model();
        String cardSha = info.version() == null ? null : info.version().modelCardSha256();
        return context(info, registry.modelByCardSha256(cardSha).orElse(null));
    }

    static ModelContext context(IaApi.ModelInfo info, ModelView registered) {
        if (!IaService.variableNames(info).equals(ResearchDatasetService.featureColumns())) {
            throw new ResearchConflictException("Les variables du service IA ne sont pas celles de "
                    + ResearchFeatures.VERSION + " (ordre compris) : filtre impossible.");
        }
        Set<String> nullable = new LinkedHashSet<>();
        List<String> outOfDomain = new ArrayList<>();
        for (IaApi.Variable v : info.variables()) {
            if (v.nullable()) {
                nullable.add(v.name());
            }
            if (v.outOfDomainWhenOne()) {
                outOfDomain.add(v.name());
            }
        }
        JsonNode card = info.card();
        Set<String> training = new TreeSet<>();
        LocalDate frontier = null;
        if (card != null) {
            JsonNode list = card.path("training").path("instruments");
            for (int i = 0; i < list.size(); i++) {
                training.add(list.get(i).asString(""));
            }
            frontier = date(card.path("frontier").asString(""));
        }
        IaApi.Version version = info.version();
        IaApi.Status status = info.status();
        List<String> warnings = new ArrayList<>();
        if (registered == null) {
            warnings.add("Modèle servi absent du registre de cette base (fiche "
                    + (version == null ? "inconnue" : version.modelCardSha256())
                    + ") : sa note de statut n'est pas disponible.");
        } else if (status == null || registered.status() == null
                || !registered.status().name().equals(status.code())) {
            warnings.add("Statut du registre (" + registered.status() + ") différent de celui du service ("
                    + (status == null ? null : status.code()) + ").");
        }
        AiFilterReport.Model block = new AiFilterReport.Model(
                version == null ? null : version.name(), version == null ? null : version.approach(),
                version == null ? null : version.featureVersion(), version == null ? null : version.modelCardSha256(),
                version == null ? null : version.joblibSha256(), info.threshold(), info.decisionRule(),
                status == null ? null : status.code(), status == null ? null : status.label(),
                registered == null ? null : registered.statusNote(), registered != null,
                registered == null ? null : registered.id());
        return new ModelContext(info.threshold(), info.maxSignals(), nullable, outOfDomain, training, frontier, block,
                warnings);
    }

    private static LocalDate date(String text) {
        try {
            return text == null || text.isBlank() ? null : LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    // ===================== Donnees =====================

    /**
     * Donnees d'un backtest filtre.
     *
     * @param series       serie du moteur (clotures ajustees arrondies, comme l'application)
     * @param featureDates dates des variables (null sans barres de recherche)
     * @param features     variables numeriques de chaque seance, calculees sur toute la serie (null sans barres)
     * @param instrument   symbole de l'instrument de recherche (ou de l'actif sans barres de recherche)
     */
    record FilterData(PriceSeries series, LocalDate[] featureDates, Map<String, double[]> features,
                      ResearchCategory category, String instrument, AiFilterReport.DataSource info) {
    }

    /** Barres de recherche (instantane ou en direct) : serie du moteur et variables, par le calcul de l'export. */
    static FilterData researchData(SnapshotSeries s, PriceSeries engineSeries, ResearchCategory category,
                                   AiFilterReport.DataSource info) {
        if (!Arrays.equals(engineSeries.dates(), s.dates())) {
            throw new IllegalStateException("Barres de recherche de " + s.symbol() + " : dates du moteur différentes "
                    + "de celles des variables.");
        }
        return new FilterData(engineSeries, s.dates(),
                ResearchFeatures.compute(s.adjOpen(), s.adjHigh(), s.adjLow(), s.adjClose()), category, s.symbol(),
                info);
    }

    /** Serie du moteur tiree de barres de recherche : clotures ajustees, normalisees comme dans l'application. */
    static PriceSeries engineSeries(SnapshotSeries s, String symbol, String source) {
        return Prices.normalized(PriceSeries.of(symbol, source, Arrays.asList(s.dates()),
                Arrays.stream(s.adjClose()).boxed().toList()));
    }

    /** Barres de recherche actuelles de l'actif ; vide s'il n'en a pas. */
    Optional<FilterData> liveData(String symbol) {
        return live.load(symbol).map(l -> {
            ResearchInstrument instrument = l.instrument();
            String appSymbol = instrument.getAppSymbol() != null ? instrument.getAppSymbol() : instrument.getSymbol();
            AiFilterReport.DataSource info = new AiFilterReport.DataSource(AiFilterReport.DataKind.RESEARCH_LIVE,
                    "barres de recherche Tiingo, en direct (dernière barre le " + l.lastDate() + ")",
                    instrument.getSymbol(), null, null, l.firstDate(), l.lastDate(), l.series().size(), YAHOO_NOTE);
            return researchData(l.series(), engineSeries(l.series(), appSymbol, RESEARCH_SOURCE),
                    instrument.getCategory(), info);
        });
    }

    /** Barres d'un instantane fige (route d'administration et preuve de parite). */
    FilterData snapshotData(Long snapshotId, String symbol) {
        SnapshotSeries s = snapshots.load(snapshotId, symbol);
        ResearchCategory category = instruments.findBySymbol(s.symbol()).map(ResearchInstrument::getCategory)
                .orElse(null);
        LocalDate first = s.size() == 0 ? null : s.dates()[0];
        LocalDate last = s.size() == 0 ? null : s.dates()[s.size() - 1];
        AiFilterReport.DataSource info = new AiFilterReport.DataSource(AiFilterReport.DataKind.RESEARCH_SNAPSHOT,
                "barres de recherche Tiingo, instantané « " + s.snapshotName() + " » (dernière barre le " + last + ")",
                s.symbol(), s.snapshotName(), s.snapshotSha256(), first, last, s.size(), YAHOO_NOTE);
        return researchData(s, s.closeSeries(), category, info);
    }

    /** Donnees habituelles (module 6) : clotures seulement, aucune variable calculable. */
    static FilterData appData(PriceSeries series) {
        LocalDate[] d = series.dates();
        AiFilterReport.DataSource info = new AiFilterReport.DataSource(AiFilterReport.DataKind.APP_DATA,
                "données habituelles de l'application (module 6, " + series.source() + ", clôtures seulement)",
                series.symbol(), null, null, d.length == 0 ? null : d[0], d.length == 0 ? null : d[d.length - 1],
                d.length, APP_DATA_NOTE);
        return new FilterData(series, null, null, null, series.symbol(), info);
    }

    // ===================== AiBacktestFilter =====================

    @Override
    public Filtered backtest(String symbol, StrategyType type, StrategyParams params, BacktestSettings settings,
                             LocalDate from, LocalDate to, LocalDate split, Supplier<PriceSeries> appPrices) {
        ModelContext model = modelContext();                 // 503 avant tout calcul si le service est arrete
        FilterData data = liveData(symbol).orElseGet(() -> appData(appPrices.get()));
        Outcome outcome = simulate(data, model, type, params, settings, from, to, split, client, false);
        return new Filtered(data.series(), outcome.result());
    }

    @Override
    public PriceSeries researchPrices(String symbol) {
        return liveData(symbol).map(FilterData::series).orElse(null);
    }

    /** Backtest filtre sur un instantane fige, avec les reglages d'etiquetage de la recherche. */
    public SnapshotBacktest snapshotBacktest(Long snapshotId, ResearchBacktestService.Request request) {
        if (request == null || request.type() == null) {
            throw new IllegalArgumentException("type : la stratégie est obligatoire (SMA_CROSS, EMA_CROSS, RSI, MACD, "
                    + "BOLLINGER ou BUY_AND_HOLD).");
        }
        ModelContext model = modelContext();
        FilterData data = snapshotData(snapshotId, request.symbol());
        StrategyParams params = StrategyRules.normalize(request.type(), request.params());
        Outcome o = simulate(data, model, request.type(), params, ResearchBacktestService.RESEARCH_SETTINGS,
                request.from(), request.to(), null, client, false);
        BacktestResult r = o.result();
        LocalDate[] dates = r.curves().dates();
        return new SnapshotBacktest(data.info().snapshotName(), data.info().snapshotSha256(), data.instrument(),
                request.type(), params, ResearchBacktestService.RESEARCH_SETTINGS, dates[0], dates[dates.length - 1],
                dates.length, r.periodsPerYear(), r.metrics(), r.trades(), r.aiFilter());
    }

    /** Backtest filtre sur un instantane (sans les courbes). */
    public record SnapshotBacktest(String snapshotName, String snapshotSha256, String symbol, StrategyType type,
                                   StrategyParams params, BacktestSettings settings, LocalDate from, LocalDate to,
                                   int bars, Integer periodsPerYear,
                                   Metrics metrics,
                                   List<Trade> trades, AiFilterReport aiFilter) {
    }

    // ===================== Simulation =====================

    /**
     * Verdict sur une entree examinee.
     *
     * @param features variables envoyees au service (null hors du domaine faute de donnees)
     */
    record Verdict(Decision decision, Double probability, String reason, List<Contribution> contributions,
                   Map<String, Double> features, boolean explainMatches) {

        boolean passes() {
            return decision != Decision.IGNORER;
        }
    }

    /**
     * @param unfiltered simulation sans filtre (toutes ses entrees, acceptees)
     * @param filtered   simulation avec filtre (entrees examinees de la periode entiere)
     * @param verdicts   verdict de chaque jour de signal examine (indice dans la serie du moteur)
     */
    record Outcome(BacktestResult result, Simulation unfiltered, Simulation filtered, Map<Integer, Verdict> verdicts,
                   long serviceMs, int serviceCalls) {
    }

    /**
     * Backtest filtre complet (sans base) : moteur sans filtre, variables, service IA, moteur avec filtre, bloc du
     * filtre.
     *
     * @param oneAtATime vrai : un appel au service par entree, au moment ou le moteur la consulte (preuve que les
     *                   appels groupes donnent le meme resultat) ; faux : appels groupes, avant le moteur filtre
     */
    static Outcome simulate(FilterData data, ModelContext model, StrategyType type, StrategyParams params,
                            BacktestSettings settings, LocalDate from, LocalDate to, LocalDate split,
                            IaServiceClient client, boolean oneAtATime) {
        PriceSeries series = data.series();
        LocalDate[] dates = series.dates();

        // 1. moteur sans filtre : ses entrees sont celles que le filtre examinera
        TreeSet<Integer> wanted = new TreeSet<>();
        Simulation unfiltered = BacktestService.simulateWithFilter(series, type, params, settings, from, to, split,
                (signal, entry) -> {
                    wanted.add(signal);
                    return true;
                });

        // 2. variables et domaine de chaque jour de signal
        Map<Integer, Verdict> verdicts = new HashMap<>();
        Map<Integer, Map<String, Double>> toAsk = new LinkedHashMap<>();
        for (int signal : wanted) {
            Prepared p = prepare(data, model, type, dates[signal]);
            if (p.reason() != null) {
                verdicts.put(signal, new Verdict(Decision.HORS_DOMAINE, null, p.reason(), null, p.features(), true));
            } else {
                toAsk.put(signal, p.features());
            }
        }

        // 3. service IA : appels groupes, ou un par entree pendant le moteur filtre
        Calls calls = new Calls();
        if (!oneAtATime) {
            verdicts.putAll(ask(client, model, toAsk, dates, calls));
        }

        // 4. moteur avec filtre
        Simulation filtered = BacktestService.simulateWithFilter(series, type, params, settings, from, to, split,
                (signal, entry) -> {
                    Verdict v = verdicts.get(signal);
                    if (v == null && oneAtATime && toAsk.containsKey(signal)) {
                        v = ask(client, model, Map.of(signal, toAsk.get(signal)), dates, calls).get(signal);
                        verdicts.put(signal, v);
                    }
                    if (v == null) {
                        throw new IllegalStateException("Entrée imprévue examinée le " + dates[signal]
                                + " : le moteur filtré ne suit pas les entrées du moteur sans filtre.");
                    }
                    return v.passes();
                });

        AiFilterReport report = report(data, model, type, params, settings, unfiltered, filtered, verdicts,
                calls.ms());
        BacktestResult f = filtered.result();
        BacktestResult result = new BacktestResult(f.metrics(), f.train(), f.test(), f.curves(), f.trades(),
                f.periodsPerYear(), report);
        return new Outcome(result, unfiltered, filtered, verdicts, calls.ms(), calls.count);
    }

    /** Variables d'un jour de signal et raison d'etre hors du domaine (null s'il est dans le domaine). */
    record Prepared(Map<String, Double> features, String reason) {
    }

    static Prepared prepare(FilterData data, ModelContext model, StrategyType type, LocalDate signalDate) {
        if (data.features() == null) {
            String reason = type == StrategyType.BUY_AND_HOLD ? "stratégie BUY_AND_HOLD jamais vue à l'entraînement"
                    : "pas de barres de recherche pour cet actif : ouverture, plus haut et plus bas manquants";
            return new Prepared(null, reason);
        }
        int j = Arrays.binarySearch(data.featureDates(), signalDate);
        if (j < 0) {
            return new Prepared(null, "jour du signal absent des barres de recherche");
        }
        Map<String, Double> features = ResearchDatasetService.modelFeatures(
                ResearchDatasetService.numericFeaturesAt(data.features(), j), data.category(), type);
        return new Prepared(features, outOfDomainReason(features, model));
    }

    /** Raison d'etre hors du domaine du modele, ou null. */
    static String outOfDomainReason(Map<String, Double> features, ModelContext model) {
        List<String> reasons = new ArrayList<>();
        for (String v : model.outOfDomainWhenOne()) {
            if (Double.valueOf(1.0).equals(features.get(v))) {
                reasons.add(v.startsWith("strat_") ? "stratégie " + v.substring(6).toUpperCase(Locale.ROOT)
                        + " jamais vue à l'entraînement"
                        : v.startsWith("cat_") ? "catégorie " + v.substring(4).toUpperCase(Locale.ROOT)
                        + " jamais vue à l'entraînement" : v + " = 1 jamais vu à l'entraînement");
            }
        }
        List<String> missing = new ArrayList<>();
        features.forEach((name, value) -> {
            if (value == null && !model.nullable().contains(name)) {
                missing.add(name);
            }
        });
        if (!missing.isEmpty()) {
            reasons.add("variable(s) non calculable(s) qui ne peuvent pas être vides : " + String.join(", ", missing));
        }
        return reasons.isEmpty() ? null : String.join(" ; ", reasons);
    }

    /** Compteur des appels au service. */
    static final class Calls {
        private long nanos;
        private int count;

        long ms() {
            return nanos / 1_000_000;
        }

        int count() {
            return count;
        }
    }

    /** /predict puis /explain par lots ; verdict de chaque jour de signal. */
    static Map<Integer, Verdict> ask(IaServiceClient client, ModelContext model,
                                     Map<Integer, Map<String, Double>> signals, LocalDate[] dates, Calls calls) {
        Map<Integer, Verdict> out = new HashMap<>();
        List<Integer> keys = new ArrayList<>(signals.keySet());
        int batch = Math.min(BATCH, Math.max(1, model.maxSignals()));
        for (int k = 0; k < keys.size(); k += batch) {
            List<Integer> chunk = keys.subList(k, Math.min(keys.size(), k + batch));
            List<IaApi.Signal> sent = new ArrayList<>(chunk.size());
            for (int signal : chunk) {
                sent.add(new IaApi.Signal(id(signal, dates), signals.get(signal)));
            }
            long started = System.nanoTime();
            IaApi.PredictResponse predicted = client.predict(sent);
            IaApi.ExplainResponse explained = client.explain(sent);
            calls.nanos += System.nanoTime() - started;
            calls.count += 2;
            Map<String, IaApi.Prediction> byId = new HashMap<>();
            predicted.results().forEach(p -> byId.put(p.id(), p));
            Map<String, IaApi.Explanation> explanations = new HashMap<>();
            explained.results().forEach(e -> explanations.put(e.id(), e));
            for (int signal : chunk) {
                String id = id(signal, dates);
                IaApi.Prediction p = byId.get(id);
                if (p == null) {
                    throw new IaServiceUnavailableException("Le service IA n'a pas renvoyé de prédiction pour le "
                            + "signal du " + id + ".");
                }
                IaApi.Explanation e = explanations.get(id);
                boolean matches = e != null
                        && Double.doubleToLongBits(e.probability()) == Double.doubleToLongBits(p.probability());
                out.put(signal, new Verdict(p.accepted() ? Decision.ACCEPTER : Decision.IGNORER, p.probability(),
                        null, top(e), signals.get(signal), matches));
            }
        }
        return out;
    }

    private static String id(int signal, LocalDate[] dates) {
        return dates[signal].toString();
    }

    /**
     * Les 3 plus fortes contributions au log-odds, en valeur absolue (indicatrice « valeur absente » comprise).
     *
     * <p>Les indicatrices d'une meme famille sont regroupees avant le classement : « stratégie MACD » = somme exacte
     * des contributions des 6 indicatrices {@code strat_*}, « catégorie STOCK » = somme des 3 {@code cat_*}. Sinon le
     * classement montrerait par exemple {@code strat_bollinger = 0} pour un trade MACD : vrai dans le modele (valeur
     * mise a l'echelle non nulle), mais illisible, et identique pour tous les signaux de la strategie.
     */
    static List<Contribution> top(IaApi.Explanation e) {
        if (e == null || e.contributions() == null) {
            return null;
        }
        List<Contribution> grouped = new ArrayList<>();
        Map<String, double[]> families = new LinkedHashMap<>();
        Map<String, String> active = new HashMap<>();
        for (IaApi.Contribution c : e.contributions()) {
            String family = c.variable().startsWith("strat_") ? "stratégie"
                    : c.variable().startsWith("cat_") ? "catégorie" : null;
            if (family == null) {
                grouped.add(new Contribution(c.variable(), c.value(), c.imputed(), c.totalContribution()));
                continue;
            }
            families.computeIfAbsent(family, k -> new double[1])[0] += c.totalContribution();
            if (Double.valueOf(1.0).equals(c.value())) {
                active.put(family, c.variable().substring(c.variable().indexOf('_') + 1).toUpperCase(Locale.ROOT));
            }
        }
        families.forEach((family, sum) -> grouped.add(new Contribution(
                family + (active.containsKey(family) ? " " + active.get(family) : ""), null, false, sum[0])));
        return grouped.stream()
                .sorted(Comparator.comparingDouble((Contribution c) -> -Math.abs(c.contribution()))
                        .thenComparing(Contribution::variable))
                .limit(TOP_CONTRIBUTIONS)
                .toList();
    }

    // ===================== Bloc du filtre =====================

    static AiFilterReport report(FilterData data, ModelContext model, StrategyType type, StrategyParams params,
                                 BacktestSettings settings, Simulation unfiltered, Simulation filtered,
                                 Map<Integer, Verdict> verdicts, long serviceMs) {
        LocalDate[] dates = data.series().dates();
        boolean pilot = model.trainingInstruments().contains(data.instrument());
        List<ExaminedSignal> signals = new ArrayList<>();
        int accepted = 0;
        int ignored = 0;
        int outOfDomain = 0;
        int inTraining = 0;
        Set<String> reasons = new LinkedHashSet<>();
        boolean explainMismatch = false;
        for (Examined e : filtered.examined()) {
            Verdict v = verdicts.get(e.signalIndex());
            Trade t = e.trade();
            switch (v.decision()) {
                case ACCEPTER -> accepted++;
                case IGNORER -> ignored++;
                case HORS_DOMAINE -> {
                    outOfDomain++;
                    reasons.add(v.reason());
                }
            }
            if (!v.explainMatches()) {
                explainMismatch = true;
            }
            boolean training = v.decision() != Decision.HORS_DOMAINE && pilot && model.frontier() != null
                    && t.exitDate().isBefore(model.frontier());
            if (training) {
                inTraining++;
            }
            AiFilterReport.Outcome outcome = e.accepted() ? null
                    : t.returnRate() > 0 ? AiFilterReport.Outcome.GAIN_MANQUE
                    : t.returnRate() < 0 ? AiFilterReport.Outcome.PERTE_EVITEE : AiFilterReport.Outcome.RESULTAT_NUL;
            signals.add(new ExaminedSignal(dates[e.signalIndex()], dates[e.entryIndex()], v.decision(),
                    v.probability(), v.reason(), v.contributions(), t.exitDate(), t.reason(),
                    t.rounded().returnRate(), outcome, training ? Boolean.TRUE : null));
        }

        AiFilterReport.TrainingConditions conditions = trainingConditions(type, params, settings);
        List<String> warnings = new ArrayList<>(model.warnings());
        if (data.info().kind() == AiFilterReport.DataKind.APP_DATA) {
            warnings.add("Pas de barres de recherche pour " + data.instrument() + " : backtest sur les données "
                    + "habituelles (clôtures seulement), filtre sans effet.");
        }
        if (!conditions.sameAsTraining()) {
            warnings.add(conditions.message());
        }
        if (outOfDomain > 0) {
            warnings.add(outOfDomain + " entrée(s) hors du domaine du modèle, passée(s) sans filtre : "
                    + String.join(" ; ", reasons) + ".");
        }
        if (inTraining > 0) {
            warnings.add(inTraining + " entrée(s) examinée(s) portent sur des trades de la période d'apprentissage du "
                    + "modèle (" + data.instrument() + " est un instrument d'entraînement, trades fermés avant le "
                    + model.frontier() + ") : résultat optimiste pour ces entrées.");
        }
        if (explainMismatch) {
            warnings.add("Pour au moins une entrée, la probabilité de /explain diffère de celle de /predict : la "
                    + "décision suit /predict.");
        }
        int examined = filtered.examined().size();
        return new AiFilterReport(AiFilterReport.EXPLORATORY_WARNING, RULE, model.block(), data.info(), conditions,
                unfiltered.result().metrics(), unfiltered.result().train(), unfiltered.result().test(),
                new ComparisonCurve(unfiltered.result().curves().equity(), unfiltered.result().curves().drawdown()),
                new AiFilterReport.Counts(examined, accepted, ignored, outOfDomain, inTraining), signals, warnings,
                serviceMs);
    }

    /**
     * Reglages du backtest face a ceux de l'entrainement, lus dans le code qui a construit le jeu de donnees : reglages
     * d'etiquetage ({@link ResearchBacktestService#RESEARCH_SETTINGS}) et parametres par defaut des strategies
     * ({@link StrategyRules#normalize} sans parametre). Seul ce qui change les trades ou leur etiquette compte (stop-loss,
     * take-profit, parametres, frais, glissement) ; le capital, la part engagee et le taux sans risque non.
     */
    static AiFilterReport.TrainingConditions trainingConditions(StrategyType type, StrategyParams params,
                                                                BacktestSettings settings) {
        BacktestSettings training = ResearchBacktestService.RESEARCH_SETTINGS;
        StrategyParams defaults = StrategyRules.normalize(type, null);
        List<String> differences = new ArrayList<>();
        if (!Objects.equals(settings.stopLoss(), training.stopLoss())) {
            differences.add("stop-loss " + percent(settings.stopLoss()) + insteadOf(training.stopLoss()));
        }
        if (!Objects.equals(settings.takeProfit(), training.takeProfit())) {
            differences.add("take-profit " + percent(settings.takeProfit()) + insteadOf(training.takeProfit()));
        }
        List<String> paramDifferences = paramDifferences(params, defaults);
        if (!paramDifferences.isEmpty()) {
            differences.add("paramètres de la stratégie : " + String.join(", ", paramDifferences));
        }
        if (Double.compare(settings.feeRate(), training.feeRate()) != 0) {
            differences.add("frais " + percent(settings.feeRate()) + insteadOf(training.feeRate()));
        }
        if (Double.compare(settings.slippage(), training.slippage()) != 0) {
            differences.add("glissement " + percent(settings.slippage()) + insteadOf(training.slippage()));
        }
        boolean same = differences.isEmpty();
        String message = same ? "Réglages identiques à ceux de l'entraînement (stop-loss, take-profit, paramètres de "
                + "la stratégie, frais, glissement)."
                : "Réglages différents de ceux de l'entraînement : le filtre est appliqué hors de ses conditions "
                + "d'apprentissage. Différences : " + String.join(" ; ", differences) + ".";
        return new AiFilterReport.TrainingConditions(same, differences, training, message);
    }

    /** Parametres differents des parametres par defaut, ex. « fastPeriod 10 au lieu de 20 ». */
    static List<String> paramDifferences(StrategyParams p, StrategyParams d) {
        List<String> out = new ArrayList<>();
        difference(out, "fastPeriod", p.getFastPeriod(), d.getFastPeriod());
        difference(out, "slowPeriod", p.getSlowPeriod(), d.getSlowPeriod());
        difference(out, "signalPeriod", p.getSignalPeriod(), d.getSignalPeriod());
        difference(out, "period", p.getPeriod(), d.getPeriod());
        difference(out, "buyBelow", p.getBuyBelow(), d.getBuyBelow());
        difference(out, "sellAbove", p.getSellAbove(), d.getSellAbove());
        difference(out, "bandK", p.getBandK(), d.getBandK());
        return out;
    }

    private static void difference(List<String> out, String name, Object value, Object trained) {
        if (!Objects.equals(value, trained)) {
            out.add(name + " " + value + " au lieu de " + trained);
        }
    }

    /** « au lieu de 0,10 % » ou « au lieu d'aucun ». */
    private static String insteadOf(Double trained) {
        String value = percent(trained);
        return value.startsWith("a") ? " au lieu d'" + value : " au lieu de " + value;
    }

    private static String percent(Double rate) {
        return rate == null ? "aucun" : String.format(Locale.FRENCH, "%.2f %%", rate * 100);
    }
}
