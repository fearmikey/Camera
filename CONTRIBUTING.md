# Contributing to Aspicio Camera

Bug reports, feature requests and pull requests are welcome.

## What the project will and won't take

Aspicio Camera is built for F-Droid (its inclusion is pending; see Download in the README) and runs entirely on the device. That sets a few limits:

- No network access, no Google Play Services, no analytics, no proprietary libraries.
- No new dependency, ML model, runtime or other binary file without agreeing it in an issue first. The two Portrait models and the Zoom Enhance model are the only binary data files in the repository.
- Release builds are reproducible: nothing that depends on the build machine, its paths or the time may go into the build.

## Reporting a bug or requesting a feature

Open an issue at <https://github.com/fearmikey/Aspicio-Camera/issues/new/choose> and pick the form that fits. Camera bugs often depend on the phone and its camera driver, so the device, the Android version or ROM and a log (`adb logcat`) make a fix much more likely.

Remove anything personal from photos and logs before attaching them. Photos can carry your location in their metadata.

## Pull requests

For anything larger than a small fix, open an issue first so the approach is agreed before you write the code.

1. Fork the repository and create a branch from the current `master`. Don't work on your fork's `master`.
2. Keep each pull request to one topic. A bug fix and a new mode are two pull requests.
3. Leave `versionName`, `baseVersionCode`, `CHANGELOG.md` and `fastlane/` alone. Versions and changelogs are written at release time, and you are credited there.
4. Update `.agent_manifest.json` for the files and behavior you changed. It is the project's code map, and `AGENTS.md` describes how it is kept. The same file lists the conventions for adding a camera mode, a preference or an engine capability.
5. Run the unit tests: `./gradlew testDebugUnitTest`. If you touched `PortraitEngine.cpp`, `PortraitSegNet.cpp` or `PortraitDepthNet.cpp`, also run `tools/portrait-harness/run.sh`.
6. Say in the pull request which device and Android version you tested on. Write `Fixes #123` in the description to close an issue when it is merged.
7. No AI co-author trailers or "Generated with" lines in commit messages.

Every pull request is built and unit-tested automatically (`.github/workflows/build.yml`). The first run for a new contributor waits for the maintainer's approval.

If `master` moves while your pull request is open, rebase your branch on it. Pull requests are squash-merged, so your change lands as one commit with you as its author.

## Building

Open the project in Android Studio with the NDK and CMake 3.22.1 installed, or build from the command line:

```
./gradlew assembleDebug -PabiFilter=arm64-v8a
```

The app needs Android 12 (API 31) or higher. See the README for more.

## Releases

The maintainer cuts releases: a tag and signed per-ABI APKs on the GitHub release (the README's Download section explains which one to pick). Once the app is on F-Droid, F-Droid builds the same tag from source. Merged pull requests ship with the next release.

## License

Aspicio Camera is licensed under the GNU General Public License, version 3 or later. By opening a pull request you agree that your contribution is licensed under the same terms.
