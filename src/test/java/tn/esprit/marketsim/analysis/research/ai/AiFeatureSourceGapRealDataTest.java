package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;

import tn.esprit.marketsim.agent.realdata.MarketSeries;
import tn.esprit.marketsim.agent.realdata.MarketSeriesRepository;
import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.research.ResearchDataset;
import tn.esprit.marketsim.analysis.research.ResearchDatasetRepository;
import tn.esprit.marketsim.analysis.research.ResearchFeatures;
import tn.esprit.marketsim.analysis.research.ResearchInstrumentRepository;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotBarRepository;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotRepository;
import tn.esprit.marketsim.analysis.research.SnapshotSeries;
import tn.esprit.marketsim.analysis.research.SnapshotSeriesLoader;
import tools.jackson.databind.JsonNode;

/**
 * Mesure (phase 7), sans conclusion de performance : ecart des variables du modele quand les prix viennent de Yahoo au
 * lieu de Tiingo, sur les donnees REELLES. Les variables sont calculees par la meme fonction
 * ({@link ResearchFeatures#compute}) des deux cotes, sur les dates communes, apres 300 seances de chauffe.
 * <ul>
 *   <li>AAPL (pilote, lie a l'application) : Tiingo = instantane du test de la phase 5 ; Yahoo = cache du module 6
 *       ({@code market_series}, lu par son depot, jamais par {@code MarketDataService.series()}), clotures ajustees
 *       seulement : les 12 variables calculables sur la cloture.</li>
 *   <li>XLK (bloc principal) : Yahoo = fichier telecharge en phase 5 ({@code phase5-yahoo/yahoo-XLK.json}), ouverture,
 *       plus haut et plus bas ajustes par le facteur cloture ajustee / cloture : les 15 variables, dont les 3 qui ont
 *       besoin de l'OHLC.</li>
 * </ul>
 * Ignore avec un message sans les donnees. MySQL demarre, lecture seule.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class AiFeatureSourceGapRealDataTest {

    static final List<String> CLOSE_ONLY = List.of("rsi_14", "macd_hist_rel", "dist_sma_20", "dist_sma_50",
            "dist_sma_200", "vol_20", "vol_60", "ret_5", "ret_20", "ret_60", "drawdown_252", "bollinger_pos");
    static final List<String> NEEDS_OHLC = List.of("atr_14_pct", "close_location", "gap_open");
    static final int WARMUP = 300;

    @Autowired
    private ResearchSnapshotRepository snapshots;
    @Autowired
    private ResearchSnapshotBarRepository snapshotBars;
    @Autowired
    private ResearchInstrumentRepository instruments;
    @Autowired
    private ResearchDatasetRepository datasets;
    @Autowired
    private MarketSeriesRepository marketSeries;

    private static Path exportDir() {
        String env = System.getenv("M3_IA_DATA_DIR");
        return env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"),
                "marketsim-research");
    }

    @Test
    void measureTheFeatureGapBetweenYahooAndTiingo() throws Exception {
        Path exportDir = exportDir();
        Path description = exportDir.resolve(IaService.DEFAULT_TEST_DIRECTORY).resolve("description.json");
        Path yahooFile = exportDir.resolve("phase5-yahoo/yahoo-XLK.json");
        assumeTrue(Files.isRegularFile(description) && Files.isRegularFile(yahooFile), "Données réelles absentes : "
                + "mesure Yahoo / Tiingo ignorée.");
        String sha = FakeIaClient.JSON.readTree(Files.readString(description)).path("inputs").path("dataset")
                .path("sha256").asString("");
        Optional<ResearchDataset> dataset = datasets.findBySha256(sha);
        Optional<MarketSeries> aaplCache = marketSeries.findBySymbol("AAPL");
        assumeTrue(dataset.isPresent() && aaplCache.isPresent(), "Jeu du test ou cache Yahoo d'AAPL absent : mesure "
                + "ignorée.");
        Long snapshotId = dataset.get().getSnapshot().getId();
        SnapshotSeriesLoader loader = new SnapshotSeriesLoader(snapshots, snapshotBars, instruments, FakeIaClient.JSON);

        // ---- AAPL : 12 variables de cloture ----
        SnapshotSeries aapl = loader.load(snapshotId, "AAPL");
        MarketSeries cache = aaplCache.get();
        PriceSeries yahoo = PriceSeries.decode(cache.getSymbol(), cache.getSource(), cache.getData());
        LocalDate[] yd = yahoo.dates();
        int yEnd = yd.length - 1;
        if (cache.getFetchedAt() != null && !yd[yEnd].isBefore(cache.getFetchedAt().toLocalDate())) {
            yEnd--;                                              // seance du jour du cache : cours de seance
        }
        double[] yc = yahoo.closes();
        Map<String, double[]> yahooAapl = ResearchFeatures.compute(yc, yc, yc, yc);
        LocalDate aaplTo = min(aapl.dates()[aapl.size() - 1], yd[yEnd]);
        LocalDate aaplFrom = yd[WARMUP];
        List<FeatureSourceGap.Gap> aaplGaps = FeatureSourceGap.gaps(aapl.dates(), tiingoFeatures(aapl), yd,
                yahooAapl, CLOSE_ONLY, aaplFrom, aaplTo);
        print("AAPL (Tiingo instantané « " + aapl.snapshotName() + " » / Yahoo cache " + cache.getSource()
                + " du " + cache.getFetchedAt() + "), " + aaplFrom + " → " + aaplTo, aaplGaps);

        // ---- XLK : les 15 variables, Yahoo OHLC ajuste ----
        SnapshotSeries xlk = loader.load(snapshotId, "XLK");
        YahooBars y = yahooBars(FakeIaClient.JSON.readTree(Files.readString(yahooFile)));
        Map<String, double[]> yahooXlk = ResearchFeatures.compute(y.open, y.high, y.low, y.close);
        LocalDate xlkFrom = max(xlk.dates()[WARMUP], y.dates[WARMUP]);
        LocalDate xlkTo = min(xlk.dates()[xlk.size() - 1], y.dates[y.dates.length - 1]);
        List<String> all = new ArrayList<>(NEEDS_OHLC);
        all.addAll(CLOSE_ONLY);
        List<FeatureSourceGap.Gap> xlkGaps = FeatureSourceGap.gaps(xlk.dates(), tiingoFeatures(xlk), y.dates,
                yahooXlk, all, xlkFrom, xlkTo);
        print("XLK (Tiingo instantané « " + xlk.snapshotName() + " » / Yahoo phase5-yahoo, OHLC ajusté), " + xlkFrom
                + " → " + xlkTo, xlkGaps);

        // mesure seulement : on verifie qu'elle porte sur assez de seances
        aaplGaps.forEach(g -> assertTrue(g.compared() > 1000, g.variable() + " : " + g.compared()));
        xlkGaps.forEach(g -> assertTrue(g.compared() > 1000, g.variable() + " : " + g.compared()));
        assertEquals(15, xlkGaps.size());
    }

    private static Map<String, double[]> tiingoFeatures(SnapshotSeries s) {
        return ResearchFeatures.compute(s.adjOpen(), s.adjHigh(), s.adjLow(), s.adjClose());
    }

    private record YahooBars(LocalDate[] dates, double[] open, double[] high, double[] low, double[] close) {
    }

    /** Barres du fichier Yahoo (format « chart »), jours incomplets ecartes, OHLC multiplies par adjclose / close. */
    private static YahooBars yahooBars(JsonNode root) {
        JsonNode r = root.path("chart").path("result").get(0);
        ZoneId zone = ZoneId.of(r.path("meta").path("exchangeTimezoneName").asString("America/New_York"));
        JsonNode ts = r.path("timestamp");
        JsonNode q = r.path("indicators").path("quote").get(0);
        JsonNode adj = r.path("indicators").path("adjclose").get(0).path("adjclose");
        List<LocalDate> d = new ArrayList<>();
        List<double[]> bars = new ArrayList<>();
        for (int i = 0; i < ts.size(); i++) {
            JsonNode o = q.path("open").get(i);
            JsonNode h = q.path("high").get(i);
            JsonNode l = q.path("low").get(i);
            JsonNode c = q.path("close").get(i);
            JsonNode a = adj.get(i);
            if (o == null || o.isNull() || h.isNull() || l.isNull() || c.isNull() || a == null || a.isNull()) {
                continue;
            }
            double factor = a.asDouble() / c.asDouble();
            d.add(Instant.ofEpochSecond(ts.get(i).asLong()).atZone(zone).toLocalDate());
            bars.add(new double[] {o.asDouble() * factor, h.asDouble() * factor, l.asDouble() * factor, a.asDouble()});
        }
        int n = d.size();
        double[][] cols = new double[4][n];
        for (int i = 0; i < n; i++) {
            for (int k = 0; k < 4; k++) {
                cols[k][i] = bars.get(i)[k];
            }
        }
        return new YahooBars(d.toArray(LocalDate[]::new), cols[0], cols[1], cols[2], cols[3]);
    }

    private static void print(String title, List<FeatureSourceGap.Gap> gaps) {
        System.out.println("Écart des variables Yahoo / Tiingo — " + title);
        System.out.println("variable;séances;médiane;95e centile;maximum;date du maximum;écart-type Tiingo;"
                + "médiane / écart-type");
        for (FeatureSourceGap.Gap g : gaps) {
            System.out.println(String.format(Locale.ROOT, "%s;%d;%.3g;%.3g;%.3g;%s;%.3g;%.4f", g.variable(),
                    g.compared(), g.median(), g.p95(), g.max(), g.maxDate(), g.tiingoStd(),
                    g.medianOverStd() == null ? Double.NaN : g.medianOverStd()));
        }
    }

    private static LocalDate min(LocalDate a, LocalDate b) {
        return a.isBefore(b) ? a : b;
    }

    private static LocalDate max(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }
}
