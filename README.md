# NextTurn Backend (Booking and Online Queue System)

Backend REST API & Real-time Server-Sent Events (SSE) service for **NextTurn**, a multi-tenant platform engineered for online appointment scheduling, digital ticketing, and virtual queue orchestration.

---

## 🛠 Tech Stack

- **Framework**: Spring Boot 4.1.1
- **Language**: Java 25 (LTS)
- **Build Tool**: Maven 3.9+ (includes `mvnw` wrapper)
- **Database**: MySQL with Spring Data JPA & Hibernate
- **In-Memory Cache & Queue**: Valkey 8.0
- **Real-time Engine**: Server-Sent Events (SSE)
- **Validation**: Jakarta Bean Validation (`spring-boot-starter-validation`)
- **Productivity**: Lombok & Spring Boot DevTools
- **Testing**: JUnit 5, MockMvc, H2 in-memory test database

---

## 📂 Project Structure

```text
backend/
├── .mvn/                                # Maven wrapper configuration
├── src/
│   ├── main/
│   │   ├── java/com/nextturn/
│   │   │   ├── config/                  # @Configuration, @Bean definitions (CORS, security, etc.)
│   │   │   │   └── CorsConfig.java
│   │   │   ├── constant/                # Static final constants (API paths, error codes, etc.)
│   │   │   │   └── AppConstant.java
│   │   │   ├── controller/              # REST endpoints (@RestController)
│   │   │   │   └── HealthCheckController.java
│   │   │   ├── dto/                     # Request/Response DTOs
│   │   │   │   └── ApiResponse.java
│   │   │   ├── entity/                  # JPA entities mapped to DB tables
│   │   │   ├── enums/                   # Enum types used across the app
│   │   │   ├── event/                   # ApplicationEvent classes for pub/sub
│   │   │   ├── exception/               # Custom exceptions & @ControllerAdvice handlers
│   │   │   │   ├── AppException.java
│   │   │   │   └── GlobalExceptionHandler.java
│   │   │   ├── helper/                  # Specialized helper beans (URL builders, token helpers)
│   │   │   │   └── KeycloakAuthHelper.java
│   │   │   ├── infrastructure/          # Infrastructure adapters & cross-cutting concerns
│   │   │   │   ├── multitenancy/        # Tenant context filter, thread-local holder, routing data source
│   │   │   │   ├── security/            # Spring Security, Keycloak OIDC, RBAC & Principal
│   │   │   │   │   ├── annotation/      # Role meta-annotations (@RequireSuperAdmin, @CurrentUser, etc.)
│   │   │   │   │   ├── config/          # SecurityFilterChain, SessionManagement, WebMvcConfigurer
│   │   │   │   │   ├── keycloak/        # Keycloak JWT converters & KeycloakProperties
│   │   │   │   │   ├── principal/       # AuthenticatedUser record & CurrentUserArgumentResolver
│   │   │   │   │   └── service/         # SecurityContextHelper & SecurityService (@authz)
│   │   │   │   └── valkey/              # Valkey keys, templates, cache config
│   │   │   ├── mapper/                  # Entity <-> DTO conversion logic
│   │   │   ├── repository/              # Spring Data JPA interfaces
│   │   │   ├── scheduler/               # @Scheduled cron jobs & background tasks
│   │   │   ├── service/                 # Business logic orchestration
│   │   │   ├── util/                    # Stateless utility/helper functions
│   │   │   └── BackendApplication.java  # Main application entry point
│   │   └── resources/
│   │       ├── application.yml          # Application and MySQL configuration
│   │       └── db/migration/
│   │           ├── central/             # Flyway migrations for central master schema (nextturn_master)
│   │           └── tenant/              # Flyway migrations for dynamic tenant schemas (tenant_{code})
│   └── test/
│       ├── java/com/nextturn/
│       │   ├── controller/
│       │   │   └── HealthCheckControllerTest.java
│       │   └── BackendApplicationTests.java
│       └── resources/
│           └── application.yml          # H2 in-memory test profile
├── mvnw                                 # Maven wrapper script (Unix)
├── mvnw.cmd                             # Maven wrapper script (Windows)
├── agent-docs/                          # Architecture, API & agent guides
│   ├── api_documentation.md             # Complete REST API specification & schemas
│   ├── folder_structure.md
│   ├── code_conventions.md
│   └── testing.md
├── AGENTS.md                            # Agent instructions & progressive disclosure
├── pom.xml                              # Project Object Model dependencies
└── README.md
```

---

## 📖 API Documentation & Scalar UI

