"""
Module 3 - modele de meta-labeling HORS LIGNE (pas encore branche a l'application).

Question posee au modele : un signal d'achat d'une strategie a regles (SMA, EMA, RSI, MACD, Bollinger) va-t-il
donner un trade gagnant (resultat net > 0 apres frais) ? On garde la strategie, le modele decide seulement
d'accepter ou de rejeter chaque signal.

Entree : le jeu de donnees exporte par le back (research-dataset-<nom>.csv) et sa description JSON, dans un
dossier HORS du depot. L'empreinte SHA-256 annoncee dans la description est verifiee avant tout calcul.

Quatre approches, comparees sur les memes exemples :
  1. « Tout accepter »   : la strategie sans filtre ;
  2. « Strategie seule » : probabilite = taux de reussite de la strategie sur l'entrainement ;
  3. regression logistique (valeurs vides -> mediane de l'entrainement + colonne « valeur absente »,
     mise a l'echelle apprise sur l'entrainement) ;
  4. Random Forest (graine 42, valeurs vides gerees directement par scikit-learn).

Seuil d'acceptation choisi sur la VALIDATION seulement : celui qui maximise le rendement moyen par trade accepte,
avec au moins 30 % des signaux acceptes. Le test sert une seule fois, a la fin, puis BTC/USD (« actif jamais vu »)
avec le meme seuil.

Sorties (jamais dans le depot) : report.html, metrics.json, model_card.json, model.joblib.

Lancement :  python meta_labeling.py --data-dir C:/Users/Acer/marketsim-research --name pilote-v1
"""
import argparse
import base64
import datetime
import hashlib
import io
import json
import platform
import sys
from pathlib import Path

import joblib
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
import shap  # noqa: E402
import sklearn  # noqa: E402
from sklearn.calibration import calibration_curve  # noqa: E402
from sklearn.ensemble import RandomForestClassifier  # noqa: E402
from sklearn.impute import SimpleImputer  # noqa: E402
from sklearn.linear_model import LogisticRegression  # noqa: E402
from sklearn.metrics import brier_score_loss, roc_auc_score, roc_curve  # noqa: E402
from sklearn.pipeline import Pipeline  # noqa: E402
from sklearn.preprocessing import StandardScaler  # noqa: E402

SEED = 42
MIN_ACCEPTED_SHARE = 0.30
EXPECTED_STRATEGY_AUC = 0.624        # valeur calculee par le back (StrategyTypeBaseline) sur le test
BLOCKS = ["TRAIN", "VALIDATION", "TEST"]
UNSEEN = "UNSEEN_ASSET"
RF_PARAMS = dict(n_estimators=500, min_samples_leaf=25, max_features="sqrt", random_state=SEED, n_jobs=-1)
APPROACHES = ["Tout accepter", "Stratégie seule", "Régression logistique", "Random Forest"]

# noms des variables en francais, pour le rapport et les explications
LABELS = {
    "rsi_14": "RSI 14", "macd_hist_rel": "histogramme MACD / prix", "dist_sma_20": "écart à la SMA 20",
    "dist_sma_50": "écart à la SMA 50", "dist_sma_200": "écart à la SMA 200", "vol_20": "volatilité 20 séances",
    "vol_60": "volatilité 60 séances", "ret_5": "rendement 5 séances", "ret_20": "rendement 20 séances",
    "ret_60": "rendement 60 séances", "drawdown_252": "recul depuis le plus haut sur 252 séances",
    "bollinger_pos": "position dans les bandes de Bollinger", "atr_14_pct": "ATR 14 en % du prix",
    "close_location": "position de la clôture dans la fourchette du jour", "gap_open": "écart d'ouverture",
}
PERCENT_FEATURES = {"macd_hist_rel", "dist_sma_20", "dist_sma_50", "dist_sma_200", "vol_20", "vol_60", "ret_5",
                    "ret_20", "ret_60", "drawdown_252", "atr_14_pct", "gap_open"}


# ===================== formats francais =====================

def pct(x, digits=1):
    return "—" if x is None or (isinstance(x, float) and np.isnan(x)) else f"{x * 100:.{digits}f} %".replace(".", ",")


def num(x, digits=3):
    return "—" if x is None or (isinstance(x, float) and np.isnan(x)) else f"{x:.{digits}f}".replace(".", ",")


