package tn.esprit.marketsim.analysis.research;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ResearchImportLineRepository extends JpaRepository<ResearchImportLine, Long> {

    /** Lignes d'un import, dans l'ordre ou les instruments ont ete traites. */
    List<ResearchImportLine> findByImportRunOrderByIdAsc(ResearchImport importRun);
}
