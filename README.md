# Tomato Live

Java 21 and Spring Boot 3.5.16 backend for order dispatch and live tracking. The current API supports customer registration, login, rider management, latest rider locations, an authenticated liveness check, order creation, signed payment webhooks and order status updates.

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
$env:PAYMENT_WEBHOOK_SECRET = Read-Host 'Mock provider webhook secret' -MaskInput
java -jar target/tomato-live-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev
```

The example generates a fresh development signing key. For a persistent environment, supply the same secret to every instance through a secret manager. Rotating it invalidates existing tokens. Never commit it. Use HTTPS outside local development.

## Authentication walkthrough

1. Send JSON to `POST /api/auth/register` with `name`, `email` and `password`. Omit `role`. Names allow 120 characters, emails 254, and passwords require at least 12 characters with a maximum of 72 UTF-8 bytes. The service lowercases the email and stores a salted BCrypt hash at cost 12. The database unique constraint also protects concurrent inserts. Success returns 201 with the public user fields. Invalid fields return 400 and duplicate emails return 409.
2. Send `email` and `password` to `POST /api/auth/login`. BCrypt checks the submitted password against the stored hash. A failed login returns 401. Success returns a JSON object containing `token` and `user` with id, name, email and role. Only registration is restricted to customers.
3. Send `Authorization: Bearer <token>` with `GET /api/health`. Expect 200 and `{"status":"UP"}`. This is an HTTP liveness check. It does not query the database.
4. Spring's bearer filter passes the JWT to the authentication provider. Nimbus verifies its HS256 signature, issuer and timestamps. The service requires an unexpired token, a UUID subject and a recognized role. The converter turns the signed role into a Spring authority such as `ROLE_RIDER`. Controllers can read the ID via `@AuthenticationPrincipal Jwt jwt` and `jwt.getSubject()`. The role is available via `jwt.getClaimAsString("role")`.
5. The filter runs before username/password authentication. The API uses explicit bearer headers without session cookies or form login, so CSRF protection is disabled. Missing or invalid credentials return 401. An authenticated user with the wrong role gets 403. Both use JSON with `status` and `message`.

The reserved prefixes are `/api/customers/**`, `/api/restaurants/**`, `/api/riders/**` and `/api/admin/**`. Each requires its matching role except for the admin permissions documented below. Other requests require authentication by default. The token lifetime is one hour (`PT1H`). Rider management checks the current account role as well as the signed role.

### Postman

Import [the collection](postman/TomatoLive.postman_collection.json) and run the entire collection in order against a disposable development database. Override `baseUrl` if the app runs elsewhere. Each run creates one random customer and keeps credentials and the token in run-local variables. It checks registration, login, authenticated health and denial of an admin path. The denied request is stopped by security before routing. No admin controller is needed. Stop the local server with Ctrl+C.

## Manage riders

Use a bearer token for each request. Admin access requires an existing ADMIN account. Public registration remains customer-only.

| Method and path | Role | Result |
| --- | --- | --- |
| `POST /api/riders` | ADMIN | 201 with the new account and rider profile |
| `GET /api/riders/me` | RIDER | 200 with the signed-in rider's profile |
| `GET /api/riders/{id}` | ADMIN | 200 with the requested rider's profile |
| `PATCH /api/riders/me/availability` | RIDER | 200 with the updated profile |

For registration, submit `name`, `email`, `password`, `vehicleType` and optionally a positive integer `capacity`. Password rules match customer registration. Vehicle types accept up to 40 characters, starting with a letter and allowing letters, digits, spaces, underscores and hyphens. The service creates the RIDER login and profile in a single transaction. The existing email must be unique across all roles. The shared primary key permits only one profile per account.

New profiles start active, unavailable and with capacity 2 unless the admin specifies a capacity. Riders sign in through `POST /api/auth/login`. Both self-service routes derive the account ID from the JWT. To change availability send exactly one boolean field.

```json
{"available":true}
```

The update locks the rider row while checking active status. Invalid fields return 400, missing authentication 401, wrong roles 403, missing profiles 404, and duplicate emails or attempts to enable inactive riders 409. The response includes a public user summary, vehicle type, availability, active status, capacity and timestamps.

The `available` flag records the rider's choice. Existing location and OFFLINE fields are unchanged. These APIs do not write location pings. For existing rows the new columns default to active, unavailable, vehicle type UNSPECIFIED and timestamps at schema upgrade. The dev profile creates missing columns. For managed schemas apply the equivalent changes before startup.

```sql
ALTER TABLE riders
    ADD COLUMN IF NOT EXISTS vehicle_type varchar(40) NOT NULL DEFAULT 'UNSPECIFIED',
    ADD COLUMN IF NOT EXISTS available boolean NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS active boolean NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT current_timestamp,
    ADD COLUMN IF NOT EXISTS updated_at timestamptz NOT NULL DEFAULT current_timestamp,
    ALTER COLUMN capacity SET DEFAULT 2,
    ADD CONSTRAINT riders_active_availability CHECK (active OR NOT available);
```

## Latest rider location

Use a bearer token for both routes. Send `POST /api/riders/me/location` as an active RIDER with a JSON body containing only the coordinates. Latitude must be between -90 and 90 and longitude between -180 and 180, inclusive.

```json
{"latitude":13.0827,"longitude":80.2707}
```

Use `GET /api/riders/{id}/location` with the rider UUID to read the latest ping. A rider can read only their own location. An ADMIN can read any rider's location. Both routes return 200 with the same response shape.

```json
{
  "riderId": "00000000-0000-0000-0000-000000000001",
  "latitude": 13.0827,
  "longitude": 80.2707,
  "updatedAt": "2026-12-24T18:00:00Z",
  "online": true
}
```

The service derives the rider ID from the JWT, locks the profile for the active check and writes the coordinates with the server's UTC timestamp in one transaction. PostgreSQL inserts the first ping and updates that row on each later ping, including when the coordinates stay the same. The rider profile and its legacy location columns are unchanged.

The response computes `online` from the last ping. At exactly 60 seconds it becomes false. The last coordinates stay readable. No timer writes to the database. Availability remains the rider's separate preference. A profile with no ping returns 404. Invalid input returns 400, missing authentication 401, forbidden access 403 and inactive rider updates 409.

The dev profile creates the table automatically. For externally managed schemas apply the following SQL before startup.

```sql
CREATE TABLE IF NOT EXISTS rider_locations (
    rider_id uuid PRIMARY KEY REFERENCES riders(id),
    latitude double precision NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude double precision NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    updated_at timestamptz NOT NULL
);
```

## Rider capacity and eligibility

`RiderService.isEligibleForDispatch(riderId)` returns true only when the rider exists, is active, has opted in through `PATCH /api/riders/me/availability`, has a location ping less than 60 seconds old and has room for another order. Missing locations and pings exactly 60 seconds old are offline.

PostgreSQL counts orders for that rider excluding DELIVERED and CANCELLED. With capacity 2, one READY order and one DELIVERED order leave one slot. A second active order fills the last slot. Going offline or reaching capacity leaves the rider's availability preference unchanged.

This read-only check does not reserve a slot. Acceptance locks the rider row and checks eligibility again in the same transaction as assignment.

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

## Verify a payment

Set `PAYMENT_WEBHOOK_SECRET` on the server and in the provider's local test environment. Use the challenge-provided test value for evaluation only. Keep it separate from the JWT signing key. The input prompt above uses PowerShell 7. Do not commit or export a Postman environment containing secrets.

The provider sends `POST /api/payments/webhook` with a JSON body and `X-Signature: t=<unix_seconds>,v1=<hex_digest>`. This route uses the provider signature and requires no bearer token.

```json
{
  "id": "payment-event-123",
  "type": "payment.succeeded",
  "data": {
    "order_id": "00000000-0000-0000-0000-000000000001",
    "amount": 400.00
  }
}
```

1. Read up to 16 KiB of raw body bytes. Check that the timestamp is within five minutes of the server clock in either direction.
2. Compute HMAC-SHA256 over the timestamp text, a period and the original bytes using the UTF-8 secret. Compare the decoded signature with `MessageDigest.isEqual`. Whitespace changes require a new signature.
3. Parse the signed JSON and validate its fields. Lock the order row in a PostgreSQL transaction and compare the amount with the stored order total using BigDecimal.
4. A matching event ID, order and amount returns success even if the order has advanced. For a new event, only PLACED orders are eligible. The event ID is the payment primary key. A unique order foreign key enforces one payment per order. PostgreSQL rejects competing inserts through these constraints.
5. A payment row records success. The order remains PLACED until an authorized actor explicitly requests ACCEPTED. Cancellation remains possible under the existing rules. Refunds are outside this mock workflow.

| HTTP | Result |
| --- | --- |
| 200 | `{"status":"processed"}` for initial success or an authenticated matching retry |
| 400 | Malformed event, unsupported type or amount mismatch |
| 401 | Missing, malformed, invalid or expired signature |
| 404 | Order does not exist |
| 409 | Ineligible order, different payment for a paid order or event ID reused for another order |
| 413 | Body larger than 16 KiB |

Retries must have a fresh signature if the original timestamp has expired. Keep the event ID unchanged.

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
2. The service checks permission for the action and requires a verified payment before restaurant or admin acceptance. The order checks the current state, cancellation window and assignment requirement. Pickup and delivery require an assigned rider even for admins.
3. Hibernate flushes the change inside the transaction. The `@Version` field makes each update conditional on the version read. If two requests read the same version, only one can update it. The losing request gets 409. A request arriving after commit is checked against the new state.
4. Success returns 200 with the full order, including the updated timestamp. Hibernate sets order timestamps using the application clock so a stale write can be identified by its affected row count. Errors use the existing `status` and `message` JSON fields. Invalid UUIDs, missing or unknown statuses and numeric enum values return 400. Authentication failures return 401, role or ownership failures 403, and missing orders 404. Illegal transitions, repeated states, closed cancellation windows and concurrent write conflicts return 409.

The development profile adds the version column automatically. For an existing PostgreSQL schema managed outside Hibernate, apply the equivalent migration before starting the new build.

```sql
ALTER TABLE orders ADD COLUMN IF NOT EXISTS version bigint NOT NULL DEFAULT 0;
```

Run [the payment and status collection](postman/OrderStatus.postman_collection.json) with a local Postman environment containing `customerToken`, `restaurantToken` (raw JWTs without the Bearer prefix), the matching `restaurantId` and `PAYMENT_WEBHOOK_SECRET`. Override `baseUrl` if needed. Run the collection in order. It creates an order, checks unpaid acceptance and rejected events, signs a payment and retry, then accepts, prepares and cancels the order. The integration suite supplies a test-only rider assignment and checks pickup, delivery, admin actions and conflicting updates.

## Asynchronous dispatch

When the status API moves an order to READY, the same transaction inserts one PENDING row into `dispatch_jobs`. A unique order ID prevents duplicate jobs. A failed insert rolls back the status update. The HTTP request does no rider search.

Spring schedules a poll on startup and waits `DISPATCH_POLL_MS` (default 1000 ms) after each poll. The worker reads up to 20 due IDs, then processes each in its own transaction. PostgreSQL locks the job and order using `FOR UPDATE SKIP LOCKED`. Locked rows wait until a later poll. PROCESSING is local to the transaction, so a crash before commit rolls it back. An order that is no longer READY or already has a rider finishes the job without an offer.

PostgreSQL filters active, available riders with recent locations and orders them by Haversine distance from the restaurant, breaking ties by UUID. Set `DISPATCH_RADIUS_KM` to a positive radius in kilometres (default 5). The worker rechecks each candidate through `RiderService.isEligibleForDispatch` until one qualifies. It saves a PENDING offer expiring 30 seconds after creation and marks the job COMPLETED in one commit. The order stays READY with no assigned rider.

No eligible rider or a processing error triggers a five-second delay between attempts. The fifth unsuccessful attempt marks the job FAILED. A failed processing transaction rolls back before a new transaction records the retry. If the database is unreachable, the pending row remains available after recovery. Integration tests postpone automatic polling and call the worker directly against disposable PostgreSQL data.

### Rider offer decisions

Use the signed-in rider's bearer token. The server gets the rider UUID from the JWT and checks the current account role.

| Method and route | Result |
| --- | --- |
| `GET /api/riders/me/offers` | Returns an `offers` array of live pending offers with `offer_id`, `order_id` and `expires_at`, earliest expiry first |
| `POST /api/riders/me/offers/{offerId}/accept` | Returns 200 with `{"status":"ACCEPTED"}` and assigns the order. The order stays READY until pickup. |
| `POST /api/riders/me/offers/{offerId}/reject` | Returns 200 with `{"status":"REJECTED"}` and requeues an eligible order |

Neither POST requires a body. Missing credentials return 401, a wrong role or another rider's offer returns 403, an unknown offer returns 404 and a conflicting decision returns 409.

Acceptance locks the order first and then the rider. The service checks that the order is still READY and unassigned, then rechecks active status, availability, location freshness and the assigned nonterminal order count. PostgreSQL only changes a pending offer if its deadline is still ahead of the database clock. The offer decision, assignment and closure of competing offers commit together. Concurrent requests for the same rider wait for the rider lock before counting active assignments. All assignment paths must follow this locking protocol.

Each dispatch poll first checks up to 100 overdue offers. Expiry locks the order and conditionally changes a still-pending offer to EXPIRED. A rejected or expired offer reopens the existing job when the order still needs a rider and has no other pending offer. The worker excludes all riders already offered that order. Each new search gets up to five unsuccessful attempts with five seconds between attempts. A failed search leaves the order unassigned. Expired offers disappear from the API immediately, even if the poll has not run yet.

The dev profile creates the tables. For a separately managed PostgreSQL schema, apply these definitions before starting the worker.

```sql
CREATE TABLE dispatch_jobs (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL UNIQUE REFERENCES orders(id),
    status varchar(255) NOT NULL CHECK (status IN ('PENDING','PROCESSING','COMPLETED','FAILED')),
    attempts integer NOT NULL,
    next_attempt_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);
CREATE INDEX idx_dispatch_due ON dispatch_jobs(status, next_attempt_at);
CREATE TABLE rider_offers (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders(id),
    rider_id uuid NOT NULL REFERENCES riders(id),
    status varchar(255) NOT NULL CHECK (status IN ('PENDING','ACCEPTED','REJECTED','EXPIRED')),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX idx_offers_rider_status ON rider_offers(rider_id, status);
CREATE INDEX idx_offers_order ON rider_offers(order_id);
CREATE INDEX idx_offers_expiry ON rider_offers(status, expires_at);
```

## Track an order with Server-Sent Events

Open `GET /api/orders/{id}/track` with the JWT of the customer who placed the order,
the restaurant owner, the assigned rider or an admin. For example, in PowerShell

```powershell
curl.exe -N -H "Authorization: Bearer $token" -H "Accept: text/event-stream" "http://localhost:8080/api/orders/$orderId/track"
```

The first `tracking` event gives the current snapshot. Later events use the same format.

```text
event:tracking
data:{"orderId":"c533064b-22e9-4862-9d7f-2938fc009232","orderStatus":"READY","rider":{"id":"ddc49be0-64cf-4b82-a657-26b32a3baf52","latitude":13.1,"longitude":80.27},"etaMinutes":6,"etaDestination":"RESTAURANT","updatedAt":"2026-12-26T09:00:00Z"}

```

Before assignment, `rider` is null. Coordinates are the last reported position and may be stale.
`updatedAt` is the later of the order and visible location timestamps.
On delivery or cancellation the server sends the final order status with coordinates hidden
and closes the stream. Stop reconnecting after either final status.

While the assigned order is READY, `etaMinutes` estimates travel to the restaurant for pickup.
The Haversine formula estimates straight-line distance on a sphere of radius 6,371 km.
Divide kilometres by `TRACKING_SPEED_KMH` (default 25), multiply by 60 and round up.
This ignores roads, traffic and waiting time. Missing rider coordinates yield a null estimate.
After pickup both ETA fields are null because the order has no customer destination coordinates.

Committed changes to order status, assignment or rider location trigger a fresh snapshot
shared by viewers of that order. Rapid changes may combine into one current snapshot.
Heartbeat comments every 15 seconds require no database reads. Streams expire with the JWT.
Reconnect with a valid bearer token for a fresh snapshot. Event history is not replayed.
Subscriptions and notifications are local to one application instance.

## Ask about an order

Send a customer bearer token and JSON to `POST /api/support/ask`.

```json
{"question":"Why is my order late?"}
```

Only a nonblank text question of up to 500 characters is accepted. The JWT selects the
account. The newest active order takes priority, followed by the newest order by creation
time if all orders have ended. An empty account gets a message and null order fields.

Run Ollama locally with `ollama serve` and an installed `qwen3.5:4b` model, or set
`OLLAMA_MODEL` to another installed model. The default `OLLAMA_BASE_URL` is
`http://127.0.0.1:11434`. Use a trusted endpoint because the question is sent verbatim.
The model receives no database records. It can select only STATUS or DELAY.
Java builds the reply from a read-only PostgreSQL snapshot. An empty model setting,
invalid reply, timeout or service failure uses keyword routing. The default
`OLLAMA_TIMEOUT` is `PT15S`.

The internal classifier uses configurable ISO-8601 durations.

| Setting | Default | Signal |
|---|---|---|
| SUPPORT_PREPARATION | PT30M | Time since acceptance while still ACCEPTED |
| SUPPORT_ASSIGNMENT | PT5M | Time READY without a rider and with a dispatch job. Failed jobs flag immediately |
| SUPPORT_LOCATION_AGE | PT60S | Age of the last rider position. Stale positions suppress ETA |
| SUPPORT_DELIVERY | PT45M | Time since pickup with a recent rider position |

Stage timing uses the order update timestamp because the current lifecycle updates it on
status change and assignment. These windows flag elapsed time, not a proven root cause.
The only available estimate is travel to pickup. Customer destination coordinates and
historical delivery estimates are unavailable. Completed orders hide location data.

## Development database

Use a dedicated development database. The `dev` profile in `application-dev.properties` enables Hibernate's `ddl-auto=update` to create missing tables and update the schema. The database itself must already exist and the database user needs schema creation privileges. Without this profile, automatic schema changes stay disabled. Use versioned migrations before deploying schema changes to production.

To run all integration tests, point the three database variables above to a disposable PostgreSQL database and set `JWT_SECRET` and `PAYMENT_WEBHOOK_SECRET` as shown above. Order tests commit fixtures for concurrent requests and remove them afterward. Schema changes persist. Without the flag, Maven runs only the standalone tests.

```powershell
$env:RUN_DB_TESTS = 'true'
.\mvnw.cmd clean verify
Remove-Item Env:RUN_DB_TESTS
```

### Entities and repositories

User, restaurant, rider and order repositories extend `JpaRepository<Entity, UUID>`. The payment repository uses the provider event ID as its string key and exposes only two existence checks and a conflict-safe insert.

| Entity and table | Repository | Purpose |
| --- | --- | --- |
| User · users | UserRepository | Stores accounts with a unique normalized email, password hash, creation time and role. The caller must supply an already hashed password. |
| Restaurant · restaurants | RestaurantRepository | Stores the business name, fixed coordinates and creation time for one restaurant account. |
| Rider · riders | RiderRepository | Stores the vehicle, active status, availability preference, capacity and timestamps. The name and email come from the account. |
| RiderLocation · rider_locations | RiderLocationRepository | One latest ping per rider. The rider UUID is both primary key and foreign key. |
| Order · orders | OrderRepository | Stores a customer's order at a restaurant. It starts in PLACED with no rider. The total uses BigDecimal and PostgreSQL numeric(12,2). |
| OrderItem · order_items | Saved through Order | Stores each line's name, quantity, price and subtotal. A unique line number per order preserves item order for retries. |
| Payment · payments | PaymentRepository | Stores only verified successful events, their order, amount and creation time. Failed attempts create no rows. |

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
