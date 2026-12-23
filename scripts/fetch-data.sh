#!/usr/bin/env bash
# Downloads the PJM hourly load files into ./data.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p data
base=https://raw.githubusercontent.com/panambY/Hourly_Energy_Consumption/master/data
for r in AEP COMED DAYTON DEOK DOM DUQ EKPC FE NI PJME PJMW PJM_Load; do
  curl -fsSL "$base/${r}_hourly.csv" -o "data/${r}_hourly.csv"
done
ls -l data
