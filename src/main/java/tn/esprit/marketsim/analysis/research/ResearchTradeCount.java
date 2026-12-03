package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.ExitReason;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;

/**
 * Module 3, donnees de recherche : comptage des trades (exemples etiquetes) des strategies a regles sur un
 * instantane, pour decider si l'on peut entrainer un modele (fonctions pures).
 *
 * <ul>
 *   <li>Un exemple = un trade ferme par la strategie (signal de vente). Les trades fermes de force le dernier jour
 *       ({@link ExitReason#END_OF_PERIOD}) sont exclus : leur resultat n'est pas celui de la strategie.</li>
 *   <li>Etiquette : gagnant si le resultat net (frais deduits) est strictement positif.</li>
 *   <li>Bloc d'un trade : celui de sa date d'entree (date de la decision). Entrainement jusqu'au
 *       {@value #TRAIN_END_TEXT}, validation 2018-2020, test a partir de 2021 (decoupage provisoire du CLAUDE.md).
 *       Un trade qui se termine dans le bloc suivant est compte a part ({@code crossingNextBlock}) : son etiquette
 *       n'est connue qu'apres la fin de son bloc, il faudra l'ecarter (purge) ou le traiter a la frontiere.</li>
 *   <li>{@value #UNSEEN_SYMBOL} est compte a part : exclu de l'entrainement et de la validation, il sert seulement au
 *       test « actif jamais vu ». Il n'entre ni dans les blocs, ni dans les durees, ni dans les criteres.</li>
 *   <li>Durees en seances ({@link Trade#bars()}) : maximum, 95e et 99e centiles (rang le plus proche), sur les trades
 *       termines avant {@value #DURATION_BEFORE_TEXT}.</li>
 * </ul>
 */
public final class ResearchTradeCount {

    static final String TRAIN_END_TEXT = "2017-12-31";
    static final String DURATION_BEFORE_TEXT = "2021-01-01";
    public static final LocalDate VALIDATION_START = LocalDate.of(2018, 1, 1);
    public static final LocalDate TEST_START = LocalDate.of(2021, 1, 1);
    public static final String UNSEEN_SYMBOL = "BTC/USD";

    public static final int MIN_TRAIN_EXAMPLES = 1000;
    public static final double MIN_MINORITY_SHARE = 0.25;
    public static final int MIN_TEST_EXAMPLES = 150;

    private ResearchTradeCount() {
    }

    public enum Block { TRAIN, VALIDATION, TEST }

    /**
     * Un trade etiquete.
     *
     * @param endOfPeriod     ferme de force le dernier jour (exclu des comptes)
     * @param crossingNextBlock se termine dans un bloc posterieur a celui de son entree
     */
    public record LabeledTrade(String symbol, StrategyType strategy, LocalDate entryDate, LocalDate exitDate,
                               double entryPrice, double exitPrice, int bars, int holdingDays, double pnl,
                               double returnRate, boolean winner, boolean endOfPeriod, Block block,
                               boolean crossingNextBlock) {

        public boolean unseenAsset() {
            return UNSEEN_SYMBOL.equals(symbol);
        }
    }

    /** Exemples d'un bloc (trades fermes par la strategie). */
    public record BlockCount(Block block, int examples, int winners, int losers, Double minorityShare,
                             int crossingNextBlock) {
    }

    /** Trades d'un instrument et d'une strategie. */
    public record PairCount(String symbol, StrategyType strategy, int examples, int winners, int endOfPeriodExcluded) {
    }

    /** Trades d'un instrument et d'une strategie une annee (annee d'entree). */
    public record YearCount(String symbol, StrategyType strategy, int year, int examples, int winners) {
    }

    /** Durees des trades en seances. */
    public record Durations(int trades, Integer max, Integer p95, Integer p99) {
    }

    /** Un critere pour continuer. */
    public record Criterion(String name, String threshold, String value, boolean met) {
    }

    /** Resultat du comptage (hors {@value #UNSEEN_SYMBOL} sauf {@code unseenAsset}). */
    public record Counts(int examples, int endOfPeriodExcluded, List<BlockCount> blocks, List<BlockCount> unseenAsset,
                         Durations durations, List<PairCount> pairs, List<YearCount> years,
                         List<Criterion> criteria, boolean criteriaMet) {
    }

    static Block block(LocalDate date) {
        if (date.isBefore(VALIDATION_START)) {
            return Block.TRAIN;
        }
        return date.isBefore(TEST_START) ? Block.VALIDATION : Block.TEST;
    }

    /** Trade du moteur -> exemple etiquete. */
    public static LabeledTrade label(String symbol, StrategyType strategy, Trade t) {
        Block entry = block(t.entryDate());
        return new LabeledTrade(symbol, strategy, t.entryDate(), t.exitDate(), t.entryPrice(), t.exitPrice(), t.bars(),
                t.holdingDays(), t.pnl(), t.returnRate(), t.pnl() > 0, t.reason() == ExitReason.END_OF_PERIOD, entry,
                block(t.exitDate()).ordinal() > entry.ordinal());
    }

