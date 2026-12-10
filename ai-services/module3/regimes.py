"""
Module 3 - regimes de VOLATILITE, HORS LIGNE : un HMM gaussien a 3 etats par instrument.

Les trois etats se distinguent surtout par leur volatilite moyenne ; leurs rendements moyens sont faibles et, pour
certains instruments, ne correspondent pas a leur nom (« haussier calme » de DBC : rendement moyen negatif). Les noms
sont des etiquettes de la regle ci-dessous, pas une prevision de hausse ou de baisse.

Variables, sur la cloture AJUSTEE de l'instantane exporte par le back (research-prices-<nom>.csv) :
  - rendement logarithmique du jour : ln(C_t / C_{t-1}) ;
  - volatilite sur 20 jours : ecart-type (n - 1) des 20 derniers rendements logarithmiques, jour compris.
Les 20 premieres seances (volatilite non calculable) sont ecartees.
Calcul sur un seul coeur, fixe dans ce script : variables OPENBLAS / OMP / MKL a 1 AVANT l'import de numpy, et
threadpool_limits(1) autour du calcul (au cas ou numpy serait deja importe, par exemple par pytest). En parallele,
OpenBLAS change l'ordre des additions et les derniers chiffres : deux lancements donnent exactement les memes fichiers.

Apprentissage sur la periode d'entrainement seule (jusqu'au 2017-12-31) ; BTC/USD, qui n'a pas de donnees avant
2019, apprend sur 2019-2020. Variables mises a l'echelle avec la moyenne et l'ecart-type de l'entrainement.
Dix initialisations (graines 0 a 9) : on garde la meilleure vraisemblance sur l'entrainement.

Regimes calcules par un FILTRE AVANT code ici : la probabilite d'un regime a une date n'utilise que cette date et
les jours precedents. Jamais Viterbi ni les probabilites lissees de la bibliotheque, qui regardent le futur.

Nommage deterministe, d'apres les moyennes de chaque etat (unites d'origine) :
  1. l'etat a la plus forte volatilite = « agite » ;
  2. des deux autres, celui au meilleur rendement moyen = « haussier calme » ;
  3. le dernier = « baissier » si son rendement moyen est negatif, sinon « neutre ».

Lancement :
  python regimes.py fit    --data-dir C:/Users/Acer/marketsim-research --name pilote-v1
  python regimes.py report --data-dir C:/Users/Acer/marketsim-research --name pilote-v1
"""
import argparse
import base64
import datetime
import hashlib
import io
import json
import logging
import os
import platform
import sys
from pathlib import Path

# Un seul coeur pour l'algebre lineaire, AVANT tout import qui charge numpy (hmmlearn, matplotlib, pandas...) :
# impose ici, et non laisse a une variable d'environnement a regler a la main.
for _variable in ("OPENBLAS_NUM_THREADS", "OMP_NUM_THREADS", "MKL_NUM_THREADS"):
    os.environ[_variable] = "1"

import hmmlearn  # noqa: E402
import matplotlib  # noqa: E402

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
from hmmlearn.hmm import GaussianHMM  # noqa: E402
from scipy.special import logsumexp  # noqa: E402
from scipy.stats import multivariate_normal  # noqa: E402
from threadpoolctl import threadpool_limits  # noqa: E402

logging.getLogger("hmmlearn").setLevel(logging.ERROR)   # avertissements de convergence : la vraisemblance tranche

N_STATES = 3
SEEDS = list(range(10))
N_ITER = 200
TOL = 1e-4
VOL_WINDOW = 20
TRAIN_END = pd.Timestamp("2017-12-31")
SPECIAL_TRAINING = {"BTC/USD": (pd.Timestamp("2019-01-01"), pd.Timestamp("2020-12-31"))}
# ordre fixe des colonnes : une « case » par type de regime
SLOTS = ["HAUSSIER_CALME", "BAISSIER_NEUTRE", "AGITE"]
COLUMNS = ["p_haussier_calme", "p_baissier_neutre", "p_agite"]
LABELS_FR = {"HAUSSIER_CALME": "haussier calme", "BAISSIER": "baissier", "NEUTRE": "neutre", "AGITE": "agité"}
COLORS = {"HAUSSIER_CALME": "#2a9d8f", "BAISSIER": "#e76f51", "NEUTRE": "#8d99ae", "AGITE": "#9b2226"}


