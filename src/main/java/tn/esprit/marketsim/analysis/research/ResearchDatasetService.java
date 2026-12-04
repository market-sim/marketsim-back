package tn.esprit.marketsim.analysis.research;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;
import tn.esprit.marketsim.analysis.research.ResearchTradeCountService.Prepared;
import tn.esprit.marketsim.common.Hashing;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : jeu de donnees de meta-labeling d'un instantane (etape 7).
 *
 * <p>Il reutilise les exemples deja etiquetes et repartis par le comptage ({@link ResearchTradeCountService#prepare} :
 * memes trades, meme purge, meme marge) : un exemple par trade garde (bloc final attribue, non exclu). Reponse = 1 si
 * le resultat net du trade, frais deduits, est strictement positif, sinon 0. Variables ({@link ResearchFeatures}) au
 * jour du signal : la seance qui precede l'entree (le moteur execute a la cloture J+1 le signal de la cloture J).
 * Poids : unicite moyenne parmi les trades du meme instrument ({@link ExampleWeights}).
 *
 * <p>L'export ecrit un CSV et un fichier de description JSON dans le dossier HORS du depot
 * ({@code app.analysis.research.export-dir}). L'empreinte du jeu de donnees est le SHA-256 du CSV : meme instantane,
 * meme CSV, meme empreinte (aucune date de generation dans le CSV).
 */
@Service
public class ResearchDatasetService {

    static final String WEIGHT_DEFINITION = "Moyenne, sur chaque séance de la vie du trade (de l'entrée à la sortie, "
            + "incluses), de 1 / nombre de trades ouverts ce jour-là sur le même instrument (toutes stratégies, trades "
            + "fermés par une stratégie ; les trades fermés de force en fin de période ne comptent pas).";

    private final ResearchTradeCountService counts;
    private final ResearchInstrumentRepository instruments;
    private final JsonMapper json;
    private final Path exportDir;

    public ResearchDatasetService(ResearchTradeCountService counts, ResearchInstrumentRepository instruments,
                                  JsonMapper json,
                                  @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}")
                                  String exportDir) {
        this.counts = counts;
        this.instruments = instruments;
        this.json = json;
        this.exportDir = Path.of(exportDir);
    }

    /** Une ligne du jeu de donnees. {@code features} : variables numeriques dans l'ordre de {@link ResearchFeatures#NUMERIC}. */
    public record Row(String id, String symbol, ResearchCategory category, StrategyType strategy, LocalDate signalDate,
                      LocalDate entryDate, LocalDate exitDate, Assignment assignment, double weight, double[] features,
                      int label, double returnRate, double pnl) {
    }

    /** Exemples d'un bloc par classe. */
    public record BlockCount(Assignment block, int examples, int label1, int label0, double weightSum) {
    }

    /** Description du jeu de donnees (contenu du fichier JSON, sans les lignes). */
    public record Description(String name, Long snapshotId, String snapshotName, String snapshotSha256,
                              String featureVersion, String datasetSha256, String csvFile, int rows, int columns,
                              Map<String, Object> labeling, Map<String, Object> split, String weights,
                              List<Map<String, String>> variables, List<BlockCount> countsByBlock,
                              Map<String, Integer> emptyValues, List<String> notes, LocalDateTime generatedAt) {
    }

    /** Resultat de l'export. */
    public record ExportResult(String directory, String csvFile, String descriptionFile, Description description) {
    }

    /** Jeu de donnees et texte de son CSV. */
    record Built(Prepared prepared, List<Row> rows, List<String> csv) {
    }

    /** Description seulement (rien n'est ecrit). */
    @Transactional(readOnly = true)
    public Description describe(Long snapshotId) {
        return description(build(snapshotId));
    }

    /** Ecrit le CSV et la description JSON hors du depot. */
    @Transactional(readOnly = true)
    public ExportResult export(Long snapshotId) {
        Built built = build(snapshotId);
        Description d = description(built);
        Path csvPath = exportDir.resolve(d.csvFile());
        Path jsonPath = exportDir.resolve(d.csvFile().replace(".csv", ".json"));
        try {
            Files.createDirectories(exportDir);
            Files.write(csvPath, built.csv(), StandardCharsets.UTF_8);
            Files.writeString(jsonPath, json.writerWithDefaultPrettyPrinter().writeValueAsString(d),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Export impossible dans " + exportDir.toAbsolutePath() + " : "
                    + e.getMessage(), e);
        }
        return new ExportResult(exportDir.toAbsolutePath().toString(), csvPath.getFileName().toString(),
                jsonPath.getFileName().toString(), d);
    }

    Built build(Long snapshotId) {
        Prepared prepared = counts.prepare(snapshotId);
        Map<String, ResearchCategory> categories = new HashMap<>();
        for (String symbol : prepared.series().keySet()) {
            categories.put(symbol, instruments.findBySymbol(symbol).map(ResearchInstrument::getCategory).orElse(null));
        }
        List<Row> rows = rows(prepared, categories);
        return new Built(prepared, rows, csv(rows));
    }

    /** Lignes du jeu de donnees (fonction pure), dans l'ordre des exemples (instrument, strategie, date d'entree). */
    static List<Row> rows(Prepared prepared, Map<String, ResearchCategory> categories) {
        // variables de chaque instrument, calculees une fois sur toute sa serie
        Map<String, Map<String, double[]>> features = new HashMap<>();
        prepared.series().forEach((symbol, s) -> features.put(symbol,
                ResearchFeatures.compute(s.adjOpen(), s.adjHigh(), s.adjLow(), s.adjClose())));

        // poids : chevauchement avec tous les trades fermes par une strategie sur le meme instrument
        Map<String, List<int[]>> open = new HashMap<>();
        for (LabeledTrade t : prepared.trades()) {
            if (!t.endOfPeriod()) {
                open.computeIfAbsent(t.symbol(), k -> new ArrayList<>()).add(range(prepared, t));
            }
        }
        List<Example> kept = prepared.examples().stream().filter(Example::kept).toList();
        Map<String, List<Example>> bySymbol = new LinkedHashMap<>();
        kept.forEach(e -> bySymbol.computeIfAbsent(e.trade().symbol(), k -> new ArrayList<>()).add(e));
        Map<Example, Double> weights = new HashMap<>();
        bySymbol.forEach((symbol, list) -> {
            double[] w = ExampleWeights.averageUniqueness(prepared.series().get(symbol).size(), open.get(symbol),
                    list.stream().map(e -> range(prepared, e.trade())).toList());
            for (int i = 0; i < list.size(); i++) {
                weights.put(list.get(i), w[i]);
            }
        });

        List<Row> rows = new ArrayList<>(kept.size());
        for (Example e : kept) {
            LabeledTrade t = e.trade();
            SnapshotSeries s = prepared.series().get(t.symbol());
            int entry = Arrays.binarySearch(s.dates(), t.entryDate());
            int signal = entry - 1;                                      // cloture J, veille de l'execution
            Map<String, double[]> f = features.get(t.symbol());
            double[] values = new double[ResearchFeatures.NUMERIC.size()];
            for (int k = 0; k < values.length; k++) {
                values[k] = f.get(ResearchFeatures.NUMERIC.get(k).name())[signal];
            }
            rows.add(new Row(t.symbol() + ":" + t.strategy().name() + ":" + t.entryDate(), t.symbol(),
                    categories.get(t.symbol()), t.strategy(), s.dates()[signal], t.entryDate(), t.exitDate(),
                    e.assignment(), weights.get(e), values, t.winner() ? 1 : 0, t.returnRate(), t.pnl()));
        }
        return rows;
    }

    /** [indice d'entree, indice de sortie] du trade dans la serie de son instrument. */
    private static int[] range(Prepared prepared, LabeledTrade t) {
        LocalDate[] dates = prepared.series().get(t.symbol()).dates();
        return new int[] { Arrays.binarySearch(dates, t.entryDate()), Arrays.binarySearch(dates, t.exitDate()) };
    }

    // ----- CSV -----

    /** Colonnes indicatrices (codage 0 / 1) de la categorie d'actif et du type de strategie. */
    static List<String> oneHotColumns() {
        List<String> columns = new ArrayList<>();
        for (ResearchCategory c : ResearchCategory.values()) {
            columns.add("cat_" + c.name().toLowerCase(Locale.ROOT));
        }
        for (StrategyType s : StrategyType.values()) {
            columns.add("strat_" + s.name().toLowerCase(Locale.ROOT));
        }
        return columns;
    }

    static List<String> header() {
        List<String> columns = new ArrayList<>(List.of("id", "symbol", "category", "strategy", "signal_date",
                "entry_date", "exit_date", "assignment", "weight"));
        ResearchFeatures.NUMERIC.forEach(f -> columns.add(f.name()));
        columns.addAll(oneHotColumns());
        columns.addAll(List.of("label", "return_rate", "pnl"));
        return columns;
    }

    /** CSV : virgule, point decimal, dates ISO, UTF-8 ; valeur non calculable = vide. */
    static List<String> csv(List<Row> rows) {
        List<String> lines = new ArrayList<>(rows.size() + 1);
        lines.add(String.join(",", header()));
        for (Row r : rows) {
            List<String> cells = new ArrayList<>(List.of(r.id(), r.symbol(),
                    r.category() == null ? "" : r.category().name(), r.strategy().name(), r.signalDate().toString(),
                    r.entryDate().toString(), r.exitDate().toString(), r.assignment().name(), num(r.weight())));
            for (double v : r.features()) {
                cells.add(num(v));
            }
            for (ResearchCategory c : ResearchCategory.values()) {
                cells.add(c == r.category() ? "1" : "0");
            }
            for (StrategyType s : StrategyType.values()) {
                cells.add(s == r.strategy() ? "1" : "0");
            }
            cells.addAll(List.of(String.valueOf(r.label()), num(r.returnRate()), num(r.pnl())));
            lines.add(String.join(",", cells));
        }
        return lines;
    }

    /** Empreinte du jeu de donnees : SHA-256 du CSV (lignes separees par un saut de ligne). */
    static String sha256(List<String> csv) {
        return Hashing.sha256Hex(String.join("\n", csv) + "\n");
    }

    private static String num(double v) {
        return Double.isNaN(v) ? "" : Double.toString(v);
    }

    /** Variable decrite dans le JSON, champs dans un ordre fixe. */
    private static Map<String, String> variable(String name, String kind, String definition) {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("name", name);
        v.put("kind", kind);
        v.put("definition", definition);
        return v;
    }

    // ----- description -----

    private static Description description(Built built) {
        Prepared p = built.prepared();
        List<Row> rows = built.rows();
        String base = p.snapshot().getName().replaceAll("[^A-Za-z0-9._-]", "_");

        Map<String, Object> labeling = new LinkedHashMap<>();
        labeling.put("settings", ResearchBacktestService.RESEARCH_SETTINGS);
        labeling.put("label", "1 si le résultat net du trade (frais de 0,1 % par ordre déduits) est strictement "
                + "positif, sinon 0");
        labeling.put("signalDate", "Séance qui précède l'entrée : le signal est calculé à la clôture J, l'ordre "
                + "exécuté à la clôture J+1 ; toutes les variables sont calculées à la clôture J");
        Map<String, Object> strategies = new LinkedHashMap<>();
        for (StrategyType type : StrategyType.values()) {
            strategies.put(type.name(), StrategyRules.normalize(type, null));
        }
        labeling.put("strategies", strategies);
        labeling.put("prices", "Prix ajustés des divisions et des dividendes (convention du module 3)");

        Map<String, Object> split = new LinkedHashMap<>();
        split.put("train", "entrée ≤ 2017-12-31");
        split.put("validation", "entrée du 2018-01-01 au 2020-12-31");
        split.put("test", "entrée ≥ 2021-01-01");
        split.put("unseenAsset", ResearchTradeCount.UNSEEN_SYMBOL + " (test « actif jamais vu » uniquement)");
        split.put("purge", "exemple retiré si son trade se termine au début du bloc suivant ou après");
        split.put("marginSessions", ResearchDatasetSplit.MARGIN_SESSIONS);
        split.put("excludedEndOfPeriod", "trades fermés de force le dernier jour exclus");

        List<Map<String, String>> variables = new ArrayList<>();
        ResearchFeatures.NUMERIC.forEach(f -> variables.add(variable(f.name(), "numérique", f.definition())));
        oneHotColumns().forEach(c -> variables.add(variable(c, "indicatrice 0/1",
                c.startsWith("cat_") ? "Catégorie d'actif = " + c.substring(4).toUpperCase(Locale.ROOT)
                        : "Type de stratégie = " + c.substring(6).toUpperCase(Locale.ROOT))));

        List<BlockCount> blocks = new ArrayList<>();
        for (Assignment a : Assignment.values()) {
            List<Row> in = rows.stream().filter(r -> r.assignment() == a).toList();
            int ones = (int) in.stream().filter(r -> r.label() == 1).count();
            double weightSum = in.stream().mapToDouble(Row::weight).sum();
            blocks.add(new BlockCount(a, in.size(), ones, in.size() - ones, Math.round(weightSum * 100) / 100.0));
        }

        Map<String, Integer> empty = new LinkedHashMap<>();
        for (int k = 0; k < ResearchFeatures.NUMERIC.size(); k++) {
            final int index = k;
            empty.put(ResearchFeatures.NUMERIC.get(k).name(),
                    (int) rows.stream().filter(r -> Double.isNaN(r.features()[index])).count());
        }

        List<String> notes = List.of(
                "Un exemple par trade gardé après purge et marge (mêmes règles que le comptage).",
                "Aucune variable n'utilise une séance postérieure au jour du signal ; pas de volume.",
                "Valeur vide = non calculable (historique trop court, division par zéro), jamais inventée.",
                "return_rate et pnl sont des résultats du trade (connus après la sortie) : ce ne sont pas des variables.");
        return new Description("meta-labeling-" + base, p.snapshot().getId(), p.snapshot().getName(),
                p.snapshot().getSha256(), ResearchFeatures.VERSION, sha256(built.csv()), "research-dataset-" + base + ".csv", rows.size(),
                header().size(), labeling, split, WEIGHT_DEFINITION, variables, blocks, empty, notes,
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
    }
}
