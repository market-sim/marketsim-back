# Module 3 — scripts hors ligne : meta-labeling, régimes de volatilité, validation glissante, test final

Quatre scripts, lancés à la main, jamais branchés à l'application :
- `meta_labeling.py` : modèle de meta-labeling (ci-dessous) ;
- `regimes.py` : régimes de volatilité par un HMM (section « Régimes de volatilité ») ;
- `walk_forward.py` : validation glissante du meta-labeling, avec ou sans régimes (section « Validation glissante ») ;
- `holdout.py` : test final sur des instruments jamais vus (section « Test sur des instruments jamais vus »).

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
sorties officielles intactes, dossier jamais écrasé, empreinte des prédictions vérifiée. Environ 5 min pour toute
la suite.
