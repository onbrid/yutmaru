# Yutmaru server (local game and tournament API)

Java 17 / Spring Boot 4.2.0 / Maven. The default `local` profile has persistence disabled and requires no database configuration. All games are lost on server restart; this API is intended for local play and frontend integration. The `db` profile uses MyBatis Spring Boot Starter 4.0.0, MariaDB Connector/J 4.0.0, and Flyway 12.11.0's `flyway-mysql` module.

## Database configuration boundary

The default `local` profile disables JDBC, MyBatis, and Flyway auto-configuration, so the server starts without RDS settings and does not use a database. The explicit `db` profile maps `YUTMARU_DB_URL`, `YUTMARU_DB_USERNAME`, and `YUTMARU_DB_PASSWORD` to Spring Boot's standard `spring.datasource.*` properties. Flyway is disabled during ordinary `db`-profile startup. Its Hikari connection pool is capped at 5 connections. Starting with `db` requires a reachable database but does not apply schema migrations. Neither Spring nor the application automatically loads `.env`; the project PowerShell scripts load the repository-root `.env` for their child processes. The root `.env.example` is a template, not a runtime configuration file. The root `.env` is gitignored. Do not commit or write real credentials to other repository files.

Copy the template to the repository root as `.env` and replace the three `YUTMARU_DB_*` placeholders with the shared RDS values. To start the database-backed application, run `run-db.ps1` from the repository root:

```powershell
Copy-Item .env.example .env
# Edit .env locally and supply YUTMARU_DB_URL, YUTMARU_DB_USERNAME, YUTMARU_DB_PASSWORD.
.\server\run-db.ps1
```

To check RDS connectivity and the MariaDB JDBC session without starting the application or running Flyway, run this read-only diagnostic from the repository root:

```powershell
.\server\check-rds-session.ps1
```

The `db` profile and read-only diagnostic explicitly set MariaDB Connector/J `sslMode=disable`, matching the effective connection behavior used by `onams_saas`. This means the database connection is not encrypted by TLS, and no RDS CA bundle or endpoint hostname certificate validation is used. The default `local` profile remains database-free and is unaffected.

## Local OAuth callback verification

The `oauth` profile adds Kakao OAuth2 and Google OIDC while `local` keeps account and session storage in memory, so this flow does not need RDS. Put the four provider values in the repository-root `.env`, register `OAUTH_CALLBACK_BASE_URL` as the callback base with the provider apps, then start the server from the repository root:

```powershell
.\server\run-oauth-local.ps1
```

The script loads only the OAuth values from `.env` into the Maven child process and restores the current PowerShell environment afterward. It does not display secret values. `YUTAMARU_AUTH_FRONTEND_BASE_URL` selects the fixed frontend callback origin (default `http://localhost:4200`); it is not taken from a callback request. After a successful or failed provider callback, the frontend receives `/auth/callback?status=success|failed`; after success it should call `GET /api/auth/csrf` to obtain a fresh CSRF cookie. Without provider app keys, use the loopback Mock integration tests:

```powershell
cd .\server
mvn '-Dtest=OAuthCallbackIntegrationTest,OAuthAuthorizationInitiationTest,AuthHttpSecurityTest' test
```

The Mock tests require no `.env`, RDS, or outbound provider access. They do not verify real provider app registration or production HTTPS behavior.

The legacy `-ServerSslCert` argument is still accepted so existing commands do not fail, but its file is not read or validated because TLS is disabled. The diagnostic reports this when the argument is supplied.

It reports the database version, session/global/system time zones, the offset between `NOW(6)` and `UTC_TIMESTAMP(6)`, whether a schema is selected, the selected schema's `VISIBLE_TABLE_OBJECT_COUNT`, session/global SQL mode, `check_constraint_checks`, a `JSON_VALID` probe, and InnoDB support. The object count reads `information_schema.tables` without filtering table types, so it includes all table-like types visible to the account (regular tables, views, sequences, and system-versioned tables). A count of zero means only that the account can see zero objects; MariaDB metadata can hide objects when the account lacks privileges. Treat zero as evidence that the C05 target schema is empty only when the account has sufficient privileges to view all objects, or a DBA has independently confirmed the schema is empty. The diagnostic does not apply migrations. It uses the repository's MariaDB Connector/J version and does not verify application startup or Flyway migration behavior.

`run-db.ps1` reads only those three variables, preserves each value after its first `=` (including quotes and spaces), sets them for the Maven process, and restores the invoking PowerShell process's previous values when Maven exits. It does not print values or prompt for credentials. Starting the app with `run-db.ps1` may read and write application data but does not apply Flyway migrations. Schema changes are applied only by `migrate-shared-rds.ps1 -ConfirmSharedProduction`, whose Flyway target is version 1. Before using the shared RDS migration runner, confirm the endpoint port, schema name, and that the RDS security group permits access from the development machine or its network. Do not paste credentials into chat, logs, shell command text, or commits; provide connection details to the project owner through the agreed secure channel. Do not enable PowerShell transcription or command logging while handling the `.env` file.

