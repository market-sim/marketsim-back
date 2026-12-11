# Module 3 — scripts hors ligne et service IA : meta-labeling, régimes de volatilité, validation glissante, test final

Quatre scripts, lancés à la main, jamais branchés à l'application :
- `meta_labeling.py` : modèle de meta-labeling (ci-dessous) ;
- `regimes.py` : régimes de volatilité par un HMM (section « Régimes de volatilité ») ;
- `walk_forward.py` : validation glissante du meta-labeling, avec ou sans régimes (section « Validation glissante ») ;
- `holdout.py` : test final sur des instruments jamais vus (section « Test sur des instruments jamais vus »).

Et un service (phase 6) : `ia_service.py`, lancé par `start-ia.bat`, qui sert le modèle v1 figé en phase 5,
**exploratoire**, aux routes d'administration du back (section « Service IA »). Il n'est appelé par aucun écran.

## Meta-labeling

Le modèle apprend, pour chaque signal d'achat d'une stratégie à règles, si le trade sera gagnant après frais, puis
**accepte ou rejette** le signal. Il n'est pas encore branché à l'application.

Le script compare quatre approches :
- « tout accepter » ;
- « stratégie seule » ;
- régression logistique ;
- Random Forest.

Il ajoute des explications SHAP.

## Installation (une fois)

L'environnement virtuel se crée hors du dépôt, avec Python 3.11 ou 3.12 :

```powershell
python -m venv C:\Users\Acer\marketsim-research\.venv-m3
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe -m pip install -r requirements.txt
```

## Données d'entrée

Les données viennent du back, et ne sont jamais copiées dans le dépôt. Il faut deux fichiers :
- `research-dataset-<nom>.csv` ;
- `research-dataset-<nom>.json`.

Ils sont produits par `POST /api/analysis/admin/research/snapshots/{id}/dataset/export`, dans le dossier `app.analysis.research.export-dir` (par défaut `C:\Users\<utilisateur>\marketsim-research`).

## Lancement

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe meta_labeling.py --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

