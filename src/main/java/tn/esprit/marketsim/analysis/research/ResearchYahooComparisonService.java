package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.agent.realdata.MarketSeries;
import tn.esprit.marketsim.agent.realdata.MarketSeriesRepository;
import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.Prices;
import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.backtest.BacktestService;
import tn.esprit.marketsim.analysis.backtest.PerformanceMetrics.Metrics;
import tn.esprit.marketsim.common.NotFoundException;

/**
 * Module 3, donnees de recherche : meme backtest sur deux sources de prix, pour mesurer l'effet de la source.
 * D'un cote les clotures ajustees Tiingo d'un instantane fige, de l'autre les clotures ajustees Yahoo du cache
 * market_series (module 6), lues en LECTURE SEULE par son depot (jamais par {@code MarketDataService.series()},
 * qui retelechargerait et reecrirait le cache).
 *
 * <p>Les deux series sont coupees sur leurs dates communes (meme periode, meme chauffe des indicateurs) et passent
 * par le meme moteur ({@link BacktestService#simulate}) avec les memes reglages
 * ({@link ResearchBacktestService#RESEARCH_SETTINGS}, egaux aux reglages par defaut de l'application). Si la
 * derniere seance du cache Yahoo est le jour de son telechargement, elle est ecartee : elle a pu etre prise pendant
 * la seance (cours provisoire).
 */
@Service
@RequiredArgsConstructor
public class ResearchYahooComparisonService {

    private final SnapshotSeriesLoader loader;
    private final ResearchInstrumentRepository instruments;
    private final MarketSeriesRepository marketSeries;

    /** Demande : symbole de recherche ; type absent = les 6 strategies. */
    public record Request(String symbol, StrategyType type) {
    }

    /** Resume d'un backtest. */
    public record Side(double totalReturn, Double annualizedReturn, double sharpe, double maxDrawdown, int trades,
                       Double winRate, double buyHoldReturn) {

        static Side of(Metrics m) {
            return new Side(m.totalReturn(), m.annualizedReturn(), m.sharpe(), m.maxDrawdown(), m.tradeCount(),
                    m.winRate(), m.buyHoldReturn());
        }
    }

    /**
     * Une strategie sur les deux sources.
     *
     * @param sameTrades    trades identiques des deux cotes (meme date d'entree et meme date de sortie)
     * @param returnGap     rendement total Tiingo - rendement total Yahoo
     */
    public record Row(StrategyType type, Side tiingo, Side yahoo, double returnGap, double sharpeGap, int tradeGap,
                      int sameTrades, int tiingoOnlyTrades, int yahooOnlyTrades) {
    }

    /** Ecarts relatifs entre les clotures ajustees des deux sources sur la periode comparee. */
    public record PriceGaps(int commonDates, Double median, Double max, LocalDate maxDate, int over1Percent) {
    }

    public record Result(Long snapshotId, String snapshotName, String symbol, String appSymbol, String yahooSource,
                         LocalDateTime yahooFetchedAt, LocalDate from, LocalDate to, int tiingoSessions,
                         int yahooSessions, boolean lastYahooDayExcluded, PriceGaps priceGaps, List<Row> rows,
                         List<String> notes) {
    }

    @Transactional(readOnly = true)
    public Result compare(Long snapshotId, Request request) {
        if (request == null || request.symbol() == null || request.symbol().isBlank()) {
            throw new IllegalArgumentException("symbol : l'instrument à comparer est obligatoire (ex. AAPL).");
        }
        SnapshotSeries series = loader.load(snapshotId, request.symbol());
        ResearchInstrument instrument = instruments.findBySymbol(series.symbol()).orElseThrow();
        if (instrument.getAppSymbol() == null) {
            throw new IllegalArgumentException(series.symbol() + " n'est lié à aucun actif de l'application : pas de "
                    + "série Yahoo à comparer.");
        }
        MarketSeries cached = marketSeries.findBySymbol(instrument.getAppSymbol())
                .orElseThrow(() -> new NotFoundException("Aucune série en cache dans market_series pour "
                        + instrument.getAppSymbol() + "."));
        PriceSeries yahoo = Prices.normalized(PriceSeries.decode(cached.getSymbol(), cached.getSource(),
                cached.getData()));
        List<StrategyType> types = request.type() == null ? List.of(StrategyType.values()) : List.of(request.type());
        Comparison c = compare(series.closeSeries(), yahoo,
                cached.getFetchedAt() == null ? null : cached.getFetchedAt().toLocalDate(), types);
        return new Result(series.snapshotId(), series.snapshotName(), series.symbol(), instrument.getAppSymbol(),
                cached.getSource(), cached.getFetchedAt(), c.from(), c.to(), c.tiingoSessions(), c.yahooSessions(),
                c.lastYahooDayExcluded(), c.gaps(), c.rows(), List.of(
                        "Mêmes dates, même chauffe des indicateurs, même moteur, mêmes réglages : seule la source "
                                + "des prix change.",
                        "Clôtures ajustées des deux côtés, arrondies à 6 décimales comme dans l'application.",
                        "Yahoo et Tiingo n'ajustent pas les dividendes exactement de la même façon ; un dividende ou "
                                + "une division postérieurs au téléchargement du cache décalent tout son historique."));
    }

