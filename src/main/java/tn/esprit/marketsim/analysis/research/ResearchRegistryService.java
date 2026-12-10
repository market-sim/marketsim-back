package tn.esprit.marketsim.analysis.research;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tn.esprit.marketsim.common.Hashing;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.User;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : enregistrement en base des jeux de donnees exportes et des modeles entraines
 * hors ligne, a partir de leurs fichiers (description JSON du jeu, {@code model_card.json} du modele).
 *
 * <ul>
 *   <li>Les fichiers ne sont lus que DANS le dossier d'export ({@code app.analysis.research.export-dir}) : un chemin
 *       qui en sort (absolu ailleurs, {@code ..}) est refuse. Une route ne doit pas pouvoir lire n'importe quel
 *       fichier du serveur.</li>
 *   <li>Les chemins enregistres sont RELATIFS a ce dossier : l'enregistrement reste valable sur une autre machine
 *       qui a les memes fichiers.</li>
 *   <li>Jeu de donnees : l'empreinte du CSV est recalculee et doit etre celle annoncee ; l'instantane d'origine doit
 *       exister avec la meme empreinte ; la version des variables doit etre connue.</li>
 *   <li>Modele : refuse si l'empreinte de son jeu de donnees ne correspond a aucun jeu enregistre ; le fichier
 *       joblib est identifie par son empreinte (pas deux enregistrements du meme fichier).</li>
 * </ul>
 */
@Service
public class ResearchRegistryService {

    static final String METRICS_FILE = "metrics.json";
    static final String JOBLIB_FILE = "model.joblib";
    static final String MAIN_MODEL = "Random Forest";
    static final int MAX_STATUS_NOTE = 1000;

    private final ResearchDatasetRepository datasets;
    private final ResearchModelRepository models;
    private final ResearchSnapshotRepository snapshots;
    private final JsonMapper json;
    private final ResearchExportFiles files;

