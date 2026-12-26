# Contributing

Read [`README.md`](README.md) and [`docs/`](docs). The server builds against a checkout of [rulesEngine](https://github.com/sc-boardgame/rulesEngine) next to it, at the revision pinned in [`.engine-ref`](.engine-ref).

A Java 24 JDK, and Docker for the Testcontainers-based persistence tests.

```sh
git clone https://github.com/sc-boardgame/rulesEngine ../rulesEngine   # then check out the SHA in .engine-ref
./gradlew build         # compile + tests (the Postgres tests need Docker)
```

- Open an issue first for larger changes.
- PR titles follow [Conventional Commits](https://www.conventionalcommits.org/) (`fix:`, `feat:`, ...); PRs are squash-merged.
- Logic changes need tests.
- No artwork, card scans or rulebook pages from the published game.

Contributions are licensed under the [AGPL-3.0-or-later](LICENSE).