    /** Resultat du calcul (sans les informations de l'instantane). */
    record Comparison(LocalDate from, LocalDate to, int tiingoSessions, int yahooSessions,
                      boolean lastYahooDayExcluded, PriceGaps gaps, List<Row> rows) {
    }

    /**
     * Calcul pur : periode commune, puis les memes backtests sur les deux series.
     *
     * @param yahooFetchedDay jour du telechargement du cache Yahoo, ou null
     */
    static Comparison compare(PriceSeries tiingo, PriceSeries yahoo, LocalDate yahooFetchedDay,
                              List<StrategyType> types) {
        LocalDate[] yd = yahoo.dates();
        LocalDate[] td = tiingo.dates();
        LocalDate yahooLast = yd[yd.length - 1];
        boolean excludeLast = yahooFetchedDay != null && !yahooLast.isBefore(yahooFetchedDay);
        LocalDate yahooEnd = excludeLast ? yd[yd.length - 2] : yahooLast;
        LocalDate from = td[0].isAfter(yd[0]) ? td[0] : yd[0];
        LocalDate to = td[td.length - 1].isBefore(yahooEnd) ? td[td.length - 1] : yahooEnd;
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("Aucune période commune entre les deux sources.");
        }
        PriceSeries t = window(tiingo, from, to);
        PriceSeries y = window(yahoo, from, to);

        List<Row> rows = new ArrayList<>();
        for (StrategyType type : types) {
            BacktestResult a = run(t, type);
            BacktestResult b = run(y, type);
            Set<String> ta = keys(a.trades());
            Set<String> tb = keys(b.trades());
            Set<String> both = new HashSet<>(ta);
            both.retainAll(tb);
            Side sa = Side.of(a.metrics());
            Side sb = Side.of(b.metrics());
            rows.add(new Row(type, sa, sb, sa.totalReturn() - sb.totalReturn(), sa.sharpe() - sb.sharpe(),
                    sa.trades() - sb.trades(), both.size(), ta.size() - both.size(), tb.size() - both.size()));
        }
        return new Comparison(from, to, t.size(), y.size(), excludeLast, gaps(t, y), rows);
    }

    private static BacktestResult run(PriceSeries series, StrategyType type) {
        return BacktestService.simulate(series, type, StrategyRules.normalize(type, null),
                ResearchBacktestService.RESEARCH_SETTINGS, null, null, null);
    }

    /** Seances de la serie entre deux dates incluses. */
    static PriceSeries window(PriceSeries s, LocalDate from, LocalDate to) {
        List<LocalDate> dates = new ArrayList<>();
        List<Double> closes = new ArrayList<>();
        for (int i = 0; i < s.dates().length; i++) {
            if (!s.dates()[i].isBefore(from) && !s.dates()[i].isAfter(to)) {
                dates.add(s.dates()[i]);
                closes.add(s.closes()[i]);
            }
        }
        return Prices.normalized(PriceSeries.of(s.symbol(), s.source(), dates, closes));
    }

    private static Set<String> keys(List<Trade> trades) {
        Set<String> out = new HashSet<>();
        trades.forEach(tr -> out.add(tr.entryDate() + "/" + tr.exitDate()));
        return out;
    }

    /** Ecart relatif |tiingo - yahoo| / yahoo des clotures sur les dates communes. */
    static PriceGaps gaps(PriceSeries tiingo, PriceSeries yahoo) {
        Map<LocalDate, Double> t = new HashMap<>();
        for (int i = 0; i < tiingo.dates().length; i++) {
            t.put(tiingo.dates()[i], tiingo.closes()[i]);
        }
        List<Double> values = new ArrayList<>();
        Double max = null;
        LocalDate maxDate = null;
        int over = 0;
        for (int i = 0; i < yahoo.dates().length; i++) {
            Double a = t.get(yahoo.dates()[i]);
            if (a == null) {
                continue;
            }
            double gap = Math.abs(a - yahoo.closes()[i]) / yahoo.closes()[i];
            values.add(gap);
            over += gap > 0.01 ? 1 : 0;
            if (max == null || gap > max) {
                max = gap;
                maxDate = yahoo.dates()[i];
            }
        }
        double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        Double median = sorted.length == 0 ? null : sorted.length % 2 == 1 ? sorted[sorted.length / 2]
                : (sorted[sorted.length / 2 - 1] + sorted[sorted.length / 2]) / 2;
        return new PriceGaps(values.size(), median, max, maxDate, over);
    }
}