- **Scalar API Reference (Interactive Docs)**: [http://localhost:8080/docs](http://localhost:8080/docs) (or [http://localhost:8080/scalar](http://localhost:8080/scalar))
- **OpenAPI v3 JSON Spec**: [http://localhost:8080/v3/api-docs](http://localhost:8080/v3/api-docs)
- **Interactive Swagger UI**: [http://localhost:8080/swagger-ui/index.html](http://localhost:8080/swagger-ui/index.html)
- **Domain Error Codes Specification**: [doc/ErrorCode.md](./doc/ErrorCode.md)
- **Comprehensive API Document**: [agent-docs/api_documentation.md](./agent-docs/api_documentation.md)

---

## ⚙️ Configuration & Environment Variables

Create a `.env` file in the `backend/` directory by duplicating the template:
```bash
cp .env.example .env
```

Settings are automatically loaded from `.env` by `make run` or can be supplied as system environment variables.
`SPRING_DATASOURCE_PASSWORD` and `KEYCLOAK_CLIENT_SECRET` have no fallback defaults and must be configured before starting the backend.

| Variable | Description | Default |
| :--- | :--- | :--- |
| `SERVER_PORT` | HTTP port | `8080` |
| `SPRING_DATASOURCE_URL` | MySQL JDBC URL | `jdbc:mysql://localhost:3306/nextturn_master?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC` |
| `SPRING_DATASOURCE_USERNAME` | MySQL user | `nextturn` |
| `SPRING_DATASOURCE_PASSWORD` | MySQL password | *(required — no default)* |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | Hibernate schema mode (`none` in multi-tenant) | `none` |
| `SPRING_JPA_SHOW_SQL` | Log SQL queries | `true` |
| `VALKEY_HOST` | Valkey cache & queue host | `localhost` |
| `VALKEY_PORT` | Valkey client port | `6379` |
| `VALKEY_PASSWORD` | Valkey password | *(optional, from `.env`)* |
| `APP_TIMEZONE` | Application timezone | `Asia/Ho_Chi_Minh` |
| `KEYCLOAK_CLIENT_SECRET` | Keycloak confidential client secret | *(required — no default)* |
| `KEYCLOAK_ISSUER_URI` | Keycloak issuer URL | `http://localhost:8180/realms/nextturn` |
| `KEYCLOAK_JWK_SET_URI` | Keycloak JWKS certs URL | `http://localhost:8180/realms/nextturn/protocol/openid-connect/certs` |
| `CORS_ALLOWED_ORIGIN_PATTERNS` | Allowed CORS origins | `http://localhost:3000,http://localhost:5173,http://127.0.0.1:3000,http://127.0.0.1:5173` |
| `CORS_ALLOWED_HEADERS` | Allowed CORS headers | `Origin,Content-Type,Accept,Authorization,X-Requested-With,X-Tenant-Code,X-Tenant-Id,X-Widget-Key,Last-Event-ID` |
| `CORS_ALLOWED_METHODS` | Allowed HTTP methods | `GET,POST,PUT,PATCH,DELETE,OPTIONS` |
| `CORS_MAX_AGE_SECONDS` | Preflight cache duration in seconds | `3600` |
| `CORS_ALLOW_CREDENTIALS` | Allow credentials flag | `true` |

---

## 🚀 Getting Started

### 1. Prerequisites
- **Java**: JDK 25 installed (`java -version`)
- **MySQL & Valkey**: Started via `make up-mysql` and `make up-valkey` in `infrastructure/` (or running locally)

### 2. Run Locally
Using `make` (cross-platform for Windows & Linux):
```bash
make run
```
Or directly using the Maven wrapper:
- Windows PowerShell:
  ```powershell
  .\mvnw spring-boot:run
  ```
- Linux / macOS:
  ```bash
  ./mvnw spring-boot:run
  ```

### 3. Run Automated Tests
Using `make`:
```bash
make test
```
Or directly using the Maven wrapper:
- Windows PowerShell:
  ```powershell
  .\mvnw test
  ```
- Linux / macOS:
  ```bash
  ./mvnw test
  ```

### 4. Database-Only Migration (One-Shot CLI)
Apply pending Flyway migrations to `nextturn_master` and every tenant schema **without starting
Tomcat, security, JPA, or SSE**. This lets you run pure-DB / Expand / Contract migrations on a live
deployment without restarting the backend (and without dropping open SSE streams).

```bash
# Jar already built (mvnw -DskipTests package)
java -jar target/backend-0.0.1-SNAPSHOT.jar --nextturn.migration-only=true
```

Equivalent triggers: JVM property `-Dnextturn.migration-only=true`, or env `NEXTTURN_MIGRATION_ONLY=true`.

Options (CLI args override JVM props / env vars / `.env`):

| Option | Default | Purpose |
|---|---|---|
| `--spring.datasource.url` (or `SPRING_DATASOURCE_URL`) | from `.env` | Target MySQL URL; required |
| `--spring.datasource.username` / `SPRING_DATASOURCE_USERNAME` | `nextturn` | DB user |
| `--spring.datasource.password` / `SPRING_DATASOURCE_PASSWORD` | from `.env` | DB password |
| `--nextturn.migration.include-central` | `true` | Migrate `nextturn_master` |
| `--nextturn.migration.include-tenants` | `true` | Migrate all tenant schemas |
| `--nextturn.migration.tenants=shop-b,spa-a` | all | Restrict to specific tenant codes |
| `--nextturn.migration.central-locations` | `classpath:db/migration/central` | Central migrations |
| `--nextturn.migration.tenant-locations` | `classpath:db/migration/tenant` | Tenant migrations |
| `--nextturn.migration.baseline-on-migrate` | `true` | Flyway baseline |

Tenant discovery reads `central__tenants` (`status` ACTIVE/SUSPENDED, `is_deleted = 0`). The process
exits `0` on success, `1` on any failure. Use `--nextturn.migration.tenants=` to target a single
schema during a rolling Expand step.

> Startup auto-migration (`TenantSchemaMigrationRunner`) is controlled by
> `nextturn.multitenancy.migrate-tenants-on-startup` (default `true`). In production/staging prefer
> `false` and run this CLI as a separate CI/CD migration job before rolling out a new backend build.


---

## 📡 Initial Endpoints

- **Health Check**: `GET http://localhost:8080/api/v1/health`
- **Real-time Queue Stream (SSE)**: `GET http://localhost:8080/api/v1/sse/queue/{queueId}` (`text/event-stream`)
- **Real-time Ticket Tracking (SSE)**: `GET http://localhost:8080/api/v1/sse/ticket/{ticketId}` (`text/event-stream`)
