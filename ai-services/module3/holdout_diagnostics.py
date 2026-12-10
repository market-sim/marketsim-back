"""
Phase 5 : diagnostics d'affichage du test, AJOUTES APRES LES RESULTATS.

Ils relisent les sorties officielles du test (predictions.csv et description.json du dossier « test ») sans les
modifier, et ne changent ni les regles, ni les modeles, ni les seuils, ni la conclusion. Aucune decision n'en depend.
Ils decoupent le bloc principal par classe d'actifs, par strategie et par annee d'entree, et resument les
probabilites des deux regressions face a leur seuil fige. Simple description : aucun intervalle de confiance, et
plusieurs groupes ont peu de trades.

Script separe : holdout.py et les trois scripts cites par le manifeste du gel restent ceux du commit du gel.
Sorties dans un dossier neuf, jamais ecrase : diagnostics.csv, diagnostics.json, diagnostics.html.

Lancement : python holdout_diagnostics.py --test <dossier du test> --out <dossier neuf>
"""
import argparse
import html as html_lib
import io
import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd

import holdout as ho
import meta_labeling as ml
import regimes as rg
import walk_forward as wf

ADDED_AFTER_RESULTS = ("Diagnostics ajoutés après les résultats du test : simple description du bloc principal, sans "
                       "intervalle de confiance ni effet sur la conclusion ; plusieurs groupes ont peu de trades.")
BLOCK = "principal"
CLASS_LABELS = {"secteurs": "Secteurs américains (SPDR)", "international": "International",
                "obligations": "Obligations", "matieres_premieres": "Matières premières", "actions": "Actions"}
GROUPINGS = [("classe", "Classe d'actifs"), ("strategie", "Stratégie"), ("annee", "Année d'entrée")]
COLUMNS = ["grouping", "group", "approach", "trades", "accepted", "acceptedShare", "winRateAll",
           "meanReturnAccepted", "meanReturnAll", "delta"]


def instrument_class(symbol):
    """Classe d'un instrument du test, d'apres les listes ecrites avant le tirage (remplacants compris)."""
    for group, items in list(ho.ETF_UNIVERSE.items()) + list(ho.ETF_SUBSTITUTES.items()):
        if symbol in {s for s, *_ in items}:
            return "international" if group.startswith("international") else group
    if symbol in ho.DOW_2008:
        return "actions"
    raise ValueError(f"{symbol} : classe inconnue")


def load_official(test_dir: Path):
    """Sorties officielles du test, verifiees par l'empreinte notee dans leur description."""
    description = json.loads((test_dir / "description.json").read_text(encoding="utf-8"))
    text = (test_dir / "predictions.csv").read_bytes().decode("utf-8")
    digest = rg.sha256_lines(text)
    if digest != description["outputs"]["predictions.csv"]:
        sys.exit("predictions.csv n'est pas celui décrit par description.json : diagnostics arrêtés.")
    pred = pd.read_csv(io.StringIO(text), parse_dates=["entry_date"])
    return pred, description, digest


def group_records(pred, grouping, key):
    """Pour chaque groupe et chaque approche : parts acceptees et rendements moyens (non ponderes)."""
    records = []
    for group, g in pred.groupby(key, sort=True):
        r = g.return_rate.to_numpy(dtype=float)
        mean_all = float(r.mean())
        for n in ho.APPROACHES:
            acc = g["accepted_" + n].to_numpy(dtype=bool)
            mean_acc = float(r[acc].mean()) if acc.any() else None
            records.append({"grouping": grouping, "group": str(group), "approach": n, "trades": int(len(g)),
                            "accepted": int(acc.sum()), "acceptedShare": float(acc.mean()),
                            "winRateAll": float(g.label.mean()), "meanReturnAccepted": mean_acc,
                            "meanReturnAll": mean_all,
                            "delta": None if mean_acc is None else mean_acc - mean_all})
    return records


def probability_summary(pred, thresholds):
    """Probabilites des deux regressions dans le bloc principal, face a leur seuil fige."""
    out = {}
    for n in (ho.V1, ho.RETAINED):
        p = pred["p_" + n].to_numpy(dtype=float)
        out[n] = {"threshold": thresholds[n], "p10": float(np.percentile(p, 10)), "median": float(np.median(p)),
                  "p90": float(np.percentile(p, 90)), "shareAtOrAboveThreshold": float((p >= thresholds[n]).mean())}
    return out


