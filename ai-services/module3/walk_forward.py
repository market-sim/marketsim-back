"""
Module 3 - validation glissante du meta-labeling (phase 4), HORS LIGNE, avec les regimes de volatilite comme
variables.

Question : un modele qui accepte ou rejette les signaux d'achat des strategies a regles fait-il mieux que « tout
accepter », de facon stable dans le temps ? Et les regimes (HMM) y apportent-ils quelque chose ?

REGLE PRINCIPALE : la periode 2021+ n'est pas utilisee, ni pour choisir ni pour afficher. Des la lecture, on ne garde
que les trades fermes avant le 2021-01-01, hors BTC/USD (actif jamais vu) ; les prix sont coupes au 2020-12-31.
Le test propre viendra a la phase 5, avec de nouveaux instruments.

Plis (bloc d'un trade = annee de sa date d'entree, comme le back) : 6 blocs de validation de 2 ans, 2009-2010 a
2019-2020. Pour chaque bloc commencant le 1er janvier de l'annee Y :
  - entrainement = trades entres avant Y et sortis avant Y (purge exacte), hors ceux entres pendant les 20 dernieres
    seances de l'instrument avant Y (marge, meme regle que ResearchDatasetSplit.marginStart du back) ;
  - « modele a la frontiere F » : mise a l'echelle, HMM des regimes (un par instrument, appris sur les seules seances
    avant F, procedure de la phase 3 : graines 0 a 9, un seul coeur, filtre avant), poids d'unicite (recalcules sur les
    seules lignes d'entrainement) et modele de classement, tous appris sur l'entrainement d'avant F ;
  - seuil du pli : choisi avec le modele a la frontiere Y-2 (celui du pli precedent) sur les trades d'entrainement du
    pli entres dans [Y-2, Y) (fenetre de choix), avec la regle de la phase 1 ; puis applique au modele a la frontiere Y
    sur le bloc de validation. Le bloc de validation n'est jamais lu pour choisir le seuil.

Lancement :  python walk_forward.py --data-dir C:/Users/Acer/marketsim-research --name pilote-v1
"""
import os

# Un seul coeur pour BLAS et OpenMP (HistGradientBoosting), AVANT tout import qui charge numpy : deux lancements
# donnent exactement les memes fichiers (meme raison que regimes.py).
for _variable in ("OPENBLAS_NUM_THREADS", "OMP_NUM_THREADS", "MKL_NUM_THREADS"):
    os.environ[_variable] = "1"

import argparse  # noqa: E402
import datetime  # noqa: E402
import hashlib  # noqa: E402
import html as html_lib  # noqa: E402
import io  # noqa: E402
import json  # noqa: E402
import platform  # noqa: E402
import sys  # noqa: E402
from importlib import metadata  # noqa: E402
from pathlib import Path  # noqa: E402

import matplotlib  # noqa: E402

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
import sklearn  # noqa: E402
from sklearn.ensemble import HistGradientBoostingClassifier, RandomForestClassifier  # noqa: E402
from sklearn.impute import SimpleImputer  # noqa: E402
from sklearn.linear_model import LogisticRegression  # noqa: E402
from sklearn.metrics import brier_score_loss, roc_auc_score  # noqa: E402
from sklearn.pipeline import Pipeline  # noqa: E402
from sklearn.preprocessing import StandardScaler  # noqa: E402
from threadpoolctl import threadpool_limits  # noqa: E402

import meta_labeling as ml  # noqa: E402  (regle du seuil, formats)
import regimes as rg  # noqa: E402  (variables, HMM, filtre avant, nommage)

# ===================== regles fixees AVANT le calcul =====================

DATA_END = pd.Timestamp("2021-01-01")          # trade garde si sortie < DATA_END ; prix gardes si date < DATA_END
UNSEEN_SYMBOL = "BTC/USD"                       # actif jamais vu : exclu de cette phase
FOLD_STARTS = [2009, 2011, 2013, 2015, 2017, 2019]
FOLD_YEARS = 2
SELECTION_YEARS = 2                             # fenetre de choix du seuil : [Y-2, Y)
MARGIN_SESSIONS = 20                            # meme marge que ResearchDatasetSplit.MARGIN_SESSIONS
MIN_HMM_SESSIONS = 250                          # seances d'apprentissage minimales d'un HMM, sinon pas de regime
SEED = 42
BOOTSTRAP_DRAWS = 2000
MIN_FOLDS_WON = 4
REGIME_COLUMNS = ["p_haussier_calme", "p_baissier_neutre", "p_agite", "regime_age"]
FEATURES_V2 = "m3-features-v2"

ALL_ACCEPT = "tout_accepter"
STRATEGY_ONLY = "strategie_seule"

SELECTION_RULE = ("On retient, parmi les configurations qui battent « tout accepter » (écart > 0) dans au moins "
                  f"{MIN_FOLDS_WON} plis sur {len(FOLD_STARTS)} et dont l'écart moyen est > 0, celle au meilleur écart "
                  "moyen (à égalité, la première de la liste). Si aucune ne remplit ces conditions, la conclusion est "
                  "« pas d'amélioration ».")
REGIME_RULE = ("Pour chaque couple modèle + réglage (6 couples), v2 apporte quelque chose si son écart moyen est "
               "meilleur que celui de v1 ET s'il fait mieux que v1 dans au moins 4 plis sur 6. Les régimes apportent "
               "quelque chose si c'est vrai pour au moins 4 couples sur 6 ; sinon : « pas d'apport démontré ».")
DELTA_DEFINITION = ("écart = rendement moyen net des trades acceptés − rendement moyen net de tous les trades du bloc "
                    "(« tout accepter ») ; aucun trade accepté : rendement moyen des acceptés compté 0")
STRATEGY_ONLY_DEFINITION = ("« Stratégie seule » : la probabilité de gain d'un signal est le taux de trades gagnants "
                            "de sa stratégie sur l'entraînement du modèle (non pondéré ; stratégie absente de "
                            "l'entraînement : taux global). Même règle de seuil que les candidats.")
ALL_ACCEPT_DEFINITION = ("« Tout accepter » : tous les signaux sont pris, sans seuil ; son écart vaut 0 par "
                         "définition. Sa probabilité (pour le score de Brier) est le taux de gagnants de "
                         "l'entraînement.")
MISSING_VALUES = {
    "logisticRegression": "valeur vide remplacée par la médiane de l'entraînement du pli, plus une colonne "
                          "« valeur absente » (SimpleImputer(add_indicator=True))",
    "randomForest": "valeurs vides gérées par scikit-learn : à chaque coupure, les lignes sans valeur partent du côté "
                    "qui donne la meilleure coupure ; si la variable n'avait aucune valeur vide à l'entraînement de ce "
                    "nœud, elles partent vers l'enfant qui a reçu le plus de lignes",
    "histGradientBoosting": "valeurs vides gérées nativement : à chaque coupure, elles vont du côté qui donne le "
                            "meilleur gain ; si la variable n'avait aucune valeur vide à l'entraînement, elles vont "
                            "vers l'enfant qui a reçu le plus de lignes",
}

# ===================== diagnostics AJOUTES APRES LES RESULTATS (affichage seulement) =====================

MIN_STATE_SHARE = 0.02                          # etat signale s'il est le plus probable moins de 2 % des jours
DIAGNOSTICS_NOTE = ("Diagnostics ajoutés après avoir vu les résultats (2026-12-09), pour l'affichage seulement : "
                    "règles, calculs, folds.csv et configurations.csv inchangés ; aucune décision n'en dépend.")
OCCUPANCY_PERIODS = {
    "walk-forward": {"train": "apprentissage du HMM (séances avant la frontière F)",
                     "after": "2 ans suivants [F, F+2) : fenêtre de choix du pli suivant, ou bloc de validation"},
    "phase 3": {"train": "apprentissage du HMM de la phase 3 (jusqu'au 2017-12-31)",
                "after": "2018-01-01 → 2020-12-31 (2021 et après écartés par la règle 1)"},
}


def candidate_configs(rf_trees=500):
    """Les 12 configurations candidates, fixees a l'avance (v1 puis v2 ; dans chacune, l'ordre de la liste)."""
    models = [
        ("LR", "Régression logistique", "C=0,1", {"C": 0.1}),
        ("LR", "Régression logistique", "C=1", {"C": 1.0}),
        ("RF", "Forêt aléatoire", "feuilles ≥ 25", {"min_samples_leaf": 25, "n_estimators": rf_trees}),
        ("RF", "Forêt aléatoire", "feuilles ≥ 100", {"min_samples_leaf": 100, "n_estimators": rf_trees}),
        ("HGB", "HistGradientBoosting", "profondeur 2", {"max_depth": 2}),
        ("HGB", "HistGradientBoosting", "profondeur 4", {"max_depth": 4}),
    ]
    configs = []
    for features in ("v1", "v2"):
        for kind, label, setting, params in models:
            pair = f"{kind}-{setting}"
            configs.append({"id": f"{kind.lower()}_{'_'.join(f'{k}{v}' for k, v in params.items() if k != 'n_estimators')}_{features}",
                            "kind": kind, "label": f"{label} ({setting}), {features}", "setting": setting,
                            "pair": pair, "features": features, "params": params})
    return configs


def make_model(kind, params):
    if kind == "LR":
        return Pipeline([("imputer", SimpleImputer(strategy="median", add_indicator=True)),
                         ("scaler", StandardScaler()),
                         ("model", LogisticRegression(C=params["C"], max_iter=5000))])
    if kind == "RF":
        return RandomForestClassifier(n_estimators=params.get("n_estimators", 500), max_features="sqrt",
                                      min_samples_leaf=params["min_samples_leaf"], random_state=SEED, n_jobs=-1)
    if kind == "HGB":
        return HistGradientBoostingClassifier(learning_rate=0.05, max_iter=params.get("max_iter", 200),
                                              max_depth=params["max_depth"], min_samples_leaf=50,
                                              l2_regularization=1.0, max_bins=params.get("max_bins", 255),
                                              early_stopping=False, random_state=SEED)
    raise ValueError(kind)


def model_description(kind, params):
    """Reglages complets, pour la description JSON."""
    model = make_model(kind, params)
    est = model.named_steps["model"] if kind == "LR" else model
    keys = {"LR": ["C", "max_iter"], "RF": ["n_estimators", "max_features", "min_samples_leaf", "random_state"],
            "HGB": ["learning_rate", "max_iter", "max_depth", "min_samples_leaf", "l2_regularization", "max_bins",
                    "early_stopping", "random_state"]}[kind]
    out = {k: est.get_params()[k] for k in keys}
    if kind == "LR":
        out.update(imputer="médiane + indicatrice", scaler="StandardScaler")
    return out


