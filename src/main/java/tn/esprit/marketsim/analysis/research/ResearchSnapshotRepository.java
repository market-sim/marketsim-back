package tn.esprit.marketsim.analysis.research;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ResearchSnapshotRepository extends JpaRepository<ResearchSnapshot, Long> {

    /** Instantanes du plus recent au plus ancien. */
    List<ResearchSnapshot> findAllByOrderByCreatedAtDescIdDesc();

    /** Un instantane porte-t-il deja ce nom (sans tenir compte des majuscules) ? */
    boolean existsByNameIgnoreCase(String name);
}
