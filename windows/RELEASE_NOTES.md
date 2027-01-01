Mirror your iPhone, iPad or Android phone to a Windows PC over your own Wi-Fi. Free, no cable, no account, no time limit.

**This is the Windows app. For the Fire TV app, see the releases named "Ferry 8.x".**

### New in 2.0.0: Android

- **A switch at the top: iPhone / iPad or Android.**
- **Mirrors Android phones, picture and sound, without a cable.** For Android 11 or later. Made with the Google Pixel in mind
- **Nothing to install on the phone.** You turn on Android's own *Wireless debugging* and scan a QR code, once
- Full screen, fill the screen, and the cat all work the same as with an iPhone

### Better: Fill the screen

**Stretch** is now **Fill the screen** (press `S`). An iPad's picture keeps its true shape and grows to cover the whole screen, with a little trimmed at the top and bottom, instead of being pulled wide. For the sharpest result, also choose **Options → Picture → Sharper (1440p)**.

Setting up takes about five minutes the first time. The [Windows guide](https://github.com/BPRVT/Ferry/blob/windows-v2.0.0/windows/README.md#mirror-an-android-phone) goes through it step by step.

### Install

1. Download **Ferry-Windows-Setup** below and run it. It replaces an older version and keeps your settings. (Or the **Portable** zip: unzip it and open `Ferry.exe`.)
2. If Windows says "Windows protected your PC", choose **More info → Run anyway**. Ferry is not signed with a paid certificate.
3. Open Ferry, and choose **Allow** when Windows Firewall asks.
4. **iPhone or iPad:** Control Center → Screen Mirroring → **Ferry PC**.
   **Android:** set the switch to Android and follow the steps.

Needs 64-bit Windows 10 or 11.

### Good to know

- Netflix, Disney+ and other protected video shows black, on any phone.
- **Android mirroring is new.** It has been tested with Android 17 running on a computer, not yet on a phone in the hand. If yours does not connect, choose **Options → Debugging → Save debug report** and [open an issue](https://github.com/BPRVT/Ferry/issues).
- Android mirroring uses [scrcpy](https://github.com/Genymobile/scrcpy)'s phone-side program and Google's adb, both open source.
