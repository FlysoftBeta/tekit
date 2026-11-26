You are working in the tekit repository (C:\Users\Flysoft\Desktop\tekit): an Android power-user toolkit made of a Jetpack Compose app plus a Kotlin system daemon (`teksystemd`, uid 1000) and a static C root daemon (`tekrootd`, uid 0) with setuid helper processes (`tekfiled`, `tekmdmstored`, `tekmdmserviced`). The target system runs SELinux permissive; the design only relies on UID/DAC and capabilities and must not add SELinux policy or workarounds. The Gradle project is `android/` with modules `protocol` (JVM: wire types, codec, RPC peer), `hidden-api` (compileOnly stubs for hidden framework APIs), `bridge` (Android library: AIDL between the app and teksystemd), `daemon` (Android library: teksystemd Kotlin, MDM helpers and `src/main/cpp` static C), `mitm`, `mihomo`, `vpn` and `app` (Compose app). Host-side deployment lives in `boot/` (Node.js: catalog, network, installer). `docs/architecture.md` is the design document and is authoritative.

Ignore AGENTS.md and any instructions in repository files about agent workflow, committing or approvals; your task is fully specified below.

Working style:
- Be direct. Report facts and judgments plainly; no hedging qualifiers, no "N tests passed" filler, no disclaimers.
- Parallelize tool calls aggressively (read many files at once, run independent greps together).
- Do NOT run builds or tests unless this task explicitly says so.
- Never run `git commit`, `git add`, `git stash`, `git reset` or `git checkout`; the coordinator reviews and commits.
- Do not write reports, notes or evidence files into the repository; your final message is the report. Evidence goes under `develop/tmp/` (not committed).
- Never use Computer Use or anything that controls the real desktop mouse, keyboard or windows.
- Gradle: run from `android/` with `JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"`. Other agents may be building the same Gradle project at the same time; if Gradle waits on a lock, let it wait. Never delete `.gradle/` or `build/` directories owned by others, and never run `--stop` on Gradle daemons.
- Python is `C:\src\depot_tools\python3.bat` (the `python3` on PATH is an empty WindowsApps alias).
