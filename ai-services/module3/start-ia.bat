@echo off
rem Module 3 - service IA (phase 6) : sert le modele v1 (exploratoire) fige en phase 5.
rem Ecoute sur 127.0.0.1 seulement (port 8093 par defaut, ou M3_IA_PORT, ou --port), un seul processus, un seul coeur.
rem Arguments transmis a ia_service.py : --port, --data-dir, --check.
setlocal
set "VENV=%USERPROFILE%\marketsim-research\.venv-m3"
if not "%M3_IA_VENV%"=="" set "VENV=%M3_IA_VENV%"
if not exist "%VENV%\Scripts\activate.bat" (
    echo Environnement Python introuvable : %VENV%
    echo Creez-le une fois : voir ai-services\module3\README.md, section Installation
    echo ^(ou indiquez un autre environnement dans la variable M3_IA_VENV^).
    exit /b 1
)
call "%VENV%\Scripts\activate.bat"
rem Un seul coeur pour le calcul (le script le fixe aussi lui-meme avant de charger numpy).
set OPENBLAS_NUM_THREADS=1
set OMP_NUM_THREADS=1
set MKL_NUM_THREADS=1
cd /d "%~dp0"
python ia_service.py %*
set "CODE=%ERRORLEVEL%"
if not "%CODE%"=="0" (
    echo Le service IA s'est arrete ^(code %CODE%^).
    pause
)
exit /b %CODE%