# ===================== donnees =====================

def load_dataset(data_dir: Path, name: str):
    """Jeu complet du back (research-dataset-all-<nom>), empreinte et nombre de lignes verifies."""
    desc = json.loads((data_dir / f"research-dataset-all-{name}.json").read_text(encoding="utf-8"))
    raw = (data_dir / desc["csvFile"]).read_bytes().decode("utf-8")
    digest = rg.sha256_lines(raw)
    if digest != desc["datasetSha256"]:
        sys.exit(f"Empreinte du jeu complet différente : annoncée {desc['datasetSha256']}, calculée {digest}.")
    df = pd.read_csv(io.StringIO(raw), parse_dates=["signal_date", "entry_date", "exit_date"])
    if len(df) != desc["rows"]:
        sys.exit(f"{len(df)} lignes lues, {desc['rows']} annoncées.")
    return df, desc, digest


def v1_columns(desc):
    """Variables m3-features-v1, dans l'ordre de la description (numeriques puis indicatrices)."""
    return ([v["name"] for v in desc["variables"] if v["kind"] == "numérique"]
            + [v["name"] for v in desc["variables"] if v["kind"] != "numérique"])


def apply_rule_one(rows, prices):
    """REGLE 1, appliquee avant tout calcul : trades fermes avant 2021, hors BTC/USD ; prix avant 2021, hors BTC/USD."""
    keep = (rows.exit_date < DATA_END) & (rows.symbol != UNSEEN_SYMBOL)
    kept_rows = rows[keep].sort_values(["symbol", "strategy", "entry_date"], kind="stable").reset_index(drop=True)
    keep_p = (prices.date < DATA_END) & (prices.symbol != UNSEEN_SYMBOL)
    kept_prices = prices[keep_p].sort_values(["symbol", "date"], kind="stable").reset_index(drop=True)
    check_rule_one(kept_rows, kept_prices)
    return kept_rows, kept_prices, {"rowsRead": int(len(rows)), "rowsKept": int(len(kept_rows)),
                                    "rowsSetAside": int(len(rows) - len(kept_rows))}


def check_rule_one(rows, prices):
    """Arret si une ligne de 2021+ ou de BTC/USD a passe le filtre (controle explicite, teste)."""
    if (rows.exit_date >= DATA_END).any() or (rows.symbol == UNSEEN_SYMBOL).any():
        sys.exit("Une ligne fermée en 2021 ou après, ou de BTC/USD, est entrée dans le calcul.")
    if (prices.date >= DATA_END).any() or (prices.symbol == UNSEEN_SYMBOL).any():
        sys.exit("Un prix de 2021 ou après, ou de BTC/USD, est entré dans le calcul.")


def session_calendars(prices):
    """Seances (dates triees) de chaque instrument."""
    return {s: g.date.to_numpy() for s, g in prices.groupby("symbol", sort=True)}


def session_index(dates, sessions, what):
    """Indice de chaque date dans les seances de son instrument (la date doit etre une seance)."""
    idx = np.searchsorted(sessions, dates)
    ok = (idx < len(sessions)) & (sessions[np.minimum(idx, len(sessions) - 1)] == dates)
    if not ok.all():
        sys.exit(f"{(~ok).sum()} date(s) de {what} absentes des séances de l'instrument.")
    return idx


def add_session_indices(rows, sessions):
    entry = np.empty(len(rows), dtype=np.int64)
    exit_ = np.empty(len(rows), dtype=np.int64)
    for symbol, idx in rows.groupby("symbol", sort=True).indices.items():
        entry[idx] = session_index(rows.entry_date.to_numpy()[idx], sessions[symbol], "entrée")
        exit_[idx] = session_index(rows.exit_date.to_numpy()[idx], sessions[symbol], "sortie")
    return rows.assign(entry_idx=entry, exit_idx=exit_)


# ===================== plis, purge, marge =====================

def year_start(year):
    return pd.Timestamp(f"{year}-01-01")


def margin_start(sessions, boundary, margin=MARGIN_SESSIONS):
    """Comme ResearchDatasetSplit.marginStart : date de la margin-ieme seance avant la frontiere."""
    first_at_or_after = int(np.searchsorted(sessions, np.datetime64(boundary), side="left"))
    return sessions[max(0, first_at_or_after - margin)]


def training_mask(rows, frontier, sessions, margin=MARGIN_SESSIONS):
    """Entrainement d'avant la frontiere : entree < F, sortie < F (purge), entree avant la marge."""
    limit = rows.symbol.map({s: margin_start(d, frontier, margin) for s, d in sessions.items()})
    entry = rows.entry_date
    return ((entry < frontier) & (rows.exit_date < frontier) & (entry < limit)).to_numpy()


def block_mask(rows, start_year, years=FOLD_YEARS):
    """Trades entres dans [1er janvier start_year, 1er janvier start_year + years)."""
    return ((rows.entry_date >= year_start(start_year)) & (rows.entry_date < year_start(start_year + years))).to_numpy()


def make_folds(rows, sessions, fold_starts=FOLD_STARTS):
    """Masques de chaque pli : entrainement, fenetre de choix du seuil, validation."""
    folds = []
    for k, y in enumerate(fold_starts):
        train = training_mask(rows, year_start(y), sessions)
        selection = train & (rows.entry_date >= year_start(y - SELECTION_YEARS)).to_numpy()
        folds.append({"index": k + 1, "year": y, "start": year_start(y), "end": year_start(y + FOLD_YEARS),
                      "selectionFrom": year_start(y - SELECTION_YEARS), "train": train, "selection": selection,
                      "validation": block_mask(rows, y)})
    return folds


def frontier_years(fold_starts=FOLD_STARTS):
    """Frontieres des modeles : Y (modele du pli) et Y-2 (modele qui choisit le seuil)."""
    return sorted({y for y in fold_starts} | {y - SELECTION_YEARS for y in fold_starts})


# ===================== poids d'unicite =====================

def average_uniqueness(sessions, open_ranges, targets):
    """
    Meme formule que ExampleWeights.averageUniqueness du back : nombre de trades ouverts chaque seance (entree et
    sortie incluses) ; poids = moyenne de 1 / ce nombre sur la vie du trade. Somme dans le meme ordre que Java.
    """
    delta = [0] * (sessions + 1)
    for a, b in open_ranges:
        delta[a] += 1
        delta[b + 1] -= 1
    concurrent, running = [0] * sessions, 0
    for t in range(sessions):
        running += delta[t]
        concurrent[t] = running
    weights = []
    for a, b in targets:
        total = 0.0
        for t in range(a, b + 1):
            total += 1.0 / concurrent[t]
        weights.append(total / (b - a + 1))
    return np.array(weights)


def fold_weights(rows, mask, sessions):
    """Poids des lignes du masque, calcules sur ces SEULES lignes (instrument par instrument)."""
    w = np.full(len(rows), np.nan)
    sub = np.flatnonzero(mask)
    symbols = rows.symbol.to_numpy()
    for symbol in sorted(set(symbols[sub])):
        idx = sub[symbols[sub] == symbol]
        ranges = list(zip(rows.entry_idx.to_numpy()[idx].tolist(), rows.exit_idx.to_numpy()[idx].tolist()))
        w[idx] = average_uniqueness(len(sessions[symbol]), ranges, ranges)
    return w


# ===================== regimes par frontiere =====================

def regime_features(prices, frontier, seeds=rg.SEEDS):
    """
    Pour chaque instrument : HMM appris sur les seules seances avant la frontiere (procedure de la phase 3), filtre
    avant sur toute la serie coupee ; probabilites des 3 cases et nombre de seances depuis le dernier changement du
    regime le plus probable (0 le jour du changement). Moins de MIN_HMM_SESSIONS seances d'apprentissage : pas de
    regime (valeurs vides). C'est fit_regimes puis regime_table (separes a la phase 5, memes calculs).
    """
    fitted, info = fit_regimes(prices, frontier, seeds)
    return regime_table(fitted, prices), info


def fit_regimes(prices, frontier, seeds=rg.SEEDS):
    """
    APPRENTISSAGE seul : un HMM par instrument, sur ses seules seances avant la frontiere. Renvoie les modeles appris
    (instruments avec au moins MIN_HMM_SESSIONS seances d'apprentissage) et leur description.
    """
    fitted, info = {}, {}
    end = frontier - pd.Timedelta(days=1)
    for symbol, part in prices.groupby("symbol", sort=True):
        dates, close = part.date.to_numpy(), part.adj_close.to_numpy()
        _, vol = rg.features(close)
        n_train = int(((~np.isnan(vol)) & (dates < np.datetime64(frontier))).sum())
        if n_train < MIN_HMM_SESSIONS:
            info[symbol] = {"trained": False, "trainSessions": n_train}
            continue
        hmm = rg.fit_regime_model(symbol, dates, close, seeds, window=(pd.Timestamp.min, end))
        fitted[symbol] = hmm
        info[symbol] = {"trained": True, "trainSessions": n_train, "trainFrom": hmm["trainFrom"],
                        "trainTo": hmm["trainTo"], "bestSeed": hmm["bestSeed"],
                        "bestLogLikelihood": hmm["bestLogLikelihood"],
                        "states": [{k: s[k] for k in ("label", "meanReturn", "meanVolatility", "persistence")}
                                   for s in hmm["states"]]}
    return fitted, info


def regime_table(fitted, prices):
    """
    APPLICATION seule : filtre avant de chaque HMM appris sur la serie de son instrument (sans rien reapprendre) ;
    probabilites des 3 cases et age du regime. Un instrument sans HMM appris est absent de la table.
    """
    tables = []
    for symbol, part in prices.groupby("symbol", sort=True):
        if symbol not in fitted:
            continue
        d, p, _ = rg.apply_regime_model(fitted[symbol], part.date.to_numpy(), part.adj_close.to_numpy())
        most = p.argmax(axis=1)
        age = np.zeros(len(most), dtype=np.int64)
        for t in range(1, len(most)):
            age[t] = age[t - 1] + 1 if most[t] == most[t - 1] else 0
        tables.append(pd.DataFrame({"symbol": symbol, "signal_date": d, REGIME_COLUMNS[0]: p[:, 0],
                                    REGIME_COLUMNS[1]: p[:, 1], REGIME_COLUMNS[2]: p[:, 2],
                                    REGIME_COLUMNS[3]: age.astype(float)}))
    return pd.concat(tables, ignore_index=True) if tables else pd.DataFrame(
        columns=["symbol", "signal_date"] + REGIME_COLUMNS)


