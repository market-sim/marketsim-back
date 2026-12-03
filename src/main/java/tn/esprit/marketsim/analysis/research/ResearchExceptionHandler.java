package tn.esprit.marketsim.analysis.research;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Module 3, donnees de recherche : erreurs du fournisseur ({@link ResearchSourceException}, code choisi selon la
 * cause) et date mal ecrite dans l'adresse (400), avec le meme format de reponse que le gestionnaire commun
 * ({@code timestamp}, {@code status}, {@code message}). Limite au controleur de la recherche : le gestionnaire
 * commun (404, 400) n'est pas modifie.
 */
@RestControllerAdvice(assignableTypes = ResearchAdminController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ResearchExceptionHandler {

    @ExceptionHandler(ResearchSourceException.class)
    public ResponseEntity<Map<String, Object>> source(ResearchSourceException ex) {
        return body(ex.status(), ex.getMessage());
    }

    @ExceptionHandler(java.io.UncheckedIOException.class)
    public ResponseEntity<Map<String, Object>> fileError(java.io.UncheckedIOException ex) {
        return body(HttpStatus.INTERNAL_SERVER_ERROR, ex.getMessage());
    }

    @ExceptionHandler(ResearchConflictException.class)
    public ResponseEntity<Map<String, Object>> conflict(ResearchConflictException ex) {
        return body(HttpStatus.CONFLICT, ex.getMessage());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> badParameter(MethodArgumentTypeMismatchException ex) {
        String expected = ex.getRequiredType() == LocalDate.class
                ? "une date au format AAAA-MM-JJ est attendue."
                : "un nombre entier est attendu.";
        return body(HttpStatus.BAD_REQUEST, "Valeur invalide pour « " + ex.getName() + " » : " + expected);
    }

    private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
