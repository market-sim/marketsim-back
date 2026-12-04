package tn.esprit.marketsim.analysis.research;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Module 3, donnees de recherche : jeu de donnees de meta-labeling exporte (CSV + description JSON) et enregistre.
 * Les fichiers restent hors du depot ; leurs chemins sont RELATIFS au dossier d'export
 * ({@code app.analysis.research.export-dir}), pour rester valables sur une autre machine. L'empreinte (SHA-256 du
 * CSV) est unique : un meme jeu n'est enregistre qu'une fois.
 */
@Entity
@Table(name = "research_dataset", uniqueConstraints = {
        @UniqueConstraint(name = "uk_research_dataset_sha256", columnNames = "sha256"),
        @UniqueConstraint(name = "uk_research_dataset_name", columnNames = "name") })
@Getter
@Setter
@NoArgsConstructor
public class ResearchDataset {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Instantane d'origine : il ne peut plus etre supprime tant que ce jeu existe. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "snapshot_id", nullable = false, foreignKey = @ForeignKey(name = "fk_research_dataset_snapshot"))
    private ResearchSnapshot snapshot;

    @Column(nullable = false, length = 100)
    private String name;

    /** Version de la definition des variables ({@link ResearchFeatures#VERSION}). */
    @Column(nullable = false, length = 32)
    private String featureVersion;

    /** SHA-256 du CSV (lignes jointes par un saut de ligne). */
    @Column(nullable = false, length = 64)
    private String sha256;

    @Column(name = "row_count", nullable = false)
    private int rows;

    @Column(name = "column_count", nullable = false)
    private int columns;

    /** Reglages d'etiquetage (reglages du backtest, regle de la reponse, parametres des strategies), en JSON. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String labelingJson;

    /** Comptes par bloc et par classe, en JSON. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String countsJson;

    /** CSV, relatif au dossier d'export. */
    @Column(nullable = false, length = 500)
    private String csvFile;

    /** Description JSON, relative au dossier d'export. */
    @Column(nullable = false, length = 500)
    private String descriptionFile;

    /** Date de generation de l'export. */
    private LocalDateTime generatedAt;

    @Column(nullable = false)
    private LocalDateTime registeredAt;

    private Long registeredById;

    @Column(nullable = false, length = 255)
    private String registeredByEmail;
}