def with_regimes(rows, table):
    """Variables de regime au jour du signal de chaque ligne (vides si absentes)."""
    merged = rows[["symbol", "signal_date"]].merge(table, on=["symbol", "signal_date"], how="left")
    return merged[REGIME_COLUMNS].to_numpy(dtype=float)


# ===================== modeles, seuils, mesures =====================

def fit_predict(kind, params, x_train, y, w, x_pred):
    """Apprentissage (fit_model) puis prediction (predict), separes a la phase 5 sans changer les calculs."""
    return predict(fit_model(kind, params, x_train, y, w), x_pred)


def fit_model(kind, params, x_train, y, w):
    """APPRENTISSAGE seul, avec les poids d'unicite. Renvoie le modele appris."""
    model = make_model(kind, params)
    if kind == "LR":
        model.fit(x_train, y, model__sample_weight=w)
    else:
        model.fit(x_train, y, sample_weight=w)
    if kind == "RF":
        model.set_params(n_jobs=1)          # prediction sur un seul coeur : memes probabilites a chaque lancement
    return model


def predict(model, x):
    """PREDICTION seule : probabilite de gain de chaque ligne."""
    return model.predict_proba(x)[:, 1]


def evaluate_fold(p, y, r, threshold):
    """Mesures NON ponderees sur le bloc de validation."""
    accepted = np.ones(len(p), bool) if threshold is None else p >= threshold
    n_acc = int(accepted.sum())
    mean_all = float(r.mean())
    mean_acc = float(r[accepted].mean()) if n_acc else 0.0
    both = len(np.unique(y)) == 2
    return {"validationRows": int(len(p)), "validationAccepted": n_acc,
            "validationAcceptedShare": float(accepted.mean()),
            "auc": float(roc_auc_score(y, p)) if both else float("nan"),
            "brier": float(brier_score_loss(y, p)),
            "precisionAccepted": float(y[accepted].mean()) if n_acc else float("nan"),
            "meanReturnAccepted": mean_acc, "meanReturnAll": mean_all, "delta": mean_acc - mean_all}, accepted


def select_configuration(summaries, min_folds=MIN_FOLDS_WON):
    """Regle de choix (SELECTION_RULE) ; summaries dans l'ordre de la liste. Renvoie l'id retenu ou None."""
    best = None
    for s in summaries:
        if s["foldsWon"] >= min_folds and s["meanDelta"] > 0 and (best is None or s["meanDelta"] > best["meanDelta"]):
            best = s
    return None if best is None else best["config"]


def regimes_verdict(pairs, min_folds=MIN_FOLDS_WON, min_pairs=4):
    """Regle REGIME_RULE : chaque couple, puis la conclusion globale."""
    for p in pairs:
        p["v2Better"] = bool(p["meanDeltaDiff"] > 0 and p["foldsV2Better"] >= min_folds)
    n = sum(p["v2Better"] for p in pairs)
    return n, n >= min_pairs


# ===================== bootstrap par mois =====================

def month_multiplicities(months_per_fold, draws=BOOTSTRAP_DRAWS, seed=SEED):
    """Tirages communs a toutes les configurations : dans chaque pli, ses mois tires avec remise (multiplicites)."""
    rng = np.random.default_rng(seed)
    out = []
    for m in months_per_fold:
        picks = rng.integers(0, m, size=(draws, m))
        mult = np.zeros((draws, m))
        for b in range(draws):
            mult[b] = np.bincount(picks[b], minlength=m)
        out.append(mult)
    return out


def bootstrap_mean_delta(month_parts, multiplicities):
    """
    month_parts[k] = (n_all, s_all, n_acc, s_acc), vecteurs par mois du pli k. Renvoie l'ecart moyen (sur les plis)
    de chaque tirage.
    """
    total = 0.0
    for (n_all, s_all, n_acc, s_acc), mult in zip(month_parts, multiplicities):
        na, sa, nc, sc = mult @ n_all, mult @ s_all, mult @ n_acc, mult @ s_acc
        mean_acc = np.divide(sc, nc, out=np.zeros_like(sc), where=nc > 0)
        total = total + (mean_acc - sa / na)
    return total / len(month_parts)


def interval(values):
    lo, hi = np.percentile(values, [2.5, 97.5])
    return float(lo), float(hi)


# ===================== deroulement complet (sans rien ecrire) =====================

def run(rows, prices, features_v1, configs=None, seeds=rg.SEEDS, draws=BOOTSTRAP_DRAWS, fold_starts=FOLD_STARTS,
        log=print):
    """
    Tout le calcul. rows : jeu complet du back ; prices : prix ajustes de l'instantane. La regle 1 est appliquee ici,
    en premier. Renvoie des tables et des dictionnaires (rien n'est ecrit).
    """
    configs = candidate_configs() if configs is None else configs
    rows, prices, rule_one = apply_rule_one(rows, prices)
    sessions = session_calendars(prices)
    rows = add_session_indices(rows, sessions)
    folds = make_folds(rows, sessions, fold_starts)
    frontiers = frontier_years(fold_starts)
    y = rows.label.to_numpy().astype(int)
    r = rows.return_rate.to_numpy(dtype=float)
    x_v1 = rows[features_v1].to_numpy(dtype=float)
    strategies = rows.strategy.to_numpy()

    with threadpool_limits(limits=1):
        # ---- par frontiere : regimes, poids, modeles appris avant F, predictions sur le bloc [F, F+2) ----
        scores = {c["id"]: {} for c in configs}
        scores[ALL_ACCEPT], scores[STRATEGY_ONLY] = {}, {}
        hmm_info, weights, train_rows, missing_regimes, occupancy = {}, {}, {}, {}, {}
        for year in frontiers:
            frontier = year_start(year)
            table, info = regime_features(prices, frontier, seeds)
            hmm_info[str(year)] = info
            occupancy[str(year)] = state_occupancy(table, frontier, info)     # diagnostic ajoute apres les resultats
            missing_regimes[str(year)] = sorted(s for s, v in info.items() if not v["trained"])
            x_v2 = np.column_stack([x_v1, with_regimes(rows, table)])
            train = training_mask(rows, frontier, sessions)
            target = block_mask(rows, year)
            w = fold_weights(rows, train, sessions)
            weights[str(year)] = dict(zip(rows.id[train], w[train]))
            train_rows[str(year)] = {"rows": int(train.sum()), "weightSum": float(w[train].sum())}
            overall = float(y[train].mean())
            rates = pd.Series(y[train]).groupby(strategies[train]).mean().to_dict()
            scores[ALL_ACCEPT][year] = np.full(len(rows), overall)
            scores[STRATEGY_ONLY][year] = np.array([rates.get(s, overall) for s in strategies], dtype=float)
            for c in configs:
                x = x_v1 if c["features"] == "v1" else x_v2
                p = np.full(len(rows), np.nan)
                if target.any():
                    p[target] = fit_predict(c["kind"], c["params"], x[train], y[train], w[train], x[target])
                scores[c["id"]][year] = p
            log(f"frontière {year} : {int(train.sum())} lignes d'entraînement, régimes absents : "
                f"{', '.join(missing_regimes[str(year)]) or 'aucun'}")

    # ---- par pli : seuil sur la fenetre de choix (modele Y-2), puis validation (modele Y) ----
    names = [ALL_ACCEPT, STRATEGY_ONLY] + [c["id"] for c in configs]
    fold_rows, month_parts = [], {n: [] for n in names}
    months_per_fold = []
    for f in folds:
        val, sel = f["validation"], f["selection"]
        months = rows.entry_date[val].dt.to_period("M").to_numpy()
        month_list = sorted(set(months))
        months_per_fold.append(len(month_list))
        month_of = np.array([month_list.index(m) for m in months])
        for n in names:
            if n == ALL_ACCEPT:
                choice = {"threshold": None, "acceptedShare": 1.0}
            else:
                choice = ml.choose_threshold(scores[n][f["year"] - SELECTION_YEARS][sel], r[sel])
            p = scores[n][f["year"]][val]
            measures, accepted = evaluate_fold(p, y[val], r[val], choice["threshold"])
            fold_rows.append({"config": n, "fold": f["index"], "validationFrom": str(f["start"].date()),
                              "validationTo": str((f["end"] - pd.Timedelta(days=1)).date()),
                              "trainRows": int(f["train"].sum()), "selectionRows": int(sel.sum()),
                              "threshold": choice["threshold"], "selectionAcceptedShare": choice["acceptedShare"],
                              **measures})
            m = len(month_list)
            month_parts[n].append((np.bincount(month_of, minlength=m).astype(float),
                                   np.bincount(month_of, weights=r[val], minlength=m),
                                   np.bincount(month_of[accepted], minlength=m).astype(float),
                                   np.bincount(month_of[accepted], weights=r[val][accepted], minlength=m)))
    folds_table = pd.DataFrame(fold_rows)

    # ---- par configuration : moyenne, ecart-type, plis gagnes, bootstrap ----
    mult = month_multiplicities(months_per_fold, draws)
    boot = {n: bootstrap_mean_delta(month_parts[n], mult) for n in names}
    summaries = []
    for n in names:
        t = folds_table[folds_table.config == n]
        lo, hi = interval(boot[n])
        summaries.append({"config": n, "candidate": n not in (ALL_ACCEPT, STRATEGY_ONLY),
                          "meanDelta": float(t.delta.mean()), "stdDelta": float(t.delta.std(ddof=1)),
                          "foldsWon": int((t.delta > 0).sum()), "ciLow": lo, "ciHigh": hi,
                          "meanAuc": float(t.auc.mean()), "stdAuc": float(t.auc.std(ddof=1)),
                          "meanBrier": float(t.brier.mean()),
                          "meanSelectionAcceptedShare": float(t.selectionAcceptedShare.mean()),
                          "meanValidationAcceptedShare": float(t.validationAcceptedShare.mean())})
    candidates = [s for s in summaries if s["candidate"]]
    retained = select_configuration(candidates)

    # ---- v1 contre v2, a modele et reglage egaux ----
    pairs = []
    for c1 in [c for c in configs if c["features"] == "v1"]:
        c2 = next((c for c in configs if c["pair"] == c1["pair"] and c["features"] == "v2"), None)
        if c2 is None:
            continue
        t1 = folds_table[folds_table.config == c1["id"]].delta.to_numpy()
        t2 = folds_table[folds_table.config == c2["id"]].delta.to_numpy()
        a1 = folds_table[folds_table.config == c1["id"]].auc.to_numpy()
        a2 = folds_table[folds_table.config == c2["id"]].auc.to_numpy()
        lo, hi = interval(boot[c2["id"]] - boot[c1["id"]])
        pairs.append({"pair": c1["pair"], "v1": c1["id"], "v2": c2["id"], "meanDeltaDiff": float(t2.mean() - t1.mean()),
                      "foldsV2Better": int((t2 > t1).sum()), "ciLow": lo, "ciHigh": hi,
                      "meanAucDiff": float(a2.mean() - a1.mean())})
    n_pairs, regimes_help = regimes_verdict(pairs)

    return {"rows": rows, "ruleOne": rule_one, "folds": folds, "foldsTable": folds_table, "summaries": summaries,
            "retained": retained, "pairs": pairs, "pairsV2Better": n_pairs, "regimesHelp": regimes_help,
            "hmm": hmm_info, "missingRegimes": missing_regimes, "weights": weights, "trainRows": train_rows,
            "configs": configs, "monthsPerFold": months_per_fold, "sessions": sessions,
            "boot": boot, "occupancy": occupancy}


