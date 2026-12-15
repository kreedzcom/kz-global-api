# Contributing to KZ Global API

This repository contains the Kotlin backend for KZ Global. You can help by reporting a problem, suggesting a feature, improving an example, or changing the code.

## Report a bug or suggest a feature

[Search existing issues](https://github.com/kreedzcom/kz-global-api/issues) first. Add details to a matching issue or [open a new one](https://github.com/kreedzcom/kz-global-api/issues/new).

- **Bug reports** should include steps to reproduce the problem, what you expected, and what happened. For a ranking or replay issue, include the map, category (Pro or Nub), and a public record link or ID if available. For an API request, include the endpoint, query parameters, and HTTP status.
- **Feature requests** should describe who would benefit and give a concrete example. For a larger change, discuss the approach in an issue before starting work.

Issues and pull requests are public. Remove credentials, server keys, signed replay URLs, and private player data from examples, logs, and screenshots.

## Make your first change

1. [Fork the repository](https://github.com/kreedzcom/kz-global-api/fork), clone your fork, and create a branch from `main`.
2. Pick one change. For example, check a leaderboard request in the [REST guide](docs/public-api.md) against the [OpenAPI contract](src/main/resources/openapi.json). For backend work, see the [architecture overview](docs/architecture.md) and [coding conventions](AGENTS.md).
3. Install JDK 25 and run the test suite from the repository root with the included Gradle wrapper.

```sh
./gradlew test
```

In Windows PowerShell, run `.\gradlew.bat test`. The regular tests use an in-memory database where needed. They require no Docker service, `.env` file, or production credentials. To run the API itself, follow the [local setup instructions](README.md#getting-started).

## Database changes

Use the next unused Flyway version in `src/main/resources/db/migration/V{n}__{description}.sql`. Never edit or rename a migration already on `main`. Update the [schema documentation](docs/database-schema.md) and test both a fresh install and an upgrade from the last deployed schema with representative data.

For migrations or concurrent leaderboard writes, set `KZ_TEST_POSTGRES_URL` (a JDBC URL), `KZ_TEST_POSTGRES_USER`, and `KZ_TEST_POSTGRES_PASSWORD` for a **disposable PostgreSQL database**. Run `./gradlew postgresTest` separately. See the [CI workflow](.github/workflows/ci.yml) for an example.

## Open a pull request

- Keep each pull request focused on one change. Tests are required for merge. Prefer integration tests and, for a bug fix, reproduce the bug in the test first.
- Update affected documentation and check any examples or links you changed.
- Run `./gradlew test` before submitting and fix any failures. Run `./gradlew build` to check the full build.
- Push your branch to your fork and open a pull request against `kreedzcom/kz-global-api` on `main`. Explain what changed and why, link related issues, and describe how you tested it. Flag changes to authentication, tokens, or server access for reviewers.

## License

By contributing, you agree that your contributions will be licensed under [AGPL-3.0](LICENSE).
