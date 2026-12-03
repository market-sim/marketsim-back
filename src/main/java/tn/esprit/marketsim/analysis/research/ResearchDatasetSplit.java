package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import tn.esprit.marketsim.analysis.research.ResearchTradeCount.Block;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;

/**
 * Module 3, donnees de recherche : bloc final de chaque exemple, avec purge et marge aux frontieres (fonctions
 * pures).
 *
 * <ol>
 *   <li>Bloc : entrainement (entree <= 2017), validation (2018-2020), test (>= 2021) ; {@value ResearchTradeCount#UNSEEN_SYMBOL}
 *       forme a lui seul le bloc « actif jamais vu » (ni purge ni marge : un seul bloc).</li>
 *   <li>Purge exacte : un exemple dont le trade se termine a la date de debut du bloc suivant ou apres (date de
 *       sortie reelle) est retire : son etiquette n'est connue que pendant le bloc suivant.</li>
 *   <li>Marge (embargo) : parmi les exemples restants, ceux entres pendant les {@code margin} dernieres seances de
 *       l'instrument avant chaque frontiere sont retires, contre la correlation des variables d'un bloc a l'autre
 *       (les variables d'un exemple utilisent les seances precedentes).</li>
 * </ol>
 * Les trades fermes de force en fin de periode restent exclus.
 */
public final class ResearchDatasetSplit {

    /** Marge retenue : 20 seances avant chaque frontiere. */
    public static final int MARGIN_SESSIONS = 20;

    private ResearchDatasetSplit() {
    }

    public enum Assignment { TRAIN, VALIDATION, TEST, UNSEEN_ASSET }

    public enum Exclusion { END_OF_PERIOD, PURGE, MARGIN }

    /** Un exemple, son bloc et, s'il est retire, la raison ; {@code exclusion} null = garde. */
    public record Example(LabeledTrade trade, Assignment assignment, Exclusion exclusion) {

        public boolean kept() {
            return exclusion == null;
        }
    }

    /** Exemples d'un bloc : candidats (hors fin de periode), retires par la purge, par la marge, gardes. */
    public record BlockSplit(Assignment block, int candidates, int purged, int margin, int kept, int winners,
                             int losers, Double minorityShare) {
    }

    /**
     * Premiere date de la marge : date de la {@code margin}-ieme seance avant la frontiere (seances triees de
     * l'instrument). Les entrees a cette date ou apres, et avant la frontiere, sont dans la marge.
     */
    static LocalDate marginStart(LocalDate[] sessions, LocalDate boundary, int margin) {
        int idx = Arrays.binarySearch(sessions, boundary);
        int firstAtOrAfter = idx >= 0 ? idx : -idx - 1;
        return sessions[Math.max(0, firstAtOrAfter - margin)];
    }

    /**
     * @param sessions seances (dates triees) de chaque instrument
     * @param margin   seances retirees avant chaque frontiere
     */
    public static List<Example> split(List<LabeledTrade> trades, Map<String, LocalDate[]> sessions, int margin) {
        List<Example> out = new ArrayList<>(trades.size());
        for (LabeledTrade t : trades) {
            Assignment assignment = t.unseenAsset() ? Assignment.UNSEEN_ASSET : Assignment.valueOf(t.block().name());
            Exclusion exclusion = null;
            if (t.endOfPeriod()) {
                exclusion = Exclusion.END_OF_PERIOD;
            } else if (assignment != Assignment.UNSEEN_ASSET && assignment != Assignment.TEST) {
                LocalDate nextStart = t.block() == Block.TRAIN ? ResearchTradeCount.VALIDATION_START
                        : ResearchTradeCount.TEST_START;
                if (!t.exitDate().isBefore(nextStart)) {
                    exclusion = Exclusion.PURGE;
                } else if (margin > 0 && !t.entryDate().isBefore(marginStart(sessions.get(t.symbol()), nextStart,
                        margin))) {
                    exclusion = Exclusion.MARGIN;
                }
            }
            out.add(new Example(t, assignment, exclusion));
        }
        return out;
    }

    /** Comptes par bloc. */
    public static List<BlockSplit> summarize(List<Example> examples) {
        List<BlockSplit> out = new ArrayList<>();
        for (Assignment a : Assignment.values()) {
            List<Example> in = examples.stream()
                    .filter(e -> e.assignment() == a && e.exclusion() != Exclusion.END_OF_PERIOD).toList();
            List<Example> kept = in.stream().filter(Example::kept).toList();
            int winners = (int) kept.stream().filter(e -> e.trade().winner()).count();
            int losers = kept.size() - winners;
            out.add(new BlockSplit(a, in.size(),
                    (int) in.stream().filter(e -> e.exclusion() == Exclusion.PURGE).count(),
                    (int) in.stream().filter(e -> e.exclusion() == Exclusion.MARGIN).count(),
                    kept.size(), winners, losers,
                    kept.isEmpty() ? null : Math.min(winners, losers) / (double) kept.size()));
        }
        return out;
    }

    /** Nombre d'exemples retires (purge + marge) avec une autre marge, a titre d'information. */
    public static int removedWith(List<LabeledTrade> trades, Map<String, LocalDate[]> sessions, int margin) {
        return (int) split(trades, sessions, margin).stream()
                .filter(e -> e.exclusion() == Exclusion.PURGE || e.exclusion() == Exclusion.MARGIN).count();
    }
}
