"""
Tests du gel (freeze) et du test (evaluate) de holdout.py (phase 5), sur des cours et des trades SYNTHETIQUES
generes ici (aucune donnee reelle) :
- 3 pilotes (AAA, BBB, CCC) et BTC/USD dans l'instantane d'apprentissage « pilote » ;
- les memes, plus 2 instruments jamais vus (NNN, MMM), dans l'instantane du test « etendu » ;
- des sorties de phase 4 calculees ici par walk_forward.run (pli 2019-2020 seulement), pour les preuves du gel.

Lancement :  python -m pytest tests/test_holdout_freeze.py -q
"""
import hashlib
import json
import shutil
import subprocess
from pathlib import Path

import numpy as np
import pandas as pd
import pytest

import holdout as ho
import meta_labeling as ml
import regimes as rg
import walk_forward as wf

SEEDS = [0]                 # une graine suffit ici : les tests restent rapides
DRAWS = 50
NUMERIC = ["rsi_14", "macd_hist_rel", "dist_sma_20", "dist_sma_50", "dist_sma_200", "vol_20", "vol_60", "ret_5",
           "ret_20", "ret_60", "drawdown_252", "bollinger_pos", "atr_14_pct", "close_location", "gap_open"]
CATEGORIES = ["ETF", "STOCK", "CRYPTO"]
ALL_STRATEGIES = ["SMA_CROSS", "EMA_CROSS", "RSI", "MACD", "BOLLINGER", "BUY_AND_HOLD"]
ONEHOT = [f"cat_{c.lower()}" for c in CATEGORIES] + [f"strat_{s.lower()}" for s in ALL_STRATEGIES]
PILOTS = [("AAA", "ETF", "2004-01-01", 7), ("BBB", "STOCK", "2004-01-01", 8), ("CCC", "STOCK", "2006-03-01", 9),
          ("BTC/USD", "CRYPTO", "2019-01-01", 11)]
NEW = [("NNN", "ETF", "2004-01-01", 21), ("MMM", "STOCK", "2005-06-01", 22)]
END = "2022-12-30"


