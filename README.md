# Tomato Live

Java 21 and Spring Boot 3.5.16 backend for order dispatch and live tracking. The current API supports customer registration, login, an authenticated liveness check, order creation and order status updates.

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
$key = New-Object byte[] 32
[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($key)
$env:JWT_SECRET = [Convert]::ToBase64String($key)
java -jar target/tomato-live-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev
```

The example generates a fresh development signing key. For a persistent environment, supply the same secret to every instance through a secret manager. Rotating it invalidates existing tokens. Never commit it. Use HTTPS outside local development.

## Authentication walkthrough

1. Send JSON to `POST /api/auth/register` with `name`, `email` and `password`. Omit `role`. Names allow 120 characters, emails 254, and passwords require at least 12 characters with a maximum of 72 UTF-8 bytes. The service lowercases the email and stores a salted BCrypt hash at cost 12. The database unique constraint also protects concurrent inserts. Success returns 201 with the public user fields. Invalid fields return 400 and duplicate emails return 409.
2. Send `email` and `password` to `POST /api/auth/login`. BCrypt checks the submitted password against the stored hash. A failed login returns 401. Success returns a JSON object containing `token` and `user` with id, name, email and role. Only registration is restricted to customers.
3. Send `Authorization: Bearer <token>` with `GET /api/health`. Expect 200 and `{"status":"UP"}`. This is an HTTP liveness check. It does not query the database.
4. Spring's bearer filter passes the JWT to the authentication provider. Nimbus verifies its HS256 signature, issuer and timestamps. The service requires an unexpired token, a UUID subject and a recognized role. The converter turns the signed role into a Spring authority such as `ROLE_RIDER`. Controllers can read the ID via `@AuthenticationPrincipal Jwt jwt` and `jwt.getSubject()`. The role is available via `jwt.getClaimAsString("role")`.
5. The filter runs before username/password authentication. The API uses explicit bearer headers without session cookies or form login, so CSRF protection is disabled. Missing or invalid credentials return 401. An authenticated user with the wrong role gets 403. Both use JSON with `status` and `message`.

The reserved prefixes are `/api/customers/**`, `/api/restaurants/**`, `/api/riders/**` and `/api/admin/**`. Each requires its matching role. Other requests require authentication by default. Future handlers must also check ownership of individual resources. The token lifetime is one hour (`PT1H`). Role changes take effect when a new token is issued. Older tokens remain valid until expiry unless the signing key changes.

### Postman

Import [the collection](postman/TomatoLive.postman_collection.json) and run the entire collection in order against a disposable development database. Override `baseUrl` if the app runs elsewhere. Each run creates one random customer and keeps credentials and the token in run-local variables. It checks registration, login, authenticated health and denial of an admin path. The denied request is stopped by security before routing. No admin controller is needed. Stop the local server with Ctrl+C.

## Create an order

Send `POST /api/orders` with `Content-Type: application/json`, `Authorization: Bearer <customer-token>` and `Idempotency-Key: <unique-key>`. Use a fresh UUID for each intended order and keep it for retries. Keys accept 1–128 visible ASCII characters excluding commas. Replace the restaurant ID below with an existing restaurant UUID.

```json
{
  "restaurantId": "00000000-0000-0000-0000-000000000001",
  "items": [
    {"name": "Veg Pizza", "quantity": 2, "price": 150.00},
    {"name": "Burger", "quantity": 1, "price": 100.00}
  ]
}
```

1. Spring Security requires the CUSTOMER role. The controller reads the customer UUID from the verified JWT. Request fields such as `customerId`, `total` and `status` are ignored.
2. Validation requires 1–100 items with nonblank names of at most 150 characters, positive integer quantities and positive unit prices with up to two decimal places.
3. Within one transaction, the service locks the customer row before checking for an existing order. Concurrent requests for that customer wait for the transaction to finish. Different customers can order independently. PostgreSQL also enforces uniqueness on `(customer_id, idempotency_key)`.
4. For a new key, the service checks the restaurant exists. Each line multiplies unit price by quantity using BigDecimal. The example yields 300.00 + 100.00 = 400.00. Prices come from the request because there is no menu catalog yet. A real checkout should use authoritative menu prices.
5. JPA saves the order and its items together through cascade persist. Any failed insert rolls back the transaction. The response includes the order ID, customer and restaurant IDs, null rider ID, ordered item details, PLACED status, total and timestamps.

| HTTP | Meaning |
| --- | --- |
| 201 | New order created |
| 200 | Same customer, key, restaurant and ordered items. Returns the existing order with the same IDs. |
| 400 | Missing or invalid key, invalid input or total above 9,999,999,999.99 |
| 401 / 403 | Missing or invalid credentials / wrong role |
| 404 | Unknown restaurant |
| 409 | Same customer and key with a different restaurant or different items |
| 500 | Unexpected failure, with internal details omitted from the response |

Run [the order collection](postman/Orders.postman_collection.json) against a disposable development database. Set `restaurantId` to a restaurant already in the database and override `baseUrl` if needed. Run the requests in sequence to register, log in, create an order, retry it and check a conflicting request. Each run leaves one customer and one order with two items.

## Update an order

Send `POST /api/orders/{id}/status` with a bearer token, JSON content type and a named status. For example, the owning restaurant accepts a placed order with this body.

```json
{"status":"ACCEPTED"}
```

The forward sequence is `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`. Each request advances one step or changes an eligible order to `CANCELLED`. Restaurant rejection uses `CANCELLED`. Both `DELIVERED` and `CANCELLED` are final.

| Actor | Allowed changes |
| --- | --- |
| Customer | Cancel their own PLACED order |
| Restaurant | Accept or mark ready for their own restaurant. Cancel from PLACED, ACCEPTED or READY |
| Rider | Mark an assigned order picked up or delivered. Cannot cancel |
| Admin | Advance any order one legal step or cancel any nonterminal order, including after pickup |

1. The controller obtains the actor ID and role from the validated JWT. The service checks the current account role and compares the ID to the order's customer, restaurant or assigned rider. Request body identity fields have no effect.
2. The service checks permission for the action. The order checks the current state, cancellation window and assignment requirement. Pickup and delivery require an assigned rider even for admins. This milestone does not create assignments or check payment.
3. Hibernate flushes the change inside the transaction. The `@Version` field makes each update conditional on the version read. If two requests read the same version, only one can update it. The losing request gets 409. A request arriving after commit is checked against the new state.
4. Success returns 200 with the full order, including the updated timestamp. Hibernate sets order timestamps using the application clock so a stale write can be identified by its affected row count. Errors use the existing `status` and `message` JSON fields. Invalid UUIDs, missing or unknown statuses and numeric enum values return 400. Authentication failures return 401, role or ownership failures 403, and missing orders 404. Illegal transitions, repeated states, closed cancellation windows and concurrent write conflicts return 409.

The development profile adds the version column automatically. For an existing PostgreSQL schema managed outside Hibernate, apply the equivalent migration before starting the new build.

```sql
ALTER TABLE orders ADD COLUMN IF NOT EXISTS version bigint NOT NULL DEFAULT 0;
```

Run [the status collection](postman/OrderStatus.postman_collection.json) with a local Postman environment containing `customerToken`, `restaurantToken` (raw JWTs without the Bearer prefix) and the matching `restaurantId`. Override `baseUrl` if needed. The collection creates a new order and ends by cancelling it. The integration suite supplies a test-only rider assignment and checks pickup, delivery, admin actions and conflicting updates.

## Development database

Use a dedicated development database. The `dev` profile in `application-dev.properties` enables Hibernate's `ddl-auto=update` to create missing tables and update the schema. The database itself must already exist and the database user needs schema creation privileges. Without this profile, automatic schema changes stay disabled. Use versioned migrations before deploying schema changes to production.

To run repository, authentication and order integration tests, point the three database variables above to a disposable PostgreSQL database and set JWT_SECRET as shown above. Order tests commit fixtures for concurrent requests and remove them afterward. Schema changes persist. Without the flag, Maven runs only the standalone tests.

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
| OrderItem · order_items | Saved through Order | Stores each line's name, quantity, price and subtotal. A unique line number per order preserves item order for retries. |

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
- `entity` contains persistent models and enums. `repository` contains database interfaces. The authentication code separates configuration (`config`), use cases (`service`), API payloads (`dto`), error handling (`exception`) and JWT handling (`security`).
- `.gitignore` excludes build output, IDE settings, local environment files and common secret files.

## Dependencies

| Dependency | Purpose |
| --- | --- |
| Spring Web | Spring MVC routes, JSON serialization and embedded Tomcat |
| Spring Data JPA | Hibernate persistence and repository support |
| PostgreSQL JDBC driver | Runtime connection between Java and PostgreSQL |
| Spring Security | BCrypt, stateless authentication and role checks |
| OAuth2 Resource Server | Bearer token filter and Nimbus JWT encoding and verification |
| Validation | Checks incoming request fields before running the service |
| Spring Boot Test | JUnit and MockMvc for automated tests, excluded from the runtime JAR |
