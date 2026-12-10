"""
Tests de holdout.py (phase 5), premiere partie : tirage et controles apres import, sur des barres et des fichiers
Yahoo SYNTHETIQUES generes ici (aucune donnee reelle).

Lancement :  python -m pytest tests/test_holdout.py -q
"""
import hashlib
import json

import numpy as np
import pandas as pd
import pytest

import holdout as ho
import regimes as rg

PRICE_COLUMNS = ["open", "high", "low", "close", "adj_open", "adj_high", "adj_low", "adj_close"]


def bars(symbol, start="2006-01-03", end="2021-06-30", price=50.0, volume=10_000_000, seed=0):
    """Barres au format de research_bar ; ajustees = brutes (ni dividende ni division)."""
    dates = pd.bdate_range(start, end)
    rng = np.random.default_rng(seed)
    close = price * np.exp(np.cumsum(rng.normal(0, 0.01, len(dates))))
    open_ = close * (1 + rng.normal(0, 0.002, len(dates)))
    high = np.maximum(open_, close) * 1.005
    low = np.minimum(open_, close) * 0.995
    return pd.DataFrame({"symbol": symbol, "date": dates, "open": open_, "high": high, "low": low, "close": close,
                         "volume": float(volume), "adj_open": open_, "adj_high": high, "adj_low": low,
                         "adj_close": close, "adj_volume": float(volume), "dividend": 0.0, "split_factor": 1.0})


def stamp(day):
    """Horodatage Yahoo d'une seance : 14 h 30 UTC, le meme jour a New York."""
    return int((pd.Timestamp(day).tz_localize("UTC") + pd.Timedelta(hours=14, minutes=30)).timestamp())


def yahoo_payload(one, close=None, adj=None, splits=()):
    """Reponse au format de l'API chart de Yahoo (« close » y est ajuste des divisions, pas des dividendes)."""
    close = one["close"] if close is None else close
    adj = one["adj_close"] if adj is None else adj
    return {"chart": {"result": [{
        "timestamp": [stamp(d) for d in one["date"]],
        "events": {"splits": {str(stamp(d)): {"date": stamp(d), "numerator": 1, "denominator": 4} for d in splits}},
        "indicators": {"quote": [{"close": [float(x) for x in close]}],
                       "adjclose": [{"adjclose": [float(x) for x in adj]}]}}]}}


def write_yahoo(directory, symbol, payload):
    path = directory / f"yahoo-{symbol}.json"
    path.write_text(json.dumps(payload), encoding="utf-8")
    return path


def yahoo_entry(tmp_path, symbol, payload):
    return ho.read_yahoo(write_yahoo(tmp_path, symbol, payload))


def days_by_class(check):
    out = {}
    for d in check["yahoo"]["days"]:
        out.setdefault(d["classification"], []).append(d["date"])
    return out


# ---------------------------------------------------------------- tirage et regles

def test_draw_is_reproducible():
    order = ho.draw()
    assert order[:4] == ["INTC", "MCD", "MO", "C"]
    assert len(order) == 21 and set(order) == set(ho.eligible_stocks())
    assert ho.draw_key("INTC") == hashlib.sha256(b"marketsim-m3-phase5-dow-2008-01-01:INTC").hexdigest()


def test_universe_and_substitute_groups():
    assert len(ho.check_universe()) == 22
    assert ho.substitute_group("EWZ", "international") == "international_emergents"
    assert ho.substitute_group("EWJ", "international") == "international_developpes"
    assert ho.substitute_group("DBA", "matieres_premieres") == "matieres_premieres"


def test_rule_texts_keep_the_first_version_and_say_when_the_precision_was_written():
    assert "seulement si une distribution n'est" in ho.SPINOFF_RULE
    assert "s'annule à la séance suivante est une erreur de données" in ho.SPINOFF_RULE
    assert "après avoir vu les prix" in ho.SPINOFF_RULE_NOTE
    assert "aucun résultat de stratégie" in ho.SPINOFF_RULE_NOTE
    assert "tout saut de plus de 1 %" in ho.SPINOFF_RULE_FIRST and ho.SPINOFF_RULE_FIRST != ho.SPINOFF_RULE
    assert any("2003-01-29" in n for n in ho.DATA_NOTES) and any("2014-06-13" in n for n in ho.DATA_NOTES)


# ---------------------------------------------------------------- controles simples