# ===================== donnees =====================

def sha256_lines(text):
    """Empreinte comme le back : lignes jointes par "\n" (independante des fins de ligne Windows)."""
    return hashlib.sha256(("\n".join(text.splitlines()) + "\n").encode("utf-8")).hexdigest()


def load_prices(data_dir: Path, name: str):
    desc = json.loads((data_dir / f"research-prices-{name}.json").read_text(encoding="utf-8"))
    raw = (data_dir / desc["csvFile"]).read_bytes().decode("utf-8")
    digest = sha256_lines(raw)
    if digest != desc["sha256"]:
        sys.exit(f"Empreinte des prix différente : annoncée {desc['sha256']}, calculée {digest}.")
    prices = pd.read_csv(io.StringIO(raw), parse_dates=["date"])
    if len(prices) != desc["rows"]:
        sys.exit(f"{len(prices)} lignes de prix lues, {desc['rows']} annoncées.")
    return prices, desc, digest


def features(close):
    """Rendement logarithmique du jour et volatilite sur 20 jours, NaN quand non calculables."""
    close = np.asarray(close, dtype=float)
    log_ret = np.full(len(close), np.nan)
    log_ret[1:] = np.log(close[1:] / close[:-1])
    vol = np.full(len(close), np.nan)
    for t in range(VOL_WINDOW, len(close)):
        vol[t] = np.std(log_ret[t - VOL_WINDOW + 1:t + 1], ddof=1)
    return log_ret, vol


def training_window(symbol):
    return SPECIAL_TRAINING.get(symbol, (pd.Timestamp.min, TRAIN_END))


# ===================== HMM =====================

def fit_best(x_train, seeds=SEEDS):
    """Une initialisation par graine ; garde la meilleure vraisemblance sur l'entrainement (a egalite, la plus
    petite graine)."""
    best, tried = None, []
    for seed in seeds:
        model = GaussianHMM(n_components=N_STATES, covariance_type="full", n_iter=N_ITER, tol=TOL,
                            random_state=seed)
        try:
            model.fit(x_train)
            ll = float(model.score(x_train))
        except (ValueError, np.linalg.LinAlgError) as e:
            tried.append({"seed": seed, "logLikelihood": None, "converged": False, "error": str(e)[:120]})
            continue
        tried.append({"seed": seed, "logLikelihood": ll, "converged": bool(model.monitor_.converged)})
        if best is None or ll > best[1]:
            best = (model, ll, seed)
    if best is None:
        raise RuntimeError("Aucune initialisation n'a abouti.")
    return best[0], best[1], best[2], tried


def log_emissions(model, x):
    """Log-densite gaussienne de chaque observation pour chaque etat (T x K)."""
    return np.column_stack([multivariate_normal.logpdf(x, mean=model.means_[k], cov=model.covars_[k],
                                                       allow_singular=True) for k in range(model.n_components)])


def forward_filter(model, x):
    """
    Filtre avant, en logarithmes : alpha_0 = pi x b(x_0) ; alpha_t = (alpha_{t-1} . A) x b(x_t), normalise a chaque
    date. La ligne t ne depend que des observations 0..t : aucune information future.
    """
    log_b = log_emissions(model, x)
    with np.errstate(divide="ignore"):          # probabilite nulle -> log = -inf, que logsumexp traite (exp = 0)
        log_a = np.log(model.transmat_)
        log_pi = np.log(model.startprob_)
    out = np.empty_like(log_b)
    alpha = log_pi + log_b[0]
    out[0] = alpha - logsumexp(alpha)
    for t in range(1, len(x)):
        alpha = logsumexp(out[t - 1][:, None] + log_a, axis=0) + log_b[t]
        out[t] = alpha - logsumexp(alpha)
    return np.exp(out)


def name_states(mean_return, mean_vol):
    """
    Regle de nommage (moyennes de chaque etat, unites d'origine) -> (case de chaque etat, nom de chaque etat).
    Case 0 = haussier calme, 1 = baissier ou neutre, 2 = agite.
    """
    k = len(mean_vol)
    agite = int(np.argmax(mean_vol))                                     # a egalite, le plus petit indice
    others = sorted((i for i in range(k) if i != agite), key=lambda i: (-mean_return[i], i))
    slot = {agite: 2, others[0]: 0, others[1]: 1}
    label = {agite: "AGITE", others[0]: "HAUSSIER_CALME",
             others[1]: "BAISSIER" if mean_return[others[1]] < 0 else "NEUTRE"}
    return [slot[i] for i in range(k)], [label[i] for i in range(k)]