- **Vérification** : le script contrôle l'empreinte du jeu de données et l'ordre des dates entre les blocs. Il s'arrête si l'une des deux ne correspond pas.
- **Sorties** : elles vont dans `<data-dir>\model-<nom>\`, hors du dépôt :
  - `report.html` : rapport en français, avec tableaux, courbes et explications ;
  - `metrics.json` ;
  - `model_card.json` : empreintes, réglages, seuils, versions ;
  - `model.joblib`.

## Régimes de volatilité (`regimes.py`)

Un HMM gaussien à 3 états par instrument, sur le rendement logarithmique du jour et la volatilité sur 20 jours (prix
ajustés). Les trois états se distinguent surtout par leur **volatilité** moyenne. Les noms (haussier calme, baissier
ou neutre, agité) viennent d'une règle de nommage fixe : ce ne sont pas des prévisions de hausse ou de baisse.

- **Apprentissage** : jusqu'au 2017-12-31 ; BTC/USD, sans données avant 2019, apprend sur 2019-2020.
- **Filtre avant** codé dans le script : la probabilité d'une date n'utilise que cette date et les jours précédents
  (ni Viterbi, ni probabilités lissées).
- **Un seul cœur, fixé dans le script lui-même**, sans variable à régler à la main :
  - `regimes.py` met `OPENBLAS_NUM_THREADS`, `OMP_NUM_THREADS` et `MKL_NUM_THREADS` à 1 **avant tout import qui
    charge numpy** (hmmlearn, matplotlib, pandas…) ;
  - il ajoute `threadpool_limits(1)` (threadpoolctl) autour du calcul, car sous pytest numpy est importé avant le
    script et les variables n'ont alors plus d'effet ;
  - pourquoi : en parallèle, OpenBLAS change l'ordre des additions. Deux lancements différaient jusqu'à 7e-11 sur une
    probabilité, avec les mêmes régimes partout mais une autre empreinte du CSV. Sur un seul cœur, deux lancements
    donnent exactement le même fichier.

### Données d'entrée

`research-prices-<nom>.csv` et `research-prices-<nom>.json` : prix ajustés de l'instantané, produits par
`POST /api/analysis/admin/research/snapshots/{id}/prices/export` dans le dossier d'export. Le script vérifie leur
empreinte avant tout calcul.

### Lancement

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe regimes.py fit --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe regimes.py report --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

- `fit` (1 min 30 s environ) écrit, hors du dépôt :
  - `research-regimes-<nom>.csv` : probabilité de chaque régime et régime le plus probable, par instrument et par date ;
  - `research-regimes-<nom>.json` : paramètres, apprentissage, graines, vraisemblance, états, empreintes.
  - On les enregistre ensuite en base par `POST /api/analysis/admin/research/regimes`.
- `report` écrit `<data-dir>\regimes-<nom>\report.html` et `summary.json`, hors du dépôt. Pour la performance des
  stratégies par régime, exporter d'abord `research-regime-performance-<nom>.json` par
  `POST /api/analysis/admin/research/regimes/{id}/performance/export`.

## Validation glissante (`walk_forward.py`)

Évalue 12 configurations de meta-labeling sur 6 blocs de validation de 2 ans (2009-2010 … 2019-2020), 13 instruments.

- **Règle 1** : rien de 2021 ni d'après, ni pour choisir ni pour afficher. Un trade n'est gardé que s'il est fermé
  avant le 2021-01-01, et BTC/USD (actif jamais vu) est écarté. Le script s'arrête si une telle ligne entre dans le
  calcul.
- **Pli Y** (validation [Y, Y+2)) : entraînement = trades entrés ET sortis avant Y (purge exacte), et entrés avant
  les 20 dernières séances de leur instrument avant Y (marge). Tout est appris sur ces seules lignes : poids
  d'unicité (recalculés, même formule que le back), médianes et mise à l'échelle, HMM des régimes (réappris sur les
  prix d'avant Y, même procédure que `regimes.py`, jamais celui de la phase 3), modèle.
- **Seuil du pli Y** : choisi avec le modèle de la frontière Y−2, sur la fin chronologique de l'entraînement du pli
  (trades entrés dans [Y−2, Y)), jamais sur le bloc de validation. Même règle que `meta_labeling.py` : rendement
  moyen maximal, avec au moins 30 % de signaux acceptés.
- **Candidats**, fixés d'avance : variables `m3-features-v1` ou `m3-features-v2` (v1 + probabilités des 3 régimes au
  jour du signal + séances depuis le dernier changement de régime) ; régression logistique (C 0,1 ou 1), Random
  Forest (500 arbres, feuilles de 25 ou 100), HistGradientBoosting (profondeur 2 ou 4).
- **Mesures** par pli, non pondérées : AUC, Brier, part acceptée, rendement net moyen des trades acceptés, écart à
  « tout accepter ». Par configuration : moyenne et écart-type sur les 6 plis, plis gagnés, intervalle bootstrap à
  95 % (tirage par mois d'entrée, 2 000 tirages, graine 42).
- **Règle de choix**, écrite avant le calcul : meilleur écart moyen, à condition qu'il soit > 0 et que la
  configuration batte « tout accepter » dans au moins 4 plis sur 6 ; sinon « pas d'amélioration ».

### Données d'entrée

- `research-dataset-all-<nom>.csv` et `.json` : jeu **complet** (trades purgés et dans la marge compris, colonne
  `exclusion`), produit par `POST /api/analysis/admin/research/snapshots/{id}/dataset/export-all`. Le jeu de
  meta-labeling (`research-dataset-<nom>.csv`) ne suffit pas : la purge et la marge dépendent de la frontière.
- `research-prices-<nom>.csv` et `.json` (voir « Régimes de volatilité »).
- Facultatif : `research-dataset-<nom>.csv`, pour vérifier qu'à la frontière 2018-01-01 le script retrouve
  exactement les exemples d'entraînement du back.
- Facultatif : `research-regimes-<nom>.csv` et `.json` (régimes de la phase 3), lus en lecture seule pour le
  diagnostic d'occupation des états. Leur empreinte et leur instantané sont vérifiés ; la règle 1 s'applique à la
  lecture. Ils ne servent à aucun calcul.

### Lancement

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe walk_forward.py --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

Sorties dans `<data-dir>\walkforward-<nom>\`, hors du dépôt :
- `folds.csv` : une ligne par configuration et par pli ;
- `configurations.csv` : une ligne par configuration ;
- `description.json` : entrées et empreintes, règles, HMM de chaque frontière, résultats, versions et `pip freeze` ;
- `hmm_occupancy.csv` : part des jours où chaque état des HMM est le plus probable, par instrument, frontière et
  période (apprentissage, puis les 2 ans suivants), plus les HMM de la phase 3 ; un état sous 2 % est signalé ;
- `report.html`.

**Diagnostics ajoutés après les résultats** (section du rapport et clé `diagnosticsAddedAfterResults` de la
description), pour l'affichage seulement : configuration retenue contre « stratégie seule » (IC apparié, mêmes
tirages), le même modèle avec l'autre version des variables, parts acceptées sur la fenêtre de choix et en
validation, occupation des états des HMM. Ils ne changent ni les règles, ni les calculs, ni `folds.csv`, ni
`configurations.csv`.

Un seul cœur, comme `regimes.py`. Lancer sans `-I` : le script importe `meta_labeling.py` et `regimes.py` depuis son
dossier.

## Test sur des instruments jamais vus (`holdout.py`)

Phase 5 : un seul test de la configuration retenue en phase 4 (régression logistique C=1, variables v2) face à
« stratégie seule », sur 26 instruments absents de l'apprentissage. Quatre sous-commandes, dans cet ordre :

1. `tirage` : tirage reproductible des 4 actions parmi le Dow Jones au 2008-01-01 (graine écrite d'avance).
2. `yahoo` puis `controles` : contrôles après import (liquidité, date de cotation, divisions, scissions, barres
   suspectes), qui donnent la liste finale. Prix et volumes seulement, jamais un résultat de stratégie. Les barres
   sont lues dans `research_bar` (lecture seule, client MySQL de XAMPP) ou dans un CSV déjà extrait (`--bars-csv`).
3. `freeze` (le gel) : tout ce dont le test a besoin est appris AVANT que le jeu de données du test existe, puis
   figé dans un dossier jamais écrasé :
   - modèles à la frontière 2021, sur les 13 pilotes (trades fermés avant 2021, purge, marge de 20 séances, poids
     d'unicité ; même code que `walk_forward.py`) : LR C=1 v2 (retenue), LR C=1 v1, « stratégie seule » (taux de
     gain par stratégie), sa version au seuil numérique (indicative) et « tout accepter » ;
   - seuils : modèle de la frontière 2019 appliqué aux lignes d'entraînement entrées en 2019-2020, même règle que
     la phase 4 (rendement moyen maximal, au moins 30 % acceptés). Les deux régressions reportent leur seuil en
     valeur sur le modèle 2021. « Stratégie seule » reporte l'ENSEMBLE des stratégies acceptées en 2019 (taux
     supérieur ou égal au seuil, égalité comprise) : changement décidé le 2026-12-10, avant le test, parce que le
     seuil numérique (taux d'EMA_CROSS en 2019, 0,3902439) aurait écarté EMA_CROSS au test pour un écart de 0,00002
     (0,3902205 en 2021). La version au seuil numérique est figée aussi et affichée comme indicative ;
   - HMM à la frontière 2021 pour les 39 instruments (13 pilotes et 26 nouveaux), chacun appris sur ses seuls prix
     d'avant 2021 (`regimes.fit_regime_model`), et occupation de leurs états (état sous 2 % signalé) ;
   - preuves, sinon arrêt sans rien écrire : HMM de la frontière 2019 et mesures du pli 6 de la phase 4 retrouvés
     à l'identique ; lignes des pilotes identiques dans les prix des deux instantanés ;
   - `--controls-origin` : `controles.json` du premier lancement ; le gel prouve, en mémoire et sans modifier aucun
     fichier, que la liste officielle lui est identique hors date et empreinte du script, et l'écrit au manifeste ;
   - `manifest.json` : empreinte de chaque fichier figé, des entrées et des scripts (lignes jointes par `\n`),
     règles du test, report de « stratégie seule », limites, notes, versions et `pip freeze` ; preuves écrites :
     aucun instrument du test dans l'apprentissage, dernière date de prix utilisée (2020-12-31).
   Le gel ne reçoit pas le jeu de données du test, et les prix des nouveaux instruments sont coupés au 2020-12-31 à
   la lecture (arrêt si une ligne plus récente passe).
4. `evaluate` (le test) : vérifie le manifeste et l'empreinte de chaque fichier figé, charge les modèles, seuils et
   HMM figés, applique les HMM (filtre avant, aucun apprentissage), puis mesure trois blocs : principal (nouveaux
   instruments, entrées à partir de 2021), secondaire (nouveaux instruments, entrées 2009-2020), information
   (pilotes, entrées à partir de 2021). Bootstrap par mois d'entrée (2 000 tirages, graine 42, mêmes tirages pour
   toutes les approches d'un bloc), IC appariés retenue − stratégie seule et retenue − v1. Conclusion sur le bloc
   principal seulement : apport si l'écart moyen est > 0 ET la borne basse de l'IC apparié à 95 % est > 0. La
   version au seuil numérique de « stratégie seule » et les deux autres blocs sont indicatifs.
   - `--commit <hash>` obligatoire : le message du commit doit citer l'empreinte du manifeste, et les scripts sur le
     disque doivent être ceux du commit et du manifeste (git, lecture seule) ; le commit est écrit dans le rapport.
   - Lancé une seule fois : sortie dans `test` à côté du dossier figé, jamais écrasée.
   - Second lancement de contrôle : `--controle --out <autre dossier>`, comparé octet pour octet au premier.
   - Toute autre relance, ou un script modifié depuis le gel : `--relance "raison"` (notée dans la description).

### Lancement

```powershell
cd marketsim-back\ai-services\module3
$py = "C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe"
& $py holdout.py tirage
& $py holdout.py controles --yahoo-dir C:\Users\Acer\marketsim-research\phase5-yahoo --out C:\Users\Acer\marketsim-research\test-etendu-v1\controles-final
& $py holdout.py freeze --data-dir C:\Users\Acer\marketsim-research --controls C:\Users\Acer\marketsim-research\test-etendu-v1\controles-final\controles.json --controls-origin C:\Users\Acer\marketsim-research\test-etendu-v1\controles\controles.json --phase4 C:\Users\Acer\marketsim-research\walkforward-pilote-v1 --out C:\Users\Acer\marketsim-research\test-etendu-v1\frozen
& $py holdout.py freeze --data-dir C:\Users\Acer\marketsim-research --controls C:\Users\Acer\marketsim-research\test-etendu-v1\controles-final\controles.json --controls-origin C:\Users\Acer\marketsim-research\test-etendu-v1\controles\controles.json --phase4 C:\Users\Acer\marketsim-research\walkforward-pilote-v1 --out C:\Users\Acer\marketsim-research\test-etendu-v1\frozen-controle
& $py holdout.py evaluate --data-dir C:\Users\Acer\marketsim-research --frozen C:\Users\Acer\marketsim-research\test-etendu-v1\frozen --commit b0b6c0f96b914e3dc1f5381888ecbbd56f1fa53d
& $py holdout.py evaluate --data-dir C:\Users\Acer\marketsim-research --frozen C:\Users\Acer\marketsim-research\test-etendu-v1\frozen --commit b0b6c0f96b914e3dc1f5381888ecbbd56f1fa53d --controle --out C:\Users\Acer\marketsim-research\test-etendu-v1\test-controle
& $py holdout_diagnostics.py --test C:\Users\Acer\marketsim-research\test-etendu-v1\test --out C:\Users\Acer\marketsim-research\test-etendu-v1\diagnostics-apres-resultats
```

Le gel est commité dans `b0b6c0f96b914e3dc1f5381888ecbbd56f1fa53d` (manifeste `7630310a…`). Le test a été lancé
une seule fois, le 2026-12-10, sans relance ; le lancement de contrôle a donné des sorties identiques octet pour
octet. Avant `evaluate`, le jeu complet d'etendu-v1 a été exporté (`POST /snapshots/245/dataset/export-all`) et
enregistré par le registre (`POST /datasets`, id 47).

Entrées de `freeze` : `research-dataset-all-pilote-v1`, `research-prices-pilote-v1`, `research-prices-etendu-v1`
(CSV et JSON), la liste des contrôles et le dossier de sortie de `walk_forward.py`. Entrées d'`evaluate` : le
dossier figé, `research-dataset-all-etendu-v1` (exporté seulement après le gel) et `research-prices-etendu-v1`.

Sorties du gel (`frozen\`) : un dossier par approche (`model.joblib`, `model_card.json`, `metrics.json` pour les
deux régressions ; `model_card.json` pour les trois références), `hmm\` (HMM de 2021, régimes jusqu'au 2020-12-31,
occupation des états, HMM de 2019), `scores-2019.csv` (probabilités du modèle 2019 sur le pli 6 de la phase 4),
`training.csv` (lignes d'entraînement et poids), `manifest.json`. La fiche de la régression retenue s'enregistre par
`POST /api/analysis/admin/research/models` (type, paramètres et seuil lus dans la fiche).

Sorties du test (`test\`) : `results.csv`, `comparisons.csv`, `predictions.csv` (un trade testé par ligne),
`description.json`, `report.html`. Le rapport arrondit les pourcentages au dixième de point ; les valeurs exactes
sont dans `results.csv` et `comparisons.csv`.

**Résultat du test** (bloc principal : 26 instruments, 3 522 trades entrés à partir de 2021) : « Pas d'apport
démontré du meta-labeling sur des actifs jamais vus » (retenue − stratégie seule : +0,017 pt par trade, IC apparié
[−0,018 ; +0,050]) et « Pas d'apport démontré des régimes sur des actifs jamais vus » (retenue − v1 : −0,42 pt,
IC [−0,75 ; −0,14]). Le seuil figé de la retenue (0,3129) fait accepter 98,5 % des signaux.

`holdout_diagnostics.py` (ajouté APRÈS les résultats, affichage seulement) relit `predictions.csv` et
`description.json` du test, vérifie l'empreinte notée dans la description, et décrit le bloc principal par classe
d'actifs, par stratégie et par année d'entrée, ainsi que les probabilités des deux régressions face à leur seuil.
Aucun intervalle de confiance, aucun effet sur la conclusion ; sorties (`diagnostics.csv`, `.json`, `.html`) dans un
dossier neuf, jamais écrasé. Script séparé : les quatre scripts cités par le manifeste restent ceux du commit du gel.

Un seul cœur, comme `regimes.py`. Lancer sans `-I` : le script importe les trois autres depuis son dossier.

## Service IA (`ia_service.py`, phase 6)

Service HTTP (FastAPI) qui sert **un seul modèle : v1**, la régression logistique C=1 sans les régimes
(`lr_C1.0_v1`, variables `m3-features-v1`), figée en phase 5. Le service ne réentraîne rien et n'écrit aucun fichier.

**Statut : exploratoire, non validé par un test propre.** Au test de la phase 5 (bloc principal, 3 522 trades),
v1 fait mieux que « tout accepter » (+0,43 pt par trade, IC 95 % [+0,14 ; +0,77]), mais ce n'était pas la
configuration choisie d'avance (la retenue, v2, n'apportait rien). Ce statut, avec la référence au test (manifeste
du gel, commit du gel), est dans chaque réponse du service et dans le registre du back.

### Ce dont il a besoin : le dossier figé de la phase 5 (hors du dépôt)

Le service lit `test-etendu-v1\frozen\` dans le dossier d'export (par défaut `%USERPROFILE%\marketsim-research`,
sinon `--data-dir` ou la variable `M3_IA_DATA_DIR`) : `manifest.json` et `lr_C1.0_v1\model.joblib`,
`model_card.json`, `metrics.json`. Ce dossier n'est **jamais dans le dépôt** : il est produit par
`holdout.py freeze` (section précédente) et n'est jamais modifié.

Au démarrage, le service vérifie l'empreinte SHA-256 du manifeste (`7630310a…`, écrite dans le code) puis celle de
chacun des trois fichiers de v1 contre le manifeste, et contrôle la fiche (type, variables, seuil égal à celui du
manifeste) et le pipeline. **Dossier absent, fichier absent ou empreinte différente : message
« Démarrage refusé : … » qui dit quoi faire, code de sortie 2, le service ne démarre pas.** Aucun repli.

### Lancement

```powershell
.\start-ia.bat
```

`start-ia.bat` active `.venv-m3` (ou le dossier de `M3_IA_VENV`), met `OPENBLAS_NUM_THREADS`, `OMP_NUM_THREADS`
et `MKL_NUM_THREADS` à 1 et lance le service ; si l'environnement manque, il le dit et renvoie à « Installation ».
Options : `--port 8093` (par défaut 8093, ou `M3_IA_PORT` ; port occupé = message clair), `--data-dir`,
`--check` (vérifie le dossier figé et s'arrête, sans écouter). Le service écoute sur **127.0.0.1 seulement**, en un
seul processus et sur un seul cœur.

Après une mise à jour de `requirements.txt` (phase 6 : `fastapi`, `uvicorn`, `httpx` ajoutés, les autres versions
inchangées), relancer `pip install -r requirements.txt` dans `.venv-m3`.

### Routes

| Route | Contenu |
|---|---|
| `GET /health` | état, identification du modèle (nom, approche, empreintes de la fiche et du joblib), empreintes du gel, statut |
| `GET /model` | fiche, statut, les 24 variables dans l'ordre (numériques puis indicatrices, absentes permises ou non), seuil `0.40893516099390276`, règle de décision, taille maximale d'un lot (5 000) |
| `POST /predict` | `{"signals": [{"id": "...", "features": {24 variables}}]}` → pour chaque signal : probabilité, décision `ACCEPTER` (probabilité ≥ seuil) ou `IGNORER`, version du modèle |
| `POST /explain` | même entrée → contribution exacte de chaque variable au log-odds (coefficient × valeur mise à l'échelle, plus l'indicatrice « valeur absente »), constante, log-odds, probabilité |

Validation stricte (422, message en français qui liste les problèmes) :
- variable manquante ou inconnue, valeur qui n'est pas un nombre ou non finie, lot vide ou de plus de 5 000 signaux ;
- valeur absente (`null`) permise seulement pour les variables que le pipeline remplace par la médiane de
  l'entraînement avec une indicatrice : `macd_hist_rel`, `dist_sma_50`, `dist_sma_200`, `vol_20`, `vol_60`,
  `ret_20`, `ret_60`, `drawdown_252` ;
- indicatrices à 0 ou 1, une et une seule catégorie et une et une seule stratégie à 1 ;
- `cat_crypto = 1` ou `strat_buy_and_hold = 1` : refusés, « hors du domaine du modèle : jamais vu à
  l'entraînement » (aucun exemple à l'entraînement : leur moyenne y vaut 0).

### Pourquoi le service n'appelle pas `predict_proba`

`predict_proba` de scikit-learn calcule `X @ coef` par la bibliothèque d'algèbre linéaire (OpenBLAS). Les derniers
bits du résultat dépendent de la forme du lot et de l'alignement en mémoire, et, pour les lots d'au moins 7 lignes,
ne sont même pas stables d'un appel à l'autre : un même signal pouvait recevoir une probabilité différente seul ou
dans un lot. Le service applique les mêmes `imputer` et `scaler` que le pipeline (`transform`), puis calcule le
log-odds par une somme exacte (`math.fsum`) de la constante et des produits coefficient × valeur mise à l'échelle,
puis la fonction logistique (`expit`). Le résultat ne dépend ni du lot ni de l'ordre des signaux.

Parité avec les prédictions figées du test (colonne v1 de `test-etendu-v1\test\predictions.csv`), critère :
**décisions identiques à 100 %, écart de probabilité ≤ 1e-15**. Sur les 3 522 trades du bloc principal : décisions
3 522 / 3 522, écart maximal 2,2e-16 (un dernier bit), 2 913 probabilités identiques au bit près. Contre-épreuve
(`tests/test_ia_service_parity.py`) : `predict_proba` lancé sur exactement la matrice de `holdout.py evaluate`
(21 822 lignes) redonne les 12 115 probabilités figées des trois blocs au bit près.

`/explain` n'utilise pas SHAP : le modèle est linéaire en log-odds, donc les contributions coefficient × valeur mise
à l'échelle sont exactes, et leur somme plus la constante redonne le log-odds.

### Identification et côté back

Le service s'identifie par l'empreinte de la fiche de v1 (`model.modelCardSha256` de `/health`), jamais par un id
du registre : les id changent d'une base à l'autre. Côté back (routes ADMIN, package
`tn.esprit.marketsim.analysis.research.ai`) :
- `GET /api/analysis/admin/research/ai/status` : toujours 200, dit si le service est joignable, retrouve le modèle
  dans le registre par cette empreinte et vérifie que le statut et le joblib concordent ;
- `GET /api/analysis/admin/research/ai/model` : relaie `GET /model` ;
- `POST /api/analysis/admin/research/ai/parity-check` (`{ rows?, all? }`) : recalcule en Java les variables de trades
  du bloc principal (même calcul que l'export du jeu de données), les compare au CSV, les envoie à `/predict` et
  compare aux prédictions figées.

Adresse du service : propriété `app.analysis.research.ai.base-url`, valeur par défaut `http://127.0.0.1:8093` écrite
dans le code (délais : connexion 2 s, lecture 10 s). Service arrêté ou trop lent : 503
« Service IA arrêté : lancez ai-services/module3/start-ia.bat ».