# ===================== diagnostics AJOUTES APRES LES RESULTATS (affichage seulement) =====================

def diagnostics(result):
    """
    Ajoutes apres avoir vu les resultats, sans rien changer aux calculs : ils relisent les tables et les tirages du
    bootstrap deja calcules.
      1. configuration retenue - « strategie seule » : difference d'ecart moyen, plis ou la retenue fait mieux, IC 95 %
         apparie (memes tirages) ;
      2. meme modele et meme reglage avec l'autre version des variables (v1 si la retenue est en v2) ;
      3. parts acceptees sur la fenetre de choix et en validation, et leur ecart pli par pli.
    """
    t, boot, retained = result["foldsTable"], result["boot"], result["retained"]
    by_id = {s["config"]: s for s in result["summaries"]}
    meta = {c["id"]: c for c in result["configs"]}
    out = {"note": DIAGNOSTICS_NOTE, "retained": retained, "retainedMinusStrategyOnly": None,
           "retainedOtherFeatures": None}

    def deltas(config):
        return t[t.config == config].sort_values("fold").delta.to_numpy()

    if retained is not None and STRATEGY_ONLY in boot:
        dr, ds = deltas(retained), deltas(STRATEGY_ONLY)
        lo, hi = interval(boot[retained] - boot[STRATEGY_ONLY])
        out["retainedMinusStrategyOnly"] = {
            "config": retained, "meanDiff": float(dr.mean() - ds.mean()), "foldsRetainedBetter": int((dr > ds).sum()),
            "ciLow": lo, "ciHigh": hi, "byFold": [float(x) for x in dr - ds]}
    if retained is not None and retained in meta:
        c = meta[retained]
        other = next((x for x in result["configs"] if x["pair"] == c["pair"] and x["features"] != c["features"]), None)
        pair = next((p for p in result["pairs"] if p["pair"] == c["pair"]), None)
        if other is not None:
            s = by_id[other["id"]]
            out["retainedOtherFeatures"] = {
                "config": other["id"], "features": other["features"], "meanDelta": s["meanDelta"],
                "stdDelta": s["stdDelta"], "foldsWon": s["foldsWon"], "ciLow": s["ciLow"], "ciHigh": s["ciHigh"],
                "meanAuc": s["meanAuc"], "byFold": [float(x) for x in deltas(other["id"])],
                "retainedByFold": [float(x) for x in deltas(retained)],
                "v2MinusV1": None if pair is None else {k: pair[k] for k in
                                                        ("meanDeltaDiff", "foldsV2Better", "ciLow", "ciHigh")}}

    shares = []
    for s in result["summaries"]:
        if s["config"] == ALL_ACCEPT:
            continue                                        # pas de seuil : 100 % accepte des deux cotes
        part = t[t.config == s["config"]].sort_values("fold")
        gap = (part.validationAcceptedShare - part.selectionAcceptedShare).to_numpy()
        k = int(np.argmax(np.abs(gap)))
        shares.append({"config": s["config"], "candidate": s["candidate"],
                       "meanSelection": float(part.selectionAcceptedShare.mean()),
                       "meanValidation": float(part.validationAcceptedShare.mean()),
                       "meanAbsGap": float(np.abs(gap).mean()), "maxAbsGap": float(abs(gap[k])),
                       "maxGap": float(gap[k]), "foldOfMax": int(part.fold.iloc[k]),
                       "gapsByFold": [float(x) for x in gap]})
    by_fold = []
    for k, f in enumerate(result["folds"]):
        best = max(shares, key=lambda x: abs(x["gapsByFold"][k]))
        by_fold.append({"fold": f["index"], "config": best["config"], "gap": best["gapsByFold"][k]})
    out["acceptedShares"] = {"definition": "écart = part acceptée en validation − part acceptée sur la fenêtre de "
                                           "choix (même seuil, modèle Y sur la validation, modèle Y-2 sur la "
                                           "fenêtre de choix)", "byConfig": shares, "largestGapByFold": by_fold}
    return out


def state_occupancy(table, frontier, info, years=FOLD_YEARS):
    """
    Diagnostic ajoute apres les resultats : pour chaque instrument, part des jours ou chaque case est la plus probable
    (filtre avant), pendant l'apprentissage du HMM (jours avant la frontiere F) et sur les 2 ans ou il sert ensuite
    ([F, F+2)). Instrument sans regime : absent.
    """
    use_end = np.datetime64(year_start(frontier.year + years))
    out = {}
    for symbol, part in table.groupby("symbol", sort=True):
        most = part[REGIME_COLUMNS[:3]].to_numpy(dtype=float).argmax(axis=1)
        dates = part.signal_date.to_numpy()
        periods = {"train": dates < np.datetime64(frontier),
                   "after": (dates >= np.datetime64(frontier)) & (dates < use_end)}
        out[symbol] = {"labels": [s["label"] for s in info[symbol]["states"]],
                       "volatility": [s["meanVolatility"] for s in info[symbol]["states"]],
                       "persistence": [s["persistence"] for s in info[symbol]["states"]],
                       **{name: occupancy_period(dates[m], most[m]) for name, m in periods.items()}}
    return out


def occupancy_period(dates, most):
    """Nombre de jours, premiere et derniere date, part de chaque case (indices 0, 1, 2) parmi ces jours."""
    if len(most) == 0:
        return {"days": 0, "from": None, "to": None, "shares": [float("nan")] * 3}
    return {"days": int(len(most)), "from": str(pd.Timestamp(dates[0]).date()), "to": str(pd.Timestamp(dates[-1]).date()),
            "shares": [float(np.mean(most == k)) for k in range(3)]}


def phase3_occupancy(data_dir: Path, name: str, snapshot_sha256: str):
    """
    Diagnostic ajoute apres les resultats, EN LECTURE SEULE : meme controle sur les regimes de la phase 3
    (research-regimes-<nom>, enregistres en base sous l'id 1). Empreinte et instantane verifies ; regle 1 appliquee
    a la lecture (2021 et apres, et BTC/USD, ecartes). Le HMM de la phase 3 ne sert a rien d'autre ici.
    """
    path = data_dir / f"research-regimes-{name}.json"
    if not path.exists():
        return {"checked": False, "reason": f"{path.name} absent"}
    desc = json.loads(path.read_text(encoding="utf-8"))
    raw = (data_dir / desc["csvFile"]).read_bytes().decode("utf-8")
    digest = rg.sha256_lines(raw)
    if digest != desc["sha256"]:
        sys.exit(f"Empreinte des régimes de la phase 3 différente : annoncée {desc['sha256']}, calculée {digest}.")
    if desc["snapshotSha256"] != snapshot_sha256:
        sys.exit("Les régimes de la phase 3 ne viennent pas du même instantané que le jeu complet.")
    regimes = pd.read_csv(io.StringIO(raw), parse_dates=["date"])
    kept = regimes[(regimes.date < DATA_END) & (regimes.symbol != UNSEEN_SYMBOL)]       # regle 1
    out = {}
    for symbol, part in kept.groupby("symbol", sort=True):
        info = desc["instruments"][symbol]
        labels = [s["label"] for s in info["states"]]
        most = part.regime.map({label: k for k, label in enumerate(labels)}).to_numpy()
        if np.isnan(most.astype(float)).any():
            sys.exit(f"Régime inconnu dans les régimes de la phase 3 ({symbol}).")
        dates = part.date.to_numpy()
        train_to = np.datetime64(pd.Timestamp(info["trainTo"]))
        periods = {"train": (dates >= np.datetime64(pd.Timestamp(info["trainFrom"]))) & (dates <= train_to),
                   "after": dates > train_to}
        out[symbol] = {"labels": labels, "volatility": [s["meanVolatility"] for s in info["states"]],
                       "persistence": [s["persistence"] for s in info["states"]],
                       **{n: occupancy_period(dates[m], most[m].astype(int)) for n, m in periods.items()}}
    return {"checked": True, "name": desc["name"], "file": desc["csvFile"], "sha256": digest,
            "rowsRead": int(len(regimes)), "rowsKept": int(len(kept)), "instruments": out}


def occupancy_records(occupancy, phase3):
    """Une ligne par source, frontiere, instrument, periode et case (fichier hmm_occupancy.csv)."""
    sources = [("walk-forward", year, by_symbol) for year, by_symbol in occupancy.items()]
    if phase3.get("checked"):
        sources.append(("phase 3", "", phase3["instruments"]))
    out = []
    for source, frontier, by_symbol in sources:
        for symbol, o in by_symbol.items():
            for period in ("train", "after"):
                x = o[period]
                for k in range(3):
                    share = x["shares"][k]
                    out.append({"source": source, "frontier": frontier, "symbol": symbol, "period": period,
                                "from": x["from"], "to": x["to"], "days": x["days"], "slot": k + 1,
                                "state": o["labels"][k], "meanVolatility": o["volatility"][k],
                                "persistence": o["persistence"][k], "share": share,
                                "below2pct": bool(share < MIN_STATE_SHARE)})
    return out


# ===================== textes de conclusion =====================

def pts(x, digits=2):
    """Ecart de rendement en points de pourcentage, signe compris."""
    return "—" if x is None or np.isnan(x) else f"{x * 100:+.{digits}f} pt".replace(".", ",")


