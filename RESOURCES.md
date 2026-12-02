# Data sources & references

Where PathScan's definitions come from, and public resources worth keeping in reach.
These are references, not dependencies the build fetches at runtime — bundled data is committed.

## Layer 1 — generic diagnostic standards (openly licensed, bundled)

- **OBDex** — <https://github.com/foerbsnavi/OBDex> — generic OBD-II trouble-code descriptions
  (SAE P0/P2/P3, B0, C0, U0/U3), **CC0-1.0** (public domain). Source of
  `core/src/main/resources/dtc/sae_generic.tsv`. Independently written text, not SAE J2012 verbatim.
- **SAE J1979 standard PIDs** — implemented directly in `core` (`Pids`); the mode-01 live-data set.
- Other generic DTC sets (cross-checks): tekseport/obd2-codes (J2012, attribution),
  mytrile/obd-trouble-codes (JSON/CSV/SQLite).

## Layer 2 — manufacturer diagnostic data (per-make, verified, imported)

No open repository covers manufacturer DIDs, as-built bit meanings, OEM DTC text, or module
addresses. PathScan's model is to **import a verified definition** per vehicle rather than guess.
Sources used/validated so far:

- **CarCoding Ford ECU map** — <https://carcoding.app/en/ecu/brand/ford/> — Ford/Lincoln module
  diagnostic addresses; used to expand the address labels in `ModuleScanner.fordRoles`.
- **Factory service manuals** (module addresses, DTC charts, CONSULT/data-monitor items, HVAC &
  immobiliser data). A public S3-style mirror used during development:
  `servicemanuals-backend.fly.storage.tigris.dev` — holds a full **Ford Ranger 2019 (PX3)** set
  and a complete **2005 Nissan Pathfinder** FSM (sections: `lan`, `ec`, `bl`, `di`, `atc`, `sc`, …),
  among other makes. No Ford Edge in that mirror.
- **FORScan** (community) — the authoritative per-VIN module list; the way to identify an
  undocumented address (e.g. Edge `7F1`, still unidentified by any table).

## Layer 3 — broadcast CAN signals (DBC) — FUTURE / back pocket

Not used today. Relevant if PathScan ever grows toward **live broadcast decoding or ADAS**:

- **commaai/opendbc** — <https://github.com/commaai/opendbc> — reverse-engineered DBC signal
  definitions (per make/model) + parsing library. Coverage is driven by openpilot's ADAS support,
  so it is strong on newer ADAS-equipped cars and thin on older/K-line vehicles.
- **iDoka/awesome-automotive-can-id** — <https://github.com/iDoka/awesome-automotive-can-id> —
  curated index of public DBC / CAN-ID resources by make.
- **cantools** — DBC/KCD/SYM parsing (tooling).

### ADAS — a likely separate future project

ADAS work (lane-keep, ACC, blind-spot) means decoding/participating in **broadcast** powertrain
and camera/radar buses, often needing message injection and extra hardware — a different shape of
project from PathScan's read/clear/define diagnostics.

**opendbc glossary** (from the opendbc README):

- **port** — the integration/support of a specific car.
- **lateral control** — steering control. **longitudinal control** — gas/brake control.
- **fingerprinting** — automatically identifying the car from its bus traffic.
- **LKAS** — lane keeping assist. **ACC** — adaptive cruise control.
- **harness** — car-specific hardware that taps the car and intercepts the ADAS messages.
- **panda** — hardware to get on a car's CAN bus (<https://github.com/commaai/panda>).
- **ECU** — a control module. **CAN bus** — the bus connecting the ECUs.
- **cabana** — comma's tool for reverse-engineering CAN messages.
- **DBC file** — definitions for messages on a CAN bus.
- **openpilot** — comma's ADAS system built on opendbc. **comma** — the company. **comma four** —
  the hardware that runs openpilot.

**Toolchain & data worth keeping:**

- **cabana** — reverse-engineer CAN messages — <https://github.com/commaai/openpilot/tree/master/tools/cabana>
- **can_print_changes.py** — diff the whole bus across two drives (e.g. LKAS off vs on) —
  <https://github.com/commaai/openpilot/blob/master/selfdrive/debug/can_print_changes.py>
- **longitudinal_maneuvers** + **opendbc-data** — eval/tune longitudinal control —
  <https://github.com/commaai/openpilot/tree/master/tools/longitudinal_maneuvers> ·
  <https://commaai.github.io/opendbc-data/>
- **commaCarSegments** — CAN data from ~300 car models —
  <https://huggingface.co/datasets/commaai/commaCarSegments>
- Talks: "How Do We Control The Car?" (COMMA_CON 2021), "How to Port a Car" (COMMA_CON 2023).

**Hardware reality / where PathScan fits.** PathScan talks through an ELM327/OBDLink adapter —
request/response diagnostics on the OBD-II port. openpilot *control* (steering/gas/brakes) needs a
**panda + car-specific harness** to physically tap and **inject** on the ADAS bus; an OBD dongle
cannot do that. What the OBDLink *can* do is **passively sniff broadcast CAN** (PathScan already has
a receive-only CAN monitor).

**Implemented:** read-only **DBC decoding** in the CAN monitor (`core/Dbc.kt`). Load an opendbc
`.dbc` (or any DBC, e.g. one built with cabana) and live broadcast frames are translated into named
signals (e.g. "VehicleSpeed: 42 km/h") under each raw frame. Observe-only — nothing is transmitted.
Actuation remains out of scope for a diagnostics app and belongs in a separate, openpilot-shaped
project with the right hardware (panda + harness).
