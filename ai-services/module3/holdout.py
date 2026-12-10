"""
MarketSim AI, module 3 : phase 5, test propre du meta-labeling sur des instruments jamais vus.

1. Les instruments du test, fixes AVANT tout import (regles de choix, liste, remplacants, tirage des actions), puis
   les controles apres import (liquidite, date de cotation, divisions, scissions, barres suspectes), qui donnent la
   liste finale. Ces controles ne lisent que des prix et des volumes, jamais un resultat de strategie.
2. Le GEL (freeze) : modeles, seuils et HMM appris sur les 13 pilotes (trades fermes avant 2021) et les prix d'avant
   2021, ecrits dans un dossier jamais ecrase, avec un manifeste d'empreintes. Le gel ne lit aucune ligne du test : il
   ne recoit pas le jeu de donnees d'etendu-v1, et les prix sont coupes au 2020-12-31 a la lecture.
3. Le TEST (evaluate) : il verifie le manifeste, charge les fichiers figes (aucun apprentissage), puis mesure une
   seule fois les approches sur les instruments jamais vus. Toute relance exige --relance "raison".

Lancement (environnement .venv-m3, sans -I) :
    python holdout.py tirage
    python holdout.py yahoo --out C:/Users/Acer/marketsim-research/phase5-yahoo INTC MCD MO C DBB UNG
    python holdout.py controles --yahoo-dir C:/Users/Acer/marketsim-research/phase5-yahoo \\
        --out C:/Users/Acer/marketsim-research/test-etendu-v1/controles-final
    python holdout.py freeze --data-dir C:/Users/Acer/marketsim-research \\
        --controls C:/Users/Acer/marketsim-research/test-etendu-v1/controles-final/controles.json \\
        --phase4 C:/Users/Acer/marketsim-research/walkforward-pilote-v1 \\
        --out C:/Users/Acer/marketsim-research/test-etendu-v1/frozen
    python holdout.py evaluate --data-dir C:/Users/Acer/marketsim-research \\
        --frozen C:/Users/Acer/marketsim-research/test-etendu-v1/frozen
"""
import os

# Un seul coeur pour BLAS et OpenMP, AVANT tout import qui charge numpy (meme raison que regimes.py et walk_forward.py).
for _variable in ("OPENBLAS_NUM_THREADS", "OMP_NUM_THREADS", "MKL_NUM_THREADS"):
    os.environ[_variable] = "1"

import argparse  # noqa: E402
import csv  # noqa: E402
import datetime  # noqa: E402
import hashlib  # noqa: E402
import html as html_lib  # noqa: E402
import io  # noqa: E402
import json  # noqa: E402
import platform  # noqa: E402
import re  # noqa: E402
import subprocess  # noqa: E402
import sys  # noqa: E402
import urllib.request  # noqa: E402
from pathlib import Path  # noqa: E402

import joblib  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
from threadpoolctl import threadpool_limits  # noqa: E402

import meta_labeling as ml  # noqa: E402  (regle du seuil, formats)
import regimes as rg  # noqa: E402  (empreinte des fichiers, comme le back)
import walk_forward as wf  # noqa: E402  (console, versions)

# ===================== choix des instruments (fixe le 2026-12-09, avant le tirage et l'import) =====================

SELECTION_CRITERIA = [
    "absent de pilote-v1",
    "pas quasi identique à un pilote : même indice ou même sous-jacent, version à levier ou inverse, ou grand indice "
    "américain large (S&P 500, Russell 1000 ou 3000, marché total, Dow Jones, Nasdaq), déjà couvert par SPY et QQQ",
    "coté avant le 2008-01-01 (vérifié sur la première barre importée)",
    "liquide : volume médian en dollars (clôture brute × volume brut) d'au moins 10 M$ par séance en 2019-2020",
    "disponible chez Tiingo, route actions et ETF ; aucune cryptomonnaie",
    "quotas : 9 secteurs, 6 international, 4 obligations, 3 matières premières, 4 actions",
    "règle commune quand elle s'applique : le plus ancien ETF encore coté de son segment",
]

# Classe -> [(symbole, nom, ce que l'instrument represente, raison du choix)]
ETF_UNIVERSE = {
    "secteurs": [
        ("XLB", "Materials Select Sector SPDR Fund", "Matériaux (secteur du S&P 500)", "SPDR sectoriel d'origine (1998)"),
        ("XLE", "Energy Select Sector SPDR Fund", "Énergie (secteur du S&P 500)", "SPDR sectoriel d'origine (1998) ; contient XOM"),
        ("XLF", "Financial Select Sector SPDR Fund", "Finance (secteur du S&P 500)", "SPDR sectoriel d'origine (1998) ; contient JPM"),
        ("XLI", "Industrial Select Sector SPDR Fund", "Industrie (secteur du S&P 500)", "SPDR sectoriel d'origine (1998)"),
        ("XLK", "Technology Select Sector SPDR Fund", "Technologie (secteur du S&P 500)", "SPDR sectoriel d'origine (1998) ; contient AAPL et MSFT"),
        ("XLP", "Consumer Staples Select Sector SPDR Fund", "Consommation de base (secteur du S&P 500)", "SPDR sectoriel d'origine (1998)"),
        ("XLU", "Utilities Select Sector SPDR Fund", "Services publics (secteur du S&P 500)", "SPDR sectoriel d'origine (1998)"),
        ("XLV", "Health Care Select Sector SPDR Fund", "Santé (secteur du S&P 500)", "SPDR sectoriel d'origine (1998) ; contient JNJ"),
        ("XLY", "Consumer Discretionary Select Sector SPDR Fund", "Consommation discrétionnaire (secteur du S&P 500)", "SPDR sectoriel d'origine (1998)"),
    ],
    "international": [
        ("EWJ", "iShares MSCI Japan ETF", "Actions japonaises", "G7 hors États-Unis, zone yen ; ETF pays d'origine (1996)"),
        ("EWG", "iShares MSCI Germany ETF", "Actions allemandes", "G7 hors États-Unis, zone euro (première économie) ; ETF pays d'origine (1996)"),
        ("EWU", "iShares MSCI United Kingdom ETF", "Actions britanniques", "G7 hors États-Unis, zone livre ; ETF pays d'origine (1996)"),
        ("EWC", "iShares MSCI Canada ETF", "Actions canadiennes", "G7 hors États-Unis, zone dollar canadien ; ETF pays d'origine (1996)"),
        ("FXI", "iShares China Large-Cap ETF", "Grandes capitalisations chinoises", "première économie émergente en 2007 ; plus ancien ETF Chine (2004) ; partie d'EEM"),
        ("EWZ", "iShares MSCI Brazil ETF", "Actions brésiliennes", "deuxième économie émergente en 2007 ; plus ancien ETF Brésil (2000) ; partie d'EEM"),
    ],
    "obligations": [
        ("IEF", "iShares 7-10 Year Treasury Bond ETF", "Obligations du Trésor américain à 7-10 ans", "Trésor à moyen terme (TLT : long terme) ; plus ancien du segment (2002)"),
        ("LQD", "iShares iBoxx $ Investment Grade Corporate Bond ETF", "Obligations d'entreprises de qualité", "plus ancien du segment (2002)"),
        ("HYG", "iShares iBoxx $ High Yield Corporate Bond ETF", "Obligations d'entreprises à haut rendement", "plus ancien du segment (2007)"),
        ("TIP", "iShares TIPS Bond ETF", "Obligations du Trésor indexées sur l'inflation", "plus ancien du segment (2003)"),
    ],
    "matieres_premieres": [
        ("SLV", "iShares Silver Trust", "Argent", "plus ancien ETF argent (2006) ; corrélé à GLD"),
        ("USO", "United States Oil Fund", "Pétrole WTI (contrats à terme)", "plus ancien ETF pétrole (2006) ; regroupement 1:8 et changement de contrats en 2020"),
        ("DBA", "Invesco DB Agriculture Fund", "Matières premières agricoles (contrats à terme)", "plus ancien ETF agriculture (2007) ; même famille d'indices que DBC"),
    ],
}

# Remplacants fixes d'avance, utilises dans l'ordre si un instrument de la classe echoue a un controle.
ETF_SUBSTITUTES = {
    "secteurs": [("IYR", "iShares U.S. Real Estate ETF", "Immobilier américain", "immobilier, absent des 9 SPDR d'origine (2000)")],
    "international_developpes": [("EWA", "iShares MSCI Australia ETF", "Actions australiennes", "zone dollar australien (1996)")],
    "international_emergents": [
        ("EWY", "iShares MSCI South Korea ETF", "Actions sud-coréennes", "émergent, ETF de 2000"),
        ("EWT", "iShares MSCI Taiwan ETF", "Actions taïwanaises", "émergent, ETF de 2000"),
    ],
    "obligations": [
        ("EMB", "iShares J.P. Morgan USD Emerging Markets Bond ETF", "Obligations émergentes en dollars", "décembre 2007"),
        ("AGG", "iShares Core U.S. Aggregate Bond ETF", "Marché obligataire américain agrégé", "2003"),
    ],
    "matieres_premieres": [
        ("DBB", "Invesco DB Base Metals Fund", "Métaux industriels (contrats à terme)", "2007"),
        ("UNG", "United States Natural Gas Fund", "Gaz naturel (contrats à terme)", "2007"),
    ],
}

# ----- actions : tirage reproductible -----

DRAW_SEED = "marketsim-m3-phase5-dow-2008-01-01"     # graine fixee avant le tirage
DRAWN = 4

# Dow Jones Industrial Average au 2008-01-01 : composition en vigueur du 2005-11-21 au 2008-02-19.
# Source SECONDAIRE : Wikipedia, « Historical components of the Dow Jones Industrial Average », revision 1385184581
# (https://en.wikipedia.org/w/index.php?title=Historical_components_of_the_Dow_Jones_Industrial_Average&oldid=1385184581),
# section « November 21, 2005 » ; changements de 2004 et de 2008 sources dans la page par CNN (2004-04-01, 2008-02-11).
DOW_SOURCE = ("Wikipedia (source secondaire), « Historical components of the Dow Jones Industrial Average », "
              "révision 1385184581, section « November 21, 2005 »")
DOW_2008 = ["MMM", "AA", "MO", "AXP", "AIG", "T", "BA", "CAT", "C", "KO",
            "DD", "XOM", "GE", "GM", "HPQ", "HD", "HON", "INTC", "IBM", "JNJ",
            "JPM", "MCD", "MRK", "MSFT", "PFE", "PG", "UTX", "VZ", "WMT", "DIS"]

PILOTS = {"XOM", "JNJ", "JPM", "MSFT"}            # deja dans pilote-v1 (AAPL n'etait pas dans le Dow en 2008)

# Motif d'exclusion : ticker reattribue (il a designe une autre societe depuis le 2000-01-03, debut des donnees) ou
# change (la societe ne cote plus sous ce ticker aujourd'hui). Une scission seule n'est PAS un motif d'exclusion.
TICKER_RULE = ("ticker réattribué (il a désigné une autre société depuis le 2000-01-03, début des données) ou changé "
               "(la société ne cote plus sous ce ticker aujourd'hui) ; une scission seule n'est pas un motif")
TICKER_EXCLUDED = {
    "GM": "réattribué : ticker de General Motors Corporation (faillite en 2009), repris par la nouvelle General Motors en 2010",
    "AA": "réattribué : ticker d'Alcoa Inc. jusqu'en 2016, repris par la nouvelle Alcoa Corporation",
    "DD": "réattribué : ticker d'E.I. du Pont de Nemours ; il désigne DuPont de Nemours, Inc. (ex-DowDuPont) depuis 2019",
    "UTX": "changé : United Technologies cote sous RTX depuis 2020",
    "T": "réattribué : ticker d'AT&T Corp. jusqu'en 2005, repris par SBC Communications (AT&T Inc.)",
}


def eligible_stocks():
    names = sorted(set(DOW_2008) - PILOTS - set(TICKER_EXCLUDED))
    assert len(DOW_2008) == 30 and len(set(DOW_2008)) == 30
    assert PILOTS <= set(DOW_2008) and set(TICKER_EXCLUDED) <= set(DOW_2008)
    assert len(names) == 21
    return names


def draw_key(ticker, seed=DRAW_SEED):
    """Empreinte SHA-256 de « graine:ticker » : n'importe qui peut la recalculer, quelle que soit la version de Python."""
    return hashlib.sha256(f"{seed}:{ticker}".encode("utf-8")).hexdigest()


def draw(seed=DRAW_SEED):
    """Ordre du tirage : les DRAWN premiers sont retenus, les suivants sont les remplacants, dans l'ordre."""
    return sorted(eligible_stocks(), key=lambda t: draw_key(t, seed))


# ----- controles apres import (prix et volumes seulement, jamais un resultat de strategie) -----

LIQUIDITY_MIN_DOLLARS = 10_000_000          # volume median en dollars par seance
LIQUIDITY_PERIOD = ("2019-01-01", "2020-12-31")

LISTED_BEFORE = "2008-01-01"               # premiere barre importee strictement avant cette date

# Premiere version de la regle des scissions, ecrite le 2026-12-09 avant le tirage. Remplacee le 2026-12-10 par
# SPINOFF_RULE (voir SPINOFF_RULE_NOTE) ; gardee pour le rapport.
SPINOFF_RULE_FIRST = (
    "Pour chacune des 4 actions retenues, après l'import : à chaque scission ou distribution d'une filiale (liste "
    "ci-dessous), on prend dans les 3 séances autour de la date la séance de plus forte baisse brute chez Tiingo. "
    "On y compare le rendement ajusté Tiingo au rendement ajusté Yahoo (même source que le module 6, lu sans rien "
    "écrire) et à celui de SPY. La baisse est « non ajustée chez Tiingo » si le rendement ajusté Tiingo est inférieur "
    "de plus de 2 points à celui de Yahoo, ou s'il est inférieur à −5 % et à celui de SPY de plus de 5 points alors "
    "que Tiingo n'enregistre ce jour-là aucun ajustement de plus de 1 %. Sont aussi contrôlés tous les jours où "
    "Tiingo ou Yahoo enregistre un facteur de division différent de 1, et tout saut de plus de 1 % du rapport des "
    "clôtures ajustées Tiingo / Yahoo d'une séance à la suivante. Une baisse non ajustée chez Tiingo : l'action est "
    "remplacée par la suivante du tirage, sans correction à la main.")
SPINOFF_TOLERANCE = 0.02
SPINOFF_DROP = -0.05
SPINOFF_MARKET_GAP = 0.05
SPINOFF_MIN_ADJUSTMENT = 0.01
RATIO_JUMP = 0.01
SPINOFF_WINDOW = 1                          # seances de part et d'autre de la date annoncee

# Regle en vigueur (2026-12-10). Les seuils DURABLE_SHIFT, DURABLE_WINDOW et REVERTED la mettent en oeuvre.
SPINOFF_RULE = (
    "Pour chacune des 4 actions retenues, après l'import, on compare les clôtures ajustées Tiingo à celles de Yahoo "
    "(même source que le module 6, lue sans rien écrire). Sont examinés : chaque scission ou distribution d'une "
    "filiale de la liste ci-dessous (séance de plus forte baisse brute chez Tiingo dans les 3 séances autour de la "
    "date), chaque jour où Tiingo ou Yahoo enregistre un facteur de division différent de 1, et tout saut de plus de "
    "1 % du rapport des clôtures ajustées Tiingo / Yahoo d'une séance à la suivante. Pour chacun, décalage durable du "
    "rapport = médiane des 20 séances qui suivent le jour / médiane des 20 séances qui précèdent la veille − 1. "
    "L'action est remplacée par la suivante du tirage, sans correction à la main, seulement si une distribution n'est "
    "pas ajustée chez Tiingo, c'est-à-dire un décalage durable du rapport de moins de −2 % (les cours d'avant restent "
    "trop hauts chez Tiingo). Un saut d'un jour qui s'annule à la séance suivante est une erreur de données : il est "
    "gardé tel quel et documenté, comme tout décalage durable plus petit ou dans l'autre sens (ajustement en plus "
    "chez Tiingo).")
