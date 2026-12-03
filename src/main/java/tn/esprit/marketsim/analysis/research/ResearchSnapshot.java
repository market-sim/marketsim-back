package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Module 3, donnees de recherche : instantane fige des barres de recherche, jusqu'a une date de coupure incluse.
 * Ses barres ({@link ResearchSnapshotBar}) sont une copie : un nouvel import (prix ajustes reajustes apres un
 * dividende...) ne les change pas. Un jeu de donnees ou un modele construit sur un instantane est donc
 * reproductible.
 *
 * <p>Un instantane ne se modifie jamais : aucune route de modification, et ses barres sont {@code @Immutable}.
 * Cette en-tete ne l'est pas, seulement pour pouvoir noter la duree de creation a la fin de la transaction qui la
 * cree. L'empreinte {@link #sha256} permet de verifier que les barres n'ont pas change depuis.
 */
@Entity
@Table(name = "research_snapshot",
        uniqueConstraints = @UniqueConstraint(name = "uk_research_snapshot_name", columnNames = "name"))
@Getter
@Setter
@NoArgsConstructor
public class ResearchSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Nom unique (sans tenir compte des majuscules), ex. pilote-v1. */
    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    /** Administrateur qui l'a cree (sans cle etrangere, comme le journal des imports). */
    private Long createdById;

    @Column(nullable = false, length = 255)
    private String createdByEmail;

    /** Date de coupure incluse : seules les barres a cette date ou avant sont figees. */
    @Column(nullable = false)
    private LocalDate cutoffDate;

    @Column(nullable = false)
    private int instrumentCount;

    @Column(nullable = false)
    private long totalBars;

    /** SHA-256 des lignes triees par symbole puis date ({@link SnapshotHash}). */
    @Column(nullable = false, length = 64)
    private String sha256;

    /** Par instrument : symbole, nombre de barres, premiere et derniere date, en JSON. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String instrumentsJson;

    /** Resume du rapport de qualite des barres figees, au moment du gel, en JSON. */
    @Column(columnDefinition = "LONGTEXT")
    private String qualityJson;

    @Column(length = 2000)
    private String notes;

    /** Duree de la creation (lecture, empreinte, qualite, copie, verification). */
    private long durationMs;
}