def diagnostics(test_dir: Path, out: Path, log=print):
    test_dir, out = Path(test_dir), Path(out)
    if out.exists():
        sys.exit(f"{out} existe déjà : les diagnostics ne sont jamais écrasés.")
    pred, description, digest = load_official(test_dir)
    pred = pred[pred.block == BLOCK].copy()
    pred["classe"] = [CLASS_LABELS[instrument_class(s)] for s in pred.symbol]
    pred["strategie"] = pred.strategy
    pred["annee"] = pred.entry_date.dt.year
    records = []
    for key, _ in GROUPINGS:
        records += group_records(pred, key, key)
    probs = probability_summary(pred, description["thresholds"])
    doc = {"note": ADDED_AFTER_RESULTS, "block": BLOCK, "trades": int(len(pred)),
           "inputs": {"test": test_dir.as_posix(), "predictionsSha256": digest,
                      "manifestSha256": description["frozen"]["manifestSha256"],
                      "commit": description["commit"]["commit"]},
           "classes": {s: instrument_class(s) for s in sorted(pred.symbol.unique())},
           "probabilities": probs, "groups": records}
    out.mkdir(parents=True)
    (out / "diagnostics.csv").write_text(wf.csv_text(records, COLUMNS), encoding="utf-8", newline="")
    (out / "diagnostics.json").write_text(ho.json_text(doc), encoding="utf-8")
    (out / "diagnostics.html").write_text(report_html(doc), encoding="utf-8", newline="")
    log(f"Diagnostics écrits dans {out}")
    return doc


def report_html(doc):
    esc = html_lib.escape

    def pct(x, digits=2):
        return ml.pct(x, digits) if x is not None else "—"

    parts = ["<!DOCTYPE html><html lang='fr'><head><meta charset='utf-8'><title>Phase 5 : diagnostics ajoutés après "
             "les résultats</title><style>body{font-family:sans-serif;max-width:1100px;margin:2em auto}"
             "table{border-collapse:collapse;margin:1em 0}td,th{border:1px solid #bbb;padding:4px 8px;"
             "text-align:right}th:first-child,td:first-child{text-align:left}</style></head><body>",
             "<h1>Phase 5 : diagnostics ajoutés après les résultats</h1>",
             f"<p><b>{esc(doc['note'])}</b></p>",
             f"<p>Bloc principal, {doc['trades']} trades. Sorties lues : <code>{esc(doc['inputs']['test'])}</code>, "
             f"predictions.csv <code>{esc(doc['inputs']['predictionsSha256'])}</code>, manifeste "
             f"<code>{esc(doc['inputs']['manifestSha256'])}</code>, commit du gel "
             f"<code>{esc(doc['inputs']['commit'])}</code>.</p>",
             "<h2>Probabilités des deux régressions face à leur seuil figé</h2><table><tr><th>Approche</th>"
             "<th>Seuil</th><th>10e centile</th><th>Médiane</th><th>90e centile</th><th>Part ≥ seuil</th></tr>"]
    for n, s in doc["probabilities"].items():
        parts.append(f"<tr><td>{esc(ho.APPROACH_LABELS[n])}</td><td>{s['threshold']:.4f}</td><td>{s['p10']:.4f}</td>"
                     f"<td>{s['median']:.4f}</td><td>{s['p90']:.4f}</td><td>{pct(s['shareAtOrAboveThreshold'], 1)}"
                     "</td></tr>")
    parts.append("</table>")
    for key, title in GROUPINGS:
        rows = [r for r in doc["groups"] if r["grouping"] == key]
        parts.append(f"<h2>Par {esc(title.lower())}</h2><table><tr><th>{esc(title)}</th><th>Trades</th>"
                     "<th>Gagnants</th><th>Rendement moyen de tous</th>"
                     + "".join(f"<th>{esc(ho.APPROACH_LABELS[n])} : part acceptée / écart</th>"
                               for n in ho.APPROACHES[1:]) + "</tr>")
        for group in dict.fromkeys(r["group"] for r in rows):
            g = {r["approach"]: r for r in rows if r["group"] == group}
            first = g[ho.APPROACHES[0]]
            parts.append(f"<tr><td>{esc(group)}</td><td>{first['trades']}</td><td>{pct(first['winRateAll'], 1)}</td>"
                         f"<td>{pct(first['meanReturnAll'])}</td>"
                         + "".join(f"<td>{pct(g[n]['acceptedShare'], 1)} / {pct(g[n]['delta'])}</td>"
                                   for n in ho.APPROACHES[1:]) + "</tr>")
        parts.append("</table>")
    parts.append("<p>Écart = rendement moyen des trades acceptés − rendement moyen de tous les trades du groupe "
                 "(« — » : aucun trade accepté).</p><h2>Classe de chaque instrument</h2><ul>"
                 + "".join(f"<li>{esc(s)} : {esc(CLASS_LABELS[c])}</li>" for s, c in doc["classes"].items())
                 + "</ul></body></html>")
    return "\n".join(parts) + "\n"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--test", required=True, help="dossier du test (sorties d'evaluate)")
    parser.add_argument("--out", required=True, help="dossier neuf des diagnostics")
    args = parser.parse_args(argv)
    wf.console_safe()
    diagnostics(Path(args.test), Path(args.out))


if __name__ == "__main__":
    main()
