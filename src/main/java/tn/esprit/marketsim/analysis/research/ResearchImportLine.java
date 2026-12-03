package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Module 3, donnees de recherche : resultat de l'import d'un instrument, dans le journal d'un
 * {@link ResearchImport}.
 *
 * <p>Compteurs : chaque barre recue est soit ajoutee (date nouvelle), soit mise a jour (une valeur a change),
 * soit inchangee, soit rejetee (invalide pour {@link ResearchBarRules}, ou date recue deux fois). Une barre
 * rejetee n'est pas enregistree ; si la date etait deja en base, l'ancienne barre est gardee. Les barres en base,
 * dans la periode de l'instrument, que le fournisseur n'a plus envoyees sont comptees ({@link #notReceived}),
 * jamais supprimees ; celles d'avant le debut autorise de l'instrument sont supprimees
 * ({@link #deletedOutOfPeriod}).
 */
@Entity
@Table(name = "research_import_line")
@Getter
@Setter
@NoArgsConstructor
public class ResearchImportLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "import_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_research_import_line_import"))
    private ResearchImport importRun;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "instrument_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_research_import_line_instrument"))
    private ResearchInstrument instrument;

    /** Symbole, recopie pour lire le journal sans charger l'instrument. */
    @Column(nullable = false, length = 32)
    private String symbol;

    /** Instrument importe, ou en erreur (rien n'a alors ete ecrit pour lui). */
    @Column(nullable = false)
    private boolean success;

    /** Periode demandee au fournisseur (null si l'erreur est survenue avant). */
    private LocalDate requestedFrom;

    private LocalDate requestedTo;

    private int received;
    private int added;
    private int updated;
    private int unchanged;
    /** Barres rejetees (une barre peut avoir plusieurs codes). */
    private int rejected;
    /** Barres en base, DANS la periode de l'instrument, que le fournisseur n'a plus envoyees (gardees). */
    private int notReceived;
    /**
     * Barres en base anterieures au debut autorise de l'instrument ({@link ResearchPeriod#allowedStart}),
     * supprimees par l'import (ex. BTC/USD avant 2019-01-01, apres le report de sa date de debut).
     */
    private int deletedOutOfPeriod;
    /** Requetes faites au fournisseur pour cet instrument. */
    private int requests;

    /** Nombre de barres rejetees par code, en JSON (ex. {"CLOSE_ABOVE_HIGH":2}). */
    @Column(columnDefinition = "TEXT")
    private String rejectedByCodeJson;

    /** Problemes des barres rejetees (date, code, message), en JSON, au plus 500. */
    @Column(columnDefinition = "LONGTEXT")
    private String rejectedBarsJson;

    /** La liste des problemes a-t-elle ete coupee a 500 ? */
    private boolean rejectedBarsTruncated;

    /** Erreur en francais si l'instrument n'a pas pu etre importe. */
    @Column(length = 1000)
    private String error;

    /** Premiere et derniere date en base apres l'import. */
    private LocalDate firstDate;

    private LocalDate lastDate;

    private long durationMs;

    @Column(nullable = false)
    private LocalDateTime finishedAt;
}
