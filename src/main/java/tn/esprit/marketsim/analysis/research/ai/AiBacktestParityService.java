package tn.esprit.marketsim.analysis.research.ai;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport.Decision;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Examined;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.ExitReason;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.research.ResearchBacktestService;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService;
import tn.esprit.marketsim.analysis.research.ResearchExportFiles;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService;
import tn.esprit.marketsim.analysis.research.ResearchRegistryService.DatasetView;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.FilterData;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.ModelContext;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.Outcome;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.Verdict;
import tn.esprit.marketsim.common.NotFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, filtre IA (phase 7) : preuve de parite du backtest filtre sur les donnees REELLES du test de la phase 5.
 *
 * <p>Pour quelques instruments jamais vus du bloc principal (par defaut XLK, EWJ, IEF, MCD : un secteur, un pays, une
 * obligation, une action), sur l'instantane du test (retrouve par l'empreinte du jeu de donnees ecrite dans
 * {@code description.json}, jamais par un id), avec les reglages et les parametres de l'entrainement, pour chaque
 * strategie :
 * <ol>
 *   <li>les trades du moteur SANS filtre sont ceux du jeu de donnees (dates d'entree et de sortie, rendement, etiquette),
 *       sur tout l'historique ;</li>
 *   <li>les variables preparees par le filtre a chaque entree du bloc principal sont celles du CSV, au bit pres ;</li>
 *   <li>les decisions du moteur filtre sont celles de la colonne v1 de {@code predictions.csv} (ecart de probabilite
 *       au plus 1e-15), et les entrees examinees depuis le debut du bloc principal sont exactement ses trades ;</li>
 *   <li>regle du filtre : chaque entree examinee du moteur filtre est une entree du moteur sans filtre, avec le meme
 *       trade (dates, raison de sortie, rendement) ;</li>
 *   <li>appels groupes et appels un par un donnent les memes trades et les memes decisions.</li>
 * </ol>
 * Le moteur tourne sur tout l'historique, comme pour construire le jeu de donnees : lance seulement a partir de 2021, il
 * partirait sans position alors que le jeu peut en avoir une ouverte depuis 2020.
 */
@Service
public class AiBacktestParityService {

    static final List<String> DEFAULT_SYMBOLS = List.of("XLK", "EWJ", "IEF", "MCD");
    static final double MAX_GAP = 1e-15;
    static final double RULE_TOLERANCE = 1e-12;
    static final int MAX_EXAMPLES = 10;

    private final AiBacktestFilterService filter;
    private final IaServiceClient client;
    private final ResearchRegistryService registry;
    private final ResearchExportFiles files;
    private final JsonMapper json;

    public AiBacktestParityService(AiBacktestFilterService filter, IaServiceClient client,
                                   ResearchRegistryService registry, JsonMapper json,
                                   @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}")
                                   String exportDir) {
        this.filter = filter;
        this.client = client;
        this.registry = registry;
        this.json = json;
        this.files = new ResearchExportFiles(exportDir);
    }

    /**
     * @param symbols       instruments du bloc principal (XLK, EWJ, IEF, MCD par defaut)
     * @param oneAtATime    refaire chaque backtest filtre avec un appel au service par entree et comparer (vrai par
     *                      defaut)
     * @param testDirectory dossier du test de la phase 5, relatif au dossier d'export (test-etendu-v1/test par defaut)
     */
    public record ParityRequest(List<String> symbols, Boolean oneAtATime, String testDirectory) {
    }

    /** Une ligne du jeu de donnees : trade, etiquette et variables. */
    record DatasetRow(String id, String symbol, StrategyType strategy, LocalDate entryDate, LocalDate exitDate,
                      int label, double returnRate, Map<String, Double> features) {
    }

    /** Controles d'un instrument (toutes strategies). */
    public record SymbolReport(String symbol, int engineTrades, int datasetRows, int tradeMismatches,
                               int principalExamined, int principalRows, int missingFromEngine, int extraInEngine,
                               int featureValuesCompared, int featureMismatches, int decisionsCompared,
                               int decisionMismatches, int identicalProbabilities, double maxProbabilityGap,
                               int ruleChecked, int ruleMismatches, int oneAtATimeChecked, int oneAtATimeMismatches,
                               int examinedAllHistory, int acceptedAllHistory, int ignoredAllHistory,
                               int outOfDomainAllHistory, List<String> examples) {
    }

    public record ParityReport(String testDirectory, String datasetName, String datasetSha256, Long snapshotId,
                               String snapshotName, LocalDate principalFrom, List<String> symbols,
                               List<SymbolReport> details, int engineTrades, int datasetRows, int tradeMismatches,
                               int principalExamined, int principalRows, int decisionMismatches,
                               int identicalProbabilities, double maxProbabilityGap, int featureMismatches,
                               int ruleMismatches, int oneAtATimeChecked, int oneAtATimeMismatches, long serviceMs,
                               int serviceCalls, boolean passed, String criterion, String conclusion,
                               IaApi.Version model, String status, long durationMs) {
    }

    static final String CRITERION = "trades sans filtre identiques au jeu de données ; variables identiques au bit "
            + "près ; décisions identiques à predictions.csv (écart ≤ 1e-15) et mêmes trades examinés depuis le début "
            + "du bloc principal ; chaque entrée filtrée = une entrée du moteur sans filtre ; appels groupés = appels "
            + "un par un";

    public ParityReport check(ParityRequest request) {
        long started = System.currentTimeMillis();
        ParityRequest req = request == null ? new ParityRequest(null, null, null) : request;
        String dir = req.testDirectory() == null || req.testDirectory().isBlank() ? IaService.DEFAULT_TEST_DIRECTORY
                : req.testDirectory().strip();
        List<String> symbols = req.symbols() == null || req.symbols().isEmpty() ? DEFAULT_SYMBOLS
                : req.symbols().stream().map(s -> s.trim().toUpperCase(Locale.ROOT)).distinct().toList();
        boolean oneAtATime = !Boolean.FALSE.equals(req.oneAtATime());

        // ---- entrees du test, verifiees par empreinte ----
        JsonNode description = readJson(files.inExportDir(dir + "/description.json"));
        Path predictionsPath = files.inExportDir(dir + "/predictions.csv");
        String predictionsSha = ResearchExportFiles.csvSha256(predictionsPath);
        String expected = description.path("outputs").path("predictions.csv").asString("");
        if (!predictionsSha.equals(expected)) {
            throw new IllegalArgumentException("predictions.csv a changé depuis le test (empreinte " + predictionsSha
                    + ", attendue " + expected + ").");
        }
        LocalDate principalFrom = principalFrom(description);
        String datasetSha = description.path("inputs").path("dataset").path("sha256").asString("");
        DatasetView dataset = registry.datasets().stream().filter(d -> d.sha256().equals(datasetSha)).findFirst()
                .orElseThrow(() -> new NotFoundException("Le jeu de données du test (empreinte " + datasetSha
                        + ") n'est pas enregistré dans le registre."));
        List<String> csv = ResearchExportFiles.lines(files.inExportDir(dataset.csvFile()));
        if (!ResearchExportFiles.csvSha256(csv).equals(dataset.sha256())) {
            throw new IllegalArgumentException("Le CSV du jeu « " + dataset.name() + " » a changé depuis son "
                    + "enregistrement.");
        }
        Map<String, List<DatasetRow>> rows = datasetRows(csv, new HashSet<>(symbols));
        Map<String, IaService.Frozen> principal = new HashMap<>();
        IaService.principal(ResearchExportFiles.lines(predictionsPath)).forEach(f -> principal.put(f.id(), f));

        ModelContext model = filter.modelContext();
        List<SymbolReport> details = new ArrayList<>();
        long serviceMs = 0;
        int serviceCalls = 0;
        for (String symbol : symbols) {
            FilterData data = filter.snapshotData(dataset.snapshotId(), symbol);
            Checked c = check(data, model, client, rows, principal, principalFrom, oneAtATime, true);
            details.add(c.report());
            serviceMs += c.serviceMs();
            serviceCalls += c.serviceCalls();
        }
        int engineTrades = sum(details, SymbolReport::engineTrades);
        int datasetRows = sum(details, SymbolReport::datasetRows);
        int tradeMismatches = sum(details, SymbolReport::tradeMismatches);
        int principalExamined = sum(details, SymbolReport::principalExamined);
        int principalRows = sum(details, SymbolReport::principalRows);
        int decisionMismatches = sum(details, SymbolReport::decisionMismatches);
        int identical = sum(details, SymbolReport::identicalProbabilities);
        double maxGap = details.stream().mapToDouble(SymbolReport::maxProbabilityGap).max().orElse(0);
        int featureMismatches = sum(details, SymbolReport::featureMismatches);
        int ruleMismatches = sum(details, SymbolReport::ruleMismatches);
        int oneChecked = sum(details, SymbolReport::oneAtATimeChecked);
        int oneMismatches = sum(details, SymbolReport::oneAtATimeMismatches);
        int missing = sum(details, SymbolReport::missingFromEngine) + sum(details, SymbolReport::extraInEngine);
        boolean passed = tradeMismatches == 0 && engineTrades == datasetRows && decisionMismatches == 0
                && maxGap <= MAX_GAP && featureMismatches == 0 && ruleMismatches == 0 && oneMismatches == 0
                && missing == 0 && principalExamined == principalRows && principalRows > 0;
        String conclusion = (passed ? "Parité vérifiée" : "Parité NON vérifiée") + " sur " + symbols + " : "
                + engineTrades + " trades sans filtre pour " + datasetRows + " lignes du jeu (" + tradeMismatches
                + " différence(s)) ; " + principalExamined + " entrées examinées depuis le " + principalFrom + " pour "
                + principalRows + " trades du bloc principal, " + decisionMismatches + " décision(s) différente(s), "
                + identical + " probabilité(s) identique(s) au bit près, écart maximal " + maxGap + " ; "
                + featureMismatches + " variable(s) différente(s) ; règle du filtre : " + ruleMismatches
                + " différence(s) ; appels un par un : " + oneMismatches + " différence(s) sur " + oneChecked + ".";
        IaApi.Version version = new IaApi.Version(model.block().name(), model.block().approach(),
                model.block().featureVersion(), model.block().modelCardSha256(), model.block().joblibSha256());
        return new ParityReport(dir, dataset.name(), dataset.sha256(), dataset.snapshotId(), dataset.snapshotName(),
                principalFrom, symbols, details, engineTrades, datasetRows, tradeMismatches, principalExamined,
                principalRows, decisionMismatches, identical, maxGap, featureMismatches, ruleMismatches, oneChecked,
                oneMismatches, serviceMs, serviceCalls, passed, CRITERION, conclusion, version, model.block().status(),
                System.currentTimeMillis() - started);
    }

    /** Resultat des controles d'un instrument. */
    record Checked(SymbolReport report, long serviceMs, int serviceCalls) {
    }

    /**
     * Controles d'un instrument, toutes strategies (sans base : les tests JUnit l'appellent avec un faux client).
     *
     * @param principal        predictions figees du bloc principal (par id) ; vide = decisions non comparees
     * @param compareDecisions comparer les decisions a predictions.csv (faux avec un faux client)
     */
    static Checked check(FilterData data, ModelContext model, IaServiceClient client,
                         Map<String, List<DatasetRow>> rows, Map<String, IaService.Frozen> principal,
                         LocalDate principalFrom, boolean oneAtATime, boolean compareDecisions) {
        String symbol = data.instrument();
        List<String> examples = new ArrayList<>();
        int engineTrades = 0;
        int datasetRows = 0;
        int tradeMismatches = 0;
        int principalExamined = 0;
        int featureCompared = 0;
        int featureMismatches = 0;
        int decisionsCompared = 0;
        int decisionMismatches = 0;
        int identical = 0;
        double maxGap = 0;
        int ruleChecked = 0;
        int ruleMismatches = 0;
        int oneChecked = 0;
        int oneMismatches = 0;
        int examinedAll = 0;
        int acceptedAll = 0;
        int ignoredAll = 0;
        int outOfDomainAll = 0;
        long serviceMs = 0;
        int serviceCalls = 0;
        Set<String> examinedIds = new TreeSet<>();
        Map<String, DatasetRow> byId = new HashMap<>();
        rows.values().forEach(list -> list.forEach(r -> byId.put(r.id(), r)));

        for (StrategyType type : StrategyType.values()) {
            Outcome o = AiBacktestFilterService.simulate(data, model, type, StrategyRules.normalize(type, null),
                    ResearchBacktestService.RESEARCH_SETTINGS, null, null, null, client, false);
            serviceMs += o.serviceMs();
            serviceCalls += o.serviceCalls();
            LocalDate[] dates = data.series().dates();

            // 1. trades sans filtre = lignes du jeu (trades fermes par la strategie)
            List<Trade> engine = o.unfiltered().result().trades().stream()
                    .filter(t -> t.reason() != ExitReason.END_OF_PERIOD).toList();
            List<DatasetRow> expected = rows.getOrDefault(symbol + ":" + type.name(), List.of());
            engineTrades += engine.size();
            datasetRows += expected.size();
            for (int i = 0; i < Math.max(engine.size(), expected.size()); i++) {
                Trade t = i < engine.size() ? engine.get(i) : null;
                DatasetRow r = i < expected.size() ? expected.get(i) : null;
                boolean same = t != null && r != null && t.entryDate().equals(r.entryDate())
                        && t.exitDate().equals(r.exitDate())
                        && Double.doubleToLongBits(t.returnRate()) == Double.doubleToLongBits(r.returnRate())
                        && (ResearchTradeCount.label(symbol, type, t).winner() ? 1 : 0) == r.label();
                if (!same) {
                    tradeMismatches++;
                    example(examples, symbol + " " + type + " trade " + i + " : moteur " + describe(t) + ", jeu "
                            + (r == null ? "absent" : r.entryDate() + " → " + r.exitDate() + " " + r.returnRate()));
                }
            }

            // 2 et 3. entrees examinees du moteur filtre depuis le debut du bloc principal
            for (Examined e : o.filtered().examined()) {
                Verdict v = o.verdicts().get(e.signalIndex());
                examinedAll++;
                switch (v.decision()) {
                    case ACCEPTER -> acceptedAll++;
                    case IGNORER -> ignoredAll++;
                    case HORS_DOMAINE -> outOfDomainAll++;
                }
                if (e.trade().entryDate().isBefore(principalFrom) || e.trade().reason() == ExitReason.END_OF_PERIOD) {
                    continue;
                }
                String id = symbol + ":" + type.name() + ":" + dates[e.entryIndex()];
                principalExamined++;
                examinedIds.add(id);
                DatasetRow row = byId.get(id);
                if (row != null && v.features() != null) {
                    for (Map.Entry<String, Double> f : row.features().entrySet()) {
                        featureCompared++;
                        if (!Objects.equals(v.features().get(f.getKey()), f.getValue())) {
                            featureMismatches++;
                            example(examples, id + " : " + f.getKey() + " filtre " + v.features().get(f.getKey())
                                    + ", CSV " + f.getValue());
                        }
                    }
                } else if (row != null) {
                    featureMismatches++;
                    example(examples, id + " : aucune variable préparée par le filtre (" + v.reason() + ")");
                }
                if (compareDecisions) {
                    IaService.Frozen frozen = principal.get(id);
                    if (frozen == null) {
                        continue;                                       // compte dans extraInEngine
                    }
                    decisionsCompared++;
                    if (v.probability() == null) {
                        decisionMismatches++;
                        maxGap = Double.POSITIVE_INFINITY;
                        example(examples, id + " : hors du domaine (" + v.reason() + ")");
                        continue;
                    }
                    double gap = Math.abs(v.probability() - frozen.probability());
                    maxGap = Math.max(maxGap, gap);
                    if (Double.doubleToLongBits(v.probability()) == Double.doubleToLongBits(frozen.probability())) {
                        identical++;
                    }
                    if ((v.decision() == Decision.ACCEPTER) != frozen.accepted()) {
                        decisionMismatches++;
                        example(examples, id + " : décision " + v.decision() + ", figée "
                                + (frozen.accepted() ? "ACCEPTER" : "IGNORER"));
                    }
                }
            }

            // 4. regle : chaque entree examinee du moteur filtre est une entree du moteur sans filtre, meme trade
            Map<Integer, Trade> unfilteredByEntry = new HashMap<>();
            o.unfiltered().examined().forEach(e -> unfilteredByEntry.put(e.entryIndex(), e.trade()));
            int realTrades = 0;
            for (Examined e : o.filtered().examined()) {
                ruleChecked++;
                Trade u = unfilteredByEntry.get(e.entryIndex());
                Trade f = e.trade();
                boolean same = u != null && u.entryDate().equals(f.entryDate()) && u.exitDate().equals(f.exitDate())
                        && u.reason() == f.reason() && u.bars() == f.bars()
                        && Math.abs(u.returnRate() - f.returnRate()) <= RULE_TOLERANCE;
                if (!same) {
                    ruleMismatches++;
                    example(examples, symbol + " " + type + " règle : entrée filtrée " + describe(f)
                            + ", sans filtre " + describe(u));
                }
                if (e.accepted()) {
                    realTrades++;
                }
            }
            if (realTrades != o.filtered().result().trades().size()) {
                ruleMismatches++;
                example(examples, symbol + " " + type + " règle : " + realTrades + " entrées acceptées pour "
                        + o.filtered().result().trades().size() + " trades filtrés");
            }

            // 5. appels un par un
            if (oneAtATime) {
                Outcome one = AiBacktestFilterService.simulate(data, model, type, StrategyRules.normalize(type, null),
                        ResearchBacktestService.RESEARCH_SETTINGS, null, null, null, client, true);
                serviceMs += one.serviceMs();
                serviceCalls += one.serviceCalls();
                oneChecked++;
                boolean same = one.result().trades().equals(o.result().trades())
                        && one.result().metrics().equals(o.result().metrics())
                        && one.filtered().examined().size() == o.filtered().examined().size();
                for (int i = 0; same && i < o.filtered().examined().size(); i++) {
                    Examined a = o.filtered().examined().get(i);
                    Examined b = one.filtered().examined().get(i);
                    Verdict va = o.verdicts().get(a.signalIndex());
                    Verdict vb = one.verdicts().get(b.signalIndex());
                    same = a.signalIndex() == b.signalIndex() && a.accepted() == b.accepted()
                            && va.decision() == vb.decision() && Objects.equals(va.probability(), vb.probability());
                }
                if (!same) {
                    oneMismatches++;
                    example(examples, symbol + " " + type + " : appels un par un différents des appels groupés");
                }
            }
        }

        // trades du bloc principal pour cet instrument
        Set<String> principalIds = new TreeSet<>();
        if (compareDecisions) {
            principal.keySet().stream().filter(id -> id.startsWith(symbol + ":")).forEach(principalIds::add);
        } else {
            byId.values().stream().filter(r -> r.symbol().equals(symbol) && !r.entryDate().isBefore(principalFrom))
                    .forEach(r -> principalIds.add(r.id()));
        }
        Set<String> missing = new TreeSet<>(principalIds);
        missing.removeAll(examinedIds);
        Set<String> extra = new TreeSet<>(examinedIds);
        extra.removeAll(principalIds);
        missing.stream().limit(3).forEach(id -> example(examples, id + " : trade du bloc principal non examiné"));
        extra.stream().limit(3).forEach(id -> example(examples, id + " : entrée examinée hors du bloc principal"));
        return new Checked(new SymbolReport(symbol, engineTrades, datasetRows, tradeMismatches, principalExamined,
                principalIds.size(), missing.size(), extra.size(), featureCompared, featureMismatches,
                decisionsCompared, decisionMismatches, identical, maxGap, ruleChecked, ruleMismatches, oneChecked,
                oneMismatches, examinedAll, acceptedAll, ignoredAll, outOfDomainAll, examples), serviceMs,
                serviceCalls);
    }

    /** Debut du bloc principal, lu dans la description du test (regles des blocs). */
    static LocalDate principalFrom(JsonNode description) {
        for (JsonNode blocks : List.of(description.path("rules").path("blocks"), description.path("blocks"))) {
            for (int i = 0; i < blocks.size(); i++) {
                JsonNode b = blocks.get(i);
                if (IaService.PRINCIPAL.equals(b.path("id").asString(""))) {
                    return LocalDate.parse(b.path("from").asString());
                }
            }
        }
        throw new IllegalArgumentException("description.json : bloc principal introuvable.");
    }

    /** Lignes du jeu pour les instruments demandes, groupees par « SYMBOLE:STRATEGIE », dans l'ordre du fichier. */
    static Map<String, List<DatasetRow>> datasetRows(List<String> csv, Set<String> symbols) {
        List<String> header = List.of(csv.get(0).split(",", -1));
        int id = index(header, "id");
        int symbol = index(header, "symbol");
        int strategy = index(header, "strategy");
        int entry = index(header, "entry_date");
        int exit = index(header, "exit_date");
        int label = index(header, "label");
        int returnRate = index(header, "return_rate");
        List<String> columns = ResearchDatasetService.featureColumns();
        int[] at = columns.stream().mapToInt(c -> index(header, c)).toArray();
        Map<String, List<DatasetRow>> out = new LinkedHashMap<>();
        for (String line : csv.subList(1, csv.size())) {
            if (line.isEmpty()) {
                continue;
            }
            String[] cells = line.split(",", -1);
            if (!symbols.contains(cells[symbol])) {
                continue;
            }
            Map<String, Double> features = new LinkedHashMap<>();
            for (int k = 0; k < at.length; k++) {
                String cell = cells[at[k]];
                features.put(columns.get(k), cell.isEmpty() ? null : Double.valueOf(cell));
            }
            DatasetRow row = new DatasetRow(cells[id], cells[symbol], StrategyType.valueOf(cells[strategy]),
                    LocalDate.parse(cells[entry]), LocalDate.parse(cells[exit]), Integer.parseInt(cells[label]),
                    Double.parseDouble(cells[returnRate]), features);
            out.computeIfAbsent(row.symbol() + ":" + row.strategy().name(), k -> new ArrayList<>()).add(row);
        }
        out.values().forEach(list -> list.sort((a, b) -> a.entryDate().compareTo(b.entryDate())));
        return out;
    }

    private static int index(List<String> header, String column) {
        int i = header.indexOf(column);
        if (i < 0) {
            throw new IllegalArgumentException("Colonne « " + column + " » absente du fichier.");
        }
        return i;
    }

    private static String describe(Trade t) {
        return t == null ? "absent" : t.entryDate() + " → " + t.exitDate() + " " + t.reason() + " " + t.returnRate();
    }

    private static void example(List<String> examples, String text) {
        if (examples.size() < MAX_EXAMPLES) {
            examples.add(text);
        }
    }

    private static int sum(List<SymbolReport> list, java.util.function.ToIntFunction<SymbolReport> f) {
        return list.stream().mapToInt(f).sum();
    }

    private JsonNode readJson(Path file) {
        try {
            return json.readTree(ResearchExportFiles.readText(file));
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Fichier JSON illisible : " + files.relative(file));
        }
    }
}