def regimes_for(symbol, dates, close, seeds=SEEDS, window=None):
    """
    Tout le calcul d'un instrument : variables, apprentissage, filtre avant, nommage. Sur un seul coeur : en
    parallele, OpenBLAS change l'ordre des additions et les derniers chiffres (vu : 3e-13 sur une probabilite).
    window : (debut, fin) inclus de l'apprentissage ; par defaut celui de la phase 3 (training_window). La validation
    glissante (walk_forward.py) passe la fenetre de chaque pli.
    C'est l'apprentissage (fit_regime_model) puis l'application (apply_regime_model) sur la meme serie : memes calculs,
    dans le meme ordre, qu'avant leur separation (phase 5).
    """
    with threadpool_limits(limits=1):
        return _regimes_for(symbol, dates, close, seeds, window)


def _regimes_for(symbol, dates, close, seeds, window=None):
    fitted = _fit_regime_model(symbol, dates, close, seeds, window)
    d, p, regime = _apply_regime_model(fitted, dates, close)
    start, end = fitted["window"]
    train = (d >= start) & (d <= end)
    train_most = p.argmax(axis=1)[train]
    model, order = fitted["model"], fitted["order"]
    states = []
    for s, state in enumerate(fitted["states"]):
        states.append({"slot": state["slot"], "label": state["label"], "labelFr": state["labelFr"],
                       "meanReturn": state["meanReturn"], "meanVolatility": state["meanVolatility"],
                       "trainShare": float(np.mean(train_most == s)),
                       "persistence": state["persistence"]})
    info = {"trainFrom": fitted["trainFrom"], "trainTo": fitted["trainTo"], "trainRows": fitted["trainRows"],
            "rows": int(len(d)), "seeds": fitted["seeds"], "bestSeed": fitted["bestSeed"],
            "bestLogLikelihood": fitted["bestLogLikelihood"],
            "scaler": {"mean": fitted["mean"].tolist(), "std": fitted["std"].tolist()},
            "states": states,
            "transition": model.transmat_[np.ix_(order, order)].tolist(),
            "startProbabilities": model.startprob_[order].tolist()}
    return d, p, regime, info


def fit_regime_model(symbol, dates, close, seeds=SEEDS, window=None):
    """
    APPRENTISSAGE seul (phase 5) : variables, mise a l'echelle et HMM appris sur la fenetre, nommage des etats.
    Renvoie tout ce qu'il faut pour appliquer le modele plus tard (apply_regime_model) a une serie plus longue,
    sans rien reapprendre : HMM, moyenne et ecart-type de l'entrainement, ordre des cases, noms.
    """
    with threadpool_limits(limits=1):
        return _fit_regime_model(symbol, dates, close, seeds, window)


def _fit_regime_model(symbol, dates, close, seeds, window=None):
    log_ret, vol = features(close)
    valid = ~np.isnan(vol)
    d = pd.DatetimeIndex(dates)[valid]
    x = np.column_stack([log_ret[valid], vol[valid]])
    start, end = training_window(symbol) if window is None else window
    train = (d >= start) & (d <= end)
    mean, std = x[train].mean(axis=0), x[train].std(axis=0, ddof=0)
    xs = (x - mean) / std
    model, ll, seed, tried = fit_best(xs[train], seeds)

    means = model.means_ * std + mean                                    # unites d'origine
    slots, labels = name_states(means[:, 0], means[:, 1])
    order = np.argsort(slots)                                            # etats ranges par case
    states = [{"slot": SLOTS[s], "label": labels[i], "labelFr": LABELS_FR[labels[i]],
               "meanReturn": float(means[i, 0]), "meanVolatility": float(means[i, 1]),
               "persistence": float(model.transmat_[i, i])} for s, i in enumerate(order)]
    return {"symbol": symbol, "model": model, "mean": mean, "std": std, "order": order, "labels": labels,
            "window": (start, end), "trainFrom": str(d[train][0].date()), "trainTo": str(d[train][-1].date()),
            "trainRows": int(train.sum()), "seeds": tried, "bestSeed": seed, "bestLogLikelihood": ll,
            "states": states}