def label_fr(name):
    if name in LABELS:
        return LABELS[name]
    if name.startswith("cat_"):
        return "actif = " + name[4:].upper()
    if name.startswith("strat_"):
        return "stratégie = " + name[6:].upper()
    return name


def value_fr(name, value):
    if value is None or (isinstance(value, float) and np.isnan(value)):
        return "absente"
    if name.startswith(("cat_", "strat_")):
        return "oui" if value >= 0.5 else "non"
    if name in PERCENT_FEATURES:
        return pct(value, 2)
    if name == "rsi_14":
        return num(value, 1)
    return num(value, 2)


# ===================== donnees =====================

def load(data_dir: Path, name: str):
    """Lit la description et le CSV, verifie l'empreinte et le nombre de lignes."""
    desc = json.loads((data_dir / f"research-dataset-{name}.json").read_text(encoding="utf-8"))
    raw = (data_dir / desc["csvFile"]).read_bytes().decode("utf-8")
    lines = raw.splitlines()
    # le back calcule l'empreinte sur les lignes jointes par "\n" (le fichier Windows a des fins de ligne \r\n)
    digest = hashlib.sha256(("\n".join(lines) + "\n").encode("utf-8")).hexdigest()
    if digest != desc["datasetSha256"]:
        sys.exit(f"Empreinte du jeu de données différente : annoncée {desc['datasetSha256']}, calculée {digest}.")
    df = pd.read_csv(io.StringIO(raw), parse_dates=["signal_date", "entry_date", "exit_date"])
    if len(df) != desc["rows"]:
        sys.exit(f"{len(df)} lignes lues, {desc['rows']} annoncées.")
    return df, desc, digest


def check_blocks(df):
    """Aucun melange des dates : chaque bloc commence apres la fin du precedent (signaux ET sorties des trades)."""
    checks = []
    for a, b in zip(BLOCKS, BLOCKS[1:]):
        da, db = df[df.assignment == a], df[df.assignment == b]
        last_signal, first_signal = da.signal_date.max(), db.signal_date.min()
        last_exit, first_entry = da.exit_date.max(), db.entry_date.min()
        ok = last_signal < first_signal and last_exit < first_entry
        checks.append({"from": a, "to": b, "lastSignal": str(last_signal.date()),
                       "firstSignalNext": str(first_signal.date()), "lastExit": str(last_exit.date()),
                       "firstEntryNext": str(first_entry.date()), "ok": bool(ok)})
        if not ok:
            sys.exit(f"Dates mélangées entre {a} et {b} : {checks[-1]}")
    unseen = df[df.assignment == UNSEEN]
    symbols = sorted(unseen.symbol.unique())
    if symbols != ["BTC/USD"] or (df[df.assignment != UNSEEN].symbol == "BTC/USD").any():
        sys.exit(f"Bloc « actif jamais vu » inattendu : {symbols}")
    checks.append({"from": "TRAIN", "to": UNSEEN, "lastSignal": str(df[df.assignment == "TRAIN"].signal_date.max().date()),
                   "firstSignalNext": str(unseen.signal_date.min().date()), "ok": True,
                   "note": "BTC/USD n'apparaît dans aucun autre bloc"})
    return checks


# ===================== modeles =====================

def fit_models(train, features):
    X, y, w = train[features], train.label.values, train.weight.values
    rates = train.groupby("strategy").label.mean().to_dict()        # non pondere, comme le back
    overall = float(train.label.mean())
    lr = Pipeline([
        ("imputer", SimpleImputer(strategy="median", add_indicator=True)),   # mediane de l'entrainement seul
        ("scaler", StandardScaler()),
        ("model", LogisticRegression(max_iter=5000)),
    ])
    lr.fit(X, y, model__sample_weight=w)
    rf = RandomForestClassifier(**RF_PARAMS)
    rf.fit(X, y, sample_weight=w)                                   # valeurs vides gerees par scikit-learn
    # Prediction sur un seul coeur : en parallele, les probabilites des arbres sont additionnees dans l'ordre ou
    # les fils d'execution finissent, ce qui change les derniers chiffres d'un lancement a l'autre (constate le
    # 2026-12-04). L'entrainement, lui, ne depend pas du nombre de coeurs (une graine par arbre).
    rf.set_params(n_jobs=1)
    return rates, overall, lr, rf


