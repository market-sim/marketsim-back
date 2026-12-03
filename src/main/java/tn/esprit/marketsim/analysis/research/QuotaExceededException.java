package tn.esprit.marketsim.analysis.research;

import java.time.Instant;

import org.springframework.http.HttpStatus;

/**
 * Module 3, donnees de recherche : limite de requetes du fournisseur atteinte (503). Elle porte l'instant a
 * partir duquel reessayer : l'import de tous les instruments s'arrete alors proprement et le note dans son journal.
 */
public class QuotaExceededException extends ResearchSourceException {

    private final Instant retryAt;

    public QuotaExceededException(String message, Instant retryAt) {
        super(HttpStatus.SERVICE_UNAVAILABLE, message);
        this.retryAt = retryAt;
    }

    /** Instant a partir duquel une nouvelle requete devrait etre acceptee. */
    public Instant retryAt() {
        return retryAt;
    }
}
