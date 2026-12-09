"""
Tests de la validation glissante (walk_forward.py), sur des cours et des trades SYNTHETIQUES generes ici (aucune
donnee reelle) : trois instruments de 2004 a mi-2021 (CCC commence en 2006, trop tard pour un HMM a la frontiere
2007), des trades de 5 strategies, et des lignes de 2021 et de BTC/USD que la regle 1 doit ecarter.

Les plis reels (6 blocs, 2009 a 2020) sont verifies sans calcul ; les lancements complets utilisent 3 plis (2009 a
2014) et des modeles plus petits, pour que les tests restent rapides : la logique testee est la meme.

Lancement :  python -m pytest tests -q
"""
import hashlib
import io
import json

import numpy as np
import pandas as pd
import pytest

import walk_forward as wf

SEEDS = [0]             # une graine suffit ici : les tests restent rapides
DRAWS = 200
TEST_FOLDS = [2009, 2011, 2013]
NUMERIC = ["rsi_14", "macd_hist_rel", "dist_sma_20", "dist_sma_50", "dist_sma_200", "vol_20", "vol_60", "ret_5",
           "ret_20", "ret_60", "drawdown_252", "bollinger_pos", "atr_14_pct", "close_location", "gap_open"]
CATEGORIES = ["ETF", "STOCK", "CRYPTO"]
ALL_STRATEGIES = ["SMA_CROSS", "EMA_CROSS", "RSI", "MACD", "BOLLINGER", "BUY_AND_HOLD"]
ONEHOT = [f"cat_{c.lower()}" for c in CATEGORIES] + [f"strat_{s.lower()}" for s in ALL_STRATEGIES]
FEATURES_V1 = NUMERIC + ONEHOT
INSTRUMENTS = [("AAA", "ETF", "2004-01-01", 7), ("BBB", "STOCK", "2004-01-01", 8), ("CCC", "STOCK", "2006-03-01", 9)]
END = "2021-06-30"


def light_configs():
    """Memes 12 configurations, en plus petit (20 arbres ; 30 iterations et 15 intervalles pour HistGradientBoosting)."""
    configs = wf.candidate_configs(rf_trees=20)
    for c in configs:
        if c["kind"] == "HGB":
            c["params"] = dict(c["params"], max_iter=30, max_bins=15)
    return configs