def scores(df, features, rates, overall, lr, rf):
    """Probabilite de gain donnee par chaque approche."""
    return {
        "Tout accepter": np.full(len(df), overall),
        "Stratégie seule": df.strategy.map(rates).fillna(overall).to_numpy(dtype=float),
        "Régression logistique": lr.predict_proba(df[features])[:, 1],
        "Random Forest": rf.predict_proba(df[features])[:, 1],
    }


def choose_threshold(p, returns):
    """Seuil (accepte si p >= seuil) qui maximise le rendement moyen par trade accepte, >= 30 % acceptes."""
    best = None
    for t in np.unique(p):
        accepted = p >= t
        share = accepted.mean()
        if share < MIN_ACCEPTED_SHARE:
            continue
        key = (returns[accepted].mean(), share)                     # a egalite, la plus grande part acceptee
        if best is None or key > best[0]:
            best = (key, float(t), float(share))
    return {"threshold": best[1], "acceptedShare": best[2], "meanReturn": float(best[0][0])}


def finance(returns, labels):
    n = len(returns)
    return {"trades": int(n), "winRate": float(labels.mean()) if n else None,
            "meanReturn": float(returns.mean()) if n else None, "sumReturn": float(returns.sum()) if n else 0.0}


def evaluate(df, p, threshold):
    y = df.label.to_numpy()
    r = df.return_rate.to_numpy()
    accepted = np.ones(len(p), bool) if threshold is None else p >= threshold
    out = {
        "examples": int(len(y)),
        "auc": float(roc_auc_score(y, p)),
        "accuracy": float(((accepted.astype(int)) == y).mean()),
        "precisionAccepted": float(y[accepted].mean()) if accepted.any() else None,
        "acceptedShare": float(accepted.mean()),
        "brier": float(brier_score_loss(y, p)),
        "withoutFilter": finance(r, y),
        "withFilter": finance(r[accepted], y[accepted]),
        "byStrategy": {},
    }
    for s in sorted(df.strategy.unique()):
        m = (df.strategy == s).to_numpy()
        out["byStrategy"][s] = {"withoutFilter": finance(r[m], y[m]),
                                "withFilter": finance(r[m & accepted], y[m & accepted])}
    return out


# ===================== graphiques =====================

def figure_to_base64(fig):
    buffer = io.BytesIO()
    fig.savefig(buffer, format="png", dpi=110, bbox_inches="tight")
    plt.close(fig)
    return base64.b64encode(buffer.getvalue()).decode("ascii")


def roc_figure(y, all_scores, title):
    fig, ax = plt.subplots(figsize=(5.2, 4.4))
    for name in APPROACHES:
        fpr, tpr, _ = roc_curve(y, all_scores[name])
        ax.plot(fpr, tpr, label=f"{name} (AUC {num(roc_auc_score(y, all_scores[name]))})")
    ax.plot([0, 1], [0, 1], color="grey", linestyle=":", linewidth=1)
    ax.set_xlabel("Taux de faux positifs")
    ax.set_ylabel("Taux de vrais positifs")
    ax.set_title(title)
    ax.legend(fontsize=8, loc="lower right")
    return figure_to_base64(fig)


def calibration_figure(y, all_scores, title):
    fig, ax = plt.subplots(figsize=(5.2, 4.4))
    for name in APPROACHES[1:]:
        frac, mean_pred = calibration_curve(y, all_scores[name], n_bins=10, strategy="uniform")
        ax.plot(mean_pred, frac, marker="o", markersize=3, label=name)
    ax.plot([0, 1], [0, 1], color="grey", linestyle=":", linewidth=1, label="Calibration parfaite")
    ax.set_xlabel("Probabilité de gain prédite")
    ax.set_ylabel("Part réelle de gagnants")
    ax.set_title(title)
    ax.legend(fontsize=8, loc="upper left")
    return figure_to_base64(fig)


def importance_figure(names, importance):
    order = np.argsort(importance)
    fig, ax = plt.subplots(figsize=(6.4, 6.0))
    ax.barh([label_fr(names[i]) for i in order], importance[order] * 100, color="#4C72B0")
    ax.set_xlabel("Effet moyen sur la probabilité de gain (points de %, |SHAP| moyen)")
    ax.set_title("Importance globale des variables (Random Forest, test)")
    return figure_to_base64(fig)


