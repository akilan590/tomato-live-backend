# Tomato Live

Java 21 and Spring Boot 3.5.16 backend for order dispatch and live tracking. This first milestone exposes only a liveness check.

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
java -jar target/tomato-live-0.0.1-SNAPSHOT.jar
```

Spring Security uses its default user named `user` and prints a temporary development password at startup. In a second terminal, run the following command and enter that password when prompted.

```powershell
curl.exe -u user http://localhost:8080/api/health
```

Expect HTTP 200 and `{"status":"UP"}`. This checks HTTP responsiveness only. It does not probe PostgreSQL on each request. Stop the server with Ctrl+C.

## Files and packages

- `pom.xml` sets Java 21. The Spring Boot parent manages compatible dependency versions. The Boot Maven plugin packages an executable JAR.
- `mvnw.cmd` (Windows), `mvnw` (Unix) and `.mvn/wrapper/maven-wrapper.properties` run Maven 3.9.12 without a global installation.
- `src/main/resources/application.properties` reads database settings from the environment, disables automatic schema changes and keeps JPA sessions out of response rendering.
- `TomatoLiveApplication.java` starts Spring Boot and scans the packages under `com.tomato.live`.
- `controller/HealthController.java` serves the health response. `HealthControllerTest.java` uses standalone MockMvc to test the route and JSON in isolation.
- Empty packages reserve space for configuration (`config`), use cases (`service`), database access (`repository`), persistent models (`entity`), API payloads (`dto`), error handling (`exception`) and access controls (`security`). Empty `.gitkeep` files let Git retain these directories.
- `.gitignore` excludes build output, IDE settings, local environment files and common secret files.

## Dependencies

| Dependency | Purpose |
| --- | --- |
| Spring Web | Spring MVC routes, JSON serialization and embedded Tomcat |
| Spring Data JPA | Hibernate persistence and repository support |
| PostgreSQL JDBC driver | Runtime connection between Java and PostgreSQL |
| Spring Security | Default request protection until custom authentication is added |
| Spring Boot Test | JUnit and MockMvc for automated tests, excluded from the runtime JAR |