À enregistrer une fois dans le registre (le dossier figé n'est pas modifié, le statut vit en base) :
`POST /api/analysis/admin/research/models` avec
`{ "modelCardFile": "test-etendu-v1/frozen/lr_C1.0_v1/model_card.json", "status": "EXPLORATORY", "statusNote": "…" }`.

## Filtre IA dans le moteur de backtest (phase 7, côté back)

Le service ci-dessus n'a pas changé en phase 7 : c'est le back qui l'appelle depuis le moteur de backtest. Rien dans
le front (phase 8).

**Statut : filtre exploratoire, non validé par un test propre.** Chaque réponse filtrée le dit.

### Utilisation

`POST /api/analysis/backtests` accepte un champ facultatif `aiFilter` (faux par défaut). Sans lui, la route et ses
résultats sont exactement ceux d'avant. Avec `"aiFilter": true` :
- le backtest tourne sur les **barres de recherche Tiingo** de l'actif (`research_bar`, prix ajustés), retrouvé par
  son symbole ou son symbole lié dans l'application, jamais par un id ; la réponse le dit (« barres de recherche
  Tiingo, en direct (dernière barre le …) ») et précise que les métriques sans filtre peuvent différer du backtest
  habituel sur Yahoo ;
- un actif sans barres de recherche (TSLA, par exemple) tourne sur les données habituelles (Yahoo, clôtures
  seulement) : toutes les entrées passent, avec l'avertissement « filtre sans effet » ;