def apply_regime_model(fitted, dates, close):
    """
    APPLICATION seule (phase 5) : variables de la serie, mise a l'echelle de l'ENTRAINEMENT, filtre avant, etats
    ranges par case. Aucun apprentissage. Renvoie (dates, probabilites par case, regime le plus probable).
    """
    with threadpool_limits(limits=1):
        return _apply_regime_model(fitted, dates, close)


def _apply_regime_model(fitted, dates, close):
    log_ret, vol = features(close)
    valid = ~np.isnan(vol)
    d = pd.DatetimeIndex(dates)[valid]
    x = np.column_stack([log_ret[valid], vol[valid]])
    xs = (x - fitted["mean"]) / fitted["std"]
    probs = forward_filter(fitted["model"], xs)
    order, labels = fitted["order"], fitted["labels"]
    p = probs[:, order]
    names = [labels[i] for i in order]
    most = p.argmax(axis=1)
    return d, p, [names[k] for k in most]


# ===================== fit =====================

def fit(data_dir: Path, name: str, seeds=SEEDS):
    prices, pdesc, pdigest = load_prices(data_dir, name)
    lines = ["symbol,date," + ",".join(COLUMNS) + ",regime"]
    instruments = {}
    for symbol in sorted(prices.symbol.unique()):
        part = prices[prices.symbol == symbol].sort_values("date")
        d, p, regime, info = regimes_for(symbol, part.date.to_numpy(), part.adj_close.to_numpy(), seeds)
        instruments[symbol] = info
        for t in range(len(d)):
            lines.append(",".join([symbol, str(d[t].date())] + [repr(float(v)) for v in p[t]] + [regime[t]]))
        print(f"{symbol}: graine {info['bestSeed']}, vraisemblance {info['bestLogLikelihood']:.1f}, états "
              + ", ".join(f"{s['labelFr']} {s['meanReturn'] * 100:+.3f} %/j vol {s['meanVolatility'] * 100:.2f} %"
                          for s in info["states"]))
    text = "\n".join(lines) + "\n"
    csv_file = f"research-regimes-{name}.csv"
    (data_dir / csv_file).write_text(text, encoding="utf-8", newline="")
    description = {
        "name": f"regimes-{name}", "snapshotId": pdesc["snapshotId"], "snapshotName": pdesc["snapshotName"],
        "snapshotSha256": pdesc["snapshotSha256"], "pricesFile": pdesc["csvFile"], "pricesSha256": pdigest,
        "csvFile": csv_file, "sha256": hashlib.sha256(text.encode("utf-8")).hexdigest(), "rows": len(lines) - 1,
        "columns": COLUMNS, "regimeCodes": ["HAUSSIER_CALME", "BAISSIER", "NEUTRE", "AGITE"],
        "features": {"logReturn": "ln(clôture ajustée du jour / clôture ajustée de la veille)",
                     "volatility20": "écart-type (n - 1) des 20 derniers rendements logarithmiques, jour compris"},
        "model": {"type": "GaussianHMM", "states": N_STATES, "covariance": "full", "nIter": N_ITER, "tol": TOL,
                  "seeds": list(seeds), "selection": "meilleure vraisemblance sur l'entraînement",
                  "scaling": "moyenne et écart-type de l'entraînement",
                  "blasThreads": 1},
        "training": {"default": f"jusqu'au {TRAIN_END.date()}",
                     "BTC/USD": "du 2019-01-01 au 2020-12-31 : aucune donnée avant 2019 dans l'instantané"},
        "filter": "filtre avant codé dans regimes.py : la probabilité d'une date n'utilise que cette date et les "
                  "jours précédents (ni Viterbi, ni probabilités lissées)",
        "namingRule": "agité = plus forte volatilité moyenne ; des deux autres, haussier calme = meilleur rendement "
                      "moyen ; le dernier = baissier si son rendement moyen est négatif, sinon neutre",
        "regimeKind": "régimes de volatilité : les états se distinguent surtout par leur volatilité moyenne ; les noms "
                      "viennent de la règle de nommage, ce ne sont pas des prévisions de hausse ou de baisse",
        "instruments": instruments,
        "versions": {"python": platform.python_version(), "hmmlearn": hmmlearn.__version__,
                     "numpy": np.__version__, "pandas": pd.__version__},
        "generatedAt": datetime.datetime.now().replace(microsecond=0).isoformat(),
    }
    (data_dir / f"research-regimes-{name}.json").write_text(json.dumps(description, ensure_ascii=False, indent=2),
                                                            encoding="utf-8")
    print(f"{len(lines) - 1} lignes, empreinte {description['sha256'][:16]}… -> {data_dir / csv_file}")
    return description


