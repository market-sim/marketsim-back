package tn.esprit.marketsim.analysis.research;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Module 3, donnees de recherche : empreinte SHA-256 d'un ensemble de barres (fonctions pures).
 *
 * <p>Une ligne par barre ({@link SnapshotRow#line()}), {@code symbole;date;open;high;low;close;volume;adjOpen;
 * adjHigh;adjLow;adjClose;adjVolume;dividende;facteur;source}, terminee par un saut de ligne. Les nombres sont
 * ecrits avec {@link Double#toString} (representation exacte la plus courte, identique apres relecture en base) ;
 * une valeur absente est vide. Les lignes sont triees par symbole puis par date EN JAVA (le tri de la base
 * dependrait de sa collation) : l'empreinte ne depend pas de l'ordre d'insertion.
 *
 * <p>Ne sont pas dans l'empreinte : les identifiants et la date d'import, qui ne sont pas des donnees de marche
 * (deux instantanes des memes cours ont la meme empreinte).
 */
public final class SnapshotHash {

    /** Ordre des lignes : symbole, puis date. */
    static final Comparator<SnapshotRow> ORDER = Comparator.comparing(SnapshotRow::symbol)
            .thenComparing(SnapshotRow::date);

    private SnapshotHash() {
    }

    /** Empreinte des lignes, quel que soit leur ordre. */
    public static String of(Collection<SnapshotRow> rows) {
        List<SnapshotRow> sorted = new ArrayList<>(rows);
        sorted.sort(ORDER);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponible", e);
        }
        for (SnapshotRow row : sorted) {
            digest.update((row.line() + '\n').getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
