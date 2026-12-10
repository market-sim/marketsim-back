package tn.esprit.marketsim.analysis.research.ai;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import tn.esprit.marketsim.analysis.research.ResearchConflictException;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService.Row;
import tn.esprit.marketsim.analysis.research.ResearchExportFiles;
import tn.esprit.marketsim.analysis.research.ResearchModelStatus;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.DatasetView;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.ModelView;
import tn.esprit.marketsim.common.NotFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, service IA (phase 6) : etat du service Python, fiche du modele servi et controle de parite.
 *
 * <ul>
 *   <li>Le service s'identifie par l'empreinte de la fiche de son modele ({@code modelCardSha256}) : le modele est
 *       retrouve dans le registre par cette empreinte, jamais par un id ecrit en dur (les id changent d'une base a
 *       l'autre). Le statut du registre doit concorder avec celui du service.</li>
 *   <li>Parite : pour des trades du bloc principal du test de la phase 5, les variables sont recalculees en Java par
 *       le meme calcul que l'export du jeu de donnees ({@link ResearchDatasetService#allClosedRows}), comparees au bit
 *       pres au CSV exporte, envoyees a /predict, et les probabilites comparees aux predictions figees du test.
 *       Critere : decisions identiques a 100 %, ecart de probabilite inferieur ou egal a 1e-15, variables identiques.</li>
 * </ul>
 */
@Service
public class IaService {

    static final String DEFAULT_TEST_DIRECTORY = "test-etendu-v1/test";
    static final String APPROACH = "lr_C1.0_v1";
    static final String PRINCIPAL = "principal";
    static final double MAX_GAP = 1e-15;
    static final int DEFAULT_ROWS = 200;
    static final int BATCH = 1000;
    static final int MAX_EXAMPLES = 20;
    static final String CRITERION = "décisions identiques à 100 %, écart de probabilité ≤ 1e-15, variables Java "
            + "identiques au bit près à celles du CSV exporté";

    private final IaServiceClient client;
    private final ResearchRegistryService registry;
    private final ResearchDatasetService datasets;
    private final ResearchExportFiles files;
    private final JsonMapper json;

    public IaService(IaServiceClient client, ResearchRegistryService registry, ResearchDatasetService datasets,
                     JsonMapper json,
                     @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}") String exportDir) {
        this.client = client;
        this.registry = registry;
        this.datasets = datasets;
        this.json = json;
        this.files = new ResearchExportFiles(exportDir);
    }

    // ----- etat -----

    /** Modele du registre qui correspond au modele servi (retrouve par l'empreinte de sa fiche). */
    public record RegistryCheck(boolean found, Long modelId, String name, ResearchModelStatus registryStatus,
                                String serviceStatus, boolean statusMatches, boolean joblibMatches, String message) {
    }

    /**
     * Etat du service : toujours renvoye (200), {@code reachable} dit s'il repond. {@code consistent} : joignable,
     * variables identiques a m3-features-v1, modele enregistre avec le meme joblib et le meme statut.
     */
    public record StatusView(boolean reachable, boolean consistent, String baseUrl, String message,
                             IaApi.Health health, Boolean variablesMatch, RegistryCheck registry) {
    }

    public StatusView status() {
        IaApi.Health health;
        IaApi.ModelInfo model;
        try {
            health = client.health();
            model = client.model();
        } catch (IaServiceUnavailableException e) {
            return new StatusView(false, false, client.baseUrl(), e.getMessage(), null, null, null);
        }
        boolean variablesMatch = variableNames(model).equals(ResearchDatasetService.featureColumns());
        RegistryCheck check = registryCheck(health);
        boolean consistent = variablesMatch && check.found() && check.statusMatches() && check.joblibMatches();
        String message = consistent
                ? "Service IA joignable ; modèle « " + check.name() + " » enregistré (id " + check.modelId()
                        + "), statut " + check.serviceStatus() + " concordant : " + health.status().label() + "."
                : "Service IA joignable, mais incohérent : "
                        + (variablesMatch ? "" : "variables différentes de m3-features-v1 ; ") + check.message();
        return new StatusView(true, consistent, client.baseUrl(), message, health, variablesMatch, check);
    }

    RegistryCheck registryCheck(IaApi.Health health) {
        String cardSha = health.model() == null ? null : health.model().modelCardSha256();
        String serviceStatus = health.status() == null ? null : health.status().code();
        Optional<ModelView> found = registry.modelByCardSha256(cardSha);
        if (found.isEmpty()) {
            return new RegistryCheck(false, null, null, null, serviceStatus, false, false, "le modèle servi (fiche "
                    + cardSha + ") n'est pas enregistré : enregistrez-le par POST /api/analysis/admin/research/models "
                    + "avec sa fiche, son statut et sa note.");
        }
        ModelView m = found.get();
        boolean statusMatches = m.status() != null && m.status().name().equals(serviceStatus);
        boolean joblibMatches = Objects.equals(m.joblibSha256(), health.model().joblibSha256());
        List<String> problems = new ArrayList<>();
        if (!statusMatches) {
            problems.add("statut du registre " + m.status() + " différent de celui du service " + serviceStatus);
        }
        if (!joblibMatches) {
            problems.add("joblib du registre différent de celui du service");
        }
        String message = problems.isEmpty() ? "modèle enregistré (id " + m.id() + "), statut et joblib concordants"
                : String.join(" ; ", problems) + " (modèle id " + m.id() + ")";
        return new RegistryCheck(true, m.id(), m.name(), m.status(), serviceStatus, statusMatches, joblibMatches,
                message);
    }

    // ----- fiche -----

    /** Fiche du modele servie par le service (GET /model, relayee telle quelle). */
    public IaApi.ModelInfo model() {
        return client.model();
    }

    // ----- parite -----

    /**
     * @param rows          nombre de trades du bloc principal (regulierement espaces), 200 par defaut
     * @param all           tous les trades du bloc principal
     * @param testDirectory dossier du test de la phase 5, relatif au dossier d'export (test-etendu-v1/test par defaut)
     */
    public record ParityRequest(Integer rows, Boolean all, String testDirectory) {
    }

    public record ParityReport(String testDirectory, String predictionsSha256, Long datasetId, String datasetName,
                               Long snapshotId, int principalBlock, int checked, int featureValuesCompared,
                               int featureMismatches, int tradesWithFeatureMismatch,
                               List<String> featureMismatchExamples, int identicalProbabilities,
                               double maxProbabilityGap, int decisionMismatches, double minDistanceToThreshold,
                               double threshold, boolean passed, String criterion, String conclusion,
                               IaApi.Version model, String status, String statusLabel, long durationMs) {
    }

    /** Prediction figee d'un trade du test (colonne v1 de predictions.csv). */
    record Frozen(String id, double probability, boolean accepted) {
    }

    public ParityReport parityCheck(ParityRequest request) {
        long started = System.currentTimeMillis();
        ParityRequest req = request == null ? new ParityRequest(null, null, null) : request;
        String dir = req.testDirectory() == null || req.testDirectory().isBlank() ? DEFAULT_TEST_DIRECTORY
                : req.testDirectory().strip();

        // ---- entrees du test, verifiees par empreinte ----
        JsonNode description = readJson(files.inExportDir(dir + "/description.json"));
        Path predictionsPath = files.inExportDir(dir + "/predictions.csv");
        String predictionsSha = ResearchExportFiles.csvSha256(predictionsPath);
        String expected = description.path("outputs").path("predictions.csv").asString("");
        if (!predictionsSha.equals(expected)) {
            throw new IllegalArgumentException("predictions.csv a changé depuis le test (empreinte " + predictionsSha
                    + ", attendue " + expected + ").");
        }
        String datasetSha = description.path("inputs").path("dataset").path("sha256").asString("");
        DatasetView dataset = registry.datasets().stream().filter(d -> d.sha256().equals(datasetSha)).findFirst()
                .orElseThrow(() -> new NotFoundException("Le jeu de données du test (empreinte " + datasetSha
                        + ") n'est pas enregistré dans le registre."));
        Path csvPath = files.inExportDir(dataset.csvFile());
        List<String> csv = ResearchExportFiles.lines(csvPath);
        if (!ResearchExportFiles.csvSha256(csv).equals(dataset.sha256())) {
            throw new IllegalArgumentException("Le CSV du jeu « " + dataset.name() + " » a changé depuis son "
                    + "enregistrement.");
        }

        List<Frozen> principal = principal(ResearchExportFiles.lines(predictionsPath));
        List<Frozen> chosen = select(principal, Boolean.TRUE.equals(req.all()) ? principal.size()
                : req.rows() == null ? DEFAULT_ROWS : req.rows());

        // ---- variables : calcul Java (comme l'export) contre le CSV exporte ----
        List<String> columns = ResearchDatasetService.featureColumns();
        Set<String> ids = new HashSet<>();
        chosen.forEach(f -> ids.add(f.id()));
        Map<String, Map<String, Double>> fromCsv = csvFeatures(csv, columns, ids);
        Map<String, Row> javaRows = new HashMap<>();
        for (Row r : datasets.allClosedRows(dataset.snapshotId())) {
            if (ids.contains(r.id())) {
                javaRows.put(r.id(), r);
            }
        }
        FeatureComparison features = compareFeatures(chosen, javaRows, fromCsv, columns);

        // ---- probabilites : service contre predictions figees ----
        IaApi.ModelInfo model = client.model();
        if (!variableNames(model).equals(columns)) {
            throw new ResearchConflictException("Les variables du service IA ne sont pas celles de "
                    + "m3-features-v1 (ordre compris) : contrôle impossible.");
        }
        List<IaApi.Signal> signals = new ArrayList<>();
        for (Frozen f : chosen) {
            Row r = javaRows.get(f.id());
            if (r != null) {
                signals.add(new IaApi.Signal(f.id(), ResearchDatasetService.modelFeatures(r)));
            }
        }
        List<IaApi.Prediction> predictions = new ArrayList<>();
        int batch = Math.min(BATCH, Math.max(1, model.maxSignals()));
        for (int k = 0; k < signals.size(); k += batch) {
            predictions.addAll(client.predict(signals.subList(k, Math.min(signals.size(), k + batch))).results());
        }
        Map<String, IaApi.Prediction> byId = new HashMap<>();
        predictions.forEach(p -> byId.put(p.id(), p));
        int identical = 0;
        int decisionMismatches = 0;
        double maxGap = 0;
        double minDistance = Double.POSITIVE_INFINITY;
        for (Frozen f : chosen) {
            IaApi.Prediction p = byId.get(f.id());
            minDistance = Math.min(minDistance, Math.abs(f.probability() - model.threshold()));
            if (p == null) {
                decisionMismatches++;
                maxGap = Double.POSITIVE_INFINITY;
                continue;
            }
            if (Double.doubleToLongBits(p.probability()) == Double.doubleToLongBits(f.probability())) {
                identical++;
            }
            maxGap = Math.max(maxGap, Math.abs(p.probability() - f.probability()));
            if (p.accepted() != f.accepted()) {
                decisionMismatches++;
            }
        }
        boolean passed = features.mismatches() == 0 && decisionMismatches == 0 && maxGap <= MAX_GAP;
        String conclusion = (passed ? "Parité vérifiée" : "Parité NON vérifiée") + " sur " + chosen.size()
                + " trade(s) du bloc principal : variables identiques pour " + (chosen.size() - features.trades())
                + ", décisions identiques pour " + (chosen.size() - decisionMismatches) + ", " + identical
                + " probabilité(s) identique(s) au bit près, écart maximal " + maxGap + ".";
        return new ParityReport(dir, predictionsSha, dataset.id(), dataset.name(), dataset.snapshotId(),
                principal.size(), chosen.size(), features.compared(), features.mismatches(), features.trades(),
                features.examples(), identical, maxGap, decisionMismatches, minDistance, model.threshold(), passed,
                CRITERION, conclusion, model.version(), model.status().code(), model.status().label(),
                System.currentTimeMillis() - started);
    }

    /** Lignes du bloc principal de predictions.csv (id, probabilite et decision de v1), dans l'ordre du fichier. */
    static List<Frozen> principal(List<String> lines) {
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("predictions.csv est vide.");
        }
        List<String> header = List.of(lines.get(0).split(",", -1));
        int block = index(header, "block");
        int id = index(header, "id");
        int p = index(header, "p_" + APPROACH);
        int accepted = index(header, "accepted_" + APPROACH);
        List<Frozen> out = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            if (line.isEmpty()) {
                continue;
            }
            if (line.indexOf('"') >= 0) {
                throw new IllegalArgumentException("predictions.csv : ligne entre guillemets inattendue.");
            }
            String[] cells = line.split(",", -1);
            if (PRINCIPAL.equals(cells[block])) {
                out.add(new Frozen(cells[id], Double.parseDouble(cells[p]), "true".equals(cells[accepted])));
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("predictions.csv n'a aucune ligne du bloc principal.");
        }
        return out;
    }

    /** n trades regulierement espaces (indices arrondis de i x (N - 1) / (n - 1)) ; tous si n >= N. */
    static List<Frozen> select(List<Frozen> all, int n) {
        if (n < 1) {
            throw new IllegalArgumentException("Nombre de trades invalide : " + n + " (au moins 1).");
        }
        if (n >= all.size()) {
            return all;
        }
        TreeSet<Integer> keep = new TreeSet<>();
        for (int i = 0; i < n; i++) {
            keep.add(n == 1 ? 0 : (int) Math.round((double) i * (all.size() - 1) / (n - 1)));
        }
        return keep.stream().map(all::get).toList();
    }

    /** Variables des trades demandes, lues dans le CSV exporte (cellule vide = null). */
    static Map<String, Map<String, Double>> csvFeatures(List<String> csv, List<String> columns, Set<String> ids) {
        List<String> header = List.of(csv.get(0).split(",", -1));
        int id = index(header, "id");
        int[] at = columns.stream().mapToInt(c -> index(header, c)).toArray();
        Map<String, Map<String, Double>> out = new HashMap<>();
        for (String line : csv.subList(1, csv.size())) {
            String[] cells = line.split(",", -1);
            if (!ids.contains(cells[id])) {
                continue;
            }
            Map<String, Double> values = new java.util.LinkedHashMap<>();
            for (int k = 0; k < at.length; k++) {
                String cell = cells[at[k]];
                values.put(columns.get(k), cell.isEmpty() ? null : Double.valueOf(cell));
            }
            out.put(cells[id], values);
        }
        return out;
    }

    record FeatureComparison(int compared, int mismatches, int trades, List<String> examples) {
    }

    /** Comparaison au bit pres ({@link Double#equals}) des variables Java et CSV ; null = valeur absente des deux cotes. */
    static FeatureComparison compareFeatures(List<Frozen> chosen, Map<String, Row> javaRows,
                                             Map<String, Map<String, Double>> fromCsv, List<String> columns) {
        int compared = 0;
        int mismatches = 0;
        int trades = 0;
        List<String> examples = new ArrayList<>();
        for (Frozen f : chosen) {
            Row r = javaRows.get(f.id());
            Map<String, Double> expected = fromCsv.get(f.id());
            if (r == null || expected == null) {
                trades++;
                mismatches += columns.size();
                if (examples.size() < MAX_EXAMPLES) {
                    examples.add(f.id() + " : trade absent " + (r == null ? "du calcul Java" : "du CSV exporté"));
                }
                continue;
            }
            Map<String, Double> actual = ResearchDatasetService.modelFeatures(r);
            boolean differs = false;
            for (String c : columns) {
                compared++;
                if (!Objects.equals(actual.get(c), expected.get(c))) {
                    mismatches++;
                    differs = true;
                    if (examples.size() < MAX_EXAMPLES) {
                        examples.add(f.id() + " : " + c + " Java " + actual.get(c) + ", CSV " + expected.get(c));
                    }
                }
            }
            if (differs) {
                trades++;
            }
        }
        return new FeatureComparison(compared, mismatches, trades, examples);
    }

    static List<String> variableNames(IaApi.ModelInfo model) {
        return model.variables() == null ? List.of() : model.variables().stream().map(IaApi.Variable::name).toList();
    }

    private static int index(List<String> header, String column) {
        int i = header.indexOf(column);
        if (i < 0) {
            throw new IllegalArgumentException("Colonne « " + column + " » absente du fichier.");
        }
        return i;
    }

    private JsonNode readJson(Path file) {
        try {
            return json.readTree(ResearchExportFiles.readText(file));
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Fichier JSON illisible : " + files.relative(file));
        }
    }
}
