package tn.esprit.marketsim.analysis.research;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;

import tn.esprit.marketsim.common.Hashing;
import tn.esprit.marketsim.common.NotFoundException;

/**
 * Module 3, donnees de recherche : acces aux fichiers du dossier d'export ({@code app.analysis.research.export-dir}),
 * HORS du depot. Partage par les enregistrements (jeux de donnees, modeles, regimes) pour qu'ils appliquent les
 * memes regles :
 * <ul>
 *   <li>un fichier n'est lu que DANS ce dossier : un chemin qui en sort (absolu ailleurs, {@code ..}) est refuse,
 *       pour qu'une route ne puisse pas lire n'importe quel fichier du serveur ;</li>
 *   <li>les chemins enregistres sont RELATIFS a ce dossier, avec des « / » : ils restent valables sur une autre
 *       machine qui a les memes fichiers ;</li>
 *   <li>l'empreinte d'un CSV porte sur ses lignes jointes par un saut de ligne (independante des fins de ligne).</li>
 * </ul>
 */
public class ResearchExportFiles {

    private final Path exportDir;

    public ResearchExportFiles(String exportDir) {
        this.exportDir = Path.of(exportDir).toAbsolutePath().normalize();
    }

    /** Chemin d'un fichier DANS le dossier d'export ; tout chemin qui en sort est refuse. */
    public Path inExportDir(String file) {
        if (file == null || file.isBlank()) {
            throw new IllegalArgumentException("Fichier manquant : donnez un chemin relatif au dossier d'export.");
        }
        Path path = exportDir.resolve(file.trim()).normalize();
        if (!path.startsWith(exportDir)) {
            throw new IllegalArgumentException("Le fichier doit se trouver dans le dossier d'export des données de "
                    + "recherche (app.analysis.research.export-dir).");
        }
        if (!Files.isRegularFile(path)) {
            throw new NotFoundException("Fichier introuvable dans le dossier d'export : " + relative(path));
        }
        return path;
    }

    /** Fichier voisin d'un autre, verifie comme {@link #inExportDir}. */
    public Path sibling(Path file, String name) {
        return inExportDir(relative(file.resolveSibling(name)));
    }

    /** Chemin relatif au dossier d'export, avec des « / » (le meme sur toute machine). */
    public String relative(Path path) {
        return exportDir.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /** Lignes d'un fichier texte UTF-8. */
    public static List<String> lines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Lecture impossible : " + file.getFileName(), e);
        }
    }

    /** Empreinte d'un CSV : SHA-256 des lignes jointes par un saut de ligne. */
    public static String csvSha256(Path csv) {
        return csvSha256(lines(csv));
    }

    public static String csvSha256(List<String> lines) {
        return Hashing.sha256Hex(String.join("\n", lines) + "\n");
    }

    /** Empreinte d'un fichier binaire (octets bruts). */
    public static String fileSha256(Path file) {
        try {
            return HexFormat.of().formatHex(Hashing.sha256(Files.readAllBytes(file)));
        } catch (IOException e) {
            throw new UncheckedIOException("Lecture impossible : " + file.getFileName(), e);
        }
    }

    public static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Lecture impossible : " + file.getFileName(), e);
        }
    }
}
