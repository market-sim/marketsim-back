package tn.esprit.marketsim.analysis.research;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ResearchModelRepository extends JpaRepository<ResearchModel, Long> {

    boolean existsByJoblibSha256(String joblibSha256);

    /** Modeles entraines sur un jeu de donnees de cet instantane. */
    List<ResearchModel> findByDataset_Snapshot(ResearchSnapshot snapshot);

    List<ResearchModel> findAllByOrderByRegisteredAtDescIdDesc();
}