    public ResearchRegistryService(ResearchDatasetRepository datasets, ResearchModelRepository models,
                                   ResearchSnapshotRepository snapshots, JsonMapper json,
                                   @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}")
                                   String exportDir) {
        this.datasets = datasets;
        this.models = models;
        this.snapshots = snapshots;
        this.json = json;
        this.files = new ResearchExportFiles(exportDir);
    }

    public record RegisterDatasetRequest(String descriptionFile) {
    }

    /**
     * @param status     statut du modele (facultatif, vide = non renseigne), ex. EXPLORATORY
     * @param statusNote precision sur le statut, 1 000 caracteres au plus (facultative ; refusee sans statut)
     */
    public record RegisterModelRequest(String modelCardFile, ResearchModelStatus status, String statusNote) {

        public RegisterModelRequest(String modelCardFile) {
            this(modelCardFile, null, null);
        }
    }

    public record DatasetView(Long id, String name, Long snapshotId, String snapshotName, String featureVersion,
                              String sha256, int rows, int columns, JsonNode labeling, JsonNode counts,
                              String csvFile, String descriptionFile, LocalDateTime generatedAt,
                              LocalDateTime registeredAt, String registeredByEmail) {
    }

    /**
     * {@code modelCardSha256} : empreinte SHA-256 de la fiche enregistree (octets du fichier lu), qui identifie le
     * modele d'une machine a l'autre (les id dependent de la base). {@code status}, {@code statusLabel},
     * {@code statusNote} : vides si non renseignes.
     */
    public record ModelView(Long id, String name, Long datasetId, String datasetName, String datasetSha256,
                            ResearchModelType modelType, JsonNode params, Double threshold, String joblibFile,
                            String joblibSha256, String modelCardSha256, ResearchModelStatus status,
                            String statusLabel, String statusNote, LocalDateTime trainedAt,
                            LocalDateTime registeredAt, String registeredByEmail) {
    }

    /** Modele avec ses metriques et sa fiche completes. */
    public record ModelDetail(ModelView model, JsonNode metrics, JsonNode modelCard) {
    }

    // ----- jeux de donnees -----

    /**
     * @param descriptionFile description JSON, relative au dossier d'export (ex. research-dataset-pilote-v1.json)
     * @throws IllegalArgumentException      chemin hors du dossier, empreinte differente, instantane different,
     *                                       version des variables inconnue (400)
     * @throws NotFoundException             fichier ou instantane introuvable (404)
     * @throws ResearchConflictException     jeu deja enregistre ou nom deja pris (409)
     */
    @Transactional
    public DatasetView registerDataset(RegisterDatasetRequest request, User admin) {
        Path descriptionPath = inExportDir(request == null ? null : request.descriptionFile());
        JsonNode d = readJson(descriptionPath);
        Path csvPath = inExportDir(relative(descriptionPath.resolveSibling(text(d, "csvFile"))));

        String declared = text(d, "datasetSha256");
        String actual = csvSha256(csvPath);
        if (!actual.equals(declared)) {
            throw new IllegalArgumentException("L'empreinte du CSV (" + actual + ") n'est pas celle annoncée dans la "
                    + "description (" + declared + ") : le fichier a changé depuis l'export.");
        }
        datasets.findBySha256(actual).ifPresent(existing -> {
            throw new ResearchConflictException("Ce jeu de données est déjà enregistré : « " + existing.getName()
                    + " » (id " + existing.getId() + ").");
        });
        ResearchSnapshot snapshot = snapshots.findById(d.path("snapshotId").asLong())
                .orElseThrow(() -> new NotFoundException("L'instantané " + d.path("snapshotId").asLong()
                        + " de ce jeu de données n'existe pas."));
        if (!snapshot.getSha256().equals(text(d, "snapshotSha256"))) {
            throw new IllegalArgumentException("L'instantané « " + snapshot.getName() + " » n'a pas l'empreinte "
                    + "annoncée par la description : ce jeu de données ne vient pas de lui.");
        }
        String version = featureVersion(d);
        String name = text(d, "name");
        if (datasets.existsByNameIgnoreCase(name)) {
            throw new ResearchConflictException("Un jeu de données porte déjà le nom « " + name + " ».");
        }

        ResearchDataset dataset = new ResearchDataset();
        dataset.setSnapshot(snapshot);
        dataset.setName(name);
        dataset.setFeatureVersion(version);
        dataset.setSha256(actual);
        dataset.setRows(d.path("rows").asInt());
        dataset.setColumns(d.path("columns").asInt());
        dataset.setLabelingJson(json.writeValueAsString(d.path("labeling")));
        dataset.setCountsJson(json.writeValueAsString(d.path("countsByBlock")));
        dataset.setCsvFile(relative(csvPath));
        dataset.setDescriptionFile(relative(descriptionPath));
        dataset.setGeneratedAt(dateTime(d.path("generatedAt")));
        dataset.setRegisteredAt(now());
        dataset.setRegisteredById(admin == null ? null : admin.getId());
        dataset.setRegisteredByEmail(admin == null || admin.getEmail() == null ? "inconnu" : admin.getEmail());
        return view(datasets.save(dataset));
    }

    /**
     * Version des variables : celle de la description, ou, pour un export anterieur au champ, la version actuelle si
     * la description liste exactement les memes variables, dans le meme ordre.
     */
    private static String featureVersion(JsonNode d) {
        if (d.hasNonNull("featureVersion")) {
            String version = d.path("featureVersion").asString();
            if (!ResearchFeatures.VERSION.equals(version)) {
                throw new IllegalArgumentException("Version des variables inconnue : « " + version + " » (version "
                        + "connue : " + ResearchFeatures.VERSION + ").");
            }
            return version;
        }
        List<String> declared = new ArrayList<>();
        d.path("variables").values().forEach(v -> declared.add(v.path("name").asString()));
        List<String> expected = new ArrayList<>();
        ResearchFeatures.NUMERIC.forEach(f -> expected.add(f.name()));
        expected.addAll(ResearchDatasetService.oneHotColumns());
        if (!declared.equals(expected)) {
            throw new IllegalArgumentException("La description ne donne pas de version des variables, et sa liste de "
                    + "variables ne correspond pas à " + ResearchFeatures.VERSION + ".");
        }
        return ResearchFeatures.VERSION;
    }

    @Transactional(readOnly = true)
    public List<DatasetView> datasets() {
        return datasets.findAllByOrderByRegisteredAtDescIdDesc().stream().map(this::view).toList();
    }

    // ----- modeles -----

    /**
     * @param request fiche du modele, relative au dossier d'export (ex. model-pilote-v1/model_card.json) ; le
     *                metrics.json et le model.joblib sont lus dans le meme dossier
     * @throws ResearchConflictException aucun jeu enregistre n'a l'empreinte de la fiche, ou modele deja enregistre (409)
     */
    @Transactional
    public ModelDetail registerModel(RegisterModelRequest request, User admin) {
        Path cardPath = inExportDir(request == null ? null : request.modelCardFile());
        Path metricsPath = inExportDir(relative(cardPath.resolveSibling(METRICS_FILE)));
        Path joblibPath = inExportDir(relative(cardPath.resolveSibling(JOBLIB_FILE)));
        String cardText = readText(cardPath);
        String metricsText = readText(metricsPath);
        JsonNode card = parse(cardText, cardPath);
        JsonNode metrics = parse(metricsText, metricsPath);

        String datasetSha = card.path("dataset").path("sha256").asString("");
        ResearchDataset dataset = datasets.findBySha256(datasetSha).orElseThrow(() -> new ResearchConflictException(
                "Aucun jeu de données enregistré n'a l'empreinte " + datasetSha + " annoncée par la fiche du modèle : "
                        + "enregistrez d'abord son jeu de données."));
        if (!datasetSha.equals(metrics.path("datasetSha256").asString(""))) {
            throw new IllegalArgumentException("metrics.json ne vient pas du même jeu de données que la fiche du "
                    + "modèle.");
        }
        String joblibSha = fileSha256(joblibPath);
        if (models.existsByJoblibSha256(joblibSha)) {
            throw new ResearchConflictException("Ce modèle (fichier " + relative(joblibPath) + ") est déjà enregistré.");
        }
        CardModel read = cardModel(card);
        String note = statusNote(request);

        ResearchModel model = new ResearchModel();
        model.setDataset(dataset);
        model.setName(text(card, "name"));
        model.setModelType(read.type());
        model.setParamsJson(json.writeValueAsString(read.params()));
        model.setThreshold(read.threshold());
        model.setMetricsJson(metricsText);
        model.setModelCardJson(cardText);
        model.setJoblibFile(relative(joblibPath));
        model.setJoblibSha256(joblibSha);
        model.setTrainedAt(dateTime(card.path("createdAt")));
        model.setStatus(request.status());
        model.setStatusNote(note);
        model.setRegisteredAt(now());
        model.setRegisteredById(admin == null ? null : admin.getId());
        model.setRegisteredByEmail(admin == null || admin.getEmail() == null ? "inconnu" : admin.getEmail());
        return detail(models.save(model));
    }

    /** Note de statut nettoyee (vide = null) ; refusee si trop longue ou sans statut. */
    static String statusNote(RegisterModelRequest request) {
        String note = request.statusNote() == null ? null : request.statusNote().strip();
        if (note == null || note.isEmpty()) {
            return null;
        }
        if (request.status() == null) {
            throw new IllegalArgumentException("Une note de statut est donnée sans statut : indiquez aussi « status ».");
        }
        if (note.length() > MAX_STATUS_NOTE) {
            throw new IllegalArgumentException("Note de statut trop longue : " + note.length() + " caractères, "
                    + MAX_STATUS_NOTE + " au plus.");
        }
        return note;
    }

    /** Type, parametres et seuil d'un modele, tels que lus dans sa fiche. */
    record CardModel(ResearchModelType type, JsonNode params, Double threshold) {
    }

    /**
     * Fiche recente (phase 5, holdout.py) : type, parametres et seuil donnes directement par les champs
     * {@code modelType}, {@code params} et {@code threshold} (nombre, ou null sans seuil). Ancienne fiche, sans
     * {@code modelType} (phase 1, meta_labeling.py) : lue comme avant, Random Forest, parametres dans
     * {@code models.randomForest}, seuil dans {@code threshold.values["Random Forest"]}.
     *
     * @throws IllegalArgumentException type inconnu, parametres absents ou seuil non numerique (400)
     */
    static CardModel cardModel(JsonNode card) {
        JsonNode type = card.path("modelType");
        if (type.isMissingNode() || type.isNull()) {
            JsonNode threshold = card.path("threshold").path("values").path(MAIN_MODEL).path("threshold");
            return new CardModel(ResearchModelType.RANDOM_FOREST, card.path("models").path("randomForest"),
                    threshold.isNumber() ? threshold.doubleValue() : null);
        }
        ResearchModelType modelType;
        try {
            modelType = ResearchModelType.valueOf(type.asString(""));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Type de modèle inconnu dans la fiche : « " + type.asString("")
                    + " » (types connus : " + java.util.Arrays.toString(ResearchModelType.values()) + ").");
        }
        JsonNode params = card.path("params");
        if (!params.isObject()) {
            throw new IllegalArgumentException("Champ « params » absent de la fiche du modèle.");
        }
        JsonNode threshold = card.path("threshold");
        if (!threshold.isNumber() && !threshold.isNull()) {
            throw new IllegalArgumentException("Champ « threshold » de la fiche du modèle absent ou non numérique.");
        }
        return new CardModel(modelType, params, threshold.isNumber() ? threshold.doubleValue() : null);
    }

    @Transactional(readOnly = true)
    public List<ModelView> models() {
        return models.findAllByOrderByRegisteredAtDescIdDesc().stream().map(this::view).toList();
    }

    /**
     * Modele dont la fiche enregistree a cette empreinte (SHA-256 des octets de {@code model_card.json}) : c'est ainsi
     * que le service IA de la phase 6 est retrouve dans le registre, sans id ecrit en dur.
     */
    @Transactional(readOnly = true)
    public Optional<ModelView> modelByCardSha256(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return Optional.empty();
        }
        return models.findAllByOrderByRegisteredAtDescIdDesc().stream()
                .filter(m -> cardSha256(m).equals(sha256)).findFirst().map(this::view);
    }

    /** Empreinte de la fiche telle qu'enregistree (texte lu tel quel dans le fichier, encode en UTF-8). */
    static String cardSha256(ResearchModel m) {
        return Hashing.sha256Hex(m.getModelCardJson());
    }

    @Transactional(readOnly = true)
    public ModelDetail model(Long id) {
        return detail(models.findById(id)
                .orElseThrow(() -> new NotFoundException("Modèle de recherche introuvable : " + id)));
    }

    // ----- fichiers -----

    /** Chemin d'un fichier DANS le dossier d'export ({@link ResearchExportFiles#inExportDir}). */
    Path inExportDir(String file) {
        return files.inExportDir(file);
    }

    /** Chemin relatif au dossier d'export, avec des « / ». */
    String relative(Path path) {
        return files.relative(path);
    }

    static String csvSha256(Path csv) {
        return ResearchExportFiles.csvSha256(csv);
    }

    static String fileSha256(Path file) {
        return ResearchExportFiles.fileSha256(file);
    }

    private String readText(Path file) {
        return ResearchExportFiles.readText(file);
    }

    private JsonNode readJson(Path file) {
        return parse(readText(file), file);
    }

    private JsonNode parse(String text, Path file) {
        try {
            return json.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Fichier JSON illisible : " + relative(file));
        }
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).asString("");
        if (value.isBlank()) {
            throw new IllegalArgumentException("Champ « " + field + " » absent du fichier.");
        }
        return value;
    }

    private static LocalDateTime dateTime(JsonNode node) {
        try {
            return node.isString() ? LocalDateTime.parse(node.asString()).truncatedTo(ChronoUnit.SECONDS) : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static LocalDateTime now() {
        return LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
    }

    // ----- vues -----

    private DatasetView view(ResearchDataset d) {
        return new DatasetView(d.getId(), d.getName(), d.getSnapshot().getId(), d.getSnapshot().getName(),
                d.getFeatureVersion(), d.getSha256(), d.getRows(), d.getColumns(), json.readTree(d.getLabelingJson()),
                json.readTree(d.getCountsJson()), d.getCsvFile(), d.getDescriptionFile(), d.getGeneratedAt(),
                d.getRegisteredAt(), d.getRegisteredByEmail());
    }

    private ModelView view(ResearchModel m) {
        return new ModelView(m.getId(), m.getName(), m.getDataset().getId(), m.getDataset().getName(),
                m.getDataset().getSha256(), m.getModelType(), json.readTree(m.getParamsJson()), m.getThreshold(),
                m.getJoblibFile(), m.getJoblibSha256(), cardSha256(m), m.getStatus(),
                m.getStatus() == null ? null : m.getStatus().label(), m.getStatusNote(), m.getTrainedAt(),
                m.getRegisteredAt(), m.getRegisteredByEmail());
    }

    private ModelDetail detail(ResearchModel m) {
        return new ModelDetail(view(m), json.readTree(m.getMetricsJson()), json.readTree(m.getModelCardJson()));
    }
}
