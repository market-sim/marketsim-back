package tn.esprit.marketsim.analysis.research.ai;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;

import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport;
import tn.esprit.marketsim.analysis.research.ProviderRoute;
import tn.esprit.marketsim.analysis.research.ResearchCategory;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService;
import tn.esprit.marketsim.analysis.research.SnapshotSeries;
import tools.jackson.databind.json.JsonMapper;

/**
 * Faux service IA pour les tests (aucun service Python lance) : la probabilite de chaque signal est une fonction de
 * ses variables, comme pour le vrai modele (sans etat, sans dependance a l'ordre ni au lot). Il note les appels.
 */
class FakeIaClient extends IaServiceClient {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final double THRESHOLD = 0.40893516099390276;
    static final Set<String> NULLABLE = Set.of("macd_hist_rel", "dist_sma_50", "dist_sma_200", "vol_20", "vol_60",
            "ret_20", "ret_60", "drawdown_252");
    static final Set<String> OUT_OF_DOMAIN = Set.of("cat_crypto", "strat_buy_and_hold");
    static final String CARD = "carte-v1";

    private final IaApi.ModelInfo info;
    private final ToDoubleFunction<Map<String, Double>> probability;
    RuntimeException failure;                    // levee par /predict et /explain si non nulle
    RuntimeException modelFailure;               // levee par /model si non nulle
    int predictCalls;
    int explainCalls;
    final List<IaApi.Signal> sent = new ArrayList<>();

    FakeIaClient(IaApi.ModelInfo info, ToDoubleFunction<Map<String, Double>> probability) {
        super(JSON, "http://127.0.0.1:1", 100, 100);
        this.info = info;
        this.probability = probability;
    }

    FakeIaClient(ToDoubleFunction<Map<String, Double>> probability) {
        this(modelInfo(5000, List.of("AAPL", "SPY"), "2021-01-01"), probability);
    }

    static IaApi.Status status() {
        return new IaApi.Status("EXPLORATORY", "exploratoire, non validé par un test propre", "…", null);
    }

    static IaApi.Version version() {
        return new IaApi.Version("test-etendu-v1-lr_C1.0_v1", "lr_C1.0_v1", "m3-features-v1", CARD, "joblib-v1");
    }

