Read [CONTRIBUTING.md](CONTRIBUTING.md) before changing anything.

Run its validation commands before proposing a change:

```sh
./gradlew spotlessCheck check
bin/entangle build
./gradlew :regression:installDist
regression/build/install/regression/bin/regression against-gradle
regression/build/install/regression/bin/regression shell-session
regression/build/install/regression/bin/regression extension
```
