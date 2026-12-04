"""
Fabrique le petit jeu de donnees SYNTHETIQUE des tests (aucune donnee reelle) : un CSV au format exact du back et
sa description JSON, avec l'empreinte calculee comme le back (lignes jointes par "\n").

Lancement (a refaire seulement si le format change) :  python tests/make_synthetic.py
"""
import hashlib
import json
from pathlib import Path

import numpy as np

HERE = Path(__file__).parent / "data"
NAME = "synthetic"
NUMERIC = ["rsi_14", "macd_hist_rel", "dist_sma_20", "dist_sma_50", "dist_sma_200", "vol_20", "vol_60", "ret_5",
           "ret_20", "ret_60", "drawdown_252", "bollinger_pos", "atr_14_pct", "close_location", "gap_open"]
CATEGORIES = ["ETF", "STOCK", "CRYPTO"]
STRATEGIES = ["SMA_CROSS", "EMA_CROSS", "RSI", "MACD", "BOLLINGER", "BUY_AND_HOLD"]
ONEHOT = [f"cat_{c.lower()}" for c in CATEGORIES] + [f"strat_{s.lower()}" for s in STRATEGIES]

# (bloc, nombre, premiere date de signal, pas en jours, symboles)
BLOCKS = [("TRAIN", 160, "2010-01-04", 17, ["AAA", "BBB"]), ("VALIDATION", 60, "2018-02-01", 17, ["AAA", "BBB"]),
          ("TEST", 60, "2021-02-01", 17, ["AAA", "BBB"]), ("UNSEEN_ASSET", 20, "2021-03-01", 30, ["BTC/USD"])]


def build():
    rng = np.random.default_rng(7)
    rows = []
    for block, n, start, step, symbols in BLOCKS:
        first = np.datetime64(start)
        for i in range(n):
            symbol = symbols[i % len(symbols)]
            strategy = ["RSI", "MACD", "SMA_CROSS", "BOLLINGER"][i % 4]
            signal = first + np.timedelta64(i * step, "D")
            entry = signal + np.timedelta64(1, "D")
            exit_ = entry + np.timedelta64(5, "D")
            x = rng.normal(size=len(NUMERIC))
            x[0] = 50 + 15 * x[0]                                   # RSI
            if block == "VALIDATION":
                x[1:] = x[1:] + 3.0                                 # medianes differentes de l'entrainement
            if block == "TRAIN" and i < 12:
                x[4] = np.nan                                       # SMA 200 : historique trop court
                x[10] = np.nan
            edge = 0.8 * (strategy == "RSI") - 0.6 * (strategy == "MACD") + 0.7 * np.nan_to_num(x[2])
            label = int(edge + rng.normal(scale=0.8) > 0)
            ret = (0.02 + 0.01 * rng.random()) if label else -(0.01 + 0.01 * rng.random())
            category = "CRYPTO" if symbol == "BTC/USD" else ("ETF" if symbol == "AAA" else "STOCK")
            onehot = [int(category == c) for c in CATEGORIES] + [int(strategy == s) for s in STRATEGIES]
            rows.append([f"{symbol}:{strategy}:{entry}", symbol, category, strategy, str(signal), str(entry),
                         str(exit_), block, repr(round(0.5 + 0.5 * rng.random(), 6))]
                        + ["" if np.isnan(v) else repr(round(float(v), 6)) for v in x]
                        + [str(v) for v in onehot] + [str(label), repr(round(ret, 6)), repr(round(ret * 10000, 2))])
    header = (["id", "symbol", "category", "strategy", "signal_date", "entry_date", "exit_date", "assignment",
               "weight"] + NUMERIC + ONEHOT + ["label", "return_rate", "pnl"])
    return [",".join(header)] + [",".join(r) for r in rows]


def main():
    HERE.mkdir(parents=True, exist_ok=True)
    lines = build()
    text = "\n".join(lines) + "\n"
    (HERE / f"research-dataset-{NAME}.csv").write_text(text, encoding="utf-8", newline="")
    variables = ([{"name": v, "kind": "numérique", "definition": "variable synthétique"} for v in NUMERIC]
                 + [{"name": v, "kind": "indicatrice 0/1", "definition": "indicatrice synthétique"} for v in ONEHOT])
    description = {"name": f"meta-labeling-{NAME}", "snapshotName": "synthetique", "snapshotSha256": "0" * 64,
                   "featureVersion": "m3-features-v1",
                   "datasetSha256": hashlib.sha256(text.encode("utf-8")).hexdigest(),
                   "csvFile": f"research-dataset-{NAME}.csv", "rows": len(lines) - 1, "columns": len(lines[0].split(",")),
                   "labeling": {"label": "synthétique"}, "split": {"note": "synthétique"},
                   "weights": "synthétique", "variables": variables}
    (HERE / f"research-dataset-{NAME}.json").write_text(json.dumps(description, ensure_ascii=False, indent=2),
                                                         encoding="utf-8")
    print(f"{len(lines) - 1} lignes écrites dans {HERE}")


if __name__ == "__main__":
    main()
