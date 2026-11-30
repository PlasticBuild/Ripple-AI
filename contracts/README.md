# Offline setup contracts

Run `./gradlew :contracts:test`. These tests compile the app's current
`OfflinePacks.java` and exercise its real orchestration against deterministic
Android/ML Kit task, network and storage stand-ins. They cover pause/retry,
single in-flight downloads, progress persistence, deletion intent, cleanup and
the completed fast path. They download no language packs and make no claim about
translation quality or Android rendering. The 59-language fixture is a snapshot
verified against the pinned ML Kit translate 17.0.3 dependency.
