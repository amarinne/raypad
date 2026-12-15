<div align="center">

<img src="assets/raypad-icon.png" width="128" alt="RayPad icon">

# RayPad

IR remote and NFC card manager for Android.

</div>

## Features

<details>
<summary><b>Screenshots</b></summary>

<img src="assets/showcase.png" alt="RayPad screens">

</details>

<details>
<summary><b>Capabilities</b></summary>

| | |
| :--- | :--- |
| IR pads | Handheld layouts for TV, AC, Fan, Audio, and Light with hold-to-repeat. |
| AC thermostats | Stateful AC controls with saved room state. |
| Remote catalog | Bundled preset search, live testing, signal matching, and code sweeping. |
| IR outputs | Phone IR, Flipper Bluetooth/USB, USB-C IR, Wi-Fi hubs, and Audio IR. |
| NFC | Tag scanner, HCE NDEF emulation, and root Static UID emulation. |
| Flipper & imports | Read/write Flipper files, Sub-GHz handoff to [Flipper](https://play.google.com/store/apps/details?id=com.flipperdevices.app), and root import from Mi Remote and Flipper. |
| Shortcuts & backup | Home widgets, Quick Settings tile, HyperOS lock-screen shortcut (root), and `.zip` backup. |

</details>

<details>
<summary><b>Root Static UID NFC hardware support</b></summary>

Applies only to the phone's NFC controller chip (not the CPU or IR blaster). Root Static UID patches `libnfc-nxp.conf`.

| NFC controller | Config | Common devices | Status |
| :--- | :--- | :--- | :---: |
| NXP (`PN5xx`, `SN100`, `SN110`, `SN220`, Qualcomm `NQ`) | `libnfc-nxp.conf` | Xiaomi / Redmi / Poco, OnePlus / Oppo / Realme, Sony, Motorola, Nothing, ASUS, Snapdragon Samsung Galaxy (e.g. Z Fold3, Z Flip4, S22–S24) | ✅ |
| STMicroelectronics (`ST21NFC`, `ST54J`, `ST54K`, `ST54L`) | `libnfc-hal-st.conf` | Google Pixel 6 and newer | ❌ |
| Samsung LSI (`S3FWRN`, `S3NRN`) | `libnfc-sec-vendor.conf` | Exynos and mid-range/older Samsung Galaxy models | ❌ |
| Broadcom (`BCM2079x`) | `libnfc-brcm.conf` |  | ❌ |

If you have rooted device with STMicroelectronics, Samsung LSI, or Broadcom NFC hardware, contributions are welcome.

</details>

## Install

- Download [latest release APK](https://github.com/amarinne/raypad/releases/latest).
- Track updates with [Obtainium](https://github.com/ImranR98/Obtainium) (`https://github.com/amarinne/raypad`).

## Build

Requires JDK 21 and Android SDK (API 37).

```sh
JAVA_HOME=/path/to/jdk21 ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## Contributing

Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request.

---

[GPL-3.0](LICENSE) · [NOTICE](NOTICE)