- à chaque entrée que le moteur sans filtre ouvrirait, les 24 variables `m3-features-v1` sont calculées à la clôture
  du jour du signal (même fonction que l'export du jeu de données, seules les séances 0 à J), puis envoyées à
  `/predict` et `/explain` par lots de 1 000 au plus ;
- `IGNORER` : aucune position. Les sorties, les frais, le stop-loss et le take-profit ne changent pas ;
- **service arrêté ou trop lent : 503 avec le message habituel, rien n'est enregistré.** Jamais de repli sur un
  backtest sans filtre.

Route ADMIN sur un instantané (mêmes réglages que l'étiquetage, rien d'enregistré) :
`POST /api/analysis/admin/research/ai/snapshots/{id}/backtest` (`{ symbol, type, params?, from?, to? }`).

### Règle du filtre (validée le 2026-12-10)

Le filtre accepte ou refuse les trades du backtest sans filtre. Il n'examine que leurs entrées (même définition que
les trades du jeu de données). Une entrée ignorée n'ouvre rien, et rien n'est réexaminé avant la sortie du trade
qu'elle aurait donné : ni la suite du même signal, ni un nouveau signal. Le moteur n'entre donc jamais au milieu de
la même tendance. Une sortie par stop-loss ou take-profit suivie d'un rachat donne une nouvelle entrée, examinée.
Avec une date de coupure, la règle s'applique à chacun des trois calculs (période entière, entraînement, test).

