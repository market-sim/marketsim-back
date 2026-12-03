package tn.esprit.marketsim.analysis.research;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Module 3, donnees de recherche : journal d'un import (un ou tous les instruments actifs). Le detail de chaque
 * instrument est dans {@link ResearchImportLine}.
 *
 * <p>L'administrateur est garde par son identifiant et son e-mail, sans cle etrangere (comme
 * {@code SimulationDefaultsChange}) : la trace reste si le compte est supprime. Les dates sont a la seconde
 * (la connexion a MariaDB ne garde pas les fractions).
 */
@Entity
@Table(name = "research_import")
@Getter
@Setter
@NoArgsConstructor
public class ResearchImport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ImportScope scope;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ImportStatus status;

    /** Identifiant de l'administrateur qui a lance l'import (sans cle etrangere). */
    private Long launchedById;

    @Column(nullable = false, length = 255)
    private String launchedByEmail;

    @Column(nullable = false)
    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    /** Nombre d'instruments a importer. */
    @Column(nullable = false)
    private int instrumentCount;

    /** Resume en francais (fin normale, erreurs, arret sur limite de requetes). */
    @Column(length = 1000)
    private String message;

    /** Instruments non traites apres un arret sur limite, separes par des virgules ; null sinon. */
    @Column(length = 1000)
    private String remainingSymbols;

    /** Heure (fuseau du serveur) a partir de laquelle reprendre apres un arret sur limite ; null sinon. */
    private LocalDateTime resumeAfter;
}