# ===================== rapport =====================

def pct(x, digits=1):
    return "—" if x is None or (isinstance(x, float) and np.isnan(x)) else f"{x * 100:.{digits}f} %".replace(".", ",")


def figure_to_base64(fig):
    buffer = io.BytesIO()
    fig.savefig(buffer, format="png", dpi=110, bbox_inches="tight")
    plt.close(fig)
    return base64.b64encode(buffer.getvalue()).decode("ascii")


def spy_figure(prices, regimes):
    spy = prices[prices.symbol == "SPY"].merge(regimes[regimes.symbol == "SPY"], on=["symbol", "date"])
    fig, ax = plt.subplots(figsize=(11, 4.4))
    ax.plot(spy.date, spy.adj_close, color="#cccccc", linewidth=0.8, zorder=1)
    for code, color in COLORS.items():
        part = spy[spy.regime == code]
        if len(part):
            ax.scatter(part.date, part.adj_close, s=3, color=color, label=LABELS_FR[code], zorder=2)
    ax.set_yscale("log")
    ax.set_title("SPY, clôture ajustée (échelle log) colorée par régime le plus probable (filtre avant)")
    ax.axvline(TRAIN_END, color="black", linestyle=":", linewidth=1)
    ax.text(TRAIN_END, ax.get_ylim()[1], " fin de l'apprentissage", fontsize=8, va="top")
    ax.legend(markerscale=4, fontsize=8, loc="upper left")
    return figure_to_base64(fig)


# Crises de SPY etudiees : premiere seance de la crise, mois affiches, raison du choix du debut
SPY_CRISES = [
    {"name": "Crise financière", "start": "2008-09-15", "months": ("2008-09", "2009-03"),
     "why": "faillite de Lehman Brothers, le 15/09/2008",
     "sample": "dans la période d'apprentissage du HMM de SPY (dans l'échantillon)"},
    {"name": "Covid", "start": "2020-02-20", "months": ("2020-02", "2020-04"),
     "why": "première séance après le record de clôture du 19/02/2020",
     "sample": "dans la validation (2018-2020), hors échantillon du HMM"},
    {"name": "2022", "start": "2022-01-04", "months": ("2022-01", "2022-12"),
     "why": "première séance après le record de clôture du 03/01/2022",
     "sample": "dans le test (à partir de 2021), hors échantillon du HMM"},
]
STRESS = ("AGITE", "BAISSIER")
STABLE_RUN = 5          # bascule durable : au moins 5 seances de suite « agite » ou « baissier »
SEGMENTS_FR = {"TRAIN": "Entraînement (jusqu'en 2017 : période d'apprentissage des HMM)",
               "VALIDATION": "Validation (2018-2020)",
               "TEST": "Test (à partir de 2021)",
               "UNSEEN_ASSET_HMM_TRAINING": "BTC/USD 2019-2020 (période d'apprentissage de son HMM, mis à part)",
               "UNSEEN_ASSET": "BTC/USD à partir de 2021 (actif jamais vu)"}
OUT_OF_SAMPLE = {"VALIDATION", "TEST", "UNSEEN_ASSET"}


def monthly_dominant(regimes, symbol, first_month, last_month):
    """Regime dominant de chaque mois : le plus souvent le plus probable (a egalite, l'ordre de COLORS)."""
    r = regimes[regimes.symbol == symbol]
    out = []
    for month in pd.period_range(first_month, last_month, freq="M"):
        part = r[r.date.dt.to_period("M") == month]
        counts = {code: int((part.regime == code).sum()) for code in COLORS}
        dominant = max(COLORS, key=lambda c: counts[c]) if len(part) else None
        out.append({"month": str(month), "sessions": int(len(part)), "counts": counts, "dominant": dominant})
    return out


