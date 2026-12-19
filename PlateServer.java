import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LocalAgent {
    private static final long DEDUP_MS = 30_000L;
    private static final Pattern PLATE_PATTERN =
        Pattern.compile("(?:ENTREE|SORTIE)?\\s*:?\\s*([A-Z0-9-]{4,15})", Pattern.CASE_INSENSITIVE);

    private final String renderEndpoint;
    private final String cameraUrl;
    private final String sourceId;
    private final String apiKey;
    private final String ocrCmd;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();
    private final Map<String, Long> recentPlates = new ConcurrentHashMap<>();

    public LocalAgent(Properties cfg) {
        this.renderEndpoint = pick(cfg, "RENDER_ENDPOINT",
            "https://dmonlivejavalogin-ui-1.onrender.com/api/detections");
        this.cameraUrl = pick(cfg, "CAMERA_URL", "0");
        this.sourceId = pick(cfg, "SOURCE_ID", "ip-cam-01");
        this.apiKey = pick(cfg, "API_KEY", "");
        this.ocrCmd = pick(cfg, "OCR_CMD", "");
    }

    private static String pick(Properties cfg, String key, String def) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env.trim();
        String prop = cfg.getProperty(key);
        if (prop != null && !prop.isBlank()) return prop.trim();
        return def;
    }

    public boolean onPlateDetected(String plate, String direction) {
        if (plate == null || plate.isBlank()) return false;
        String cleanPlate = plate.trim().toUpperCase();
        String cleanDir = (direction == null || direction.isBlank()) ? "ENTREE" : direction.trim().toUpperCase();
        long now = System.currentTimeMillis();

        Long lastSent = recentPlates.get(cleanPlate);
        if (lastSent != null && (now - lastSent) < DEDUP_MS) {
            return false;
        }

        String json = String.format(
            "{\"plate\":\"%s\",\"direction\":\"%s\",\"source\":\"%s\"}",
            escapeJson(cleanPlate), escapeJson(cleanDir), escapeJson(sourceId)
        );

        boolean ok = sendWithRetry(json, 3);
        if (ok) {
            recentPlates.put(cleanPlate, System.currentTimeMillis());
        }
        return ok;
    }

    private boolean sendWithRetry(String json, int maxAttempts) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(renderEndpoint))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(json));

                if (!apiKey.isEmpty()) {
                    builder.header("X-API-Key", apiKey);
                }

                HttpResponse<String> res = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    System.out.println("Envoyé OK (" + res.statusCode() + ") : " + json);
                    return true;
                }
                System.err.println("Réponse inattendue " + res.statusCode() + " : " + res.body());
            } catch (Exception e) {
                System.err.println("Tentative " + attempt + "/" + maxAttempts + " échouée : " + e.getMessage());
            }

            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(1500L * attempt);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    public void startStreamLoop() {
        System.out.println("Démarrage agent | source=" + sourceId + " | cam=" + cameraUrl);
        if (ocrCmd.isEmpty()) {
            System.out.println("Aucun OCR_CMD configuré : mode veille / reconnexion active (en attente de caméra).");
        }

        int reconnectDelaySec = 3;

        while (running.get()) {
            try {
                if (!ocrCmd.isEmpty()) {
                    runExternalOcrLoop();
                } else {
                    Thread.sleep(5000L);
                }
                reconnectDelaySec = 3;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                System.err.println("Flux interrompu (" + e.getMessage() + "), reconnexion dans "
                    + reconnectDelaySec + "s...");
                try {
                    Thread.sleep(reconnectDelaySec * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                reconnectDelaySec = Math.min(reconnectDelaySec * 2, 30);
            }
        }
    }

    private void runExternalOcrLoop() throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder("cmd.exe", "/c", ocrCmd);
        pb.environment().put("CAMERA_URL", cameraUrl);
        pb.environment().put("SOURCE_ID", sourceId);
        pb.redirectErrorStream(true);

        Process proc = pb.start();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
            String line;
            while (running.get() && (line = reader.readLine()) != null) {
                parseAndSendLine(line);
            }
        }
        int code = proc.waitFor();
        if (running.get()) {
            throw new IOException("Processus OCR arrêté (code " + code + ")");
        }
    }

    private void parseAndSendLine(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return;

        String direction = "ENTREE";
        String upper = trimmed.toUpperCase();
        if (upper.startsWith("SORTIE")) {
            direction = "SORTIE";
        } else if (upper.startsWith("ENTREE") || upper.startsWith("ENTRÉE")) {
            direction = "ENTREE";
        }

        Matcher m = PLATE_PATTERN.matcher(upper);
        if (m.find()) {
            String candidate = m.group(1).toUpperCase();
            if (!candidate.equals("ENTREE") && !candidate.equals("SORTIE")) {
                onPlateDetected(candidate, direction);
            }
        }
    }

    public void stop() {
        running.set(false);
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static Properties loadConfig() {
        Properties props = new Properties();
        Path localCfg = Path.of("agent.properties");
        if (Files.isRegularFile(localCfg)) {
            try (InputStream in = Files.newInputStream(localCfg)) {
                props.load(in);
            } catch (IOException e) {
                System.err.println("Lecture agent.properties impossible : " + e.getMessage());
            }
        }
        return props;
    }

    public static void main(String[] args) {
        LocalAgent agent = new LocalAgent(loadConfig());
        Runtime.getRuntime().addShutdownHook(new Thread(agent::stop));

        if (args.length > 0 && "--test".equals(args[0])) {
            agent.onPlateDetected("CD-1234-AB", "ENTREE");
            return;
        }
        agent.startStreamLoop();
    }
}
