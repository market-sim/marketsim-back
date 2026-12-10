package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.ResearchCategory;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService.Row;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchExportFiles;
import tn.esprit.marketsim.analysis.research.ResearchModelStatus;
import tn.esprit.marketsim.analysis.research.ResearchModelType;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.DatasetView;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.ModelView;
import tools.jackson.databind.json.JsonMapper;

/**
 * Etat du service IA et controle de parite, avec un client simule (aucun service lance) et des fichiers de test
 * synthetiques dans un dossier d'export temporaire (description du test, predictions.csv, CSV du jeu de donnees).
 */
class IaServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final double THRESHOLD = 0.40893516099390276;
    private static final List<String> COLUMNS = ResearchDatasetService.featureColumns();

    @TempDir
    Path exportDir;

    private IaServiceClient client;
    private ResearchRegistryService registry;
    private ResearchDatasetService datasets;
    private IaService service;
    private List<Row> rows;
    private List<double[]> frozen;          // probabilite figee de chaque ligne

    @BeforeEach
    void setUp() {
        client = mock(IaServiceClient.class);
        registry = mock(ResearchRegistryService.class);
        datasets = mock(ResearchDatasetService.class);
        when(client.baseUrl()).thenReturn("http://127.0.0.1:8093/");
        service = new IaService(client, registry, datasets, JSON, exportDir.toString());
    }

    private static IaApi.Status status() {
        return new IaApi.Status("EXPLORATORY", "exploratoire, non validé par un test propre", "…", null);
    }

    private static IaApi.Version version() {
        return new IaApi.Version("test-etendu-v1-lr_C1.0_v1", "lr_C1.0_v1", "m3-features-v1", "carte", "joblib");
    }

    private static IaApi.Health health() {
        return new IaApi.Health("UP", "module3-ia", "2026-12-10", status(), version(), Map.of(), "…", true);
    }

    private static IaApi.ModelInfo model(List<String> columns) {
        List<IaApi.Variable> variables = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            variables.add(new IaApi.Variable(i, columns.get(i), i < 15 ? "numérique" : "indicatrice 0/1", false, false));
        }
        return new IaApi.ModelInfo(status(), version(), Map.of(), THRESHOLD, "…", "…", 5000, "m3-features-v1",
                variables, List.of(), null, null);
    }

    private static ModelView registered(ResearchModelStatus status, String joblib) {
        return new ModelView(48L, "test-etendu-v1-lr_C1.0_v1", 30L, "meta-labeling-all-pilote-v1", "33b2ff82",
                ResearchModelType.LOGISTIC_REGRESSION, null, THRESHOLD, "test-etendu-v1/frozen/lr_C1.0_v1/model.joblib",
                joblib, "carte", status, status == null ? null : status.label(), "note", null, null, "admin");
    }

    // ----- etat -----

    @Test
    void statusSaysUnreachableWithoutAnError() {
        when(client.health()).thenThrow(new IaServiceUnavailableException(IaServiceClient.STOPPED));
        IaService.StatusView s = service.status();
        assertFalse(s.reachable());
        assertFalse(s.consistent());
        assertEquals(IaServiceClient.STOPPED, s.message());
        assertNull(s.health());
    }

    @Test
    void statusFindsTheModelByItsCardHashAndChecksTheStatus() {
        when(client.health()).thenReturn(health());
        when(client.model()).thenReturn(model(COLUMNS));
        when(registry.modelByCardSha256("carte")).thenReturn(Optional.of(registered(ResearchModelStatus.EXPLORATORY,
                "joblib")));
        IaService.StatusView s = service.status();
        assertTrue(s.reachable() && s.consistent() && s.variablesMatch());
        assertEquals(48L, s.registry().modelId());
        assertTrue(s.message().contains("statut EXPLORATORY concordant"), s.message());
    }

    @Test
    void statusReportsAnUnregisteredModelOrAStatusMismatch() {
        when(client.health()).thenReturn(health());
        when(client.model()).thenReturn(model(COLUMNS));
        when(registry.modelByCardSha256("carte")).thenReturn(Optional.empty());
        IaService.StatusView s = service.status();
        assertTrue(s.reachable());
        assertFalse(s.consistent() || s.registry().found());
        assertTrue(s.message().contains("n'est pas enregistré"), s.message());

        when(registry.modelByCardSha256("carte")).thenReturn(Optional.of(registered(null, "autre")));
        s = service.status();
        assertFalse(s.consistent() || s.registry().statusMatches() || s.registry().joblibMatches());

        when(client.model()).thenReturn(model(COLUMNS.subList(0, 23)));
        when(registry.modelByCardSha256("carte")).thenReturn(Optional.of(registered(ResearchModelStatus.EXPLORATORY,
                "joblib")));
        s = service.status();
        assertFalse(s.consistent() || s.variablesMatch());
    }

    // ----- parite -----

    private static Row row(int i) {
        double[] f = new double[15];
        for (int k = 0; k < 15; k++) {
            f[k] = (i + 1) * 0.1 + k / 7.0;
        }
        f[4] = i % 3 == 0 ? Double.NaN : f[4];                          // dist_sma_200 parfois absente
        StrategyType s = StrategyType.values()[i % 5];
        LocalDate entry = LocalDate.of(2021, 1, 4).plusDays(i);
        return new Row("X" + i + ":" + s.name() + ":" + entry, "X" + i, ResearchCategory.ETF, s, entry.minusDays(1),
                entry, entry.plusDays(5), Assignment.TEST, null, 1.0, f, i % 2, 0.01, 1.0);
    }

    /** 12 trades : description du test, predictions.csv (10 du bloc principal, 2 d'un autre bloc), CSV du jeu. */
    private void writeTestFiles() throws Exception {
        rows = new ArrayList<>();
        frozen = new ArrayList<>();
        StringBuilder csv = new StringBuilder("id,symbol,weight," + String.join(",", COLUMNS) + ",label\n");
        StringBuilder pred = new StringBuilder("block,id,label,p_lr_C1.0_v1,accepted_lr_C1.0_v1,p_lr_C1.0_v2\n");
        for (int i = 0; i < 12; i++) {
            Row r = row(i);
            rows.add(r);
            List<String> cells = new ArrayList<>(List.of(r.id(), r.symbol(), "1.0"));
            ResearchDatasetService.modelFeatures(r).values().forEach(v -> cells.add(v == null ? ""
                    : v == 1.0 || v == 0.0 ? String.valueOf(v.intValue()) : Double.toString(v)));
            cells.add("0");
            csv.append(String.join(",", cells)).append('\n');
            double p = 0.3 + i * 0.03;
            frozen.add(new double[] {p});
            pred.append(i < 10 ? "principal" : "secondaire").append(',').append(r.id()).append(",1,")
                    .append(Double.toString(p)).append(',').append(p >= THRESHOLD).append(",0.5\n");
        }
        Files.writeString(exportDir.resolve("research-dataset-all-test.csv"), csv, StandardCharsets.UTF_8);
        Path testDir = Files.createDirectories(exportDir.resolve("test-etendu-v1/test"));
        Files.writeString(testDir.resolve("predictions.csv"), pred, StandardCharsets.UTF_8);
        String csvSha = ResearchExportFiles.csvSha256(exportDir.resolve("research-dataset-all-test.csv"));
        String predSha = ResearchExportFiles.csvSha256(testDir.resolve("predictions.csv"));
        Files.writeString(testDir.resolve("description.json"), "{\"inputs\":{\"dataset\":{\"sha256\":\"" + csvSha
                + "\"}},\"outputs\":{\"predictions.csv\":\"" + predSha + "\"}}", StandardCharsets.UTF_8);
        when(registry.datasets()).thenReturn(List.of(new DatasetView(47L, "meta-labeling-all-test", 245L, "test",
                "m3-features-v1", csvSha, 12, 40, null, null, "research-dataset-all-test.csv",
                "research-dataset-all-test.json", null, null, "admin")));
        when(datasets.allClosedRows(245L)).thenReturn(rows);
        when(client.model()).thenReturn(model(COLUMNS));
    }

    /** Le faux service renvoie la probabilite figee, decalee de gap pour la ligne `shifted`. */
    private void serviceAnswers(double gap, int shifted) {
        when(client.predict(anyList())).thenAnswer(inv -> {
            List<IaApi.Signal> signals = inv.getArgument(0);
            List<IaApi.Prediction> out = new ArrayList<>();
            for (IaApi.Signal s : signals) {
                int i = rows.stream().map(Row::id).toList().indexOf(s.id());
                assertEquals(ResearchDatasetService.modelFeatures(rows.get(i)), s.features());
                double p = frozen.get(i)[0] + (i == shifted ? gap : 0);
                out.add(new IaApi.Prediction(s.id(), p, p >= THRESHOLD ? "ACCEPTER" : "IGNORER", p >= THRESHOLD));
            }
            return new IaApi.PredictResponse("EXPLORATORY", "…", version(), THRESHOLD, out.size(), out);
        });
    }

    @Test
    void parityPassesWithIdenticalFeaturesAndATinyGap() throws Exception {
        writeTestFiles();
        serviceAnswers(2.220446049250313e-16, 2);
        IaService.ParityReport r = service.parityCheck(new IaService.ParityRequest(null, true, null));
        assertEquals(10, r.principalBlock());
        assertEquals(10, r.checked());
        assertEquals(240, r.featureValuesCompared());
        assertEquals(0, r.featureMismatches());
        assertEquals(9, r.identicalProbabilities());
        assertEquals(2.220446049250313e-16, r.maxProbabilityGap(), 1e-30);
        assertEquals(0, r.decisionMismatches());
        assertTrue(r.passed(), r.conclusion());
        assertEquals(47L, r.datasetId());
        assertEquals("EXPLORATORY", r.status());
    }

    @Test
    void parityFailsOnAChangedDecisionOrAChangedFeature() throws Exception {
        writeTestFiles();
        // ligne 4 : p = 0.42 >= seuil ; -0.02 la fait passer sous le seuil
        serviceAnswers(-0.02, 4);
        IaService.ParityReport r = service.parityCheck(new IaService.ParityRequest(null, true, null));
        assertFalse(r.passed());
        assertEquals(1, r.decisionMismatches());

        serviceAnswers(0, -1);
        double[] f = rows.get(1).features().clone();
        f[0] = Math.nextUp(f[0]);                                        // un seul bit de difference
        Row changed = rows.get(1);
        rows.set(1, new Row(changed.id(), changed.symbol(), changed.category(), changed.strategy(),
                changed.signalDate(), changed.entryDate(), changed.exitDate(), changed.assignment(),
                changed.exclusion(), changed.weight(), f, changed.label(), changed.returnRate(), changed.pnl()));
        r = service.parityCheck(new IaService.ParityRequest(null, true, null));
        assertFalse(r.passed());
        assertEquals(1, r.featureMismatches());
        assertTrue(r.featureMismatchExamples().get(0).contains("rsi_14"), r.featureMismatchExamples().toString());
    }

    @Test
    void paritySamplesEvenlySpacedTradesAndRefusesAChangedPredictionsFile() throws Exception {
        writeTestFiles();
        serviceAnswers(0, -1);
        IaService.ParityReport r = service.parityCheck(new IaService.ParityRequest(4, false, null));
        assertEquals(4, r.checked());
        assertTrue(r.passed());
        assertEquals(List.of(0, 3, 6, 9), IaService.select(IaService.principal(ResearchExportFiles.lines(
                exportDir.resolve("test-etendu-v1/test/predictions.csv"))), 4).stream()
                .map(f -> Integer.parseInt(f.id().substring(1, f.id().indexOf(':')))).toList());
        assertThrows(IllegalArgumentException.class,
                () -> service.parityCheck(new IaService.ParityRequest(0, false, null)));

        Path pred = exportDir.resolve("test-etendu-v1/test/predictions.csv");
        Files.writeString(pred, Files.readString(pred).replace("0.5\n", "0.6\n"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.parityCheck(new IaService.ParityRequest(null, true, null)));
        assertTrue(e.getMessage().startsWith("predictions.csv a changé"), e.getMessage());
    }

    @Test
    void parityStopsWhenTheServiceVariablesDiffer() throws Exception {
        writeTestFiles();
        List<String> swapped = new ArrayList<>(COLUMNS);
        java.util.Collections.swap(swapped, 0, 1);                       // meme ensemble, ordre different
        when(client.model()).thenReturn(model(swapped));
        assertThrows(tn.esprit.marketsim.analysis.research.ResearchConflictException.class,
                () -> service.parityCheck(new IaService.ParityRequest(null, true, null)));
    }
}