# ===================== explications SHAP =====================

def explain(rf, test, features, threshold):
    explainer = shap.TreeExplainer(rf)
    values = np.asarray(explainer.shap_values(test[features]))
    contributions = values[..., 1] if values.ndim == 3 else values      # classe 1 = gagnant
    base = float(np.asarray(explainer.expected_value).ravel()[-1])
    importance = np.abs(contributions).mean(axis=0)
    p = rf.predict_proba(test[features])[:, 1]
    accepted = np.flatnonzero(p >= threshold)
    rejected = np.flatnonzero(p < threshold)
    picks = [("accepté", accepted[np.argmax(p[accepted])])]
    picks.append(("rejeté", rejected[np.argmin(p[rejected])]))
    picks.append(("rejeté de peu", rejected[np.argmax(p[rejected])]))
    cases = []
    for kind, i in picks:
        row = test.iloc[i]
        order = np.argsort(-np.abs(contributions[i]))[:6]
        reasons = [{"variable": features[j], "label": label_fr(features[j]),
                    "value": value_fr(features[j], float(row[features[j]])),
                    "effect": float(contributions[i, j])} for j in order]
        cases.append({"kind": kind, "id": row["id"], "symbol": row["symbol"], "strategy": row["strategy"],
                      "signalDate": str(row["signal_date"].date()), "probability": float(p[i]),
                      "base": base, "threshold": threshold, "returnRate": float(row["return_rate"]),
                      "label": int(row["label"]), "reasons": reasons})
    return importance, base, cases


def case_text(c):
    decision = "accepté" if c["probability"] >= c["threshold"] else "rejeté"
    lines = [f"<p><b>{c['symbol']}, stratégie {c['strategy']}, signal du {c['signalDate']}</b> — "
             f"probabilité de gain estimée <b>{pct(c['probability'])}</b> pour un seuil de {pct(c['threshold'])} : "
             f"signal <b>{decision}</b>. Le modèle part de la moyenne {pct(c['base'])} ; voici ce qui a le plus pesé :</p><ul>"]
    for r in c["reasons"]:
        sens = "augmente" if r["effect"] > 0 else "diminue"
        lines.append(f"<li>{r['label']} = {r['value']} : {sens} la probabilité de "
                     f"{num(abs(r['effect']) * 100, 1)} point(s).</li>")
    outcome = "gagnant" if c["label"] == 1 else "perdant"
    lines.append(f"</ul><p>Résultat réel du trade : {pct(c['returnRate'], 2)} ({outcome}).</p>")
    return "".join(lines)


# ===================== rapport =====================

def model_table(results, block):
    rows = "".join(
        f"<tr><td>{name}</td><td>{num(r['auc'])}</td><td>{pct(r['accuracy'])}</td><td>{pct(r['precisionAccepted'])}</td>"
        f"<td>{pct(r['acceptedShare'])}</td><td>{num(r['brier'], 4)}</td></tr>"
        for name, r in ((n, results[n][block]) for n in APPROACHES))
    return ("<table><tr><th>Approche</th><th>AUC</th><th>Justesse</th><th>Précision des acceptés</th>"
            "<th>Part acceptée</th><th>Brier</th></tr>" + rows + "</table>")


def finance_table(results, block):
    first = results[APPROACHES[0]][block]["withoutFilter"]
    rows = (f"<tr><td>Sans filtre</td><td>{first['trades']}</td><td>{pct(first['winRate'])}</td>"
            f"<td>{pct(first['meanReturn'], 2)}</td><td>{pct(first['sumReturn'], 0)}</td></tr>")
    for name in APPROACHES[1:]:
        f = results[name][block]["withFilter"]
        rows += (f"<tr><td>Filtre : {name}</td><td>{f['trades']}</td><td>{pct(f['winRate'])}</td>"
                 f"<td>{pct(f['meanReturn'], 2)}</td><td>{pct(f['sumReturn'], 0)}</td></tr>")
    return ("<table><tr><th></th><th>Trades</th><th>Gagnants</th><th>Rendement moyen par trade</th>"
            "<th>Somme des rendements<br><span class=\"note\">addition simple des rendements des trades, "
            "pas un rendement de portefeuille</span></th></tr>" + rows + "</table>")


