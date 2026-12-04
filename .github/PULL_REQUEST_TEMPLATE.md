## What this changes

<!-- What the user will notice, and how the code gets there. Write "Fixes #123" to close an issue when this is merged. -->

## How it was tested

<!-- Device, Android version or ROM, and what you tried. -->

## Checklist

- [ ] The branch is based on the current `master` and covers one topic.
- [ ] `versionName`, `baseVersionCode`, `CHANGELOG.md` and `fastlane/` are unchanged (they are updated at release).
- [ ] `.agent_manifest.json` describes the files and behavior this changes.
- [ ] No new dependency, model, binary file or network access, or it was agreed in an issue first.
- [ ] `./gradlew testDebugUnitTest` passes.
- [ ] `tools/portrait-harness/run.sh` was run, if `PortraitEngine.cpp`, `PortraitSegNet.cpp` or `PortraitDepthNet.cpp` changed.
