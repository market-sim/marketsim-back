package tn.esprit.marketsim.analysis.research.ai;

/**
 * Module 3, service IA (phase 6) : le service a refuse les signaux envoyes (422 : variable manquante ou inconnue,
 * valeur absente non geree, hors du domaine du modele...). Le message du service est relaye tel quel, en 422.
 */
public class IaServiceRejectedException extends RuntimeException {

    public IaServiceRejectedException(String message) {
        super(message);
    }
}
