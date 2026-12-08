package tn.esprit.marketsim.analysis.research;

import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Module 3, donnees de recherche : utilisations d'un instantane par les jeux de donnees, les modeles et les regimes
 * enregistres ({@link ResearchSnapshotUsage}). Tant qu'il y en a une, l'instantane ne peut pas etre supprime (409).
 */
public final class ResearchRegistryUsages {

    private ResearchRegistryUsages() {
    }

    /** Jeux de donnees construits sur l'instantane. */
    @Component
    @RequiredArgsConstructor
    public static class DatasetUsage implements ResearchSnapshotUsage {

        private final ResearchDatasetRepository datasets;

        @Override
        public List<String> usagesOf(ResearchSnapshot snapshot) {
            return datasets.findBySnapshot(snapshot).stream()
                    .map(d -> "jeu de données « " + d.getName() + " »").toList();
        }
    }

    /** Modeles entraines sur un jeu de donnees de l'instantane. */
    @Component
    @RequiredArgsConstructor
    public static class ModelUsage implements ResearchSnapshotUsage {

        private final ResearchModelRepository models;

        @Override
        public List<String> usagesOf(ResearchSnapshot snapshot) {
            return models.findByDataset_Snapshot(snapshot).stream()
                    .map(m -> "modèle « " + m.getName() + " »").toList();
        }
    }

    /** Regimes de marche calcules sur les prix de l'instantane. */
    @Component
    @RequiredArgsConstructor
    public static class RegimeUsage implements ResearchSnapshotUsage {

        private final ResearchRegimeSetRepository regimeSets;

        @Override
        public List<String> usagesOf(ResearchSnapshot snapshot) {
            return regimeSets.findBySnapshot(snapshot).stream()
                    .map(r -> "régimes « " + r.getName() + " »").toList();
        }
    }
}
