# Electroplating Plant Feasibility — AnyLogic Simulation

A discrete-event simulation built in **AnyLogic 8.9.8 (Personal Learning Edition)** to assess
whether to bring zinc plating in-house versus continuing to outsource it. The model represents
pipe production, dispatch to outsourced plating vendors, plating, and return to stock over a
12-month horizon.

## Overview

- **Process flow:** factory production → factory buffer → 50/50 split to two plating vendors →
  travel out → plating → travel back → finished stock.
- **Horizon:** 365 days, Mon–Sat, 48 h/week.
- **Outputs:** throughput, zinc + transport cost, cycle time, dock/dispatch waits,
  capacity-cap hits, and queue (in-flight) depth.

## Experiments

- **Simulation** — single interactive run with an input-configuration UI.
- **MonteCarlo** — 9 configurations (3 demand levels × 3 scenarios) × 10 replications = **90 runs**,
  producing 95% confidence intervals on every KPI.
- **ParametersVariation** — parameter sweep.

## Scenarios

- **Demand:** Small / Base / Large.
- **Condition:** Baseline / Higher HQ mix / Plating pressure (reduced vendor availability + longer plating).

## Key inputs

Lot mix 75 / 10 / 15 (Simple / T / Large) with 5% HQ; per-pipe zinc rates (₹1.80 / ₹5.00 / ₹3.50,
+₹3.00 HQ premium); transport ₹100 per dispatch; vendor availability 80%; travel 1 h each way.
Per-month pipe targets and delay probabilities are read from the bundled HSQLDB
(`db_annual_targets`, filtered by scenario).

## Repository structure

```
ElectroPlatingPlantFeasibilityAnalysis.alpx   AnyLogic project file
_alp/                                          split-format model source
  Agents/Main/                                 flowchart, variables, functions, events
  Agents/PipeBatch/                            pipe-lot agent
  Experiments.xml                              Simulation / MonteCarlo / sweep
database/                                       project HSQLDB (schema + annual targets)
  db.script, db.properties
```

## Requirements

- AnyLogic 8.9.x (Personal Learning Edition is sufficient).

## How to run

1. Open the project in AnyLogic: **File → Open → `ElectroPlatingPlantFeasibilityAnalysis.alpx`**.
2. Run **Simulation** for an interactive single run, or **MonteCarlo** for the 90-run batch.
3. Per-run KPIs print to the console; aggregate results are written to the project database.

## Known limitations

- Constant travel time (no traffic / seasonal variation).
- Plating rework / rejects not modelled.
- Vendor downtime represented as a fixed availability %, not discrete outages.
- Queue discipline is FIFO; no lot prioritisation.
- Plating time modelled at 2–5 h; field data suggests 1–5 day cycles — pending recalibration.

## License

No license specified yet. Add one (e.g. MIT) before sharing publicly.
