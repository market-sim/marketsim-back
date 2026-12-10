package tn.esprit.marketsim.analysis.research;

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
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Module 3, donnees de recherche : modele de meta-labeling entraine HORS LIGNE (script Python
 * {@code ai-services/module3}) et enregistre depuis sa fiche {@code model_card.json}. Il n'est pas branche a
 * l'application. Le fichier joblib reste hors du depot ; son chemin est RELATIF au dossier d'export, et son
 * empreinte SHA-256 est unique (un meme fichier n'est enregistre qu'une fois).
 */
@Entity
@Table(name = "research_model", uniqueConstraints =
        @UniqueConstraint(name = "uk_research_model_joblib_sha256", columnNames = "joblib_sha256"))
@Getter
@Setter
@NoArgsConstructor
public class ResearchModel {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Jeu de donnees d'entrainement (retrouve par l'empreinte annoncee dans la fiche). */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "dataset_id", nullable = false, foreignKey = @ForeignKey(name = "fk_research_model_dataset"))
    private ResearchDataset dataset;

    @Column(nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ResearchModelType modelType;

    /** Parametres du modele, en JSON. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String paramsJson;

    /** Seuil d'acceptation choisi sur la validation (accepte si probabilite >= seuil). */
    private Double threshold;

    /** metrics.json complet. */
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String metricsJson;

    /** model_card.json complet. */
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String modelCardJson;

    /** Fichier joblib, relatif au dossier d'export. */
    @Column(nullable = false, length = 500)
    private String joblibFile;

    @Column(name = "joblib_sha256", nullable = false, length = 64)
    private String joblibSha256;

    /** Date d'entrainement (createdAt de la fiche). */
    private LocalDateTime trainedAt;

    /**
     * Statut du modele (phase 6), donne a l'enregistrement ; vide = non renseigne (modeles enregistres avant). La fiche
     * figee n'est jamais modifiee : le statut vit dans le registre.
     */
    @Enumerated(EnumType.STRING)
    @Column(columnDefinition = "VARCHAR(32)")
    private ResearchModelStatus status;

    /** Precision sur le statut (reference au test qui le justifie), 1 000 caracteres au plus ; vide par defaut. */
    @Column(length = 1000)
    private String statusNote;

    @Column(nullable = false)
    private LocalDateTime registeredAt;

    private Long registeredById;

    @Column(nullable = false, length = 255)
    private String registeredByEmail;
}
