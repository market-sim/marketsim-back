package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;

import tn.esprit.marketsim.analysis.research.ResearchDataset;
import tn.esprit.marketsim.analysis.research.ResearchDatasetRepository;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService;
import tn.esprit.marketsim.analysis.research.ResearchExportFiles;
import tn.esprit.marketsim.analysis.research.ResearchInstrumentRepository;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotBarRepository;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotRepository;
import tn.esprit.marketsim.analysis.research.SnapshotSeriesLoader;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.FilterData;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.ModelContext;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestParityService.DatasetRow;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestParityService.SymbolReport;
import tools.jackson.databind.JsonNode;

/**
 * Parite du backtest filtre sur les donnees REELLES du test de la phase 5 (instantane etendu-v1, instruments du bloc
 * principal XLK, EWJ, IEF et MCD, les 6 strategies, parametres et reglages de l'entrainement) :
 * <ul>
 *   <li>les trades du moteur SANS filtre sont ceux du jeu de donnees du test (retrouve par son empreinte) ;</li>
 *   <li>les variables preparees a chaque entree du bloc principal sont celles du CSV, au bit pres ;</li>
 *   <li>les entrees examinees depuis le debut du bloc principal sont exactement ses trades, et les decisions celles
 *       de la colonne v1 de {@code predictions.csv} ;</li>
 *   <li>regle du filtre et appels un par un = appels groupes.</li>
 * </ul>
 * Le service Python n'est pas lance : le faux client renvoie la probabilite figee du trade dont il recoit les
 * variables (le modele est une fonction des seules variables). Il ne la trouve que si les variables envoyees sont
 * exactement celles du test ; les autres signaux (avant 2021) recoivent 0,5. Le controle avec le vrai service est la
 * route {@code POST /api/analysis/admin/research/ai/backtest-parity}.
 *
 * <p>Sans les fichiers du test ou sans le jeu dans la base : ignore avec un message. MySQL demarre, lecture seule.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class AiBacktestParityRealDataTest {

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
    void filteredBacktestOfThePrincipalBlockMatchesTheDatasetAndTheFrozenPredictions() throws Exception {
        Path exportDir = exportDir();
        Path testDir = exportDir.resolve(IaService.DEFAULT_TEST_DIRECTORY);
        Path card = exportDir.resolve("test-etendu-v1/frozen/lr_C1.0_v1/model_card.json");
        assumeTrue(Files.isRegularFile(testDir.resolve("description.json")) && Files.isRegularFile(card),
                "Données réelles absentes (" + testDir + ") : test de parité du backtest filtré ignoré.");
        JsonNode description = FakeIaClient.JSON.readTree(Files.readString(testDir.resolve("description.json")));
        List<String> predictions = ResearchExportFiles.lines(testDir.resolve("predictions.csv"));
        assertEquals(description.path("outputs").path("predictions.csv").asString(),
                ResearchExportFiles.csvSha256(predictions), "predictions.csv est celui du test");
        String sha = description.path("inputs").path("dataset").path("sha256").asString("");
        Optional<ResearchDataset> found = datasets.findBySha256(sha);
        assumeTrue(found.isPresent(), "Jeu de données du test (empreinte " + sha + ") absent de cette base : test "
                + "ignoré.");
        ResearchDataset dataset = found.get();
        List<String> csv = ResearchExportFiles.lines(exportDir.resolve(dataset.getCsvFile()));
        assertEquals(sha, ResearchExportFiles.csvSha256(csv), "le CSV est celui du test");

        List<String> symbols = AiBacktestParityService.DEFAULT_SYMBOLS;
        LocalDate principalFrom = AiBacktestParityService.principalFrom(description);
        Map<String, List<DatasetRow>> rows = AiBacktestParityService.datasetRows(csv, new HashSet<>(symbols));
        Map<String, IaService.Frozen> principal = new HashMap<>();
        IaService.principal(predictions).forEach(f -> principal.put(f.id(), f));

        // faux client : probabilite figee retrouvee par les variables exactes du trade
        Map<List<Double>, Double> frozenByFeatures = new HashMap<>();
        rows.values().forEach(list -> list.forEach(r -> {
            IaService.Frozen f = principal.get(r.id());
            if (f != null) {
                frozenByFeatures.put(new ArrayList<>(r.features().values()), f.probability());
            }
        }));
        JsonNode modelCard = FakeIaClient.JSON.readTree(Files.readString(card));
        double threshold = modelCard.path("threshold").asDouble();
        IaApi.ModelInfo base = FakeIaClient.modelInfo(5000, List.of(), "2021-01-01");
        IaApi.ModelInfo info = new IaApi.ModelInfo(base.status(), base.version(), base.hashes(), threshold,
                base.decisionRule(), base.computation(), base.maxSignals(), base.featureVersion(), base.variables(),
                base.nullableVariables(), null, modelCard);
        FakeIaClient client = new FakeIaClient(info,
                f -> frozenByFeatures.getOrDefault(new ArrayList<>(f.values()), 0.5));
        ModelContext model = AiBacktestFilterService.context(info, null);
        assertEquals(LocalDate.of(2021, 1, 1), model.frontier(), "frontiere lue dans la fiche figee");

        AiBacktestFilterService filter = new AiBacktestFilterService(client, null, null,
                new SnapshotSeriesLoader(snapshots, snapshotBars, instruments, FakeIaClient.JSON), instruments);
        List<SymbolReport> reports = new ArrayList<>();
        for (String symbol : symbols) {
            FilterData data = filter.snapshotData(dataset.getSnapshot().getId(), symbol);
            reports.add(AiBacktestParityService.check(data, model, client, rows, principal, principalFrom, true, true)
                    .report());
        }
        int principalRows = 0;
        for (SymbolReport r : reports) {
            System.out.println("Parité du backtest filtré " + r.symbol() + " : " + r.engineTrades()
                    + " trades sans filtre / " + r.datasetRows() + " lignes du jeu, " + r.principalExamined()
                    + " entrées examinées depuis le " + principalFrom + " / " + r.principalRows()
                    + " trades du bloc principal, " + r.decisionMismatches() + " décision(s) différente(s), "
                    + r.featureValuesCompared() + " variables comparées, " + r.featureMismatches()
                    + " différence(s) ; exemples " + r.examples());
            assertEquals(List.of(), r.examples(), r.symbol());
            assertEquals(r.datasetRows(), r.engineTrades(), r.symbol());
            assertEquals(0, r.tradeMismatches(), r.symbol());
            assertEquals(r.principalRows(), r.principalExamined(), r.symbol());
            assertEquals(0, r.missingFromEngine() + r.extraInEngine(), r.symbol());
            assertEquals(r.principalRows(), r.decisionsCompared(), r.symbol());
            assertEquals(r.principalRows(), r.identicalProbabilities(), r.symbol() + " : chaque trade du bloc "
                    + "principal a recu sa probabilite figee, donc ses variables exactes");
            assertEquals(0, r.decisionMismatches(), r.symbol());
            assertEquals(0, r.featureMismatches(), r.symbol());
            assertEquals(r.principalRows() * 24, r.featureValuesCompared(), r.symbol());
            assertEquals(0, r.ruleMismatches(), r.symbol());
            assertEquals(6, r.oneAtATimeChecked(), r.symbol());
            assertEquals(0, r.oneAtATimeMismatches(), r.symbol());
            assertTrue(r.ignoredAllHistory() > 0 && r.acceptedAllHistory() > 0, r.symbol());
            principalRows += r.principalRows();
        }
        assertEquals(principalRows, principal.keySet().stream()
                .filter(id -> symbols.contains(id.substring(0, id.indexOf(':')))).count(),
                "tous les trades du bloc principal de ces instruments");
    }
}