    /** Comptage complet. */
    public static Counts count(List<LabeledTrade> all) {
        List<LabeledTrade> closed = all.stream().filter(t -> !t.endOfPeriod()).toList();
        List<LabeledTrade> pool = closed.stream().filter(t -> !t.unseenAsset()).toList();
        List<LabeledTrade> unseen = closed.stream().filter(LabeledTrade::unseenAsset).toList();

        List<BlockCount> blocks = blocks(pool);
        List<BlockCount> unseenBlocks = blocks(unseen);

        List<Integer> durations = pool.stream().filter(t -> t.exitDate().isBefore(TEST_START))
                .map(LabeledTrade::bars).sorted().toList();
        Durations d = new Durations(durations.size(),
                durations.isEmpty() ? null : durations.get(durations.size() - 1),
                percentile(durations, 95), percentile(durations, 99));

        // par instrument et strategie, puis par annee d'entree
        Map<String, int[]> pairs = new TreeMap<>();
        Map<String, int[]> years = new TreeMap<>();
        for (LabeledTrade t : all) {
            String pairKey = t.symbol() + '\u0000' + t.strategy().name();
            int[] p = pairs.computeIfAbsent(pairKey, k -> new int[3]);
            if (t.endOfPeriod()) {
                p[2]++;
                continue;
            }
            p[0]++;
            p[1] += t.winner() ? 1 : 0;
            int[] y = years.computeIfAbsent(pairKey + '\u0000' + t.entryDate().getYear(), k -> new int[2]);
            y[0]++;
            y[1] += t.winner() ? 1 : 0;
        }
        List<PairCount> pairCounts = new ArrayList<>();
        pairs.forEach((k, v) -> {
            String[] parts = k.split("\u0000");
            pairCounts.add(new PairCount(parts[0], StrategyType.valueOf(parts[1]), v[0], v[1], v[2]));
        });
        List<YearCount> yearCounts = new ArrayList<>();
        years.forEach((k, v) -> {
            String[] parts = k.split("\u0000");
            yearCounts.add(new YearCount(parts[0], StrategyType.valueOf(parts[1]), Integer.parseInt(parts[2]), v[0],
                    v[1]));
        });

        BlockCount train = blocks.get(Block.TRAIN.ordinal());
        BlockCount test = blocks.get(Block.TEST.ordinal());
        List<Criterion> criteria = List.of(
                new Criterion("Exemples d'entraînement", "≥ " + MIN_TRAIN_EXAMPLES, String.valueOf(train.examples()),
                        train.examples() >= MIN_TRAIN_EXAMPLES),
                new Criterion("Classe minoritaire (entraînement)", "≥ 25 %", percent(train.minorityShare()),
                        train.minorityShare() != null && train.minorityShare() >= MIN_MINORITY_SHARE),
                new Criterion("Exemples de test", "≥ " + MIN_TEST_EXAMPLES, String.valueOf(test.examples()),
                        test.examples() >= MIN_TEST_EXAMPLES));
        int excluded = (int) all.stream().filter(LabeledTrade::endOfPeriod).count();
        return new Counts(pool.size(), excluded, blocks, unseenBlocks, d, pairCounts, yearCounts, criteria,
                criteria.stream().allMatch(Criterion::met));
    }

    private static List<BlockCount> blocks(List<LabeledTrade> trades) {
        List<BlockCount> out = new ArrayList<>();
        for (Block b : Block.values()) {
            List<LabeledTrade> in = trades.stream().filter(t -> t.block() == b).toList();
            int winners = (int) in.stream().filter(LabeledTrade::winner).count();
            int losers = in.size() - winners;
            Double minority = in.isEmpty() ? null : Math.min(winners, losers) / (double) in.size();
            out.add(new BlockCount(b, in.size(), winners, losers, minority,
                    (int) in.stream().filter(LabeledTrade::crossingNextBlock).count()));
        }
        return out;
    }

    /** Centile au rang le plus proche : valeur de rang ceil(p/100 x n) dans la liste triee ; null si vide. */
    static Integer percentile(List<Integer> sorted, int p) {
        if (sorted.isEmpty()) {
            return null;
        }
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(1, rank) - 1);
    }

    private static String percent(Double share) {
        return share == null ? "—" : String.format(java.util.Locale.FRENCH, "%.1f %%", share * 100);
    }

    /** Ordre d'affichage des exemples : instrument, strategie, date d'entree. */
    static final Comparator<LabeledTrade> ORDER = Comparator.comparing(LabeledTrade::symbol)
            .thenComparing(LabeledTrade::strategy).thenComparing(LabeledTrade::entryDate);
}