def decision_text(result, n_candidates):
    n_folds = len(result.get("folds", FOLD_STARTS))
    by_id = {s["config"]: s for s in result["summaries"]}
    labels = {c["id"]: c["label"] for c in result["configs"]}
    ref = by_id.get(STRATEGY_ONLY)
    ref_text = None if ref is None else (
        f"référence « stratégie seule » : écart moyen {pts(ref['meanDelta'])}, meilleure dans {ref['foldsWon']} plis "
        f"sur {n_folds}, intervalle [{pts(ref['ciLow'])} ; {pts(ref['ciHigh'])}]")
    if result["retained"] is None:
        out = ["Pas d'amélioration : aucune configuration ne bat « tout accepter » dans au moins "
               f"{MIN_FOLDS_WON} plis sur {n_folds} avec un écart moyen positif."]
        if ref_text:
            out.append(f"Pour comparaison, {ref_text}.")
        return out
    s = by_id[result["retained"]]
    out = [f"Configuration retenue : {labels[s['config']]}. Écart moyen avec « tout accepter » {pts(s['meanDelta'])} "
           f"par trade (écart-type {pts(s['stdDelta'])}), meilleure dans {s['foldsWon']} plis sur {n_folds}, "
           f"intervalle de confiance à 95 % [{pts(s['ciLow'])} ; {pts(s['ciHigh'])}]."]
    if s["ciLow"] <= 0 <= s["ciHigh"]:
        out.append("Amélioration non démontrée statistiquement : l'intervalle de confiance à 95 % contient 0.")
    # comparaison affichee avec la reference la plus simple (elle n'est pas candidate : la regle de choix est inchangee)
    if ref is not None and ref["meanDelta"] >= s["meanDelta"]:
        out.append(f"La {ref_text}, fait au moins aussi bien : la configuration retenue ne bat pas le filtre le plus "
                   "simple (taux de gain de chaque stratégie sur l'entraînement du pli).")
    elif ref is not None:
        out.append(f"Elle fait mieux que la {ref_text}.")
    out.append(f"Ce score est optimiste : c'est la meilleure de {n_candidates} configurations, choisie sur ces mêmes "
               "plis. Le juge reste le test de la phase 5.")
    return out


def regimes_text(result):
    n, n_folds = len(result["pairs"]), len(result["folds"])
    if result["regimesHelp"]:
        text = (f"Les régimes apportent quelque chose : v2 bat v1 (écart moyen et au moins {MIN_FOLDS_WON} plis sur "
                f"{n_folds}) pour {result['pairsV2Better']} couples sur {n}.")
    else:
        text = (f"Pas d'apport démontré des régimes : v2 bat v1 (écart moyen et au moins {MIN_FOLDS_WON} plis sur "
                f"{n_folds}) pour {result['pairsV2Better']} couple(s) sur {n} seulement (il en faut 4).")
    # taille des differences et intervalle apparie de chaque couple (information ; la regle est inchangee)
    if result["pairs"]:
        diffs = [p["meanDeltaDiff"] for p in result["pairs"]]
        shown = sum(p["ciLow"] > 0 for p in result["pairs"])
        text += (f" Écart moyen v2 − v1 de {pts(min(diffs))} à {pts(max(diffs))} selon le couple ; "
                 + ("aucun intervalle de confiance apparié à 95 % n'exclut 0 : différence non démontrée "
                    "statistiquement." if shown == 0 else
                    f"{shown} intervalle(s) de confiance apparié(s) à 95 % sur {n} au-dessus de 0."))
    return text


def config_labels(result):
    labels = {c["id"]: c["label"] for c in result["configs"]}
    labels.update({ALL_ACCEPT: "Tout accepter (référence)", STRATEGY_ONLY: "Stratégie seule (référence)"})
    return labels


def share_pts(x):
    """Ecart absolu entre deux parts, en points de pourcentage."""
    return f"{x * 100:.1f} pt".replace(".", ",")


def diagnostics_text(diag, labels, n_folds):
    """Phrases des diagnostics 1 a 3 (ajoutes apres les resultats), par diagnostic."""
    out = {"retainedMinusStrategyOnly": [], "retainedOtherFeatures": [], "acceptedShares": []}
    d = diag["retainedMinusStrategyOnly"]
    if d is None:
        out["retainedMinusStrategyOnly"].append("Pas de configuration retenue : pas de comparaison appariée avec "
                                                "« stratégie seule ».")
    else:
        out["retainedMinusStrategyOnly"].append(
            f"Configuration retenue − « stratégie seule » : différence d'écart moyen {pts(d['meanDiff'])} par trade ; "
            f"la retenue fait mieux dans {d['foldsRetainedBetter']} plis sur {n_folds} ; intervalle de confiance "
            f"apparié à 95 % (mêmes tirages du bootstrap) [{pts(d['ciLow'])} ; {pts(d['ciHigh'])}].")
    o = diag["retainedOtherFeatures"]
    if o is not None:
        out["retainedOtherFeatures"].append(
            f"Même modèle et même réglage en {o['features']} ({labels[o['config']]}) : écart moyen "
            f"{pts(o['meanDelta'])}, meilleure que « tout accepter » dans {o['foldsWon']} plis sur {n_folds}, "
            f"intervalle à 95 % [{pts(o['ciLow'])} ; {pts(o['ciHigh'])}], AUC moyenne {ml.num(o['meanAuc'])}.")
        p = o["v2MinusV1"]
        if p is not None:
            out["retainedOtherFeatures"].append(
                f"v2 − v1 pour ce couple : {pts(p['meanDeltaDiff'])} par trade, v2 fait mieux dans "
                f"{p['foldsV2Better']} plis sur {n_folds}, intervalle apparié à 95 % [{pts(p['ciLow'])} ; "
                f"{pts(p['ciHigh'])}].")
    shares = diag["acceptedShares"]["byConfig"]
    candidates = [x for x in shares if x["candidate"]]
    if candidates:
        low = min(candidates, key=lambda x: x["meanAbsGap"])
        high = max(candidates, key=lambda x: x["meanAbsGap"])
        top = max(shares, key=lambda x: x["maxAbsGap"])
        ref = next((x for x in shares if x["config"] == STRATEGY_ONLY), None)
        text = (f"Parts acceptées : écart absolu moyen entre la validation et la fenêtre de choix de "
                f"{share_pts(low['meanAbsGap'])} ({labels[low['config']]}) à {share_pts(high['meanAbsGap'])} "
                f"({labels[high['config']]}) selon le candidat")
        if ref is not None:
            text += f" ; « stratégie seule » : {share_pts(ref['meanAbsGap'])}"
        text += (f". Plus grand écart sur un pli : {pts(top['maxGap'], 1)} ({labels[top['config']]}, pli "
                 f"{top['foldOfMax']}).")
        out["acceptedShares"].append(text)
        kept = next((x for x in shares if x["config"] == diag.get("retained")), None)
        if kept is not None:
            out["acceptedShares"].append(
                f"Configuration retenue : écart absolu moyen {share_pts(kept['meanAbsGap'])}, plus grand "
                f"{pts(kept['maxGap'], 1)} (pli {kept['foldOfMax']}).")
    return out


def all_sentences(sentences):
    return [s for part in sentences.values() for s in part]


def occupancy_flag_text(record):
    where = (f"frontière {record['frontier']}" if record["source"] == "walk-forward" else "phase 3")
    period = "d'apprentissage" if record["period"] == "train" else "suivants"
    count = int(round(record["share"] * record["days"]))
    return (f"{record['symbol']}, {where} : « {rg.LABELS_FR[record['state']]} » (vol. moyenne "
            f"{ml.pct(record['meanVolatility'], 2)}, persistance {ml.num(record['persistence'], 3)}) le plus probable "
            f"{ml.pct(record['share'], 2)} des jours {period} ({count} sur {record['days']}, "
            f"{record['from']} → {record['to']})")


# ===================== fichiers =====================

FOLD_COLUMNS = ["config", "fold", "validationFrom", "validationTo", "trainRows", "selectionRows", "threshold",
                "selectionAcceptedShare", "validationRows", "validationAccepted", "validationAcceptedShare", "auc",
                "brier", "precisionAccepted", "meanReturnAccepted", "meanReturnAll", "delta"]
CONFIG_COLUMNS = ["config", "candidate", "model", "setting", "features", "meanDelta", "stdDelta", "foldsWon", "ciLow",
                  "ciHigh", "meanAuc", "stdAuc", "meanBrier", "meanSelectionAcceptedShare",
                  "meanValidationAcceptedShare", "eligible", "retained"]
OCCUPANCY_COLUMNS = ["source", "frontier", "symbol", "period", "from", "to", "days", "slot", "state", "meanVolatility",
                     "persistence", "share", "below2pct"]


def cell(v):
    if v is None or (isinstance(v, float) and np.isnan(v)):
        return ""
    if isinstance(v, (bool, np.bool_)):
        return "true" if v else "false"
    if isinstance(v, (float, np.floating)):
        return repr(float(v))
    text = str(v)
    if any(ch in text for ch in ',"\n\r'):
        return '"' + text.replace('"', '""') + '"'      # texte avec une virgule (ex. reglage) : entre guillemets
    return text


def csv_text(records, columns):
    """
    CSV : virgule, point decimal, valeur vide = absente, texte contenant une virgule entre guillemets ; aucune date de
    generation (empreinte reproductible).
    """
    lines = [",".join(columns)] + [",".join(cell(rec.get(c)) for c in columns) for rec in records]
    return "\n".join(lines) + "\n"


def config_records(result):
    meta = {c["id"]: c for c in result["configs"]}
    out = []
    for s in result["summaries"]:
        c = meta.get(s["config"])
        out.append(dict(s, model=c["kind"] if c else "référence", setting=c["setting"] if c else "",
                        features=c["features"] if c else "",
                        eligible=bool(s["candidate"] and s["foldsWon"] >= MIN_FOLDS_WON and s["meanDelta"] > 0),
                        retained=s["config"] == result["retained"]))
    return out


def pip_freeze():
    """Equivalent de pip freeze : toutes les distributions installees, avec leur version."""
    seen = {}
    for d in metadata.distributions():
        name = d.metadata["Name"]
        if name and name.lower() not in seen:
            seen[name.lower()] = f"{name}=={d.version}"
    return [seen[k] for k in sorted(seen)]


def kept_dataset_check(data_dir, name, result):
    """
    Controle croise : avec la frontiere 2018-01-01, la purge et la marge du script retrouvent-elles les exemples
    d'entrainement (TRAIN) du back ? Seules les colonnes id et assignment du jeu de meta-labeling sont lues.
    """
    path = data_dir / f"research-dataset-{name}.csv"
    if not path.exists():
        return {"checked": False, "reason": f"{path.name} absent"}
    kept = pd.read_csv(path, usecols=["id", "assignment"])
    java = set(kept.id[kept.assignment == "TRAIN"])
    rows = result["rows"]
    mask = training_mask(rows, pd.Timestamp("2018-01-01"), result["sessions"])
    python = set(rows.id[mask])
    return {"checked": True, "backTrain": len(java), "scriptTrain": len(python), "identical": java == python,
            "onlyBack": len(java - python), "onlyScript": len(python - java)}


