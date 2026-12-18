import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PlateServer {
    private static final int PORT = 8080;
    private static final long ARCHIVE_TTL_MS = 48L * 60L * 60L * 1000L;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final List<Detection> activeDetections = new ArrayList<>();
    private static final List<Detection> archivedDetections = new ArrayList<>();
    private static final Path STORAGE_FILE = Paths.get("detections-store.json");

    public static void main(String[] args) throws IOException {
        loadFromDisk();
        purgeExpiredArchives();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/api/detections", PlateServer::handleDetections);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("PlateServer démarré sur http://localhost:" + PORT + "/api/detections");
    }

    private static synchronized void handleDetections(HttpExchange exchange) throws IOException {
        addCorsHeaders(exchange.getResponseHeaders());
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);

        if ("OPTIONS".equals(method)) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        purgeExpiredArchives();

        try {
            switch (method) {
                case "GET" -> handleGet(exchange);
                case "POST" -> handlePost(exchange);
                case "DELETE" -> handleDelete(exchange);
                default -> sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            }
        } catch (Exception e) {
            e.printStackTrace();
            sendJson(exchange, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    private static void handleGet(HttpExchange exchange) throws IOException {
        URI uri = exchange.getRequestURI();
        String query = uri.getRawQuery();
        boolean archive = query != null && query.contains("archive=true");

        List<Detection> target = archive ? archivedDetections : activeDetections;
        sendJson(exchange, 200, toJsonArray(target));
    }

    private static void handlePost(HttpExchange exchange) throws IOException {
        String body = readBody(exchange.getRequestBody());
        String plate = normalizePlate(extractJsonString(body, "plate"));
        String type = extractJsonString(body, "type").toUpperCase(Locale.ROOT);
        String action = extractJsonString(body, "action").toUpperCase(Locale.ROOT);
        String status = extractJsonString(body, "status");

        if (plate.isEmpty()) {
            sendJson(exchange, 400, "{\"error\":\"Plate is required\"}");
            return;
        }

        String nowTime = LocalTime.now().format(TIME_FMT);
        long nowMs = System.currentTimeMillis();

        Detection existingActive = findByPlate(activeDetections, plate);
        Detection existingArchived = findByPlate(archivedDetections, plate);

        if ("SORTIE".equals(type) || "EXIT".equals(action)) {
            Detection target = existingActive != null ? existingActive : existingArchived;
            if (target == null) {
                target = new Detection(plate, nowTime, nowTime, "Sorti", nowMs, 0L);
                activeDetections.add(target);
            } else {
                archivedDetections.remove(target);
                if (!activeDetections.contains(target)) {
                    activeDetections.add(target);
                }
                if (target.entryTime == null || target.entryTime.isBlank()) {
                    target.entryTime = nowTime;
                }
                target.exitTime = nowTime;
                target.status = status.isEmpty() ? "Sorti" : status;
                target.archivedAtMs = 0L;
            }
            saveToDisk();
            sendJson(exchange, 200, target.toJson());
            return;
        }

        if (existingActive != null) {
            if ("-".equals(existingActive.exitTime) || existingActive.exitTime.isBlank()) {
                existingActive.status = status.isEmpty() ? "En cours" : status;
            } else {
                existingActive.entryTime = nowTime;
                existingActive.exitTime = "-";
                existingActive.status = status.isEmpty() ? "En cours" : status;
            }
            saveToDisk();
            sendJson(exchange, 200, existingActive.toJson());
            return;
        }

        Detection created = new Detection(
            plate,
            nowTime,
            "-",
            status.isEmpty() ? "En cours" : status,
            nowMs,
            0L
        );
        activeDetections.add(0, created);
        saveToDisk();
        sendJson(exchange, 201, created.toJson());
    }

    private static void handleDelete(HttpExchange exchange) throws IOException {
        URI uri = exchange.getRequestURI();
        String query = uri.getRawQuery();
        String body = readBody(exchange.getRequestBody());

        String plate = normalizePlate(extractJsonString(body, "plate"));
        if (plate.isEmpty() && query != null) {
            plate = normalizePlate(extractQueryParam(query, "plate"));
        }

        boolean permanent = (query != null && query.contains("permanent=true"))
            || body.matches("(?s).*\"permanent\"\\s*:\\s*true.*");

        if (plate.isEmpty()) {
            sendJson(exchange, 400, "{\"error\":\"Plate is required\"}");
            return;
        }

        final String targetPlate = plate;
        boolean removed = false;
        long nowMs = System.currentTimeMillis();

        if (permanent) {
            removed |= archivedDetections.removeIf(d -> normalizePlate(d.plate).equals(targetPlate));
            removed |= activeDetections.removeIf(d -> normalizePlate(d.plate).equals(targetPlate));
        } else {
            Iterator<Detection> it = activeDetections.iterator();
            while (it.hasNext()) {
                Detection d = it.next();
                if (normalizePlate(d.plate).equals(targetPlate)) {
                    it.remove();
                    d.status = "Sorti (Archivé)";
                    d.archivedAtMs = nowMs;
                    archivedDetections.removeIf(a -> normalizePlate(a.plate).equals(targetPlate));
                    archivedDetections.add(0, d);
                    removed = true;
                }
            }
        }

        saveToDisk();
        sendJson(exchange, 200, "{\"ok\":true,\"deleted\":" + removed + ",\"permanent\":" + permanent + "}");
    }

    private static void purgeExpiredArchives() {
        long cutoff = System.currentTimeMillis() - ARCHIVE_TTL_MS;
        boolean changed = archivedDetections.removeIf(d -> d.archivedAtMs > 0L && d.archivedAtMs < cutoff);
        if (changed) {
            saveToDisk();
        }
    }

    private static Detection findByPlate(List<Detection> list, String normalizedPlate) {
        for (Detection d : list) {
            if (normalizePlate(d.plate).equals(normalizedPlate)) {
                return d;
            }
        }
        return null;
    }

    private static String normalizePlate(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[^A-Za-z0-9 ]", "").replaceAll("\\s+", " ").trim().toUpperCase(Locale.ROOT);
    }

    private static void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
        headers.set("Access-Control-Max-Age", "86400");
    }

    private static String readBody(InputStream in) throws IOException {
        if (in == null) return "";
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static String extractJsonString(String json, String key) {
        if (json == null || json.isBlank()) return "";
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"");
        Matcher m = p.matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static String extractQueryParam(String query, String key) {
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(key)) {
                return part.substring(eq + 1);
            }
        }
        return "";
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String toJsonArray(List<Detection> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(list.get(i).toJson());
        }
        sb.append("]");
        return sb.toString();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private static void saveToDisk() {
        try {
            String json = "{\"active\":" + toJsonArray(activeDetections)
                + ",\"archived\":" + toJsonArray(archivedDetections)
                + ",\"savedAt\":\"" + Instant.now() + "\"}";
            Files.writeString(STORAGE_FILE, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("Erreur sauvegarde disque : " + e.getMessage());
        }
    }

    private static void loadFromDisk() {
        if (!Files.exists(STORAGE_FILE)) return;
        try {
            String content = Files.readString(STORAGE_FILE, StandardCharsets.UTF_8);
            String activeSection = extractSection(content, "\"active\":");
            String archivedSection = extractSection(content, "\"archived\":");
            activeDetections.addAll(parseDetectionsArray(activeSection));
            archivedDetections.addAll(parseDetectionsArray(archivedSection));
        } catch (IOException e) {
            System.err.println("Erreur chargement disque : " + e.getMessage());
        }
    }

    private static String extractSection(String content, String marker) {
        int idx = content.indexOf(marker);
        if (idx < 0) return "[]";
        int start = content.indexOf('[', idx);
        if (start < 0) return "[]";
        int depth = 0;
        for (int i = start; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') {
                depth--;
                if (depth == 0) return content.substring(start, i + 1);
            }
        }
        return "[]";
    }

    private static List<Detection> parseDetectionsArray(String arrJson) {
        List<Detection> result = new ArrayList<>();
        Matcher m = Pattern.compile("\\{[^}]*\\}").matcher(arrJson);
        while (m.find()) {
            String obj = m.group();
            String plate = extractJsonString(obj, "plate");
            if (plate.isEmpty()) continue;
            String entryTime = extractJsonString(obj, "entryTime");
            String exitTime = extractJsonString(obj, "exitTime");
            String status = extractJsonString(obj, "status");
            long createdAtMs = extractJsonLong(obj, "createdAtMs");
            long archivedAtMs = extractJsonLong(obj, "archivedAtMs");
            result.add(new Detection(plate, entryTime, exitTime, status, createdAtMs, archivedAtMs));
        }
        return result;
    }

    private static long extractJsonLong(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        if (!m.find()) return 0L;
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static class Detection {
        String plate;
        String entryTime;
        String exitTime;
        String status;
        long createdAtMs;
        long archivedAtMs;

        Detection(String plate, String entryTime, String exitTime, String status, long createdAtMs, long archivedAtMs) {
            this.plate = plate;
            this.entryTime = entryTime;
            this.exitTime = exitTime;
            this.status = status;
            this.createdAtMs = createdAtMs;
            this.archivedAtMs = archivedAtMs;
        }

        String toJson() {
            return "{\"plate\":\"" + escapeJson(plate) + "\""
                + ",\"entryTime\":\"" + escapeJson(entryTime) + "\""
                + ",\"exitTime\":\"" + escapeJson(exitTime) + "\""
                + ",\"status\":\"" + escapeJson(status) + "\""
                + ",\"createdAtMs\":" + createdAtMs
                + ",\"archivedAtMs\":" + archivedAtMs + "}";
        }
    }
}