The C04 read-only JDBC diagnostic reported MariaDB `10.11.16-MariaDB-log`, UTC for the session/global/system time zones, a zero session UTC offset, and a selected schema. Before C05 the account saw zero objects; C05 has since created the Flyway history and application tables. This verifies the MariaDB Connector/J session; it does not establish full object visibility unless the account has sufficient metadata privileges. C07 has since added a MariaDB `GameRepository` to the `db` profile. The first persisted local game creates a reserved, unlinked system-owner row if one does not exist, then stores room, match, participant, and piece data transactionally. Running game creation with the `db` profile writes application data to the configured schema; C07 was verified locally only, not by writing test rows to the shared RDS. `check-rds-session.ps1` performs only a read-only JDBC query. `run-db.ps1` starts the application without applying migrations. For C05, use the dedicated shared-schema migration command below, not `run-db.ps1`.

## Apply and verify the C05 migration

The approved V1 DDL is mirrored into Flyway's `classpath:db/migration` location and checked against `docs/V1__yut_initial_schema.sql`. The migration test checks that a schema is selected and has zero visible table objects before applying V1. Flyway is explicitly targeted to version `1`, leaving later versions such as V2 pending. It then verifies the 19 InnoDB application tables, primary/foreign/check constraints and secondary indexes, and confirms that a second `migrate()` call executes no migration.

This project uses one MariaDB schema for both test and production. The user explicitly approved applying V1 to that shared schema without a backup. The change creates 19 application tables and Flyway history; MariaDB DDL may commit statement by statement, so a mid-migration failure can leave a partial schema. The runner aborts before Flyway if any table-like objects are visible. Zero visible objects still depends on the account having sufficient metadata visibility.

After confirming that repository-root `.env` targets the intended shared schema, run this command from `server/`:

```powershell
.\migrate-shared-rds.ps1 -ConfirmSharedProduction
```

The runner reads only `YUTMARU_DB_URL`, `YUTMARU_DB_USERNAME`, and `YUTMARU_DB_PASSWORD` from `.env`, supplies them only to its Maven child process, and does not print credentials or pass them as command-line arguments. Do not run concurrently with other schema changes. `run-db.ps1` does not apply C05 or any other migration; this explicit V1-only runner is the migration path.

Both paths use `sslMode=disable` to match the current SaaS connection setting, so database traffic is not TLS-encrypted.
The mappings are `YUTMARU_DB_URL` → `spring.datasource.url`, `YUTMARU_DB_USERNAME` → `spring.datasource.username`, and `YUTMARU_DB_PASSWORD` → `spring.datasource.password`. Before Spring creates a datasource, the `db` profile reports the names of any missing or blank variables. The shared schema connection details must be present in `.env` before starting the `db` profile.

The local-game system owner uses the reserved nickname Yutmaru local game owner and has no login_identity. Creation and persistence in the db profile insert rows into the configured MariaDB schema. The schema is shared with production; the C05 DDL approval does not authorize writing C07 test games. Do not start a database-backed game or run a persistence integration test against that schema until its data-write scope is explicitly approved.

## Run and verify

From `server/`:

```powershell
mvn test
mvn spring-boot:run
```

The test suite includes 16 explicit stick combinations, literal expected results for all 29 × 5 = 145 forward moves, a REST create/read/roll/candidate/select/move smoke flow, and a fixed-result two-team match that runs to `FINISHED`.

Historical baseline (2026-11-24, before the C02 profile tests): Java 17 / Spring Boot 4.2.0, **10 tests passed, 0 failed**. In that run, `mvn.cmd` could not start in the Codex Windows shell, so Maven 3.9.12 was run through its Java Classworlds launcher with a bounded heap and `-DforkCount=0`. Current C03 verification follows.

Current C03 verification (2026-11-26, Java 17 / Spring Boot 4.2.0): `mvn -Dtest=DatabaseProfileConfigTest test` — **3 passed, 0 failed**; `mvn test` — **30 passed, 0 failed, 0 skipped, BUILD SUCCESS**. `mvn dependency:tree '-Dincludes=org.mybatis.spring.boot:mybatis-spring-boot-starter,org.mariadb.jdbc:mariadb-java-client,org.flywaydb:flyway-core,org.flywaydb:flyway-mysql'` confirmed MyBatis 4.0.0, MariaDB Connector/J 4.0.0, and Flyway core/mysql 12.11.0. `mvn spring-boot:run '-Dspring-boot.run.arguments=--server.port=0'` started on an ephemeral port with the default `local` profile, then was stopped. No RDS credentials or DB connection were used.

## HTTP contract