def strategy_table(results, block):
    base = results[APPROACHES[0]][block]["byStrategy"]
    rows = ""
    for s, v in base.items():
        cells = f"<td>{s}</td><td>{v['withoutFilter']['trades']}</td><td>{pct(v['withoutFilter']['meanReturn'], 2)}</td>"
        for name in APPROACHES[1:]:
            f = results[name][block]["byStrategy"][s]["withFilter"]
            cells += f"<td>{f['trades']}</td><td>{pct(f['meanReturn'], 2)}</td>"
        rows += f"<tr>{cells}</tr>"
    head = "<th>Stratégie</th><th colspan=2>Sans filtre</th>" + "".join(f"<th colspan=2>{n}</th>" for n in APPROACHES[1:])
    sub = "<th></th><th>trades</th><th>moy.</th>" + "<th>trades</th><th>moy.</th>" * 3
    return f"<table><tr>{head}</tr><tr>{sub}</tr>{rows}</table>"


def verdict(results):
    rf, ref = results["Random Forest"]["TEST"], results["Stratégie seule"]["TEST"]
    items = [
        ("AUC", rf["auc"] > ref["auc"], f"{num(rf['auc'])} contre {num(ref['auc'])}"),
        ("Score de Brier (plus bas = mieux)", rf["brier"] < ref["brier"], f"{num(rf['brier'], 4)} contre {num(ref['brier'], 4)}"),
        ("Rendement moyen par trade accepté", rf["withFilter"]["meanReturn"] > ref["withFilter"]["meanReturn"],
         f"{pct(rf['withFilter']['meanReturn'], 2)} contre {pct(ref['withFilter']['meanReturn'], 2)}"),
    ]
    wins = sum(1 for _, ok, _ in items if ok)
    if wins == len(items):
        sentence = "Le Random Forest bat la référence « stratégie seule » sur le test, sur les trois mesures."
    elif wins == 0:
        sentence = ("Le Random Forest NE bat PAS la référence « stratégie seule » sur le test : il ne fait mieux sur "
                    "aucune des trois mesures. C'est un résultat valable : les variables de marché n'ajoutent rien, "
                    "sur ces données, à ce que le type de stratégie dit déjà.")
    else:
        sentence = (f"Le Random Forest ne bat PAS nettement la référence « stratégie seule » sur le test : il fait "
                    f"mieux sur {wins} mesure(s) sur {len(items)} seulement.")
    return sentence, [{"measure": m, "rfBetter": bool(ok), "values": v} for m, ok, v in items]