def closes(seed, n):
    """Blocs de 60 seances, tour a tour calmes et agites (comme test_regimes.py)."""
    rng = np.random.default_rng(seed)
    returns = np.empty(n)
    for start in range(0, n, 60):
        calm = (start // 60) % 2 == 0
        size = min(60, n - start)
        returns[start:start + size] = rng.normal(0.0005 if calm else -0.001, 0.006 if calm else 0.025, size)
    return 100 * np.exp(np.cumsum(returns))


def instrument(symbol, category, start, seed):
    """Prix ajustes et trades (format du jeu complet du back) d'un instrument."""
    dates = pd.bdate_range(start, END)
    close = closes(seed, len(dates))
    prices = pd.DataFrame({"symbol": symbol, "date": dates, "adj_open": close, "adj_high": close, "adj_low": close,
                           "adj_close": close, "adj_volume": 1000.0})
    rng = np.random.default_rng(seed + 100)
    rows = []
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
    return prices, rows


COLUMNS = (["id", "symbol", "category", "strategy", "signal_date", "entry_date", "exit_date", "assignment",
            "exclusion", "weight"] + NUMERIC + ONEHOT + ["label", "return_rate", "pnl"])


def build(instruments):
    parts, rows = [], []
    for spec in instruments:
        p, r = instrument(*spec)
        parts.append(p)
        rows += r
    return pd.DataFrame(rows, columns=COLUMNS), pd.concat(parts, ignore_index=True)


def write_prices(directory, name, prices, snapshot):
    lines = ["symbol,date,adj_open,adj_high,adj_low,adj_close,adj_volume"] + [
        f"{r.symbol},{r.date.date()},{r.adj_open!r},{r.adj_high!r},{r.adj_low!r},{r.adj_close!r},{r.adj_volume!r}"
        for r in prices.sort_values(["symbol", "date"], kind="stable").itertuples()]
    text = "\n".join(lines) + "\n"
    (directory / f"research-prices-{name}.csv").write_text(text, encoding="utf-8", newline="")
    (directory / f"research-prices-{name}.json").write_text(json.dumps(dict(
        snapshot, csvFile=f"research-prices-{name}.csv", sha256=hashlib.sha256(text.encode()).hexdigest(),
        rows=len(lines) - 1)), encoding="utf-8")


def write_dataset(directory, name, rows, snapshot):
    out = rows.sort_values(["symbol", "strategy", "entry_date"], kind="stable").copy()
    for c in ["signal_date", "entry_date", "exit_date"]:
        out[c] = out[c].dt.strftime("%Y-%m-%d")
    data = out.to_csv(index=False, lineterminator="\n", na_rep="")
    (directory / f"research-dataset-all-{name}.csv").write_text(data, encoding="utf-8", newline="")
    variables = ([{"name": n, "kind": "numérique"} for n in NUMERIC]
                 + [{"name": n, "kind": "indicatrice 0/1"} for n in ONEHOT])
    (directory / f"research-dataset-all-{name}.json").write_text(json.dumps(dict(
        snapshot, name=f"meta-labeling-all-{name}", csvFile=f"research-dataset-all-{name}.csv",
        datasetSha256=hashlib.sha256(data.encode()).hexdigest(), rows=len(out), featureVersion="m3-features-v1",
        variables=variables), ensure_ascii=False), encoding="utf-8")


PILOT_SNAPSHOT = {"snapshotId": 1, "snapshotName": "pilote", "snapshotSha256": "a" * 64}
EXTENDED_SNAPSHOT = {"snapshotId": 2, "snapshotName": "etendu", "snapshotSha256": "b" * 64}


def write_phase4(directory, rows, prices):
    """Sorties de la phase 4 (pli 2019-2020, LR C=1 v1 et v2) calculees par walk_forward.run."""
    configs = [c for c in wf.candidate_configs() if c["id"] in (ho.V1, ho.RETAINED)]
    result = wf.run(rows, prices, NUMERIC + ONEHOT, configs, SEEDS, DRAWS, [2019], log=lambda *_: None)
    directory.mkdir()
    folds = [{"fold": f["index"], "validation": [str(f["start"].date()), str((f["end"] - pd.Timedelta(days=1)).date())]}
             for f in result["folds"]]
    (directory / "description.json").write_text(json.dumps({"hmm": {"byFrontier": result["hmm"]}, "folds": folds},
                                                           ensure_ascii=False), encoding="utf-8")
    (directory / "folds.csv").write_text(wf.csv_text(result["foldsTable"].to_dict("records"), wf.FOLD_COLUMNS),
                                         encoding="utf-8", newline="")


def write_controls(path, final):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"generatedAt": "2026-12-10T00:00:00+01:00",
                                "script": {"file": "holdout.py", "sha256": "c" * 64},
                                "result": {"final": final, "complete": True, "exclusions": []}}), encoding="utf-8")


@pytest.fixture(scope="module")
def inputs(tmp_path_factory):
    """Dossier de donnees : instantanes « pilote » et « etendu », liste finale, sorties de la phase 4."""
    directory = tmp_path_factory.mktemp("ho")
    pilot_rows, pilot_prices = build(PILOTS)
    new_rows, new_prices = build(NEW)
    write_prices(directory, "pilote", pilot_prices, PILOT_SNAPSHOT)
    write_dataset(directory, "pilote", pilot_rows, PILOT_SNAPSHOT)
    write_prices(directory, "etendu", pd.concat([pilot_prices, new_prices]), EXTENDED_SNAPSHOT)
    write_controls(directory / "controles" / "controles.json", [s for s, *_ in NEW])
    write_phase4(directory / "phase4", pilot_rows, pilot_prices)
    return directory, pilot_rows, new_rows, pilot_prices, new_prices


def run_freeze(directory, out, **kw):
    return ho.freeze(directory, directory / "controles" / "controles.json", directory / "phase4", out,
                     pilot="pilote", extended="etendu", seeds=SEEDS, log=lambda *_: None, **kw)


def fake_commit_info(commit, manifest_sha, module_dir=None):
    """Commit du gel simule (les donnees synthetiques ne sont dans aucun commit) : scripts commites = scripts actuels."""
    now = ho.script_hashes()
    return {"commit": "c" * 40, "date": "2026-12-10T03:00:00+01:00", "message": f"gel {manifest_sha}",
            "manifestCited": True,
            "scripts": {f: {"committed": now[f], "disk": now[f], "sameAsCommit": True} for f in ho.SCRIPTS}}


def run_evaluate(directory, frozen, out=None, commit="c" * 40, **kw):
    with pytest.MonkeyPatch.context() as mp:
        mp.setattr(ho, "commit_info", fake_commit_info)
        return ho.evaluate(directory, frozen, out, extended="etendu", draws=DRAWS, log=lambda *_: None,
                           commit=commit, **kw)