Les croisements (SMA, EMA, MACD) donnent `BUY` le seul jour du croisement, mais RSI et Bollinger sont des états
(`BUY` tant que le RSI est sous 30 ou la clôture sous la bande basse). C'est pourquoi le filtre suit les entrées du
moteur sans filtre plutôt que les jours `BUY`.

### Ce que contient la réponse (`aiFilter`, absent sans le filtre)

- métriques filtrées (à la place habituelle), et métriques du même backtest sans filtre, sur les mêmes données
  (`unfiltered`, et `unfilteredTrain` / `unfilteredTest` avec une coupure) ;
- pour chaque entrée examinée : dates de signal, d'entrée et de sortie, probabilité, décision (`ACCEPTER`,
  `IGNORER`, `HORS_DOMAINE`), résultat du trade ; pour une entrée ignorée, ce qu'elle aurait donné (`PERTE_EVITEE`
  ou `GAIN_MANQUE`) ;
- les 3 plus fortes contributions de `/explain` (en valeur absolue). Les indicatrices sont regroupées par famille
  (« stratégie MACD », « catégorie STOCK ») ;
- bloc `model` : nom, empreintes de la fiche et du joblib, seuil, statut et note du registre ;
- avertissements :
  - réglages différents de ceux de l'entraînement (stop-loss, take-profit, paramètres de la stratégie, frais,
    glissement) : « le filtre est appliqué hors de ses conditions d'apprentissage ». Les réglages de l'entraînement
    sont lus dans le code (`ResearchBacktestService.RESEARCH_SETTINGS`, `StrategyRules.normalize`) ;
  - entrées dont le trade appartient à l'apprentissage du modèle (instrument de la liste `training.instruments` de
    la fiche, trade fermé avant `frontier`) : résultat optimiste ;
  - entrées hors du domaine, passées sans filtre : BUY_AND_HOLD, crypto, variable obligatoire non calculable
    (historique trop court, barre plate).