def reaction(regimes, prices, symbol, start):
    """
    Delai du filtre avant : nombre de seances entre le debut d'une crise (seance 0) et le premier jour ou le regime
    le plus probable est « agite » ou « baissier » ; avec le regime de la veille et la variation du cours ajuste
    entre la veille du debut et ce jour-la.
    """
    r = regimes[regimes.symbol == symbol].sort_values("date").reset_index(drop=True)
    p = prices[prices.symbol == symbol].set_index("date").adj_close
    out = {"start": None, "dayBefore": None, "lag": None, "date": None, "regime": None, "changeSinceStart": None,
           "stableLag": None, "stableDate": None, "stableChangeSinceStart": None}
    at_or_after = np.flatnonzero(r.date >= pd.Timestamp(start))
    if len(at_or_after) == 0:
        return out                                                       # serie terminee avant la crise
    first = int(at_or_after[0])
    before = r.regime[first - 1] if first > 0 else None
    hits = [i for i in range(first, len(r)) if r.regime[i] in STRESS]
    out.update(start=str(r.date[first].date()), dayBefore=before)
    reference = p[r.date[first - 1]] if first > 0 else p[r.date[first]]
    if hits:
        i = hits[0]
        out.update(lag=i - first, date=str(r.date[i].date()), regime=r.regime[i],
                   changeSinceStart=float(p[r.date[i]] / reference - 1))
    # bascule durable : premier jour d'une serie d'au moins STABLE_RUN seances de stress (deja en cours au debut : 0)
    stress = r.regime.isin(STRESS).to_numpy()
    for i in range(first, len(r) - STABLE_RUN + 1):
        if stress[i:i + STABLE_RUN].all():
            j = i
            while j > first and stress[j - 1]:
                j -= 1
            out.update(stableLag=j - first, stableDate=str(r.date[j].date()),
                       stableChangeSinceStart=float(p[r.date[j]] / reference - 1))
            break
    return out


def crises(regimes, prices, symbol="SPY"):
    return [dict(c, reaction=reaction(regimes, prices, symbol, c["start"]),
                 monthly=monthly_dominant(regimes, symbol, *c["months"])) for c in SPY_CRISES]


def crises_html(result):
    html = ""
    head = "".join(f"<th>{LABELS_FR[c]}</th>" for c in COLORS)
    for c in result:
        x = c["reaction"]
        if x["lag"] is None:
            lag = "le filtre ne passe jamais en « agité » ou « baissier » après ce début"
        else:
            lag = (f"premier jour « {LABELS_FR[x['regime']]} » : {x['date']}, soit <b>{x['lag']} séance(s)</b> après "
                   f"le début ; SPY a alors varié de {pct(x['changeSinceStart'])} depuis la veille du début")
            if x["stableLag"] is not None:
                lag += (f" ; bascule durable (au moins {STABLE_RUN} séances de suite) : {x['stableDate']}, soit "
                        f"<b>{x['stableLag']} séance(s)</b> après le début, SPY à {pct(x['stableChangeSinceStart'])}")
        rows = "".join(
            f"<tr><td>{m['month']}</td><td>{m['sessions']}</td>"
            + "".join(f"<td>{m['counts'][code]}</td>" for code in COLORS)
            + f"<td><b>{LABELS_FR[m['dominant']] if m['dominant'] else '—'}</b></td></tr>" for m in c["monthly"])
        if x["start"] is None:
            html += f"<h3>{c['name']}</h3><p class=note>Hors de la série.</p>"
            continue
        html += (f"<h3>{c['name']} — début le {x['start']} ({c['why']}) — {c['sample']}</h3>"
                 f"<p class=note>Veille du début : {LABELS_FR.get(x['dayBefore'], '—')} ; {lag}.</p>"
                 f"<table><tr><th>Mois</th><th>Séances</th>{head}<th>Dominant</th></tr>{rows}</table>")
    return html


def regime_table(rows):
    """Toutes strategies confondues, par regime."""
    lines = "".join(f"<tr><td>{LABELS_FR.get(x['regime'], x['regime'])}</td><td>{x['trades']}</td>"
                    f"<td>{pct(x['winRate'])}</td><td>{pct(x['meanReturn'], 2)}</td></tr>" for x in rows)
    return ("<table><tr><th>Régime au jour du signal</th><th>Trades</th><th>Gagnants</th><th>Rendement moyen</th>"
            f"</tr>{lines}</table>")