@pytest.fixture(scope="module")
def frozen(inputs):
    """Gel, PUIS export du jeu de donnees du test (comme dans la vraie procedure), puis le test."""
    directory, pilot_rows, new_rows, _, _ = inputs
    manifest = run_freeze(directory, directory / "test-etendu" / "frozen")
    write_dataset(directory, "etendu", pd.concat([pilot_rows, new_rows]), EXTENDED_SNAPSHOT)
    description = run_evaluate(directory, directory / "test-etendu" / "frozen")
    return directory / "test-etendu" / "frozen", manifest, description


def frozen_files(folder):
    return {p.relative_to(folder).as_posix(): p.read_bytes() for p in sorted(folder.rglob("*")) if p.is_file()
            and p.name != ho.MANIFEST}


def copy_frozen(frozen_dir, tmp_path):
    target = tmp_path / "copie" / "frozen"
    shutil.copytree(frozen_dir, target)
    return target


# ----- gel -----

def test_le_gel_ecrit_modeles_seuils_hmm_et_manifeste(frozen):
    folder, manifest, _ = frozen
    for n in (ho.V1, ho.RETAINED):
        assert (folder / n / "model.joblib").exists()
    for n in ho.APPROACHES:
        card = json.loads((folder / n / "model_card.json").read_text(encoding="utf-8"))
        assert card["threshold"] == manifest["thresholds"][n]["threshold"]
    assert manifest["thresholds"][wf.ALL_ACCEPT]["threshold"] is None
    assert set(manifest["files"]) == set(frozen_files(folder))
    assert all(ho.file_sha256(folder / f) == sha for f, sha in manifest["files"].items())
    assert manifest["scripts"]["holdout.py"] == ho.script_sha256()
    assert manifest["instruments"] == {"training": ["AAA", "BBB", "CCC"], "test": ["NNN", "MMM"],
                                       "excluded": [{"symbol": "BTC/USD",
                                                     "reason": "exclu partout (décision du 2026-12-03)"}]}
    assert manifest["checks"]["phase4"]["identical"]
    hmm = json.loads((folder / "hmm" / "hmm-2021.json").read_text(encoding="utf-8"))
    assert sorted(hmm) == ["AAA", "BBB", "CCC", "MMM", "NNN"]          # pilotes et nouveaux, BTC/USD exclu
    assert all(v["trainTo"] <= "2020-12-31" for v in hmm.values())
    assert "UNG" in manifest["instrumentNotes"]
    carry = manifest["strategyOnlyCarryOver"]
    assert manifest["thresholds"][wf.STRATEGY_ONLY]["carryOver"] == "ensemble"
    assert manifest["thresholds"][ho.STRATEGY_THRESHOLD]["threshold"] == carry["threshold2019"]
    assert manifest["thresholds"][ho.V1]["carryOver"] == manifest["thresholds"][ho.RETAINED]["carryOver"] \
        == "valeur numérique"
    assert "0,00002" in carry["decision"]
    assert manifest["checks"]["noTestInstrumentInTraining"]["intersection"] == []
    assert manifest["checks"]["noTestInstrumentInTraining"]["trainingRowsOfTestInstruments"] == 0
    assert all(v <= "2020-12-31" for k, v in manifest["checks"]["pricesUsedThrough"].items() if k != "note")


def test_aucun_instrument_du_test_n_entre_dans_l_apprentissage(frozen, inputs, tmp_path):
    folder, manifest, _ = frozen
    training = pd.read_csv(folder / "training.csv")
    assert set(training.symbol) == {"AAA", "BBB", "CCC"}
    assert (pd.to_datetime(training.exit_date) < pd.Timestamp("2021-01-01")).all()
    # un trade d'un instrument du test glisse dans le jeu d'apprentissage : arret
    directory, pilot_rows, new_rows, pilot_prices, new_prices = inputs
    bad = tmp_path / "bad"
    bad.mkdir()
    for f in ("controles", "phase4"):
        shutil.copytree(directory / f, bad / f)
    write_prices(bad, "pilote", pilot_prices, PILOT_SNAPSHOT)
    write_prices(bad, "etendu", pd.concat([pilot_prices, new_prices]), EXTENDED_SNAPSHOT)
    write_dataset(bad, "pilote", pd.concat([pilot_rows, new_rows.iloc[:1]]), PILOT_SNAPSHOT)
    with pytest.raises(SystemExit, match="instrument du test"):
        run_freeze(bad, bad / "frozen")
    assert not (bad / "frozen").exists()


