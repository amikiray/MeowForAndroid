# Contributing to Meow for Android

## Development Environment

- **Android / Kotlin**: Open the project in Android Studio or IntelliJ IDEA with **JDK 17** and Android SDK (API 34, NDK 27). Use the project Kotlin code style (`Settings` → `Editor` → `Code Style` → `Kotlin` → `Scheme: Project`).
- **Rust JNI Bridge** (`core/src/main/rust/bridge/`): Format with `rustfmt` and verify changes with:

  ```bash
  cargo test --manifest-path core/src/main/rust/bridge/Cargo.toml
  ```

## Commit & Pull Request Conventions

- Use capitalized prefixes in commit titles matching existing repository history:
  - `Feature: ...` — new user-facing capability
  - `Improve: ...` — performance, UX, or architecture improvement
  - `Fix: ...` — bug fix
  - `Chore: ...` — dependencies, docs, CI, or maintenance
- Open pull requests from a feature branch against `main`; do not commit signing keys (`*.keystore`, `signing.properties`) or local build outputs.

## License

Contributions to Meow for Android are licensed under the [GPLv3](./LICENSE).
