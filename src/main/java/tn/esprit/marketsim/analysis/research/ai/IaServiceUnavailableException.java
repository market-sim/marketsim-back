package tn.esprit.marketsim.analysis.research.ai;

/**
 * Module 3, service IA (phase 6) : service arrete, injoignable, trop lent ou en erreur. Renvoye en 503 avec un message
 * en francais, jamais une trace d'exception.
 */
public class IaServiceUnavailableException extends RuntimeException {

    public IaServiceUnavailableException(String message) {
        super(message);
    }
}
