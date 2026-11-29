# PocketSDR

An Android application for exploring radio spectrum with USB RTL-SDR receivers, starting with the Nooelec NESDR Nano 3.

## Current status

Early scaffold: Compose interface, USB host device discovery and permission request, placeholder spectrum display, and GitHub Actions debug APK workflow.

**Live RF reception is not implemented yet.** The next milestone is integrating a compatible RTL-SDR native driver, validating USB control/bulk transfers on the Nano 3, then implementing IQ sampling, FFT spectrum and waterfall rendering.

## Build

Requires JDK 17 and Gradle 8.11.1:

```bash
gradle assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`

## Device

- Android 8.0+ (API 26)
- USB host / USB-C OTG
- RTL-SDR-compatible USB receiver
