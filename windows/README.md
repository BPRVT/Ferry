# Ferry for Windows

**This folder is the Windows app.** It shows your iPhone's or iPad's screen on a Windows PC, over your
own Wi-Fi. It is free, needs no account, has no time limit, and never uses the internet.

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
4. Open Ferry. When **Windows Firewall** asks, choose **Allow**. Without this your iPhone cannot
   reach the PC.

## Mirror your screen

1. Open Ferry on the PC and wait for **Ready**.
2. On the iPhone or iPad, open **Control Center** and tap **Screen Mirroring**.
3. Choose **Ferry PC**.

The window takes the shape of your screen and turns when you turn the phone. To stop, tap **Stop
Mirroring** on the phone, or just close Ferry.

| To do this | Do this |
|---|---|
| Full screen | Double-click the picture, or press `F11` (`Esc` to leave) |
| Stretch to fill the whole screen, without black edges | Press `S` (again to undo) |
| Actual size, one pixel for one pixel | Press `1` |
| Options | Right-click the picture, or use the **Options** button on the start page |

If the actual size is bigger than your laptop's screen, Ferry shrinks it to fit.

The cat on the start page turns round while Ferry is busy, and is happy when it is ready. It also likes
being stroked with the mouse, and clicked (twice, quickly).

### Options

| Option | Starts as | What it does |
|---|---|---|
| Stretch to fill the screen | Off | Fills the black edges by changing the picture's shape, so things look wider. Best for an iPad held sideways |
| Always on top | Off | Keeps the picture above other windows |
| Change name | `Ferry PC` | The name your iPhone shows |
| Picture | 1080p | 1440p is sharper; 720p is easier on a slow PC or weak Wi-Fi |
| Play sound on this PC | On | Turn off to mirror the picture only |
| Weak Wi-Fi: smoother, with more delay | Off | Holds a moment of video so that Wi-Fi hiccups do not show |

## If something is wrong

**The iPhone does not list this PC.**
- Both must be on the same Wi-Fi. Guest networks often keep devices apart.
- In the Start menu, search for **Allow an app through Windows Firewall** and tick both boxes beside
  **Ferry**.
- Turn off any VPN on the PC or the phone and try again.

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

- While Ferry is open, anyone on your Wi-Fi can mirror to this PC. Close it when you are done.
- Settings and the log are in `%LOCALAPPDATA%\FerryData`. Uninstalling leaves that folder; delete it
  to remove everything.

## For developers

The receiver is **not a copy** of the Fire TV app's: this build compiles the same source files from
`../app/src/main`, so a fix there reaches both. What is here is what differs on a PC.

| Here | What it is |
|---|---|
| `src/main/kotlin/com/ferry/windows` | The app: window, options, drawing |
| `src/main/kotlin/com/ferry/receiver` | Windows versions of the two files that are Android through and through: video decoding, and the unused web-video player |
| `src/main/kotlin/android` | Small stand-ins for the few Android classes the shared code calls: sound, network announcements, saved settings |
| `native` | Builds the shared FairPlay and ALAC C code as Windows DLLs |
| `src/test` | `FakeIPhone` plays the phone's side of a session over real sockets |
| `ci/smoke-test.ps1` | Mirrors a test video to a finished `Ferry.exe` and looks for it on the screen |

It is a separate Gradle build and needs no Android SDK: JDK 21, CMake and a C++ compiler (MinGW-w64 on
Windows), plus WiX 3 for the installer. From the top of the repository:

```
./gradlew -p windows test               # the tests
./gradlew -p windows run                # run it
./gradlew -p windows fakeIPhone         # with Ferry running: mirror a test video to it
./gradlew -p windows packageApp         # build/app/Ferry/Ferry.exe
./gradlew -p windows packageInstaller   # build/installer/
```

**To release:** set `version` in `build.gradle.kts`, update `RELEASE_NOTES.md`, then push a tag named
`windows-v` plus that version, or make a release with that tag on GitHub's website and leave it empty.
GitHub builds and tests the app, then adds the downloads. Fire TV releases use plain `v`
tags and are not affected.
