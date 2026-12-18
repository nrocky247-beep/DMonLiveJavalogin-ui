import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PlateServer {
    private static final int PORT = 8080;
    private static final Path LOG_FILE = Path.of("D:\\plate-server\\detections.log");
    private static final List<String> HISTORY = Collections.synchronizedList(new ArrayList<>());

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);

        server.createContext("/api/detections", exchange -> {
            addCorsHeaders(exchange.getResponseHeaders());
            String method = exchange.getRequestMethod();

            if ("OPTIONS".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }

            if ("GET".equalsIgnoreCase(method)) {
                String jsonArray = "[" + String.join(",", HISTORY) + "]";
                sendJson(exchange, 200, jsonArray);
                return;
            }

            if ("POST".equalsIgnoreCase(method)) {
                String body = readBody(exchange.getRequestBody());
                String plate = extractJsonField(body, "plate");
                String status = extractJsonField(body, "status");

                if (plate == null || plate.isBlank()) {
                    sendJson(exchange, 400, "{\"error\":\"Le champ 'plate' est requis.\"}");
                    return;
                }

                if (status == null || status.isBlank()) {
                    status = "Valid";
                }

                String nowIso = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                String timeOnly = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));

                String safePlate = escapeJson(plate.trim().toUpperCase());
                String safeStatus = escapeJson(status.trim());

                String entryJson = String.format(
                        "{\"plate\":\"%s\",\"time\":\"%s\",\"timestamp\":\"%s\",\"status\":\"%s\"}",
                        safePlate, timeOnly, nowIso, safeStatus
                );

                HISTORY.add(0, entryJson);
                appendToLogFile(nowIso + " | " + safePlate + " | " + safeStatus);
                System.out.println("Détection reçue -> Plaque: " + safePlate + " (" + timeOnly + ")");

                sendJson(exchange, 201, entryJson);
                return;
            }

            sendJson(exchange, 405, "{\"error\":\"Méthode non autorisée.\"}");
        });

        server.start();
        System.out.println("Serveur Java 21 démarré sur http://localhost:" + PORT + "/api/detections");
    }

    private static void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type");
    }

    private static String readBody(InputStream in) throws IOException {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static String extractJsonField(String json, String field) {
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([^\"]*)\"");
        Matcher matcher = pattern.matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void appendToLogFile(String line) {
        try {
            Files.writeString(
                    LOG_FILE,
                    line + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            System.err.println("Erreur d'écriture dans detections.log : " + e.getMessage());
        }
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
