# Ferry for Windows

**This folder is the Windows app.** It shows your iPhone's, iPad's or Android phone's screen on a Windows
PC, over your own Wi-Fi. No cable, no account, no time limit, and it never uses the internet.

(The Fire TV app is in [`../app`](../app).)

## Install

Needs 64-bit Windows 10 or 11.

1. Open [**Releases**](https://github.com/BPRVT/Ferry/releases?q=windows) and find the newest
   **Ferry for Windows**.
2. Download **`Ferry-Windows-Setup-….exe`** and run it. It installs just for you, so it needs no
   administrator password.
   - Prefer not to install? Download **`Ferry-Windows-Portable-….zip`** instead, unzip it, and open
     `Ferry.exe` inside.
3. Windows may say **"Windows protected your PC"**, because Ferry is not signed with a paid
   certificate. Choose **More info → Run anyway**.
4. Open Ferry. When **Windows Firewall** asks, choose **Allow**. Without this your phone and the PC
   cannot find each other.

The switch at the top of Ferry chooses between **iPhone / iPad** and **Android**. It remembers your choice.

## Mirror an iPhone or iPad

1. Open Ferry on the PC, set to **iPhone / iPad**, and wait for **Ready**.
2. On the iPhone or iPad, open **Control Center** and tap **Screen Mirroring**.
3. Choose **Ferry PC**.

The window takes the shape of your screen and turns when you turn the phone. To stop, tap **Stop
Mirroring** on the phone, or just close Ferry.

## Mirror an Android phone

For Android 11 or later, such as any recent Google Pixel or Samsung Galaxy. Nothing is installed on the
phone. Ferry uses Android's own **Wireless debugging**, so there is some setting up, once.

### The first time

On the phone, with it on the same Wi-Fi as the PC:

1. **Unlock Developer options.** Open **Settings → About phone** and tap **Build number** seven times,
   until it says you are a developer. It may ask for your PIN.
   (Samsung: **Settings → About phone → Software information → Build number**.)
2. **Turn on Wireless debugging.** Open **Settings → System → Developer options**, scroll to
   **Wireless debugging**, and turn it on. Choose **OK** or **Allow** when it asks whether you
   are sure, and about this network.
   (Samsung: **Developer options** is at the very bottom of Settings.)
3. On the PC, set Ferry's switch to **Android**. It shows a QR code.
4. On the phone, tap the words **Wireless debugging** to open its page, tap **Pair device with QR code**,
   and point the camera at Ferry.

The phone appears on the PC by itself a moment later.

Can't scan? Choose **Use a 6-digit code instead** in Ferry, and **Pair device with pairing code** on the
phone.

### After that

1. Turn on **Wireless debugging** on the phone, if it is off. Android may turn it off when the phone
   restarts or leaves your Wi-Fi.
2. Open Ferry, unlock the phone, and choose **Mirror** *your phone*.

To stop, right-click the picture and choose **Disconnect**, or just close Ferry. Sound comes out of the PC
instead of the phone while you mirror, and the phone's screen stays on.

**A shortcut for step 1:** in Developer options, open **Quick settings developer tiles** and turn on
**Wireless debugging**. It is then a button in the panel you swipe down from the top of the screen.

### Is that safe?

Wireless debugging lets a *paired* computer control the phone, so pair only your own PC. Others on your
Wi-Fi cannot get in without pairing, which needs your unlocked phone. You can turn it off whenever you are not
mirroring, and Ferry still remembers the phone. To undo everything: on the phone, open **Wireless
debugging**, tap the PC under **Paired devices**, and choose **Forget**. Some banking apps complain while Developer
options are on; turning them off at the top of their page settles that, and they can be turned on again.

## While mirroring

| To do this | Do this |
|---|---|
| Full screen | Double-click the picture, or press `F11` (`Esc` to leave) |
| Fill the whole screen, without black edges | Press `S` (again to undo) |
| Actual size, one pixel for one pixel | Press `1` |
| Options | Right-click the picture, or use the **Options** button on the start page |

If the actual size is bigger than your laptop's screen, Ferry shrinks it to fit.

The cat on the start page turns round while Ferry is busy, and is happy when it is ready. It also likes
being stroked with the mouse, and clicked (twice, quickly).

### Options

| Option | Starts as | What it does |
|---|---|---|
| Fill the screen | Off | Enlarges the picture until no black edges are left, trimming a little where it does not fit. Nothing is distorted. Made for an iPad held sideways. One held upright is shown whole, as more than half of it would be lost |
| Always on top | Off | Keeps the picture above other windows |
| Change name (iPhone) | `Ferry PC` | The name your iPhone shows |
| Picture | 1080p | 1440p is sharper, most of all for an iPad filling the screen; 720p is easier on a slow PC or weak Wi-Fi |
| Play sound on this PC | On | Turn off to mirror the picture only, leaving an Android phone's sound on the phone |
| Weak Wi-Fi: smoother, with more delay (iPhone) | Off | Holds a moment of video so that Wi-Fi hiccups do not show |

## If something is wrong

**The iPhone does not list this PC.**
- Both must be on the same Wi-Fi. Guest networks often keep devices apart.
- In the Start menu, search for **Allow an app through Windows Firewall** and tick both boxes beside
  **Ferry**.
- Turn off any VPN on the PC or the phone and try again.

**Ferry does not find the Android phone, or the QR code does nothing.**
- Check that **Wireless debugging** is still on. Android may turn it off by itself when the phone restarts
  or changes Wi-Fi.
- Both must be on the same Wi-Fi, without a VPN, and the phone not on a guest network.
- Some Wi-Fi keeps devices from finding each other. Then pair with the 6-digit code, typing in the address
  the phone shows, and mirror with **Options → Connect by address**, using the address on the phone's
  Wireless debugging page, such as `192.168.1.20:37123` or `Android_ABC123.local:37123`. (The two addresses end in different numbers.)

**"The phone no longer knows this PC".** Choose **Add another phone** and pair again.

**The Android lock screen or a password field is black.** Android hides those. Unlock the phone.

**"Ferry is already running, or another AirPlay app is."** Only one AirPlay receiver can run at a time.
Close iTunes-style receivers such as AirServer, LonelyScreen or UxPlay. If you have just closed Ferry,
wait a few seconds.

**Netflix, Disney+ and similar show a black picture.** Those apps block their video from being
mirrored. Ferry cannot change that.

**Anything else.** Options → **Debugging**:

- **Show live details** (or press `F12`) draws the connection, picture and sound status over the window,
  and makes the log more detailed. Turn it on, then make the problem happen again.
- **Save debug report** puts one zip file on your desktop with the log, any crash details, and facts
  about the PC: network type, firewall rules, screens, sound devices.

If Ferry crashes, it offers to save that report the next time you open it. Nothing is ever sent
anywhere by itself. The report names this PC, its user account, devices and network addresses, so look
inside before posting it in a public [GitHub issue](https://github.com/BPRVT/Ferry/issues).

## Good to know

- While Ferry is open and set to iPhone / iPad, anyone on your Wi-Fi can mirror to this PC. Close it when
  you are done.
- Settings and the log are in `%LOCALAPPDATA%\FerryData`. Uninstalling leaves that folder; delete it
  to remove everything. The key that Android phones know this PC by is in `.android` in your user folder,
  where every Android tool keeps it.

## For developers

The receiver is **not a copy** of the Fire TV app's: this build compiles the same source files from
`../app/src/main`, so a fix there reaches both. What is here is what differs on a PC.

| Here | What it is |
|---|---|
| `src/main/kotlin/com/ferry/windows` | The app: window, options, drawing |
| `src/main/kotlin/com/ferry/windows/android` | Mirroring Android phones: finding, pairing, and playing what scrcpy's phone-side program sends |
| `src/main/kotlin/com/ferry/receiver` | Windows versions of the two files that are Android through and through: video decoding, and the unused web-video player |
| `src/main/kotlin/android` | Small stand-ins for the few Android classes the shared code calls: sound, network announcements, saved settings |
| `native` | Builds the shared FairPlay and ALAC C code as Windows DLLs |
| `src/test` | `FakeIPhone` and `FakeAndroid` play the phone's side of a session over real sockets |
| `ci/smoke-test.ps1` | Mirrors test videos to a finished `Ferry.exe` and looks for them on the screen |
| `ci/android-check.sh` | Pairs with a real Android in an emulator and mirrors it |

The build takes Google's adb and scrcpy's phone-side program from [scrcpy's release](https://github.com/Genymobile/scrcpy/releases),
checks the file's SHA-256, and puts them inside Ferry. Ferry does not use the rest of scrcpy. Its stream format
can change between versions, so after changing the version in `build.gradle.kts`, let the emulator check run.

It is a separate Gradle build and needs no Android SDK: JDK 21, CMake and a C++ compiler (MinGW-w64 on
Windows), plus WiX 3 for the installer. From the top of the repository:

```
./gradlew -p windows test               # the tests
./gradlew -p windows run                # run it
./gradlew -p windows fakeIPhone         # with Ferry running: mirror a test video to it
./gradlew -p windows fakeAndroid        # a phone for Ferry to find; see FakeAndroidMain
./gradlew -p windows packageApp         # build/app/Ferry/Ferry.exe
./gradlew -p windows packageInstaller   # build/installer/
```

**To release:** set `version` in `build.gradle.kts`, update `RELEASE_NOTES.md`, then push a tag named
`windows-v` plus that version, or make a release with that tag on GitHub's website and leave it empty.
GitHub builds and tests the app, then adds the downloads. Fire TV releases use plain `v`
tags and are not affected.
