import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One day at the depot, against the real application. Needs a JDK 21 or newer and Docker:
 *
 * <pre>java demo/Demo.java</pre>
 *
 * <p>Starts an empty PostgreSQL and the application on free ports with secrets made for this run,
 * walks through the API over HTTP, and removes both again. It is a single source file with no
 * dependencies, so the same command works in PowerShell and in Bash.
 */
public class Demo {

    /** In the future on purpose: tracking compares the plan with the clock, and a past day is only late. */
    private static final String SERVICE_DATE = "2030-01-07";

    private static final Path OUT = Path.of("target", "demo");
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private final HttpClient http = HttpClient.newHttpClient();
    private final int databasePort = freePort();
    private final int applicationPort = freePort();
    private final String signingSecret = secret();
    private final String adminPassword = secret();
    private final String driverPassword = secret();
    private Process application;

    public static void main(String[] args) throws Exception {
        if (Runtime.version().feature() < 21 || !Files.exists(Path.of("compose.yml"))) {
            System.err.println("Run this from the root of the repository, with a JDK 21 or newer.");
            System.exit(1);
        }
        final var demo = new Demo();
        // A hook, so that Ctrl+C cleans up as well.
        Runtime.getRuntime().addShutdownHook(new Thread(demo::stop));
        try {
            demo.start();
            demo.walkThrough();
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    private void walkThrough() throws Exception {
        final var admin = signIn("admin", adminPassword);

        say("\n1. Import a day of orders (Solomon RC101)");
        final var imported = send(request("/api/import/solomon?serviceDate=" + SERVICE_DATE, admin)
                .header("Content-Type", "text/plain")
                .POST(BodyPublishers.ofFile(Path.of("benchmarks", "solomon-100", "In", "RC101.txt"))));
        say("   %s orders and %s vehicles for %s",
                field(imported, "consignmentsCreated"), field(imported, "vehiclesCreated"), SERVICE_DATE);

        say("\n2. Plan the routes");
        final var problem = "{\"depotId\":1,\"serviceDate\":\"%s\",\"budgetSeconds\":5}".formatted(SERVICE_DATE);
        var run = post("/api/plan-runs", admin, problem);
        say("   202, run %s is %s", field(run, "id"), field(run, "status"));
        while (field(run, "status").equals("RUNNING")) {
            Thread.sleep(200);
            run = get("/api/plan-runs/" + field(run, "id"), admin);
        }
        final var planIds = field(run, "planIds").split(",");
        final var leftOver = field(run, "unassignedReferences");
        say("   %s in %s ms: %d routes, orders left over: %s",
                field(run, "status"), field(run, "elapsedMs"), planIds.length, leftOver.isEmpty() ? "none" : leftOver);
        final var picture = OUT.resolve("routes.svg");
        Files.writeString(picture, post("/api/plan-runs/svg", admin, problem));
        say("   picture: %s", picture);

        say("\n3. Publish the first route and give it to a driver");
        final var driver = field(
                post(
                        "/api/drivers",
                        admin,
                        "{\"depotId\":1,\"employeeNo\":\"D-001\",\"fullName\":\"Demo Driver\",\"licenceClass\":\"B\"}"),
                "id");
        post(
                "/api/users",
                admin,
                "{\"username\":\"driver\",\"password\":\"%s\",\"role\":\"DRIVER\",\"driverId\":%s}"
                        .formatted(driverPassword, driver));
        final var planPath = "/api/plans/" + planIds[0];
        post(planPath + "/publish", admin, "");
        final var plan = post(planPath + "/driver", admin, "{\"driverId\":%s}".formatted(driver));
        say("   plan %s: %s by %s, driver %s",
                planIds[0], field(plan, "status"), field(plan, "publishedBy"), field(plan, "driverId"));
        final var planned = objects(plan, "stops");
        for (var stop : planned) {
            say("   %s  arrive %s  leave %s",
                    field(stop, "reference"),
                    time(field(stop, "plannedArrival")),
                    time(field(stop, "plannedDeparture")));
        }

        say("\n4. The driver signs in and reports");
        final var phone = signIn("driver", driverPassword);
        final var refused = http.send(
                request("/api/plans/" + planIds[1], phone).build(), BodyHandlers.ofString());
        say("   somebody else's plan: %d, %s", refused.statusCode(), field(refused.body(), "detail"));

        report(planPath, phone, "demo-1", null, "DEPARTED_DEPOT", SERVICE_DATE + "T00:25:00Z");
        final var first = planned.getFirst();
        final var late = Instant.parse(field(first, "plannedDeparture"))
                .plus(Duration.ofMinutes(20))
                .toString();
        report(planPath, phone, "demo-2", field(first, "id"), "DELIVERED", late);
        // The phone lost the answer and sends the same report again.
        report(planPath, phone, "demo-2", field(first, "id"), "DELIVERED", late);

        say("\n5. How far has the day drifted?");
        final var tracking = get(planPath + "/tracking", phone);
        say("   %s of %d stops done, %s minutes behind the plan",
                field(tracking, "stopsCompleted"), planned.size(), field(tracking, "currentDelayMinutes"));
        for (var miss : objects(tracking, "projectedWindowMisses")) {
            say("   %s will be missed: arrival %s, window closes %s, %s minutes late",
                    field(miss, "reference"),
                    time(field(miss, "projectedArrival")),
                    time(field(miss, "windowEnd")),
                    field(miss, "lateByMinutes"));
        }
        say("");
    }

    private void report(String planPath, String token, String key, String stopId, String type, String at)
            throws Exception {
        final var event = post(
                planPath + "/events",
                token,
                "{\"idempotencyKey\":\"%s\",\"planStopId\":%s,\"type\":\"%s\",\"occurredAt\":\"%s\"}"
                        .formatted(key, stopId, type, at));
        say("   %s %s, event %s%s",
                time(field(event, "occurredAt")),
                field(event, "type"),
                field(event, "id"),
                field(event, "replayed").equals("true") ? " again: a retry, nothing stored twice" : "");
    }

    // Starting and stopping

    private void start() throws Exception {
        Files.createDirectories(OUT);
        say("Building the application (log: %s)", OUT.resolve("build.log"));
        final var maven = WINDOWS ? List.of("cmd", "/c", ".\\mvnw.cmd") : List.of("./mvnw");
        run("build.log", maven, "--batch-mode", "-DskipTests", "package");

        say("Starting an empty PostgreSQL on port %d", databasePort);
        compose("down", "--volumes");
        compose("up", "--detach", "--wait");

        say("Starting the application on port %d (log: %s)", applicationPort, OUT.resolve("application.log"));
        final var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        application = process(
                        "application.log", List.of(java, "-jar", "target/clowder-0.0.1-SNAPSHOT.jar"))
                .start();
        final var deadline = Instant.now().plusSeconds(90);
        while (!isUp()) {
            if (!application.isAlive() || Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("The application did not start, see " + OUT.resolve("application.log"));
            }
            Thread.sleep(500);
        }
    }

    private void stop() {
        try {
            if (application != null) {
                application.destroy();
                application.waitFor();
            }
            compose("down", "--volumes");
        } catch (Exception e) {
            System.err.println("Could not clean up: " + e.getMessage());
        }
    }

    private boolean isUp() throws InterruptedException {
        try {
            return http.send(request("/actuator/health", null).build(), BodyHandlers.discarding())
                            .statusCode()
                    == 200;
        } catch (IOException e) {
            return false;
        }
    }

    /** Its own project name, so that it never touches the database of a normal {@code docker compose up}. */
    private void compose(String... arguments) throws Exception {
        run("compose.log", List.of("docker", "compose", "--project-name", "clowder-demo"), arguments);
    }

    private void run(String log, List<String> command, String... arguments) throws Exception {
        final var process = process(log, command);
        process.command().addAll(List.of(arguments));
        if (process.start().waitFor() != 0) {
            throw new IllegalStateException(String.join(" ", process.command()) + " failed, see " + OUT.resolve(log));
        }
    }

    private ProcessBuilder process(String log, List<String> command) {
        final var process = new ProcessBuilder(new ArrayList<>(command))
                .redirectErrorStream(true)
                .redirectOutput(new File(OUT.toFile(), log));
        process.environment()
                .putAll(Map.of(
                        "JAVA_HOME", System.getProperty("java.home"),
                        "CLOWDER_DB_PORT", "" + databasePort,
                        "SERVER_PORT", "" + applicationPort,
                        "CLOWDER_JWT_SECRET", signingSecret,
                        "CLOWDER_BOOTSTRAP_PASSWORD", adminPassword));
        return process;
    }

    private static String secret() {
        final var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("No free port", e);
        }
    }

    // HTTP, and just enough JSON to print a line about an answer

    private String signIn(String username, String password) throws Exception {
        return field(
                post(
                        "/api/auth/token",
                        null,
                        "{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password)),
                "token");
    }

    private String get(String path, String token) throws Exception {
        return send(request(path, token));
    }

    private String post(String path, String token, String json) throws Exception {
        return send(request(path, token)
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(json)));
    }

    private HttpRequest.Builder request(String path, String token) {
        final var request = HttpRequest.newBuilder(URI.create("http://localhost:" + applicationPort + path));
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private String send(HttpRequest.Builder builder) throws Exception {
        final var request = builder.build();
        final HttpResponse<String> response = http.send(request, BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new IllegalStateException("%s %s answered %d: %s"
                    .formatted(request.method(), request.uri().getPath(), response.statusCode(), response.body()));
        }
        return response.body();
    }

    /** The first value with this name; a list comes back without its brackets. */
    private static String field(String json, String name) {
        final var match = Pattern.compile("\"" + name + "\":(?:\"([^\"]*)\"|\\[([^\\]]*)\\]|([^,}]*))")
                .matcher(json);
        if (!match.find()) {
            throw new IllegalStateException("No " + name + " in " + json);
        }
        return match.group(1) != null ? match.group(1) : match.group(2) != null ? match.group(2) : match.group(3);
    }

    /** The objects of a list whose elements are flat, which these are. */
    private static List<String> objects(String json, String name) {
        return Pattern.compile("\\{[^{}]*\\}")
                .matcher(field(json, name))
                .results()
                .map(match -> match.group())
                .toList();
    }

    private static String time(String instant) {
        return instant.substring(11, 16);
    }

    private static void say(String line, Object... values) {
        System.out.println(line.formatted(values));
    }
}
