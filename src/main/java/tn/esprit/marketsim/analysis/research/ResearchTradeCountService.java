package tn.esprit.marketsim.analysis.research;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.backtest.BacktestSettings;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.BlockSplit;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.BlockCount;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.Counts;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.Criterion;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.YearCount;

/**
 * Module 3, donnees de recherche : comptage des trades des 6 strategies (parametres par defaut) sur tous les
 * instruments d'un instantane, avec les reglages d'etiquetage fixes ({@link ResearchBacktestService#RESEARCH_SETTINGS}),
 * puis bloc final de chaque exemple apres purge et marge ({@link ResearchDatasetSplit}) et reference « type de
 * strategie seul » ({@link StrategyTypeBaseline}).
 *
 * <p>Lecture seule ; l'export CSV ecrit dans un dossier HORS du depot ({@code app.analysis.research.export-dir}, par
 * defaut {@code <dossier utilisateur>/marketsim-research}) : les donnees ne sont jamais commitees.
 */
@Service
public class ResearchTradeCountService {

    private final SnapshotSeriesLoader loader;
    private final Path exportDir;

    public ResearchTradeCountService(SnapshotSeriesLoader loader,
                                     @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}")
                                     String exportDir) {
        this.loader = loader;
        this.exportDir = Path.of(exportDir);
    }

    /**
     * Bloc final des exemples.
     *
     * @param marginSessions          marge retenue avant chaque frontiere (seances)
     * @param purged                  exemples retires par la purge exacte
     * @param margin                  exemples retires par la marge
     * @param p95Sessions             95e centile des durees (seances), a titre d'information
     * @param removedWithP95Margin    exemples retires (purge + marge) si la marge valait ce centile
     * @param criteria                criteres recalcules sur les exemples gardes
     */
    public record SplitReport(int marginSessions, List<BlockSplit> blocks, int purged, int margin, int kept,
                              Integer p95Sessions, Integer removedWithP95Margin, Integer marginWithP95,
                              List<Criterion> criteria, boolean criteriaMet) {
    }

    /** Comptage d'un instantane. */
    public record Report(Long snapshotId, String snapshotName, String snapshotSha256, BacktestSettings settings,
                         List<StrategyType> strategies, List<String> symbols, int trades, Counts counts,
                         SplitReport split, StrategyTypeBaseline.Result strategyTypeBaseline, List<String> notes,
                         LocalDateTime computedAt) {
    }

    /** Fichiers ecrits par l'export. */
    public record Export(String directory, List<String> files, int tradeRows, int yearRows) {
    }

    /** Trades etiquetes et series (prix ajustes) de chaque instrument. */
    private record Computation(List<LabeledTrade> trades, Map<String, SnapshotSeries> series) {

        Map<String, LocalDate[]> sessions() {
            Map<String, LocalDate[]> out = new HashMap<>();
            series.forEach((symbol, s) -> out.put(symbol, s.dates()));
            return out;
        }
    }

    /**
     * Exemples deja etiquetes et repartis (purge exacte, marge de {@value ResearchDatasetSplit#MARGIN_SESSIONS}
     * seances), avec les series de l'instantane : la base du jeu de donnees (etape 7), sans autre calcul.
     */
    public record Prepared(ResearchSnapshot snapshot, Map<String, SnapshotSeries> series, List<LabeledTrade> trades,
                           List<Example> examples) {
    }

    /** Memes trades et meme repartition que le comptage. */
    @Transactional(readOnly = true)
    public Prepared prepare(Long snapshotId) {
        Computation c = compute(snapshotId);
        return new Prepared(loader.snapshot(snapshotId), c.series(), c.trades(),
                ResearchDatasetSplit.split(c.trades(), c.sessions(), ResearchDatasetSplit.MARGIN_SESSIONS));
    }

    @Transactional(readOnly = true)
    public Report count(Long snapshotId) {
        Computation c = compute(snapshotId);
        return report(snapshotId, c, ResearchDatasetSplit.split(c.trades(), c.sessions(),
                ResearchDatasetSplit.MARGIN_SESSIONS));
    }

    /** Ecrit les exemples, le comptage par annee et le resume des blocs en CSV hors du depot. */
    @Transactional(readOnly = true)
    public Export export(Long snapshotId) {
        Computation c = compute(snapshotId);
        List<Example> examples = ResearchDatasetSplit.split(c.trades(), c.sessions(),
                ResearchDatasetSplit.MARGIN_SESSIONS);
        Report report = report(snapshotId, c, examples);
        String base = report.snapshotName().replaceAll("[^A-Za-z0-9._-]", "_");
        try {
            Files.createDirectories(exportDir);
            Path tradesFile = exportDir.resolve("research-trades-" + base + ".csv");
            Path yearsFile = exportDir.resolve("research-trade-count-" + base + ".csv");
            Path blocksFile = exportDir.resolve("research-blocks-" + base + ".csv");
            Files.write(tradesFile, tradesCsv(examples), StandardCharsets.UTF_8);
            Files.write(yearsFile, yearsCsv(report.counts().years()), StandardCharsets.UTF_8);
            Files.write(blocksFile, blocksCsv(report), StandardCharsets.UTF_8);
            return new Export(exportDir.toAbsolutePath().toString(),
                    List.of(tradesFile.getFileName().toString(), yearsFile.getFileName().toString(),
                            blocksFile.getFileName().toString()),
                    examples.size(), report.counts().years().size());
        } catch (IOException e) {
            throw new UncheckedIOException("Export impossible dans " + exportDir.toAbsolutePath() + " : "
                    + e.getMessage(), e);
        }
    }

    /** Trades des 6 strategies sur chaque instrument de l'instantane, etiquetes et tries, et seances. */
    private Computation compute(Long snapshotId) {
        ResearchSnapshot snapshot = loader.snapshot(snapshotId);
        List<LabeledTrade> out = new ArrayList<>();
        Map<String, SnapshotSeries> all = new HashMap<>();
        for (String symbol : loader.symbols(snapshot)) {
            SnapshotSeries series = loader.load(snapshot, symbol);
            all.put(series.symbol(), series);
            for (StrategyType type : StrategyType.values()) {
                for (Trade t : ResearchBacktestService.run(series, type, null, null, null).trades()) {
                    out.add(ResearchTradeCount.label(series.symbol(), type, t));
                }
            }
        }
        out.sort(ResearchTradeCount.ORDER);
        return new Computation(out, all);
    }

    private Report report(Long snapshotId, Computation c, List<Example> examples) {
        ResearchSnapshot snapshot = loader.snapshot(snapshotId);
        Counts counts = ResearchTradeCount.count(c.trades());
        List<String> notes = List.of(
                "Un exemple = un trade fermé par la stratégie ; les trades fermés de force le dernier jour sont exclus.",
                "Gagnant = résultat net strictement positif, frais de 0,1 % par ordre déduits.",
                "Bloc = celui de la date d'entrée : entraînement ≤ 2017, validation 2018-2020, test ≥ 2021.",
                ResearchTradeCount.UNSEEN_SYMBOL + " est compté à part (test « actif jamais vu » uniquement).",
                "Durées en séances, sur les trades terminés avant 2021, hors " + ResearchTradeCount.UNSEEN_SYMBOL + ".",
                "Purge exacte : exemple retiré si son trade se termine au début du bloc suivant ou après ; puis marge de "
                        + ResearchDatasetSplit.MARGIN_SESSIONS + " séances avant chaque frontière.",
                "Référence « type de stratégie seul » : probabilité = taux de réussite de la stratégie sur "
                        + "l'entraînement (exemples gardés).");
        return new Report(snapshot.getId(), snapshot.getName(), snapshot.getSha256(),
                ResearchBacktestService.RESEARCH_SETTINGS, List.of(StrategyType.values()), loader.symbols(snapshot),
                c.trades().size(), counts, splitReport(c, examples, counts.durations().p95()),
                StrategyTypeBaseline.evaluate(examples), notes, LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
    }

    private static SplitReport splitReport(Computation c, List<Example> examples, Integer p95) {
        List<BlockSplit> blocks = ResearchDatasetSplit.summarize(examples);
        int purged = blocks.stream().mapToInt(BlockSplit::purged).sum();
        int margin = blocks.stream().mapToInt(BlockSplit::margin).sum();
        int kept = blocks.stream().filter(b -> b.block() != Assignment.UNSEEN_ASSET).mapToInt(BlockSplit::kept).sum();
        Integer removedP95 = p95 == null ? null : ResearchDatasetSplit.removedWith(c.trades(), c.sessions(), p95);
        BlockSplit train = blocks.get(Assignment.TRAIN.ordinal());
        BlockSplit test = blocks.get(Assignment.TEST.ordinal());
        List<Criterion> criteria = List.of(
                new Criterion("Exemples d'entraînement (après purge)", "≥ " + ResearchTradeCount.MIN_TRAIN_EXAMPLES,
                        String.valueOf(train.kept()), train.kept() >= ResearchTradeCount.MIN_TRAIN_EXAMPLES),
                new Criterion("Classe minoritaire (entraînement, après purge)", "≥ 25 %",
                        train.minorityShare() == null ? "—"
                                : String.format(Locale.FRENCH, "%.1f %%", train.minorityShare() * 100),
                        train.minorityShare() != null
                                && train.minorityShare() >= ResearchTradeCount.MIN_MINORITY_SHARE),
                new Criterion("Exemples de test (après purge)", "≥ " + ResearchTradeCount.MIN_TEST_EXAMPLES,
                        String.valueOf(test.kept()), test.kept() >= ResearchTradeCount.MIN_TEST_EXAMPLES));
        return new SplitReport(ResearchDatasetSplit.MARGIN_SESSIONS, blocks, purged, margin, kept, p95, removedP95,
                removedP95 == null ? null : removedP95 - purged, criteria,
                criteria.stream().allMatch(Criterion::met));
    }

    // ----- CSV : separateur virgule, point decimal, dates ISO, UTF-8 (lecture directe en Python) -----

    /** Un exemple par ligne, avec son bloc final et, s'il est retire, la raison (vide si garde). */
    static List<String> tradesCsv(List<Example> examples) {
        List<String> lines = new ArrayList<>(examples.size() + 1);
        lines.add("symbol,strategy,entry_date,exit_date,entry_price,exit_price,bars,holding_days,pnl,return_rate,"
                + "winner,end_of_period,block,crossing_next_block,unseen_asset,assignment,exclusion");
        for (Example e : examples) {
            LabeledTrade t = e.trade();
            lines.add(String.join(",", t.symbol(), t.strategy().name(), t.entryDate().toString(),
                    t.exitDate().toString(), num(t.entryPrice()), num(t.exitPrice()), String.valueOf(t.bars()),
                    String.valueOf(t.holdingDays()), num(t.pnl()), num(t.returnRate()), bit(t.winner()),
                    bit(t.endOfPeriod()), t.block().name(), bit(t.crossingNextBlock()), bit(t.unseenAsset()),
                    e.assignment().name(), e.exclusion() == null ? "" : e.exclusion().name()));
        }
        return lines;
    }

    static List<String> yearsCsv(List<YearCount> years) {
        List<String> lines = new ArrayList<>(years.size() + 1);
        lines.add("symbol,strategy,year,examples,winners");
        for (YearCount y : years) {
            lines.add(String.join(",", y.symbol(), y.strategy().name(), String.valueOf(y.year()),
                    String.valueOf(y.examples()), String.valueOf(y.winners())));
        }
        return lines;
    }

    static List<String> blocksCsv(Report report) {
        List<String> lines = new ArrayList<>();
        lines.add("population,block,examples,winners,losers,minority_share,crossing_next_block,purged,margin,kept");
        for (BlockCount b : report.counts().blocks()) {
            lines.add(blockLine("pool", b, null));
        }
        for (BlockCount b : report.counts().unseenAsset()) {
            lines.add(blockLine(ResearchTradeCount.UNSEEN_SYMBOL, b, null));
        }
        for (BlockSplit s : report.split().blocks()) {
            lines.add(String.join(",", "after_split", s.block().name(), String.valueOf(s.candidates()),
                    String.valueOf(s.winners()), String.valueOf(s.losers()),
                    s.minorityShare() == null ? "" : num(s.minorityShare()), "", String.valueOf(s.purged()),
                    String.valueOf(s.margin()), String.valueOf(s.kept())));
        }
        return lines;
    }

    private static String blockLine(String population, BlockCount b, Integer kept) {
        return String.join(",", population, b.block().name(), String.valueOf(b.examples()),
                String.valueOf(b.winners()), String.valueOf(b.losers()),
                b.minorityShare() == null ? "" : num(b.minorityShare()), String.valueOf(b.crossingNextBlock()),
                "", "", kept == null ? "" : String.valueOf(kept));
    }

    private static String num(double value) {
        return String.format(Locale.ROOT, "%s", value);
    }

    private static String bit(boolean value) {
        return value ? "1" : "0";
    }
}
