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

/** Rural Taxi: tiny web app. Run: java -cp lib/sqlite-jdbc.jar Server.java */
public class Server {
    // Built-in login details (created on every start-up). Passwords can be changed with environment variables.
    static final String DEMO_PASSENGER_PHONE = "0000000001";   // password: demo-passenger
    static final String DEMO_DRIVER_PHONE    = "0000000002";   // password: demo-driver
    static final String ADMIN_PHONE          = "0000000003";   // password: demo-admin (or ADMIN_PASSWORD)

    static final double AVG_SPEED_KMH = 40;   // typical rural road speed
    static final double ROAD_FACTOR = 1.3;    // roads are longer than a straight line
    static final long EXPIRE_SECONDS = 2 * 60 * 60;          // open requests older than 2h are dropped
    static final long SESSION_SECONDS = 30L * 24 * 60 * 60;  // stay logged in for 30 days
    static final SecureRandom RNG = new SecureRandom();
    static Connection db;

    record Req(long id, String name, String phone, int people, String dest, double lat, double lng,
               long created, double km, String status, long driverId, String driverName, String place) {}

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
            s.execute("CREATE TABLE IF NOT EXISTS logs("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, actor_type TEXT NOT NULL, "
                + "actor_id INTEGER, actor_name TEXT, action TEXT NOT NULL, detail TEXT)");
            s.execute("CREATE TABLE IF NOT EXISTS reviews("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, request_id INTEGER NOT NULL UNIQUE, driver_id INTEGER, "
                + "user_id INTEGER, driver_name TEXT, user_name TEXT, stars INTEGER NOT NULL, comment TEXT, created INTEGER NOT NULL)");
            // upgrades for databases made by older versions (errors mean the column already exists)
            for (String alter : new String[] {
                "ALTER TABLE requests ADD COLUMN user_id INTEGER",
                "ALTER TABLE requests ADD COLUMN driver_id INTEGER",
                "ALTER TABLE requests ADD COLUMN driver_name TEXT",
                "ALTER TABLE requests ADD COLUMN driver_phone TEXT",
                "ALTER TABLE requests ADD COLUMN coming_at INTEGER",
                "ALTER TABLE requests ADD COLUMN eta_min INTEGER",
                "ALTER TABLE requests ADD COLUMN place TEXT",
                "ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'passenger'" }) {
                try { s.execute(alter); } catch (SQLException ignore) { }
            }
        }
        seedAccounts();

        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer srv = HttpServer.create(new InetSocketAddress(port), 0);
        // one login for everybody; only commuters can register
        srv.createContext("/api/register",        ex -> api(ex, true, Server::register));
        srv.createContext("/api/login",           ex -> api(ex, true, Server::login));
        srv.createContext("/api/logout",          ex -> api(ex, true, Server::logout));
        srv.createContext("/api/me",              ex -> api(ex, false, Server::me));
        // commuter side
        srv.createContext("/api/request",         ex -> api(ex, true, Server::newRequest));
        srv.createContext("/api/mine",            ex -> api(ex, false, Server::mine));
        srv.createContext("/api/status",          ex -> api(ex, false, Server::status));
        srv.createContext("/api/cancel",          ex -> api(ex, true, Server::cancel));
        srv.createContext("/api/review",          ex -> api(ex, true, Server::review));
        // driver side
        srv.createContext("/api/waiting",         ex -> api(ex, false, Server::waiting));
        srv.createContext("/api/coming",          ex -> api(ex, true, Server::coming));
        srv.createContext("/api/pickup",          ex -> api(ex, true, Server::pickup));
        srv.createContext("/api/release",         ex -> api(ex, true, Server::release));
        // admin side
        srv.createContext("/api/admin/data",      ex -> api(ex, true, Server::adminData));
        srv.createContext("/api/admin/add-driver",ex -> api(ex, true, Server::adminAddDriver));
        srv.createContext("/api/admin/reset",     ex -> api(ex, true, Server::adminReset));
        srv.createContext("/api/admin/remove",    ex -> api(ex, true, Server::adminRemove));
        srv.createContext("/", Server::staticFile);
        srv.setExecutor(Executors.newFixedThreadPool(4)); // small and light
        srv.start();
        System.out.println("Rural Taxi running on port " + port);
    }

    /** Built-in accounts. SEED_DEMO=false switches off the demo commuter and driver (and the default admin password). */
    static void seedAccounts() throws Exception {
        boolean demo = !"false".equalsIgnoreCase(System.getenv().getOrDefault("SEED_DEMO", "true"));
        String adminPw = System.getenv().getOrDefault("ADMIN_PASSWORD", "");
        if (demo) {
            seedUser("Demo Passenger", DEMO_PASSENGER_PHONE, System.getenv().getOrDefault("DEMO_PASSENGER_PASSWORD", "demo-passenger"), "passenger", false);
            seedUser("Demo Driver", DEMO_DRIVER_PHONE, System.getenv().getOrDefault("DEMO_DRIVER_PASSWORD", "demo-driver"), "driver", false);
            System.out.println("Demo accounts ready: commuter " + DEMO_PASSENGER_PHONE + ", driver " + DEMO_DRIVER_PHONE);
        }
        if (!adminPw.isEmpty()) {
            seedUser("Admin", ADMIN_PHONE, adminPw, "admin", true);        // ADMIN_PASSWORD wins and is re-applied at every start
            System.out.println("Admin account ready: " + ADMIN_PHONE + " (password from ADMIN_PASSWORD)");
        } else if (demo) {
            seedUser("Admin", ADMIN_PHONE, "demo-admin", "admin", false);
            System.out.println("Admin account ready: " + ADMIN_PHONE + " with the DEFAULT password. Set ADMIN_PASSWORD before real use.");
        } else {
            System.out.println("WARNING: no admin account. Set ADMIN_PASSWORD to create one.");
        }
    }

    static void seedUser(String name, String phone, String pw, String role, boolean forcePw) throws Exception {
        long existing = -1;
        synchronized (db) {
            try (PreparedStatement q = db.prepareStatement("SELECT id FROM users WHERE phone=?")) {
                q.setString(1, phone);
                try (ResultSet r = q.executeQuery()) { if (r.next()) existing = r.getLong(1); }
            }
        }
        if (existing < 0) { insertUser(name, phone, pw, role); return; }
        if (forcePw) setPassword(existing, pw);
    }

    // ---------- accounts ----------

    static long insertUser(String name, String phone, String pw, String role) throws Exception {
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        String hash = hashPw(pw, salt);
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO users(name,phone,salt,hash,created,role) VALUES(?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name); ps.setString(2, phone);
                ps.setString(3, Base64.getEncoder().encodeToString(salt)); ps.setString(4, hash);
                ps.setLong(5, now()); ps.setString(6, role);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); return k.getLong(1); }
            } catch (SQLException e) {
                throw new Err(409, "That phone number is already registered.");
            }
        }
    }

    static void setPassword(long id, String pw) throws Exception {
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        String hash = hashPw(pw, salt);
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement("UPDATE users SET salt=?, hash=? WHERE id=?")) {
                ps.setString(1, Base64.getEncoder().encodeToString(salt)); ps.setString(2, hash); ps.setLong(3, id);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = db.prepareStatement("DELETE FROM sessions WHERE user_id=?")) {
                ps.setLong(1, id); ps.executeUpdate();       // logs them out everywhere
            }
        }
    }

    /** Only commuters can create their own account. Drivers are added by the admin. */
    static String register(Map<String, String> p) throws Exception {
        String rl = "reg:" + p.get("_ip");
        if (tooMany(rl, 5, 600)) throw new Err(429, "Too many sign-ups from this connection. Try again in a few minutes.");
        record(rl);
        if (!"1".equals(p.get("agree"))) throw new Err(400, "Please accept the privacy notice.");
        String name = clean(p.get("name"), 60);
        String phone = normPhone(p.get("phone"));
        String pw = p.get("password") == null ? "" : p.get("password");
        if (name.isEmpty()) throw new Err(400, "Enter your name.");
        if (phone == null) throw new Err(400, "Enter a valid phone number.");
        if (pw.length() < 8) throw new Err(400, "Password must be at least 8 characters.");
        if (pw.length() > 100) throw new Err(400, "Password is too long.");
        long uid;
        try { uid = insertUser(name, phone, pw, "passenger"); }
        catch (Err e) { throw new Err(409, "That phone number is already registered. Please log in."); }
        p.put("_setcookie", newSession(uid));
        log("customer", uid, name, "registered", "ip " + p.get("_ip"));
        return "{\"ok\":true,\"role\":\"passenger\"}";
    }

    /** One login page for commuters, drivers and the admin: the account decides where they go. */
    static String login(Map<String, String> p) throws Exception {
        String phone = normPhone(p.get("phone"));
        String pw = p.get("password") == null ? "" : p.get("password");
        String key = "login:" + p.get("_ip") + ":" + phone;
        if (tooMany(key, 10, 600)) throw new Err(429, "Too many wrong attempts. Try again in 10 minutes.");
        long uid = -1; String salt = null, hash = null, name = null, role = null;
        if (phone != null && pw.length() <= 100) {
            synchronized (db) {
                try (PreparedStatement ps = db.prepareStatement("SELECT id,salt,hash,name,role FROM users WHERE phone=?")) {
                    ps.setString(1, phone);
                    try (ResultSet r = ps.executeQuery()) {
                        if (r.next()) { uid = r.getLong(1); salt = r.getString(2); hash = r.getString(3); name = r.getString(4); role = r.getString(5); }
                    }
                }
            }
        }
        // always do the hashing work so timing does not reveal whether the phone is registered
        byte[] saltBytes = salt != null ? Base64.getDecoder().decode(salt) : new byte[16];
        String attempt = hashPw(pw.length() <= 100 ? pw : "x", saltBytes);
        boolean ok = hash != null && MessageDigest.isEqual(hash.getBytes(StandardCharsets.UTF_8), attempt.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            record(key);
            log(role == null ? "customer" : role, role == null ? null : uid, role == null ? (phone == null ? "" : phone) : name,
                "login_failed", "ip " + p.get("_ip"));
            throw new Err(401, "Wrong phone number or password.");
        }
        p.put("_setcookie", newSession(uid));
        p.put("_cookie", cookieFor(role));
        log(role, uid, name, "login", "ip " + p.get("_ip"));
        return "{\"ok\":true,\"role\":\"" + role + "\"}";
    }

    static String logout(Map<String, String> p) throws Exception {
        String tok = p.get("_tok");
        if (tok != null && !tok.isEmpty()) {
            synchronized (db) {
                try (PreparedStatement ps = db.prepareStatement("DELETE FROM sessions WHERE token_hash=?")) {
                    ps.setString(1, sha256(tok)); ps.executeUpdate();
                }
            }
            if (p.get("_uid") != null) log(p.get("_urole"), Long.parseLong(p.get("_uid")), p.get("_uname"), "logout", "");
        }
        p.put("_setcookie", "");
        return "{\"ok\":true}";
    }

    static String me(Map<String, String> p) throws Exception {
        requireUser(p);
        return "{\"name\":\"" + esc(p.get("_uname")) + "\",\"phone\":\"" + esc(p.get("_uphone"))
             + "\",\"role\":\"" + p.get("_urole") + "\"}";
    }

    static void requireUser(Map<String, String> p) throws Err {
        if (p.get("_uid") == null) throw new Err(401, "Please log in.");
    }

    static void requireRole(Map<String, String> p, String role) throws Err {
        requireUser(p);
        if (!role.equals(p.get("_urole"))) throw new Err(403, "This needs a " + role + " account.");
    }

    // ---------- commuter side ----------

    static String newRequest(Map<String, String> p) throws Exception {
        requireRole(p, "passenger");
        long uid = Long.parseLong(p.get("_uid"));
        String rl = "req:" + uid;
        if (tooMany(rl, 5, 600)) throw new Err(429, "Too many requests. Try again in a few minutes.");
        record(rl);
        String dest = clean(p.get("dest"), 80);
        double lat = num(p.get("lat")), lng = num(p.get("lng"));
        String place = clean(p.get("place"), 100);
        int people = (int) num(p.get("people"));
        if (people < 1 || people > 15) throw new Err(400, "Passengers must be between 1 and 15.");
        boolean gps = !Double.isNaN(lat) && !Double.isNaN(lng) && Math.abs(lat) <= 90 && Math.abs(lng) <= 180 && !(lat == 0 && lng == 0);
        if (!gps) { lat = 0; lng = 0; }   // 0,0 means "no GPS"
        if (!gps && place.isEmpty()) throw new Err(400, "Tap 'Use my location' or type where you are.");
        long id;
        synchronized (db) {
            expire();
            try (PreparedStatement c = db.prepareStatement(
                "SELECT COUNT(*) FROM requests WHERE user_id=? AND status IN ('waiting','coming')")) {
                c.setLong(1, uid);
                try (ResultSet r = c.executeQuery()) { r.next(); if (r.getInt(1) > 0) throw new Err(409, "You already have an open request. Cancel it first."); }
            }
            try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO requests(name,phone,people,dest,lat,lng,created,user_id,place) VALUES(?,?,?,?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, p.get("_uname")); ps.setString(2, p.get("_uphone")); ps.setInt(3, people);
                ps.setString(4, dest); ps.setDouble(5, lat); ps.setDouble(6, lng);
                ps.setLong(7, now()); ps.setLong(8, uid); ps.setString(9, place);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); id = k.getLong(1); }
            }
        }
        log("customer", uid, p.get("_uname"), "request_created", "request #" + id + " for " + people + (people == 1 ? " person" : " people"));
        return "{\"id\":" + id + "}";
    }

    /** The commuter's open request, or a finished trip they have not reviewed yet (last 24 hours). */
    static String mine(Map<String, String> p) throws Exception {
        requireRole(p, "passenger");
        long uid = Long.parseLong(p.get("_uid"));
        synchronized (db) {
            expire();
            try (PreparedStatement ps = db.prepareStatement(
                "SELECT id FROM requests WHERE user_id=? AND status IN ('waiting','coming') ORDER BY id DESC LIMIT 1")) {
                ps.setLong(1, uid);
                try (ResultSet r = ps.executeQuery()) { if (r.next()) return "{\"id\":" + r.getLong(1) + "}"; }
            }
            try (PreparedStatement ps = db.prepareStatement(
                "SELECT r.id FROM requests r WHERE r.user_id=? AND r.status='picked_up' AND r.driver_id IS NOT NULL AND r.created>? "
                + "AND NOT EXISTS (SELECT 1 FROM reviews v WHERE v.request_id=r.id) ORDER BY r.id DESC LIMIT 1")) {
                ps.setLong(1, uid); ps.setLong(2, now() - 24 * 60 * 60);
                try (ResultSet r = ps.executeQuery()) { if (r.next()) return "{\"id\":" + r.getLong(1) + "}"; }
            }
        }
        return "{\"id\":null}";
    }

    static String status(Map<String, String> p) throws Exception {
        requireRole(p, "passenger");
        long id = (long) num(p.get("id"));
        synchronized (db) {
            expire();
            try (PreparedStatement ps = db.prepareStatement(
                "SELECT status, created, driver_name, driver_phone, eta_min FROM requests WHERE id=? AND user_id=?")) {
                ps.setLong(1, id); ps.setLong(2, Long.parseLong(p.get("_uid")));
                try (ResultSet r = ps.executeQuery()) {
                    if (!r.next()) throw new Err(404, "Request not found.");
                    String st = r.getString(1);
                    long created = r.getLong(2);
                    StringBuilder sb = new StringBuilder("{\"status\":\"").append(st).append('"');
                    if (st.equals("waiting")) {
                        int ahead = 0;
                        try (PreparedStatement q = db.prepareStatement(
                            "SELECT COUNT(*) FROM requests WHERE status='waiting' AND (created<? OR (created=? AND id<?))")) {
                            q.setLong(1, created); q.setLong(2, created); q.setLong(3, id);
                            try (ResultSet c = q.executeQuery()) { c.next(); ahead = c.getInt(1); }
                        }
                        sb.append(",\"ahead\":").append(ahead);
                    } else if (st.equals("coming")) {
                        int eta = r.getInt(5);
                        boolean noEta = r.wasNull();
                        sb.append(",\"driverName\":\"").append(esc(r.getString(3))).append('"')
                          .append(",\"driverPhone\":\"").append(esc(r.getString(4))).append('"')
                          .append(",\"eta\":").append(noEta ? "null" : String.valueOf(eta));
                    } else if (st.equals("picked_up")) {
                        String dn = r.getString(3);
                        boolean reviewed;
                        try (PreparedStatement q = db.prepareStatement("SELECT 1 FROM reviews WHERE request_id=?")) {
                            q.setLong(1, id);
                            try (ResultSet c = q.executeQuery()) { reviewed = c.next(); }
                        }
                        sb.append(",\"driverName\":\"").append(esc(dn)).append('"').append(",\"reviewed\":").append(reviewed);
                    }
                    return sb.append('}').toString();
                }
            }
        }
    }

    static String cancel(Map<String, String> p) throws Exception {
        requireRole(p, "passenger");
        long id = (long) num(p.get("id"));
        int n;
        synchronized (db) {
            try (PreparedStatement ps = db.prepareStatement(
                "UPDATE requests SET status='cancelled' WHERE id=? AND user_id=? AND status IN ('waiting','coming')")) {
                ps.setLong(1, id); ps.setLong(2, Long.parseLong(p.get("_uid")));
                n = ps.executeUpdate();
            }
        }
        if (n > 0) log("customer", Long.parseLong(p.get("_uid")), p.get("_uname"), "request_cancelled", "request #" + id);
        return "{\"ok\":true}";
    }

    /** Only the commuter who was picked up can review the driver. Reviews are visible to the admin only. */
    static String review(Map<String, String> p) throws Exception {
        requireRole(p, "passenger");
        long uid = Long.parseLong(p.get("_uid")), id = (long) num(p.get("id"));
        int stars = (int) num(p.get("stars"));
        String comment = clean(p.get("comment"), 300);
        if (stars < 1 || stars > 5) throw new Err(400, "Choose 1 to 5 stars.");
        synchronized (db) {
            long driverId; String driverName, status;
            try (PreparedStatement q = db.prepareStatement("SELECT status, driver_id, driver_name FROM requests WHERE id=? AND user_id=?")) {
                q.setLong(1, id); q.setLong(2, uid);
                try (ResultSet r = q.executeQuery()) {
                    if (!r.next()) throw new Err(404, "Trip not found.");
                    status = r.getString(1); driverId = r.getLong(2); driverName = r.getString(3);
                }
            }
            if (!"picked_up".equals(status)) throw new Err(409, "You can review a driver after you have been picked up.");
            if (driverId == 0) throw new Err(409, "This driver is no longer on the system.");
            try (PreparedStatement q = db.prepareStatement("SELECT 1 FROM reviews WHERE request_id=?")) {
                q.setLong(1, id);
                try (ResultSet r = q.executeQuery()) { if (r.next()) throw new Err(409, "You have already reviewed this trip."); }
            }
            try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO reviews(request_id,driver_id,user_id,driver_name,user_name,stars,comment,created) VALUES(?,?,?,?,?,?,?,?)")) {
                ps.setLong(1, id); ps.setLong(2, driverId); ps.setLong(3, uid);
                ps.setString(4, driverName); ps.setString(5, p.get("_uname"));
                ps.setInt(6, stars); ps.setString(7, comment); ps.setLong(8, now());
                ps.executeUpdate();
            }
        }
        log("customer", uid, p.get("_uname"), "review_added", "request #" + id + ", " + stars + (stars == 1 ? " star" : " stars"));
        return "{\"ok\":true}";
    }

    // ---------- driver side ----------

    static String waiting(Map<String, String> p) throws Exception {
        requireRole(p, "driver");
        long myId = Long.parseLong(p.get("_uid"));
        double dlat = num(p.get("lat")), dlng = num(p.get("lng"));
        boolean hasPos = !Double.isNaN(dlat) && !Double.isNaN(dlng);
        List<Req> open = new ArrayList<>(), taken = new ArrayList<>();
        synchronized (db) {
            expire();
            try (Statement s = db.createStatement();
                 ResultSet r = s.executeQuery("SELECT id,name,phone,people,dest,lat,lng,created,status,driver_id,driver_name,place "
                     + "FROM requests WHERE status IN ('waiting','coming') ORDER BY created")) {
                while (r.next()) {
                    double km = hasPos && hasGps(r.getDouble(6), r.getDouble(7))
                        ? haversine(dlat, dlng, r.getDouble(6), r.getDouble(7)) * ROAD_FACTOR : -1;
                    Req q = new Req(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4), r.getString(5),
                        r.getDouble(6), r.getDouble(7), r.getLong(8), km, r.getString(9), r.getLong(10), r.getString(11), r.getString(12));
                    (q.status().equals("waiting") ? open : taken).add(q);
                }
            }
        }
        open.sort(Comparator.<Req>comparingDouble(q -> q.km() < 0 ? Double.MAX_VALUE : q.km()));   // no-GPS requests last
        int people = 0;
        StringBuilder sb = new StringBuilder("{\"requests\":[");
        boolean first = true;
        for (List<Req> group : List.of(open, taken)) {
            for (Req q : group) {
                if (q.status().equals("waiting")) people += q.people();
                boolean mineOrOpen = q.status().equals("waiting") || q.driverId() == myId;
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"id\":").append(q.id())
                  .append(",\"status\":\"").append(q.status()).append('"')
                  .append(",\"name\":\"").append(esc(mineOrOpen ? q.name() : q.name().split(" ")[0])).append('"')
                  .append(",\"people\":").append(q.people())
                  .append(",\"dest\":\"").append(esc(q.dest())).append('"')
                  .append(",\"waitedMin\":").append((now() - q.created()) / 60);
                // phone and exact location only for open requests, or the ones this driver is fetching
                if (mineOrOpen) {
                    sb.append(",\"phone\":\"").append(esc(q.phone())).append('"')
                      .append(",\"place\":\"").append(esc(q.place())).append('"')
                      .append(",\"hasGps\":").append(hasGps(q.lat(), q.lng()));
                    if (hasGps(q.lat(), q.lng())) sb.append(",\"lat\":").append(q.lat()).append(",\"lng\":").append(q.lng());
                }
                if (hasPos && q.km() >= 0) sb.append(",\"km\":").append(String.format(Locale.ROOT, "%.1f", q.km()))
                                             .append(",\"minutes\":").append((int) Math.ceil(q.km() / AVG_SPEED_KMH * 60));
                if (q.status().equals("coming"))
                    sb.append(",\"driverName\":\"").append(esc(q.driverName())).append('"')
                      .append(",\"mine\":").append(q.driverId() == myId);
                sb.append('}');
            }
        }
        return sb.append("],\"requestCount\":").append(open.size())
                 .append(",\"peopleCount\":").append(people)
                 .append(",\"comingCount\":").append(taken.size()).append('}').toString();
    }

    /** Driver taps "I'm on my way". First driver wins; the commuter sees it on their page. */
    static String coming(Map<String, String> p) throws Exception {
        requireRole(p, "driver");
        long uid = Long.parseLong(p.get("_uid")), id = (long) num(p.get("id"));
        double dlat = num(p.get("lat")), dlng = num(p.get("lng"));
        synchronized (db) {
            expire();
            String pname; Integer eta = null;
            try (PreparedStatement ps = db.prepareStatement("SELECT name,lat,lng FROM requests WHERE id=? AND status='waiting'")) {
                ps.setLong(1, id);
                try (ResultSet r = ps.executeQuery()) {
                    if (!r.next()) throw new Err(409, "That passenger is no longer waiting, or another driver is already on the way.");
                    pname = r.getString(1);
                    if (!Double.isNaN(dlat) && !Double.isNaN(dlng) && hasGps(r.getDouble(2), r.getDouble(3)))
                        eta = (int) Math.ceil(haversine(dlat, dlng, r.getDouble(2), r.getDouble(3)) * ROAD_FACTOR / AVG_SPEED_KMH * 60);
                }
            }
            try (PreparedStatement ps = db.prepareStatement(
                "UPDATE requests SET status='coming', driver_id=?, driver_name=?, driver_phone=?, coming_at=?, eta_min=? "
                + "WHERE id=? AND status='waiting'")) {
                ps.setLong(1, uid); ps.setString(2, p.get("_uname")); ps.setString(3, p.get("_uphone"));
                ps.setLong(4, now());
                if (eta == null) ps.setNull(5, Types.INTEGER); else ps.setInt(5, eta);
                ps.setLong(6, id);
                ps.executeUpdate();
            }
            log("driver", uid, p.get("_uname"), "on_the_way",
                "request #" + id + " (" + pname + ")" + (eta != null ? ", about " + eta + " min" : ""));
        }
        return "{\"ok\":true}";
    }

    static String pickup(Map<String, String> p) throws Exception {
        requireRole(p, "driver");
        return finishTrip(p, "picked_up", "picked_up");
    }

    static String release(Map<String, String> p) throws Exception {
        requireRole(p, "driver");
        return finishTrip(p, "waiting", "released");
    }

    /** Only the driver who is on the way can mark the passenger picked up, or hand them back to the queue. */
    static String finishTrip(Map<String, String> p, String newStatus, String logAction) throws Exception {
        long uid = Long.parseLong(p.get("_uid")), id = (long) num(p.get("id"));
        int n;
        synchronized (db) {
            String sql = newStatus.equals("waiting")
                ? "UPDATE requests SET status='waiting', driver_id=NULL, driver_name=NULL, driver_phone=NULL, coming_at=NULL, eta_min=NULL "
                  + "WHERE id=? AND driver_id=? AND status='coming'"
                : "UPDATE requests SET status=? WHERE id=? AND driver_id=? AND status='coming'";
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                int i = 1;
                if (!newStatus.equals("waiting")) ps.setString(i++, newStatus);
                ps.setLong(i++, id); ps.setLong(i, uid);
                n = ps.executeUpdate();
            }
        }
        if (n == 0) throw new Err(409, "That request is not assigned to you.");
        log("driver", uid, p.get("_uname"), logAction, "request #" + id);
        return "{\"ok\":true}";
    }

    // ---------- admin side ----------

    static String adminData(Map<String, String> p) throws Exception {
        requireRole(p, "admin");
        StringBuilder sb = new StringBuilder("{");
        synchronized (db) {
            expire();
            try (Statement s = db.createStatement()) {
                sb.append("\"stats\":{");
                sb.append("\"customers\":").append(count(s, "SELECT COUNT(*) FROM users WHERE role='passenger'"));
                sb.append(",\"drivers\":").append(count(s, "SELECT COUNT(*) FROM users WHERE role='driver'"));
                sb.append(",\"waiting\":").append(count(s, "SELECT COUNT(*) FROM requests WHERE status='waiting'"));
                sb.append(",\"coming\":").append(count(s, "SELECT COUNT(*) FROM requests WHERE status='coming'"));
                sb.append(",\"pickedUp\":").append(count(s, "SELECT COUNT(*) FROM requests WHERE status='picked_up'"));
                sb.append("},\"customers\":[");
                try (ResultSet r = s.executeQuery("SELECT u.id,u.name,u.phone,u.created,"
                    + "(SELECT COUNT(*) FROM requests q WHERE q.user_id=u.id) FROM users u "
                    + "WHERE u.role='passenger' ORDER BY u.created DESC LIMIT 500")) {
                    boolean f = true;
                    while (r.next()) {
                        if (!f) sb.append(','); f = false;
                        sb.append("{\"id\":").append(r.getLong(1)).append(",\"name\":\"").append(esc(r.getString(2)))
                          .append("\",\"phone\":\"").append(esc(r.getString(3)))
                          .append("\",\"created\":").append(r.getLong(4)).append(",\"count\":").append(r.getInt(5)).append('}');
                    }
                }
                sb.append("],\"drivers\":[");
                try (ResultSet r = s.executeQuery("SELECT u.id,u.name,u.phone,u.created,"
                    + "(SELECT COUNT(*) FROM requests q WHERE q.driver_id=u.id AND q.status='picked_up'),"
                    + "(SELECT COUNT(*) FROM reviews v WHERE v.driver_id=u.id),"
                    + "(SELECT AVG(v.stars) FROM reviews v WHERE v.driver_id=u.id) FROM users u "
                    + "WHERE u.role='driver' ORDER BY u.created DESC LIMIT 500")) {
                    boolean f = true;
                    while (r.next()) {
                        if (!f) sb.append(','); f = false;
                        double avg = r.getDouble(7);
                        boolean noAvg = r.wasNull();
                        sb.append("{\"id\":").append(r.getLong(1)).append(",\"name\":\"").append(esc(r.getString(2)))
                          .append("\",\"phone\":\"").append(esc(r.getString(3)))
                          .append("\",\"created\":").append(r.getLong(4)).append(",\"count\":").append(r.getInt(5))
                          .append(",\"reviews\":").append(r.getInt(6))
                          .append(",\"avg\":").append(noAvg ? "null" : String.format(Locale.ROOT, "%.1f", avg)).append('}');
                    }
                }
                sb.append("],\"reviews\":[");
                try (ResultSet r = s.executeQuery("SELECT created,driver_name,user_name,stars,comment FROM reviews ORDER BY id DESC LIMIT 300")) {
                    boolean f = true;
                    while (r.next()) {
                        if (!f) sb.append(','); f = false;
                        sb.append("{\"ts\":").append(r.getLong(1)).append(",\"driver\":\"").append(esc(r.getString(2)))
                          .append("\",\"customer\":\"").append(esc(r.getString(3))).append("\",\"stars\":").append(r.getInt(4))
                          .append(",\"comment\":\"").append(esc(r.getString(5))).append("\"}");
                    }
                }
                sb.append("],\"customerLogs\":").append(logs("customer"));
                sb.append(",\"driverLogs\":").append(logs("driver")).append('}');
            }
        }
        return sb.toString();
    }

    /** The admin (Taxi Association) adds drivers. They log in on the normal login page. */
    static String adminAddDriver(Map<String, String> p) throws Exception {
        requireRole(p, "admin");
        String name = clean(p.get("name"), 60);
        String phone = normPhone(p.get("phone"));
        String pw = p.get("password") == null ? "" : p.get("password");
        if (name.isEmpty()) throw new Err(400, "Enter the driver's name.");
        if (phone == null) throw new Err(400, "Enter a valid phone number.");
        if (pw.length() < 8 || pw.length() > 100) throw new Err(400, "The password must be 8 to 100 characters.");
        long id = insertUser(name, phone, pw, "driver");
        log("driver", id, name, "added_by_admin", "by admin");
        return "{\"ok\":true}";
    }

    static String adminReset(Map<String, String> p) throws Exception {
        requireRole(p, "admin");
        long id = (long) num(p.get("id"));
        String pw = p.get("newpassword") == null ? "" : p.get("newpassword");
        if (pw.length() < 8 || pw.length() > 100) throw new Err(400, "The new password must be 8 to 100 characters.");
        String[] who = findUser(id);
        setPassword(id, pw);
        log(who[1], id, who[0], "admin_reset_password", "by admin");
        return "{\"ok\":true}";
    }

    /** Admin removes a customer or driver. Their personal details are wiped from old requests. */
    static String adminRemove(Map<String, String> p) throws Exception {
        requireRole(p, "admin");
        long id = (long) num(p.get("id"));
        String[] who = findUser(id);
        synchronized (db) {
            String[] steps = who[1].equals("driver")
                ? new String[] {   // passengers this driver was fetching go back to the queue
                    "UPDATE requests SET status='waiting', driver_id=NULL, driver_name=NULL, driver_phone=NULL, coming_at=NULL, eta_min=NULL WHERE driver_id=? AND status='coming'",
                    "UPDATE requests SET driver_id=NULL, driver_name='Removed driver', driver_phone='' WHERE driver_id=?",
                    "UPDATE reviews SET driver_id=NULL, driver_name='Removed driver' WHERE driver_id=?" }
                : new String[] {
                    "UPDATE requests SET status='cancelled' WHERE user_id=? AND status IN ('waiting','coming')",
                    "UPDATE requests SET user_id=NULL, name='Removed customer', phone='', place='' WHERE user_id=?",
                    "UPDATE reviews SET user_id=NULL, user_name='Removed customer' WHERE user_id=?" };
            for (String sql : steps)
                try (PreparedStatement ps = db.prepareStatement(sql)) { ps.setLong(1, id); ps.executeUpdate(); }
            try (PreparedStatement ps = db.prepareStatement("DELETE FROM sessions WHERE user_id=?")) { ps.setLong(1, id); ps.executeUpdate(); }
            try (PreparedStatement ps = db.prepareStatement("DELETE FROM users WHERE id=?")) { ps.setLong(1, id); ps.executeUpdate(); }
        }
        log(who[1], null, who[0], "admin_removed", "by admin");
        return "{\"ok\":true}";
    }

    /** {name, role} of a customer or driver; the admin account itself can never be changed here. */
    static String[] findUser(long id) throws Exception {
        synchronized (db) {
            try (PreparedStatement q = db.prepareStatement("SELECT name,role FROM users WHERE id=?")) {
                q.setLong(1, id);
                try (ResultSet r = q.executeQuery()) {
                    if (!r.next()) throw new Err(404, "User not found.");
                    if (r.getString(2).equals("admin")) throw new Err(403, "The admin account cannot be changed here.");
                    return new String[] { r.getString(1), r.getString(2) };
                }
            }
        }
    }

    static int count(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) { r.next(); return r.getInt(1); }
    }

    static String logs(String actor) throws SQLException {
        StringBuilder sb = new StringBuilder("[");
        try (PreparedStatement ps = db.prepareStatement(
            "SELECT ts,actor_name,action,detail FROM logs WHERE actor_type=? ORDER BY id DESC LIMIT 200")) {
            ps.setString(1, actor);
            try (ResultSet r = ps.executeQuery()) {
                boolean f = true;
                while (r.next()) {
                    if (!f) sb.append(','); f = false;
                    sb.append("{\"ts\":").append(r.getLong(1)).append(",\"who\":\"").append(esc(r.getString(2)))
                      .append("\",\"action\":\"").append(esc(r.getString(3))).append("\",\"detail\":\"").append(esc(r.getString(4))).append("\"}");
                }
            }
        }
        return sb.append(']').toString();
    }

    // ---------- helpers ----------

    static void log(String actor, Long id, String name, String action, String detail) {
        try {
            synchronized (db) {
                try (PreparedStatement ps = db.prepareStatement(
                    "INSERT INTO logs(ts,actor_type,actor_id,actor_name,action,detail) VALUES(?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, now()); ps.setString(2, actor.equals("passenger") ? "customer" : actor);
                    if (id == null) ps.setNull(3, Types.INTEGER); else ps.setLong(3, id);
                    ps.setString(4, clean(name, 60)); ps.setString(5, action); ps.setString(6, clean(detail, 200));
                    ps.executeUpdate();
                    try (ResultSet k = ps.getGeneratedKeys()) {
                        if (k.next() && k.getLong(1) % 200 == 0) {      // keep roughly the last 5000 log lines
                            try (PreparedStatement d = db.prepareStatement("DELETE FROM logs WHERE id<?")) {
                                d.setLong(1, k.getLong(1) - 5000); d.executeUpdate();
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) { e.printStackTrace(); }
    }

    static void expire() throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
            "UPDATE requests SET status='expired' WHERE status='waiting' AND created<?")) {
            ps.setLong(1, now() - EXPIRE_SECONDS); ps.executeUpdate();
        }
        try (PreparedStatement ps = db.prepareStatement(
            "UPDATE requests SET status='expired' WHERE status='coming' AND coming_at<?")) {
            ps.setLong(1, now() - EXPIRE_SECONDS); ps.executeUpdate();
        }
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
                "SELECT u.id,u.name,u.phone,u.role FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.token_hash=? AND s.expires>?")) {
                ps.setString(1, sha256(tok)); ps.setLong(2, now());
                try (ResultSet r = ps.executeQuery()) {
                    if (r.next()) {
                        p.put("_uid", String.valueOf(r.getLong(1)));
                        p.put("_uname", r.getString(2));
                        p.put("_uphone", r.getString(3));
                        p.put("_urole", r.getString(4));
                    }
                }
            }
        }
    }

    // Commuters, drivers and the admin each get their own login cookie, so one browser can hold
    // a commuter tab, a driver tab and an admin tab at the same time without them replacing each other.
    static String cookieFor(String role) {
        return role.equals("driver") ? "session_d" : role.equals("admin") ? "session_a" : "session_p";
    }

    static String contextRole(String path, Map<String, String> p) {
        if (path.startsWith("/api/admin/")) return "admin";
        if (path.equals("/api/waiting") || path.equals("/api/coming") || path.equals("/api/pickup") || path.equals("/api/release")) return "driver";
        String r = p.get("role");                       // sent by the pages for /api/me and /api/logout
        return "driver".equals(r) || "admin".equals(r) ? r : "passenger";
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

    static boolean hasGps(double lat, double lng) { return !(lat == 0 && lng == 0); }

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
            String ctx = contextRole(ex.getRequestURI().getPath(), p);
            String cname = cookieFor(ctx);
            String tok = cookie(ex, cname);
            p.put("_tok", tok == null ? "" : tok);
            loadUser(p, tok);
            if (p.get("_urole") != null && !ctx.equals(p.get("_urole"))) {   // cookie does not belong to this side
                p.remove("_uid"); p.remove("_uname"); p.remove("_uphone"); p.remove("_urole");
            }
            try {
                body = h.run(p);
            } finally {
                String sc = p.get("_setcookie");
                if (sc != null) {
                    String cn = p.getOrDefault("_cookie", cname);
                    boolean https = "https".equalsIgnoreCase(ex.getRequestHeaders().getFirst("X-Forwarded-Proto"));
                    ex.getResponseHeaders().add("Set-Cookie", cn + "=" + sc + "; Path=/; HttpOnly; SameSite=Lax; Max-Age="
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
        if (path.equals("/admin")) path = "/admin.html";
        if (path.equals("/privacy")) path = "/privacy.html";
        Path base = Paths.get("public").toAbsolutePath().normalize();
        Path f = base.resolve("." + path).normalize();
        if (!f.startsWith(base) || !Files.isRegularFile(f)) {
            send(ex, 404, "text/plain; charset=utf-8", "Not found".getBytes()); return;
        }
        String n = f.getFileName().toString();
        String type = n.endsWith(".html") ? "text/html; charset=utf-8"
                    : n.endsWith(".css") ? "text/css; charset=utf-8"
                    : n.endsWith(".js") ? "text/javascript; charset=utf-8"
                    : n.endsWith(".svg") ? "image/svg+xml"
                    : n.endsWith(".png") ? "image/png"
                    : n.endsWith(".webmanifest") ? "application/manifest+json" : "application/octet-stream";
        if (n.endsWith(".svg") || n.endsWith(".png")) ex.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
        send(ex, 200, type, Files.readAllBytes(f));
    }

    static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        if (!ex.getResponseHeaders().containsKey("Cache-Control")) ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}