package tn.esprit.marketsim.analysis.research;

import java.util.List;

/**
 * Module 3, donnees de recherche : poids d'un exemple selon son chevauchement avec les autres trades du meme
 * instrument (unicite moyenne, fonctions pures). Pour chaque seance, on compte les trades ouverts ce jour-la (de
 * l'entree a la sortie, incluses) ; le poids d'un exemple est la moyenne, sur chaque seance de sa vie, de
 * 1 / nombre de trades ouverts. Un trade seul vaut 1 ; deux trades qui se recouvrent entierement valent 1/2 chacun.
 */
public final class ExampleWeights {

    private ExampleWeights() {
    }

    /**
     * @param sessions nombre de seances de l'instrument
     * @param open     intervalles [indice d'entree, indice de sortie] (inclus) de tous les trades qui comptent pour le
     *                 chevauchement
     * @param targets  intervalles des exemples dont on veut le poids
     */
    public static double[] averageUniqueness(int sessions, List<int[]> open, List<int[]> targets) {
        int[] delta = new int[sessions + 1];
        for (int[] r : open) {
            delta[r[0]]++;
            delta[r[1] + 1]--;
        }
        int[] concurrent = new int[sessions];
        int running = 0;
        for (int t = 0; t < sessions; t++) {
            running += delta[t];
            concurrent[t] = running;
        }
        double[] weights = new double[targets.size()];
        for (int k = 0; k < targets.size(); k++) {
            int[] r = targets.get(k);
            double sum = 0;
            for (int t = r[0]; t <= r[1]; t++) {
                sum += 1.0 / concurrent[t];
            }
            weights[k] = sum / (r[1] - r[0] + 1);
        }
        return weights;
    }
}