def weights_check(result):
    """
    Controle de la formule : poids recalcules par le script sur TOUTES les lignes gardees par la regle 1, compares
    a la colonne weight du back (calculee sur tous les trades fermes). Ils ne peuvent differer que pour les trades
    qui chevauchent un trade ferme apres 2020 (que le back compte et que la regle 1 retire).
    """
    rows = result["rows"]
    w = fold_weights(rows, np.ones(len(rows), bool), result["sessions"])
    back = rows.weight.to_numpy(dtype=float)
    same = w == back
    return {"rows": int(len(rows)), "identical": int(same.sum()),
            "maxAbsDifference": float(np.max(np.abs(w - back))),
            "latestExitAmongIdentical": str(rows.exit_date[same].max().date()) if same.any() else None,
            "earliestExitAmongDifferent": str(rows.exit_date[~same].min().date()) if (~same).any() else None}


def evaluate(data_dir: Path, name: str, out=None, configs=None, seeds=rg.SEEDS, draws=BOOTSTRAP_DRAWS,
             fold_starts=FOLD_STARTS, log=print):
    """Lecture, controles, calcul, puis ecriture des sorties (hors du depot)."""
    started = datetime.datetime.now()
    df, desc, digest = load_dataset(data_dir, name)
    prices, pdesc, pdigest = rg.load_prices(data_dir, name)
    if desc["snapshotSha256"] != pdesc["snapshotSha256"]:
        sys.exit("Le jeu complet et les prix ne viennent pas du même instantané.")
    features_v1 = v1_columns(desc)
    result = run(df, prices, features_v1, configs, seeds, draws, fold_starts, log=log)
    cross = kept_dataset_check(data_dir, name, result)
    wcheck = weights_check(result)

    out = Path(out) if out else data_dir / f"walkforward-{name}"
    out.mkdir(parents=True, exist_ok=True)
    folds_csv = csv_text(result["foldsTable"].to_dict("records"), FOLD_COLUMNS)
    configs_csv = csv_text(config_records(result), CONFIG_COLUMNS)
    (out / "folds.csv").write_text(folds_csv, encoding="utf-8", newline="")
    (out / "configurations.csv").write_text(configs_csv, encoding="utf-8", newline="")

    n_candidates = sum(1 for s in result["summaries"] if s["candidate"])
    decision = decision_text(result, n_candidates)
    regimes_sentence = regimes_text(result)

    # diagnostics ajoutes apres les resultats : sorties en plus, folds.csv et configurations.csv inchanges
    diag = diagnostics(result)
    phase3 = phase3_occupancy(data_dir, name, desc["snapshotSha256"])
    occupancy = occupancy_records(result["occupancy"], phase3)
    occupancy_csv = csv_text(occupancy, OCCUPANCY_COLUMNS)
    (out / "hmm_occupancy.csv").write_text(occupancy_csv, encoding="utf-8", newline="")
    diag_sentences = diagnostics_text(diag, config_labels(result), len(result["folds"]))
    flagged = [r for r in occupancy if r["below2pct"]]
    description = {
        "name": f"walkforward-{name}",
        "generatedAt": datetime.datetime.now().replace(microsecond=0).isoformat(),
        "durationSeconds": round((datetime.datetime.now() - started).total_seconds(), 1),
        "inputs": {"dataset": {"file": desc["csvFile"], "sha256": digest, "rows": desc["rows"],
                               "featureVersion": desc.get("featureVersion")},
                   "prices": {"file": pdesc["csvFile"], "sha256": pdigest, "rows": pdesc["rows"]},
                   "snapshot": {"id": desc["snapshotId"], "name": desc["snapshotName"],
                                "sha256": desc["snapshotSha256"]}},
        "ruleOne": dict(result["ruleOne"], dataEnd=str(DATA_END.date()), excludedSymbol=UNSEEN_SYMBOL,
                        text="trade gardé seulement s'il est fermé avant le 2021-01-01, hors BTC/USD ; prix coupés "
                             "au 2020-12-31 ; appliquée avant tout calcul"),
        "folds": [{"fold": f["index"], "validation": [str(f["start"].date()),
                                                       str((f["end"] - pd.Timedelta(days=1)).date())],
                   "selectionWindow": [str(f["selectionFrom"].date()),
                                       str((f["start"] - pd.Timedelta(days=1)).date())],
                   "trainRows": int(f["train"].sum()), "selectionRows": int(f["selection"].sum()),
                   "validationRows": int(f["validation"].sum()),
                   "months": result["monthsPerFold"][f["index"] - 1]} for f in result["folds"]],
        "split": {"block": "année de la date d'entrée", "purge": "sortie avant la frontière",
                  "marginSessions": MARGIN_SESSIONS,
                  "marginRule": "entrées pendant les 20 dernières séances de l'instrument avant la frontière retirées "
                                "(ResearchDatasetSplit.marginStart)",
                  "models": "un modèle par frontière F (2007, 2009, …, 2019), appris sur l'entraînement d'avant F",
                  "threshold": f"choisi avec le modèle à la frontière Y-2 sur la fenêtre de choix [Y-2, Y) "
                               f"(entraînement du pli), règle de la phase 1 : rendement moyen maximal, au moins "
                               f"{int(ml.MIN_ACCEPTED_SHARE * 100)} % de signaux acceptés ; appliqué au modèle à la "
                               f"frontière Y sur la validation"},
        "trainingByFrontier": result["trainRows"],
        "weights": {"definition": "unicité moyenne (formule de ExampleWeights.averageUniqueness), recalculée à "
                                  "chaque frontière sur les SEULES lignes d'entraînement ; sert seulement à "
                                  "l'apprentissage", "formulaCheck": wcheck},
        "unweightedMeasures": "AUC, Brier et rendements ne sont pas pondérés",
        "crossCheck2018": cross,
        "features": {"v1": {"version": desc.get("featureVersion"), "columns": features_v1},
                     "v2": {"version": FEATURES_V2, "columns": features_v1 + REGIME_COLUMNS,
                            "regimeColumns": {
                                "p_haussier_calme": "probabilité filtrée de la case « haussier calme » au jour du signal",
                                "p_baissier_neutre": "probabilité filtrée de la case « baissier ou neutre »",
                                "p_agite": "probabilité filtrée de la case « agité »",
                                "regime_age": "séances depuis le dernier changement du régime le plus probable "
                                              "(0 le jour du changement)"}}},
        "hmm": {"procedure": "phase 3 (regimes.py) : rendement log du jour et volatilité 20 jours, HMM gaussien à 3 "
                             "états, covariance full, graines 0 à 9, meilleure vraisemblance, un seul cœur, filtre "
                             "avant ; réappris à chaque frontière sur les seules séances avant elle",
                "seeds": list(seeds), "minTrainSessions": MIN_HMM_SESSIONS, "byFrontier": result["hmm"],
                "missingRegimes": result["missingRegimes"]},
        "missingValues": MISSING_VALUES,
        "references": {ALL_ACCEPT: ALL_ACCEPT_DEFINITION, STRATEGY_ONLY: STRATEGY_ONLY_DEFINITION},
        "configurations": [{"id": c["id"], "label": c["label"], "model": c["kind"], "features": c["features"],
                            "params": model_description(c["kind"], c["params"])} for c in result["configs"]],
        "rules": {"delta": DELTA_DEFINITION, "selection": SELECTION_RULE, "regimes": REGIME_RULE,
                  "bootstrap": f"{draws} tirages ; dans chaque pli, ses mois (date d'entrée) tirés avec remise ; "
                               f"modèles et seuils figés ; mêmes tirages pour toutes les configurations ; graine "
                               f"{SEED} ; intervalle à 95 % (percentiles 2,5 et 97,5) de l'écart moyen sur les "
                               f"{len(result['folds'])} plis"},
        "results": {"retained": result["retained"], "decision": decision, "regimes": regimes_sentence,
                    "pairs": result["pairs"], "summaries": config_records(result)},
        "diagnosticsAddedAfterResults": dict(
            diag, sentences=diag_sentences,
            hmmOccupancy={"definition": "part des jours où chaque case est la plus probable (filtre avant) ; état "
                                        f"signalé si sa part est inférieure à {ml.pct(MIN_STATE_SHARE, 0)}",
                          "minShare": MIN_STATE_SHARE, "periods": OCCUPANCY_PERIODS, "file": "hmm_occupancy.csv",
                          "byFrontier": result["occupancy"], "phase3": phase3,
                          "flaggedTrain": [occupancy_flag_text(r) for r in flagged if r["period"] == "train"],
                          "flaggedAfter": [occupancy_flag_text(r) for r in flagged if r["period"] == "after"]}),
        "outputs": {"folds.csv": rg.sha256_lines(folds_csv), "configurations.csv": rg.sha256_lines(configs_csv),
                    "hmm_occupancy.csv": rg.sha256_lines(occupancy_csv), "report": "report.html"},
        "versions": {"python": platform.python_version(), "numpy": np.__version__, "pandas": pd.__version__,
                     "scikit-learn": sklearn.__version__, "hmmlearn": rg.hmmlearn.__version__},
        "pipFreeze": pip_freeze(),
    }
    (out / "description.json").write_text(json.dumps(description, ensure_ascii=False, indent=2), encoding="utf-8")
    write_report(out / "report.html", name, description, result, decision, regimes_sentence)
    log("\n".join(decision))
    log(regimes_sentence)
    log("Diagnostics ajoutés après les résultats :\n" + "\n".join(all_sentences(diag_sentences)))
    occ = description["diagnosticsAddedAfterResults"]["hmmOccupancy"]
    log(f"États présents moins de {ml.pct(MIN_STATE_SHARE, 0)} des jours d'apprentissage : "
        + ("aucun" if not occ["flaggedTrain"] else "\n  " + "\n  ".join(occ["flaggedTrain"])))
    log(f"Sorties écrites dans {out}")
    return description, result


# ===================== rapport =====================

def esc(text):
    return html_lib.escape(str(text))