def perf_table(rows, by_strategy):
    """Strategie x regime, avec la reference de la strategie tous regimes confondus."""
    reference = {x["strategy"]: x for x in by_strategy}
    lines = ""
    for x in rows:
        ref = reference.get(x["strategy"], {})
        lines += (f"<tr><td>{x['strategy']}</td><td>{LABELS_FR.get(x['regime'], x['regime'])}</td>"
                  f"<td>{x['trades']}</td><td>{pct(x['winRate'])}</td><td>{pct(x['meanReturn'], 2)}</td>"
                  f"<td>{pct(ref.get('winRate'))}</td><td>{pct(ref.get('meanReturn'), 2)}</td></tr>")
    return ("<table><tr><th>Stratégie</th><th>Régime au jour du signal</th><th>Trades</th><th>Gagnants</th>"
            "<th>Rendement moyen</th><th>Gagnants, tous régimes</th><th>Rendement moyen, tous régimes</th></tr>"
            f"{lines}</table>")


def shares(regimes, desc):
    """Part de chaque regime pendant l'apprentissage du HMM de l'instrument et apres, et persistance."""
    out = {}
    for symbol, info in desc["instruments"].items():
        r = regimes[regimes.symbol == symbol]
        train = r[r.date <= pd.Timestamp(info["trainTo"])]
        after = r[r.date > pd.Timestamp(info["trainTo"])]
        out[symbol] = {"trainFrom": info["trainFrom"], "trainTo": info["trainTo"], "states": [
            {"label": s["label"], "persistence": s["persistence"], "meanVolatility": s["meanVolatility"],
             "meanReturn": s["meanReturn"],
             "train": float(np.mean(train.regime == s["label"])) if len(train) else float("nan"),
             "after": float(np.mean(after.regime == s["label"])) if len(after) else float("nan")}
            for s in info["states"]]}
    return out


def shares_html(result):
    rows = ""
    for symbol, x in result.items():
        cells = "".join(f"<td>{LABELS_FR[s['label']]}<br><small>vol. {pct(s['meanVolatility'], 2)}/j, rend. "
                        f"{pct(s['meanReturn'], 3)}/j</small></td><td>{pct(s['train'])}</td><td>{pct(s['after'])}</td>"
                        f"<td>{pct(s['persistence'])}</td>" for s in x["states"])
        rows += f"<tr><td>{symbol}</td><td>{x['trainFrom']} → {x['trainTo']}</td>{cells}</tr>"
    head = "<th>Instrument</th><th>Apprentissage du HMM</th>" + "".join(
        f"<th>{h}</th><th>part pendant</th><th>part après</th><th>persistance</th>"
        for h in ["Case 1", "Case 2", "Case 3"])
    return f"<table><tr>{head}</tr>{rows}</table>"


