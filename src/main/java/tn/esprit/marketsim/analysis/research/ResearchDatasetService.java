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
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Exclusion;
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
 *
 * <p>Deux portees ({@link Scope}) :
 * <ul>
 *   <li>{@code KEPT} (jeu de meta-labeling, etape 7) : les exemples gardes par le decoupage fixe 2018 / 2021 ;</li>
 *   <li>{@code ALL_CLOSED} (jeu complet, phase 4) : tous les trades fermes par leur strategie, purges et marges
 *       compris, avec une colonne {@code exclusion} qui donne, pour information, la raison du decoupage fixe. Il sert a
 *       la validation glissante, qui refait sa propre purge et sa propre marge a chaque pli. Les trades fermes de
 *       force en fin de periode restent exclus. Variables et poids identiques ligne a ligne.</li>
 * </ul>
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

    /** Portee de l'export : exemples gardes par le decoupage fixe, ou tous les trades fermes par leur strategie. */
    public enum Scope { KEPT, ALL_CLOSED }

    /**
     * Une ligne du jeu de donnees. {@code features} : variables numeriques dans l'ordre de {@link ResearchFeatures#NUMERIC} ;
     * {@code exclusion} : raison du retrait dans le decoupage fixe (null = garde), PURGE ou MARGIN.
     */
    public record Row(String id, String symbol, ResearchCategory category, StrategyType strategy, LocalDate signalDate,
                      LocalDate entryDate, LocalDate exitDate, Assignment assignment, Exclusion exclusion,
                      double weight, double[] features, int label, double returnRate, double pnl) {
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
    record Built(Prepared prepared, Scope scope, List<Row> rows, List<String> csv) {
    }

    /** Description seulement (rien n'est ecrit). */
    @Transactional(readOnly = true)
    public Description describe(Long snapshotId) {
        return description(build(snapshotId, Scope.KEPT));
    }

    /** Ecrit le CSV et la description JSON hors du depot (exemples gardes par le decoupage fixe). */
    @Transactional(readOnly = true)
    public ExportResult export(Long snapshotId) {
        return export(snapshotId, Scope.KEPT);
    }

    /** Ecrit le jeu COMPLET (tous les trades fermes par leur strategie) et sa description hors du depot. */
    @Transactional(readOnly = true)
    public ExportResult exportAllClosed(Long snapshotId) {
        return export(snapshotId, Scope.ALL_CLOSED);
    }

    /**
     * Lignes du jeu COMPLET d'un instantane (memes lignes, memes variables que {@link #exportAllClosed}), sans rien
     * ecrire : le service IA (phase 6) en tire les variables envoyees au modele, par le meme calcul que l'export.
     */
    @Transactional(readOnly = true)
    public List<Row> allClosedRows(Long snapshotId) {
        return build(snapshotId, Scope.ALL_CLOSED).rows();
    }

    /** Variables m3-features-v1 du modele, dans l'ordre du CSV : 15 numeriques puis 9 indicatrices. */
    public static List<String> featureColumns() {
        List<String> columns = new ArrayList<>();
        ResearchFeatures.NUMERIC.forEach(f -> columns.add(f.name()));
        columns.addAll(oneHotColumns());
        return columns;
    }

    /**
     * Variables d'une ligne pour le modele (phase 6), dans l'ordre de {@link #featureColumns()} : les memes valeurs que
     * les cellules du CSV ({@link #csv}), une valeur non calculable (NaN, cellule vide) devient null, les indicatrices
     * valent 0 ou 1.
     */
    public static Map<String, Double> modelFeatures(Row r) {
        return modelFeatures(r.features(), r.category(), r.strategy());
    }

    /**
     * Variables numeriques au jour du signal (indice {@code signal} de la serie), dans l'ordre de
     * {@link ResearchFeatures#NUMERIC}, lues dans le calcul de {@link ResearchFeatures#compute} fait sur toute la serie :
     * la valeur au jour J n'utilise que les seances 0 a J. Meme fonction pour l'export du jeu de donnees et pour le
     * filtre IA du backtest (phase 7).
     */
    public static double[] numericFeaturesAt(Map<String, double[]> features, int signal) {
        double[] values = new double[ResearchFeatures.NUMERIC.size()];
        for (int k = 0; k < values.length; k++) {
            values[k] = features.get(ResearchFeatures.NUMERIC.get(k).name())[signal];
        }
        return values;
    }

    /**
     * Variables du modele, dans l'ordre de {@link #featureColumns()}, a partir des variables numeriques d'un jour, de
     * la categorie de l'instrument et de la strategie : NaN devient null, les indicatrices valent 0 ou 1.
     */
    public static Map<String, Double> modelFeatures(double[] numeric, ResearchCategory category,
                                                    StrategyType strategy) {
        Map<String, Double> values = new LinkedHashMap<>();
        for (int k = 0; k < ResearchFeatures.NUMERIC.size(); k++) {
            double v = numeric[k];
            values.put(ResearchFeatures.NUMERIC.get(k).name(), Double.isNaN(v) ? null : v);
        }
        for (ResearchCategory c : ResearchCategory.values()) {
            values.put("cat_" + c.name().toLowerCase(Locale.ROOT), c == category ? 1.0 : 0.0);
        }
        for (StrategyType s : StrategyType.values()) {
            values.put("strat_" + s.name().toLowerCase(Locale.ROOT), s == strategy ? 1.0 : 0.0);
        }
        return values;
    }

    private ExportResult export(Long snapshotId, Scope scope) {
        Built built = build(snapshotId, scope);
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

    Built build(Long snapshotId, Scope scope) {
        Prepared prepared = counts.prepare(snapshotId);
        Map<String, ResearchCategory> categories = new HashMap<>();
        for (String symbol : prepared.series().keySet()) {
            categories.put(symbol, instruments.findBySymbol(symbol).map(ResearchInstrument::getCategory).orElse(null));
        }
        List<Row> rows = rows(prepared, categories, scope);
        return new Built(prepared, scope, rows, csv(rows, scope));
    }

    /** Lignes du jeu de meta-labeling (exemples gardes). */
    static List<Row> rows(Prepared prepared, Map<String, ResearchCategory> categories) {
        return rows(prepared, categories, Scope.KEPT);
    }

    /**
     * Lignes du jeu de donnees (fonction pure), dans l'ordre des exemples (instrument, strategie, date d'entree).
     * Le poids d'une ligne ne depend que de son trade et de TOUS les trades fermes par une strategie : il est le meme
     * quelle que soit la portee.
     */
    static List<Row> rows(Prepared prepared, Map<String, ResearchCategory> categories, Scope scope) {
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
        Predicate<Example> included = scope == Scope.KEPT ? Example::kept
                : e -> e.exclusion() != Exclusion.END_OF_PERIOD;
        List<Example> kept = prepared.examples().stream().filter(included).toList();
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
            double[] values = numericFeaturesAt(features.get(t.symbol()), signal);
            rows.add(new Row(t.symbol() + ":" + t.strategy().name() + ":" + t.entryDate(), t.symbol(),
                    categories.get(t.symbol()), t.strategy(), s.dates()[signal], t.entryDate(), t.exitDate(),
                    e.assignment(), e.exclusion(), weights.get(e), values, t.winner() ? 1 : 0, t.returnRate(),
                    t.pnl()));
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
        return header(Scope.KEPT);
    }

    /** En-tete ; le jeu complet a en plus la colonne {@code exclusion}, apres {@code assignment}. */
    static List<String> header(Scope scope) {
        List<String> columns = new ArrayList<>(List.of("id", "symbol", "category", "strategy", "signal_date",
                "entry_date", "exit_date", "assignment"));
        if (scope == Scope.ALL_CLOSED) {
            columns.add("exclusion");
        }
        columns.add("weight");
        ResearchFeatures.NUMERIC.forEach(f -> columns.add(f.name()));
        columns.addAll(oneHotColumns());
        columns.addAll(List.of("label", "return_rate", "pnl"));
        return columns;
    }

    /** CSV du jeu de meta-labeling (exemples gardes). */
    static List<String> csv(List<Row> rows) {
        return csv(rows, Scope.KEPT);
    }

    /** CSV : virgule, point decimal, dates ISO, UTF-8 ; valeur non calculable = vide ; exemple garde = exclusion vide. */
    static List<String> csv(List<Row> rows, Scope scope) {
        List<String> lines = new ArrayList<>(rows.size() + 1);
        lines.add(String.join(",", header(scope)));
        for (Row r : rows) {
            List<String> cells = new ArrayList<>(List.of(r.id(), r.symbol(),
                    r.category() == null ? "" : r.category().name(), r.strategy().name(), r.signalDate().toString(),
                    r.entryDate().toString(), r.exitDate().toString(), r.assignment().name()));
            if (scope == Scope.ALL_CLOSED) {
                cells.add(r.exclusion() == null ? "" : r.exclusion().name());
            }
            cells.add(num(r.weight()));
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
        if (built.scope() == Scope.ALL_CLOSED) {
            split.put("scope", "jeu complet : tous les trades fermés par leur stratégie, y compris ceux que le "
                    + "découpage fixe retire (purge, marge) ; la colonne exclusion donne cette raison pour information "
                    + "(vide = gardé) ; la validation glissante refait sa propre purge et sa propre marge à chaque pli");
        }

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

        String first = built.scope() == Scope.KEPT
                ? "Un exemple par trade gardé après purge et marge (mêmes règles que le comptage)."
                : "Un exemple par trade fermé par sa stratégie (jeu complet) ; les lignes gardées sont identiques à "
                        + "celles du jeu de meta-labeling (mêmes variables, même poids).";
        List<String> notes = List.of(first,
                "Aucune variable n'utilise une séance postérieure au jour du signal ; pas de volume.",
                "Valeur vide = non calculable (historique trop court, division par zéro), jamais inventée.",
                "return_rate et pnl sont des résultats du trade (connus après la sortie) : ce ne sont pas des variables.");
        String prefix = built.scope() == Scope.KEPT ? "" : "all-";
        return new Description("meta-labeling-" + prefix + base, p.snapshot().getId(), p.snapshot().getName(),
                p.snapshot().getSha256(), ResearchFeatures.VERSION, sha256(built.csv()),
                "research-dataset-" + prefix + base + ".csv", rows.size(),
                header(built.scope()).size(), labeling, split, WEIGHT_DEFINITION, variables, blocks, empty, notes,
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
    }
}
