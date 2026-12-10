package tn.esprit.marketsim.analysis.research;

/**
 * Module 3, donnees de recherche : type d'un modele enregistre. Colonne en VARCHAR(32) : ajouter un type ne change
 * pas la table.
 */
public enum ResearchModelType {
    /** Random Forest de scikit-learn (modele principal du meta-labeling de la phase 1). */
    RANDOM_FOREST,
    /** Regression logistique de scikit-learn (configuration retenue par la validation glissante, phase 4 et 5). */
    LOGISTIC_REGRESSION,
    /** HistGradientBoosting de scikit-learn (candidat de la validation glissante, phase 4). */
    HIST_GRADIENT_BOOSTING
}