def report(data_dir: Path, name: str):
    desc = json.loads((data_dir / f"research-regimes-{name}.json").read_text(encoding="utf-8"))
    raw = (data_dir / desc["csvFile"]).read_bytes().decode("utf-8")
    if sha256_lines(raw) != desc["sha256"]:
        sys.exit("Empreinte des régimes différente de la description.")
    regimes = pd.read_csv(io.StringIO(raw), parse_dates=["date"])
    prices, _, _ = load_prices(data_dir, name)
    perf_path = data_dir / f"research-regime-performance-{name}.json"
    perf = json.loads(perf_path.read_text(encoding="utf-8")) if perf_path.exists() else None
    share_result = shares(regimes, desc)
    crisis_result = crises(regimes, prices) if (regimes.symbol == "SPY").any() else []

    perf_html = "<p>Performance par régime non disponible (fichier research-regime-performance absent).</p>"
    if perf:
        if perf.get("regimeSha256") != desc["sha256"]:
            sys.exit("La performance par régime ne vient pas de ces régimes (empreinte différente).")
        perf_html = (f"<p class=note>{perf['scope']} Jour du signal : {perf['signalDate']}</p>"
                     f"<p class=note><b>Attention :</b> {perf['caution']}</p>"
                     f"<p class=note>{perf['setAsideNote']} ({perf['setAside']} trades)</p>"
                     "<h3>Toutes périodes, hors BTC/USD 2019-2020</h3>" + regime_table(perf["byRegime"])
                     + perf_table(perf["overall"], perf["byStrategy"])
                     + f"<p class=note>{perf['withoutRegime']} trade(s) sans régime (signal avant la 21e séance de "
                       f"l'instrument), sur {perf['trades'] - perf['setAside']}.</p>")
        for block in perf["byBlock"]:
            status = "hors échantillon du HMM" if block["block"] in OUT_OF_SAMPLE else "dans l'apprentissage du HMM"
            perf_html += (f"<h3>{SEGMENTS_FR[block['block']]} — {block['trades']} trades, {status}</h3>"
                          + regime_table(block["byRegime"]) + perf_table(block["rows"], block["byStrategy"]))

    html = f"""<!doctype html><html lang="fr"><head><meta charset="utf-8"><title>Régimes {name}</title>
<style>body{{font-family:Segoe UI,Arial,sans-serif;max-width:1150px;margin:24px auto;padding:0 16px;color:#222}}
table{{border-collapse:collapse;margin:8px 0 16px;font-size:12px}}td,th{{border:1px solid #ccc;padding:3px 7px;
text-align:right}}td:first-child,th:first-child{{text-align:left}}th{{background:#f3f4f6}}.note{{color:#555;font-size:13px}}
img{{max-width:100%}}h2{{font-size:19px;margin-top:28px;border-bottom:1px solid #ddd}}</style></head><body>
<h1>Régimes de volatilité — {name} (HMM à 3 états, hors ligne)</h1>
<p class="note">Instantané « {desc['snapshotName']} » ({desc['snapshotSha256'][:16]}…) · régimes {desc['sha256'][:16]}… ·
hmmlearn {desc['versions']['hmmlearn']} · généré le {desc['generatedAt']}.</p>
<p>Variables : rendement logarithmique du jour et volatilité sur 20 jours (prix ajustés). Un HMM gaussien par instrument,
appris sur l'entraînement (jusqu'au 2017-12-31 ; BTC/USD : 2019-2020). Le régime d'une date est calculé par un
<b>filtre avant</b> : seuls cette date et les jours précédents sont utilisés.</p>
<p><b>Ce sont des régimes de volatilité.</b> Les trois états se distinguent surtout par leur volatilité moyenne ; leurs
rendements moyens sont faibles et ne correspondent pas toujours à leur nom (par exemple, l'état « haussier calme » de DBC
a un rendement moyen négatif, celui de BTC/USD n'est pas le plus calme). Les noms viennent de la règle de nommage
ci-dessous : ce ne sont pas des prévisions de hausse ou de baisse.</p>
<p class="note">Nommage : {desc['namingRule']}.</p>
<h2>SPY coloré par régime</h2><img src="data:image/png;base64,{spy_figure(prices, regimes)}">
<h2>SPY pendant trois crises : régime dominant mois par mois et délai du filtre</h2>
<p class="note">Nombre de séances où chaque régime est le plus probable. Délai = séances entre le début de la crise
(séance 0) et le premier jour « agité » ou « baissier » ; bascule durable = premier jour d'au moins {STABLE_RUN} séances
de suite. 2008 est dans la période d'apprentissage du HMM de SPY : ce n'est pas un test. Covid (validation) et 2022
(test) sont hors échantillon. Le HMM n'a pas été modifié pour mieux détecter 2022.</p>
{crises_html(crisis_result)}
<h2>Part de chaque régime et persistance</h2>
<p class="note">Part = jours où le régime est le plus probable, pendant la période d'apprentissage du HMM de
l'instrument (BTC/USD : 2019-2020) et après. Persistance = probabilité de rester dans le même régime le lendemain
(diagonale de la matrice de transition).</p>
{shares_html(share_result)}
<h2>Performance des stratégies par régime</h2>{perf_html}
</body></html>"""
    out = data_dir / f"regimes-{name}"
    out.mkdir(exist_ok=True)
    (out / "report.html").write_text(html, encoding="utf-8")
    (out / "summary.json").write_text(json.dumps({"regimeSha256": desc["sha256"], "crises": crisis_result,
                                                  "shares": share_result}, ensure_ascii=False, indent=2),
                                      encoding="utf-8")
    print(f"Rapport écrit : {out / 'report.html'} (résumé : summary.json)")


def main():
    parser = argparse.ArgumentParser(description="Régimes de volatilité (HMM) hors ligne, module 3.")
    parser.add_argument("command", choices=["fit", "report"])
    parser.add_argument("--data-dir", default=str(Path.home() / "marketsim-research"))
    parser.add_argument("--name", default="pilote-v1")
    args = parser.parse_args()
    if args.command == "fit":
        fit(Path(args.data_dir), args.name)
    else:
        report(Path(args.data_dir), args.name)


if __name__ == "__main__":
    main()
