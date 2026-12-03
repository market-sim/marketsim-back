package tn.esprit.marketsim.analysis.research;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;

/**
 * Module 3, donnees de recherche : reference « type de strategie seul » (fonctions pures). Le modele ne connait que
 * le type de strategie de l'exemple : sa probabilite de gain est le taux de reussite de cette strategie sur
 * l'entrainement (exemples gardes apres purge et marge). Un modele plus riche (Random Forest) n'a d'interet que
 * s'il fait mieux que cette reference sur les memes exemples.
 *
 * <p>Mesures sur chaque bloc evalue (validation, test, actif jamais vu) : justesse au seuil 0,5 (gagnant predit si
 * la probabilite depasse 0,5), AUC (aire sous la courbe ROC, rangs moyens pour les ex aequo), score de Brier
 * (erreur quadratique moyenne des probabilites), et la part de gagnants du bloc pour situer la justesse.
 */
public final class StrategyTypeBaseline {

    private StrategyTypeBaseline() {
    }

    /** Mesures sur un bloc. */
    public record Evaluation(Assignment block, int examples, double winnerShare, Double accuracy, Double auc,
                             Double brier) {
    }

    /**
     * @param trainWinRate     taux de reussite de chaque strategie sur l'entrainement (absente si aucun exemple)
     * @param overallTrainRate taux de reussite global de l'entrainement (pour une strategie absente de l'entrainement)
     */
    public record Result(Map<StrategyType, Double> trainWinRate, double overallTrainRate,
                         List<Evaluation> evaluations) {
    }

    public static Result evaluate(List<Example> examples) {
        List<Example> train = kept(examples, Assignment.TRAIN);
        Map<StrategyType, Double> rates = new EnumMap<>(StrategyType.class);
        for (StrategyType type : StrategyType.values()) {
            List<Example> ofType = train.stream().filter(e -> e.trade().strategy() == type).toList();
            if (!ofType.isEmpty()) {
                rates.put(type, ofType.stream().filter(e -> e.trade().winner()).count() / (double) ofType.size());
            }
        }
        double overall = train.isEmpty() ? 0.5
                : train.stream().filter(e -> e.trade().winner()).count() / (double) train.size();
        List<Evaluation> evaluations = new ArrayList<>();
        for (Assignment block : List.of(Assignment.VALIDATION, Assignment.TEST, Assignment.UNSEEN_ASSET)) {
            List<Example> in = kept(examples, block);
            double[] p = in.stream().mapToDouble(e -> rates.getOrDefault(e.trade().strategy(), overall)).toArray();
            boolean[] y = new boolean[in.size()];
            for (int i = 0; i < y.length; i++) {
                y[i] = in.get(i).trade().winner();
            }
            evaluations.add(evaluation(block, p, y));
        }
        return new Result(rates, overall, evaluations);
    }

    private static List<Example> kept(List<Example> examples, Assignment block) {
        return examples.stream().filter(e -> e.kept() && e.assignment() == block).toList();
    }

    /** Mesures d'un jeu de probabilites {@code p} pour les etiquettes {@code y} (true = gagnant). */
    static Evaluation evaluation(Assignment block, double[] p, boolean[] y) {
        int n = p.length;
        if (n == 0) {
            return new Evaluation(block, 0, 0, null, null, null);
        }
        int winners = 0;
        int correct = 0;
        double squared = 0;
        for (int i = 0; i < n; i++) {
            winners += y[i] ? 1 : 0;
            correct += (p[i] > 0.5) == y[i] ? 1 : 0;
            double target = y[i] ? 1 : 0;
            squared += (p[i] - target) * (p[i] - target);
        }
        return new Evaluation(block, n, winners / (double) n, correct / (double) n, auc(p, y), squared / n);
    }

    /**
     * AUC = probabilite qu'un gagnant tire au hasard ait une probabilite plus haute qu'un perdant tire au hasard
     * (ex aequo : 1/2). Calcul par les rangs (Mann-Whitney), rang moyen pour les ex aequo ; null s'il n'y a pas
     * les deux classes.
     */
    static Double auc(double[] p, boolean[] y) {
        int n = p.length;
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Double.compare(p[a], p[b]));
        double[] rank = new double[n];
        int i = 0;
        while (i < n) {
            int j = i;
            while (j + 1 < n && p[order[j + 1]] == p[order[i]]) {
                j++;
            }
            double average = (i + j) / 2.0 + 1;                          // rangs i+1 a j+1
            for (int k = i; k <= j; k++) {
                rank[order[k]] = average;
            }
            i = j + 1;
        }
        long positives = 0;
        double positiveRanks = 0;
        for (int k = 0; k < n; k++) {
            if (y[k]) {
                positives++;
                positiveRanks += rank[k];
            }
        }
        long negatives = n - positives;
        if (positives == 0 || negatives == 0) {
            return null;
        }
        return (positiveRanks - positives * (positives + 1) / 2.0) / (positives * negatives);
    }
}
