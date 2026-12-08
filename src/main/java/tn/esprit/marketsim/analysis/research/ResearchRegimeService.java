package tn.esprit.marketsim.analysis.research;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tn.esprit.marketsim.analysis.research.RegimePerformance.BlockRows;
import tn.esprit.marketsim.analysis.research.RegimePerformance.Row;
import tn.esprit.marketsim.analysis.research.RegimePerformance.Segment;
import tn.esprit.marketsim.analysis.research.RegimePerformance.Trade;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Exclusion;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;
import tn.esprit.marketsim.analysis.research.ResearchTradeCountService.Prepared;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.User;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : regimes de marche calcules hors ligne (HMM a 3 etats, script
 * {@code ai-services/module3/regimes.py}).
 *
 * <ul>
 *   <li>Enregistrement depuis la description JSON du script, avec les memes regles de fichiers que les jeux de
 *       donnees ({@link ResearchExportFiles}) : fichiers lus DANS le dossier d'export seulement, chemins enregistres
 *       relatifs. L'empreinte du CSV est recalculee et doit etre celle annoncee ; l'instantane doit exister avec la
 *       meme empreinte ; chaque ligne est controlee (probabilites entre 0 et 1, de somme 1, regime = colonne la plus
 *       probable).</li>
 *   <li>Lecture : regimes d'un instrument sur une periode.</li>
 *   <li>Performance des strategies selon le regime au jour du signal, sur les trades du comptage de l'instantane
 *       ({@link ResearchTradeCountService#prepare}), hors trades fermes de force en fin de periode.</li>
 * </ul>
 */
@Service
public class ResearchRegimeService {

    static final String HEADER = "symbol,date,p_haussier_calme,p_baissier_neutre,p_agite,regime";
    /** Ecart toléré entre la somme des trois probabilites et 1. */
    static final double SUM_TOLERANCE = 1e-6;
    /** Lignes par requete d'insertion (une requete a plusieurs lignes, quel que soit le pilote JDBC). */
    static final int INSERT_CHUNK = 500;
    private static final LocalDate NO_START = LocalDate.of(1900, 1, 1);
    private static final LocalDate NO_END = LocalDate.of(9999, 12, 31);

    private final ResearchRegimeSetRepository sets;
    private final ResearchRegimeRepository regimes;
    private final ResearchSnapshotRepository snapshots;
    private final ResearchInstrumentRepository instruments;
    private final ResearchTradeCountService tradeCounts;
    private final JsonMapper json;
    private final JdbcTemplate jdbc;
    private final ResearchExportFiles files;
    private final Path exportDir;

    public ResearchRegimeService(ResearchRegimeSetRepository sets, ResearchRegimeRepository regimes,
                                 ResearchSnapshotRepository snapshots, ResearchInstrumentRepository instruments,
                                 ResearchTradeCountService tradeCounts, JsonMapper json, DataSource dataSource,
                                 @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}")
                                 String exportDir) {
        this.sets = sets;
        this.regimes = regimes;
        this.snapshots = snapshots;
        this.instruments = instruments;
        this.tradeCounts = tradeCounts;
        this.json = json;
        this.jdbc = new JdbcTemplate(dataSource);
        this.files = new ResearchExportFiles(exportDir);
        this.exportDir = Path.of(exportDir);
    }

    public record RegisterRequest(String descriptionFile) {
    }

    public record RegimeSetView(Long id, String name, Long snapshotId, String snapshotName, String sha256,
                                String pricesSha256, int rows, JsonNode model, JsonNode instruments, String csvFile,
                                String descriptionFile, LocalDateTime generatedAt, LocalDateTime registeredAt,
                                String registeredByEmail) {
    }

    /** Une ligne du CSV, controlee. */
    public record CsvRow(String symbol, LocalDate date, double haussierCalme, double baissierNeutre, double agite,
                         RegimeCode regime) {
    }

    public record SeriesPoint(LocalDate date, double haussierCalme, double baissierNeutre, double agite,
                              RegimeCode regime) {
    }

    /** Regimes d'un instrument sur une periode, avec ce que le script a appris sur lui. */
    public record Series(Long regimeSetId, String regimeSetName, String symbol, LocalDate from, LocalDate to,
                         int count, JsonNode instrument, List<SeriesPoint> points) {
    }

    /**
     * Performance par regime. {@code overall} : par strategie et regime ; {@code byStrategy} : reference de chaque
     * strategie, tous regimes ; {@code byRegime} : toutes strategies. Ces trois tableaux portent sur tous les trades
     * sauf ceux mis a part ({@code setAside} : BTC/USD pendant l'apprentissage de son HMM). {@code byBlock} : memes
     * tableaux segment par segment, BTC/USD 2019-2020 compris.
     */
    public record Performance(Long regimeSetId, String regimeSetName, String regimeSha256, Long snapshotId,
                              String snapshotName, String signalDate, String scope, String caution, int trades,
                              int setAside, String setAsideNote, int withRegime, int withoutRegime, List<Row> byStrategy, List<Row> byRegime,
                              List<Row> overall, List<BlockRows> byBlock) {
    }

    public record PerformanceExport(String directory, String file, Performance performance) {
    }

    // ----- enregistrement -----

    /**
     * @param request description JSON, relative au dossier d'export (ex. research-regimes-pilote-v1.json)
     * @throws IllegalArgumentException  chemin hors du dossier, empreinte differente, instantane different, ligne
     *                                   invalide (400)
     * @throws NotFoundException         fichier ou instantane introuvable (404)
     * @throws ResearchConflictException jeu deja enregistre ou nom deja pris (409)
     */
    @Transactional
    public RegimeSetView register(RegisterRequest request, User admin) {
        Path descriptionPath = files.inExportDir(request == null ? null : request.descriptionFile());
        JsonNode d = parse(ResearchExportFiles.readText(descriptionPath), descriptionPath);
        Path csvPath = files.sibling(descriptionPath, text(d, "csvFile"));
        List<String> lines = ResearchExportFiles.lines(csvPath);

        String declared = text(d, "sha256");
        String actual = ResearchExportFiles.csvSha256(lines);
        if (!actual.equals(declared)) {
            throw new IllegalArgumentException("L'empreinte du CSV des régimes (" + actual + ") n'est pas celle "
                    + "annoncée dans la description (" + declared + ") : le fichier a changé depuis le calcul.");
        }
        sets.findBySha256(actual).ifPresent(existing -> {
            throw new ResearchConflictException("Ces régimes sont déjà enregistrés : « " + existing.getName()
                    + " » (id " + existing.getId() + ").");
        });
        ResearchSnapshot snapshot = snapshots.findById(d.path("snapshotId").asLong())
                .orElseThrow(() -> new NotFoundException("L'instantané " + d.path("snapshotId").asLong()
                        + " de ces régimes n'existe pas."));
        if (!snapshot.getSha256().equals(text(d, "snapshotSha256"))) {
            throw new IllegalArgumentException("L'instantané « " + snapshot.getName() + " » n'a pas l'empreinte "
                    + "annoncée par la description : ces régimes ne viennent pas de lui.");
        }
        String name = text(d, "name");
        if (sets.existsByNameIgnoreCase(name)) {
            throw new ResearchConflictException("Un jeu de régimes porte déjà le nom « " + name + " ».");
        }

        List<CsvRow> rows = parseCsv(lines);
        if (rows.size() != d.path("rows").asInt(-1)) {
            throw new IllegalArgumentException(rows.size() + " lignes dans le CSV, " + d.path("rows").asInt(-1)
                    + " annoncées par la description.");
        }
        Set<String> csvSymbols = new TreeSet<>();
        rows.forEach(r -> csvSymbols.add(r.symbol()));
        Set<String> described = new TreeSet<>(d.path("instruments").propertyNames());
        if (!csvSymbols.equals(described)) {
            throw new IllegalArgumentException("Les instruments du CSV " + csvSymbols + " ne sont pas ceux de la "
                    + "description " + described + ".");
        }
        Map<String, Long> instrumentIds = new HashMap<>();
        for (String symbol : csvSymbols) {
            instrumentIds.put(symbol, instruments.findBySymbol(symbol).orElseThrow(() -> new IllegalArgumentException(
                    "Instrument de recherche inconnu dans le CSV : " + symbol)).getId());
        }

        ResearchRegimeSet set = new ResearchRegimeSet();
        set.setSnapshot(snapshot);
        set.setName(name);
        set.setSha256(actual);
        set.setPricesSha256(text(d, "pricesSha256"));
        set.setRows(rows.size());
        set.setModelJson(json.writeValueAsString(modelNode(d)));
        set.setInstrumentsJson(json.writeValueAsString(d.path("instruments")));
        set.setCsvFile(files.relative(csvPath));
        set.setDescriptionFile(files.relative(descriptionPath));
        set.setGeneratedAt(dateTime(d.path("generatedAt")));
        set.setRegisteredAt(LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
        set.setRegisteredById(admin == null ? null : admin.getId());
        set.setRegisteredByEmail(admin == null || admin.getEmail() == null ? "inconnu" : admin.getEmail());
        ResearchRegimeSet saved = sets.saveAndFlush(set);
        insert(saved.getId(), rows, instrumentIds);
        return view(saved);
    }

    /** Ce que la description dit du calcul (sans le detail par instrument). */
    private JsonNode modelNode(JsonNode d) {
        Map<String, JsonNode> m = new LinkedHashMap<>();
        for (String field : List.of("model", "features", "training", "filter", "namingRule", "columns",
                "regimeCodes", "versions", "pricesFile")) {
            if (d.has(field)) {
                m.put(field, d.get(field));
            }
        }
        return json.valueToTree(m);
    }

    /** Lignes du CSV, toutes controlees ; la premiere erreur arrete tout (400 avec le numero de ligne). */
    static List<CsvRow> parseCsv(List<String> lines) {
        if (lines.isEmpty() || !HEADER.equals(lines.get(0).strip())) {
            throw new IllegalArgumentException("En-tête du CSV des régimes inattendu (attendu : " + HEADER + ").");
        }
        List<CsvRow> rows = new ArrayList<>(lines.size());
        Set<String> seen = new HashSet<>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) {
                continue;
            }
            CsvRow row = parseLine(lines.get(i), i + 1);
            if (!seen.add(row.symbol() + "|" + row.date())) {
                throw new IllegalArgumentException("Ligne " + (i + 1) + " : date en double pour " + row.symbol()
                        + " (" + row.date() + ").");
            }
            rows.add(row);
        }
        return rows;
    }

    /** Une ligne : probabilites finies entre 0 et 1, de somme 1, et regime = colonne la plus probable. */
    static CsvRow parseLine(String line, int lineNumber) {
        String[] f = line.strip().split(",", -1);
        String where = "Ligne " + lineNumber + " : ";
        if (f.length != 6) {
            throw new IllegalArgumentException(where + "6 colonnes attendues, " + f.length + " lues.");
        }
        LocalDate date;
        double[] p = new double[3];
        RegimeCode regime;
        try {
            date = LocalDate.parse(f[1]);
            for (int k = 0; k < 3; k++) {
                p[k] = Double.parseDouble(f[2 + k]);
            }
            regime = RegimeCode.valueOf(f[5]);
        } catch (DateTimeParseException | IllegalArgumentException e) {
            throw new IllegalArgumentException(where + "valeur illisible (" + line.strip() + ").");
        }
        for (double v : p) {
            if (!Double.isFinite(v) || v < -SUM_TOLERANCE || v > 1 + SUM_TOLERANCE) {
                throw new IllegalArgumentException(where + "probabilité hors de [0, 1].");
            }
        }
        if (Math.abs(p[0] + p[1] + p[2] - 1) > SUM_TOLERANCE) {
            throw new IllegalArgumentException(where + "les trois probabilités ne font pas 1.");
        }
        int most = 0;
        for (int k = 1; k < 3; k++) {
            if (p[k] > p[most]) {
                most = k;
            }
        }
        if (regime.slot() != most) {
            throw new IllegalArgumentException(where + "le régime " + regime + " n'est pas la colonne la plus "
                    + "probable.");
        }
        return new CsvRow(f[0], date, p[0], p[1], p[2], regime);
    }

    /** Insertion par requetes a plusieurs lignes ({@value #INSERT_CHUNK} par requete), dans la transaction. */
    private void insert(Long setId, List<CsvRow> rows, Map<String, Long> instrumentIds) {
        for (int start = 0; start < rows.size(); start += INSERT_CHUNK) {
            List<CsvRow> chunk = rows.subList(start, Math.min(rows.size(), start + INSERT_CHUNK));
            StringBuilder sql = new StringBuilder("INSERT INTO research_regime (regime_set_id, instrument_id, "
                    + "regime_date, p_haussier_calme, p_baissier_neutre, p_agite, regime) VALUES ");
            List<Object> args = new ArrayList<>(chunk.size() * 7);
            for (int i = 0; i < chunk.size(); i++) {
                CsvRow r = chunk.get(i);
                sql.append(i == 0 ? "" : ",").append("(?,?,?,?,?,?,?)");
                args.add(setId);
                args.add(instrumentIds.get(r.symbol()));
                args.add(Date.valueOf(r.date()));
                args.add(r.haussierCalme());
                args.add(r.baissierNeutre());
                args.add(r.agite());
                args.add(r.regime().name());
            }
            jdbc.update(sql.toString(), args.toArray());
        }
    }

    // ----- lecture -----

    @Transactional(readOnly = true)
    public List<RegimeSetView> list() {
        return sets.findAllByOrderByRegisteredAtDescIdDesc().stream().map(this::view).toList();
    }

    /**
     * @param from premiere date incluse (facultative)
     * @param to   derniere date incluse (facultative)
     * @throws NotFoundException jeu inconnu, ou instrument absent du jeu (404)
     */
    @Transactional(readOnly = true)
    public Series series(Long id, String symbol, LocalDate from, LocalDate to) {
        ResearchRegimeSet set = find(id);
        String wanted = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        JsonNode info = json.readTree(set.getInstrumentsJson()).path(wanted);
        ResearchInstrument instrument = instruments.findBySymbol(wanted).orElse(null);
        if (info.isMissingNode() || instrument == null) {
            throw new NotFoundException("Aucun régime pour « " + wanted + " » dans le jeu « " + set.getName() + " ».");
        }
        LocalDate start = from == null ? NO_START : from;
        LocalDate end = to == null ? NO_END : to;
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("La date de début est après la date de fin.");
        }
        List<SeriesPoint> points = regimes
                .findByRegimeSetAndInstrumentAndRegimeDateBetweenOrderByRegimeDate(set, instrument, start, end)
                .stream().map(r -> new SeriesPoint(r.getRegimeDate(), r.getHaussierCalme(), r.getBaissierNeutre(),
                        r.getAgite(), r.getRegime())).toList();
        return new Series(set.getId(), set.getName(), wanted, from, to, points.size(), info, points);
    }

    // ----- performance par regime -----

    @Transactional(readOnly = true)
    public Performance performance(Long id) {
        ResearchRegimeSet set = find(id);
        Prepared prepared = tradeCounts.prepare(set.getSnapshot().getId());
        Map<String, Map<LocalDate, RegimeCode>> bySymbol = new HashMap<>();
        for (RegimePoint p : regimes.points(set)) {
            bySymbol.computeIfAbsent(p.symbol(), k -> new HashMap<>()).put(p.date(), p.regime());
        }
        List<Trade> trades = trades(prepared, bySymbol, hmmTrainEnds(set));
        List<Trade> general = RegimePerformance.general(trades);
        return new Performance(set.getId(), set.getName(), set.getSha256(), set.getSnapshot().getId(),
                set.getSnapshot().getName(),
                "Séance qui précède l'entrée : le signal est calculé à la clôture J, l'ordre exécuté à la clôture "
                        + "J+1. Régime le plus probable ce jour-là, par le filtre avant.",
                "Tous les trades fermés par une stratégie (paramètres par défaut, réglages d'étiquetage), purgés et "
                        + "marge compris ; trades fermés de force en fin de période exclus.",
                "Les paramètres du HMM sont appris sur l'entraînement (jusqu'au 2017-12-31 ; BTC/USD : 2019-2020). "
                        + "Sur ces périodes, le régime d'un jour n'utilise que les jours précédents, mais avec des "
                        + "paramètres appris sur toute la période d'apprentissage : seuls la validation, le test et "
                        + "BTC/USD après 2020 sont hors échantillon.",
                trades.size(), trades.size() - general.size(),
                "Trades de BTC/USD dont le jour du signal tombe dans la période d'apprentissage de son HMM "
                        + "(2019-2020) : mis à part, ils ne comptent que dans leur propre tableau.",
                general.size() - RegimePerformance.withoutRegime(general), RegimePerformance.withoutRegime(general),
                RegimePerformance.byStrategy(general), RegimePerformance.byRegime(general),
                RegimePerformance.byStrategyAndRegime(general), RegimePerformance.byBlock(trades));
    }

    /** Derniere date d'apprentissage du HMM de chaque instrument ({@code trainTo} de la description). */
    private Map<String, LocalDate> hmmTrainEnds(ResearchRegimeSet set) {
        Map<String, LocalDate> out = new HashMap<>();
        JsonNode instrumentsNode = json.readTree(set.getInstrumentsJson());
        for (String symbol : instrumentsNode.propertyNames()) {
            String trainTo = instrumentsNode.path(symbol).path("trainTo").asString("");
            if (!trainTo.isBlank()) {
                out.put(symbol, LocalDate.parse(trainTo));
            }
        }
        return out;
    }

    /**
     * Trades du comptage (hors fin de periode) avec le regime de leur jour du signal et leur segment.
     *
     * @param hmmTrainEnds derniere date d'apprentissage du HMM de chaque instrument
     */
    static List<Trade> trades(Prepared prepared, Map<String, Map<LocalDate, RegimeCode>> regimesBySymbol,
                              Map<String, LocalDate> hmmTrainEnds) {
        List<Trade> out = new ArrayList<>();
        for (Example e : prepared.examples()) {
            if (e.exclusion() == Exclusion.END_OF_PERIOD) {
                continue;
            }
            LabeledTrade t = e.trade();
            LocalDate signal = RegimePerformance.signalDate(prepared.series().get(t.symbol()).dates(),
                    t.entryDate());
            RegimeCode regime = signal == null ? null
                    : regimesBySymbol.getOrDefault(t.symbol(), Map.of()).get(signal);
            Segment segment = RegimePerformance.segment(e.assignment(), signal != null ? signal : t.entryDate(),
                    hmmTrainEnds.get(t.symbol()));
            out.add(new Trade(t.symbol(), t.strategy(), e.assignment(), segment, signal, regime, t.returnRate(),
                    t.winner()));
        }
        return out;
    }

    /** Meme performance, ecrite en JSON dans le dossier d'export (lue par le rapport Python). */
    @Transactional(readOnly = true)
    public PerformanceExport exportPerformance(Long id) {
        Performance performance = performance(id);
        String base = performance.snapshotName().replaceAll("[^A-Za-z0-9._-]", "_");
        String file = "research-regime-performance-" + base + ".json";
        try {
            Files.createDirectories(exportDir);
            Files.writeString(exportDir.resolve(file),
                    json.writerWithDefaultPrettyPrinter().writeValueAsString(performance), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Export impossible dans " + exportDir.toAbsolutePath() + " : "
                    + e.getMessage(), e);
        }
        return new PerformanceExport(exportDir.toAbsolutePath().toString(), file, performance);
    }

    // ----- outils -----

    private ResearchRegimeSet find(Long id) {
        return sets.findById(id).orElseThrow(() -> new NotFoundException("Jeu de régimes introuvable : " + id));
    }

    private JsonNode parse(String text, Path file) {
        try {
            return json.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Fichier JSON illisible : " + files.relative(file));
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

    private RegimeSetView view(ResearchRegimeSet s) {
        return new RegimeSetView(s.getId(), s.getName(), s.getSnapshot().getId(), s.getSnapshot().getName(),
                s.getSha256(), s.getPricesSha256(), s.getRows(), json.readTree(s.getModelJson()),
                json.readTree(s.getInstrumentsJson()), s.getCsvFile(), s.getDescriptionFile(), s.getGeneratedAt(),
                s.getRegisteredAt(), s.getRegisteredByEmail());
    }
}