L'historique enregistre `aiFilter`, l'empreinte de la fiche et le seuil. Les anciens backtests restent lisibles.

### Preuves (2026-12-10)

- Parité avec le test de la phase 5 (`POST /api/analysis/admin/research/ai/backtest-parity`, service réel,
  instantané etendu-v1, XLK, EWJ, IEF, MCD) :
  - trades sans filtre = lignes du jeu `meta-labeling-all-etendu-v1` (retrouvé par son empreinte), 2 344 / 2 344 ;
  - 535 entrées examinées depuis le 2021-01-01 = les 535 trades du bloc principal ;
  - décisions identiques à la colonne v1 de `predictions.csv` ; écart maximal de probabilité 2,2e-16 ;
  - variables identiques au bit près ; appels groupés = appels un par un.
- Le même contrôle tourne en JUnit sans service (`AiBacktestParityRealDataTest`, ignoré si les données manquent).

## Écrans React (phase 8, front `src/modules/analysis/`)

Le service doit être lancé (`start-ia.bat`) pour le backtest filtré et les contrôles de parité ; le reste
s'affiche sans lui.

- **Onglet Backtest** : interrupteur « Filtre IA (exploratoire) », éteint par défaut. Allumé, la demande envoie
  `aiFilter: true`. Si le service est arrêté (503), un encadré donne le message du back, la commande
  `start-ia.bat` et un bouton « Lancer sans le filtre » ; rien n'est enregistré.
