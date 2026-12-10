package tn.esprit.marketsim.analysis.research.ai;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import tn.esprit.marketsim.analysis.backtest.BacktestController;
import tn.esprit.marketsim.analysis.research.ResearchConflictException;

/**
 * Module 3, filtre IA (phase 7) : erreurs du service IA pendant un backtest filtre ({@code aiFilter: true}). Service
 * arrete ou trop lent : 503 avec le message clair du client (« Service IA arrêté : lancez
 * ai-services/module3/start-ia.bat… ») ; signaux refuses : 422 ; variables du service differentes : 409. Meme format
 * que le gestionnaire commun, jamais de trace d'exception.
 *
 * <p>Limite au controleur des backtests et a ces trois exceptions : toutes les autres erreurs des backtests restent
 * traitees comme avant (gestionnaire commun).
 */
@RestControllerAdvice(assignableTypes = BacktestController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class BacktestAiExceptionHandler {

    @ExceptionHandler(IaServiceUnavailableException.class)
    public ResponseEntity<Map<String, Object>> unavailable(IaServiceUnavailableException ex) {
        return body(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
    }

    @ExceptionHandler(IaServiceRejectedException.class)
    public ResponseEntity<Map<String, Object>> rejected(IaServiceRejectedException ex) {
        return body(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
    }

    @ExceptionHandler(ResearchConflictException.class)
    public ResponseEntity<Map<String, Object>> conflict(ResearchConflictException ex) {
        return body(HttpStatus.CONFLICT, ex.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