def test_un_prix_de_2021_qui_passe_arrete_le_gel():
    prices = pd.DataFrame({"symbol": ["NNN"], "date": [pd.Timestamp("2021-01-04")]})
    with pytest.raises(SystemExit, match="2021-01-01"):
        ho.check_cut(prices)
    assert len(ho.cut_prices(prices, ["NNN"])) == 0


def test_deux_gels_identiques_et_dossier_jamais_ecrase(frozen, inputs, tmp_path):
    folder, manifest, _ = frozen
    directory = inputs[0]
    with pytest.raises(SystemExit, match="jamais écrasé"):
        run_freeze(directory, folder)
    second = run_freeze(directory, tmp_path / "frozen2")
    assert frozen_files(tmp_path / "frozen2") == frozen_files(folder)
    ignored = {"frozenAt", "durationSeconds"}
    assert {k: v for k, v in second.items() if k not in ignored} == {k: v for k, v in manifest.items()
                                                                     if k not in ignored}


def test_les_lignes_du_test_ne_changent_ni_les_modeles_ni_les_seuils(frozen, inputs, tmp_path):
    """Prix d'apres 2020 des nouveaux instruments changes, faux jeu de donnees du test present : gel identique."""
    folder, manifest, _ = frozen
    directory, pilot_rows, new_rows, pilot_prices, new_prices = inputs
    other = tmp_path / "autre"
    other.mkdir()
    for f in ("controles", "phase4"):
        shutil.copytree(directory / f, other / f)
    for f in ("research-prices-pilote.csv", "research-prices-pilote.json", "research-dataset-all-pilote.csv",
              "research-dataset-all-pilote.json"):
        shutil.copy(directory / f, other / f)
    changed = new_prices.copy()
    late = changed.date >= pd.Timestamp("2021-01-01")
    changed.loc[late, ["adj_open", "adj_high", "adj_low", "adj_close"]] *= 3.0
    write_prices(other, "etendu", pd.concat([pilot_prices, changed]), EXTENDED_SNAPSHOT)
    absurd = new_rows.copy()
    absurd["label"], absurd["return_rate"] = 1 - absurd.label, -absurd.return_rate
    write_dataset(other, "etendu", pd.concat([pilot_rows, absurd]), EXTENDED_SNAPSHOT)
    again = run_freeze(other, other / "frozen")
    assert frozen_files(other / "frozen") == frozen_files(folder)
    assert again["thresholds"] == manifest["thresholds"]
    assert again["inputs"]["extendedPrices"]["sha256"] != manifest["inputs"]["extendedPrices"]["sha256"]


def test_les_preuves_de_la_phase_4_arretent_le_gel_si_elles_echouent(inputs, tmp_path):
    directory = inputs[0]
    other = tmp_path / "phase4-modifiee"
    shutil.copytree(directory, other, ignore=shutil.ignore_patterns("test-etendu*"))
    desc = json.loads((other / "phase4" / "description.json").read_text(encoding="utf-8"))
    desc["hmm"]["byFrontier"]["2019"]["AAA"]["bestLogLikelihood"] += 1e-9
    (other / "phase4" / "description.json").write_text(json.dumps(desc), encoding="utf-8")
    with pytest.raises(SystemExit, match="phase 4"):
        run_freeze(other, other / "frozen")
    assert not (other / "frozen").exists()


