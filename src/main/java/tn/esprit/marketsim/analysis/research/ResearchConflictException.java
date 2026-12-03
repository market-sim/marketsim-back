package tn.esprit.marketsim.analysis.research;

/**
 * Module 3, donnees de recherche : demande en conflit avec l'etat actuel (409) : nom d'instantane deja pris,
 * instantane encore utilise, import en cours, donnees modifiees pendant la creation. Message en francais.
 */
public class ResearchConflictException extends RuntimeException {

    public ResearchConflictException(String message) {
        super(message);
    }
}
