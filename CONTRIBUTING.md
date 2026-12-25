# Contributing to Vapk

## Development setup

Read `docs/DEVELOPMENT.md` first. The repository uses:

- Kotlin/JVM 17 + Gradle 8.14.1 (`./gradlew`)
- Android SDK 35 for the Android module
- Shared `core/` module for all platform-independent logic

## Workflow

1. Create a focused branch from `main`.
2. If the change is substantial, write or update a plan under `docs/`.
3. Put shared logic in `core/`; keep Android/Windows platform code as thin adapters.
4. Add or update tests for core/refresh/rule/storage behavior.
5. Run the required checks:

```bash
./gradlew :core:test
./gradlew :desktop:compileKotlin :desktop:fatJar
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

6. Update relevant docs (`docs/ARCHITECTURE.md`, `docs/WINDOWS.md`, `README.md`) and progress notes if behavior changes.
7. Commit with Conventional Commits, e.g. `fix: ...`, `feat: ...`, `docs: ...`, `test: ...`, `refactor: ...`.

## Architecture rules

- Do not create a second refresh/probe/rule-update pipeline in `desktop/`; extend `core/` and adapt on the platform.
- Shared defaults belong in `core/config/AppDefaults.kt`; old-default migrations belong in `core/config/PreferenceMigrations.kt`.
- Platform adapters may handle UI, storage format, runtime process/VpnService, and native probe transport only.
- If Android and Windows need the same non-UI feature, extract it to `core/` first and add core tests.

## Security and release hygiene

- Never commit keystores, passwords, tokens, `dist/` artifacts, APKs, AARs, bundled Xray binaries, or local agent state.
- Never publish application source code or source archives. Public releases only carry APK / Windows installer binaries.
- Do not reuse leaked or hard-coded credentials; use GitHub Secrets / environment variables.

## Code style

- Follow `.editorconfig` and existing Kotlin style in the repo.
- Keep changes small and reviewable; avoid unrelated formatting/refactors in the same commit.
- Prefer clear Chinese/English comments only where behavior is non-obvious (especially edgetunnel/Xray quirks).