def delta_figure(result):
    labels = {c["id"]: c["label"] for c in result["configs"]}
    labels.update({ALL_ACCEPT: "Tout accepter", STRATEGY_ONLY: "Stratégie seule"})
    features = {c["id"]: c["features"] for c in result["configs"]}
    s = result["summaries"]
    fig, ax = plt.subplots(figsize=(9.5, 0.42 * len(s) + 1.2))
    ypos = np.arange(len(s))[::-1]
    means = np.array([x["meanDelta"] for x in s]) * 100
    colors = ["#888888" if not x["candidate"] else ("#1f77b4" if features[x["config"]] == "v1" else "#ff7f0e")
              for x in s]
    ax.hlines(ypos, [x["ciLow"] * 100 for x in s], [x["ciHigh"] * 100 for x in s], color="#999999")
    ax.scatter(means, ypos, color=colors, zorder=3)
    ax.axvline(0, color="black", linewidth=0.8)
    ax.set_yticks(ypos)
    ax.set_yticklabels([labels[x["config"]] for x in s], fontsize=8)
    ax.set_xlabel("Écart moyen avec « tout accepter » (points de %, par trade) et intervalle à 95 %")
    ax.set_title(f"Écart moyen sur les {len(result['folds'])} plis (bleu : v1, orange : v2, gris : références)")
    return ml.figure_to_base64(fig)


def occupancy_cell(o, period):
    """Parts des trois cases (haussier calme · baissier ou neutre · agite) ; une part sous 2 % en rouge."""
    if o is None:
        return "<td>pas de régime</td>"
    x = o[period]
    if x["days"] == 0:
        return "<td>—</td>"
    parts = []
    for k, share in enumerate(x["shares"]):
        text = f"{share * 100:.1f}".replace(".", ",") + ("b" if o["labels"][k] == "BAISSIER" else "")
        parts.append(f'<b style="color:#b00020">{text}</b>' if share < MIN_STATE_SHARE else text)
    return f"<td>{' · '.join(parts)}</td>"


def diagnostics_html(diag, result, labels, n_folds):
    """Section du rapport : diagnostics ajoutes apres les resultats (affichage seulement)."""
    pct, num = ml.pct, ml.num
    sentences = diag["sentences"]
    t = result["foldsTable"]

    def fold_deltas(config):
        return t[t.config == config].sort_values("fold").delta.to_numpy()

    html = (f'<h2>Diagnostics ajoutés après les résultats</h2><div class="verdict"><p>{esc(diag["note"])}</p></div>'
            "<h3>1. Configuration retenue contre « stratégie seule »</h3>"
            + "".join(f"<p>{esc(s)}</p>" for s in sentences["retainedMinusStrategyOnly"]))
    if diag["retainedMinusStrategyOnly"] is not None:
        r, s = fold_deltas(diag["retained"]), fold_deltas(STRATEGY_ONLY)
        html += ("<table><tr><th>Pli</th><th>Écart de la retenue</th><th>Écart de « stratégie seule »</th>"
                 "<th>Différence</th></tr>" + "".join(
                     f"<tr><td>{k + 1}</td><td>{pts(a)}</td><td>{pts(b)}</td><td>{pts(a - b)}</td></tr>"
                     for k, (a, b) in enumerate(zip(r, s))) + "</table>")
    o = diag["retainedOtherFeatures"]
    html += ("<h3>2. Le modèle retenu avec l'autre version des variables</h3>"
             + "".join(f"<p>{esc(s)}</p>" for s in sentences["retainedOtherFeatures"]))
    if o is not None:
        retained_features = "v2" if o["features"] == "v1" else "v1"
        html += (f"<table><tr><th>Pli</th><th>Écart en {o['features']}</th><th>Écart en {retained_features} "
                 "(retenue)</th><th>Différence (retenue − autre)</th></tr>" + "".join(
                     f"<tr><td>{k + 1}</td><td>{pts(a)}</td><td>{pts(b)}</td><td>{pts(b - a)}</td></tr>"
                     for k, (a, b) in enumerate(zip(o["byFold"], o["retainedByFold"]))) + "</table>")
    shares = diag["acceptedShares"]
    head = "".join(f"<th>Pli {k + 1}</th>" for k in range(n_folds))
    rows = ""
    for x in shares["byConfig"]:
        style = ' style="background:#fff7e6"' if x["config"] == diag["retained"] else ""
        rows += (f"<tr{style}><td>{esc(labels[x['config']])}</td><td>{pct(x['meanSelection'])}</td>"
                 f"<td>{pct(x['meanValidation'])}</td>" + "".join(f"<td>{pts(g, 1)}</td>" for g in x["gapsByFold"])
                 + f"<td>{share_pts(x['meanAbsGap'])}</td><td>{share_pts(x['maxAbsGap'])} (pli {x['foldOfMax']})</td></tr>")
    largest = " ; ".join(f"pli {x['fold']} : {pts(x['gap'], 1)} ({esc(labels[x['config']])})"
                         for x in shares["largestGapByFold"])
    html += ("<h3>3. Parts acceptées : fenêtre de choix et validation</h3>"
             + "".join(f"<p>{esc(s)}</p>" for s in sentences["acceptedShares"])
             + f"<p class=note>{esc(shares['definition'])}. L'écart mélange deux effets, non séparés ici : le seuil "
               "vient du modèle Y-2 et sert au modèle Y, et la période change ([Y-2, Y) puis [Y, Y+2)). « Tout "
               "accepter » n'a pas de seuil (100 % des deux côtés).</p>"
             + "<table><tr><th>Configuration</th><th>Moyenne fenêtre de choix</th><th>Moyenne validation</th>"
             + head + f"<th>Écart absolu moyen</th><th>Plus grand écart absolu</th></tr>{rows}</table>"
             + f"<p class=note>Plus grand écart de chaque pli, toutes configurations : {largest}.</p>")

    occ = diag["hmmOccupancy"]
    phase3 = occ["phase3"]
    frontiers = list(occ["byFrontier"])
    symbols = sorted({s for info in result["hmm"].values() for s in info} | set(phase3.get("instruments", {})))
    phase3_text = (f"Régimes de la phase 3 « {esc(phase3['name'])} » (id 1 en base), lus en lecture seule : empreinte "
                   f"{phase3['sha256'][:16]}… vérifiée ; {phase3['rowsKept']} lignes gardées sur {phase3['rowsRead']} "
                   "(règle 1 : 2021 et après, et BTC/USD, écartés)." if phase3.get("checked") else
                   f"Régimes de la phase 3 non lus ({esc(phase3.get('reason', ''))}).")
    tables = ""
    for period, title in (("train", "Pendant l'apprentissage du HMM"), ("after", "Après l'apprentissage")):
        body = ""
        for symbol in symbols:
            cells = "".join(occupancy_cell(occ["byFrontier"][y].get(symbol), period) for y in frontiers)
            if phase3.get("checked"):
                cells += occupancy_cell(phase3["instruments"].get(symbol), period)
            body += f"<tr><td>{esc(symbol)}</td>{cells}</tr>"
        head = "".join(f"<th>Frontière {y}</th>" for y in frontiers) + ("<th>Phase 3</th>" if phase3.get("checked")
                                                                         else "")
        tables += (f"<h4>{title}</h4><table><tr><th>Instrument</th>{head}</tr>{body}</table>")
    flagged_train = "".join(f"<li>{esc(x)}</li>" for x in occ["flaggedTrain"]) or "<li>aucun</li>"
    flagged_after = "".join(f"<li>{esc(x)}</li>" for x in occ["flaggedAfter"]) or "<li>aucun</li>"
    html += ("<h3>4. Occupation des états des HMM</h3>"
             f"<p class=note>{esc(occ['definition'])}. Périodes — validation glissante : apprentissage = "
             f"{esc(OCCUPANCY_PERIODS['walk-forward']['train'])} ; après = {esc(OCCUPANCY_PERIODS['walk-forward']['after'])}. "
             f"Phase 3 : apprentissage = {esc(OCCUPANCY_PERIODS['phase 3']['train'])} ; après = "
             f"{esc(OCCUPANCY_PERIODS['phase 3']['after'])}. {phase3_text}</p>"
             f"<p><b>États présents moins de {pct(MIN_STATE_SHARE, 0)} des jours d'apprentissage :</b></p>"
             f"<ul>{flagged_train}</ul>"
             f"<p><b>États présents moins de {pct(MIN_STATE_SHARE, 0)} des jours après l'apprentissage</b> (une "
             "période calme peut n'avoir aucun jour agité : ce n'est pas un défaut du HMM) :</p>"
             f"<ul>{flagged_after}</ul>"
             "<p class=note>Cases dans l'ordre haussier calme · baissier ou neutre (« b » = baissier) · agité, en % des "
             "jours ; en rouge, une part inférieure à 2 %. Détail complet dans hmm_occupancy.csv.</p>" + tables)
    return html