def test_le_seuil_suit_la_regle_de_la_phase_4(frozen, inputs):
    """Seuil de « strategie seule » recalcule a la main : taux 2019 sur la fenetre 2019-2020 de l'entrainement 2021."""
    folder, manifest, _ = frozen
    directory, pilot_rows, _, pilot_prices, _ = inputs
    rows, prices, _ = wf.apply_rule_one(pilot_rows, pilot_prices)
    sessions = wf.session_calendars(prices)
    train19 = wf.training_mask(rows, pd.Timestamp("2019-01-01"), sessions)
    train21 = wf.training_mask(rows, pd.Timestamp("2021-01-01"), sessions)
    window = train21 & (rows.entry_date >= pd.Timestamp("2019-01-01")).to_numpy()
    rates = rows[train19].groupby("strategy").label.mean()
    p = rows.strategy.map(rates).to_numpy(dtype=float)
    expected = ml.choose_threshold(p[window], rows.return_rate.to_numpy(dtype=float)[window])
    # version indicative : le seuil numerique ; « strategie seule » : l'ensemble des strategies au-dessus (egalite
    # comprise) a la frontiere 2019
    assert manifest["thresholds"][ho.STRATEGY_THRESHOLD]["threshold"] == expected["threshold"]
    assert manifest["thresholds"][wf.STRATEGY_ONLY]["threshold"] is None
    assert manifest["thresholds"][wf.STRATEGY_ONLY]["threshold2019"] == expected["threshold"]
    assert manifest["thresholds"][wf.STRATEGY_ONLY]["acceptedStrategies"] == \
        sorted(k for k, v in rates.items() if v >= expected["threshold"])
    card = json.loads((folder / wf.STRATEGY_ONLY / "model_card.json").read_text(encoding="utf-8"))
    assert card["acceptedStrategies"] == manifest["thresholds"][wf.STRATEGY_ONLY]["acceptedStrategies"]
    assert card["rates2019"] == pytest.approx(rates.to_dict(), abs=0)
    assert manifest["thresholdWindow"]["rows"] == int(window.sum())
    scores = pd.read_csv(folder / "scores-2019.csv")
    assert int(scores.in_threshold_window.sum()) == int(window.sum())


def test_les_fiches_sont_du_json_strict_pour_le_registre(frozen):
    folder, _, _ = frozen

    def refuse(value):
        raise ValueError(value)

    card = json.loads((folder / ho.RETAINED / "model_card.json").read_text(encoding="utf-8"), parse_constant=refuse)
    metrics = json.loads((folder / ho.RETAINED / "metrics.json").read_text(encoding="utf-8"), parse_constant=refuse)
    assert card["modelType"] == "LOGISTIC_REGRESSION"
    assert isinstance(card["threshold"], float) and card["params"]["C"] == 1.0
    assert card["dataset"]["sha256"] == metrics["datasetSha256"]
    assert len(card["name"]) <= 100


def test_l_equivalence_des_controles_se_prouve_en_memoire_sans_toucher_aux_fichiers(tmp_path):
    origin = {"generatedAt": "2026-12-10T01:49:50+01:00", "script": {"file": "holdout.py", "sha256": "a" * 64},
              "result": {"final": ["NNN"], "complete": True}}
    final = dict(origin, generatedAt="2026-12-10T02:32:04+01:00", script={"file": "holdout.py", "sha256": "b" * 64})
    o, f = tmp_path / "origine.json", tmp_path / "officiel.json"
    o.write_text(json.dumps(origin, indent=2), encoding="utf-8")
    f.write_text(json.dumps(final, indent=2), encoding="utf-8")
    before = (o.read_bytes(), f.read_bytes())
    eq = ho.controls_equivalence(f, o, tmp_path)
    sha = hashlib.sha256(o.read_bytes()).hexdigest()
    assert eq["statement"] == f"identique à {sha[:8]}… hors date et empreinte du script"
    assert eq["differingFields"] == ["generatedAt", "script"] and eq["origin"]["file"] == "origine.json"
    assert (o.read_bytes(), f.read_bytes()) == before                  # aucun fichier modifie
    f.write_text(json.dumps(dict(final, result={"final": ["MMM"], "complete": True}), indent=2), encoding="utf-8")
    with pytest.raises(SystemExit, match="hors date et empreinte du script"):
        ho.controls_equivalence(f, o, tmp_path)                        # un resultat different : arret
    f.write_text(json.dumps(dict(final, script={"file": "autre.py", "sha256": "b" * 64}), indent=2), encoding="utf-8")
    with pytest.raises(SystemExit):
        ho.controls_equivalence(f, o, tmp_path)                        # autre champ du bloc script : arret