def closes(seed, n):
    """Blocs de 60 seances, tour a tour calmes et agites (comme test_regimes.py)."""
    rng = np.random.default_rng(seed)
    returns = np.empty(n)
    for start in range(0, n, 60):
        calm = (start // 60) % 2 == 0
        size = min(60, n - start)
        returns[start:start + size] = rng.normal(0.0005 if calm else -0.001, 0.006 if calm else 0.025, size)
    return 100 * np.exp(np.cumsum(returns))


def synthetic(btc=False):
    """Prix (format research-prices) et trades (format du jeu complet du back)."""
    price_parts, rows = [], []
    instruments = INSTRUMENTS + ([("BTC/USD", "CRYPTO", "2019-01-01", 11)] if btc else [])
    for symbol, category, start, seed in instruments:
        dates = pd.bdate_range(start, END)
        close = closes(seed, len(dates))
        price_parts.append(pd.DataFrame({"symbol": symbol, "date": dates, "adj_open": close, "adj_high": close,
                                         "adj_low": close, "adj_close": close, "adj_volume": 1000.0}))
        rng = np.random.default_rng(seed + 100)
        for s, strategy in enumerate(ALL_STRATEGIES[:5]):
            i = 30 + s
            while True:
                exit_ = i + int(rng.integers(2, 40))
                if exit_ >= len(dates):
                    break                                       # trade non ferme : absent du jeu du back
                ret = close[exit_] / close[i] - 1 - 0.002
                x = rng.normal(size=len(NUMERIC))
                x[2] = 0.3 * np.sign(ret) + rng.normal(scale=1.0)   # un peu de signal
                if i < 200:
                    x[4] = np.nan                                # SMA 200 : historique trop court
                onehot = [int(category == c) for c in CATEGORIES] + [int(strategy == t) for t in ALL_STRATEGIES]
                rows.append([f"{symbol}:{strategy}:{dates[i].date()}", symbol, category, strategy, dates[i - 1],
                             dates[i], dates[exit_], "TRAIN", "", 0.5] + list(x) + onehot
                            + [int(ret > 0), ret, ret * 10000])
                i = exit_ + int(rng.integers(1, 15))
    columns = (["id", "symbol", "category", "strategy", "signal_date", "entry_date", "exit_date", "assignment",
                "exclusion", "weight"] + NUMERIC + ONEHOT + ["label", "return_rate", "pnl"])
    df = pd.DataFrame(rows, columns=columns)
    return df, pd.concat(price_parts, ignore_index=True)


def write_inputs(directory, rows, prices, name="test"):
    """Fichiers d'entree au format du back : prix et jeu complet, avec leurs descriptions et empreintes."""
    directory.mkdir(parents=True, exist_ok=True)
    lines = ["symbol,date,adj_open,adj_high,adj_low,adj_close,adj_volume"] + [
        f"{r.symbol},{r.date.date()},{r.adj_open!r},{r.adj_high!r},{r.adj_low!r},{r.adj_close!r},{r.adj_volume!r}"
        for r in prices.itertuples()]
    text = "\n".join(lines) + "\n"
    (directory / f"research-prices-{name}.csv").write_text(text, encoding="utf-8", newline="")
    snap = {"snapshotId": 1, "snapshotName": "test", "snapshotSha256": "a" * 64}
    (directory / f"research-prices-{name}.json").write_text(json.dumps(dict(
        snap, csvFile=f"research-prices-{name}.csv", sha256=hashlib.sha256(text.encode()).hexdigest(),
        rows=len(lines) - 1)), encoding="utf-8")
    out = rows.copy()
    for c in ["signal_date", "entry_date", "exit_date"]:
        out[c] = out[c].dt.strftime("%Y-%m-%d")
    data = out.to_csv(index=False, lineterminator="\n", na_rep="")
    (directory / f"research-dataset-all-{name}.csv").write_text(data, encoding="utf-8", newline="")
    variables = ([{"name": n, "kind": "numérique"} for n in NUMERIC]
                 + [{"name": n, "kind": "indicatrice 0/1"} for n in ONEHOT])
    (directory / f"research-dataset-all-{name}.json").write_text(json.dumps(dict(
        snap, csvFile=f"research-dataset-all-{name}.csv", datasetSha256=hashlib.sha256(data.encode()).hexdigest(),
        rows=len(out), featureVersion="m3-features-v1", variables=variables), ensure_ascii=False), encoding="utf-8")
    return directory


SLOT_OF = {"HAUSSIER_CALME": 0, "NEUTRE": 1, "BAISSIER": 1, "AGITE": 2}
STATES = [{"label": "HAUSSIER_CALME", "meanVolatility": 0.006, "persistence": 0.97},
          {"label": "NEUTRE", "meanVolatility": 0.01, "persistence": 0.96},
          {"label": "AGITE", "meanVolatility": 0.025, "persistence": 0.95}]


def phase3_regimes(dates, train_to):
    """Regimes connus : 5 jours agites au debut (moins de 2 %), puis calme / neutre ; tout agite en 2021 et apres."""
    out = []
    for k, d in enumerate(dates):
        if d >= pd.Timestamp("2021-01-01"):
            out.append("AGITE")
        elif d <= train_to:
            out.append("AGITE" if k < 5 else ("HAUSSIER_CALME" if k % 3 else "NEUTRE"))
        else:
            out.append("NEUTRE" if k % 4 == 0 else "HAUSSIER_CALME")
    return out


def write_phase3(directory, frames, instruments, name="test", snapshot="a" * 64):
    """Regimes de la phase 3 au format de regimes.py (CSV et description avec empreinte), probabilites 0/1."""
    lines = ["symbol,date," + ",".join(wf.rg.COLUMNS) + ",regime"]
    for symbol, dates, regimes in frames:
        for d, r in zip(dates, regimes):
            p = [0.0, 0.0, 0.0]
            p[SLOT_OF[r]] = 1.0
            lines.append(f"{symbol},{d.date()},{p[0]!r},{p[1]!r},{p[2]!r},{r}")
    text = "\n".join(lines) + "\n"
    (directory / f"research-regimes-{name}.csv").write_text(text, encoding="utf-8", newline="")
    (directory / f"research-regimes-{name}.json").write_text(json.dumps({
        "name": f"regimes-{name}", "csvFile": f"research-regimes-{name}.csv",
        "sha256": hashlib.sha256(text.encode()).hexdigest(), "snapshotSha256": snapshot,
        "instruments": instruments}), encoding="utf-8")


def write_phase3_for(directory, prices):
    """Regimes de la phase 3 synthetiques pour les instruments des prix (apprentissage jusqu'a fin 2017)."""
    frames, instruments = [], {}
    for symbol, part in prices.groupby("symbol", sort=True):
        dates = pd.DatetimeIndex(part.date)[20:]                       # comme la phase 3 : pas les 20 premieres
        train = dates[dates <= pd.Timestamp("2017-12-31")]
        frames.append((symbol, dates, phase3_regimes(dates, train[-1])))
        instruments[symbol] = {"trainFrom": str(train[0].date()), "trainTo": str(train[-1].date()),
                               "states": STATES}
    write_phase3(directory, frames, instruments)


def evaluate(directory, out="out"):
    """Lancement complet par les fichiers (comme le programme principal), en petit."""
    return wf.evaluate(directory, "test", out=directory / out, configs=light_configs(), seeds=SEEDS, draws=DRAWS,
                       fold_starts=TEST_FOLDS, log=lambda *_: None)


@pytest.fixture(scope="module")
def data():
    return synthetic()


@pytest.fixture(scope="module")
def evaluated(tmp_path_factory, data):
    """Deux lancements sur les memes fichiers : reference des tests, et controle de reproductibilite."""
    directory = write_inputs(tmp_path_factory.mktemp("wf"), *data)
    write_phase3_for(directory, data[1])
    return directory, evaluate(directory, "a"), evaluate(directory, "b")


@pytest.fixture(scope="module")
def base_run(evaluated):
    return evaluated[1][1]


def prepared(rows, prices):
    rows, prices, _ = wf.apply_rule_one(rows, prices)
    sessions = wf.session_calendars(prices)
    return wf.add_session_indices(rows, sessions), prices, sessions


# ----- plis, purge et marge -----

def test_la_marge_suit_la_regle_du_back():
    sessions = pd.bdate_range("2017-11-01", "2018-02-28").to_numpy()
    first_2018 = int(np.searchsorted(sessions, np.datetime64("2018-01-01")))
    assert wf.margin_start(sessions, pd.Timestamp("2018-01-01")) == sessions[first_2018 - 20]
    assert wf.margin_start(sessions, pd.Timestamp("2017-11-03")) == sessions[0]          # pas assez de seances
    assert wf.margin_start(sessions, pd.Timestamp("2019-01-01")) == sessions[len(sessions) - 20]


def test_les_plis_ne_se_chevauchent_pas_et_respectent_purge_et_marge(data):
    rows, prices, sessions = prepared(*data)
    folds = wf.make_folds(rows, sessions)
    assert [f["year"] for f in folds] == [2009, 2011, 2013, 2015, 2017, 2019]
    validations = np.array([f["validation"] for f in folds])
    assert validations.sum(axis=0).max() == 1, "un trade dans deux blocs de validation"
    purged = margined = 0
    for f in folds:
        train, sel, val = f["train"], f["selection"], f["validation"]
        t, v = rows[train], rows[val]
        assert not (train & val).any()
        assert (t.exit_date < f["start"]).all() and (t.entry_date < f["start"]).all()
        assert ((v.entry_date >= f["start"]) & (v.entry_date < f["end"])).all()
        limits = {s: wf.margin_start(d, f["start"]) for s, d in sessions.items()}
        assert (t.entry_date < t.symbol.map(limits)).all(), "une entree dans la marge"
        assert not (sel & ~train).any() and (rows[sel].entry_date >= f["selectionFrom"]).all()
        before = (rows.entry_date < f["start"]).to_numpy()
        purged += int((before & (rows.exit_date >= f["start"]).to_numpy()).sum())
        margined += int((before & ~train).sum())
    assert purged > 0 and margined > purged, "le cas synthetique doit contenir des purges et des marges"


# ----- regimes -----

def test_le_hmm_d_un_pli_ne_change_pas_si_on_ajoute_les_donnees_de_validation(data):
    _, prices, _ = prepared(*data)
    frontier = pd.Timestamp("2013-01-01")
    cut = prices[prices.date < frontier]
    table_cut, info_cut = wf.regime_features(cut, frontier, SEEDS)
    table_all, info_all = wf.regime_features(prices, frontier, SEEDS)
    assert info_cut == info_all, "meme apprentissage, memes graines, meme vraisemblance"
    before = table_all[table_all.signal_date < frontier].reset_index(drop=True)
    pd.testing.assert_frame_equal(table_cut.reset_index(drop=True), before, check_exact=True)
    assert len(table_all) > len(before)


def test_un_instrument_trop_recent_n_a_pas_de_regime_et_les_modeles_le_gerent(base_run):
    assert base_run["missingRegimes"]["2007"] == ["CCC"]
    assert all(v == [] for y, v in base_run["missingRegimes"].items() if y != "2007")
    t = base_run["foldsTable"]
    assert t.auc.notna().all() and t.delta.notna().all()


# ----- seuil -----

def test_le_seuil_ne_depend_pas_du_bloc_de_validation(tmp_path, data, base_run):
    rows, prices = data
    rows, prices = rows.copy(), prices.copy()
    block = (rows.entry_date >= "2013-01-01") & (rows.entry_date < "2015-01-01")
    rows.loc[block, "label"] = 1 - rows.loc[block, "label"]
    rows.loc[block, "return_rate"] = -3 * rows.loc[block, "return_rate"] + 0.05
    rows.loc[block, NUMERIC[:5]] = 7.0
    in_prices = (prices.date >= "2013-01-01") & (prices.date < "2015-01-01")
    prices.loc[in_prices, "adj_close"] *= np.linspace(0.8, 1.3, in_prices.sum())
    _, changed = evaluate(write_inputs(tmp_path, rows, prices))

    a, b = base_run["foldsTable"], changed["foldsTable"]
    third = (a.fold == 3).to_numpy()
    pd.testing.assert_series_equal(a.threshold[third], b.threshold[third], check_exact=True)
    pd.testing.assert_series_equal(a.selectionAcceptedShare[third], b.selectionAcceptedShare[third],
                                   check_exact=True)
    assert not np.allclose(a.delta[third].to_numpy(), b.delta[third].to_numpy()), "la validation a bien change"
    earlier = (a.fold < 3).to_numpy()
    pd.testing.assert_frame_equal(a[earlier], b[earlier], check_exact=True)


# ----- regle 1 -----

def test_aucune_ligne_de_2021_ni_de_btc_n_entre_dans_le_calcul(tmp_path, base_run):
    poisoned, poisoned_prices = synthetic(btc=True)
    late = poisoned.exit_date >= "2021-01-01"
    assert late.sum() > 0 and (poisoned.symbol == "BTC/USD").sum() > 0
    absurd = late | (poisoned.symbol == "BTC/USD")
    poisoned.loc[absurd, "label"] = 1
    poisoned.loc[absurd, "return_rate"] = 1e6
    poisoned.loc[absurd, NUMERIC] = 1e9
    after = poisoned_prices.date >= "2021-01-01"
    poisoned_prices.loc[after, "adj_close"] *= 1000
    poisoned = poisoned.sample(frac=1.0, random_state=3)          # ordre des lignes melange
    _, run = evaluate(write_inputs(tmp_path, poisoned, poisoned_prices))

    pd.testing.assert_frame_equal(base_run["foldsTable"], run["foldsTable"], check_exact=True)
    assert base_run["summaries"] == run["summaries"]
    assert base_run["weights"] == run["weights"], "poids d'unicite identiques"
    assert run["ruleOne"]["rowsSetAside"] == int(absurd.sum())
    assert (run["rows"].exit_date < "2021-01-01").all() and not (run["rows"].symbol == "BTC/USD").any()

    with pytest.raises(SystemExit):
        wf.check_rule_one(poisoned, poisoned_prices[poisoned_prices.date < "2021-01-01"])


# ----- reproductibilite -----

def test_meme_graine_memes_resultats(evaluated):
    directory, (_, first), (_, again) = evaluated
    pd.testing.assert_frame_equal(first["foldsTable"], again["foldsTable"], check_exact=True)
    assert first["summaries"] == again["summaries"]
    assert first["pairs"] == again["pairs"] and first["weights"] == again["weights"]
    for f in ["folds.csv", "configurations.csv"]:
        assert (directory / "a" / f).read_bytes() == (directory / "b" / f).read_bytes(), "memes fichiers"


# ----- poids d'unicite -----

def test_les_poids_retrouvent_ceux_du_back_sur_un_cas_sans_exclusion():
    # cas de ResearchFeaturesTest (back) : A seances 0 a 3, B 2 a 5, C 7 seule -> 0,75 ; 0,75 ; 1
    trades = [(0, 3), (2, 5), (7, 7)]
    assert wf.average_uniqueness(10, trades, trades).tolist() == [0.75, 0.75, 1.0]
    assert wf.average_uniqueness(10, trades, [(0, 3)]).tolist() == [0.75]


def test_les_poids_d_un_pli_ne_comptent_que_ses_lignes_d_entrainement():
    sessions = {"AAA": pd.bdate_range("2010-01-04", periods=12).to_numpy()}
    d = sessions["AAA"]
    rows = pd.DataFrame({"symbol": "AAA", "entry_idx": [0, 2, 7, 1], "exit_idx": [3, 5, 7, 6]})
    rows["entry_date"], rows["exit_date"] = d[rows.entry_idx], d[rows.exit_idx]
    w = wf.fold_weights(rows, np.array([True, True, True, False]), sessions)
    assert w[:3].tolist() == [0.75, 0.75, 1.0] and np.isnan(w[3])     # la 4e ligne n'est pas comptee


# ----- regles de decision -----

def summary(config, mean, won, lo=-0.01, hi=0.01):
    return {"config": config, "candidate": True, "meanDelta": mean, "foldsWon": won, "ciLow": lo, "ciHigh": hi,
            "stdDelta": 0.01}


def test_regle_de_choix():
    assert wf.select_configuration([summary("a", 0.03, 3), summary("b", 0.01, 4), summary("c", 0.02, 5)]) == "c"
    assert wf.select_configuration([summary("a", 0.03, 3), summary("b", -0.01, 5)]) is None, "ecart moyen > 0 exige"
    assert wf.select_configuration([summary("a", 0.02, 4), summary("b", 0.02, 6)]) == "a", "egalite : la premiere"
    assert wf.select_configuration([summary("a", 0.0, 6)]) is None


def test_textes_de_decision():
    configs = light_configs()
    result = {"summaries": [summary(configs[0]["id"], 0.004, 4, lo=-0.001, hi=0.009)], "configs": configs,
              "retained": configs[0]["id"]}
    text = " ".join(wf.decision_text(result, 12))
    assert "non démontrée statistiquement" in text and "optimiste" in text and "phase 5" in text
    result["summaries"][0].update(ciLow=0.001)
    assert "non démontrée" not in " ".join(wf.decision_text(result, 12))
    # comparaison avec la reference « strategie seule » (non candidate) : dite dans les deux sens
    result["summaries"].append(dict(summary(wf.STRATEGY_ONLY, 0.006, 4), candidate=False))
    assert "ne bat pas le filtre le plus simple" in " ".join(wf.decision_text(result, 12))
    result["summaries"][-1].update(meanDelta=0.002)
    text = " ".join(wf.decision_text(result, 12))
    assert "Elle fait mieux que la référence « stratégie seule »" in text and "ne bat pas" not in text
    result["retained"] = None
    lines = wf.decision_text(result, 12)
    assert lines[0].startswith("Pas d'amélioration") and "stratégie seule" in lines[1]


def test_regle_des_regimes():
    pairs = [{"meanDeltaDiff": 0.01, "foldsV2Better": 4}] * 4 + [{"meanDeltaDiff": 0.01, "foldsV2Better": 3},
                                                                {"meanDeltaDiff": -0.01, "foldsV2Better": 5}]
    pairs = [dict(p) for p in pairs]
    assert wf.regimes_verdict(pairs) == (4, True)
    assert [p["v2Better"] for p in pairs] == [True] * 4 + [False, False]
    assert wf.regimes_verdict([dict(p) for p in pairs[3:]]) == (1, False)
    # phrase : taille des differences et intervalles apparies
    for p in pairs:
        p.update(ciLow=-0.002, ciHigh=0.004)
    result = {"pairs": pairs, "folds": [0] * 6, "regimesHelp": True, "pairsV2Better": 4}
    text = wf.regimes_text(result)
    assert text.startswith("Les régimes apportent") and "non démontrée statistiquement" in text
    assert "de -1,00 pt à +1,00 pt" in text
    pairs[0].update(ciLow=0.001)
    assert "1 intervalle(s) de confiance apparié(s) à 95 % sur 6 au-dessus de 0" in wf.regimes_text(result)


# ----- fichiers -----

def test_les_sorties_sont_coherentes(evaluated):
    directory, (desc, result), _ = evaluated
    for f in ["folds.csv", "configurations.csv"]:
        assert wf.rg.sha256_lines((directory / "a" / f).read_text(encoding="utf-8")) == desc["outputs"][f]
    folds = pd.read_csv(directory / "a" / "folds.csv")
    assert {"selectionAcceptedShare", "validationAcceptedShare"} <= set(folds.columns)
    assert len(folds) == len(TEST_FOLDS) * (len(light_configs()) + 2)
    # un reglage contient une virgule decimale ("C=0,1") : le CSV doit se relire tel quel
    configs = pd.read_csv(directory / "a" / "configurations.csv", keep_default_na=False)
    assert configs.columns.tolist() == wf.CONFIG_COLUMNS and len(configs) == len(light_configs()) + 2
    settings = {c["id"]: c["setting"] for c in light_configs()}
    assert any("," in s for s in settings.values())
    assert all(configs.setting[configs.config == k].item() == v for k, v in settings.items())
    assert (folds[folds.config == wf.ALL_ACCEPT].delta == 0).all(), "tout accepter : ecart nul par definition"
    assert folds[folds.config == wf.ALL_ACCEPT].threshold.isna().all(), "tout accepter : pas de seuil"
    assert any(p.startswith("scikit-learn==") for p in desc["pipFreeze"])
    assert desc["hmm"]["missingRegimes"]["2007"] == ["CCC"]
    assert desc["crossCheck2018"]["checked"] is False
    html = (directory / "a" / "report.html").read_text(encoding="utf-8")
    assert "Règle de choix, écrite avant le calcul" in html and "désavantage plutôt v2" in html
    # diagnostics ajoutes apres les resultats : signales comme tels, dans le rapport et la description
    assert "Diagnostics ajoutés après les résultats" in html
    diag = desc["diagnosticsAddedAfterResults"]
    assert "ajoutés après avoir vu les résultats" in diag["note"]
    occupancy = pd.read_csv(directory / "a" / "hmm_occupancy.csv", keep_default_na=False)
    assert occupancy.columns.tolist() == wf.OCCUPANCY_COLUMNS
    assert wf.rg.sha256_lines((directory / "a" / "hmm_occupancy.csv").read_text(encoding="utf-8")) == \
        desc["outputs"]["hmm_occupancy.csv"]
    assert set(occupancy.source) == {"walk-forward", "phase 3"}
    assert diag["hmmOccupancy"]["phase3"]["checked"] is True
    assert not (occupancy.to.astype(str) >= "2021-01-01").any(), "regle 1 : aucune date de 2021 affichee"
    # les 5 jours agites du debut des regimes de la phase 3 sont signales, pas les autres cases
    below = occupancy.below2pct.astype(str).str.lower() == "true"
    flagged = occupancy[(occupancy.source == "phase 3") & below]
    assert (flagged.state == "AGITE").all() and set(flagged.period) == {"train", "after"}


# ----- diagnostics ajoutes apres les resultats -----

def test_les_diagnostics_relisent_les_resultats_sans_les_changer(base_run):
    configs = light_configs()
    retained = next(c["id"] for c in configs if c["pair"] == "LR-C=1" and c["features"] == "v2")
    v1 = next(c["id"] for c in configs if c["pair"] == "LR-C=1" and c["features"] == "v1")
    result = dict(base_run, retained=retained)
    before = (result["foldsTable"].copy(), [dict(s) for s in result["summaries"]])
    diag = wf.diagnostics(result)
    pd.testing.assert_frame_equal(result["foldsTable"], before[0], check_exact=True)
    assert result["summaries"] == before[1]

    t = result["foldsTable"].sort_values(["config", "fold"])
    dr = t[t.config == retained].delta.to_numpy()
    ds = t[t.config == wf.STRATEGY_ONLY].delta.to_numpy()
    d = diag["retainedMinusStrategyOnly"]
    assert d["meanDiff"] == pytest.approx(dr.mean() - ds.mean(), abs=1e-15)
    assert d["foldsRetainedBetter"] == int((dr > ds).sum())
    assert (d["ciLow"], d["ciHigh"]) == wf.interval(result["boot"][retained] - result["boot"][wf.STRATEGY_ONLY])
    assert d["ciLow"] <= d["meanDiff"] + 0.05 and d["ciHigh"] >= d["meanDiff"] - 0.05

    o = diag["retainedOtherFeatures"]
    s1 = next(s for s in result["summaries"] if s["config"] == v1)
    assert o["config"] == v1 and o["features"] == "v1"
    assert (o["meanDelta"], o["foldsWon"], o["ciLow"], o["ciHigh"]) == (s1["meanDelta"], s1["foldsWon"], s1["ciLow"],
                                                                         s1["ciHigh"])
    pair = next(p for p in result["pairs"] if p["pair"] == "LR-C=1")
    assert o["v2MinusV1"] == {k: pair[k] for k in ("meanDeltaDiff", "foldsV2Better", "ciLow", "ciHigh")}

    shares = {x["config"]: x for x in diag["acceptedShares"]["byConfig"]}
    assert wf.ALL_ACCEPT not in shares and wf.STRATEGY_ONLY in shares
    for config, x in shares.items():
        part = t[t.config == config]
        gap = (part.validationAcceptedShare - part.selectionAcceptedShare).to_numpy()
        assert x["gapsByFold"] == gap.tolist() and x["maxAbsGap"] == np.abs(gap).max()
        assert x["meanAbsGap"] == pytest.approx(np.abs(gap).mean(), abs=1e-15)
    labels = wf.config_labels(result)
    text = " ".join(wf.all_sentences(wf.diagnostics_text(dict(diag), labels, len(TEST_FOLDS))))
    assert "mêmes tirages du bootstrap" in text and "v2 − v1 pour ce couple" in text and "Parts acceptées" in text
    assert wf.diagnostics(dict(base_run, retained=None))["retainedMinusStrategyOnly"] is None


def test_l_occupation_des_etats_compte_les_jours_ou_chaque_case_est_la_plus_probable(base_run):
    dates = pd.bdate_range("2009-01-01", "2012-12-31")
    p = np.zeros((len(dates), 3))
    p[:, 0] = 0.6
    p[::60, 2] = 0.9                                   # quelques jours agites
    p[dates >= "2011-01-01", 1] = 0.8                  # apres la frontiere : neutre
    table = pd.DataFrame({"symbol": "AAA", "signal_date": dates, "p_haussier_calme": p[:, 0],
                          "p_baissier_neutre": p[:, 1], "p_agite": p[:, 2], "regime_age": 0.0})
    info = {"AAA": {"states": STATES}}
    occ = wf.state_occupancy(table, pd.Timestamp("2011-01-01"), info)["AAA"]
    train = dates < "2011-01-01"
    agite = np.zeros(len(dates), bool)
    agite[::60] = True
    assert occ["train"]["days"] == int(train.sum()) and occ["after"]["days"] == int((~train).sum())
    assert occ["train"]["shares"][2] == agite[train].mean() and occ["train"]["shares"][1] == 0.0
    assert occ["after"]["shares"][1] == 1 - agite[~train].mean()
    records = wf.occupancy_records({"2011": {"AAA": occ}}, {"checked": False})
    assert [r["below2pct"] for r in records if r["period"] == "train"] == [False, True, (agite[train].mean() < 0.02)]
    # sur le lancement : jours d'apprentissage = seances d'apprentissage du HMM de la frontiere
    for year, by_symbol in base_run["occupancy"].items():
        for symbol, o in by_symbol.items():
            assert o["train"]["days"] == base_run["hmm"][year][symbol]["trainSessions"]
            assert sum(o["train"]["shares"]) == pytest.approx(1.0)
        assert set(by_symbol) == {s for s, v in base_run["hmm"][year].items() if v["trained"]}


def test_le_controle_de_la_phase_3_est_en_lecture_seule_et_suit_la_regle_1(tmp_path):
    dates = pd.bdate_range("2016-01-01", "2021-06-30")
    train_to = pd.Timestamp("2017-12-29")
    regimes = phase3_regimes(dates, train_to)
    btc = pd.date_range("2019-01-01", "2021-06-30")
    write_phase3(tmp_path, [("AAA", dates, regimes), ("BTC/USD", btc, ["AGITE"] * len(btc))],
                 {"AAA": {"trainFrom": "2016-01-01", "trainTo": str(train_to.date()), "states": STATES}})
    files = {f: f.read_bytes() for f in tmp_path.iterdir()}
    result = wf.phase3_occupancy(tmp_path, "test", "a" * 64)
    assert {f: f.read_bytes() for f in tmp_path.iterdir()} == files, "aucun fichier modifie"
    assert result["checked"] and set(result["instruments"]) == {"AAA"}, "BTC/USD ecarte (regle 1)"
    o = result["instruments"]["AAA"]
    labels = np.array(regimes)
    train = dates <= train_to
    after = (dates > train_to) & (dates < "2021-01-01")
    assert o["train"]["days"] == int(train.sum()) and o["after"]["days"] == int(after.sum())
    assert o["after"]["to"] == "2020-12-31", "2021 ecarte (regle 1)"
    assert o["train"]["shares"][2] == (labels[train] == "AGITE").mean() < 0.02
    assert o["after"]["shares"][2] == 0.0
    assert result["rowsRead"] - result["rowsKept"] == int((dates >= "2021-01-01").sum()) + len(btc)

    with pytest.raises(SystemExit):
        wf.phase3_occupancy(tmp_path, "test", "b" * 64)                 # autre instantane
    csv = tmp_path / "research-regimes-test.csv"
    csv.write_text(csv.read_text(encoding="utf-8").replace("NEUTRE", "AGITE", 1), encoding="utf-8", newline="")
    with pytest.raises(SystemExit):
        wf.phase3_occupancy(tmp_path, "test", "a" * 64)                 # empreinte changee
    assert wf.phase3_occupancy(tmp_path, "autre", "a" * 64) == {"checked": False,
                                                                 "reason": "research-regimes-autre.json absent"}


def test_une_console_cp1252_n_arrete_pas_le_programme():
    # constate le 2026-12-09 : « v2 − v1 » arretait le programme apres l'ecriture des fichiers (console Windows)
    stream = io.TextIOWrapper(io.BytesIO(), encoding="cp1252", newline="\n")
    with pytest.raises(UnicodeEncodeError):
        stream.write("v2 − v1 ≥ 4")
    wf.console_safe(stream)
    stream.write("v2 − v1 ≥ 4, « écart »\n")
    stream.flush()
    assert stream.buffer.getvalue().decode("cp1252").endswith("v2 ? v1 ? 4, « écart »\n")


def test_l_empreinte_du_jeu_complet_est_verifiee(tmp_path, data):
    directory = write_inputs(tmp_path, *data)
    csv = directory / "research-dataset-all-test.csv"
    csv.write_text(csv.read_text(encoding="utf-8").replace(",0.5,", ",0.6,", 1), encoding="utf-8", newline="")
    with pytest.raises(SystemExit):
        wf.load_dataset(directory, "test")
