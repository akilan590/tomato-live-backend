# Tomato Live

Java 21 and Spring Boot 3.5.16 backend for order dispatch and live tracking. The core persistence model is in place. The only application endpoint is a liveness check.

## Build and run

Run these commands from the project root in PowerShell. The build needs a JDK 21 and downloads Maven and dependencies on first use. The controller test runs without a database.

```powershell
.\mvnw.cmd clean verify
```

To run the application, use an existing PostgreSQL database and a user with access to it. Enter the JDBC URL (for example, `jdbc:postgresql://localhost:5432/tomato_live`) and credentials in the same shell.

```powershell
$env:DB_URL = Read-Host 'PostgreSQL JDBC URL'
$env:DB_USERNAME = Read-Host 'Database username'
$env:DB_PASSWORD = (Get-Credential -UserName $env:DB_USERNAME -Message 'PostgreSQL password').GetNetworkCredential().Password
java -jar target/tomato-live-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev
```

Spring Security uses its default user named `user` and prints a temporary development password at startup. In a second terminal, run the following command and enter that password when prompted.

```powershell
curl.exe -u user http://localhost:8080/api/health
```

Expect HTTP 200 and `{"status":"UP"}`. This checks HTTP responsiveness only. It does not probe PostgreSQL on each request. Stop the server with Ctrl+C.

## Development database

Use a dedicated development database. The `dev` profile in `application-dev.properties` enables Hibernate's `ddl-auto=update` to create missing tables and update the schema. The database itself must already exist and the database user needs schema creation privileges. Without this profile, automatic schema changes stay disabled. Use versioned migrations before deploying schema changes to production.

To run the repository tests, set the three database variables above to point to a disposable PostgreSQL database. Tests roll back their rows, but schema changes persist. Without the flag, Maven skips these tests.

```powershell
$env:RUN_DB_TESTS = 'true'
.\mvnw.cmd clean verify
Remove-Item Env:RUN_DB_TESTS
```

### Entities and repositories

Each repository extends `JpaRepository<Entity, UUID>`. Spring Data provides save, find, delete and pagination operations without implementation classes.

| Entity and table | Repository | Purpose |
| --- | --- | --- |
| User · users | UserRepository | Stores accounts with a unique normalized email, password hash, creation time and role. The caller must supply an already hashed password. |
| Restaurant · restaurants | RestaurantRepository | Stores the business name, fixed coordinates and creation time for one restaurant account. |
| Rider · riders | RiderRepository | Stores capacity, availability and the latest location for one rider account. The name comes from the account. Riders start offline with no location. |
| Order · orders | OrderRepository | Stores a customer's order at a restaurant. It starts in PLACED with no rider. The total uses BigDecimal and PostgreSQL numeric(12,2). |

Rider and restaurant profiles use their account UUID as both primary key and foreign key. An order requires a customer and a restaurant. Its optional rider must reference an existing rider profile when present. Each can appear on many orders. References point in one direction, so accounts and profiles do not load collections of orders. Constructors check account roles. Foreign keys enforce existence, while direct SQL can bypass the Java role checks.

### Mapping annotations

- `@Entity` marks a persistent class. `@Table` names the table. `@Index` helps look up customer history, restaurant and rider orders by status, and riders by availability and last update.
- `@Id` marks the primary key. `@GeneratedValue` creates UUIDs for users and orders. `@MapsId` reuses the linked user's ID for each profile.
- `@OneToOne` links a profile to one account. `@ManyToOne` lets many orders reference the same record. `@JoinColumn` names the foreign key. Lazy loading defers fetching related objects until needed, so read them inside a transaction.
- `@Column` sets rules such as required values, length, uniqueness and decimal precision. `@Check` adds database rules for coordinate ranges, complete location data, positive capacity, nonnegative totals and nonblank text.
- `@Enumerated(EnumType.STRING)` stores the names defined in UserRole, RiderAvailability and OrderStatus, so reordering enum values keeps stored data meaningful.
- `@CreationTimestamp` records insertion time. `@UpdateTimestamp` records insertion and subsequent Hibernate updates. Java Instant represents a point in time independent of the local time zone.

## Files and packages

- `pom.xml` sets Java 21. The Spring Boot parent manages compatible dependency versions. The Boot Maven plugin packages an executable JAR.
- `mvnw.cmd` (Windows), `mvnw` (Unix) and `.mvn/wrapper/maven-wrapper.properties` run Maven 3.9.12 without a global installation.
- `src/main/resources/application.properties` reads database settings from the environment, disables automatic schema changes and keeps JPA sessions out of response rendering.
- `TomatoLiveApplication.java` starts Spring Boot and scans the packages under `com.tomato.live`.
- `controller/HealthController.java` serves the health response. `HealthControllerTest.java` uses standalone MockMvc to test the route and JSON in isolation.
- `entity` contains persistent models and enums. `repository` contains database interfaces. Empty packages reserve space for configuration (`config`), use cases (`service`), API payloads (`dto`), error handling (`exception`) and access controls (`security`).
- `.gitignore` excludes build output, IDE settings, local environment files and common secret files.

## Dependencies

| Dependency | Purpose |
| --- | --- |
| Spring Web | Spring MVC routes, JSON serialization and embedded Tomcat |
| Spring Data JPA | Hibernate persistence and repository support |
| PostgreSQL JDBC driver | Runtime connection between Java and PostgreSQL |
| Spring Security | Default request protection until custom authentication is added |
| Spring Boot Test | JUnit and MockMvc for automated tests, excluded from the runtime JAR |
