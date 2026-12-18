import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class PlateServer {

    public static void main(String[] args) throws IOException {
        String portEnv = System.getenv("PORT");
        int port = (portEnv != null && !portEnv.isBlank())
                ? Integer.parseInt(portEnv)
                : 8080;

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        // Route racine "/" -> sert index.html
        server.createContext("/", (HttpExchange exchange) -> {
            Path htmlPath = Path.of("index.html");
            if (!Files.exists(htmlPath)) {
                htmlPath = Path.of("/app/index.html");
            }

            if (Files.exists(htmlPath)) {
                byte[] bytes = Files.readAllBytes(htmlPath);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } else {
                byte[] msg = "index.html introuvable".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
                exchange.sendResponseHeaders(404, msg.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(msg);
                }
            }
        });

        // TODO : remets ici tes autres contextes (ex. /api/detections)

        server.setExecutor(null);
        server.start();
        System.out.println("Serveur démarré sur le port " + port);
    }
}