def write_report(path, ctx):
    css = ("body{font-family:Segoe UI,Arial,sans-serif;max-width:1100px;margin:24px auto;padding:0 16px;color:#222}"
           "h1{font-size:24px}h2{font-size:19px;margin-top:32px;border-bottom:1px solid #ddd;padding-bottom:4px}"
           "table{border-collapse:collapse;margin:8px 0 16px;font-size:13px}td,th{border:1px solid #ccc;padding:4px 8px;"
           "text-align:right}td:first-child,th:first-child{text-align:left}th{background:#f3f4f6}"
           ".note{color:#555;font-size:13px}.verdict{background:#fff7e6;border:1px solid #f0c36d;padding:10px 14px}"
           "img{max-width:100%}.grid{display:flex;flex-wrap:wrap;gap:12px}.case{border:1px solid #ddd;padding:6px 14px;"
           "margin:10px 0;border-radius:4px}")
    r = ctx["results"]
    thresholds = "".join(
        f"<tr><td>{n}</td><td>{'aucun (tout est accepté)' if t['threshold'] is None else pct(t['threshold'], 2)}</td>"
        f"<td>{pct(t['acceptedShare'])}</td><td>{pct(t['meanReturn'], 2)}</td></tr>" for n, t in ctx["thresholds"].items())
    checks = "".join(f"<li>{c['from']} → {c['to']} : dernier signal {c['lastSignal']}, premier signal suivant "
                     f"{c['firstSignalNext']} — {'OK' if c['ok'] else 'ÉCHEC'}</li>" for c in ctx["checks"])
    counts = "".join(f"<tr><td>{b}</td><td>{n}</td><td>{w}</td><td>{pct(s)}</td></tr>" for b, n, w, s in ctx["counts"])
    html = f"""<!doctype html><html lang="fr"><head><meta charset="utf-8"><title>Meta-labeling {ctx['name']}</title>
<style>{css}</style></head><body>
<h1>Modèle de meta-labeling — {ctx['name']} (hors ligne)</h1>
<p class="note">Généré le {ctx['date']} · instantané « {ctx['snapshot']} » ({ctx['snapshotSha'][:16]}…) · jeu de données
{ctx['datasetSha'][:16]}… (empreinte vérifiée) · scikit-learn {sklearn.__version__}, shap {shap.__version__}.</p>
<p>Chaque exemple est un signal d'achat d'une stratégie à règles. La réponse vaut 1 si le trade est gagnant après frais.
Le modèle ne change pas la stratégie : il <b>accepte ou rejette</b> ses signaux.</p>
<div class="verdict"><b>Verdict.</b> {ctx['verdict']}</div>
<h2>Données</h2>
<table><tr><th>Bloc</th><th>Exemples</th><th>Gagnants</th><th>Part de gagnants</th></tr>{counts}</table>
<ul class="note">{checks}<li>Référence « stratégie seule » : AUC test recalculée {num(ctx['strategyAuc'])}, attendue
{num(EXPECTED_STRATEGY_AUC)} — {'retrouvée' if ctx['strategyAucOk'] else 'DIFFÉRENTE'}.</li>
<li>Poids des exemples utilisés à l'entraînement (unicité moyenne). Régression logistique : valeurs vides remplacées par la
médiane de l'entraînement, plus une colonne « valeur absente ». Random Forest : valeurs vides gérées directement.</li></ul>
<h2>Seuils choisis sur la validation</h2>
<p class="note">Seuil qui maximise le rendement moyen par trade accepté, avec au moins {pct(MIN_ACCEPTED_SHARE, 0)} des
signaux acceptés. Le test n'a servi qu'une fois, à la fin.</p>
<table><tr><th>Approche</th><th>Seuil</th><th>Part acceptée (validation)</th><th>Rendement moyen (validation)</th></tr>{thresholds}</table>
<h2>Test (2021 et après, 13 actifs)</h2>
{model_table(r, 'TEST')}{finance_table(r, 'TEST')}
<h3>Par stratégie (test)</h3>{strategy_table(r, 'TEST')}
<div class="grid"><img src="data:image/png;base64,{ctx['img']['roc_test']}"><img src="data:image/png;base64,{ctx['img']['cal_test']}"></div>
<h2>Actif jamais vu : BTC/USD (même seuil)</h2>
{model_table(r, UNSEEN)}{finance_table(r, UNSEEN)}
<h3>Par stratégie (BTC/USD)</h3>{strategy_table(r, UNSEEN)}
<div class="grid"><img src="data:image/png;base64,{ctx['img']['roc_unseen']}"><img src="data:image/png;base64,{ctx['img']['cal_unseen']}"></div>
<h2>Comparaison détaillée avec la référence « stratégie seule » (test)</h2>
<ul>{''.join(f"<li>{v['measure']} : {v['values']} — {'meilleur' if v['rfBetter'] else 'pas meilleur'}</li>" for v in ctx['verdictItems'])}</ul>
<h2>Explications SHAP (Random Forest)</h2>
<p class="note">Une valeur SHAP indique de combien une variable fait monter ou descendre la probabilité de gain, par rapport
à la moyenne du modèle. Importance globale = moyenne des valeurs absolues sur le test.</p>
<img src="data:image/png;base64,{ctx['img']['importance']}">
<h3>Trois signaux du test expliqués</h3>
{''.join(f'<div class="case">{case_text(c)}</div>' for c in ctx['cases'])}
<h2>Limites</h2>
<ul class="note"><li>Un seul instantané (« {ctx['snapshot']} »), 13 actifs américains et BTC/USD ; biais du survivant non corrigé
(actifs choisis aujourd'hui).</li><li>Paramètres par défaut des stratégies et frais de 0,1 % par ordre ; pas de glissement.</li>
<li>Seuil choisi sur la validation (2018-2020), une période particulière (krach de mars 2020).</li>
<li>Modèle hors ligne : il n'est pas branché à l'application.</li></ul>
</body></html>"""
    path.write_text(html, encoding="utf-8")