SPINOFF_RULE_NOTE = (
    "Précision écrite le 2026-12-10, après avoir vu les prix des 4 actions (contrôles de l'étape 2), mais aucun "
    "résultat de stratégie. La première version remplaçait aussi une action pour un saut d'un jour qui s'annule : elle "
    "aurait écarté INTC et MO pour des erreurs de données sans rapport avec une distribution (barre recopiée du "
    "2003-01-29, barre plate d'INTC du 2014-06-13). Le seuil de −2 % et le sens (seule une baisse durable du rapport "
    "est un ajustement manquant chez Tiingo) ont été choisis en même temps.")
DURABLE_SHIFT = SPINOFF_TOLERANCE           # 2 % : decalage durable du rapport Tiingo / Yahoo
DURABLE_WINDOW = 20                         # seances de chaque cote pour les medianes
REVERTED = 0.005                            # un saut « s'annule » si le rapport revient a 0,5 % pres de son niveau
EXTREME_MOVE = 0.25                         # variation extreme, meme seuil que le rapport de qualite du back

# Classes de remplacants : les ETF internationaux d'origine sont developpes ou emergents.
SUBSTITUTE_GROUP = {"EWJ": "international_developpes", "EWG": "international_developpes",
                    "EWU": "international_developpes", "EWC": "international_developpes",
                    "FXI": "international_emergents", "EWZ": "international_emergents"}

# Anomalies des donnees Tiingo constatees aux controles de l'etape 2 (2026-12-10), sur les prix seulement.
# Rien n'est corrige : les barres restent telles quelles en base et dans les instantanes.
DATA_NOTES = [
    "2003-01-29 : chez Tiingo, la barre est une copie de celle du 2003-01-28 (ouverture, plus haut, plus bas et "
    "clôture identiques, volume différent) pour 17 des 29 instruments cotés ce jour-là, dont 6 pilotes (AAPL, IWM, "
    "JNJ, JPM, TLT, XOM) et les 4 actions du test. Yahoo a les vrais cours, avec le même volume (vérifié sur INTC, "
    "MCD, MO et C). MSFT, QQQ, SPY et les 9 SPDR sectoriels ne sont pas touchés. L'anomalie de TLT notée le "
    "2026-12-03 n'était donc pas isolée.",
    "Copies de la barre de la veille en 2014 : 2014-07-18 (EWG, FXI, USO), 2014-08-04 (EWC), 2014-08-19 (EWG, EWU, "
    "LQD et le pilote DBC). Non comparées à Yahoo.",
    "INTC, 2014-06-13 : barre plate chez Tiingo (ouverture, plus haut, plus bas et clôture à 27,96, la clôture de la "
    "veille, avec le vrai volume de 122 millions d'actions) ; clôture Yahoo : 29,87. Le saut s'annule à la séance "
    "suivante.",
    "MCD, 2000-09-13 : dividende de 0,46875 $ chez Tiingo, absent chez Yahoo (les deux ont 0,215 $ le 2000-11-13 et "
    "0,225 $ le 2001-11-13). C'est un ajustement en plus : les cours ajustés d'avant cette date sont 1,7 % plus bas "
    "chez Tiingo. Cause non vérifiée.",
    "Premières années d'EWZ (2000-2001 : 33 jours sans volume, 22 barres identiques à la veille) et d'EWC (2000-2002 : "
    "6 jours sans volume) : ETF peu échangés à leurs débuts.",
    "Rien n'est corrigé (même décision que pour TLT le 2026-12-03).",
]
# Note ajoutee au gel (2026-12-10, lue en base, prix seulement), gardee hors de DATA_NOTES : controles.json recopie
# DATA_NOTES, et il doit rester identique au premier lancement hors date et empreinte du script.
FREEZE_DATA_NOTES = [
    "UNG, du 2013-05-31 au 2013-06-04 : trois clôtures brutes identiques (21,31), avec ouverture, plus haut, plus bas "
    "et volume différents : probablement de vraies séances, comme les cas relevés sur les pilotes (DBC, EEM, JNJ, "
    "QQQ). Rien n'est corrigé.",
]

# Scissions et distributions d'une filiale aux actionnaires (au prorata) depuis 2000, pour les 21 actions eligibles.
# Liste etablie de memoire (dates approximatives : d'ou la fenetre et les controles automatiques ci-dessus) ; les
# echanges d'actions sur offre (Synchrony, Zoetis, Chipotle, Folgers...) ne baissent pas le cours et n'y sont pas.
SPINOFF_EVENTS = {
    "MMM": [("2024-04-01", "Solventum")],
    "MO": [("2007-04-02", "Kraft Foods"), ("2008-03-31", "Philip Morris International")],
    "AXP": [("2005-10-03", "Ameriprise Financial")],
    "AIG": [("2011-01-19", "bons de souscription distribués aux actionnaires")],
    "BA": [], "CAT": [], "KO": [], "HD": [], "INTC": [], "MCD": [], "PG": [], "WMT": [], "DIS": [],
    "C": [("2002-08-21", "Travelers Property Casualty")],
    "GE": [("2023-01-04", "GE HealthCare"), ("2024-04-02", "GE Vernova")],
    "HPQ": [("2000-06-05", "Agilent Technologies"), ("2015-11-02", "Hewlett Packard Enterprise")],
    "HON": [("2018-10-01", "Garrett Motion"), ("2018-10-29", "Resideo"), ("2025-10-30", "Solstice Advanced Materials")],
    "IBM": [("2021-11-04", "Kyndryl")],
    "MRK": [("2003-08-20", "Medco Health Solutions"), ("2021-06-03", "Organon")],
    "PFE": [("2020-11-17", "Upjohn (Viatris)")],
    "VZ": [("2006-11-20", "Idearc"), ("2008-04-01", "activité de lignes fixes du nord-est (FairPoint)")],
}


def check_universe():
    """Controles de coherence de la liste, sans aucune donnee."""
    pilot = {"SPY", "QQQ", "IWM", "EEM", "TLT", "GLD", "DBC", "FXE", "AAPL", "MSFT", "JPM", "XOM", "JNJ", "BTC/USD"}
    etfs = [s for group in ETF_UNIVERSE.values() for s, *_ in group]
    subs = [s for group in ETF_SUBSTITUTES.values() for s, *_ in group]
    assert len(etfs) == 22 and len(set(etfs)) == 22
    candidates = set(etfs) | set(subs) | (set(DOW_2008) - PILOTS)
    assert not candidates & pilot
    assert not set(etfs) & set(subs)
    assert set(SPINOFF_EVENTS) == set(eligible_stocks())
    for etf_class, group in ETF_UNIVERSE.items():
        for symbol, *_ in group:
            assert substitute_group(symbol, etf_class) in ETF_SUBSTITUTES
    return etfs


def substitute_group(symbol, etf_class):
    """Classe de remplacants d'un ETF d'origine."""
    return SUBSTITUTE_GROUP.get(symbol, etf_class)


def print_draw():
    order = draw()
    print(f"graine : {DRAW_SEED}")
    print(f"éligibles : {len(order)} ({', '.join(eligible_stocks())})")
    for rank, ticker in enumerate(order, start=1):
        print(f"{rank:2d}  {ticker:5s}  {draw_key(ticker)}  {'RETENUE' if rank <= DRAWN else 'remplaçant'}")


# ===================== controles apres import (prix et volumes seulement) =====================

BAR_COLUMNS = ["symbol", "date", "open", "high", "low", "close", "volume", "adj_open", "adj_high", "adj_low",
               "adj_close", "adj_volume", "dividend", "split_factor"]
SYMBOL_PATTERN = re.compile(r"^[A-Z][A-Z./]{0,15}$")
MYSQL = r"C:\xampp\mysql\bin\mysql.exe"
YAHOO_URL = ("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?period1=946684800&period2=1796256000"
             "&interval=1d&includeAdjustedClose=true&events=div%2Csplit")
YAHOO_AGENT = "Mozilla/5.0 (MarketSim AI educational simulator)"

NOT_ADJUSTED = "distribution non ajustée chez Tiingo"
EXTRA_ADJUSTMENT = "ajustement en plus chez Tiingo"
ONE_DAY_ERROR = "erreur d'un jour, qui s'annule à la séance suivante"
SMALL_SHIFT = "petit décalage durable, sous le seuil"
NO_SHIFT = "sans décalage durable"
NOT_MEASURABLE = "non mesurable (début ou fin de série)"


def candidate_symbols():
    """Tous les instruments que les controles peuvent lire : ETF d'origine, remplacants, actions eligibles."""
    etfs = [s for group in ETF_UNIVERSE.values() for s, *_ in group]
    subs = [s for group in ETF_SUBSTITUTES.values() for s, *_ in group]
    return etfs + subs + draw()


def read_bars_mysql(symbols, mysql=MYSQL, user="root", database="marketsim_db"):
    """Lecture seule de research_bar par le client MySQL (une requete SELECT, aucune ecriture)."""
    for s in symbols:
        if not SYMBOL_PATTERN.match(s):
            raise ValueError(f"symbole refusé : {s!r}")
    query = ("SELECT i.symbol, b.bar_date AS date, b.open_price AS open, b.high_price AS high, b.low_price AS low, "
             "b.close_price AS close, b.volume, b.adj_open, b.adj_high, b.adj_low, b.adj_close, b.adj_volume, "
             "b.dividend_cash AS dividend, b.split_factor FROM research_bar b JOIN research_instrument i "
             "ON i.id = b.instrument_id WHERE i.symbol IN (" + ",".join(f"'{s}'" for s in symbols) + ") "
             "ORDER BY i.symbol, b.bar_date")
    out = subprocess.run([mysql, "-u", user, database, "-B", "-e", query], capture_output=True, text=True,
                         check=True).stdout
    return parse_bars(out, sep="\t")


def parse_bars(text, sep=","):
    bars = pd.read_csv(io.StringIO(text), sep=sep, na_values=["NULL"], keep_default_na=True)
    bars = bars[BAR_COLUMNS]
    bars["date"] = pd.to_datetime(bars["date"])
    return bars.sort_values(["symbol", "date"], kind="mergesort").reset_index(drop=True)


def bars_csv(bars):
    """Texte CSV des barres lues (enregistre a cote du resultat : les controles se relancent a l'identique)."""
    return bars[BAR_COLUMNS].to_csv(index=False, lineterminator="\n", date_format="%Y-%m-%d")


def fetch_yahoo(symbols, out_dir: Path):
    """Historique Yahoo (meme route que le module 6), lecture seule ; un fichier existant n'est jamais remplace."""
    out_dir.mkdir(parents=True, exist_ok=True)
    for symbol in symbols:
        if not SYMBOL_PATTERN.match(symbol):
            raise ValueError(f"symbole refusé : {symbol!r}")
        target = out_dir / f"yahoo-{symbol}.json"
        if target.exists():
            print(f"{symbol} : {target.name} existe déjà, gardé tel quel")
            continue
        request = urllib.request.Request(YAHOO_URL.format(symbol=symbol),
                                         headers={"User-Agent": YAHOO_AGENT, "Accept": "application/json"})
        with urllib.request.urlopen(request, timeout=60) as response:
            body = response.read()
        json.loads(body)["chart"]["result"][0]          # refuse une reponse illisible avant d'ecrire
        target.write_bytes(body)
        print(f"{symbol} : {target.name} écrit")


def read_yahoo(path: Path):
    """Clotures (ajustees des divisions) et clotures ajustees Yahoo, par jour de New York ; dates des divisions."""
    raw = path.read_bytes()
    result = json.loads(raw)["chart"]["result"][0]

    def ny_days(stamps):
        return (pd.to_datetime(stamps, unit="s", utc=True).tz_convert("America/New_York").tz_localize(None)
                .normalize())

    quote = result["indicators"]["quote"][0]
    table = pd.DataFrame({"close": quote["close"], "adj_close": result["indicators"]["adjclose"][0]["adjclose"]},
                         index=ny_days(result["timestamp"]), dtype=float)
    table = table.dropna()
    table = table[~table.index.duplicated(keep="last")].sort_index()
    splits = [d.strftime("%Y-%m-%d") for d in
              sorted(ny_days([v["date"] for v in result.get("events", {}).get("splits", {}).values()]))]
    return {"table": table, "splits": splits, "sha256": hashlib.sha256(raw).hexdigest(), "file": path.name}


def ret(series, i):
    return float(series.iloc[i] / series.iloc[i - 1] - 1) if i >= 1 else float("nan")


def num(x):
    """Nombre pour le JSON (None si absent)."""
    return None if x is None or (isinstance(x, float) and np.isnan(x)) else float(x)


def first_date_check(one):
    first = one["date"].iloc[0]
    return {"firstDate": first.strftime("%Y-%m-%d"), "passes": bool(first < pd.Timestamp(LISTED_BEFORE))}


def liquidity(one, period=LIQUIDITY_PERIOD, minimum=LIQUIDITY_MIN_DOLLARS):
    """Volume median en dollars (cloture brute x volume brut) sur la periode."""
    part = one[(one["date"] >= pd.Timestamp(period[0])) & (one["date"] <= pd.Timestamp(period[1]))]
    value = float((part["close"] * part["volume"]).median()) if len(part) else float("nan")
    return {"sessions": int(len(part)), "medianDollarVolume": num(value), "passes": bool(value >= minimum)}


def suspect_bars(one):
    """Barres identiques a la veille (ouverture, plus haut, plus bas, cloture) et barres plates au cours de la veille."""
    prev = one.shift()
    same = ((one["open"] == prev["open"]) & (one["high"] == prev["high"]) & (one["low"] == prev["low"])
            & (one["close"] == prev["close"]))
    flat = ((one["open"] == one["high"]) & (one["high"] == one["low"]) & (one["low"] == one["close"])
            & (one["close"] == prev["close"]) & (one["volume"] > 0) & ~same)
    days = lambda mask: [d.strftime("%Y-%m-%d") for d in one.loc[mask, "date"]]  # noqa: E731
    return {"copiedFromPreviousDay": days(same), "flatAtPreviousClose": days(flat),
            "zeroVolumeDays": int((one["volume"] == 0).sum())}


def extreme_moves(one, yahoo=None, threshold=EXTREME_MOVE):
    """Variations ajustees d'une seance a la suivante au-dela du seuil ; confirmees si Yahoo a la meme (2 points)."""
    adj = one.set_index("date")["adj_close"]
    out = []
    for i in range(1, len(adj)):
        r = ret(adj, i)
        if abs(r) > threshold:
            d, before = adj.index[i], adj.index[i - 1]
            move = {"date": d.strftime("%Y-%m-%d"), "tiingo": r, "yahoo": None, "confirmed": None}
            if yahoo is not None:
                y = yahoo["table"]["adj_close"]
                if d in y.index and before in y.index:
                    move["yahoo"] = float(y[d] / y[before] - 1)
                    move["confirmed"] = bool(abs(move["yahoo"] - r) <= SPINOFF_TOLERANCE)
                else:
                    move["confirmed"] = False
            out.append(move)
    return out