def test_le_modele_2019_predit_le_seul_bloc_2019_2020_comme_la_phase_4(inputs, tmp_path, monkeypatch):
    """Meme matrice que walk_forward.run (p[target] = fit_predict(..., x[target])), donc memes bits ; et le manifeste
    cite la liste officielle des controles avec la phrase d'equivalence."""
    directory = inputs[0]
    official = directory / "controles" / "controles.json"
    doc = json.loads(official.read_text(encoding="utf-8"))
    origin = tmp_path / "origine" / "controles.json"
    origin.parent.mkdir()
    origin.write_bytes(official.read_bytes().replace(doc["generatedAt"].encode(), b"2026-12-09T23:00:00+01:00")
                       .replace(doc["script"]["sha256"].encode(), b"e" * 64))
    calls = []
    original = wf.predict

    def recording(model, x):
        calls.append(len(x))
        return original(model, x)

    monkeypatch.setattr(wf, "predict", recording)
    manifest = run_freeze(directory, tmp_path / "frozen", controls_origin=origin)
    fold6 = manifest["checks"]["phase4"]["fold6"]["rows"]
    assert calls[:2] == [fold6, fold6]          # LR v1 et v2 de la frontiere 2019 (ensuite : part acceptee, pour information)
    controls = manifest["inputs"]["controls"]
    assert controls["file"] == "controles/controles.json" and controls["sha256"] == ho.file_sha256(official)
    sha = hashlib.sha256(origin.read_bytes()).hexdigest()
    assert controls["equivalence"]["statement"] == f"identique à {sha[:8]}… hors date et empreinte du script"
    assert controls["generatedAt"] == doc["generatedAt"]               # la vraie date, sans retouche


# ----- test (evaluate) -----

def test_le_test_mesure_les_trois_blocs_et_conclut_avec_la_regle(frozen):
    folder, manifest, d = frozen
    out = folder.parent / "test"
    for f in ("results.csv", "comparisons.csv", "predictions.csv", "description.json", "report.html"):
        assert (out / f).exists()
    assert d["checks"]["regimesUpTo2020IdenticalToFreeze"]["identical"]
    assert d["checks"]["testTradesInTraining"] == 0
    assert d["thresholds"] == {n: manifest["thresholds"][n]["threshold"] for n in ho.APPROACHES}
    assert d["commit"]["commit"] == "c" * 40
    predictions = pd.read_csv(out / "predictions.csv")
    principal = predictions[predictions.block == "principal"]
    assert set(principal.symbol) == {"NNN", "MMM"} and (pd.to_datetime(principal.entry_date) >= "2021-01-01").all()
    assert set(predictions[predictions.block == "information"].symbol) <= {"AAA", "BBB", "CCC"}
    assert "BTC/USD" not in set(predictions.symbol)
    assert d["decision"]["retenue_moins_strategie_seule"] in (ho.META_YES, ho.META_NO)
    assert set(d["decision"]) == {"retenue_moins_strategie_seule", "retenue_moins_v1"}
    assert d["decision"]["retenue_moins_v1"] in (ho.REGIMES_YES, ho.REGIMES_NO)
    for c in d["comparisons"]:
        if c["block"] == "principal":
            yes = ho.META_YES if c["comparison"] == "retenue_moins_strategie_seule" else ho.REGIMES_YES
            assert (c["conclusion"] == yes) == (c["meanGap"] > 0 and c["ciLow"] > 0)
        else:
            assert c["conclusion"].startswith("indicatif : ")
    report = (out / "report.html").read_text(encoding="utf-8")
    assert "renouvellement de ses contrats à terme" in report and "font partie de SPY" in report
    assert "c" * 40 in report and manifest["frozenAt"] in report
    assert "changement décidé avant le test" in report and "indicative, sans effet sur la conclusion" in report
    assert "Wikipedia" in report and "trois clôtures identiques d&#x27;UNG" in report


def test_le_test_applique_les_regles_figees(frozen):
    """« strategie seule » accepte par ensemble, la version indicative par seuil, les regressions par seuil."""
    folder, manifest, d = frozen
    p = pd.read_csv(folder.parent / "test" / "predictions.csv")
    rule = manifest["thresholds"][wf.STRATEGY_ONLY]
    known = set(manifest["strategyOnlyCarryOver"]["rates2019"])
    expected = [(k in rule["acceptedStrategies"]) if k in known else rule["absentStrategyAccepted"] for k in p.strategy]
    assert (p["accepted_" + wf.STRATEGY_ONLY] == expected).all()
    t = manifest["thresholds"][ho.STRATEGY_THRESHOLD]["threshold"]
    assert (p["accepted_" + ho.STRATEGY_THRESHOLD] == (p["p_" + ho.STRATEGY_THRESHOLD] >= t)).all()
    assert (p["p_" + ho.STRATEGY_THRESHOLD] == p["p_" + wf.STRATEGY_ONLY]).all()       # memes probabilites
    for n in (ho.V1, ho.RETAINED):
        t = manifest["thresholds"][n]["threshold"]
        assert (p["accepted_" + n] == (p["p_" + n] >= t)).all()
    assert p["accepted_" + wf.ALL_ACCEPT].all()
    if manifest["strategyOnlyCarryOver"]["allStrategiesAccepted"]:
        res = pd.read_csv(folder.parent / "test" / "results.csv")
        same = res[res.approach == wf.STRATEGY_ONLY].reset_index(drop=True)
        assert (same.acceptedShare == 1.0).all() and (same.delta == 0.0).all()
    # indicative : jamais dans une comparaison qui decide
    assert all(ho.STRATEGY_THRESHOLD not in (c["a"], c["b"]) for c in d["comparisons"])


