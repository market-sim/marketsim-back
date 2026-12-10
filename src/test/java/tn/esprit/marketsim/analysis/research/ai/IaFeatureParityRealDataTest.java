package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;

import tn.esprit.marketsim.analysis.research.ResearchDataset;
import tn.esprit.marketsim.analysis.research.ResearchDatasetRepository;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService.Row;
import tn.esprit.marketsim.analysis.research.ResearchExportFiles;
import tn.esprit.marketsim.analysis.research.ResearchInstrumentRepository;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotBarRepository;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotRepository;
import tn.esprit.marketsim.analysis.research.ResearchTradeCountService;
import tn.esprit.marketsim.analysis.research.SnapshotSeriesLoader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parite des variables sur les donnees REELLES : les variables que le back envoie au service IA
 * ({@link ResearchDatasetService#modelFeatures}, calculees par {@link ResearchDatasetService#allClosedRows}) sont
 * identiques, au bit pres, a celles du CSV du jeu complet utilise par le test de la phase 5 (etendu-v1), pour TOUTES
 * ses lignes et les 24 variables.
 *
 * <p>Le jeu est retrouve par l'empreinte ecrite dans {@code test-etendu-v1/test/description.json}, jamais par un id.
 * Sans ces fichiers (dossier d'export, hors du depot) ou sans ce jeu dans la base, le test est ignore avec un message.
 * MySQL doit etre demarre ; lecture seule (transaction annulee). Environ 30 s.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class IaFeatureParityRealDataTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private ResearchSnapshotRepository snapshots;
    @Autowired
    private ResearchSnapshotBarRepository snapshotBars;
    @Autowired
    private ResearchInstrumentRepository instruments;
    @Autowired
    private ResearchDatasetRepository datasets;

    private static Path exportDir() {
        String env = System.getenv("M3_IA_DATA_DIR");
        return env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"),
                "marketsim-research");
    }

    @Test
    void javaFeaturesEqualTheExportedCsvForEveryRowOfTheTestDataset() throws Exception {
        Path exportDir = exportDir();
        Path description = exportDir.resolve(IaService.DEFAULT_TEST_DIRECTORY).resolve("description.json");
        assumeTrue(Files.isRegularFile(description), "Données réelles absentes (" + description
                + ") : test de parité des variables ignoré.");
        JsonNode test = JSON.readTree(Files.readString(description));
        String sha = test.path("inputs").path("dataset").path("sha256").asString("");
        Optional<ResearchDataset> found = datasets.findBySha256(sha);
        assumeTrue(found.isPresent(), "Jeu de données du test (empreinte " + sha + ") absent de cette base : "
                + "test de parité des variables ignoré.");
        ResearchDataset dataset = found.get();
        Path csvPath = exportDir.resolve(dataset.getCsvFile());
        assumeTrue(Files.isRegularFile(csvPath), "CSV absent : " + csvPath);
        List<String> csv = ResearchExportFiles.lines(csvPath);
        assertEquals(sha, ResearchExportFiles.csvSha256(csv), "le CSV est celui du test");

        ResearchDatasetService service = new ResearchDatasetService(new ResearchTradeCountService(
                new SnapshotSeriesLoader(snapshots, snapshotBars, instruments, JSON), exportDir.toString()),
                instruments, JSON, exportDir.toString());
        List<Row> rows = service.allClosedRows(dataset.getSnapshot().getId());

        List<String> columns = ResearchDatasetService.featureColumns();
        Set<String> ids = new HashSet<>();
        rows.forEach(r -> ids.add(r.id()));
        Map<String, Map<String, Double>> fromCsv = IaService.csvFeatures(csv, columns, ids);

        assertEquals(csv.size() - 1, rows.size(), "autant de lignes que le CSV");
        assertEquals(rows.size(), ids.size(), "identifiants uniques");
        assertEquals(rows.size(), fromCsv.size(), "chaque ligne Java existe dans le CSV");
        int compared = 0;
        int nulls = 0;
        List<String> mismatches = new ArrayList<>();
        for (Row r : rows) {
            Map<String, Double> actual = ResearchDatasetService.modelFeatures(r);
            Map<String, Double> expected = fromCsv.get(r.id());
            assertEquals(columns, List.copyOf(actual.keySet()), "ordre des variables");
            for (String c : columns) {
                compared++;
                if (actual.get(c) == null) {
                    nulls++;
                }
                if (!Objects.equals(actual.get(c), expected.get(c)) && mismatches.size() < 20) {
                    mismatches.add(r.id() + " " + c + " : Java " + actual.get(c) + ", CSV " + expected.get(c));
                }
            }
        }
        System.out.println("Parité des variables (jeu « " + dataset.getName() + " ») : " + rows.size() + " lignes, "
                + compared + " valeurs comparées, dont " + nulls + " absentes des deux côtés, "
                + mismatches.size() + " différence(s).");
        assertEquals(List.of(), mismatches);
        assertEquals(rows.size() * 24, compared);
    }
}