def durable_shift(ratio, i, window=DURABLE_WINDOW):
    """Mediane des `window` seances qui suivent le jour i / mediane des `window` qui precedent la veille, moins 1."""
    before = ratio.iloc[max(i - 1 - window, 0):max(i - 1, 0)]
    after = ratio.iloc[i + 1:i + 1 + window]
    if len(before) == 0 or len(after) == 0:
        return float("nan")
    return float(after.median() / before.median() - 1)


def reverts(ratio, i, tolerance=REVERTED):
    """Le saut du jour i s'annule-t-il a la seance suivante (erreur le jour i, ou erreur la veille dont i est le retour) ?"""
    on_day = 1 <= i < len(ratio) - 1 and abs(ratio.iloc[i + 1] / ratio.iloc[i - 1] - 1) <= tolerance
    day_before = i >= 2 and abs(ratio.iloc[i] / ratio.iloc[i - 2] - 1) <= tolerance
    return bool(on_day or day_before)


def classify(shift, jump, reverted):
    if np.isnan(shift):
        return NOT_MEASURABLE
    if shift < -DURABLE_SHIFT:
        return NOT_ADJUSTED
    if shift > DURABLE_SHIFT:
        return EXTRA_ADJUSTMENT
    if abs(jump) > RATIO_JUMP and reverted:
        return ONE_DAY_ERROR
    if abs(shift) > REVERTED:
        return SMALL_SHIFT
    return NO_SHIFT


def examined_days(one, yahoo, events=()):
    """
    Jours examines face a Yahoo : scissions et distributions listees, divisions (Tiingo ou Yahoo), sauts de plus de 1 %
    du rapport des clotures ajustees Tiingo / Yahoo. Pour chacun : rendements, ajustements, saut, decalage durable.
    """
    t = one.set_index("date")
    y = yahoo["table"]
    common = t.index.intersection(y.index)
    ratio = t["adj_close"][common] / y["adj_close"][common]
    jumps = ratio / ratio.shift() - 1
    raw_returns = t["close"] / t["close"].shift() - 1
    days = {}                                       # date -> [(nature, libelle)]
    outside = []

    for date, label in events:
        if not t.index[0] < pd.Timestamp(date) <= t.index[-1]:
            outside.append(f"{label} ({date})")     # avant la premiere barre ou apres la derniere : rien a controler
            continue
        k = int(t.index.searchsorted(pd.Timestamp(date)))
        window = t.index[max(k - SPINOFF_WINDOW, 1):k + SPINOFF_WINDOW + 1]
        if len(window):
            days.setdefault(raw_returns[window].idxmin(), []).append(("scission", f"{label} (annoncée le {date})"))
    for d in t.index[t["split_factor"] != 1]:
        days.setdefault(d, []).append(("division", f"division Tiingo (facteur {t.loc[d, 'split_factor']:g})"))
    tiingo_splits = {d.strftime("%Y-%m-%d") for d in t.index[t["split_factor"] != 1]}
    for date in yahoo["splits"]:
        d = pd.Timestamp(date)
        if d in t.index and date not in tiingo_splits:
            days.setdefault(d, []).append(("division", "division Yahoo, absente chez Tiingo"))
    for d in jumps.index[jumps.abs() > RATIO_JUMP]:
        days.setdefault(d, []).append(("saut", f"saut du rapport Tiingo / Yahoo ({jumps[d]:+.2%})"))

    out = []
    for d in sorted(days):
        i = t.index.get_loc(d)
        row = {"date": d.strftime("%Y-%m-%d"), "natures": sorted({n for n, _ in days[d]}),
               "labels": [lab for _, lab in days[d]], "tiingoRawReturn": num(ret(t["close"], i)),
               "tiingoAdjReturn": num(ret(t["adj_close"], i)), "dividend": num(t["dividend"].iloc[i]),
               "splitFactor": num(t["split_factor"].iloc[i]),
               "tiingoAdjustment": num(1 - (t["adj_close"].iloc[i - 1] / t["close"].iloc[i - 1])
                                       / (t["adj_close"].iloc[i] / t["close"].iloc[i])) if i >= 1 else None,
               "yahooAdjReturn": None, "yahooAdjustment": None, "ratioJump": None, "nextRatioJump": None,
               "durableShift": None, "reverted": None}
        if d in common:
            j = common.get_loc(d)
            if j >= 1:
                prev = common[j - 1]
                row["yahooAdjReturn"] = float(y.loc[d, "adj_close"] / y.loc[prev, "adj_close"] - 1)
                row["yahooAdjustment"] = float(1 - (y.loc[prev, "adj_close"] / y.loc[prev, "close"])
                                               / (y.loc[d, "adj_close"] / y.loc[d, "close"]))
                row["ratioJump"] = float(jumps.iloc[j])
            if j + 1 < len(common):
                row["nextRatioJump"] = float(jumps.iloc[j + 1])
            row["durableShift"] = num(durable_shift(ratio, j))
            row["reverted"] = reverts(ratio, j)
        row["classification"] = classify(float("nan") if row["durableShift"] is None else row["durableShift"],
                                         row["ratioJump"] or 0.0, bool(row["reverted"]))
        out.append(row)
    return {"commonDates": int(len(common)), "yahooFile": yahoo["file"], "yahooSha256": yahoo["sha256"],
            "tiingoSplits": sorted(tiingo_splits), "yahooSplits": list(yahoo["splits"]),
            "splitDatesMatch": sorted(tiingo_splits) == sorted(yahoo["splits"]), "eventsOutsideBars": outside,
            "days": out}


def check_instrument(symbol, one, yahoo=None, events=(), stock=False):
    """Controles d'un instrument. Avec Yahoo : jours examines, divisions et variations extremes comparees."""
    check = {"symbol": symbol, "kind": "action" if stock else "ETF", "bars": int(len(one)),
             "lastDate": one["date"].iloc[-1].strftime("%Y-%m-%d"), "listed": first_date_check(one),
             "liquidity": liquidity(one), "suspectBars": suspect_bars(one),
             "extremeMoves": extreme_moves(one, yahoo), "yahoo": None}
    reasons, review = [], []
    if not check["listed"]["passes"]:
        reasons.append(f"coté trop tard : première barre le {check['listed']['firstDate']} (avant {LISTED_BEFORE} exigé)")
    if not check["liquidity"]["passes"]:
        value = check["liquidity"]["medianDollarVolume"]
        shown = "—" if value is None else f"{value / 1e6:.1f}".replace(".", ",")
        reasons.append(f"liquidité : volume médian de {shown} M$ par séance en 2019-2020, sous le seuil de "
                       f"{LIQUIDITY_MIN_DOLLARS / 1e6:.0f} M$")
    if yahoo is not None:
        check["yahoo"] = examined_days(one, yahoo, events)
        for day in check["yahoo"]["days"]:
            if day["classification"] == NOT_ADJUSTED:
                reasons.append(f"{NOT_ADJUSTED} le {day['date']} (décalage durable {day['durableShift']:+.2%})")
            elif day["classification"] == NOT_MEASURABLE:
                review.append(f"jour examiné non mesurable le {day['date']}")
        if not check["yahoo"]["splitDatesMatch"]:
            review.append("dates de division différentes chez Tiingo et Yahoo")
        review += [f"variation extrême non confirmée par Yahoo le {m['date']}" for m in check["extremeMoves"]
                   if not m["confirmed"]]
    check["exclusionReasons"] = reasons
    check["toReview"] = review
    check["passes"] = not reasons and not review
    return check


def select(bars, yahoo, universe=None, substitutes=None, order=None, drawn=DRAWN, events=None):
    """
    Liste finale. ETF : celui d'origine s'il passe, sinon le premier remplacant de sa classe qui passe (controles
    avec Yahoo). Actions : les `drawn` premieres du tirage qui passent. Un instrument absent des barres (ou de Yahoo
    quand il le faut) arrete la recherche pour sa place : il faut l'importer d'abord.
    """
    universe = ETF_UNIVERSE if universe is None else universe
    substitutes = ETF_SUBSTITUTES if substitutes is None else substitutes
    order = draw() if order is None else order
    events = SPINOFF_EVENTS if events is None else events
    groups = {s: g for s, g in bars.groupby("symbol", sort=False)}
    checks, final, exclusions, missing, review = {}, [], [], [], []
    used = set()

    def run(symbol, with_yahoo, stock=False):
        if symbol not in groups or (with_yahoo and symbol not in yahoo):
            missing.append({"symbol": symbol, "bars": symbol in groups, "yahoo": symbol in yahoo})
            return None
        one = groups[symbol].reset_index(drop=True)
        checks[symbol] = check_instrument(symbol, one, yahoo.get(symbol) if with_yahoo else None,
                                          events.get(symbol, ()) if stock else (), stock)
        return checks[symbol]

    for etf_class, group in universe.items():
        for symbol, *_ in group:
            check = run(symbol, with_yahoo=False)
            if check is None:
                continue
            if check["passes"]:
                final.append(symbol)
                continue
            chosen = None
            for sub, *_ in substitutes[substitute_group(symbol, etf_class)]:
                if sub in used:
                    continue
                sub_check = run(sub, with_yahoo=True)
                if sub_check is None:
                    break                                   # a importer avant de continuer
                used.add(sub)
                if sub_check["passes"]:
                    chosen = sub
                    break
                if sub_check["toReview"] and not sub_check["exclusionReasons"]:
                    review.append(sub)
                    break                                   # decision humaine avant le suivant
                exclusions.append({"symbol": sub, "role": f"remplaçant de {symbol}",
                                   "reasons": sub_check["exclusionReasons"], "replacedBy": None})
            exclusions.append({"symbol": symbol, "role": "ETF d'origine", "reasons": check["exclusionReasons"],
                               "replacedBy": chosen})
            if chosen:
                final.append(chosen)

    stocks = []
    for symbol in order:
        if len(stocks) == drawn:
            break
        check = run(symbol, with_yahoo=True, stock=True)
        if check is None:
            break
        if check["passes"]:
            stocks.append(symbol)
        elif check["toReview"] and not check["exclusionReasons"]:
            review.append(symbol)
            break
        else:
            role = "action tirée" if order.index(symbol) < drawn else "action remplaçante (tirage)"
            exclusions.append({"symbol": symbol, "role": role, "reasons": check["exclusionReasons"],
                               "replacedBy": None})
    entrants = [s for s in stocks if order.index(s) >= drawn]      # dans l'ordre du tirage
    for e, entrant in zip([e for e in exclusions if e["role"] == "action tirée"], entrants):
        e["replacedBy"] = entrant
    final += stocks
    expected = sum(len(g) for g in universe.values()) + drawn
    complete = not missing and not review and len(final) == expected
    return {"final": final, "complete": complete, "expected": expected, "missing": missing, "toReview": review,
            "exclusions": exclusions, "checks": checks}


def controls(out_dir: Path, yahoo_dir: Path, bars_csv_path=None, mysql=MYSQL):
    """Sous-commande controles : lit les barres et les fichiers Yahoo, ecrit controles.json et le CSV des barres lues."""
    target = out_dir / "controles.json"
    if target.exists():
        sys.exit(f"{target} existe déjà : un contrôle n'est jamais écrasé (choisir un autre dossier).")
    check_universe()
    if bars_csv_path is None:
        bars = read_bars_mysql(candidate_symbols(), mysql=mysql)
        source = "research_bar (MySQL, lecture seule)"
    else:
        bars = parse_bars(Path(bars_csv_path).read_text(encoding="utf-8"))
        source = str(bars_csv_path)
    text = bars_csv(bars)
    yahoo = {}
    for path in sorted(yahoo_dir.glob("yahoo-*.json")):
        symbol = path.stem[len("yahoo-"):]
        if symbol in candidate_symbols():
            yahoo[symbol] = read_yahoo(path)
    result = select(bars, yahoo)
    used_yahoo = sorted({c["yahoo"]["yahooFile"] for c in result["checks"].values() if c["yahoo"]})
    document = {
        "generatedAt": datetime.datetime.now().astimezone().isoformat(timespec="seconds"),
        "script": {"file": "holdout.py", "sha256": script_sha256()},
        "rules": {"selectionCriteria": SELECTION_CRITERIA, "tickerRule": TICKER_RULE, "spinoffRule": SPINOFF_RULE,
                  "spinoffRuleNote": SPINOFF_RULE_NOTE, "spinoffRuleFirst": SPINOFF_RULE_FIRST,
                  "liquidityMinDollars": LIQUIDITY_MIN_DOLLARS, "liquidityPeriod": list(LIQUIDITY_PERIOD),
                  "listedBefore": LISTED_BEFORE, "ratioJump": RATIO_JUMP, "durableShift": DURABLE_SHIFT,
                  "durableWindow": DURABLE_WINDOW, "reverted": REVERTED, "extremeMove": EXTREME_MOVE,
                  "drawSeed": DRAW_SEED, "drawOrder": draw(), "dowSource": DOW_SOURCE},
        "inputs": {"bars": {"source": source, "file": "barres-controles.csv", "rows": int(len(bars)),
                            "symbols": sorted(bars["symbol"].unique()), "sha256": rg.sha256_lines(text)},
                   "yahoo": {f: next(y["sha256"] for y in yahoo.values() if y["file"] == f) for f in used_yahoo},
                   "yahooDir": str(yahoo_dir)},
        "result": {k: result[k] for k in ("final", "complete", "expected", "missing", "toReview", "exclusions")},
        "checks": result["checks"],
        "dataNotes": DATA_NOTES,
        "versions": {"python": platform.python_version(), "pandas": pd.__version__, "numpy": np.__version__},
    }
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "barres-controles.csv").write_text(text, encoding="utf-8", newline="\n")
    target.write_text(json.dumps(document, indent=2, ensure_ascii=False), encoding="utf-8")
    print_controls(document)
    return document


def print_controls(document):
    result = document["result"]
    print(f"Liste finale ({len(result['final'])} / {result['expected']}, "
          f"{'complète' if result['complete'] else 'INCOMPLÈTE'}) : {', '.join(result['final'])}")
    for m in result["missing"]:
        print(f"  à importer ou à télécharger : {m['symbol']} (barres : {m['bars']}, Yahoo : {m['yahoo']})")
    for s in result["toReview"]:
        print(f"  à examiner : {s} -> {document['checks'][s]['toReview']}")
    for e in result["exclusions"]:
        print(f"  écarté : {e['symbol']} ({e['role']}) : {'; '.join(e['reasons'])} -> remplacé par {e['replacedBy']}")
    for symbol, c in document["checks"].items():
        if c["yahoo"]:
            kinds = {}
            for d in c["yahoo"]["days"]:
                kinds[d["classification"]] = kinds.get(d["classification"], 0) + 1
            print(f"  {symbol} : {c['yahoo']['commonDates']} dates communes avec Yahoo, divisions "
                  f"{'identiques' if c['yahoo']['splitDatesMatch'] else 'DIFFÉRENTES'}, jours examinés {kinds}")


# ===================== phase 5, etape 3 : gel des modeles (freeze) =====================
# Le gel apprend tout ce dont le test a besoin, AVANT que le jeu de donnees du test existe : il ne lit que le jeu
# complet et les prix de pilote-v1, les prix d'etendu-v1 des seuls nouveaux instruments coupes au 2020-12-31, la
# liste finale des controles et les sorties de la phase 4 (pour les preuves). Aucun argument ne lui donne le jeu de
# donnees d'etendu-v1. Il ecrit dans un dossier jamais ecrase, avec un manifeste d'empreintes.

