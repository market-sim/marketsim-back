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
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tn.esprit.marketsim.common.Hashing;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : export des prix AJUSTES d'un instantane fige (ouverture, plus haut, plus bas,
 * cloture, volume ajuste) en CSV, pour les calculs Python hors ligne (regimes de marche). Le fichier va dans le
 * dossier d'export HORS du depot ; sa description JSON donne l'instantane d'origine et l'empreinte du CSV (SHA-256
 * des lignes jointes par un saut de ligne), que le script verifie avant tout calcul.
 */
@Service
public class ResearchPriceExportService {

    private final SnapshotSeriesLoader loader;
    private final JsonMapper json;
    private final Path exportDir;

    public ResearchPriceExportService(SnapshotSeriesLoader loader, JsonMapper json,
                                      @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}")
                                      String exportDir) {
        this.loader = loader;
        this.json = json;
        this.exportDir = Path.of(exportDir);
    }

    /** Un instrument de l'export. */
    public record InstrumentRange(String symbol, int rows, LocalDate firstDate, LocalDate lastDate) {
    }

    /** Description de l'export (contenu du fichier JSON). */
    public record Description(String name, Long snapshotId, String snapshotName, String snapshotSha256,
                              String csvFile, String sha256, int rows, List<InstrumentRange> instruments,
                              String prices, LocalDateTime generatedAt) {
    }

    public record ExportResult(String directory, String csvFile, String descriptionFile, Description description) {
    }

    @Transactional(readOnly = true)
    public ExportResult export(Long snapshotId) {
        ResearchSnapshot snapshot = loader.snapshot(snapshotId);
        List<String> lines = new ArrayList<>();
        lines.add("symbol,date,adj_open,adj_high,adj_low,adj_close,adj_volume");
        List<InstrumentRange> ranges = new ArrayList<>();
        for (String symbol : loader.symbols(snapshot)) {
            SnapshotSeries s = loader.load(snapshot, symbol);
            lines.addAll(csvLines(s));
            ranges.add(new InstrumentRange(s.symbol(), s.size(), s.dates()[0], s.dates()[s.size() - 1]));
        }
        String base = snapshot.getName().replaceAll("[^A-Za-z0-9._-]", "_");
        String csvFile = "research-prices-" + base + ".csv";
        Description d = new Description("prices-" + base, snapshot.getId(), snapshot.getName(), snapshot.getSha256(),
                csvFile, sha256(lines), lines.size() - 1, ranges,
                "Prix ajustés des divisions et des dividendes ; volume ajusté des divisions (vide si absent)",
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
        Path csvPath = exportDir.resolve(csvFile);
        Path jsonPath = exportDir.resolve(csvFile.replace(".csv", ".json"));
        try {
            Files.createDirectories(exportDir);
            Files.write(csvPath, lines, StandardCharsets.UTF_8);
            Files.writeString(jsonPath, json.writerWithDefaultPrettyPrinter().writeValueAsString(d),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Export impossible dans " + exportDir.toAbsolutePath() + " : "
                    + e.getMessage(), e);
        }
        return new ExportResult(exportDir.toAbsolutePath().toString(), csvFile, jsonPath.getFileName().toString(), d);
    }

    /** Lignes CSV d'un instrument : nombres en Double.toString (pleine precision), volume absent = vide. */
    static List<String> csvLines(SnapshotSeries s) {
        List<String> lines = new ArrayList<>(s.size());
        for (int i = 0; i < s.size(); i++) {
            lines.add(String.join(",", s.symbol(), s.dates()[i].toString(), Double.toString(s.adjOpen()[i]),
                    Double.toString(s.adjHigh()[i]), Double.toString(s.adjLow()[i]), Double.toString(s.adjClose()[i]),
                    Double.isNaN(s.adjVolume()[i]) ? "" : Double.toString(s.adjVolume()[i])));
        }
        return lines;
    }

    /** Empreinte : SHA-256 des lignes jointes par un saut de ligne (independante des fins de ligne Windows). */
    static String sha256(List<String> lines) {
        return Hashing.sha256Hex(String.join("\n", lines) + "\n");
    }
}