# ===================== deroulement (fonctions testables) =====================

def prepare(df, desc):
    """Variables (dans l'ordre de la description) et blocs."""
    numeric = [v["name"] for v in desc["variables"] if v["kind"] == "numérique"]
    onehot = [v["name"] for v in desc["variables"] if v["kind"] != "numérique"]
    features = numeric + onehot
    parts = {b: df[df.assignment == b].reset_index(drop=True) for b in BLOCKS + [UNSEEN]}
    return parts, features


def select_thresholds(validation, features, models):
    """Seuils choisis sur la VALIDATION seulement (aucun autre bloc n'est lu ici)."""
    rates, overall, lr, rf = models
    val_scores = scores(validation, features, rates, overall, lr, rf)
    val_returns = validation.return_rate.to_numpy()
    thresholds = {"Tout accepter": {"threshold": None, "acceptedShare": 1.0,
                                    "meanReturn": float(val_returns.mean())}}
    for name in APPROACHES[1:]:
        thresholds[name] = choose_threshold(val_scores[name], val_returns)
    return thresholds


def evaluate_blocks(parts, features, models, thresholds):
    """Test (une seule fois), puis actif jamais vu avec le meme seuil."""
    rates, overall, lr, rf = models
    results = {name: {} for name in APPROACHES}
    block_scores = {}
    for block in ["TEST", UNSEEN]:
        s = scores(parts[block], features, rates, overall, lr, rf)
        block_scores[block] = s
        for name in APPROACHES:
            results[name][block] = evaluate(parts[block], s[name], thresholds[name]["threshold"])
    return results, block_scores


def run(data_dir, name):
    """Tout le calcul, sans rien ecrire : chargement, controles, modeles, seuils, evaluation, explications."""
    df, desc, digest = load(Path(data_dir), name)
    checks = check_blocks(df)
    parts, features = prepare(df, desc)
    models = fit_models(parts["TRAIN"], features)
    thresholds = select_thresholds(parts["VALIDATION"], features, models)
    results, block_scores = evaluate_blocks(parts, features, models, thresholds)
    strategy_auc = results["Stratégie seule"]["TEST"]["auc"]
    importance, base, cases = explain(models[3], parts["TEST"], features, thresholds["Random Forest"]["threshold"])
    sentence, items = verdict(results)
    return {"df": df, "desc": desc, "digest": digest, "checks": checks, "parts": parts, "features": features,
            "models": models, "thresholds": thresholds, "results": results, "block_scores": block_scores,
            "strategy_auc": strategy_auc, "strategy_auc_ok": abs(strategy_auc - EXPECTED_STRATEGY_AUC) < 0.0005,
            "importance": importance, "cases": cases, "sentence": sentence, "items": items}


def build_metrics(r, generated_at):
    """Contenu de metrics.json ; seule la date de generation change d'un lancement a l'autre."""
    return {"generatedAt": generated_at, "dataset": r["desc"]["csvFile"], "datasetSha256": r["digest"],
            "blockChecks": r["checks"], "thresholds": r["thresholds"], "results": r["results"],
            "strategyBaselineAucTest": r["strategy_auc"], "strategyBaselineAucExpected": EXPECTED_STRATEGY_AUC,
            "strategyBaselineAucOk": r["strategy_auc_ok"], "verdict": r["sentence"], "verdictItems": r["items"],
            "shapImportance": {f: float(v) for f, v in sorted(zip(r["features"], r["importance"]),
                                                              key=lambda x: -x[1])},
            "explainedSignals": r["cases"]}


# ===================== programme principal =====================

