package tn.esprit.marketsim.analysis.research;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ResearchImportRepository extends JpaRepository<ResearchImport, Long> {

    /** Imports du plus recent au plus ancien. */
    Page<ResearchImport> findAllByOrderByStartedAtDescIdDesc(Pageable pageable);
}