Game base URL: `http://localhost:8080/api/games`

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/games` | Start a game immediately with exactly two teams |
| GET | `/api/games/{id}` | Read current game state |
| POST | `/api/games/{id}/throws` | Randomly throw four sticks; YUT/MO keep the same thrower and allow another throw |
| GET | `/api/games/{id}/moves?result=DO` | List valid piece/destination candidates for a pending result |
| POST | `/api/games/{id}/result` | Choose one pending result: `DO`, `GAE`, `GEOL`, `YUT`, `MO`, `BACK_DO` |
| POST | `/api/games/{id}/moves` | Confirm `{ "pieceId": "T1-P1", "destination": 1 }` |

Create body:

```json
{
  "teams": [
    {"name": "청팀", "participants": ["민수", "지수"]},
    {"name": "홍팀", "participants": ["홍길동"]}
  ],
  "piecesPerTeam": 4,
  "backDoEnabled": true,
  "noPiecesPolicy": "PLACE_FIRST",
  "startBackDoPolicy": "LAST_BEFORE_START"
}
```

Forward move candidates include `pieceId`, `from` (`-1` means waiting), `destination` (`0` is the board start square; `finishes` distinguishes a completed piece). A move captures all opposing pieces on the landing square; a capture grants another throw and preserves unspent results. YUT/MO also grant another throw. Once the thrower stops and all stored results are used, the next team and that team's next participant become active. The last team still unfinished after the first team completes is assigned the final rank and the game ends.

Back-do candidates use each piece's recorded path. At route junctions such as 22 and the start square, the API can return multiple legal reverse destinations; the caller selects one of those candidates. When no team piece is on the board, the configured `noPiecesPolicy` determines whether to spend the result or place a piece.

## Tournament HTTP contract

Base URL: `http://localhost:8080/api/tournaments`. The Angular tournament application and manager use capability-based access; management mutations also enforce the server's CSRF contract. Do not put capabilities in URLs or logs. The route surface is defined by `TournamentController`.

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/tournaments` | Create a tournament and manager capability |
| GET | `/api/tournaments/{id}/public` | Read public recruitment/progress state |
| GET | `/api/tournaments/{id}/bracket` | Read participant-facing bracket state |
| GET | `/api/tournaments/{id}/manager/bracket` | Read manager bracket state |
| POST | `/api/tournaments/{id}/registrations` | Apply to join the tournament |
| GET | `/api/tournaments/{id}/registrations/me` | Read the current participant's application |
| GET | `/api/tournaments/{id}/registrations` | List applications for the manager |
| POST | `/api/tournaments/{id}/registrations/{registrationId}/approve` | Approve an application |
| POST | `/api/tournaments/{id}/registrations/{registrationId}/reject` | Reject an application |
| POST | `/api/tournaments/{id}/registrations/{registrationId}/remove` | Remove an approved participant before bracket lock |
| POST | `/api/tournaments/{id}/registrations/withdraw` | Withdraw own application |
| POST | `/api/tournaments/{id}/registrations/reapply` | Reapply with a new participant capability |
| POST | `/api/tournaments/{id}/close-registration` / `reopen-registration` | Close or reopen recruitment |
| POST | `/api/tournaments/{id}/rounds/1/start` | Start the three-win challenge league |
| GET | `/api/tournaments/{id}/rounds/1/waiting-pool` | Read available participants and challenge state |
| POST | `/api/tournaments/{id}/rounds/1/challenges` | Request a 1:1 match |
| POST | `/api/tournaments/{id}/rounds/1/challenges/{challengeId}/accept` | Accept the opponent's request |
| POST | `/api/tournaments/{id}/rounds/1/close` / `finalize` | Stop new challenges, drain active matches, finalize qualification |
| POST | `/api/tournaments/{id}/rounds/2/bracket` | Create the first knockout bracket |
| POST | `/api/tournaments/{id}/rounds/{roundNo}/next-bracket` | Create a later-round bracket, including byes |
| POST | `/api/tournaments/{id}/rounds/{roundNo}/semifinal-follow-ups` | Create the 1st/2nd and 3rd/4th place matches |
| POST | `/api/tournaments/{id}/rounds/{roundNo}/matches/{matchId}/game` | Create or recover the match's 1:1 game |
| POST | `/api/tournaments/{id}/rounds/{roundNo}/matches/{matchId}/join` | Join the assigned game |
| POST | `/api/tournaments/{id}/rounds/{roundNo}/matches/{matchId}/result` | Record the completed match result |
| GET | `/api/tournaments/{id}/rounds/1/standings` | Read first-round wins and qualification state |

The implementation details and state transitions live in `TournamentService`; persistence schema changes are Flyway V3–V11. This local profile still uses in-memory repositories, so tournament state is not durable across server restarts. The migration files describe the database-backed schema path; they are not evidence that those migrations have been applied to a shared or production database.

The game endpoints do not require login and game/tournament state in the default `local` profile is mutable process memory. Tournament operations use capability credentials and CSRF checks as described above. Do not treat the local profile as durable storage or a production access-control boundary.
