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
 * Module 3, donnees de recherche : un jeu de regimes de marche calcule hors ligne (HMM a 3 etats par instrument,
 * {@code ai-services/module3/regimes.py}) sur les prix ajustes d'un instantane fige, puis enregistre depuis sa
 * description JSON. Les fichiers restent hors du depot ; leurs chemins sont RELATIFS au dossier d'export. Les
 * probabilites de chaque date sont dans {@link ResearchRegime}.
 */
@Entity
@Table(name = "research_regime_set", uniqueConstraints = {
        @UniqueConstraint(name = "uk_research_regime_set_sha256", columnNames = "sha256"),
        @UniqueConstraint(name = "uk_research_regime_set_name", columnNames = "name") })
@Getter
@Setter
@NoArgsConstructor
public class ResearchRegimeSet {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Instantane d'origine : il ne peut plus etre supprime tant que ce jeu existe. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "snapshot_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_research_regime_set_snapshot"))
    private ResearchSnapshot snapshot;

    @Column(nullable = false, length = 100)
    private String name;

    /** SHA-256 du CSV des regimes (lignes jointes par un saut de ligne). */
    @Column(nullable = false, length = 64)
    private String sha256;

    /** SHA-256 du CSV des prix ajustes lu par le script. */
    @Column(nullable = false, length = 64)
    private String pricesSha256;

    @Column(name = "row_count", nullable = false)
    private int rows;

    /** Modele, variables, periodes d'apprentissage, filtre et regle de nommage, en JSON. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String modelJson;

    /** Par instrument : apprentissage, graines, vraisemblance, etats, transitions, en JSON. */
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String instrumentsJson;

    /** CSV, relatif au dossier d'export. */
    @Column(nullable = false, length = 500)
    private String csvFile;

    /** Description JSON, relative au dossier d'export. */
    @Column(nullable = false, length = 500)
    private String descriptionFile;

    /** Date de generation par le script. */
    private LocalDateTime generatedAt;

    @Column(nullable = false)
    private LocalDateTime registeredAt;

    private Long registeredById;

    @Column(nullable = false, length = 255)
    private String registeredByEmail;
}
