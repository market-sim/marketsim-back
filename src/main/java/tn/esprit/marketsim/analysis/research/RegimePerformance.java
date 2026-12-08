package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Function;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;

/**
 * Module 3, donnees de recherche : performance des strategies selon le regime de marche au jour du signal
 * (fonctions pures).
 *
 * <p>Jour du signal : la seance qui precede l'entree (le moteur execute a la cloture J+1 le signal de la cloture J),
 * comme pour le jeu de meta-labeling. Le regime de ce jour vient du filtre avant : il n'utilise que ce jour et les
 * precedents. Un trade dont le jour du signal n'a pas de regime (avant la 21e seance de l'instrument, volatilite sur
 * 20 jours non calculable) est compte a part.
 *
 * <p>Segments : les blocs du jeu de donnees, sauf l'actif jamais vu (BTC/USD), coupe en deux. Son HMM apprend sur
 * 2019-2020 : les trades dont le signal tombe dans cette periode sont mis a part
 * ({@link Segment#UNSEEN_ASSET_HMM_TRAINING}) et ne comptent pas dans les tableaux generaux.
 */
public final class RegimePerformance {

    private RegimePerformance() {
    }

    /** Bloc du trade pour ce tableau : les blocs du jeu, l'actif jamais vu etant coupe a la fin de l'apprentissage. */
    public enum Segment { TRAIN, VALIDATION, TEST, UNSEEN_ASSET_HMM_TRAINING, UNSEEN_ASSET }

    /** Un trade ferme par la strategie, avec le regime de son jour du signal (null = aucun). */
    public record Trade(String symbol, StrategyType strategy, Assignment assignment, Segment segment,
                        LocalDate signalDate, RegimeCode regime, double returnRate, boolean winner) {
    }

    /**
     * Une ligne : strategie et regime (strategie null = toutes, regime null = tous). {@code winRate} et
     * {@code meanReturn} sont des fractions, null sans trade.
     */
    public record Row(StrategyType strategy, RegimeCode regime, int trades, int winners, Double winRate,
                      Double meanReturn) {
    }

    /** Les memes tableaux pour un bloc. */
    public record BlockRows(Segment block, int trades, int withoutRegime, List<Row> byStrategy,
                            List<Row> byRegime, List<Row> rows) {
    }

    /**
     * Segment d'un trade : son bloc, sauf un trade de l'actif jamais vu dont le jour du signal (a defaut, l'entree)
     * tombe au plus tard a la fin de l'apprentissage du HMM de l'instrument.
     *
     * @param hmmTrainEnd derniere date d'apprentissage du HMM de l'instrument (null = inconnue)
     */
    public static Segment segment(Assignment assignment, LocalDate signalOrEntry, LocalDate hmmTrainEnd) {
        if (assignment == Assignment.UNSEEN_ASSET && hmmTrainEnd != null && !signalOrEntry.isAfter(hmmTrainEnd)) {
            return Segment.UNSEEN_ASSET_HMM_TRAINING;
        }
        return Segment.valueOf(assignment.name());
    }

    /** Trades des tableaux generaux : tous sauf ceux mis a part (actif jamais vu pendant l'apprentissage de son HMM). */
    public static List<Trade> general(List<Trade> trades) {
        return trades.stream().filter(t -> t.segment() != Segment.UNSEEN_ASSET_HMM_TRAINING).toList();
    }

    /** Seance qui precede l'entree, ou null si l'entree est la premiere seance (ou absente) de la serie. */
    public static LocalDate signalDate(LocalDate[] sessions, LocalDate entryDate) {
        int entry = Arrays.binarySearch(sessions, entryDate);
        return entry >= 1 ? sessions[entry - 1] : null;
    }

    /** Par strategie et par regime (trades avec regime seulement), dans l'ordre des enumerations. */
    public static List<Row> byStrategyAndRegime(List<Trade> trades) {
        Map<StrategyType, Map<RegimeCode, List<Trade>>> groups = new EnumMap<>(StrategyType.class);
        for (Trade t : withRegime(trades)) {
            groups.computeIfAbsent(t.strategy(), k -> new EnumMap<>(RegimeCode.class))
                    .computeIfAbsent(t.regime(), k -> new ArrayList<>()).add(t);
        }
        List<Row> rows = new ArrayList<>();
        groups.forEach((strategy, byRegime) -> byRegime.forEach((regime, list) -> rows.add(row(strategy, regime,
                list))));
        return rows;
    }

    /** Par strategie, tous regimes confondus (trades avec regime seulement) : la reference de chaque strategie. */
    public static List<Row> byStrategy(List<Trade> trades) {
        return grouped(withRegime(trades), Trade::strategy, Comparator.naturalOrder(), (k, list) -> row(k, null, list));
    }

    /** Par regime, toutes strategies confondues. */
    public static List<Row> byRegime(List<Trade> trades) {
        return grouped(withRegime(trades), Trade::regime, Comparator.naturalOrder(), (k, list) -> row(null, k, list));
    }

    /** Memes tableaux, segment par segment (entrainement, validation, test, BTC/USD 2019-2020, BTC/USD ensuite). */
    public static List<BlockRows> byBlock(List<Trade> trades) {
        Map<Segment, List<Trade>> groups = new EnumMap<>(Segment.class);
        trades.forEach(t -> groups.computeIfAbsent(t.segment(), k -> new ArrayList<>()).add(t));
        List<BlockRows> out = new ArrayList<>();
        groups.forEach((block, list) -> out.add(new BlockRows(block, list.size(), withoutRegime(list),
                byStrategy(list), byRegime(list), byStrategyAndRegime(list))));
        return out;
    }

    public static int withoutRegime(List<Trade> trades) {
        return (int) trades.stream().filter(t -> t.regime() == null).count();
    }

    static Row row(StrategyType strategy, RegimeCode regime, List<Trade> list) {
        int winners = (int) list.stream().filter(Trade::winner).count();
        Double winRate = list.isEmpty() ? null : (double) winners / list.size();
        Double mean = list.isEmpty() ? null : list.stream().mapToDouble(Trade::returnRate).average().orElseThrow();
        return new Row(strategy, regime, list.size(), winners, winRate, mean);
    }

    private static List<Trade> withRegime(List<Trade> trades) {
        return trades.stream().filter(t -> t.regime() != null).toList();
    }

    private static <K> List<Row> grouped(List<Trade> trades, Function<Trade, K> key, Comparator<K> order,
                                         BiFunction<K, List<Trade>, Row> toRow) {
        Map<K, List<Trade>> groups = new TreeMap<>(order);
        trades.forEach(t -> groups.computeIfAbsent(key.apply(t), k -> new ArrayList<>()).add(t));
        List<Row> rows = new ArrayList<>();
        groups.forEach((k, list) -> rows.add(toRow.apply(k, list)));
        return rows;
    }
}