def write_report(path, name, d, result, decision, regimes_sentence):
    labels = {c["id"]: c["label"] for c in result["configs"]}
    labels.update({ALL_ACCEPT: "Tout accepter (référence)", STRATEGY_ONLY: "Stratégie seule (référence)"})
    pct, num = ml.pct, ml.num
    retained = result["retained"]
    n_folds = len(result["folds"])

    folds_html = "".join(
        f"<tr><td>{f['fold']}</td><td>{f['validation'][0]} → {f['validation'][1]}</td><td>{f['selectionWindow'][0]} → "
        f"{f['selectionWindow'][1]}</td><td>{f['trainRows']}</td><td>{f['selectionRows']}</td>"
        f"<td>{f['validationRows']}</td><td>{f['months']}</td></tr>" for f in d["folds"])
    config_rows = ""
    for s in config_records(result):
        style = ' style="background:#fff7e6"' if s["config"] == retained else ""
        config_rows += (f"<tr{style}><td>{esc(labels[s['config']])}</td><td>{pts(s['meanDelta'])}</td>"
                        f"<td>{pts(s['stdDelta'])}</td><td>{s['foldsWon']} / {n_folds}</td>"
                        f"<td>[{pts(s['ciLow'])} ; {pts(s['ciHigh'])}]</td><td>{num(s['meanAuc'])}</td>"
                        f"<td>{num(s['meanBrier'], 4)}</td><td>{pct(s['meanSelectionAcceptedShare'])}</td>"
                        f"<td>{pct(s['meanValidationAcceptedShare'])}</td>"
                        f"<td>{'oui' if s['eligible'] else ('—' if not s['candidate'] else 'non')}</td></tr>")
    pair_rows = "".join(
        f"<tr><td>{esc(p['pair'])}</td><td>{pts(p['meanDeltaDiff'])}</td><td>{p['foldsV2Better']} / "
        f"{n_folds}</td><td>[{pts(p['ciLow'])} ; {pts(p['ciHigh'])}]</td>"
        f"<td>{num(p['meanAucDiff'], 4)}</td><td>{'oui' if p['v2Better'] else 'non'}</td></tr>"
        for p in result["pairs"])
    detail = ""
    t = result["foldsTable"]
    for n in t.config.unique():
        part = t[t.config == n]
        lines = "".join(
            f"<tr><td>{r.fold}</td><td>{r.validationFrom[:4]}-{r.validationTo[:4]}</td>"
            f"<td>{'aucun' if r.threshold is None or pd.isna(r.threshold) else num(r.threshold, 4)}</td>"
            f"<td>{pct(r.selectionAcceptedShare)}</td><td>{pct(r.validationAcceptedShare)}</td>"
            f"<td>{r.validationAccepted} / {r.validationRows}</td><td>{num(r.auc)}</td><td>{num(r.brier, 4)}</td>"
            f"<td>{pct(r.meanReturnAccepted, 2)}</td><td>{pct(r.meanReturnAll, 2)}</td><td>{pts(r.delta)}</td></tr>"
            for r in part.itertuples())
        detail += (f"<h3>{esc(labels[n])}</h3><table><tr><th>Pli</th><th>Validation</th><th>Seuil</th>"
                   "<th>Part acceptée (fenêtre de choix)</th><th>Part acceptée (validation)</th><th>Acceptés</th>"
                   "<th>AUC</th><th>Brier</th><th>Rendement moyen des acceptés</th><th>Rendement moyen de tous</th>"
                   f"<th>Écart</th></tr>{lines}</table>")
    missing = "".join(f"<li>Frontière {y} : {', '.join(v) if v else 'aucun'}</li>"
                      for y, v in result["missingRegimes"].items())
    hmm_rows = ""
    for y, info in result["hmm"].items():
        for symbol, v in info.items():
            if v["trained"]:
                hmm_rows += (f"<tr><td>{y}</td><td>{esc(symbol)}</td><td>{v['trainFrom']} → {v['trainTo']}</td>"
                             f"<td>{v['trainSessions']}</td><td>{v['bestSeed']}</td>"
                             + "".join(f"<td>{rg.LABELS_FR[s['label']]} : vol. {pct(s['meanVolatility'], 2)}</td>"
                                       for s in v["states"]) + "</tr>")
            else:
                hmm_rows += (f"<tr><td>{y}</td><td>{esc(symbol)}</td><td colspan=6>pas de régime : "
                             f"{v['trainSessions']} séances d'apprentissage (minimum {MIN_HMM_SESSIONS})</td></tr>")
    cross = d["crossCheck2018"]
    cross_text = ("non fait (" + esc(cross.get("reason", "")) + ")" if not cross["checked"] else
                  f"back {cross['backTrain']} exemples, script {cross['scriptTrain']} — "
                  f"{'identiques' if cross['identical'] else 'DIFFÉRENTS'}")
    wc = d["weights"]["formulaCheck"]
    css = ("body{font-family:Segoe UI,Arial,sans-serif;max-width:1180px;margin:24px auto;padding:0 16px;color:#222}"
           "h1{font-size:24px}h2{font-size:19px;margin-top:30px;border-bottom:1px solid #ddd;padding-bottom:4px}"
           "table{border-collapse:collapse;margin:8px 0 16px;font-size:12px}td,th{border:1px solid #ccc;"
           "padding:3px 7px;text-align:right}td:first-child,th:first-child{text-align:left}th{background:#f3f4f6}"
           ".note{color:#555;font-size:13px}.verdict{background:#fff7e6;border:1px solid #f0c36d;padding:10px 14px}"
           "img{max-width:100%}")
    page = f"""<!doctype html><html lang="fr"><head><meta charset="utf-8"><title>Validation glissante {esc(name)}</title>
<style>{css}</style></head><body>
<h1>Validation glissante du meta-labeling — {esc(name)} (phase 4, hors ligne)</h1>
<p class="note">Généré le {d['generatedAt']} · instantané « {esc(d['inputs']['snapshot']['name'])} »
({d['inputs']['snapshot']['sha256'][:16]}…) · jeu complet {d['inputs']['dataset']['sha256'][:16]}… · prix
{d['inputs']['prices']['sha256'][:16]}… (empreintes vérifiées) · scikit-learn {sklearn.__version__}.</p>
<p><b>Règle principale :</b> la période 2021 et après n'est pas utilisée, ni pour choisir ni pour afficher. Seuls les
trades fermés avant le 2021-01-01, hors BTC/USD, entrent dans le calcul ({d['ruleOne']['rowsKept']} sur
{d['ruleOne']['rowsRead']} lignes lues) ; les prix sont coupés au 2020-12-31. Le test propre viendra à la phase 5.</p>
<div class="verdict"><p><b>Règle de choix, écrite avant le calcul.</b> {esc(SELECTION_RULE)}</p>
<p><b>Décision.</b> {'<br>'.join(esc(x) for x in decision)}</p>
<p><b>Régimes, règle écrite avant le calcul.</b> {esc(REGIME_RULE)}<br><b>Résultat.</b> {esc(regimes_sentence)}</p></div>
<h2>Plis</h2>
<p class="note">Bloc d'un trade = année de sa date d'entrée. Entraînement du pli = trades entrés et sortis avant le début
de la validation (purge exacte), sans ceux entrés pendant les {MARGIN_SESSIONS} dernières séances de l'instrument avant
cette date (marge). Le seuil est choisi avec le modèle du pli précédent (appris sans les 2 dernières années) sur la
fenêtre de choix, puis appliqué au modèle du pli (appris sur tout l'entraînement) : le bloc de validation n'est jamais
lu pour fixer le seuil. Contrôle croisé à la frontière 2018-01-01 (purge et marge du back) : {cross_text}.</p>
<table><tr><th>Pli</th><th>Validation</th><th>Fenêtre de choix du seuil</th><th>Entraînement</th>
<th>Fenêtre de choix</th><th>Validation (trades)</th><th>Mois</th></tr>{folds_html}</table>
<h2>Résultats par configuration (moyenne sur les {n_folds} plis)</h2>
<p class="note">{esc(DELTA_DEFINITION)}. Mesures non pondérées (les poids servent seulement à l'apprentissage).
Intervalle : bootstrap par mois, {esc(d['rules']['bootstrap'])}. {esc(ALL_ACCEPT_DEFINITION)} {esc(STRATEGY_ONLY_DEFINITION)}</p>
<img src="data:image/png;base64,{delta_figure(result)}">
<table><tr><th>Configuration</th><th>Écart moyen</th><th>Écart-type</th><th>Plis gagnés</th><th>IC 95 %</th>
<th>AUC moyenne</th><th>Brier moyen</th><th>Part acceptée (choix)</th><th>Part acceptée (validation)</th>
<th>Éligible</th></tr>{config_rows}</table>
<h2>Les régimes apportent-ils quelque chose ? (v2 − v1, à modèle et réglage égaux)</h2>
<table><tr><th>Couple</th><th>Différence d'écart moyen</th><th>Plis où v2 fait mieux</th><th>IC 95 % apparié</th>
<th>Différence d'AUC moyenne</th><th>v2 apporte quelque chose</th></tr>{pair_rows}</table>
<p>{esc(regimes_sentence)}</p>
<h2>Régimes : HMM réappris à chaque frontière</h2>
<p class="note">{esc(d['hmm']['procedure'])}. Moins de {MIN_HMM_SESSIONS} séances d'apprentissage : pas de régime, les
quatre variables v2 sont vides pour cet instrument. Régression logistique : {esc(MISSING_VALUES['logisticRegression'])}.
Forêt aléatoire : {esc(MISSING_VALUES['randomForest'])}. HistGradientBoosting : {esc(MISSING_VALUES['histGradientBoosting'])}.
Un signal avant la 21e séance de l'instrument n'a pas de régime non plus.</p>
<p>Instruments sans régime, par frontière :</p><ul>{missing}</ul>
<table><tr><th>Frontière</th><th>Instrument</th><th>Apprentissage</th><th>Séances</th><th>Graine</th>
<th>Case 1</th><th>Case 2</th><th>Case 3</th></tr>{hmm_rows}</table>
<h2>Poids d'unicité</h2>
<p class="note">{esc(d['weights']['definition'])}. Contrôle de la formule sur toutes les lignes gardées par la règle 1 :
{wc['identical']} poids identiques au back sur {wc['rows']} (écart maximal {wc['maxAbsDifference']:.3g}) ; les autres
chevauchent un trade fermé après 2020, que le back compte et que la règle 1 retire.</p>
{diagnostics_html(d['diagnosticsAddedAfterResults'], result, labels, n_folds)}
<h2>Détail par pli</h2>{detail}
<h2>Limites</h2>
<ul class="note">
<li>Pour les lignes d'entraînement, le HMM du pli connaît déjà la suite (il est appris sur toute la période
d'entraînement, filtre avant compris) : leurs variables de régime sont plus nettes qu'en validation, où le filtre réagit
avec retard. Cela désavantage plutôt v2 ; aucune information de la validation n'entre dans l'apprentissage.</li>
<li>Score de la configuration retenue optimiste : meilleure de {sum(1 for s in result['summaries'] if s['candidate'])}
configurations choisie sur ces mêmes plis. Le juge reste le test de la phase 5.</li>
<li>Bootstrap à modèles et seuils figés : il mesure la variabilité due aux mois de validation, pas celle de
l'apprentissage. Mois de plusieurs instruments tirés ensemble (corrélation entre actifs conservée dans un mois).</li>
<li>13 actifs américains choisis aujourd'hui (biais du survivant) ; paramètres par défaut des stratégies ; frais de
0,1 % par ordre, sans glissement.</li>
<li>Modèle hors ligne, non branché à l'application.</li></ul>
</body></html>"""
    path.write_text(page, encoding="utf-8")


# ===================== programme principal =====================

def console_safe(stream=None):
    """
    La console Windows (cp1252) n'a pas certains signes des textes (−, ≥) : ils sont remplaces par « ? » a
    l'affichage seulement, au lieu d'arreter le programme. Les fichiers restent en UTF-8, inchanges.
    """
    stream = sys.stdout if stream is None else stream
    if hasattr(stream, "reconfigure"):
        stream.reconfigure(errors="replace")


def main():
    parser = argparse.ArgumentParser(description="Validation glissante du meta-labeling (module 3, phase 4).")
    parser.add_argument("--data-dir", default=str(Path.home() / "marketsim-research"))
    parser.add_argument("--name", default="pilote-v1")
    parser.add_argument("--out", default=None, help="dossier de sortie (par défaut <data-dir>/walkforward-<name>)")
    args = parser.parse_args()
    console_safe()
    evaluate(Path(args.data_dir), args.name, args.out)


if __name__ == "__main__":
    main()
