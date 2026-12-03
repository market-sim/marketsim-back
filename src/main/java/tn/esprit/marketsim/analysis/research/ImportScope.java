package tn.esprit.marketsim.analysis.research;

/** Module 3, donnees de recherche : ce qu'un import couvre. */
public enum ImportScope {
    /** Un seul instrument, choisi par l'administrateur (actif ou non). */
    ONE_INSTRUMENT,
    /** Tous les instruments actifs, un par un, dans l'ordre des symboles. */
    ALL_ACTIVE
}
