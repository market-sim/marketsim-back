package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import tn.esprit.marketsim.analysis.research.ResearchImportWriter.RejectedBar;

/** Module 3, donnees de recherche : reponses de l'API pour le journal des imports. */
public final class ResearchImportViews {

    private ResearchImportViews() {
    }

    /** Un import, sans le detail des instruments. */
    public record Summary(Long id, ImportScope scope, ImportStatus status, String launchedByEmail,
                          LocalDateTime startedAt, LocalDateTime finishedAt, int instrumentCount, String message,
                          List<String> remainingSymbols, LocalDateTime resumeAfter) {
    }

    /**
     * Resultat d'un instrument.
     *
     * @param notReceived        barres de la periode en base, plus envoyees, gardees
     * @param deletedOutOfPeriod barres d'avant le debut autorise de l'instrument, supprimees
     */
    public record Line(String symbol, boolean success, LocalDate requestedFrom, LocalDate requestedTo, int received,
                       int added, int updated, int unchanged, int rejected, int notReceived, int deletedOutOfPeriod,
                       int requests, Map<String, Integer> rejectedByCode, List<RejectedBar> rejectedBars,
                       boolean rejectedBarsTruncated, String error, LocalDate firstDate, LocalDate lastDate,
                       long durationMs) {
    }

    /** Totaux de toutes les lignes d'un import. */
    public record Totals(int imported, int failed, int received, int added, int updated, int unchanged, int rejected,
                         int notReceived, int deletedOutOfPeriod, int requests) {
    }

    /** Un import et le detail de chaque instrument. */
    public record Detail(Summary run, Totals totals, List<Line> lines) {
    }

    /** Une page du journal. */
    public record Page(List<Summary> items, long total, int page, int size) {
    }
}