def test_report_par_ensemble_avec_egalite_au_seuil():
    """Taux egal au seuil : strategie gardee ; taux qui baisse de 0,00002 entre 2019 et 2021 : gardee par ensemble,
    ecartee par le seuil numerique (cas d'EMA_CROSS)."""
    rates19 = {"EMA_CROSS": 0.3902439024390244, "MACD": 0.41, "RSI": 0.3902}
    accepted, absent = ho.strategy_set(rates19, 0.39, 0.3902439024390244)
    assert accepted == ["EMA_CROSS", "MACD"]                 # egalite comprise, RSI sous le seuil
    assert absent is False                                     # taux global sous le seuil
    assert ho.strategy_set(rates19, 0.3902439024390244, 0.3902439024390244)[1] is True
    rules = {"kind": "ensemble", "acceptedStrategies": accepted, "absentStrategyAccepted": absent,
             "knownStrategies": sorted(rates19), "threshold": None}
    signals = ["EMA_CROSS", "RSI", "MACD", "BOLLINGER"]        # BOLLINGER absente de l'entrainement 2019
    rates21 = {"EMA_CROSS": 0.3902205, "MACD": 0.42, "RSI": 0.40, "BOLLINGER": 0.6}
    p21 = np.array([rates21[k] for k in signals])
    assert ho.accepted_mask(rules, p21, signals).tolist() == [True, False, True, False]
    numeric = {"kind": "seuil", "threshold": 0.3902439024390244}
    assert ho.accepted_mask(numeric, p21, signals).tolist() == [False, True, True, True]
    assert ho.rule_text(rules) == "ensemble : EMA_CROSS MACD"


def test_les_mesures_avec_un_masque_sont_celles_de_la_phase_4():
    rng = np.random.default_rng(3)
    p, y, r = rng.random(200), rng.integers(0, 2, 200), rng.normal(0.01, 0.05, 200)
    for t in (None, 0.3, 0.7):
        expected, acc = wf.evaluate_fold(p, y, r, t)
        assert ho.fold_measures(p, y, r, acc) == expected


def test_sans_commit_le_test_ne_part_pas(frozen, inputs, tmp_path):
    folder, _, _ = frozen
    with pytest.raises(SystemExit, match="--commit est obligatoire"):
        ho.evaluate(inputs[0], copy_frozen(folder, tmp_path), extended="etendu", draws=DRAWS, log=lambda *_: None)


def test_le_commit_du_gel_est_verifie_avec_git(tmp_path):
    """Vrai depot git temporaire : message qui cite le manifeste, scripts identiques au commit (fins de ligne
    ignorees) ; sinon arret ou ecart signale."""
    repo = tmp_path / "depot"
    module = repo / "ai-services" / "module3"
    module.mkdir(parents=True)
    here = Path(ho.__file__).resolve().parent
    for f in ho.SCRIPTS:
        (module / f).write_bytes((here / f).read_bytes())

    def git(*args):
        return subprocess.run(["git", "-C", str(repo), "-c", "user.name=test", "-c", "user.email=test@example.invalid",
                               "-c", "core.autocrlf=false", *args], capture_output=True, check=True)

    git("init", "-q")
    git("add", ".")
    manifest_sha = "a" * 64
    git("commit", "-q", "-m", f"Module 3 IA phase 5 : gel des modeles avant le test (manifeste {manifest_sha})")
    info = ho.commit_info("HEAD", manifest_sha, module)
    assert len(info["commit"]) == 40 and info["manifestCited"]
    assert all(v["sameAsCommit"] for v in info["scripts"].values())
    # fins de ligne Windows sur le disque : meme empreinte
    f = module / "regimes.py"
    f.write_bytes(f.read_bytes().replace(b"\r\n", b"\n").replace(b"\n", b"\r\n"))
    assert ho.commit_info("HEAD", manifest_sha, module)["scripts"]["regimes.py"]["sameAsCommit"]
    # script modifie apres le commit : ecart signale
    f.write_bytes(f.read_bytes() + b"# ajout\r\n")
    assert not ho.commit_info("HEAD", manifest_sha, module)["scripts"]["regimes.py"]["sameAsCommit"]
    # commit qui ne cite pas le manifeste, ou commit inconnu : arret
    with pytest.raises(SystemExit, match="ne cite pas le manifeste"):
        ho.commit_info("HEAD", "b" * 64, module)
    with pytest.raises(SystemExit, match="a échoué"):
        ho.commit_info("0123456789abcdef", manifest_sha, module)