PILOT_NAME = "pilote-v1"                 # instantane d'apprentissage (13 pilotes ; BTC/USD exclu par la regle 1)
EXTENDED_NAME = "etendu-v1"              # instantane du test : les 14 pilotes et les 26 instruments jamais vus
FREEZE_FRONTIER = 2021                   # modeles du test : appris sur l'entrainement d'avant le 2021-01-01
THRESHOLD_FRONTIER = FREEZE_FRONTIER - wf.SELECTION_YEARS      # 2019 : modele qui choisit le seuil (phase 4)
RETAINED = "lr_C1.0_v2"                  # configuration retenue en phase 4
V1 = "lr_C1.0_v1"                        # meme modele, sans les regimes
STRATEGY_THRESHOLD = "strategie_seule_seuil"   # strategie seule au seuil numerique : figee, indicative au test
APPROACHES = [wf.ALL_ACCEPT, wf.STRATEGY_ONLY, STRATEGY_THRESHOLD, V1, RETAINED]
INDICATIVE = {STRATEGY_THRESHOLD}                # affichee au test, sans effet sur la conclusion
APPROACH_LABELS = {wf.ALL_ACCEPT: "Tout accepter (référence)",
                   wf.STRATEGY_ONLY: "Stratégie seule (référence ; ensemble des stratégies acceptées reporté)",
                   STRATEGY_THRESHOLD: "Stratégie seule au seuil numérique (indicative)",
                   V1: "Régression logistique C=1, v1 (sans les régimes)",
                   RETAINED: "Régression logistique C=1, v2 (retenue en phase 4)"}
MODEL_TYPES = {"LR": "LOGISTIC_REGRESSION", "RF": "RANDOM_FOREST", "HGB": "HIST_GRADIENT_BOOSTING"}
TEST_START = wf.DATA_END                 # 2021-01-01
SECONDARY_START = pd.Timestamp("2009-01-01")
MANIFEST = "manifest.json"
SCRIPTS = ["holdout.py", "walk_forward.py", "regimes.py", "meta_labeling.py"]
PHASE4_FIELDS = ["validationRows", "validationAccepted", "validationAcceptedShare", "auc", "brier",
                 "precisionAccepted", "meanReturnAccepted", "meanReturnAll", "delta"]

# Report du seuil de « strategie seule » (decision du 2026-12-10, avant le test, sur les seules donnees
# d'entrainement). Le seuil numerique etait le taux d'EMA_CROSS a la frontiere 2019 ; a la frontiere 2021, ce taux
# est plus bas de 0,00002 : reporte en valeur, le seuil aurait ecarte toute la strategie au test.
STRATEGY_SET_RULE = ("« Stratégie seule » reporte l'ENSEMBLE des stratégies acceptées à la frontière 2019 (taux de "
                     "gain de l'entraînement 2019 supérieur ou égal au seuil choisi sur la fenêtre), et non le seuil "
                     "numérique : au test, un signal est accepté si sa stratégie est dans cet ensemble (stratégie "
                     "absente de l'entraînement 2019 : acceptée si le taux global 2019 atteint le seuil). Ses "
                     "probabilités (AUC, Brier) restent les taux de l'entraînement 2021.")
CARRY_OVER_CHANGE = ("Changement décidé le 2026-12-10, avant le test, sur les seules données d'entraînement : reporté "
                     "en valeur numérique, le seuil de « stratégie seule » (taux d'une stratégie à la frontière 2019) "
                     "aurait écarté toute cette stratégie au test pour un écart de 0,00002 sur le taux d'EMA_CROSS "
                     "(0,3902439 à la frontière 2019 contre 0,3902205 à la frontière 2021 ; détail dans "
                     "« excludedByNumericThreshold »). « Stratégie seule » reporte "
                     "donc l'ensemble des stratégies acceptées ; la version au seuil numérique est figée aussi et "
                     "affichée comme indicative, sans effet sur la conclusion. Les seuils des deux régressions "
                     "logistiques restent reportés en valeur numérique, comme en phase 4. Les résultats de la phase 4 "
                     "ne sont pas recalculés : en phase 4, « stratégie seule » utilisait le seuil numérique.")
PREVIOUS_FREEZE = {"manifestSha256": "af2abac01b63e2c286242186cfd3607bbd25410cc5eed464093e22c5810f21ed",
                   "folder": "test-etendu-v1/frozen-lancement2",
                   "reason": "abandonné avant le test : seuil numérique de « stratégie seule » reporté, qui écartait "
                             "EMA_CROSS ; jamais utilisé par evaluate"}

BLOCKS = [
    {"id": "principal", "instruments": "test", "from": "2021-01-01", "to": None, "decisive": True,
     "label": "Principal : les 26 instruments jamais vus, trades entrés à partir du 2021-01-01 et fermés par leur "
              "stratégie"},
    {"id": "secondaire", "instruments": "test", "from": "2009-01-01", "to": "2020-12-31", "decisive": False,
     "label": "Secondaire (moins propre) : les 26 instruments jamais vus, trades entrés de 2009 à 2020"},
    {"id": "information", "instruments": "training", "from": "2021-01-01", "to": None, "decisive": False,
     "label": "Pour information : les 13 pilotes, trades entrés à partir du 2021-01-01"},
]
META_YES = "Le meta-labeling apporte quelque chose sur des actifs jamais vus."
META_NO = "Pas d'apport démontré du meta-labeling sur des actifs jamais vus."
REGIMES_YES = "Les régimes apportent quelque chose sur des actifs jamais vus."
REGIMES_NO = "Pas d'apport démontré des régimes sur des actifs jamais vus."
COMPARISONS = [
    {"id": "retenue_moins_strategie_seule", "a": RETAINED, "b": wf.STRATEGY_ONLY, "yes": META_YES, "no": META_NO,
     "label": "Retenue (LR C=1, v2) − stratégie seule"},
    {"id": "retenue_moins_v1", "a": RETAINED, "b": V1, "yes": REGIMES_YES, "no": REGIMES_NO,
     "label": "Retenue (LR C=1, v2) − v1 (même modèle sans les régimes)"},
]
TEST_RULES = {
    "blocks": BLOCKS,
    "excluded": "BTC/USD est exclu partout (décision du 2026-12-03).",
    "approaches": {n: APPROACH_LABELS[n] for n in APPROACHES},
    "measures": "mesures NON pondérées : nombre de trades, AUC, Brier, part acceptée, précision des acceptés, "
                "rendement net moyen des trades acceptés, écart à « tout accepter » (rendement moyen des acceptés − "
                "rendement moyen de tous les trades du bloc)",
    "acceptance": "régressions logistiques et « stratégie seule au seuil numérique » : accepté si la probabilité est "
                  "supérieure ou égale au seuil figé ; « stratégie seule » : accepté si la stratégie du signal est "
                  "dans l'ensemble figé ; « tout accepter » accepte tout. " + STRATEGY_SET_RULE,
    "bootstrap": f"par bloc : les mois d'entrée tirés avec remise, {wf.BOOTSTRAP_DRAWS} tirages, graine {wf.SEED}, "
                 "mêmes tirages pour toutes les approches du bloc ; modèles et seuils figés ; IC à 95 % (percentiles "
                 "2,5 et 97,5) ; IC appariés pour les comparaisons",
    "comparisons": [{k: c[k] for k in ("id", "label", "a", "b")} for c in COMPARISONS],
    "conclusion": "Bloc principal seulement. « " + META_YES + " » si l'écart moyen retenue − stratégie seule (écart "
                  "des rendements moyens nets des trades acceptés) est > 0 ET si la borne basse de son IC apparié à "
                  "95 % est > 0 ; sinon « " + META_NO + " ». Même règle pour retenue − v1 (« " + REGIMES_YES + " » / "
                  "« " + REGIMES_NO + " »). Les blocs secondaire et d'information, et la stratégie seule au seuil "
                  "numérique, sont indicatifs et ne décident rien.",
    "runOnce": "le test est lancé une seule fois ; son dossier n'est jamais écrasé. Il vérifie d'abord avec git que "
               "les scripts sont ceux du commit du gel (--commit) et que ce commit cite le manifeste. Un second "
               "lancement de contrôle (--controle, autre dossier) doit donner des sorties identiques octet pour "
               "octet ; le premier fait foi. Toute autre relance, ou tout changement d'un script après le gel, exige "
               "--relance \"raison\" : la raison et les empreintes sont notées, sans rien changer aux règles, aux "
               "modèles ni aux seuils.",
}
LIMITS = [
    "Les 9 ETF sectoriels font partie de SPY, un pilote : ce sont des actifs jamais vus, pas un marché nouveau. "
    "Recouvrements signalés : XLK contient AAPL et MSFT, XLE contient XOM, XLF contient JPM, XLV contient JNJ ; FXI "
    "et EWZ font partie d'EEM ; IEF a le même émetteur que TLT (autre maturité) ; SLV est corrélé à GLD.",
    "La période 2021 et après a déjà été vue sur les pilotes avant ce test (test du modèle de la phase 1, "
    "comparaison avec Yahoo de la phase 2, performance par régime de la phase 3) : aucune règle n'en a été tirée, "
    "mais le contexte de marché est connu.",
    "Biais du survivant : les actions sont tirées parmi des sociétés encore cotées sous un ticker sans ambiguïté, et "
    "les ETF retenus existent toujours.",
    "Composition du Dow Jones au 2008-01-01 tirée d'une source secondaire : " + DOW_SOURCE + ".",
    "Anomalies des données Tiingo gardées telles quelles (détail plus bas) : copies de la veille du 2003-01-29 et de "
    "2014, barre plate d'INTC le 2014-06-13, dividende de MCD en 2000, trois clôtures identiques d'UNG en 2013.",
    "UNG perd de la valeur sur le long terme (renouvellement de ses contrats à terme sur le gaz naturel) : c'est une "
    "caractéristique de l'instrument, entré dans le test par la règle des remplaçants.",
    "Bootstrap à modèles et seuils figés : la variance de l'apprentissage n'est pas dans les intervalles.",
    "Les HMM de la frontière 2021 sont appris sur des périodes qui contiennent les lignes d'entraînement : pour ces "
    "lignes, le HMM connaît la suite (même limite qu'en phase 4), ce qui désavantage plutôt v2.",
    "Bloc secondaire moins propre : même période que l'entraînement (2009-2020), et les HMM de ces instruments ont "
    "été appris sur cette période.",
]
INSTRUMENT_NOTES = {
    "UNG": "UNG perd de la valeur sur le long terme, à cause du renouvellement de ses contrats à terme sur le gaz "
           "naturel. C'est une caractéristique de l'instrument : il est entré dans le test par la règle des "
           "remplaçants (DBA puis DBB écartés pour leur liquidité).",
}
REGIME_CSV_COLUMNS = ["symbol", "date"] + wf.REGIME_COLUMNS
SCORE_CSV_COLUMNS = ["id", "symbol", "strategy", "entry_date", "exit_date", "label", "return_rate",
                     "in_threshold_window", "p_" + wf.STRATEGY_ONLY, "p_" + V1, "p_" + RETAINED]
OCCUPANCY_CSV_COLUMNS = ["symbol", "slot", "state", "days", "from", "to", "share", "meanVolatility", "persistence",
                         "below2pct"]


def file_sha256(path):
    """Empreinte des octets d'un fichier (fichiers figes, hors du depot)."""
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def script_sha256(path=None):
    """Empreinte d'un script : lignes jointes par "\\n", donc independante des fins de ligne que git peut changer."""
    path = Path(__file__) if path is None else Path(path)
    return rg.sha256_lines(path.read_bytes().decode("utf-8"))


def script_hashes():
    here = Path(__file__).resolve().parent
    return {name: (script_sha256() if name == "holdout.py" else script_sha256(here / name)) for name in SCRIPTS}


