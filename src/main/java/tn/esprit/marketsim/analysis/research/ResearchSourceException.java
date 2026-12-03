package tn.esprit.marketsim.analysis.research;

import org.springframework.http.HttpStatus;

/**
 * Module 3, donnees de recherche : le fournisseur ne peut pas donner les barres demandees. Le message, en
 * francais, est montre tel quel ; il ne contient jamais la cle d'acces.
 *
 * <p>Le code HTTP renvoye par l'API depend de la cause :
 * <ul>
 *   <li>503 : cle absente ou refusee, limite de requetes atteinte, fournisseur injoignable ou reponse illisible ;</li>
 *   <li>400 : le fournisseur refuse la demande (par exemple une periode qu'il ne couvre pas) ;</li>
 *   <li>404 : le fournisseur ne connait pas le ticker.</li>
 * </ul>
 */
public class ResearchSourceException extends RuntimeException {

    private final HttpStatus status;
    /** Requetes deja faites au fournisseur quand l'erreur est survenue (pour le journal d'import). */
    private int requests;

    public ResearchSourceException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public int requests() {
        return requests;
    }

    /** Note le nombre de requetes faites avant l'erreur ; renvoie l'exception pour la relancer. */
    public ResearchSourceException withRequests(int count) {
        this.requests = count;
        return this;
    }

    /** Cas le plus courant : source indisponible (503). */
    public static ResearchSourceException unavailable(String message) {
        return new ResearchSourceException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }

    public HttpStatus status() {
        return status;
    }
}
