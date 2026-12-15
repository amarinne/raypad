# Contributing to RayPad

## Scope

- Open an issue first for large UI changes, new IR/NFC hardware backends, or protocol engines.
- Keep each pull request focused on one change and match the existing Kotlin and Jetpack Compose structure.
- Do not commit personal `.ir` or `.nfc` captures, home dumps, or signing keys.

## License

- RayPad is licensed under [GPL-3.0](LICENSE).
- IR protocol encoders, AC encoders, and catalog converters must be compatible with GPL-3.0 (see [NOTICE](NOTICE)). Do not copy proprietary dumps or incompatible code.

## Verification

Run unit tests, lint, and a debug build before submitting:

```sh
JAVA_HOME=/path/to/jdk21 ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

- Add or update unit tests for parsers, protocol encoders, catalog matching, and state changes.
- For hardware or UI changes (IR blasters, USB-C/Wi-Fi hubs, NFC HCE or Static UID, root importers), list the physical device, Android version, and root manager tested in the pull request.

## UI and copy

- Use short, plain English labels.
- Keep error messages to the only failure cause.
- Avoid redundant headings, filler copy, and speculative disclaimers.

## AI and coding agents

- You (the human) are responsible for everything you submit: know what the change does, and verify UI or hardware behavior on a real device. Unverified slop or unrelated refactors will be closed.
- Do not edit `LICENSE`, `NOTICE`, or release/signing configuration unless explicitly requested.
