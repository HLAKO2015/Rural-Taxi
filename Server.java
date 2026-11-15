import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.*;
import java.util.concurrent.Executors;

/** Rural Taxi: tiny web app. Run: java -cp lib/sqlite-jdbc.jar Server.java */
public class Server {
    static final String PIN = System.getenv().getOrDefault("DRIVER_PIN", "1234");
    static final double AVG_SPEED_KMH = 40;   // typical rural road speed
    static final double ROAD_FACTOR = 1.3;    // roads are longer than a straight line
    static final long EXPIRE_SECONDS = 2 * 60 * 60; // waiting requests older than 2h are dropped
    static Connection db;

    record Req(long id, String name, String phone, int people, String dest,
               double lat, double lng, long created, double km) {}

    static class Err extends Exception {
        final int code;
        Err(int code, String msg) { super(msg); this.code = code; }
    }

    interface Handler { String run(Map<String, String> p) throws Exception; }

    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC");
        db = DriverManager.getConnection("jdbc:sqlite:" + System.getenv().getOrDefault("DB_PATH", "taxi.db"));
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("CREATE TABLE IF NOT EXISTS requests("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, phone TEXT, "
                + "people INTEGER NOT NULL, dest TEXT, lat REAL NOT NULL, lng REAL NOT NULL, "
                + "status TEXT NOT NULL DEFAULT 'waiting', created INTEGER NOT NULL)");
        }
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer srv = HttpServer.create(new InetSocketAddress(port), 0);
        srv.createContext("/api/request", ex -> api(ex, true, Server::newRequest));
        srv.createContext("/api/status",  ex -> api(ex, false, Server::status));
        srv.createContext("/api/cancel",  ex -> api(ex, true, Server::cancel));
        srv.createContext("/api/waiting", ex -> api(ex, false, Server::waiting));
        srv.createContext("/api/pickup",  ex -> api(ex, true, Server::pickup));
        srv.createContext("/", Server::staticFile);
        srv.setExecutor(Executors.newFixedThreadPool(4)); // small and light
        srv.start();
        System.out.println("Rural Taxi running on port " + port);
        if (PIN.equals("1234")) System.out.println("WARNING: default driver PIN in use. Set DRIVER_PIN before going public.");
    }

    // ---------- API handlers ----------

    static String newRequest(Map<String, String> p) throws Exception {
        if (tooMany("req:" + p.get("_ip"), 5, 600)) throw new Err(429, "Too many requests from this connection. Try again in a few minutes.");
        record("req:" + p.get("_ip"));
        String name = clean(p.get("name"), 60);
        String phone = clean(p.get("phone"), 20);
        String dest = clean(p.get("dest"), 80);
        double lat = num(p.get("lat")), lng = num(p.get("lng"));
        int people = (int) num(p.get("people"));
        if (name.isEmpty()) throw new Err(400, "Enter your name.");
        if (people < 1 || people > 15) throw new Err(400, "Passengers must be between 1 and 15.");
        if (Double.isNaN(lat) || Double.isNaN(lng) || Math.abs(lat) > 90 || Math.abs(lng) > 180)
            throw new Err(400, "Location missing. Tap 'Use my location'.");
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO requests(name,phone,people,dest,lat,lng,created) VALUES(?,?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name); ps.setString(2, phone); ps.setInt(3, people);
                ps.setString(4, dest); ps.setDouble(5, lat); ps.setDouble(6, lng);
                ps.setLong(7, now());
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); return "{\"id\":" + k.getLong(1) + "}"; }
            }
        }
    }

    static String status(Map<String, String> p) throws Exception {
        long id = (long) num(p.get("id"));
        synchronized (db) {
            expire();
            try (PreparedStatement ps = db.prepareStatement("SELECT status, created FROM requests WHERE id=?")) {
                ps.setLong(1, id);
                try (ResultSet r = ps.executeQuery()) {
                    if (!r.next()) throw new Err(404, "Request not found.");
                    String st = r.getString(1);
                    long created = r.getLong(2);
                    int ahead = 0;
                    if (st.equals("waiting")) {
                        try (PreparedStatement q = db.prepareStatement(
                            "SELECT COUNT(*) FROM requests WHERE status='waiting' AND (created<? OR (created=? AND id<?))")) {
                            q.setLong(1, created); q.setLong(2, created); q.setLong(3, id);
                            try (ResultSet c = q.executeQuery()) { c.next(); ahead = c.getInt(1); }
                        }
                    }
                    return "{\"status\":\"" + st + "\",\"ahead\":" + ahead + "}";
                }
            }
        }
    }

    static String cancel(Map<String, String> p) throws Exception {
        return setStatus((long) num(p.get("id")), "cancelled");
    }

    static String pickup(Map<String, String> p) throws Exception {
        checkPin(p);
        return setStatus((long) num(p.get("id")), "picked_up");
    }

    static String setStatus(long id, String st) throws Exception {
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "UPDATE requests SET status=? WHERE id=? AND status='waiting'")) {
                ps.setString(1, st); ps.setLong(2, id); ps.executeUpdate();
            }
        }
        return "{\"ok\":true}";
    }

    static String waiting(Map<String, String> p) throws Exception {
        checkPin(p);
        double dlat = num(p.get("lat")), dlng = num(p.get("lng"));
        boolean hasPos = !Double.isNaN(dlat) && !Double.isNaN(dlng);
        List<Req> list = new ArrayList<>();
        synchronized (db) {
            expire();
            try (Statement s = db.createStatement();
                 ResultSet r = s.executeQuery("SELECT id,name,phone,people,dest,lat,lng,created "
                     + "FROM requests WHERE status='waiting' ORDER BY created")) {
                while (r.next()) {
                    double km = hasPos ? haversine(dlat, dlng, r.getDouble(6), r.getDouble(7)) * ROAD_FACTOR : -1;
                    list.add(new Req(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4),
                        r.getString(5), r.getDouble(6), r.getDouble(7), r.getLong(8), km));
                }
            }
        }
        if (hasPos) list.sort(Comparator.comparingDouble(Req::km));
        int people = 0;
        StringBuilder sb = new StringBuilder("{\"requests\":[");
        for (int i = 0; i < list.size(); i++) {
            Req q = list.get(i);
            people += q.people();
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(q.id())
              .append(",\"name\":\"").append(esc(q.name())).append('"')
              .append(",\"phone\":\"").append(esc(q.phone())).append('"')
              .append(",\"people\":").append(q.people())
              .append(",\"dest\":\"").append(esc(q.dest())).append('"')
              .append(",\"lat\":").append(q.lat()).append(",\"lng\":").append(q.lng())
              .append(",\"waitedMin\":").append((now() - q.created()) / 60);
            if (hasPos) {
                sb.append(",\"km\":").append(String.format(Locale.ROOT, "%.1f", q.km()))
                  .append(",\"minutes\":").append((int) Math.ceil(q.km() / AVG_SPEED_KMH * 60));
            }
            sb.append('}');
        }
        return sb.append("],\"requestCount\":").append(list.size())
                 .append(",\"peopleCount\":").append(people).append('}').toString();
    }

    // ---------- helpers ----------

    static void expire() throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
            "UPDATE requests SET status='expired' WHERE status='waiting' AND created<?")) {
            ps.setLong(1, now() - EXPIRE_SECONDS); ps.executeUpdate();
        }
    }

    static void checkPin(Map<String, String> p) throws Err {
        String key = "pin:" + p.get("_ip");
        if (tooMany(key, 10, 600)) throw new Err(429, "Too many wrong PINs. Try again in 10 minutes.");
        if (!PIN.equals(p.get("pin"))) { record(key); throw new Err(401, "Wrong driver PIN."); }
    }

    // Tiny in-memory rate limiter (per client IP)
    static final Map<String, ArrayDeque<Long>> hits = new HashMap<>();

    static synchronized boolean tooMany(String key, int max, long windowSec) {
        ArrayDeque<Long> q = hits.get(key);
        if (q == null) return false;
        while (!q.isEmpty() && q.peekFirst() < now() - windowSec) q.pollFirst();
        return q.size() >= max;
    }

    static synchronized void record(String key) {
        if (hits.size() > 10000) hits.clear();
        hits.computeIfAbsent(key, k -> new ArrayDeque<>()).addLast(now());
    }

    // Behind a host's proxy the real client IP is the last X-Forwarded-For entry
    static String clientIp(HttpExchange ex) {
        String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) { String[] a = xff.split(","); return a[a.length - 1].trim(); }
        return ex.getRemoteAddress().getAddress().getHostAddress();
    }

    static double haversine(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371, dLat = Math.toRadians(lat2 - lat1), dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    static long now() { return System.currentTimeMillis() / 1000; }

    static double num(String s) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return Double.NaN; }
    }

    static String clean(String s, int max) {
        if (s == null) return "";
        s = s.trim().replaceAll("[\\p{Cntrl}]", " ");
        return s.length() > max ? s.substring(0, max) : s;
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static Map<String, String> parse(String q) {
        Map<String, String> m = new HashMap<>();
        if (q == null || q.isEmpty()) return m;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) continue;
            m.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8),
                  URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    static void api(HttpExchange ex, boolean postOnly, Handler h) throws IOException {
        int code = 200; String body;
        try {
            if (postOnly && !ex.getRequestMethod().equals("POST")) throw new Err(405, "Use POST.");
            Map<String, String> p = parse(ex.getRequestURI().getRawQuery());
            if (ex.getRequestMethod().equals("POST"))
                p.putAll(parse(new String(ex.getRequestBody().readNBytes(4096), StandardCharsets.UTF_8)));
            p.put("_ip", clientIp(ex));
            body = h.run(p);
        } catch (Err e) {
            code = e.code; body = "{\"error\":\"" + esc(e.getMessage()) + "\"}";
        } catch (Exception e) {
            code = 500; body = "{\"error\":\"Something went wrong. Try again.\"}";
            e.printStackTrace();
        }
        send(ex, code, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    static void staticFile(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.equals("/")) path = "/index.html";
        if (path.equals("/driver")) path = "/driver.html";
        Path base = Paths.get("public").toAbsolutePath().normalize();
        Path f = base.resolve("." + path).normalize();
        if (!f.startsWith(base) || !Files.isRegularFile(f)) {
            send(ex, 404, "text/plain; charset=utf-8", "Not found".getBytes()); return;
        }
        String n = f.getFileName().toString();
        String type = n.endsWith(".html") ? "text/html; charset=utf-8"
                    : n.endsWith(".css") ? "text/css; charset=utf-8"
                    : n.endsWith(".js") ? "text/javascript; charset=utf-8" : "application/octet-stream";
        send(ex, 200, type, Files.readAllBytes(f));
    }

    static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}