def test_la_regle_de_conclusion_donne_la_bonne_phrase():
    assert ho.conclusion(0.004, 0.001, ho.META_YES, ho.META_NO) == ho.META_YES
    assert ho.conclusion(0.004, -0.001, ho.META_YES, ho.META_NO) == ho.META_NO     # IC qui contient 0
    assert ho.conclusion(0.004, 0.0, ho.META_YES, ho.META_NO) == ho.META_NO        # borne basse nulle
    assert ho.conclusion(-0.002, 0.001, ho.META_YES, ho.META_NO) == ho.META_NO     # ecart moyen negatif
    assert ho.conclusion(0.0, 0.0, ho.REGIMES_YES, ho.REGIMES_NO) == ho.REGIMES_NO


def test_le_test_ne_lit_que_les_fichiers_figes(frozen, inputs, tmp_path, monkeypatch):
    """Toute fonction d'apprentissage remplacee par une erreur : le test tourne et donne les memes resultats."""
    folder, _, _ = frozen

    def forbidden(*args, **kwargs):
        raise AssertionError("apprentissage interdit pendant le test")

    for module, name in [(wf, "fit_model"), (wf, "fit_predict"), (wf, "fit_regimes"), (wf, "regime_features"),
                         (rg, "fit_regime_model"), (rg, "_fit_regime_model"), (rg, "fit_best"),
                         (rg, "regimes_for"), (ml, "choose_threshold")]:
        monkeypatch.setattr(module, name, forbidden)
    monkeypatch.setattr(wf.LogisticRegression, "fit", forbidden)
    monkeypatch.setattr(rg.GaussianHMM, "fit", forbidden)
    copy = copy_frozen(folder, tmp_path)
    run_evaluate(inputs[0], copy)
    for f in ("results.csv", "comparisons.csv", "predictions.csv", "report.html"):
        assert (copy.parent / "test" / f).read_bytes() == (folder.parent / "test" / f).read_bytes()


def test_une_empreinte_modifiee_arrete_le_test(frozen, inputs, tmp_path):
    folder, _, _ = frozen
    copy = copy_frozen(folder, tmp_path)
    card = copy / ho.RETAINED / "model_card.json"
    card.write_bytes(card.read_bytes().replace(b'"seed": 42', b'"seed": 43'))
    with pytest.raises(SystemExit, match="modifiés depuis le gel"):
        run_evaluate(inputs[0], copy)
    card.unlink()
    with pytest.raises(SystemExit, match="en plus ou en moins"):
        run_evaluate(inputs[0], copy)
    assert not (copy.parent / "test").exists()


def test_un_second_lancement_exige_controle_ou_relance(frozen, inputs, tmp_path, monkeypatch):
    folder, _, _ = frozen
    directory = inputs[0]
    with pytest.raises(SystemExit, match="jamais écrasé"):
        run_evaluate(directory, folder)
    with pytest.raises(SystemExit, match="déjà été lancé"):
        run_evaluate(directory, folder, tmp_path / "second")
    control = run_evaluate(directory, folder, tmp_path / "controle", controle=True)
    assert control["controlComparison"]["identical"], control["controlComparison"]
    # script modifie depuis le gel : seulement avec --relance, et la raison est notee
    monkeypatch.setattr(ho, "script_sha256", lambda *a: "0" * 64)
    with pytest.raises(SystemExit, match="--relance"):
        run_evaluate(directory, folder, tmp_path / "relance", controle=True)
    again = run_evaluate(directory, folder, tmp_path / "relance", relance="essai de relance")
    assert again["relance"]["reason"] == "essai de relance"
    assert "holdout.py" in again["relance"]["changedScripts"]
    assert again["thresholds"] == control["thresholds"]
