# Tomato Live

A Java 21 delivery API built with Spring Boot, Spring Security, JPA and PostgreSQL. Customers place orders, restaurants prepare paid orders, and riders accept expiring offers. Server-Sent Events (SSE) carry status and location snapshots. Support answers use the same tracking data.

One Spring application serves HTTP and runs the PostgreSQL-backed dispatch worker. See [architecture and transaction boundaries](ARCHITECTURE.md).

## Run locally

Install JDK 21 and PostgreSQL. Create a disposable database owned by the application user. From the project root in PowerShell 7, set the connection details and generate a local JWT key. Use an independent webhook secret.

```powershell
$env:DB_URL = 'jdbc:postgresql://localhost:5432/tomato_live'
$env:DB_USERNAME = Read-Host 'Database user'
$env:DB_PASSWORD = Read-Host 'Database password' -MaskInput
$env:JWT_SECRET = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
$env:PAYMENT_WEBHOOK_SECRET = Read-Host 'Webhook secret' -MaskInput
.\mvnw.cmd clean verify
java -jar target/tomato-live-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev
```

On Unix use `./mvnw`. The dev profile lets Hibernate initialize development tables. Store deployment secrets outside Git and keep the JWT key stable across restarts.

- [Swagger UI](http://localhost:8080/docs) and [OpenAPI JSON](http://localhost:8080/api/docs) are public. Paste the raw JWT into **Authorize**.
- `GET /health` checks process liveness without querying PostgreSQL. `GET /api/health` also requires authentication.
- `POST /api/auth/register` creates a customer with name, email and a password of at least 12 characters and at most 72 UTF-8 bytes. Login with email and password at `POST /api/auth/login`. Send `Authorization: Bearer <token>`. Tokens last one hour.

## Evaluation sandbox

Set `EVAL_ACTORS_ENABLED=true` before startup on an isolated evaluation database. The route is absent by default. When enabled, anyone reaching it can mint working test tokens and create persistent accounts. Restrict access at the deployment boundary where possible and disable it after evaluation. Never connect this mode to real customer data.

```http
POST /api/eval/actors
Content-Type: application/json

{"riders":5,"restaurants":2,"customers":3,"near":{"lat":13.0827,"lng":80.2707},"rider_capacity":2}
```

Each array contains an ID and token per actor. Riders also include capacity and start available with a location ping. Each count accepts 0–100, with at least one actor overall. Capacity accepts 1–100. Refresh rider locations within 60 seconds to stay eligible.

1. As a customer, send `POST /api/orders` with a unique `Idempotency-Key` and `{"restaurantId":"<uuid>","items":[{"name":"Pizza","quantity":2,"price":150}]}`. Replaying the same payload returns the existing order. Reusing the key for different items returns 409.
2. Sign the exact JSON bytes of `{"id":"<unique-event-id>","type":"payment.succeeded","data":{"order_id":"<uuid>","amount":300}}`. Send to `POST /api/payments/webhook` with `X-Signature: t=<unix-seconds>,v1=<hex>`. Compute HMAC-SHA256 with the webhook secret over the ASCII timestamp, a period and the unmodified request body. The allowed clock difference is 300 seconds.
3. As the restaurant, send `{"status":"ACCEPTED"}` then `{"status":"READY"}` to `POST /api/orders/{id}/status`.
4. As the rider, use `GET /api/riders/me/offers` and `POST /api/riders/me/offers/{offerId}/accept` or `/reject`. Send `{"latitude":13.0827,"longitude":80.2707}` to `POST /api/riders/me/location`. The rider's own UUID also works in place of `me`. Use the status endpoint for PICKED_UP and DELIVERED.
5. Read `GET /api/orders/{id}` or subscribe with `curl.exe -N -H "Authorization: Bearer $token" "$baseUrl/api/orders/$id/track"`. The first tracking event is a snapshot. See [ETA limitations](ARCHITECTURE.md#tracking-and-support).
6. As the customer, send `{"question":"Why is my order late?"}` or `{"question":"Where is my order?"}` to `POST /api/support/ask`.

## Two-order dispatch

For an existing installation, apply [db/add-batch-offers.sql](db/add-batch-offers.sql) once before deploying this version. New databases use [db/init.sql](db/init.sql) alone.

To exercise batching, create a rider with two free slots. Create and pay for two orders with nearby restaurants and destinations, then mark both READY before the same worker poll. For a local demo, set `DISPATCH_POLL_MS=10000` to give yourself more time. Keep the rider online. Dispatch will send singles if there is no suitable partner or rider when a job runs.

Use the rider JWT with `GET /api/riders/me/offers`. Each entry keeps `order_id` for older clients. Use `order_ids` for the full trip in pickup and delivery order.

```json
{
  "offers": [{
    "offer_id": "09f8cb5f-8b14-43fb-b5d5-d09dcde56d59",
    "order_id": "ab49b458-3ec1-4810-a46b-60244abb9a62",
    "order_ids": ["ab49b458-3ec1-4810-a46b-60244abb9a62", "68c57b09-8bc5-4496-a448-aa3a84f39ae1"],
    "expires_at": "2026-12-27T09:30:30Z"
  }]
}
```

Send one bodyless POST to `/api/riders/me/offers/{offerId}/accept` or `/api/riders/me/offers/{offerId}/reject` within 30 seconds. The decision applies to every listed order. A successful acceptance leaves both READY. Report pickup and delivery separately for each order. See [route selection](ARCHITECTURE.md#two-order-trips).

## Delivery estimates

For a delivery ETA, include an optional `destination` in the original `POST /api/orders` request.

```json
{
  "restaurantId": "0334601c-f550-469e-abd4-f1e78ee02c83",
  "items": [{"name":"Pizza","quantity":2,"price":150}],
  "destination": {"latitude":13.12,"longitude":80.27}
}
```

Use the actual restaurant UUID. Both coordinates are required when a destination is supplied. Latitude must be within ±90 and longitude within ±180. Changing or omitting an existing destination on a retry with the same key returns 409.

For an assigned READY order, `etaDestination` is `RESTAURANT`. After pickup it switches to `CUSTOMER` if coordinates are available. Missing target or rider coordinates yield null ETA fields. Rider pings refresh the estimate. Tracking and support never return the customer's coordinates.

For an existing database created with the earlier schema, run [the one-time upgrade](db/add-delivery-destination.sql) before deploying. Fresh installations using the current [initializer](db/init.sql) already have these columns.

## Tests

The default Maven run skips database suites. Point the environment variables above at a **disposable test database**. Stop other application instances using it. Some tests commit fixtures and clean them up afterward.

```powershell
$env:RUN_DB_TESTS = 'true'
.\mvnw.cmd clean verify
```

[Postman collections](postman/) cover auth, orders and signed payments. For the order flow set `baseUrl` and `restaurantId`. The status collection also needs raw `customerToken`, `restaurantToken` and `PAYMENT_WEBHOOK_SECRET` in a private environment.

### Local concurrency and restart check

With Docker running and Node.js 22 or later installed, run from the repository root

```sh
docker build -t tomato-live:final .
node scripts/verify-runtime.mjs
```

This optional test creates its own Docker network, PostgreSQL 16 database, secrets and evaluation accounts. It exposes the 512 MB application container on a random loopback port. It kills only its own test application after two READY transactions, then starts a replacement with the same database. It checks replayed and distinct orders, dispatch recovery, capacity and competing offers. A second offer for one order is seeded directly in the disposable database to exercise the race. Twenty SSE clients connect, five disconnect and the remaining clients verify the latest position and final states after a burst of 500 pings. Containers and the network are removed on exit.

The timings include local HTTP and database work. They describe a short burst on the test machine. They cannot establish sustained production throughput or hosted availability.

## Docker and Render with Neon

1. Create an empty PostgreSQL database. Run [db/init.sql](db/init.sql) **once** in the Neon SQL editor or via psql as the schema owner. The production profile validates the schema. Existing databases need reviewed migrations before schema changes.
2. Build with `docker build -t tomato-live .` or select Docker as the Render web service runtime. The image uses the prod profile. Use a single instance and set the health path to `/health`.
3. Set the five required variables from local setup in the host's secrets dashboard. For Neon use `jdbc:postgresql://<host>/<database>?sslmode=require`. For challenge evaluation supply the exact webhook secret from the brief, enable the evaluation flag and use only test data. The service reads `PORT` (default 8080).
4. Check the public health URL, Swagger authorization, actor creation and the full order flow. Monitor availability and database usage. Free services can sleep or exhaust quotas, pausing dispatch and disconnecting streams. A health probe cannot guarantee uptime.

| Optional setting | Default |
|---|---|
| DISPATCH_RADIUS_KM / DISPATCH_POLL_MS | 5 km / 1000 ms |
| BATCH_MAX_SIZE | 2. Set to 1 for single offers only |
| BATCH_PICKUP_KM / BATCH_DELIVERY_KM | 1 km between restaurants / 2 km between destinations |
| BATCH_DETOUR_KM | 0.5 km extra distance over separate deliveries |
| DISPATCH_IDLE_CHECK | PT30M in prod. PT0S keeps polling for multi-instance workers |
| TRACKING_SPEED_KMH | 25 |
| OLLAMA_BASE_URL / OLLAMA_MODEL / OLLAMA_TIMEOUT | http://127.0.0.1:11434 / qwen3.5:4b / PT15S |
| SUPPORT_PREPARATION / SUPPORT_ASSIGNMENT | PT30M / PT5M |
| SUPPORT_LOCATION_AGE / SUPPORT_DELIVERY | PT60S / PT45M |

Use a trusted Ollama server with a tool-capable model. The server receives the question through `POST /api/chat`. A hosted container cannot reach a laptop's localhost. Set an empty `OLLAMA_MODEL` to skip AI routing. Missing, invalid or timed-out calls use keyword routing and the same database lookups. Swagger is same-origin. No cross-origin browser access is enabled.