def test_liquidity_is_the_median_dollar_volume_of_2019_2020_only():
    one = bars("AAA")
    in_period = (one["date"] >= "2019-01-01") & (one["date"] <= "2020-12-31")
    one.loc[in_period, "volume"] = 10_000_100 / one.loc[in_period, "close"]
    one.loc[~in_period, "volume"] = 1.0                       # hors periode : sans effet
    check = ho.liquidity(one)
    assert check["passes"] and check["medianDollarVolume"] == pytest.approx(10_000_100)
    assert check["sessions"] == int(in_period.sum())
    one.loc[in_period, "volume"] *= 0.999
    assert not ho.liquidity(one)["passes"]


def test_listed_before_2008():
    assert ho.first_date_check(bars("AAA", start="2007-12-31"))["passes"]
    assert not ho.first_date_check(bars("AAA", start="2008-01-02"))["passes"]


def test_suspect_bars():
    one = bars("AAA")
    one.loc[100, ["open", "high", "low", "close"]] = one.loc[99, ["open", "high", "low", "close"]].values
    one.loc[200, ["open", "high", "low", "close"]] = one.loc[199, "close"]
    one.loc[300, "volume"] = 0.0
    found = ho.suspect_bars(one)
    assert found["copiedFromPreviousDay"] == [one.loc[100, "date"].strftime("%Y-%m-%d")]
    assert found["flatAtPreviousClose"] == [one.loc[200, "date"].strftime("%Y-%m-%d")]
    assert found["zeroVolumeDays"] == 1


def test_read_yahoo_uses_new_york_days_drops_empty_rows_and_duplicates(tmp_path):
    payload = {"chart": {"result": [{
        "timestamp": [stamp("2020-01-02"), stamp("2020-01-03"), stamp("2020-01-03") + 5 * 3600,
                      stamp("2020-01-06"), int(pd.Timestamp("2020-07-01 03:00", tz="UTC").timestamp())],
        "events": {"splits": {"x": {"date": stamp("2020-01-03")}}},
        "indicators": {"quote": [{"close": [10.0, 11.0, 11.5, None, 12.0]}],
                       "adjclose": [{"adjclose": [9.0, 10.0, 10.5, None, 11.0]}]}}]}}
    entry = yahoo_entry(tmp_path, "AAA", payload)
    table = entry["table"]
    assert [d.strftime("%Y-%m-%d") for d in table.index] == ["2020-01-02", "2020-01-03", "2020-06-30"]
    assert table.loc["2020-01-03", "close"] == 11.5                 # derniere valeur du jour gardee
    assert entry["splits"] == ["2020-01-03"]
    assert entry["sha256"] == hashlib.sha256((tmp_path / "yahoo-AAA.json").read_bytes()).hexdigest()


def test_mysql_reading_refuses_an_unsafe_symbol():
    with pytest.raises(ValueError):
        ho.read_bars_mysql(["SPY') OR 1=1; --"], mysql="absent.exe")


# ---------------------------------------------------------------- comparaison avec Yahoo

def test_one_day_error_is_kept_and_documented(tmp_path):
    one = bars("XYZ", seed=1)
    yahoo = yahoo_entry(tmp_path, "XYZ", yahoo_payload(one))
    bad = one.copy()
    bad.loc[1000, PRICE_COLUMNS] *= 0.96                         # erreur d'un jour chez Tiingo
    check = ho.check_instrument("XYZ", bad, yahoo, stock=True)
    found = days_by_class(check)
    day, next_day = (bad.loc[k, "date"].strftime("%Y-%m-%d") for k in (1000, 1001))
    assert found == {ho.ONE_DAY_ERROR: [day, next_day]}
    assert check["passes"] and not check["exclusionReasons"]


def test_unadjusted_distribution_replaces_the_stock(tmp_path):
    one = bars("XYZ", seed=2)
    after = np.arange(len(one)) >= 2000
    one.loc[after, PRICE_COLUMNS] *= 0.9                         # distribution de 10 % : le brut baisse
    yahoo_adj = one["close"] * np.where(after, 1.0, 0.9)          # Yahoo ajuste les cours d'avant ; Tiingo non
    yahoo = yahoo_entry(tmp_path, "XYZ", yahoo_payload(one, adj=yahoo_adj))
    check = ho.check_instrument("XYZ", one, yahoo, stock=True)
    day = one.loc[2000, "date"].strftime("%Y-%m-%d")
    assert days_by_class(check)[ho.NOT_ADJUSTED] == [day]
    assert not check["passes"] and ho.NOT_ADJUSTED in check["exclusionReasons"][0]


