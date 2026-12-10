package tn.esprit.marketsim.analysis.research.ai;

import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import tn.esprit.marketsim.analysis.research.ResearchConflictException;

/**
 * Module 3, service IA (phase 6) : service arrete ou trop lent (503), signaux refuses par le service (422), conflit
 * (409), fichier illisible (500), avec le meme format que le gestionnaire commun ({@code timestamp}, {@code status},
 * {@code message}) et jamais de trace d'exception. Limite au controleur du service IA ; 400 et 404 restent ceux du
 * gestionnaire commun.
 */
@RestControllerAdvice(assignableTypes = ResearchAiController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class IaExceptionHandler {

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

    @ExceptionHandler(UncheckedIOException.class)
    public ResponseEntity<Map<String, Object>> fileError(UncheckedIOException ex) {
        return body(HttpStatus.INTERNAL_SERVER_ERROR, ex.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
