# Third-party software in Ferry for Windows

Ferry itself is GPLv3 (see `LICENSE`), and the origins of its AirPlay code are in `NOTICE`.
The Windows app also includes these, unmodified, each under its own licence:

| Software | Used for | Licence | Source |
|---|---|---|---|
| FFmpeg (via JavaCPP Presets) | decoding video and sound, scaling | LGPL 3.0 or later | <https://ffmpeg.org>, <https://github.com/bytedeco/javacpp-presets> |
| JavaCPP | calling FFmpeg from Java | Apache 2.0 | <https://github.com/bytedeco/javacpp> |
| JmDNS | letting the iPhone find the PC | Apache 2.0 | <https://github.com/jmdns/jmdns> |
| JNA | keeping the display awake | Apache 2.0 or LGPL 2.1 | <https://github.com/java-native-access/jna> |
| Bouncy Castle | pairing cryptography | MIT-style | <https://www.bouncycastle.org> |
| dd-plist | Apple's property-list format | MIT | <https://github.com/3breadt/dd-plist> |
| Timber | logging | Apache 2.0 | <https://github.com/JakeWharton/timber> |
| Kotlin, kotlinx.coroutines | language and concurrency libraries | Apache 2.0 | <https://github.com/JetBrains/kotlin> |
| SLF4J | logging interface used by JmDNS | MIT | <https://www.slf4j.org> |
| OpenJDK (Eclipse Temurin) | the Java runtime inside the app | GPL 2.0 with Classpath Exception | <https://adoptium.net> |
