import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.concurrent.Executors;

/*Rural Backend*/
public class Server {
    static final String PIN = System.getenv().getOrDefault("DRIVER_PIN", "1234");
    static final double AVG_SPEED_KMH = 40;   // typical rural road speed
    static final double ROAD_FACTOR = 1.3;    // roads are longer than a straight line
    static final long EXPIRE_SECONDS = 2 * 60 * 60;          // waiting requests older than 2h are dropped
    static final long SESSION_SECONDS = 30L * 24 * 60 * 60;  // passenger stays logged in for 30 days
    static final SecureRandom RNG = new SecureRandom();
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
            s.execute("CREATE TABLE IF NOT EXISTS users("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, phone TEXT NOT NULL UNIQUE, "
                + "salt TEXT NOT NULL, hash TEXT NOT NULL, created INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS sessions("
                + "token_hash TEXT PRIMARY KEY, user_id INTEGER NOT NULL, expires INTEGER NOT NULL)");
            try { s.execute("ALTER TABLE requests ADD COLUMN user_id INTEGER"); } catch (SQLException ignore) { }
        }
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer srv = HttpServer.create(new InetSocketAddress(port), 0);
        // passenger accounts
        srv.createContext("/api/register", ex -> api(ex, true, Server::register));
        srv.createContext("/api/login",    ex -> api(ex, true, Server::login));
        srv.createContext("/api/logout",   ex -> api(ex, true, Server::logout));
        srv.createContext("/api/me",       ex -> api(ex, false, Server::me));
        // passenger requests (login required)
        srv.createContext("/api/request",  ex -> api(ex, true, Server::newRequest));
        srv.createContext("/api/mine",     ex -> api(ex, false, Server::mine));
        srv.createContext("/api/status",   ex -> api(ex, false, Server::status));
        srv.createContext("/api/cancel",   ex -> api(ex, true, Server::cancel));
        // driver side (PIN)
        srv.createContext("/api/waiting",  ex -> api(ex, false, Server::waiting));
        srv.createContext("/api/pickup",   ex -> api(ex, true, Server::pickup));
        srv.createContext("/", Server::staticFile);
        srv.setExecutor(Executors.newFixedThreadPool(4)); // small and light
        srv.start();
        System.out.println("Rural Taxi running on port " + port);
        if (PIN.equals("1234")) System.out.println("WARNING: default driver PIN in use. Set DRIVER_PIN before going public.");
    }

    // ---------- passenger accounts ----------

    static String register(Map<String, String> p) throws Exception {
        String rl = "reg:" + p.get("_ip");
        if (tooMany(rl, 5, 600)) throw new Err(429, "Too many sign-ups from this connection. Try again in a few minutes.");
        record(rl);
        String name = clean(p.get("name"), 60);
        String phone = normPhone(p.get("phone"));
        String pw = p.get("password") == null ? "" : p.get("password");
        if (name.isEmpty()) throw new Err(400, "Enter your name.");
        if (phone == null) throw new Err(400, "Enter a valid phone number.");
        if (pw.length() < 8) throw new Err(400, "Password must be at least 8 characters.");
        if (pw.length() > 100) throw new Err(400, "Password is too long.");
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        String hash = hashPw(pw, salt);
        long uid;
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO users(name,phone,salt,hash,created) VALUES(?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name); ps.setString(2, phone);
                ps.setString(3, Base64.getEncoder().encodeToString(salt)); ps.setString(4, hash);
                ps.setLong(5, now());
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); uid = k.getLong(1); }
            } catch (SQLException e) {
                throw new Err(409, "That phone number is already registered. Please log in.");
            }
        }
        p.put("_setcookie", newSession(uid));
        return "{\"ok\":true,\"name\":\"" + esc(name) + "\"}";
    }

    static String login(Map<String, String> p) throws Exception {
        String phone = normPhone(p.get("phone"));
        String pw = p.get("password") == null ? "" : p.get("password");
        String key = "login:" + p.get("_ip") + ":" + phone;
        if (tooMany(key, 10, 600)) throw new Err(429, "Too many wrong attempts. Try again in 10 minutes.");
        long uid = -1; String salt = null, hash = null;
        if (phone != null && pw.length() <= 100) {
            synchronized (db) {
                try (PreparedStatement ps = db.prepareStatement("SELECT id,salt,hash FROM users WHERE phone=?")) {
                    ps.setString(1, phone);
                    try (ResultSet r = ps.executeQuery()) {
                        if (r.next()) { uid = r.getLong(1); salt = r.getString(2); hash = r.getString(3); }
                    }
                }
            }
        }
        // always do the hashing work so timing does not reveal whether the phone is registered
        byte[] saltBytes = salt != null ? Base64.getDecoder().decode(salt) : new byte[16];
        String attempt = hashPw(pw.length() <= 100 ? pw : "x", saltBytes);
        boolean ok = hash != null && MessageDigest.isEqual(hash.getBytes(StandardCharsets.UTF_8), attempt.getBytes(StandardCharsets.UTF_8));
        if (!ok) { record(key); throw new Err(401, "Wrong phone number or password."); }
        p.put("_setcookie", newSession(uid));
        return "{\"ok\":true}";
    }

    static String logout(Map<String, String> p) throws Exception {
        String tok = p.get("_tok");
        if (tok != null && !tok.isEmpty()) {
            synchronized (db) {
                try (PreparedStatement ps = db.prepareStatement("DELETE FROM sessions WHERE token_hash=?")) {
                    ps.setString(1, sha256(tok)); ps.executeUpdate();
                }
            }
        }
        p.put("_setcookie", "");
        return "{\"ok\":true}";
    }

    static String me(Map<String, String> p) throws Exception {
        requireUser(p);
        return "{\"name\":\"" + esc(p.get("_uname")) + "\",\"phone\":\"" + esc(p.get("_uphone")) + "\"}";
    }

    static void requireUser(Map<String, String> p) throws Err {
        if (p.get("_uid") == null) throw new Err(401, "Please log in.");
    }

    // ---------- passenger requests ----------

    static String newRequest(Map<String, String> p) throws Exception {
        requireUser(p);
        long uid = Long.parseLong(p.get("_uid"));
        String rl = "req:" + uid;
        if (tooMany(rl, 5, 600)) throw new Err(429, "Too many requests. Try again in a few minutes.");
        record(rl);
        String dest = clean(p.get("dest"), 80);
        double lat = num(p.get("lat")), lng = num(p.get("lng"));
        int people = (int) num(p.get("people"));
        if (people < 1 || people > 15) throw new Err(400, "Passengers must be between 1 and 15.");
        if (Double.isNaN(lat) || Double.isNaN(lng) || Math.abs(lat) > 90 || Math.abs(lng) > 180)
            throw new Err(400, "Location missing. Tap 'Use my location'.");
        synchronized (db) {
            expire();
            try (PreparedStatement c = db.prepareStatement("SELECT COUNT(*) FROM requests WHERE user_id=? AND status='waiting'")) {
                c.setLong(1, uid);
                try (ResultSet r = c.executeQuery()) { r.next(); if (r.getInt(1) > 0) throw new Err(409, "You already have a request waiting. Cancel it first."); }
            }
            try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO requests(name,phone,people,dest,lat,lng,created,user_id) VALUES(?,?,?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, p.get("_uname")); ps.setString(2, p.get("_uphone")); ps.setInt(3, people);
                ps.setString(4, dest); ps.setDouble(5, lat); ps.setDouble(6, lng);
                ps.setLong(7, now()); ps.setLong(8, uid);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); return "{\"id\":" + k.getLong(1) + "}"; }
            }
        }
    }

    static String mine(Map<String, String> p) throws Exception {
        requireUser(p);
        synchronized (db) {
            expire();
            try (PreparedStatement ps = db.prepareStatement(
                "SELECT id FROM requests WHERE user_id=? AND status='waiting' ORDER BY id DESC LIMIT 1")) {
                ps.setLong(1, Long.parseLong(p.get("_uid")));
                try (ResultSet r = ps.executeQuery()) { return r.next() ? "{\"id\":" + r.getLong(1) + "}" : "{\"id\":null}"; }
            }
        }
    }

    static String status(Map<String, String> p) throws Exception {
        requireUser(p);
        long id = (long) num(p.get("id"));
        synchronized (db) {
            expire();
            try (PreparedStatement ps = db.prepareStatement("SELECT status, created FROM requests WHERE id=? AND user_id=?")) {
                ps.setLong(1, id); ps.setLong(2, Long.parseLong(p.get("_uid")));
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
        requireUser(p);
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "UPDATE requests SET status='cancelled' WHERE id=? AND user_id=? AND status='waiting'")) {
                ps.setLong(1, (long) num(p.get("id"))); ps.setLong(2, Long.parseLong(p.get("_uid")));
                ps.executeUpdate();
            }
        }
        return "{\"ok\":true}";
    }

    // ---------- driver side (PIN) ----------

    static String pickup(Map<String, String> p) throws Exception {
        checkPin(p);
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "UPDATE requests SET status='picked_up' WHERE id=? AND status='waiting'")) {
                ps.setLong(1, (long) num(p.get("id"))); ps.executeUpdate();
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

    // Phone numbers: keep digits and a leading +, treat +27... and 27... as 0... (South Africa)
    static String normPhone(String s) {
        if (s == null) return null;
        String d = s.replaceAll("[^0-9+]", "");
        if (d.startsWith("+27")) d = "0" + d.substring(3);
        else if (d.startsWith("27") && d.length() == 11) d = "0" + d.substring(2);
        String digits = d.replace("+", "");
        return digits.length() >= 9 && digits.length() <= 15 && d.lastIndexOf('+') <= 0 ? d : null;
    }

    static String hashPw(String pw, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pw.toCharArray(), salt, 100_000, 256);
        byte[] h = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        return Base64.getEncoder().encodeToString(h);
    }

    static String sha256(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static String newSession(long userId) throws Exception {
        byte[] b = new byte[32];
        RNG.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        synchronized (db) {
            try (PreparedStatement del = db.prepareStatement("DELETE FROM sessions WHERE expires<?")) {
                del.setLong(1, now()); del.executeUpdate();
            }
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO sessions(token_hash,user_id,expires) VALUES(?,?,?)")) {
                ps.setString(1, sha256(token)); ps.setLong(2, userId); ps.setLong(3, now() + SESSION_SECONDS);
                ps.executeUpdate();
            }
        }
        return token;
    }

    static void loadUser(Map<String, String> p, String tok) throws Exception {
        if (tok == null || tok.isEmpty() || tok.length() > 100) return;
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "SELECT u.id,u.name,u.phone FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.token_hash=? AND s.expires>?")) {
                ps.setString(1, sha256(tok)); ps.setLong(2, now());
                try (ResultSet r = ps.executeQuery()) {
                    if (r.next()) {
                        p.put("_uid", String.valueOf(r.getLong(1)));
                        p.put("_uname", r.getString(2));
                        p.put("_uphone", r.getString(3));
                    }
                }
            }
        }
    }

    static String cookie(HttpExchange ex, String name) {
        List<String> hs = ex.getRequestHeaders().get("Cookie");
        if (hs == null) return null;
        for (String h : hs)
            for (String part : h.split(";")) {
                String t = part.trim();
                if (t.startsWith(name + "=")) return t.substring(name.length() + 1);
            }
        return null;
    }

    // Tiny in-memory rate limiter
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
            p.keySet().removeIf(k -> k.startsWith("_"));   // internal keys can never come from the client
            p.put("_ip", clientIp(ex));
            String tok = cookie(ex, "session");
            p.put("_tok", tok == null ? "" : tok);
            loadUser(p, tok);
            try {
                body = h.run(p);
            } finally {
                String sc = p.get("_setcookie");
                if (sc != null) {
                    boolean https = "https".equalsIgnoreCase(ex.getRequestHeaders().getFirst("X-Forwarded-Proto"));
                    ex.getResponseHeaders().add("Set-Cookie", "session=" + sc + "; Path=/; HttpOnly; SameSite=Lax; Max-Age="
                        + (sc.isEmpty() ? 0 : SESSION_SECONDS) + (https ? "; Secure" : ""));
                }
            }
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
        if (path.equals("/login")) path = "/login.html";
        if (path.equals("/register")) path = "/register.html";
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
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}