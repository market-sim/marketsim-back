package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;

import tn.esprit.marketsim.agent.realdata.MarketSeriesRepository;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.DatasetView;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.ModelDetail;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.RegisterDatasetRequest;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.RegisterModelRequest;
import tn.esprit.marketsim.common.Hashing;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.Role;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Enregistrement des jeux de donnees et des modeles, sur la vraie base MySQL (transaction annulee) et un dossier
 * d'export temporaire : fichiers inventes, aucune donnee reelle. MySQL doit etre demarre.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ResearchRegistryServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private ResearchDatasetRepository datasets;
    @Autowired
    private ResearchModelRepository models;
    @Autowired
    private ResearchSnapshotRepository snapshots;
    @Autowired
    private ResearchSnapshotBarRepository snapshotBars;
    @Autowired
    private ResearchInstrumentRepository instruments;
    @Autowired
    private ResearchBarRepository bars;
    @Autowired
    private MarketSeriesRepository marketSeries;
    @Autowired
    private TestEntityManager em;

    @TempDir
    Path exportDir;

    private ResearchRegistryService registry;
    private ResearchSnapshot snapshot;
    private String tag;
    private User admin;
    private String csvSha;

    @BeforeEach
    void setUp() throws Exception {
        registry = new ResearchRegistryService(datasets, models, snapshots, JSON, exportDir.toString());
        tag = UUID.randomUUID().toString().substring(0, 8);
        ResearchSnapshot s = new ResearchSnapshot();
        s.setName("test-" + tag);
        s.setCreatedAt(LocalDateTime.of(2026, 12, 3, 10, 0));
        s.setCreatedByEmail("admin@test.local");
        s.setCutoffDate(LocalDate.of(2026, 12, 1));
        s.setInstrumentCount(0);
        s.setTotalBars(0);
        s.setSha256("a".repeat(64));
        s.setInstrumentsJson("[]");
        snapshot = snapshots.saveAndFlush(s);
        admin = new User();
        admin.setId(1L);
        admin.setEmail("admin@test.local");
        admin.setRole(Role.ADMIN);

        // CSV invente, fins de ligne Windows comme a l'export : l'empreinte porte sur les lignes jointes par "\n"
        List<String> lines = List.of("id,label", "AAA:RSI:2020-01-03,1", "AAA:RSI:2020-02-03,0");
        Files.writeString(exportDir.resolve("research-dataset-" + tag + ".csv"), String.join("\r\n", lines) + "\r\n");
        csvSha = Hashing.sha256Hex(String.join("\n", lines) + "\n");
        writeDescription(csvSha);
    }

    private void writeDescription(String declaredSha) throws Exception {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", "meta-labeling-" + tag);
        d.put("snapshotId", snapshot.getId());
        d.put("snapshotName", snapshot.getName());
        d.put("snapshotSha256", snapshot.getSha256());
        d.put("featureVersion", ResearchFeatures.VERSION);
        d.put("datasetSha256", declaredSha);
        d.put("csvFile", "research-dataset-" + tag + ".csv");
        d.put("rows", 2);
        d.put("columns", 2);
        d.put("labeling", Map.of("label", "1 si gagnant"));
        d.put("countsByBlock", List.of(Map.of("block", "TRAIN", "examples", 2)));
        d.put("generatedAt", "2026-12-03T19:51:12");
        Files.writeString(exportDir.resolve("research-dataset-" + tag + ".json"), JSON.writeValueAsString(d));
    }

    private DatasetView registerDataset() {
        return registry.registerDataset(new RegisterDatasetRequest("research-dataset-" + tag + ".json"), admin);
    }

    /** Fiche, metriques et fichier joblib d'un modele invente, dans un sous-dossier. */
    private void writeModel(String datasetSha, String joblibContent) throws Exception {
        Path dir = Files.createDirectories(exportDir.resolve("model-" + tag));
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", "meta-labeling-" + tag);
        card.put("createdAt", "2026-12-03T20:43:06");
        card.put("dataset", Map.of("sha256", datasetSha));
        card.put("models", Map.of("randomForest", Map.of("n_estimators", 500, "random_state", 42)));
        card.put("threshold", Map.of("values", Map.of("Random Forest", Map.of("threshold", 0.2951401733680518))));
        Files.writeString(dir.resolve("model_card.json"), JSON.writeValueAsString(card));
        Files.writeString(dir.resolve("metrics.json"), "{\"datasetSha256\":\"" + datasetSha + "\",\"auc\":0.63}");
        Files.write(dir.resolve("model.joblib"), joblibContent.getBytes(StandardCharsets.UTF_8));
    }

    /** Fiche au format de la phase 5 (holdout.py) : type, parametres et seuil donnes directement. */
    private void writeNewModel(String type, Object threshold) throws Exception {
        Path dir = Files.createDirectories(exportDir.resolve("model-" + tag));
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", "test-etendu-v1-lr_C1.0_v2-" + tag);
        card.put("approach", "lr_C1.0_v2");
        card.put("modelType", type);
        card.put("params", Map.of("C", 1.0, "max_iter", 5000));
        card.put("threshold", threshold);
        card.put("dataset", Map.of("sha256", csvSha));
        Files.writeString(dir.resolve("model_card.json"), JSON.writeValueAsString(card));
        Files.writeString(dir.resolve("metrics.json"), "{\"datasetSha256\":\"" + csvSha + "\",\"trainRows\":2}");
        Files.write(dir.resolve("model.joblib"), ("modele invente " + tag).getBytes(StandardCharsets.UTF_8));
    }

    private ModelDetail registerModel() {
        return registry.registerModel(new RegisterModelRequest("model-" + tag + "/model_card.json"), admin);
    }

    // ----- jeux de donnees -----

    @Test
    void aDatasetIsRegisteredWithRelativePaths() {
        DatasetView d = registerDataset();

        assertEquals("meta-labeling-" + tag, d.name());
        assertEquals(snapshot.getId(), d.snapshotId());
        assertEquals(csvSha, d.sha256());
        assertEquals(ResearchFeatures.VERSION, d.featureVersion());
        assertEquals("research-dataset-" + tag + ".csv", d.csvFile(), "relatif au dossier d'export");
        assertEquals("research-dataset-" + tag + ".json", d.descriptionFile());
        assertEquals(LocalDateTime.of(2026, 12, 3, 19, 51, 12), d.generatedAt());
        assertEquals("admin@test.local", d.registeredByEmail());
        assertEquals("TRAIN", d.counts().get(0).path("block").asString());
        assertFalse(d.csvFile().contains(exportDir.toString()));
    }

    @Test
    void aCsvWhoseHashChangedIsRefused() throws Exception {
        writeDescription("b".repeat(64));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::registerDataset);
        assertTrue(e.getMessage().contains("empreinte"), e.getMessage());
    }

    @Test
    void aFileOutsideTheExportFolderIsRefused() throws Exception {
        Path outside = exportDir.getParent().resolve("dehors-" + tag + ".json");
        Files.writeString(outside, "{}");
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> registry.registerDataset(new RegisterDatasetRequest("../dehors-" + tag + ".json"), admin));
            assertThrows(IllegalArgumentException.class,
                    () -> registry.registerDataset(new RegisterDatasetRequest(outside.toString()), admin));
            assertThrows(NotFoundException.class,
                    () -> registry.registerDataset(new RegisterDatasetRequest("absent.json"), admin));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void aDatasetIsRegisteredOnlyOnce() {
        registerDataset();
        assertThrows(ResearchConflictException.class, this::registerDataset);
    }

    // ----- modeles -----

    @Test
    void aModelIsRegisteredFromItsCardWhenItsDatasetIsKnown() throws Exception {
        DatasetView d = registerDataset();
        writeModel(csvSha, "modele invente " + tag);

        ModelDetail m = registerModel();

        assertEquals(d.id(), m.model().datasetId());
        assertEquals(ResearchModelType.RANDOM_FOREST, m.model().modelType());
        assertEquals(0.2951401733680518, m.model().threshold());
        assertEquals(500, m.model().params().path("n_estimators").asInt());
        assertEquals("model-" + tag + "/model.joblib", m.model().joblibFile(), "relatif, avec des /");
        assertEquals(Hashing.sha256Hex("modele invente " + tag), m.model().joblibSha256());
        assertEquals(0.63, m.metrics().path("auc").asDouble());
        assertEquals(LocalDateTime.of(2026, 12, 3, 20, 43, 6), m.model().trainedAt());
        assertThrows(ResearchConflictException.class, this::registerModel, "meme fichier joblib : deja enregistre");
    }

    @Test
    void aNewCardGivesTheTypeTheParametersAndTheThreshold() throws Exception {
        DatasetView d = registerDataset();
        writeNewModel("LOGISTIC_REGRESSION", 0.4377);

        ModelDetail m = registerModel();

        assertEquals(d.id(), m.model().datasetId());
        assertEquals(ResearchModelType.LOGISTIC_REGRESSION, m.model().modelType());
        assertEquals(0.4377, m.model().threshold());
        assertEquals(1.0, m.model().params().path("C").asDouble());
        assertEquals(5000, m.model().params().path("max_iter").asInt());
        assertEquals(null, m.model().trainedAt(), "la fiche de la phase 5 ne porte pas de date");
        assertEquals(2, m.metrics().path("trainRows").asInt());
    }

    @Test
    void theNewModelTypesAreKnownAndAnUnknownTypeIsRefused() throws Exception {
        assertEquals(List.of(ResearchModelType.RANDOM_FOREST, ResearchModelType.LOGISTIC_REGRESSION,
                ResearchModelType.HIST_GRADIENT_BOOSTING), List.of(ResearchModelType.values()));
        registerDataset();
        writeNewModel("HIST_GRADIENT_BOOSTING", null);
        ModelDetail m = registerModel();
        assertEquals(ResearchModelType.HIST_GRADIENT_BOOSTING, m.model().modelType());
        assertEquals(null, m.model().threshold(), "seuil null : aucun seuil");

        tag = tag + "b";
        writeNewModel("XGBOOST", 0.5);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::registerModel);
        assertTrue(e.getMessage().contains("Type de modèle inconnu"), e.getMessage());
        writeNewModel("LOGISTIC_REGRESSION", "0,5");
        e = assertThrows(IllegalArgumentException.class, this::registerModel);
        assertTrue(e.getMessage().contains("threshold"), e.getMessage());
    }

    // ----- statut (phase 6) -----

    @Test
    void aModelWithoutStatusKeepsEmptyStatusFields() throws Exception {
        registerDataset();
        writeModel(csvSha, "modele invente " + tag);
        ModelDetail m = registerModel();
        assertEquals(null, m.model().status());
        assertEquals(null, m.model().statusLabel());
        assertEquals(null, m.model().statusNote());
        assertEquals(Hashing.sha256Hex(Files.readString(exportDir.resolve("model-" + tag + "/model_card.json"))),
                m.model().modelCardSha256());
    }

    @Test
    void aStatusAndANoteAreStoredAndShownAndTheModelIsFoundByItsCardHash() throws Exception {
        registerDataset();
        writeNewModel("LOGISTIC_REGRESSION", 0.40893516099390276);
        ModelDetail m = registry.registerModel(new RegisterModelRequest("model-" + tag + "/model_card.json",
                ResearchModelStatus.EXPLORATORY, "  voir le test de la phase 5  "), admin);
        assertEquals(ResearchModelStatus.EXPLORATORY, m.model().status());
        assertEquals("exploratoire, non validé par un test propre", m.model().statusLabel());
        assertEquals("voir le test de la phase 5", m.model().statusNote(), "espaces autour retires");
        em.flush();
        em.clear();

        String cardSha = ResearchExportFiles.fileSha256(exportDir.resolve("model-" + tag + "/model_card.json"));
        assertEquals(cardSha, m.model().modelCardSha256(), "empreinte du texte = empreinte des octets du fichier");
        ResearchRegistryService.ModelView found = registry.modelByCardSha256(cardSha).orElseThrow();
        assertEquals(m.model().id(), found.id());
        assertEquals(ResearchModelStatus.EXPLORATORY, found.status());
        assertTrue(registry.models().stream().anyMatch(v -> v.id().equals(m.model().id())
                && v.status() == ResearchModelStatus.EXPLORATORY && "voir le test de la phase 5".equals(v.statusNote())));
        assertTrue(registry.modelByCardSha256("0".repeat(64)).isEmpty());
        assertTrue(registry.modelByCardSha256(null).isEmpty());
    }

    @Test
    void aNoteWithoutStatusOrTooLongIsRefusedAndABlankNoteIsEmpty() throws Exception {
        registerDataset();
        writeNewModel("LOGISTIC_REGRESSION", 0.4);
        String card = "model-" + tag + "/model_card.json";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> registry.registerModel(new RegisterModelRequest(card, null, "une note"), admin));
        assertTrue(e.getMessage().contains("sans statut"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> registry.registerModel(new RegisterModelRequest(card,
                ResearchModelStatus.EXPLORATORY, "x".repeat(1001)), admin));
        assertTrue(e.getMessage().contains("1001 caractères"), e.getMessage());
        assertEquals(0, models.findByDataset_Snapshot(snapshot).size(), "rien d'enregistre apres un refus");

        ModelDetail m = registry.registerModel(new RegisterModelRequest(card, ResearchModelStatus.EXPLORATORY, "   "),
                admin);
        assertEquals(null, m.model().statusNote());
    }

    @Test
    void anOldCardIsReadAsBefore() throws Exception {
        writeModel(csvSha, "modele invente " + tag);
        JsonNode card = JSON.readTree(Files.readString(exportDir.resolve("model-" + tag + "/model_card.json")));
        ResearchRegistryService.CardModel read = ResearchRegistryService.cardModel(card);
        assertEquals(ResearchModelType.RANDOM_FOREST, read.type());
        assertEquals(500, read.params().path("n_estimators").asInt());
        assertEquals(0.2951401733680518, read.threshold());
    }

    @Test
    void aModelWhoseDatasetIsNotRegisteredIsRefused() throws Exception {
        writeModel(csvSha, "modele invente " + tag);                    // le jeu n'est pas enregistre
        ResearchConflictException e = assertThrows(ResearchConflictException.class, this::registerModel);
        assertTrue(e.getMessage().contains("enregistrez d'abord son jeu de données"), e.getMessage());
        assertEquals(0, models.findByDataset_Snapshot(snapshot).size());
    }

    // ----- instantane utilise -----

    @Test
    void aSnapshotUsedByADatasetOrAModelCannotBeDeleted() throws Exception {
        registerDataset();
        writeModel(csvSha, "modele invente " + tag);
        registerModel();
        em.flush();

        ResearchSnapshotService snapshotService = new ResearchSnapshotService(instruments, bars, snapshots,
                snapshotBars, new ResearchQualityService(instruments, bars, marketSeries),
                mock(ResearchImportService.class),
                List.of(new ResearchRegistryUsages.DatasetUsage(datasets), new ResearchRegistryUsages.ModelUsage(models)),
                JSON);

        ResearchConflictException e = assertThrows(ResearchConflictException.class,
                () -> snapshotService.delete(snapshot.getId()));
        assertTrue(e.getMessage().contains("jeu de données « meta-labeling-" + tag + " »"), e.getMessage());
        assertTrue(e.getMessage().contains("modèle « meta-labeling-" + tag + " »"), e.getMessage());
        assertTrue(snapshots.findById(snapshot.getId()).isPresent());
    }
}
