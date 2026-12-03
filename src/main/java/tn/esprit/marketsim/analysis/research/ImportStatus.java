package tn.esprit.marketsim.analysis.research;

/** Module 3, donnees de recherche : etat d'un import (journal). */
public enum ImportStatus {
    /** En cours (reste ainsi si le serveur s'arrete pendant l'import). */
    RUNNING,
    /** Tous les instruments importes. */
    COMPLETED,
    /** Au moins un instrument importe et au moins un en erreur. */
    COMPLETED_WITH_ERRORS,
    /** Limite de requetes du fournisseur atteinte : arret propre, instruments restants et heure de reprise notes. */
    STOPPED_QUOTA,
    /** Aucun instrument importe (tous en erreur, ou erreur inattendue). */
    FAILED
}