def test_extra_or_small_durable_shifts_are_documented_without_replacement(tmp_path):
    one = bars("XYZ", seed=3)
    before = np.arange(len(one)) < 2000
    yahoo = yahoo_entry(tmp_path, "XYZ", yahoo_payload(one))
    for factor, expected in [(0.97, ho.EXTRA_ADJUSTMENT), (0.985, ho.SMALL_SHIFT), (1.015, ho.SMALL_SHIFT)]:
        tiingo = one.copy()
        tiingo.loc[before, ["adj_open", "adj_high", "adj_low", "adj_close"]] *= factor   # ajustement different
        check = ho.check_instrument("XYZ", tiingo, yahoo, stock=True)
        assert days_by_class(check) == {expected: [one.loc[2000, "date"].strftime("%Y-%m-%d")]}
        assert check["passes"]


def test_reverse_split_dates_are_compared_with_yahoo(tmp_path):
    one = bars("UUU", seed=4)
    tiingo = one.copy()
    after = np.arange(len(one)) >= 1500
    tiingo.loc[after, ["open", "high", "low", "close"]] *= 4      # regroupement 1:4 : le brut est multiplie par 4
    tiingo.loc[1500, "split_factor"] = 0.25
    day = one.loc[1500, "date"]
    check = ho.check_instrument("UUU", tiingo, yahoo_entry(tmp_path, "UUU", yahoo_payload(one, splits=[day])))
    assert check["yahoo"]["splitDatesMatch"] and check["passes"]
    assert check["yahoo"]["days"][0]["classification"] == ho.NO_SHIFT
    assert check["yahoo"]["days"][0]["tiingoRawReturn"] > 2         # brut x 4, ajuste continu
    elsewhere = ho.check_instrument("UUU", tiingo, yahoo_entry(tmp_path, "UUU", yahoo_payload(
        one, splits=[one.loc[1400, "date"]])))
    assert not elsewhere["yahoo"]["splitDatesMatch"] and not elsewhere["passes"]
    assert elsewhere["toReview"] and not elsewhere["exclusionReasons"]


def test_extreme_moves_must_be_confirmed_by_yahoo(tmp_path):
    one = bars("XYZ", seed=5)
    one.loc[3000:, PRICE_COLUMNS] *= 0.7                         # vraie chute de 30 % chez les deux sources
    confirmed = ho.check_instrument("XYZ", one, yahoo_entry(tmp_path, "XYZ", yahoo_payload(one)))
    assert [m["confirmed"] for m in confirmed["extremeMoves"]] == [True] and confirmed["passes"]
    spike = bars("XYZ", seed=5)
    spike.loc[3000, PRICE_COLUMNS] *= 0.7                         # chute d'un jour absente chez Yahoo
    doubtful = ho.check_instrument("XYZ", spike, yahoo_entry(tmp_path, "XYZ", yahoo_payload(bars("XYZ", seed=5))))
    assert [m["confirmed"] for m in doubtful["extremeMoves"]] == [False, False]
    assert doubtful["toReview"] and not doubtful["exclusionReasons"] and not doubtful["passes"]


# ---------------------------------------------------------------- liste finale

UNIVERSE = {"matieres_premieres": [("AAA", "a", "a", "a"), ("BBB", "b", "b", "b")]}
SUBSTITUTES = {"matieres_premieres": [("SUB1", "s", "s", "s"), ("SUB2", "t", "t", "t")]}


def test_failing_etf_is_replaced_by_the_first_substitute_that_passes(tmp_path):
    table = pd.concat([bars("AAA", volume=10_000, seed=6), bars("BBB", seed=7), bars("SUB1", volume=10_000, seed=8),
                       bars("SUB2", seed=9)], ignore_index=True)
    yahoo = {s: yahoo_entry(tmp_path, s, yahoo_payload(table[table["symbol"] == s].reset_index(drop=True)))
             for s in ["SUB1", "SUB2"]}
    result = ho.select(table, yahoo, UNIVERSE, SUBSTITUTES, order=[], drawn=0, events={})
    assert result["final"] == ["SUB2", "BBB"] and result["complete"]
    assert [(e["symbol"], e["replacedBy"]) for e in result["exclusions"]] == [("SUB1", None), ("AAA", "SUB2")]
    assert all("liquidité" in e["reasons"][0] for e in result["exclusions"])