- **Résultat filtré** (aussi dans l'Historique et le détail admin) : bandeau exploratoire (source Tiingo, dernière
  barre, écart possible avec le backtest habituel, règle), avertissements du back (jamais masqués), comptes
  (examinées, acceptées, ignorées avec pertes évitées et gains manqués, hors du domaine, dans l'apprentissage),
  tableau sans / avec filtre (et entraînement / test avec une coupure), courbes de capital avec filtre, sans filtre
  (`unfilteredCurve`, ajoutée au back en phase 8) et buy & hold, tableau des signaux (tri, filtre par décision,
  25 par page, 3 plus fortes contributions), bloc du modèle (seuil, statut, note du registre, empreintes copiables).
- **Historique** : badge « Filtre IA » dans la liste ; un ancien backtest s'affiche comme avant.
- **Administration → Recherche IA** (ADMIN, `?tab=admin&section=research`), **lecture seule** :
  état du service (Actualiser, commande de lancement s'il est arrêté), résultats des phases 4 et 5 relus par
  `GET /api/analysis/admin/research/ai/results` (règle de choix, configuration retenue, tableau ; conclusion de la
  phase 5 selon la règle écrite avant le test, date du gel, commit, et à part l'observation exploratoire sur v1),
  contrôles de parité (service et backtest filtré, quelques secondes), registre (badge « Exploratoire » et note),
  instantanés avec vérification d'intégrité.
- `GET …/ai/results` ne lit que `walkforward-pilote-v1/description.json` et `test-etendu-v1/test/description.json`
  dans le dossier d'export et vérifie l'empreinte des CSV cités ; sans ces fichiers (autre machine), la réponse
  dit `available: false` avec un message, et l'onglet l'affiche.
- Tests de logique du front, sans dépendance ajoutée : `node src/modules/analysis/tests/aiFilter.test.cjs`
  (depuis le dossier du front).

## Tests

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe -m pytest tests -q -p no:cacheprovider
```

Données synthétiques seulement : aucune donnée réelle dans le dépôt. Les tests de `walk_forward.py` font leurs
lancements complets sur 3 plis et avec des modèles réduits. Ceux du gel et du test (`tests/test_holdout_freeze.py`)
calculent leurs propres sorties de phase 4 sur un pli, puis vérifient notamment : le test ne lit que les fichiers
figés (toute fonction d'apprentissage remplacée par une erreur) ; une empreinte modifiée l'arrête ; changer les
lignes du test ne change ni les modèles ni les seuils ; aucun instrument du test n'entre dans l'apprentissage ; deux
gels sont identiques ; la règle de conclusion donne la bonne phrase ; report par ensemble de « stratégie seule »
(égalité au seuil, taux qui baisse juste sous le seuil) ; vérification du commit dans un vrai dépôt git temporaire.
Ceux des diagnostics (`tests/test_holdout_diagnostics.py`) : classe de chaque instrument, groupes calculés à la main,
sorties officielles intactes, dossier jamais écrasé, empreinte des prédictions vérifiée.

Ceux du service IA (`tests/test_ia_service.py`, dossier figé synthétique) : démarrage refusé (manifeste ou fichier
modifié, fichier ou dossier absent, port invalide), contenu de `/health` et `/model`, `/predict` et `/explain` sur
des données synthétiques, refus 422, valeurs absentes permises, contributions + constante = log-odds, même entrée =
même sortie (seul, en lot, dans l'autre ordre). `tests/test_ia_service_parity.py` lit les vraies données s'il les
trouve (sinon ignoré avec un message) : parité sur 300 trades du bloc principal, ou les 3 522 avec
`M3_IA_PARITY_ALL=1`, et la contre-épreuve. Environ 5 min pour toute la suite.
