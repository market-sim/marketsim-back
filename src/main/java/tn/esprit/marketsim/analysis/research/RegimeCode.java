package tn.esprit.marketsim.analysis.research;

/**
 * Module 3, donnees de recherche : regime de marche le plus probable a une date (HMM a 3 etats, script
 * {@code ai-services/module3/regimes.py}).
 *
 * <p>Nommage deterministe, d'apres les moyennes de chaque etat : l'etat a la plus forte volatilite = agite ; des
 * deux autres, le meilleur rendement moyen = haussier calme ; le dernier = baissier si son rendement moyen est
 * negatif, sinon neutre. Un instrument a donc soit un etat baissier, soit un etat neutre, jamais les deux.
 */
public enum RegimeCode {

    HAUSSIER_CALME("haussier calme", 0),
    BAISSIER("baissier", 1),
    NEUTRE("neutre", 1),
    AGITE("agité", 2);

    private final String label;
    /** Colonne de probabilite du CSV : 0 = p_haussier_calme, 1 = p_baissier_neutre, 2 = p_agite. */
    private final int slot;

    RegimeCode(String label, int slot) {
        this.label = label;
        this.slot = slot;
    }

    public String label() {
        return label;
    }

    public int slot() {
        return slot;
    }
}