    /** Fiche du modele : 24 variables, nullables et hors domaine du vrai service, instruments et frontiere. */
    static IaApi.ModelInfo modelInfo(int maxSignals, List<String> trainingInstruments, String frontier) {
        List<String> columns = ResearchDatasetService.featureColumns();
        List<IaApi.Variable> variables = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            String c = columns.get(i);
            variables.add(new IaApi.Variable(i, c, i < 15 ? "numérique" : "indicatrice 0/1", NULLABLE.contains(c),
                    OUT_OF_DOMAIN.contains(c)));
        }
        String card = "{\"frontier\":\"" + frontier + "\",\"training\":{\"instruments\":"
                + JSON.writeValueAsString(trainingInstruments) + "}}";
        return new IaApi.ModelInfo(status(), version(), Map.of(), THRESHOLD, "ACCEPTER si probabilité ≥ seuil", "…",
                maxSignals, "m3-features-v1", variables, List.copyOf(NULLABLE), null, JSON.readTree(card));
    }

    @Override
    public IaApi.ModelInfo model() {
        if (modelFailure != null) {
            throw modelFailure;
        }
        return info;
    }

    @Override
    public IaApi.PredictResponse predict(List<IaApi.Signal> signals) {
        if (failure != null) {
            throw failure;
        }
        predictCalls++;
        sent.addAll(signals);
        List<IaApi.Prediction> out = new ArrayList<>();
        for (IaApi.Signal s : signals) {
            check(s);
            double p = probability.applyAsDouble(s.features());
            out.add(new IaApi.Prediction(s.id(), p, p >= info.threshold() ? "ACCEPTER" : "IGNORER",
                    p >= info.threshold()));
        }
        return new IaApi.PredictResponse("EXPLORATORY", "…", version(), info.threshold(), out.size(), out);
    }

    /** Contributions inventees mais deterministes : valeur x (position + 1) / 10, 0 pour une valeur absente. */
    @Override
    public IaApi.ExplainResponse explain(List<IaApi.Signal> signals) {
        if (failure != null) {
            throw failure;
        }
        explainCalls++;
        List<IaApi.Explanation> out = new ArrayList<>();
        List<String> columns = ResearchDatasetService.featureColumns();
        for (IaApi.Signal s : signals) {
            List<IaApi.Contribution> contributions = new ArrayList<>();
            for (int i = 0; i < columns.size(); i++) {
                Double v = s.features().get(columns.get(i));
                double c = v == null ? 0 : v * (i + 1) / 10.0;
                contributions.add(new IaApi.Contribution(columns.get(i), v, v == null, v == null ? 0 : v, 0, 0, c,
                        null, c));
            }
            double p = probability.applyAsDouble(s.features());
            out.add(new IaApi.Explanation(s.id(), p, 0, 0, p >= info.threshold() ? "ACCEPTER" : "IGNORER",
                    p >= info.threshold(), contributions));
        }
        return new IaApi.ExplainResponse("EXPLORATORY", "…", version(), info.threshold(), "…", out.size(), out);
    }

    /** Comme le vrai service : jamais de signal hors du domaine ni de variable absente non remplacable. */
    private static void check(IaApi.Signal s) {
        if (!ResearchDatasetService.featureColumns().equals(List.copyOf(s.features().keySet()))) {
            throw new IaServiceRejectedException("variables manquantes ou dans le désordre");
        }
        s.features().forEach((k, v) -> {
            if (v == null && !NULLABLE.contains(k)) {
                throw new IaServiceRejectedException(k + " : valeur absente");
            }
            if (OUT_OF_DOMAIN.contains(k) && Double.valueOf(1.0).equals(v)) {
                throw new IaServiceRejectedException(k + " : hors du domaine du modèle");
            }
        });
    }

    // ===================== Donnees synthetiques =====================

    /** Barres OHLC ajustees ondulees, une par jour ouvre a partir du 2019-01-01. */
    static SnapshotSeries bars(String symbol, int n) {
        LocalDate[] dates = new LocalDate[n];
        double[] open = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] close = new double[n];
        double[] volume = new double[n];
        LocalDate d = LocalDate.of(2019, 1, 1);
        for (int i = 0; i < n; i++) {
            while (d.getDayOfWeek().getValue() > 5) {
                d = d.plusDays(1);
            }
            dates[i] = d;
            close[i] = 100 + 0.05 * i + 7 * Math.sin(i / 6.0) + 2.5 * Math.sin(i / 1.9);
            open[i] = i == 0 ? close[i] : close[i - 1] * (1 + 0.002 * Math.sin(i));
            high[i] = Math.max(open[i], close[i]) * 1.006;
            low[i] = Math.min(open[i], close[i]) * 0.994;
            volume[i] = 1e6;
            d = d.plusDays(1);
        }
        return new SnapshotSeries(null, null, null, symbol, ProviderRoute.EQUITY, dates, open, high, low, close,
                volume);
    }

    static AiBacktestFilterService.FilterData data(SnapshotSeries s, ResearchCategory category) {
        PriceSeries engine = AiBacktestFilterService.engineSeries(s, s.symbol(), "TIINGO");
        AiFilterReport.DataSource info = new AiFilterReport.DataSource(AiFilterReport.DataKind.RESEARCH_LIVE,
                "barres de recherche Tiingo, en direct (dernière barre le " + s.dates()[s.size() - 1] + ")",
                s.symbol(), null, null, s.dates()[0], s.dates()[s.size() - 1], s.size(),
                AiBacktestFilterService.YAHOO_NOTE);
        return AiBacktestFilterService.researchData(s, engine, category, info);
    }

    /** Variables envoyees, par jour de signal (id). */
    Map<String, Map<String, Double>> sentById() {
        Map<String, Map<String, Double>> out = new LinkedHashMap<>();
        sent.forEach(s -> out.put(s.id(), s.features()));
        return out;
    }
}
