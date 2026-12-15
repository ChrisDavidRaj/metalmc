# MetalMC

A Minecraft Forge mod that replaces/bridges OpenGL rendering calls with native Apple Metal on macOS.

## Prerequisites

- macOS (Apple Silicon or Intel) with Xcode Command Line Tools (`clang++`, Metal SDK)
- Java 17 (for Minecraft 1.20.1 / ForgeGradle)
- Gradle (included via `./gradlew`)

## Installation & Build

```bash
git clone https://github.com/ChrisDavidRaj/metalmc.git
cd metalmc
./gradlew build
```

The compiled mod JAR will be output to `build/libs/`.

## Quick Example (Run Client)

```bash
./gradlew runClient
```

## License

MIT — see [LICENSE](LICENSE).
