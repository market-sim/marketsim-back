"""
Tests du script de meta-labeling, sur le petit jeu SYNTHETIQUE de tests/data (aucune donnee reelle).

Lancement :  python -m pytest tests -q
"""
import hashlib
import json

import numpy as np
import pandas as pd
import pytest

import meta_labeling as ml
from conftest import NAME


def rewrite(data_dir, change):
    """Modifie le CSV avec change(df), puis met a jour l'empreinte de la description (comme un nouvel export)."""
    csv = data_dir / f"research-dataset-{NAME}.csv"
    df = pd.read_csv(csv, dtype=str, keep_default_na=False)
    change(df)
    text = "\n".join([",".join(df.columns)] + [",".join(row) for row in df.astype(str).values.tolist()]) + "\n"
    csv.write_text(text, encoding="utf-8", newline="")
    desc_path = data_dir / f"research-dataset-{NAME}.json"
    desc = json.loads(desc_path.read_text(encoding="utf-8"))
    desc["datasetSha256"] = hashlib.sha256(text.encode("utf-8")).hexdigest()
    desc_path.write_text(json.dumps(desc, ensure_ascii=False), encoding="utf-8")


# ----- donnees -----

def test_l_empreinte_du_jeu_est_verifiee(data_dir):
    df, desc, digest = ml.load(data_dir, NAME)
    assert digest == desc["datasetSha256"] and len(df) == desc["rows"] == 300
    csv = data_dir / f"research-dataset-{NAME}.csv"
    csv.write_text(csv.read_text(encoding="utf-8").replace(",0.5", ",0.6", 1), encoding="utf-8", newline="")
    with pytest.raises(SystemExit):
        ml.load(data_dir, NAME)


def test_les_blocs_sont_dans_l_ordre_chronologique(data_dir):
    df, _, _ = ml.load(data_dir, NAME)
    checks = ml.check_blocks(df)
    assert [c["ok"] for c in checks] == [True, True, True]
    assert checks[0]["lastSignal"] < checks[0]["firstSignalNext"]


def test_des_dates_melangees_arretent_le_script(data_dir):
    def move_one_train_row_into_2019(df):
        i = df.index[df.assignment == "TRAIN"][0]
        df.loc[i, ["signal_date", "entry_date", "exit_date"]] = ["2019-06-03", "2019-06-04", "2019-06-10"]
    rewrite(data_dir, move_one_train_row_into_2019)
    df, _, _ = ml.load(data_dir, NAME)
    with pytest.raises(SystemExit):
        ml.check_blocks(df)


# ----- seuil -----

def test_le_seuil_ne_depend_que_de_la_validation(data_dir, tmp_path_factory):
    reference = ml.run(data_dir, NAME)

    other = tmp_path_factory.mktemp("test_modifie")
    for f in data_dir.iterdir():
        other.joinpath(f.name).write_bytes(f.read_bytes())

    def scramble_test_block(df):
        test = df.assignment == "TEST"
        df.loc[test, "label"] = (1 - df.loc[test, "label"].astype(int)).astype(str)
        df.loc[test, "return_rate"] = (-df.loc[test, "return_rate"].astype(float)).map(repr)
    rewrite(other, scramble_test_block)
    changed = ml.run(other, NAME)

    assert changed["thresholds"] == reference["thresholds"]
    # le test, lui, a bien change (le controle n'est pas vide)
    assert changed["results"]["Random Forest"]["TEST"] != reference["results"]["Random Forest"]["TEST"]


def test_choose_threshold_garde_au_moins_30_pour_cent_et_maximise_le_rendement():
    p = np.array([0.9, 0.8, 0.7, 0.6, 0.5, 0.4, 0.3, 0.2, 0.1, 0.05])
    r = np.array([0.50, -0.1, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02])
    t = ml.choose_threshold(p, r)
    # seuil 0,9 : 10 % acceptes, refuse ; 0,7 : 3 trades (30 %), moyenne (0,5 - 0,1 + 0,02) / 3 = 0,14 : le meilleur
    assert t["threshold"] == 0.7
    assert t["acceptedShare"] == pytest.approx(0.3)
    assert t["meanReturn"] == pytest.approx(0.14)


# ----- valeurs vides -----

def test_les_valeurs_vides_sont_remplacees_par_les_medianes_de_l_entrainement(data_dir):
    df, desc, _ = ml.load(data_dir, NAME)
    parts, features = ml.prepare(df, desc)
    _, _, lr, _ = ml.fit_models(parts["TRAIN"], features)
    imputer = lr.named_steps["imputer"]
    train_medians = parts["TRAIN"][features].median().to_numpy()      # pandas ignore les valeurs vides
    assert np.allclose(imputer.statistics_, train_medians)
    all_medians = df[df.assignment != "UNSEEN_ASSET"][features].median().to_numpy()
    assert not np.allclose(imputer.statistics_, all_medians), "la validation (decalee de +3) n'est pas prise en compte"
    # une colonne « valeur absente » pour chaque variable qui a des vides a l'entrainement
    with_missing = [i for i, f in enumerate(features) if parts["TRAIN"][f].isna().any()]
    assert list(imputer.indicator_.features_) == with_missing


# ----- reproductibilite -----

def test_meme_graine_memes_metriques(data_dir):
    first = json.dumps(ml.build_metrics(ml.run(data_dir, NAME), "date fixe"), ensure_ascii=False)
    second = json.dumps(ml.build_metrics(ml.run(data_dir, NAME), "date fixe"), ensure_ascii=False)
    assert first == second


# ----- reference « strategie seule » -----

def test_la_reference_strategie_seule_est_juste_sur_un_cas_calcule_a_la_main():
    train = pd.DataFrame({
        "strategy": ["RSI"] * 4 + ["MACD"] * 4,
        "label": [1, 1, 1, 0, 1, 0, 0, 0],
        "weight": [1.0] * 8,
        "x": [0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8],
    })
    rates, overall, lr, rf = ml.fit_models(train, ["x"])
    assert rates == {"RSI": 0.75, "MACD": 0.25}
    assert overall == 0.5
    other = pd.DataFrame({"strategy": ["RSI", "MACD", "SMA_CROSS"], "x": [0.1, 0.2, 0.3]})
    s = ml.scores(other, ["x"], rates, overall, lr, rf)
    # SMA_CROSS absente de l'entrainement : taux global
    assert s["Stratégie seule"].tolist() == [0.75, 0.25, 0.5]
    assert s["Tout accepter"].tolist() == [0.5, 0.5, 0.5]