def main():
    parser = argparse.ArgumentParser(description="Modèle de meta-labeling hors ligne (module 3).")
    parser.add_argument("--data-dir", default=str(Path.home() / "marketsim-research"))
    parser.add_argument("--name", default="pilote-v1")
    parser.add_argument("--out", default=None, help="dossier de sortie (par défaut <data-dir>/model-<name>)")
    args = parser.parse_args()
    data_dir = Path(args.data_dir)
    out = Path(args.out) if args.out else data_dir / f"model-{args.name}"
    out.mkdir(parents=True, exist_ok=True)

    r = run(data_dir, args.name)
    df, desc, digest, checks = r["df"], r["desc"], r["digest"], r["checks"]
    parts, features = r["parts"], r["features"]
    rates, overall, lr, rf = r["models"]
    thresholds, results, block_scores = r["thresholds"], r["results"], r["block_scores"]
    strategy_auc, strategy_auc_ok = r["strategy_auc"], r["strategy_auc_ok"]
    importance, cases, sentence, items = r["importance"], r["cases"], r["sentence"], r["items"]
    print(f"Empreinte vérifiée ({digest[:16]}…), {len(df)} exemples, {len(features)} variables.")
    print(f"AUC test « stratégie seule » : {strategy_auc:.4f} (attendue {EXPECTED_STRATEGY_AUC}) "
          f"{'OK' if strategy_auc_ok else 'DIFFÉRENTE'}")
    print(sentence)

    y_test, y_unseen = parts["TEST"].label.to_numpy(), parts[UNSEEN].label.to_numpy()
    images = {
        "roc_test": roc_figure(y_test, block_scores["TEST"], "Courbes ROC — test"),
        "cal_test": calibration_figure(y_test, block_scores["TEST"], "Calibration — test"),
        "roc_unseen": roc_figure(y_unseen, block_scores[UNSEEN], "Courbes ROC — BTC/USD"),
        "cal_unseen": calibration_figure(y_unseen, block_scores[UNSEEN], "Calibration — BTC/USD"),
        "importance": importance_figure(features, importance),
    }
    now = datetime.datetime.now().replace(microsecond=0).isoformat()
    counts = [(b, len(parts[b]), int(parts[b].label.sum()), float(parts[b].label.mean())) for b in BLOCKS + [UNSEEN]]
    versions = {"python": platform.python_version(), "pandas": pd.__version__, "numpy": np.__version__,
                "scikit-learn": sklearn.__version__, "shap": shap.__version__, "matplotlib": matplotlib.__version__,
                "joblib": joblib.__version__}

    metrics = build_metrics(r, now)
    (out / "metrics.json").write_text(json.dumps(metrics, ensure_ascii=False, indent=2), encoding="utf-8")

    card = {"name": f"meta-labeling-{args.name}", "createdAt": now,
            "snapshot": {"name": desc["snapshotName"], "sha256": desc["snapshotSha256"]},
            "dataset": {"file": desc["csvFile"], "sha256": digest, "rows": len(df)},
            "labeling": desc["labeling"], "split": desc["split"], "weights": desc["weights"],
            "features": features,
            "missingValues": {"logisticRegression": "médiane de l'entraînement + indicatrice « valeur absente »",
                              "randomForest": "gérées directement par scikit-learn (pas de remplacement)"},
            "models": {"randomForest": RF_PARAMS, "logisticRegression": {"max_iter": 5000, "scaler": "StandardScaler"},
                       "strategyBaseline": {"trainWinRate": rates, "overall": overall}},
            "training": {"rows": len(parts["TRAIN"]), "weightSum": float(parts["TRAIN"].weight.sum()),
                         "sampleWeight": "poids d'unicité de chaque exemple"},
            "threshold": {"rule": f"maximise le rendement moyen par trade accepté sur la validation, au moins "
                                  f"{int(MIN_ACCEPTED_SHARE * 100)} % de signaux acceptés",
                          "values": thresholds},
            "seed": SEED, "versions": versions, "verdict": sentence}
    (out / "model_card.json").write_text(json.dumps(card, ensure_ascii=False, indent=2), encoding="utf-8")
    joblib.dump({"random_forest": rf, "logistic_regression": lr, "features": features, "strategy_rates": rates,
                 "overall_rate": overall, "thresholds": thresholds, "dataset_sha256": digest,
                 "snapshot_sha256": desc["snapshotSha256"], "versions": versions}, out / "model.joblib")

    write_report(out / "report.html", {
        "name": args.name, "date": now, "snapshot": desc["snapshotName"], "snapshotSha": desc["snapshotSha256"],
        "datasetSha": digest, "results": results, "thresholds": thresholds, "checks": checks, "counts": counts,
        "strategyAuc": strategy_auc, "strategyAucOk": strategy_auc_ok, "verdict": sentence, "verdictItems": items,
        "img": images, "cases": cases})
    print(f"Sorties écrites dans {out}")


if __name__ == "__main__":
    main()