def test_missing_substitute_must_be_imported_first(tmp_path):
    table = pd.concat([bars("AAA", volume=10_000, seed=6), bars("BBB", seed=7), bars("SUB1", volume=10_000, seed=8)],
                      ignore_index=True)
    yahoo = {"SUB1": yahoo_entry(tmp_path, "SUB1", yahoo_payload(table[table["symbol"] == "SUB1"]
                                                                 .reset_index(drop=True)))}
    result = ho.select(table, yahoo, UNIVERSE, SUBSTITUTES, order=[], drawn=0, events={})
    assert result["missing"] == [{"symbol": "SUB2", "bars": False, "yahoo": False}]
    assert not result["complete"] and result["final"] == ["BBB"]


def test_stock_with_an_unadjusted_distribution_is_replaced_by_the_next_one_drawn(tmp_path):
    parts, yahoo = [], {}
    for k, s in enumerate(["S1", "S2", "S3"]):
        one = bars(s, seed=10 + k)
        adj = None
        if s == "S1":
            after = np.arange(len(one)) >= 2000
            one.loc[after, PRICE_COLUMNS] *= 0.9
            adj = one["close"] * np.where(after, 1.0, 0.9)
        parts.append(one)
        yahoo[s] = yahoo_entry(tmp_path, s, yahoo_payload(one, adj=adj))
    result = ho.select(pd.concat(parts, ignore_index=True), yahoo, {}, {}, order=["S1", "S2", "S3"], drawn=2,
                       events={"S1": [(parts[0].loc[2000, "date"].strftime("%Y-%m-%d"), "filiale")]})
    assert result["final"] == ["S2", "S3"] and result["complete"]
    assert [(e["symbol"], e["role"], e["replacedBy"]) for e in result["exclusions"]] == [("S1", "action tirée", "S3")]
    natures = result["checks"]["S1"]["yahoo"]["days"][0]["natures"]
    assert natures == ["saut", "scission"]                       # le jour de la scission est aussi un saut


# ---------------------------------------------------------------- sous-commande complete

def test_controls_command_on_the_real_universe_with_synthetic_prices(tmp_path, capsys):
    etfs = [s for group in ho.ETF_UNIVERSE.values() for s, *_ in group]
    parts = []
    for k, s in enumerate(etfs + ["DBB", "UNG"] + ho.draw()[:4]):
        parts.append(bars(s, seed=20 + k, volume=10_000 if s in ("DBA", "DBB") else 10_000_000))
    table = pd.concat(parts, ignore_index=True)
    csv_path = tmp_path / "barres.csv"
    csv_path.write_text(ho.bars_csv(table), encoding="utf-8")
    yahoo_dir = tmp_path / "yahoo"
    yahoo_dir.mkdir()
    for s in ["DBB", "UNG"] + ho.draw()[:4]:
        write_yahoo(yahoo_dir, s, yahoo_payload(table[table["symbol"] == s].reset_index(drop=True)))
    out = tmp_path / "controles"
    assert ho.main(["controles", "--bars-csv", str(csv_path), "--yahoo-dir", str(yahoo_dir), "--out", str(out)]) == 0

    doc = json.loads((out / "controles.json").read_text(encoding="utf-8"))
    expected = [("UNG" if s == "DBA" else s) for s in etfs] + ["INTC", "MCD", "MO", "C"]
    assert doc["result"]["final"] == expected and doc["result"]["complete"]
    assert [(e["symbol"], e["replacedBy"]) for e in doc["result"]["exclusions"]] == [("DBB", None), ("DBA", "UNG")]
    text = (out / "barres-controles.csv").read_text(encoding="utf-8")
    assert doc["inputs"]["bars"]["sha256"] == rg.sha256_lines(text)
    assert ho.bars_csv(ho.parse_bars(text)) == text              # relancer sur ce fichier redonne la meme empreinte
    assert doc["inputs"]["yahoo"]["yahoo-UNG.json"] == hashlib.sha256((yahoo_dir / "yahoo-UNG.json")
                                                                      .read_bytes()).hexdigest()
    assert doc["script"]["sha256"] == hashlib.sha256(open(ho.__file__, "rb").read()).hexdigest()
    assert doc["rules"]["spinoffRule"] == ho.SPINOFF_RULE and doc["dataNotes"] == ho.DATA_NOTES
    assert "Liste finale (26 / 26, complète)" in capsys.readouterr().out
    with pytest.raises(SystemExit):                              # jamais ecrase
        ho.main(["controles", "--bars-csv", str(csv_path), "--yahoo-dir", str(yahoo_dir), "--out", str(out)])
