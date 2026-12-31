# AirLab Companion for Android

An unofficial Android app for the [Networked Artifacts AirLab](https://networkedartifacts.com/airlab) air quality monitor. It connects over Bluetooth Low Energy to show live readings, browse saved recordings and change device settings.

This project is not affiliated with or endorsed by Networked Artifacts.

## Features

### Readings
- CO2, temperature, humidity, VOC index, NOx index, pressure and PM2.5
- A graph under each value, with its high, low and time range
- Loads the samples in the device's live memory, then checks for new ones every 5 seconds
- PM2.5 shows `--` if the device reports no reading

### Measurements
- Lists the recordings saved on the AirLab
- Downloads a recording and graphs it
- Exports a recording as a CSV file

### Status
- Power state and battery level
- Internal and external storage use
- WiFi/MQTT status and firmware version

### Power
- Battery-life presets from 3.3 to 71.3 days (estimates for a sleeping device on a full charge)
- Screen refresh, sleep sample rate and record sample rate
- VOC/NOx sensor mode and grace period

### Device settings
- Device name, long-term interval, awake sample rate, time zone and clock synchronization
- WiFi and MQTT
- Home Assistant discovery
- Bluetooth pairing, bonding and deep sleep
- Power light, CO2 light, developer menu, device temperature unit, altitude and clock compensation

Switches save as soon as you tap them. Text fields save when you press **Save** or **Configure**.

### Bluetooth
- Scan, connect and disconnect
- Shows GATT services and recent raw packets for troubleshooting

## Screenshots

![Readings](https://github.com/Furchee/AirLab-Companion-Android/blob/main/screenshots/Screenshot_1_com.furchee.airlabcompanion.jpg) ![Measurements](https://github.com/Furchee/AirLab-Companion-Android/blob/main/screenshots/Screenshot_2_com.furchee.airlabcompanion.jpg)
![Status](https://github.com/Furchee/AirLab-Companion-Android/blob/main/screenshots/Screenshot_3_com.furchee.airlabcompanion.jpg) ![Power](https://github.com/Furchee/AirLab-Companion-Android/blob/main/screenshots/Screenshot_4_com.furchee.airlabcompanion.jpg)
![Device](https://github.com/Furchee/AirLab-Companion-Android/blob/main/screenshots/Screenshot_5_com.furchee.airlabcompanion.jpg) ![Bluetooth](https://github.com/Furchee/AirLab-Companion-Android/blob/main/screenshots/Screenshot_6_com.furchee.airlabcompanion.jpg)

## Install

1. Download the APK from this repository's **Releases** page.
2. Open it on your Android phone and allow installs from that source if asked.

## Connect to your AirLab

1. Turn on Bluetooth on your phone.
2. If pairing is enabled on the AirLab (the default), open its Bluetooth pairing screen and leave it open.
3. In the app, open the **Bluetooth** tab, tap **Scan** and select your AirLab.
4. Allow the Bluetooth (or, on older Android, location) permission if asked.

## Build it yourself

1. Clone or download this repository.
2. Open the folder in Android Studio and wait for the Gradle sync to finish.
3. Connect your phone with USB debugging enabled and press **Run**.

To make a shareable APK, use **Build > Generate Signed App Bundle or APK** with your own signing key.

If your AirLab has a device password, set it in `password = ""` in `MainActivity.kt` before building. Never commit your password.

## Limitations

- Downloaded recordings are not stored in the app. Export the ones you want to keep.
- Recordings cannot be deleted from the app.
- Pressure is shown as measured, without correction to sea level.
- Idle screen and plugin management are not included.
- WiFi and MQTT passwords can be revealed on the Device tab, so take care with screenshots.

## Pebble Smart Watch Integration

This companion app features a functional pass-through for the pebble smart watch app that you can find in my git repositories.

## Project layout

| File | Purpose |
|---|---|
| `MainActivity.kt` | Permissions, scanning and the Bluetooth connection |
| `AirLabProtocol.kt` | Messages, sensor data, settings and file downloads |
| `Screens.kt` | The user interface and graphs |

## Credits

The communication protocol was worked out from the open-source [AirLab firmware](https://github.com/networkedartifacts/airlab) and [NAOS framework](https://github.com/256dpi/naos).
The code was written with the help of Claude Ai.