def clean(obj):
    """NaN et infinis -> null, pour un JSON strict (Jackson, cote back, refuse NaN)."""
    if isinstance(obj, dict):
        return {k: clean(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [clean(v) for v in obj]
    if isinstance(obj, (float, np.floating)):
        return float(obj) if np.isfinite(obj) else None
    if isinstance(obj, np.integer):
        return int(obj)
    if isinstance(obj, np.bool_):
        return bool(obj)
    return obj


def json_text(obj):
    return json.dumps(clean(obj), ensure_ascii=False, indent=2, allow_nan=False)


def relative_to(path, base):
    """Chemin relatif au dossier d'export, avec des « / » (chemin tel quel s'il est ailleurs)."""
    try:
        return Path(path).resolve().relative_to(Path(base).resolve()).as_posix()
    except ValueError:
        return Path(path).as_posix()


def day(value):
    return str(pd.Timestamp(value).date())


def read_controls(path: Path):
    """Liste finale des controles (sous-commande controles) : elle doit etre complete."""
    doc = json.loads(Path(path).read_text(encoding="utf-8"))
    if not doc["result"]["complete"]:
        sys.exit(f"La liste des contrôles {path} n'est pas complète.")
    return doc, file_sha256(path)


def controls_equivalence(final_path: Path, origin_path: Path, data_dir: Path):
    """
    Preuve que la liste officielle des controles (controles.json produit par la version finale de holdout.py, jamais
    retouche a la main) equivaut a celle du premier lancement : seuls la date de generation et l'empreinte du script
    different. On remet, EN MEMOIRE seulement, la date et l'empreinte du script d'origine dans les octets du fichier
    officiel : l'empreinte doit redevenir celle du premier fichier. Aucun fichier n'est ecrit ni modifie. Arret sinon.
    """
    final_bytes, origin_bytes = Path(final_path).read_bytes(), Path(origin_path).read_bytes()
    final, origin = json.loads(final_bytes), json.loads(origin_bytes)
    differing = sorted(k for k in set(final) | set(origin) if final.get(k) != origin.get(k))
    script_fields = sorted(k for k in set(final["script"]) | set(origin["script"])
                           if final["script"].get(k) != origin["script"].get(k))
    restored = final_bytes
    for now, before in ((final["generatedAt"], origin["generatedAt"]),
                        (final["script"]["sha256"], origin["script"]["sha256"])):
        if final_bytes.count(now.encode("utf-8")) != 1:
            sys.exit(f"« {now} » n'apparaît pas exactement une fois dans {final_path} : preuve impossible.")
        restored = restored.replace(now.encode("utf-8"), before.encode("utf-8"))
    origin_sha = hashlib.sha256(origin_bytes).hexdigest()
    if (hashlib.sha256(restored).hexdigest() != origin_sha or not set(differing) <= {"generatedAt", "script"}
            or script_fields not in ([], ["sha256"])):
        sys.exit(f"{final_path} n'est pas identique à {origin_path} hors date et empreinte du script : rien n'est "
                 "figé.")
    return {"statement": f"identique à {origin_sha[:8]}… hors date et empreinte du script",
            "origin": {"file": relative_to(origin_path, data_dir), "sha256": origin_sha,
                       "generatedAt": origin["generatedAt"], "script": origin["script"]},
            "differingFields": differing,
            "method": "date de génération et empreinte du script d'origine remises en mémoire dans les octets du "
                      "fichier officiel ; l'empreinte SHA-256 obtenue est celle du premier fichier. Aucun fichier "
                      "n'est modifié.",
            "restoredSha256": origin_sha}


def price_lines_sha256(data_dir: Path, name: str, symbols):
    """Empreinte des lignes de prix de quelques instruments (en-tete compris, ordre du fichier), et leur nombre."""
    desc = json.loads((data_dir / f"research-prices-{name}.json").read_text(encoding="utf-8"))
    lines = (data_dir / desc["csvFile"]).read_bytes().decode("utf-8").splitlines()
    keep = [lines[0]] + [line for line in lines[1:] if line.split(",", 1)[0] in symbols]
    return rg.sha256_lines("\n".join(keep)), len(keep) - 1


def check_cut(prices, end=wf.DATA_END):
    """Arret si un prix du 2021-01-01 ou apres est entre dans le gel (controle explicite, teste)."""
    if (prices.date >= end).any():
        sys.exit("Un prix du 2021-01-01 ou après est entré dans le gel.")


def cut_prices(prices, symbols, end=wf.DATA_END):
    """Prix de quelques instruments, coupes avant la frontiere A LA LECTURE."""
    kept = prices[prices.symbol.isin(symbols) & (prices.date < end)]
    kept = kept.sort_values(["symbol", "date"], kind="stable").reset_index(drop=True)
    check_cut(kept, end)
    return kept


def regime_records(table):
    """Table des regimes (variables v2 par instrument et par jour) au format CSV fige."""
    t = table.sort_values(["symbol", "signal_date"], kind="stable")
    return [{"symbol": s, "date": day(d), **dict(zip(wf.REGIME_COLUMNS, v))}
            for s, d, v in zip(t.symbol, t.signal_date, t[wf.REGIME_COLUMNS].to_numpy(dtype=float).tolist())]


def occupancy_rows(occupancy):
    """Occupation des etats pendant l'apprentissage (jours avant la frontiere) ; etat signale sous 2 %."""
    out = []
    for symbol, o in occupancy.items():
        period = o["train"]
        for k in range(3):
            share = period["shares"][k]
            out.append({"symbol": symbol, "slot": rg.SLOTS[k], "state": o["labels"][k], "days": period["days"],
                        "from": period["from"], "to": period["to"], "share": share,
                        "meanVolatility": o["volatility"][k], "persistence": o["persistence"][k],
                        "below2pct": bool(share < wf.MIN_STATE_SHARE)})
    return out


def strategy_rates(y, strategies, mask):
    """Reference « strategie seule » : taux de gagnants par strategie sur l'entrainement (non pondere)."""
    overall = float(y[mask].mean())
    rates = {k: float(v) for k, v in pd.Series(y[mask]).groupby(strategies[mask]).mean().items()}
    return overall, rates


def strategy_set(rates, overall, threshold):
    """
    Report par ensemble de « strategie seule » : strategies dont le taux (entrainement de la frontiere du choix) est
    superieur ou egal au seuil (egalite comprise, comme la regle du seuil), et decision pour une strategie absente de
    cet entrainement (taux global superieur ou egal au seuil).
    """
    return sorted(k for k, v in rates.items() if v >= threshold), bool(overall >= threshold)


def accepted_by_set(strategies, accepted, absent_accepted, known):
    """Acceptation par ensemble : strategie dans l'ensemble ; strategie inconnue a la frontiere du choix : absent_accepted."""
    accepted, known = set(accepted), set(known)
    return np.array([(k in accepted) if k in known else bool(absent_accepted) for k in strategies], dtype=bool)


def phase4_check(phase4_dir: Path, info19, rows, scores19, train19, y, r):
    """
    Preuves au gel : les HMM de la frontiere 2019 et les mesures du pli 6 de la phase 4 (meme modele de la
    frontiere 2019, seuils de la phase 4 lus dans folds.csv) doivent etre retrouves a l'identique.
    """
    desc = json.loads((phase4_dir / "description.json").read_text(encoding="utf-8"))
    folds_text = (phase4_dir / "folds.csv").read_bytes().decode("utf-8")
    expected = desc["hmm"]["byFrontier"][str(THRESHOLD_FRONTIER)]
    got = json.loads(json.dumps(info19))
    differing = sorted(s for s in set(expected) | set(got) if expected.get(s) != got.get(s))
    fold = next(f for f in desc["folds"] if f["validation"][0] == f"{THRESHOLD_FRONTIER}-01-01")
    val = wf.block_mask(rows, THRESHOLD_FRONTIER)
    approaches = {}
    for rec in csv.DictReader(io.StringIO(folds_text)):
        if int(rec["fold"]) != fold["fold"] or rec["config"] not in scores19:
            continue
        threshold = float(rec["threshold"]) if rec["threshold"] else None
        measures, _ = wf.evaluate_fold(scores19[rec["config"]][val], y[val], r[val], threshold)
        fields = {}
        for k in PHASE4_FIELDS:
            phase4 = float(rec[k]) if rec[k] != "" else float("nan")
            mine = float(measures[k])
            fields[k] = {"phase4": phase4, "freeze": mine,
                         "identical": bool(phase4 == mine or (np.isnan(phase4) and np.isnan(mine)))}
        train_same = int(rec["trainRows"]) == int(train19.sum())
        approaches[rec["config"]] = {"threshold": threshold, "trainRows": int(train19.sum()),
                                     "trainRowsIdentical": train_same, "fields": fields,
                                     "identical": train_same and all(f["identical"] for f in fields.values())}
    identical = not differing and set(approaches) == set(scores19) and all(a["identical"] for a in approaches.values())
    return {"identical": identical,
            "phase4": {"description": "description.json", "foldsCsvSha256": rg.sha256_lines(folds_text)},
            "hmm2019": {"identical": not differing, "instruments": len(got), "differing": differing},
            "fold6": {"fold": fold["fold"], "validation": fold["validation"], "rows": int(val.sum()),
                      "approaches": approaches}}


def model_card(name, c, threshold, choice, dataset, snapshot, features, training):
    return {"name": f"test-{EXTENDED_NAME}-{name}", "approach": name, "label": APPROACH_LABELS[name],
            "modelType": MODEL_TYPES[c["kind"]], "params": wf.model_description(c["kind"], c["params"]),
            "threshold": threshold, "thresholdChoice": choice, "frontier": f"{FREEZE_FRONTIER}-01-01",
            "trainedThrough": "2020-12-31", "dataset": dataset, "snapshot": snapshot, "features": features,
            "hmm": "hmm/hmm-2021.joblib" if c["features"] == "v2" else None, "training": training,
            "seed": wf.SEED, "sampleWeight": "unicité moyenne (ExampleWeights.averageUniqueness), recalculée sur "
                                              "les seules lignes d'entraînement"}


def freeze(data_dir: Path, controls_path: Path, phase4_dir: Path, out: Path, pilot=PILOT_NAME,
           extended=EXTENDED_NAME, seeds=rg.SEEDS, log=print, controls_origin=None):
    """Sous-commande freeze : apprend et fige modeles, seuils et HMM, puis ecrit le manifeste. Rien du test n'est lu."""
    started = datetime.datetime.now()
    data_dir, out = Path(data_dir), Path(out)
    if out.exists():
        sys.exit(f"{out} existe déjà : un gel n'est jamais écrasé (choisir un autre dossier).")

    # ---- entrees ----
    controls_doc, controls_sha = read_controls(controls_path)
    equivalence = controls_equivalence(controls_path, controls_origin, data_dir) if controls_origin else None
    test_symbols = list(controls_doc["result"]["final"])
    rows_all, desc, dataset_sha = wf.load_dataset(data_dir, pilot)
    pilot_prices, pdesc, pilot_prices_sha = rg.load_prices(data_dir, pilot)
    extended_prices, edesc, extended_sha = rg.load_prices(data_dir, extended)
    if desc["snapshotSha256"] != pdesc["snapshotSha256"]:
        sys.exit("Le jeu complet et les prix des pilotes ne viennent pas du même instantané.")
    if set(test_symbols) & (set(rows_all.symbol) | set(pilot_prices.symbol)):
        sys.exit("Un instrument du test est dans les données d'apprentissage.")
    absent = sorted(set(test_symbols) - set(extended_prices.symbol))
    if absent:
        sys.exit(f"Instruments du test absents des prix de {extended} : {', '.join(absent)}.")
    pilot_symbols = sorted(set(pilot_prices.symbol))
    pilot_lines = price_lines_sha256(data_dir, pilot, set(pilot_symbols))
    if price_lines_sha256(data_dir, extended, set(pilot_symbols)) != pilot_lines:
        sys.exit(f"Les lignes des pilotes dans les prix de {extended} diffèrent de celles de {pilot}.")

    # ---- regle 1 (pilotes), prix des nouveaux instruments coupes au 2020-12-31 ----
    rows, pilot_cut, rule_one = wf.apply_rule_one(rows_all, pilot_prices)
    new_cut = cut_prices(extended_prices, test_symbols)
    training_symbols = sorted(set(rows.symbol))
    if set(training_symbols) & set(test_symbols):
        sys.exit("Un instrument du test est entré dans l'apprentissage.")
    sessions = wf.session_calendars(pilot_cut)
    rows = wf.add_session_indices(rows, sessions)
    features_v1 = wf.v1_columns(desc)
    features_v2 = features_v1 + wf.REGIME_COLUMNS
    y = rows.label.to_numpy().astype(int)
    r = rows.return_rate.to_numpy(dtype=float)
    strategies = rows.strategy.to_numpy()
    x_v1 = rows[features_v1].to_numpy(dtype=float)
    configs = {c["id"]: c for c in wf.candidate_configs() if c["id"] in (V1, RETAINED)}
    f19, f21 = wf.year_start(THRESHOLD_FRONTIER), wf.year_start(FREEZE_FRONTIER)

    with threadpool_limits(limits=1):
        # ---- frontiere 2019 : HMM des pilotes et modeles, pour le seuil (procedure de la phase 4) ----
        log(f"HMM à la frontière {THRESHOLD_FRONTIER} ({len(training_symbols)} pilotes)…")
        hmm19, info19 = wf.fit_regimes(pilot_cut, f19, seeds)
        table19 = wf.regime_table(hmm19, pilot_cut)
        train19 = wf.training_mask(rows, f19, sessions)
        w19 = wf.fold_weights(rows, train19, sessions)
        # ---- frontiere 2021 : HMM des pilotes et des nouveaux instruments, modeles du test ----
        hmm_prices = pd.concat([pilot_cut, new_cut], ignore_index=True)
        hmm_prices = hmm_prices.sort_values(["symbol", "date"], kind="stable").reset_index(drop=True)
        check_cut(hmm_prices)
        log(f"HMM à la frontière {FREEZE_FRONTIER} ({hmm_prices.symbol.nunique()} instruments)…")
        hmm21, info21 = wf.fit_regimes(hmm_prices, f21, seeds)
        table21 = wf.regime_table(hmm21, hmm_prices)
        train21 = wf.training_mask(rows, f21, sessions)
        w21 = wf.fold_weights(rows, train21, sessions)
        selection = train21 & (rows.entry_date >= f19).to_numpy()
        if set(rows.symbol[train21]) & set(test_symbols):
            sys.exit("Un instrument du test est entré dans l'apprentissage.")

        x2 = {THRESHOLD_FRONTIER: np.column_stack([x_v1, wf.with_regimes(rows, table19)]),
              FREEZE_FRONTIER: np.column_stack([x_v1, wf.with_regimes(rows, table21)])}
        overall19, rates19 = strategy_rates(y, strategies, train19)
        overall21, rates21 = strategy_rates(y, strategies, train21)
        scores19 = {wf.ALL_ACCEPT: np.full(len(rows), overall19),
                    wf.STRATEGY_ONLY: np.array([rates19.get(s, overall19) for s in strategies], dtype=float)}
        # Comme la phase 4 (walk_forward.run : p[target] = fit_predict(..., x[target])), le modele de la frontiere
        # 2019 predit le seul bloc 2019-2020 : meme matrice, donc memes bits (predire toutes les lignes puis garder
        # le bloc changeait le dernier bit de quelques probabilites). La fenetre de choix du seuil est dans ce bloc.
        block19 = wf.block_mask(rows, THRESHOLD_FRONTIER)
        if (selection & ~block19).any():
            sys.exit("La fenêtre de choix du seuil sort du pli 6 de la phase 4.")
        models = {}
        for cid, c in configs.items():
            x19 = x_v1 if c["features"] == "v1" else x2[THRESHOLD_FRONTIER]
            x21 = x_v1 if c["features"] == "v1" else x2[FREEZE_FRONTIER]
            model19 = wf.fit_model(c["kind"], c["params"], x19[train19], y[train19], w19[train19])
            scores19[cid] = np.full(len(rows), np.nan)
            scores19[cid][block19] = wf.predict(model19, x19[block19])
            models[cid] = wf.fit_model(c["kind"], c["params"], x21[train21], y[train21], w21[train21])

    # ---- seuils : modele 2019 sur la fenetre de choix (entrainement 2021 entre en 2019-2020) ----
    thresholds = {wf.ALL_ACCEPT: {"threshold": None, "acceptedShare": 1.0,
                                  "meanReturn": float(r[selection].mean())}}
    for n in (wf.STRATEGY_ONLY, V1, RETAINED):
        thresholds[n] = ml.choose_threshold(scores19[n][selection], r[selection])
    # « strategie seule » : on reporte l'ENSEMBLE des strategies acceptees a la frontiere 2019 (decision du
    # 2026-12-10) ; la version au seuil numerique est figee aussi, indicative. Les regressions gardent leur seuil.
    numeric = thresholds[wf.STRATEGY_ONLY]
    accepted_set, absent_ok = strategy_set(rates19, overall19, numeric["threshold"])
    known19 = sorted(rates19)
    all_kept = set(accepted_set) == set(known19) and absent_ok
    excluded_by_numeric = [{"strategy": k, "rate2019": rates19.get(k, overall19), "rate2021": v,
                            "difference": v - rates19.get(k, overall19)}
                           for k, v in sorted(rates21.items())
                           if accepted_by_set([k], accepted_set, absent_ok, known19)[0] and v < numeric["threshold"]]
    thresholds[STRATEGY_THRESHOLD] = dict(numeric, carryOver="valeur numérique", indicative=True)
    thresholds[wf.STRATEGY_ONLY] = dict(numeric, threshold=None, threshold2019=numeric["threshold"],
                                        carryOver="ensemble", acceptedStrategies=accepted_set,
                                        absentStrategyAccepted=absent_ok)
    carry = {"rule": STRATEGY_SET_RULE, "decision": CARRY_OVER_CHANGE, "decidedOn": "2026-12-10",
             "threshold2019": numeric["threshold"], "acceptedStrategies": accepted_set,
             "absentStrategyAccepted": absent_ok, "rates2019": rates19, "rates2021": rates21,
             "allStrategiesAccepted": bool(all_kept),
             "statement": ("Ici, toutes les stratégies sont acceptées : au test, « stratégie seule » accepte tous les "
                           "signaux, comme « tout accepter » ; ses probabilités (taux 2021) servent seulement à l'AUC "
                           "et au Brier.") if all_kept else
                          ("Stratégies acceptées au test par « stratégie seule » : " + ", ".join(accepted_set) + "."),
             "excludedByNumericThreshold": excluded_by_numeric,
             "previousFreeze": PREVIOUS_FREEZE}
    # Pour information (lignes d'entrainement seulement) : part acceptee sur la fenetre de choix par les objets de
    # 2021 avec les seuils reportes ; c'est cette mesure qui a montre le probleme du seuil numerique.
    with threadpool_limits(limits=1):
        window_2021 = {wf.ALL_ACCEPT: 1.0,
                       wf.STRATEGY_ONLY: float(accepted_by_set(strategies[selection], accepted_set, absent_ok,
                                                               known19).mean()),
                       STRATEGY_THRESHOLD: float((np.array([rates21.get(k, overall21) for k in strategies[selection]])
                                                  >= numeric["threshold"]).mean())}
        for cid, c in configs.items():
            x21 = x_v1 if c["features"] == "v1" else x2[FREEZE_FRONTIER]
            window_2021[cid] = float((wf.predict(models[cid], x21[selection]) >= thresholds[cid]["threshold"]).mean())
    window = {"frontierModel": f"{THRESHOLD_FRONTIER}-01-01", "from": f"{THRESHOLD_FRONTIER}-01-01",
              "to": "2020-12-31", "rows": int(selection.sum()),
              "rule": f"rendement moyen maximal des trades acceptés, au moins {int(ml.MIN_ACCEPTED_SHARE * 100)} % "
                      f"acceptés (meta_labeling.choose_threshold), modèle de la frontière {THRESHOLD_FRONTIER} "
                      f"appliqué aux lignes d'entraînement de la frontière {FREEZE_FRONTIER} entrées en "
                      f"{THRESHOLD_FRONTIER}-2020 ; seuil reporté sur le modèle de la frontière {FREEZE_FRONTIER}"}

    # ---- preuves (arret si l'une echoue : rien n'est ecrit) ----
    checks = phase4_check(Path(phase4_dir), info19, rows, scores19, train19, y, r)
    if not checks["identical"]:
        log(json.dumps(checks, ensure_ascii=False, indent=2))
        sys.exit("Les contrôles face à la phase 4 échouent : rien n'est figé.")
    val19 = block19
    occupancy = wf.state_occupancy(table21, f21, info21)
    occ_rows = occupancy_rows(occupancy)

    # ---- ecriture dans un dossier neuf ----
    out.mkdir(parents=True)
    (out / "hmm").mkdir()
    dataset = {"name": desc.get("name"), "file": desc["csvFile"], "sha256": dataset_sha, "rows": desc["rows"],
               "featureVersion": desc.get("featureVersion")}
    snapshot = {"id": desc["snapshotId"], "name": desc["snapshotName"], "sha256": desc["snapshotSha256"]}
    training = {"rows": int(train21.sum()), "weightSum": float(w21[train21].sum()), "instruments": training_symbols,
                "rule": "13 pilotes (BTC/USD exclu), trades fermés avant le 2021-01-01 (règle 1), purge exacte, "
                        f"marge de {wf.MARGIN_SESSIONS} séances avant la frontière (ResearchDatasetSplit.marginStart)"}
    feature_sets = {"v1": {"version": desc.get("featureVersion"), "columns": features_v1},
                    "v2": {"version": wf.FEATURES_V2, "columns": features_v2}}
    for cid, c in configs.items():
        folder = out / cid
        folder.mkdir()
        joblib.dump(models[cid], folder / "model.joblib")
        card = model_card(cid, c, thresholds[cid]["threshold"], dict(window, **thresholds[cid]), dataset, snapshot,
                          feature_sets[c["features"]], training)
        metrics = {"datasetSha256": dataset_sha, "approach": cid, "trainRows": training["rows"],
                   "weightSum": training["weightSum"], "thresholdChoice": dict(window, **thresholds[cid]),
                   "phase4Fold6": checks["fold6"]["approaches"][cid],
                   "note": "aucune mesure du test : le gel précède le test"}
        (folder / "model_card.json").write_text(json_text(card), encoding="utf-8")
        (folder / "metrics.json").write_text(json_text(metrics), encoding="utf-8")
    references = {
        wf.STRATEGY_ONLY: {"name": f"test-{extended}-{wf.STRATEGY_ONLY}", "approach": wf.STRATEGY_ONLY,
                           "label": APPROACH_LABELS[wf.STRATEGY_ONLY], "modelType": "STRATEGY_RATES",
                           "definition": wf.STRATEGY_ONLY_DEFINITION, "overall": overall21, "rates": rates21,
                           "carryOver": "ensemble", "acceptedStrategies": accepted_set,
                           "absentStrategyAccepted": absent_ok, "rates2019": rates19, "overall2019": overall19,
                           "threshold": None, "threshold2019": numeric["threshold"], "rule": STRATEGY_SET_RULE,
                           "decision": CARRY_OVER_CHANGE, "statement": carry["statement"],
                           "thresholdChoice": dict(window, **numeric),
                           "frontier": f"{FREEZE_FRONTIER}-01-01", "dataset": dataset, "training": training},
        STRATEGY_THRESHOLD: {"name": f"test-{extended}-{STRATEGY_THRESHOLD}", "approach": STRATEGY_THRESHOLD,
                             "label": APPROACH_LABELS[STRATEGY_THRESHOLD], "modelType": "STRATEGY_RATES",
                             "definition": wf.STRATEGY_ONLY_DEFINITION, "overall": overall21, "rates": rates21,
                             "carryOver": "valeur numérique", "indicative": True,
                             "threshold": numeric["threshold"], "thresholdChoice": dict(window, **numeric),
                             "frontier": f"{FREEZE_FRONTIER}-01-01", "dataset": dataset, "training": training},
        wf.ALL_ACCEPT: {"name": f"test-{extended}-{wf.ALL_ACCEPT}", "approach": wf.ALL_ACCEPT,
                        "label": APPROACH_LABELS[wf.ALL_ACCEPT], "modelType": "ALL_ACCEPT",
                        "definition": wf.ALL_ACCEPT_DEFINITION, "overall": overall21, "threshold": None,
                        "frontier": f"{FREEZE_FRONTIER}-01-01", "dataset": dataset, "training": training},
    }
    for n, card in references.items():
        (out / n).mkdir()
        (out / n / "model_card.json").write_text(json_text(card), encoding="utf-8")
    joblib.dump(hmm21, out / "hmm" / "hmm-2021.joblib")
    (out / "hmm" / "hmm-2021.json").write_text(json_text(info21), encoding="utf-8")
    (out / "hmm" / "hmm-2019.json").write_text(json_text(info19), encoding="utf-8")
    (out / "hmm" / "regimes-2021.csv").write_text(wf.csv_text(regime_records(table21), REGIME_CSV_COLUMNS),
                                                  encoding="utf-8", newline="")
    (out / "hmm" / "occupancy-2021.csv").write_text(wf.csv_text(occ_rows, OCCUPANCY_CSV_COLUMNS),
                                                    encoding="utf-8", newline="")
    score_records = [{"id": rows.id[i], "symbol": rows.symbol[i], "strategy": rows.strategy[i],
                      "entry_date": day(rows.entry_date[i]), "exit_date": day(rows.exit_date[i]),
                      "label": int(y[i]), "return_rate": float(r[i]), "in_threshold_window": bool(selection[i]),
                      "p_" + wf.STRATEGY_ONLY: scores19[wf.STRATEGY_ONLY][i], "p_" + V1: scores19[V1][i],
                      "p_" + RETAINED: scores19[RETAINED][i]} for i in np.flatnonzero(val19)]
    (out / "scores-2019.csv").write_text(wf.csv_text(score_records, SCORE_CSV_COLUMNS), encoding="utf-8",
                                         newline="")
    train_records = [{"id": rows.id[i], "symbol": rows.symbol[i], "strategy": rows.strategy[i],
                      "entry_date": day(rows.entry_date[i]), "exit_date": day(rows.exit_date[i]),
                      "label": int(y[i]), "weight": float(w21[i])} for i in np.flatnonzero(train21)]
    (out / "training.csv").write_text(
        wf.csv_text(train_records, ["id", "symbol", "strategy", "entry_date", "exit_date", "label", "weight"]),
        encoding="utf-8", newline="")

    flagged = [o for o in occ_rows if o["below2pct"]]
    files = {p.relative_to(out).as_posix(): file_sha256(p) for p in sorted(out.rglob("*")) if p.is_file()}
    manifest = {
        "name": f"test-{extended}",
        "frozenAt": datetime.datetime.now().astimezone().isoformat(timespec="seconds"),
        "durationSeconds": round((datetime.datetime.now() - started).total_seconds(), 1),
        "purpose": "Modèles, seuils et HMM figés AVANT le test sur les instruments jamais vus (phase 5). Le jeu de "
                   f"données de {extended} n'existait pas au moment du gel ; aucune ligne du test n'a été lue.",
        "scripts": script_hashes(),
        "scriptHash": "SHA-256 des lignes jointes par \\n (indépendant des fins de ligne)",
        "inputs": {
            "dataset": dict(dataset, snapshot=snapshot),
            "pilotPrices": {"file": pdesc["csvFile"], "sha256": pilot_prices_sha, "rows": pdesc["rows"]},
            "extendedPrices": {"file": edesc["csvFile"], "sha256": extended_sha, "rows": edesc["rows"],
                               "snapshot": {"id": edesc["snapshotId"], "name": edesc["snapshotName"],
                                            "sha256": edesc["snapshotSha256"]},
                               "readForFreeze": "les 26 instruments du test seulement, coupés au 2020-12-31 à la "
                                                "lecture"},
            "controls": {"file": relative_to(controls_path, data_dir), "sha256": controls_sha,
                         "script": controls_doc["script"], "generatedAt": controls_doc["generatedAt"],
                         "equivalence": equivalence},
            "phase4": dict(checks["phase4"], dir=relative_to(phase4_dir, data_dir)),
        },
        "instruments": {"training": training_symbols, "test": test_symbols,
                        "excluded": [{"symbol": wf.UNSEEN_SYMBOL, "reason": "exclu partout (décision du 2026-12-03)"}]
                        + [{"symbol": e["symbol"], "reason": "; ".join(e["reasons"])}
                           for e in controls_doc["result"]["exclusions"]]},
        "ruleOne": rule_one,
        "training": dict(training, frontier=f"{FREEZE_FRONTIER}-01-01"),
        "thresholdModel": {"frontier": f"{THRESHOLD_FRONTIER}-01-01", "trainRows": int(train19.sum()),
                           "weightSum": float(w19[train19].sum())},
        "thresholds": {n: dict(thresholds[n], label=APPROACH_LABELS[n],
                               carryOver=thresholds[n].get("carryOver", "aucun seuil" if n == wf.ALL_ACCEPT
                                                           else "valeur numérique"))
                       for n in APPROACHES},
        "thresholdWindow": window,
        "strategyOnlyCarryOver": carry,
        "windowAcceptedShareWith2021Models": {
            "note": "pour information : part acceptée sur la fenêtre de choix (lignes d'entraînement du modèle 2021) "
                    "par les objets de 2021 avec les seuils ou l'ensemble reportés",
            "shares": window_2021},
        "approaches": {n: APPROACH_LABELS[n] for n in APPROACHES},
        "features": feature_sets,
        "hmm": {"procedure": "phase 3 (regimes.py) : rendement log du jour et volatilité 20 jours, HMM gaussien à 3 "
                             "états, covariance full, graines 0 à 9, meilleure vraisemblance, un seul cœur ; appris "
                             "sur les seules séances avant la frontière ; au test, seulement appliqué (filtre avant)",
                "seeds": list(seeds), "minTrainSessions": wf.MIN_HMM_SESSIONS,
                "frontier2021": {"instruments": len(info21),
                                 "untrained": sorted(s for s, v in info21.items() if not v["trained"])},
                "occupancy": {"definition": "part des jours d'apprentissage où chaque case est la plus probable "
                                            "(filtre avant) ; état signalé sous 2 %, rien n'est corrigé",
                              "file": "hmm/occupancy-2021.csv",
                              "flagged": [{k: o[k] for k in ("symbol", "state", "share", "days")} for o in flagged]}},
        "checks": {"phase4": checks, "pilotPriceLines": {
            "sha256": pilot_lines[0], "rows": pilot_lines[1], "symbols": pilot_symbols,
            "identicalIn": f"research-prices-{extended}.csv"},
            "selectionInsidePhase4Fold6": True,
            "noTestInstrumentInTraining": {"trainingSymbols": training_symbols, "testSymbols": test_symbols,
                                           "intersection": sorted(set(training_symbols) & set(test_symbols)),
                                           "trainingRowsOfTestInstruments": int(rows.symbol[train21]
                                                                                .isin(test_symbols).sum())},
            "pricesUsedThrough": {
                "pilots": day(pilot_cut.date.max()), "newInstruments": day(new_cut.date.max()),
                "hmm2021": day(hmm_prices.date.max()), "trainingExitsThrough": day(rows.exit_date[train21].max()),
                "note": "les fichiers de prix sont lus en entier, mais les lignes du 2021-01-01 ou après sont "
                        "écartées à la lecture, avant tout calcul (règle 1 pour les pilotes, cut_prices pour les "
                        "nouveaux instruments, check_cut avant les HMM) ; test pytest : multiplier ces prix par 3 "
                        "ne change aucun fichier figé"}},
        "testRules": TEST_RULES,
        "limits": LIMITS,
        "instrumentNotes": INSTRUMENT_NOTES,
        "dataNotes": DATA_NOTES + FREEZE_DATA_NOTES,
        "files": files,
        "versions": {"python": platform.python_version(), "numpy": np.__version__, "pandas": pd.__version__,
                     "scikit-learn": wf.sklearn.__version__, "hmmlearn": rg.hmmlearn.__version__,
                     "joblib": joblib.__version__},
        "pipFreeze": wf.pip_freeze(),
    }
    (out / MANIFEST).write_text(json_text(manifest), encoding="utf-8")
    print_freeze(manifest, file_sha256(out / MANIFEST), log)
    return manifest


def print_freeze(manifest, manifest_sha, log=print):
    log(f"Gel écrit : manifeste {manifest_sha}")
    for n in APPROACHES:
        t = manifest["thresholds"][n]
        rule = (f"ensemble {', '.join(t['acceptedStrategies'])} (seuil 2019 {t['threshold2019']})"
                if t.get("carryOver") == "ensemble" else f"seuil {t['threshold']}")
        log(f"  {APPROACH_LABELS[n]} : {rule}, part acceptée {ml.pct(t['acceptedShare'])}, "
            f"rendement moyen {ml.pct(t['meanReturn'])} sur la fenêtre de choix")
    carry = manifest["strategyOnlyCarryOver"]
    log(f"  {carry['statement']}")
    for e in carry["excludedByNumericThreshold"]:
        log(f"  Écarté par le seuil numérique : {e['strategy']} ({e['rate2019']:.7f} en 2019, {e['rate2021']:.7f} en "
            f"2021, écart {e['difference']:.7f})")
    eq = manifest["inputs"]["controls"]["equivalence"]
    log(f"  Liste des contrôles {manifest['inputs']['controls']['file']} : "
        + (eq["statement"] if eq else "sans preuve d'équivalence (aucun --controls-origin)"))
    c = manifest["checks"]["phase4"]
    log(f"  HMM {THRESHOLD_FRONTIER} identiques à la phase 4 : {c['hmm2019']['identical']} "
        f"({c['hmm2019']['instruments']} instruments) ; pli 6 identique : "
        f"{all(a['identical'] for a in c['fold6']['approaches'].values())} ({c['fold6']['rows']} trades)")
    flagged = manifest["hmm"]["occupancy"]["flagged"]
    log(f"  États sous 2 % des jours d'apprentissage (frontière {FREEZE_FRONTIER}) : "
        + ("aucun" if not flagged else ", ".join(f"{o['symbol']} {o['state']} {ml.pct(o['share'])}"
                                                    for o in flagged)))


# ===================== phase 5, etape 4 : le test (evaluate), lance une seule fois =====================
# evaluate ne contient AUCUN apprentissage : il verifie le manifeste, charge les fichiers figes, applique les HMM
# figes (filtre avant), predit, puis mesure. Les tests pytest le lancent avec les fonctions d'apprentissage remplacees
# par une erreur.

RESULT_COLUMNS = ["block", "approach", "acceptance", "threshold", "rows", "accepted", "acceptedShare", "auc", "brier",
                  "precisionAccepted", "meanReturnAccepted", "meanReturnAll", "delta", "ciLow", "ciHigh", "months"]
COMPARISON_COLUMNS = ["block", "comparison", "a", "b", "meanGap", "ciLow", "ciHigh", "decisive", "conclusion"]


def verify_frozen(frozen: Path):
    """Manifeste et empreinte de chaque fichier fige ; arret si un fichier manque, a change ou s'ajoute."""
    manifest_path = frozen / MANIFEST
    if not manifest_path.exists():
        sys.exit(f"{manifest_path} absent : rien n'est figé.")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    present = {p.relative_to(frozen).as_posix() for p in frozen.rglob("*") if p.is_file()} - {MANIFEST}
    if present != set(manifest["files"]):
        sys.exit(f"Fichiers figés en plus ou en moins : {sorted(present ^ set(manifest['files']))}.")
    changed = sorted(f for f, sha in manifest["files"].items() if file_sha256(frozen / f) != sha)
    if changed:
        sys.exit(f"Fichiers figés modifiés depuis le gel : {', '.join(changed)}.")
    return manifest, file_sha256(manifest_path)


def git_text(module_dir: Path, *args):
    """Sortie d'une commande git lancee dans le dossier du script (lecture seule)."""
    done = subprocess.run(["git", "-C", str(module_dir), *args], capture_output=True)
    if done.returncode != 0:
        sys.exit(f"git {' '.join(args)} a échoué : {done.stderr.decode('utf-8', 'replace').strip()}")
    return done.stdout.decode("utf-8")


def commit_info(commit, manifest_sha, module_dir=None):
    """
    Commit du gel : il doit exister, citer l'empreinte complete du manifeste dans son message, et contenir les
    scripts du gel. Pour chaque script, empreinte (lignes jointes par \\n) de la version commitee, de la version sur le
    disque et de celle du manifeste. Lecture seule : git rev-parse, git log, git show.
    """
    module_dir = Path(__file__).resolve().parent if module_dir is None else Path(module_dir)
    full = git_text(module_dir, "rev-parse", "--verify", f"{commit}^{{commit}}").strip()
    message = git_text(module_dir, "log", "-1", "--format=%B", full)
    date = git_text(module_dir, "log", "-1", "--format=%cI", full).strip()
    if manifest_sha not in message:
        sys.exit(f"Le message du commit {full[:8]} ne cite pas le manifeste {manifest_sha} : ce n'est pas le commit "
                 "du gel.")
    scripts = {}
    for f in SCRIPTS:
        committed = rg.sha256_lines(git_text(module_dir, "show", f"{full}:./{f}"))
        scripts[f] = {"committed": committed, "disk": script_sha256(module_dir / f),
                      "sameAsCommit": committed == script_sha256(module_dir / f)}
    return {"commit": full, "date": date, "message": message.strip(), "manifestCited": True, "scripts": scripts}


def acceptance_rules(cards):
    """
    Regle d'acceptation figee de chaque approche, lue dans sa fiche : « ensemble » pour « strategie seule » (strategies
    acceptees a la frontiere 2019), seuil numerique pour les autres (aucun pour « tout accepter »).
    """
    rules = {}
    for n in APPROACHES:
        card = cards[n]
        if card.get("carryOver") == "ensemble":
            rules[n] = {"kind": "ensemble", "acceptedStrategies": card["acceptedStrategies"],
                        "absentStrategyAccepted": card["absentStrategyAccepted"],
                        "knownStrategies": sorted(card["rates2019"]), "threshold": None}
        else:
            rules[n] = {"kind": "seuil" if card["threshold"] is not None else "tout", "threshold": card["threshold"]}
    return rules


def rule_text(rule):
    if rule["kind"] == "ensemble":
        return "ensemble : " + " ".join(rule["acceptedStrategies"])
    return "tout" if rule["kind"] == "tout" else f"seuil {rule['threshold']!r}"


def accepted_mask(rule, p, strategies):
    """Signaux acceptes par une regle figee (probabilite >= seuil, ou strategie dans l'ensemble)."""
    if rule["kind"] == "ensemble":
        return accepted_by_set(strategies, rule["acceptedStrategies"], rule["absentStrategyAccepted"],
                               rule["knownStrategies"])
    return np.ones(len(p), bool) if rule["threshold"] is None else p >= rule["threshold"]


def fold_measures(p, y, r, accepted):
    """Mesures de walk_forward.evaluate_fold, avec un masque d'acceptation donne (memes formules)."""
    measures, _ = wf.evaluate_fold(p, y, r, None)        # AUC, Brier et moyenne de tous : sans lien avec l'acceptation
    n_acc = int(accepted.sum())
    mean_acc = float(r[accepted].mean()) if n_acc else 0.0
    measures.update(validationAccepted=n_acc, validationAcceptedShare=float(accepted.mean()),
                    precisionAccepted=float(y[accepted].mean()) if n_acc else float("nan"),
                    meanReturnAccepted=mean_acc, delta=mean_acc - measures["meanReturnAll"])
    return measures


def conclusion(gap, ci_low, yes, no):
    """Regle de conclusion : apport seulement si l'ecart moyen est > 0 ET la borne basse de l'IC apparie > 0."""
    return yes if (gap > 0 and ci_low > 0) else no


def block_masks(rows, test_symbols, training_symbols):
    entry = rows.entry_date
    new = rows.symbol.isin(test_symbols)
    pilots = rows.symbol.isin(training_symbols)
    return {"principal": (new & (entry >= TEST_START)).to_numpy(),
            "secondaire": (new & (entry >= SECONDARY_START) & (entry < TEST_START)).to_numpy(),
            "information": (pilots & (entry >= TEST_START)).to_numpy()}


def frozen_scores(rows, models, cards, table, features_v1):
    """Probabilites des approches, avec les seuls objets figes (taux 2021 pour les deux « strategie seule »)."""
    x_v1 = rows[features_v1].to_numpy(dtype=float)
    x_v2 = np.column_stack([x_v1, wf.with_regimes(rows, table)])
    def rates(card):
        return np.array([card["rates"].get(k, card["overall"]) for k in rows.strategy], dtype=float)
    return {wf.ALL_ACCEPT: np.full(len(rows), float(cards[wf.ALL_ACCEPT]["overall"])),
            wf.STRATEGY_ONLY: rates(cards[wf.STRATEGY_ONLY]),
            STRATEGY_THRESHOLD: rates(cards[STRATEGY_THRESHOLD]),
            V1: wf.predict(models[V1], x_v1),
            RETAINED: wf.predict(models[RETAINED], x_v2)}


def block_results(block, mask, rows, scores, rules, draws=wf.BOOTSTRAP_DRAWS):
    """Mesures, bootstrap par mois (memes tirages pour toutes les approches) et comparaisons appariees d'un bloc."""
    y = rows.label.to_numpy().astype(int)[mask]
    r = rows.return_rate.to_numpy(dtype=float)[mask]
    strategies = rows.strategy.to_numpy()[mask]
    if len(y) == 0:
        return [], [], {}
    months = rows.entry_date[mask].dt.to_period("M").to_numpy()
    month_list = sorted(set(months))
    month_index = {m: k for k, m in enumerate(month_list)}
    month_of = np.array([month_index[m] for m in months])
    m = len(month_list)
    mult = wf.month_multiplicities([m], draws)
    results, boot, accepted = [], {}, {}
    for n in APPROACHES:
        acc = accepted_mask(rules[n], scores[n][mask], strategies)
        measures = fold_measures(scores[n][mask], y, r, acc)
        parts = [(np.bincount(month_of, minlength=m).astype(float), np.bincount(month_of, weights=r, minlength=m),
                  np.bincount(month_of[acc], minlength=m).astype(float),
                  np.bincount(month_of[acc], weights=r[acc], minlength=m))]
        boot[n] = wf.bootstrap_mean_delta(parts, mult)
        lo, hi = wf.interval(boot[n])
        accepted[n] = acc
        results.append({"block": block["id"], "approach": n, "acceptance": rule_text(rules[n]),
                        "threshold": rules[n]["threshold"],
                        "rows": measures["validationRows"], "accepted": measures["validationAccepted"],
                        "acceptedShare": measures["validationAcceptedShare"], "auc": measures["auc"],
                        "brier": measures["brier"], "precisionAccepted": measures["precisionAccepted"],
                        "meanReturnAccepted": measures["meanReturnAccepted"],
                        "meanReturnAll": measures["meanReturnAll"], "delta": measures["delta"],
                        "ciLow": lo, "ciHigh": hi, "months": m})
    by = {x["approach"]: x for x in results}
    comparisons = []
    for c in COMPARISONS:
        gap = by[c["a"]]["delta"] - by[c["b"]]["delta"]
        lo, hi = wf.interval(boot[c["a"]] - boot[c["b"]])
        verdict = conclusion(gap, lo, c["yes"], c["no"])
        comparisons.append({"block": block["id"], "comparison": c["id"], "a": c["a"], "b": c["b"], "meanGap": gap,
                            "ciLow": lo, "ciHigh": hi, "decisive": block["decisive"],
                            "conclusion": verdict if block["decisive"] else f"indicatif : {verdict}"})
    return results, comparisons, accepted


def regime_prefix_check(table, frozen: Path, manifest):
    """
    Les HMM figes, appliques par le test a toute la serie, doivent redonner jusqu'au 2020-12-31 les variables de
    regime calculees au gel (filtre avant : un jour ne depend que du passe). Prouve qu'aucun HMM n'est reappris.
    """
    prefix = table[table.signal_date < TEST_START]
    text = wf.csv_text(regime_records(prefix), REGIME_CSV_COLUMNS)
    frozen_text = (frozen / "hmm" / "regimes-2021.csv").read_bytes().decode("utf-8")
    identical = text == frozen_text
    out = {"identical": identical, "rows": int(len(prefix)),
           "sha256": hashlib.sha256(text.encode("utf-8")).hexdigest(),
           "frozenSha256": manifest["files"]["hmm/regimes-2021.csv"]}
    if not identical:
        a = pd.read_csv(io.StringIO(text))
        b = pd.read_csv(io.StringIO(frozen_text))
        same_keys = len(a) == len(b) and (a[["symbol", "date"]].to_numpy() == b[["symbol", "date"]].to_numpy()).all()
        out["sameDates"] = bool(same_keys)
        if same_keys:
            out["maxAbsDifference"] = float(np.nanmax(np.abs(a[wf.REGIME_COLUMNS].to_numpy(float)
                                                              - b[wf.REGIME_COLUMNS].to_numpy(float))))
    return out


def evaluate(data_dir: Path, frozen: Path, out=None, extended=EXTENDED_NAME, draws=wf.BOOTSTRAP_DRAWS, relance=None,
             controle=False, commit=None, log=print):
    """Sous-commande evaluate : le test sur les instruments jamais vus, avec les seuls fichiers figes."""
    started = datetime.datetime.now()
    data_dir, frozen = Path(data_dir), Path(frozen)
    official = frozen.parent / "test"
    out = Path(out) if out else official
    if out.exists():
        sys.exit(f"{out} existe déjà : un test n'est jamais écrasé.")
    manifest, manifest_sha = verify_frozen(frozen)
    if not commit:
        sys.exit("--commit est obligatoire : le test ne part que d'un gel commité.")
    git = commit_info(commit, manifest_sha)
    scripts = script_hashes()
    changed_scripts = sorted(k for k, v in scripts.items()
                             if manifest["scripts"].get(k) != v or not git["scripts"][k]["sameAsCommit"]
                             or git["scripts"][k]["committed"] != manifest["scripts"].get(k))
    if changed_scripts and not relance:
        sys.exit(f"Scripts différents du gel ou du commit {git['commit'][:8]} ({', '.join(changed_scripts)}) : "
                 "relance seulement avec --relance \"raison\".")
    if controle and not official.exists():
        sys.exit("--controle compare au premier lancement, qui n'existe pas encore.")
    if official.exists() and out.resolve() != official.resolve() and not (controle or relance):
        sys.exit(f"Le test a déjà été lancé ({official}) : second lancement seulement avec --controle (contrôle "
                 "de reproductibilité) ou --relance \"raison\".")

    # ---- entrees du test : jeu et prix d'etendu-v1, verifies contre le manifeste ----
    rows_all, desc, dataset_sha = wf.load_dataset(data_dir, extended)
    prices, pdesc, prices_sha = rg.load_prices(data_dir, extended)
    expected_prices = manifest["inputs"]["extendedPrices"]
    if prices_sha != expected_prices["sha256"]:
        sys.exit("Les prix d'etendu-v1 ne sont pas ceux du gel.")
    if desc["snapshotSha256"] != expected_prices["snapshot"]["sha256"]:
        sys.exit("Le jeu de données du test ne vient pas de l'instantané du gel.")
    pilot_check = manifest["checks"]["pilotPriceLines"]
    lines_sha, lines_rows = price_lines_sha256(data_dir, extended, set(pilot_check["symbols"]))
    if (lines_sha, lines_rows) != (pilot_check["sha256"], pilot_check["rows"]):
        sys.exit("Les lignes des pilotes dans les prix d'etendu-v1 diffèrent de celles notées au gel.")
    features_v1 = wf.v1_columns(desc)
    if features_v1 != manifest["features"]["v1"]["columns"]:
        sys.exit("Les variables du jeu de données du test ne sont pas celles des modèles figés.")
    test_symbols, training_symbols = manifest["instruments"]["test"], manifest["instruments"]["training"]
    rows = rows_all[rows_all.symbol != wf.UNSEEN_SYMBOL]
    rows = rows.sort_values(["symbol", "strategy", "entry_date"], kind="stable").reset_index(drop=True)
    unknown = sorted(set(rows.symbol) - set(test_symbols) - set(training_symbols))
    if unknown:
        sys.exit(f"Instruments inconnus du gel dans le jeu du test : {', '.join(unknown)}.")
    training_ids = set(pd.read_csv(frozen / "training.csv", usecols=["id"]).id)

    # ---- objets figes : modeles, references, seuils, HMM (aucun apprentissage) ----
    models = {n: joblib.load(frozen / n / "model.joblib") for n in (V1, RETAINED)}
    cards = {n: json.loads((frozen / n / "model_card.json").read_text(encoding="utf-8")) for n in APPROACHES}
    thresholds = {n: cards[n]["threshold"] for n in APPROACHES}
    rules = acceptance_rules(cards)
    hmm = joblib.load(frozen / "hmm" / "hmm-2021.joblib")
    hmm_prices = prices[prices.symbol.isin(set(training_symbols) | set(test_symbols))]
    hmm_prices = hmm_prices.sort_values(["symbol", "date"], kind="stable").reset_index(drop=True)
    with threadpool_limits(limits=1):
        table = wf.regime_table(hmm, hmm_prices)
        prefix = regime_prefix_check(table, frozen, manifest)
        scores = frozen_scores(rows, models, cards, table, features_v1)

    # ---- blocs, mesures, comparaisons ----
    masks = block_masks(rows, test_symbols, training_symbols)
    tested_ids = set(rows.id[masks["principal"] | masks["secondaire"] | masks["information"]])
    overlap = sorted(tested_ids & training_ids)
    if overlap:
        sys.exit(f"{len(overlap)} trade(s) du test sont dans l'entraînement figé.")
    results, comparisons, accepted = [], [], {}
    for block in BLOCKS:
        res, comp, acc = block_results(block, masks[block["id"]], rows, scores, rules, draws)
        results += res
        comparisons += comp
        accepted[block["id"]] = acc
    principal = [c for c in comparisons if c["block"] == "principal"]
    decision = {c["comparison"]: c["conclusion"] for c in principal}

    # ---- sorties (dossier neuf) ----
    out.mkdir(parents=True)
    prediction_records = []
    y = rows.label.to_numpy().astype(int)
    r = rows.return_rate.to_numpy(dtype=float)
    for block in BLOCKS:
        idx = np.flatnonzero(masks[block["id"]])
        for k, i in enumerate(idx):
            rec = {"block": block["id"], "id": rows.id[i], "symbol": rows.symbol[i], "category": rows.category[i],
                   "strategy": rows.strategy[i], "signal_date": day(rows.signal_date[i]),
                   "entry_date": day(rows.entry_date[i]), "exit_date": day(rows.exit_date[i]),
                   "label": int(y[i]), "return_rate": float(r[i])}
            for n in APPROACHES:
                rec["p_" + n] = float(scores[n][i])
                rec["accepted_" + n] = bool(accepted[block["id"]][n][k]) if accepted[block["id"]] else None
            prediction_records.append(rec)
    prediction_columns = (["block", "id", "symbol", "category", "strategy", "signal_date", "entry_date", "exit_date",
                           "label", "return_rate"] + ["p_" + n for n in APPROACHES]
                          + ["accepted_" + n for n in APPROACHES])
    texts = {"results.csv": wf.csv_text(results, RESULT_COLUMNS),
             "comparisons.csv": wf.csv_text(comparisons, COMPARISON_COLUMNS),
             "predictions.csv": wf.csv_text(prediction_records, prediction_columns)}
    for f, text in texts.items():
        (out / f).write_text(text, encoding="utf-8", newline="")
    counts = {b["id"]: {"trades": int(masks[b["id"]].sum()),
                        "instruments": int(rows.symbol[masks[b["id"]]].nunique())} for b in BLOCKS}
    description = {
        "name": f"test-{extended}",
        "generatedAt": datetime.datetime.now().astimezone().isoformat(timespec="seconds"),
        "durationSeconds": round((datetime.datetime.now() - started).total_seconds(), 1),
        "run": "contrôle" if controle else ("relance" if relance else "premier lancement"),
        "relance": None if not relance else {"reason": relance, "changedScripts": changed_scripts,
                                             "scriptsNow": scripts, "scriptsAtFreeze": manifest["scripts"]},
        "frozen": {"manifestSha256": manifest_sha, "frozenAt": manifest["frozenAt"], "files": manifest["files"]},
        "commit": git,
        "inputs": {"dataset": {"file": desc["csvFile"], "sha256": dataset_sha, "rows": desc["rows"]},
                   "prices": {"file": pdesc["csvFile"], "sha256": prices_sha, "rows": pdesc["rows"]},
                   "snapshot": {"id": desc["snapshotId"], "name": desc["snapshotName"],
                                "sha256": desc["snapshotSha256"]}},
        "checks": {"frozenFilesIdentical": True, "pilotPriceLinesIdentical": True,
                   "regimesUpTo2020IdenticalToFreeze": prefix, "testTradesInTraining": len(overlap),
                   "excluded": wf.UNSEEN_SYMBOL},
        "thresholds": thresholds,
        "acceptanceRules": rules,
        "strategyOnlyCarryOver": manifest["strategyOnlyCarryOver"],
        "counts": counts,
        "rules": manifest["testRules"],
        "results": results,
        "comparisons": comparisons,
        "decision": decision,
        "limits": manifest["limits"],
        "instrumentNotes": manifest["instrumentNotes"],
        "dataNotes": manifest["dataNotes"],
        "outputs": {f: rg.sha256_lines(text) for f, text in texts.items()},
        "versions": {"python": platform.python_version(), "numpy": np.__version__, "pandas": pd.__version__,
                     "scikit-learn": wf.sklearn.__version__, "hmmlearn": rg.hmmlearn.__version__,
                     "joblib": joblib.__version__},
        "pipFreeze": wf.pip_freeze(),
    }
    report = report_html(description, manifest)
    (out / "report.html").write_text(report, encoding="utf-8", newline="")
    if controle:
        description["controlComparison"] = compare_runs(official, texts, report, description)
    (out / "description.json").write_text(json_text(description), encoding="utf-8")
    for c in principal:
        log(f"{c['comparison']} : écart moyen {ml.pct(c['meanGap'])}, IC 95 % [{ml.pct(c['ciLow'])} ; "
            f"{ml.pct(c['ciHigh'])}] -> {c['conclusion']}")
    if controle:
        log(f"Contrôle : {description['controlComparison']}")
    log(f"Sorties écrites dans {out}")
    return description


def compare_runs(official: Path, texts, report, description):
    """Second lancement de controle : memes sorties, octet pour octet, que le premier (description sans ses dates)."""
    same = {f: (official / f).read_bytes().decode("utf-8") == text for f, text in texts.items()}
    same["report.html"] = (official / "report.html").read_bytes().decode("utf-8") == report
    first = json.loads((official / "description.json").read_text(encoding="utf-8"))
    mine = json.loads(json_text(description))
    ignored = {"generatedAt", "durationSeconds", "run", "controlComparison"}
    same["description.json (hors dates et type de lancement)"] = all(
        json.dumps(first.get(k), sort_keys=True) == json.dumps(mine.get(k), sort_keys=True)
        for k in set(first) | set(mine) if k not in ignored)
    return {"identical": all(same.values()), "files": same}


def report_html(d, manifest):
    """Rapport du test (sans date de generation : identique d'un lancement de controle a l'autre)."""
    esc = html_lib.escape

    def num(x, pct_=False, digits=3):
        if x is None or (isinstance(x, float) and np.isnan(x)):
            return "—"
        return ml.pct(x) if pct_ else f"{x:.{digits}f}"

    parts = [
        "<!DOCTYPE html><html lang='fr'><head><meta charset='utf-8'><title>Phase 5 : test sur des instruments "
        "jamais vus</title><style>body{font-family:sans-serif;max-width:1100px;margin:2em auto;line-height:1.45}"
        "table{border-collapse:collapse;margin:1em 0}td,th{border:1px solid #bbb;padding:4px 8px;text-align:right}"
        "th:first-child,td:first-child{text-align:left}.decision{font-size:1.15em;font-weight:bold}</style></head>"
        "<body>",
        f"<h1>Phase 5 : test du meta-labeling sur {len(manifest['instruments']['test'])} instruments jamais vus</h1>",
        f"<p>Gel du {esc(manifest['frozenAt'])}, manifeste <code>{esc(d['frozen']['manifestSha256'])}</code>, "
        f"commité dans <code>{esc(d['commit']['commit'])}</code> ({esc(d['commit']['date'])}). "
        f"Instantané {esc(d['inputs']['snapshot']['name'])} (<code>{esc(d['inputs']['snapshot']['sha256'])}</code>)."
        "</p>",
    ]
    if d["relance"]:
        parts.append(f"<p><b>Relance</b> : {esc(d['relance']['reason'])} (scripts modifiés depuis le gel : "
                     f"{esc(', '.join(d['relance']['changedScripts']) or 'aucun')}).</p>")
    parts.append("<h2>Conclusion (bloc principal)</h2>")
    for c in [c for c in d["comparisons"] if c["block"] == "principal"]:
        label = next(x["label"] for x in COMPARISONS if x["id"] == c["comparison"])
        parts.append(f"<p class='decision'>{esc(c['conclusion'])}</p><p>{esc(label)} : écart moyen "
                     f"{num(c['meanGap'], True)} par trade, IC apparié à 95 % [{num(c['ciLow'], True)} ; "
                     f"{num(c['ciHigh'], True)}].</p>")
    parts.append(f"<p>Règle écrite avant le test : {esc(TEST_RULES['conclusion'])}</p>")
    carry = d["strategyOnlyCarryOver"]
    parts.append("<h2>Report de « stratégie seule » (changement décidé avant le test)</h2>"
                 f"<p>{esc(carry['decision'])}</p><p>{esc(carry['rule'])}</p><p><b>{esc(carry['statement'])}</b></p>")
    if carry["excludedByNumericThreshold"]:
        parts.append("<table><tr><th>Stratégie écartée par le seuil numérique</th><th>Taux 2019</th><th>Taux 2021</th>"
                     "<th>Écart</th></tr>"
                     + "".join(f"<tr><td>{esc(e['strategy'])}</td><td>{e['rate2019']:.7f}</td><td>{e['rate2021']:.7f}"
                               f"</td><td>{e['difference']:.7f}</td></tr>" for e in carry["excludedByNumericThreshold"])
                     + f"</table><p>Seuil choisi à la frontière 2019 : {carry['threshold2019']!r}.</p>")
    parts.append("<h2>Règles d'acceptation figées</h2><table><tr><th>Approche</th><th>Règle</th><th>Rôle</th></tr>")
    for n in APPROACHES:
        role = ("indicative, sans effet sur la conclusion" if n in INDICATIVE else
                "référence" if n in (wf.ALL_ACCEPT, wf.STRATEGY_ONLY, V1) else "configuration retenue")
        parts.append(f"<tr><td>{esc(APPROACH_LABELS[n])}</td><td>{esc(rule_text(d['acceptanceRules'][n]))}</td>"
                     f"<td>{esc(role)}</td></tr>")
    parts.append("</table>")
    for block in BLOCKS:
        res = [x for x in d["results"] if x["block"] == block["id"]]
        parts.append(f"<h2>{esc(block['label'])}</h2><p>{d['counts'][block['id']]['trades']} trades, "
                     f"{d['counts'][block['id']]['instruments']} instruments"
                     + ("" if block["decisive"] else " ; résultats indicatifs, ils ne décident rien") + ".</p>")
        if not res:
            parts.append("<p>Aucun trade.</p>")
            continue
        parts.append("<table><tr><th>Approche</th><th>Trades</th><th>Acceptés</th><th>Part acceptée</th><th>AUC</th>"
                     "<th>Brier</th><th>Précision des acceptés</th><th>Rendement moyen des acceptés</th>"
                     "<th>Écart à « tout accepter »</th><th>IC 95 %</th></tr>")
        for x in res:
            parts.append(f"<tr><td>{esc(APPROACH_LABELS[x['approach']])}</td><td>{x['rows']}</td><td>{x['accepted']}"
                         f"</td><td>{num(x['acceptedShare'], True)}</td><td>{num(x['auc'])}</td><td>{num(x['brier'], digits=4)}</td>"
                         f"<td>{num(x['precisionAccepted'], True)}</td><td>{num(x['meanReturnAccepted'], True)}</td>"
                         f"<td>{num(x['delta'], True)}</td><td>[{num(x['ciLow'], True)} ; {num(x['ciHigh'], True)}]"
                         "</td></tr>")
        parts.append("</table><table><tr><th>Comparaison appariée</th><th>Écart moyen</th><th>IC 95 %</th>"
                     "<th>Lecture</th></tr>")
        for c in [c for c in d["comparisons"] if c["block"] == block["id"]]:
            label = next(x["label"] for x in COMPARISONS if x["id"] == c["comparison"])
            parts.append(f"<tr><td>{esc(label)}</td><td>{num(c['meanGap'], True)}</td><td>[{num(c['ciLow'], True)}"
                         f" ; {num(c['ciHigh'], True)}]</td><td>{esc(c['conclusion'])}</td></tr>")
        parts.append("</table>")
    prefix = d["checks"]["regimesUpTo2020IdenticalToFreeze"]
    same = all(v["sameAsCommit"] for v in d["commit"]["scripts"].values())
    parts.append("<h2>Contrôles</h2><ul>"
                 "<li>Fichiers figés : empreintes identiques au manifeste.</li>"
                 f"<li>Commit du gel <code>{esc(d['commit']['commit'])}</code> : son message cite le manifeste ; "
                 f"scripts sur le disque {'identiques' if same else 'DIFFÉRENTS'} à ceux du commit "
                 f"({esc(', '.join(d['commit']['scripts']))}).</li>"
                 "<li>Lignes des pilotes dans les prix d'etendu-v1 : identiques à celles notées au gel.</li>"
                 f"<li>Régimes jusqu'au 2020-12-31 recalculés par les HMM figés : "
                 f"{'identiques au gel' if prefix['identical'] else 'DIFFÉRENTS du gel'} ({prefix['rows']} lignes)."
                 "</li>"
                 f"<li>Trades du test présents dans l'entraînement figé : {d['checks']['testTradesInTraining']}.</li>"
                 f"<li>{esc(d['checks']['excluded'])} exclu partout.</li></ul>")
    parts.append("<h2>Limites</h2><ul>" + "".join(f"<li>{esc(t)}</li>" for t in d["limits"]) + "</ul>")
    parts.append("<h2>Notes sur les instruments</h2><ul>"
                 + "".join(f"<li><b>{esc(k)}</b> : {esc(v)}</li>" for k, v in d["instrumentNotes"].items()) + "</ul>")
    parts.append("<h2>Anomalies des données Tiingo (rien n'est corrigé)</h2><ul>"
                 + "".join(f"<li>{esc(t)}</li>" for t in d["dataNotes"]) + "</ul>")
    parts.append(f"<h2>Règles du test (figées au gel)</h2><ul>"
                 + "".join(f"<li>{esc(str(TEST_RULES[k]))}</li>" for k in ("measures", "acceptance", "bootstrap",
                                                                          "runOnce"))
                 + "</ul></body></html>")
    return "\n".join(parts) + "\n"


def main(argv=None):
    parser = argparse.ArgumentParser(description="Phase 5 : test sur des instruments jamais vus.")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("tirage", help="tirage reproductible des actions")
    p = sub.add_parser("yahoo", help="historique Yahoo de quelques symboles (lecture seule, sans rien écraser)")
    p.add_argument("--out", required=True)
    p.add_argument("symbols", nargs="+")
    p = sub.add_parser("controles", help="contrôles après import et liste finale")
    p.add_argument("--yahoo-dir", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--bars-csv", default=None, help="barres déjà extraites (sinon : lecture de research_bar)")
    p.add_argument("--mysql", default=MYSQL)
    p = sub.add_parser("freeze", help="gel des modèles, seuils et HMM avant le test (dossier jamais écrasé)")
    p.add_argument("--data-dir", required=True)
    p.add_argument("--controls", required=True, help="controles.json de la sous-commande controles")
    p.add_argument("--phase4", required=True, help="dossier de sortie de walk_forward.py (preuves)")
    p.add_argument("--controls-origin", default=None,
                   help="controles.json du premier lancement : preuve d'équivalence écrite dans le manifeste")
    p.add_argument("--out", required=True)
    p = sub.add_parser("evaluate", help="le test, lancé une seule fois, avec les seuls fichiers figés")
    p.add_argument("--data-dir", required=True)
    p.add_argument("--frozen", required=True)
    p.add_argument("--out", default=None, help="par défaut : dossier test à côté du dossier figé")
    p.add_argument("--controle", action="store_true", help="second lancement de contrôle (autre dossier)")
    p.add_argument("--relance", default=None, help="raison d'une relance forcée")
    p.add_argument("--commit", default=None, help="commit du gel (son message cite le manifeste) : obligatoire")
    args = parser.parse_args(argv)
    wf.console_safe()
    if args.command == "tirage":
        check_universe()
        print_draw()
    elif args.command == "yahoo":
        fetch_yahoo(args.symbols, Path(args.out))
    elif args.command == "controles":
        controls(Path(args.out), Path(args.yahoo_dir), args.bars_csv, args.mysql)
    elif args.command == "freeze":
        freeze(Path(args.data_dir), Path(args.controls), Path(args.phase4), Path(args.out),
               controls_origin=Path(args.controls_origin) if args.controls_origin else None)
    elif args.command == "evaluate":
        evaluate(Path(args.data_dir), Path(args.frozen), args.out, relance=args.relance, controle=args.controle,
                 commit=args.commit)
    return 0


if __name__ == "__main__":
    sys.exit(main())
