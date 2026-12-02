# PathScan

An Android diagnostic app for an OBDLink MX+ (any ELM327/STN Bluetooth Classic adapter works),
built for a 2005 Nissan Pathfinder but usable on any OBD-II vehicle.

## What it does

| Screen  | What you get |
|---------|--------------|
| Connect | Picks the paired adapter, auto-detects the vehicle protocol, reads the VIN |
| Engine  | Check-engine light status, stored / pending / permanent codes with descriptions, readiness monitors, freeze frame, clear codes (with confirmation) |
| Modules | **Experimental** Nissan module scan: probes K-line (KWP2000 fast and 5-baud init) and CAN addresses, identifies what answers, reads and clears codes per module |
| Live    | Every engine parameter the ECM reports as supported, metric and US units |
| Log     | Full timestamped adapter conversation, a read-only console, and export via the share sheet |

## Safety

Every request to the vehicle goes through `CommandPolicy`, an allow-list in the protocol core:
read services, tester-present, session start/stop (including Nissan's diagnostic session
`10 C0`, which Nissan modules require before they answer read requests), and clearing codes
only after an explicit confirmation. Writes, routines, actuator control, security access, resets and programming are
refused before they reach the adapter, whichever screen produced them. The adapter is never
sent an empty line (the ELM327 repeats the previous command on one).

## Why the module scan is experimental

Nissan does not publish how its modules are addressed on the diagnostic connector. Instead
of trusting a hard-coded table, the scanner tries each likely address, records exactly what
answers, and reads codes with standard read-only services. Module roles shown in the app are
guesses from address ranges and code letters. After a scan, share the log from the Log tab:
the log is what turns those guesses into a confirmed module map for this truck.

## Install

Download the APK from the **latest** release of this repository on the phone, open it, and
allow installs from that source when Android asks. Later builds install as updates.

Before connecting: pair the MX+ in Android Bluetooth settings (press the button on the
adapter first), plug it in, and turn the ignition ON (engine off is fine for reading codes).

## Build

```
./gradlew :core:test :app:assembleRelease
```

`core/` is pure Kotlin (no Android) and holds the protocol stack: adapter link, frame parsing
with K-line checksum and ISO-TP reassembly, OBD-II services, the module scanner and the safety
policy. Its tests run against `FakeElm`, a simulated adapter plus vehicle that speaks the real
ELM327 text protocol. Pass `-PcoreOnly` to build just the core without the Android SDK.

`app/` is the Jetpack Compose UI and the Bluetooth transport.

### Signing

Builds are signed with `app/sideload.keystore`, a key committed on purpose so every build
(local or CI) carries the same signature and updates install cleanly. It protects nothing
secret. To use a private key instead, set the repository secrets `PATHSCAN_KEYSTORE_BASE64`,
`PATHSCAN_KEYSTORE_PASSWORD`, `PATHSCAN_KEY_ALIAS` and `PATHSCAN_KEY_PASSWORD`. Switching keys
means uninstalling the old build once.

## License

GPL-2.0-or-later (see `LICENSE`). Generic trouble-code descriptions come from
[OBDex](https://github.com/foerbsnavi/OBDex) (CC0-1.0, public domain); see `THIRD_PARTY_NOTICES.md`.

The generic trouble-code data is no longer GPL (the previous source, python-OBD, was GPL-2.0), so
the project is free to relicense if desired; it is kept GPL-2.0-or-later here until that is decided.
