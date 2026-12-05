import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.awt.Desktop;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class Main {
    private static final int PORT = 8080;
    private static final String DB_URL = "jdbc:postgresql://localhost:5433/hospital_db";
    private static final String DB_USER = "postgres";
    private static final String[] DB_PASSWORDS = {"postgres", "1234", "12345", "123456", "admin", "root", ""};

    private static final Map<String, SessionUser> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> LOGIN_ATTEMPTS = new ConcurrentHashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();

    private record SessionUser(long userId, String username, String role, Long patientId, String fullName, String csrfToken) {}

    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        try (Connection conn = getDbConnection()) {
            ensureDatabaseReady(conn);
            System.out.println("PostgreSQL connected: hospital_db (MedCore Clinic v6)");
        } catch (Exception e) {
            System.err.println("Database check warning: " + e.getMessage());
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", Main::handleRoot);
        server.createContext("/login", Main::handleLogin);
        server.createContext("/register", Main::handleRegister);
        server.createContext("/logout", Main::handleLogout);
        server.createContext("/patients/add", Main::handleAddPatient);
        server.createContext("/appointments/add", Main::handleAddAppointment);
        server.createContext("/appointments/status", Main::handleUpdateAppointmentStatus);
        server.createContext("/payments/add", Main::handleAddPayment);
        server.setExecutor(null);
        server.start();

        String url = "http://localhost:" + PORT;
        System.out.println("MedCore Clinic running at " + url);
        openBrowser(url);
    }

    private static Connection getDbConnection() throws SQLException {
        String envPass = System.getenv("DB_PASSWORD");
        if (envPass != null) {
            return DriverManager.getConnection(DB_URL, DB_USER, envPass);
        }
        SQLException lastEx = null;
        for (String pass : DB_PASSWORDS) {
            try {
                return DriverManager.getConnection(DB_URL, DB_USER, pass);
            } catch (SQLException ex) {
                lastEx = ex;
            }
        }
        throw lastEx != null ? lastEx : new SQLException("Unable to connect to hospital_db");
    }

    private static String sha256(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(("medcore_salt_2026:" + raw).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String newToken() {
        byte[] buf = new byte[24];
        RANDOM.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private static void ensureDatabaseReady(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS departments (
                        department_id SERIAL PRIMARY KEY,
                        department_name VARCHAR(120) NOT NULL UNIQUE,
                        floor_number INT DEFAULT 1
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS specializations (
                        specialization_id SERIAL PRIMARY KEY,
                        specialization_name VARCHAR(120) NOT NULL UNIQUE
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS doctors (
                        doctor_id SERIAL PRIMARY KEY,
                        department_id INT REFERENCES departments(department_id),
                        specialization_id INT REFERENCES specializations(specialization_id),
                        first_name VARCHAR(60) NOT NULL,
                        last_name VARCHAR(60) NOT NULL,
                        experience_years INT DEFAULT 5,
                        consultation_fee NUMERIC(12,2) DEFAULT 8000.00,
                        is_active BOOLEAN DEFAULT TRUE
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS patients (
                        patient_id SERIAL PRIMARY KEY,
                        first_name VARCHAR(60) NOT NULL,
                        last_name VARCHAR(60) NOT NULL,
                        iin VARCHAR(12) UNIQUE NOT NULL,
                        birth_date DATE NOT NULL,
                        gender VARCHAR(10) NOT NULL,
                        phone VARCHAR(30) NOT NULL,
                        city VARCHAR(60) DEFAULT 'Almaty'
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS appointments (
                        appointment_id SERIAL PRIMARY KEY,
                        patient_id INT REFERENCES patients(patient_id),
                        doctor_id INT REFERENCES doctors(doctor_id),
                        appointment_at TIMESTAMP NOT NULL,
                        status VARCHAR(20) DEFAULT 'scheduled',
                        visit_type VARCHAR(30) DEFAULT 'outpatient',
                        chief_complaint TEXT
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS payments (
                        payment_id SERIAL PRIMARY KEY,
                        appointment_id INT REFERENCES appointments(appointment_id),
                        patient_id INT REFERENCES patients(patient_id),
                        total_amount NUMERIC(12,2) DEFAULT 0,
                        insurance_covered NUMERIC(12,2) DEFAULT 0,
                        patient_paid NUMERIC(12,2) DEFAULT 0,
                        payment_method VARCHAR(20) DEFAULT 'card',
                        payment_status VARCHAR(20) DEFAULT 'paid'
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS app_users (
                        user_id SERIAL PRIMARY KEY,
                        username VARCHAR(60) NOT NULL UNIQUE,
                        password_hash VARCHAR(128) NOT NULL,
                        role VARCHAR(20) NOT NULL CHECK (role IN ('director', 'patient')),
                        patient_id INT REFERENCES patients(patient_id) ON DELETE SET NULL,
                        full_name VARCHAR(120) NOT NULL,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
        }

        String upsertDirector = """
                INSERT INTO app_users (username, password_hash, role, patient_id, full_name)
                VALUES ('admin', ?, 'director', NULL, 'Главный директор клиники')
                ON CONFLICT (username) DO UPDATE
                SET password_hash = EXCLUDED.password_hash, role = 'director'
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsertDirector)) {
            ps.setString(1, sha256("1234"));
            ps.executeUpdate();
        }
    }

    private static void openBrowser(String url) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
                return;
            }
        } catch (Exception ignored) {
        }
        try {
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("win")) {
                new ProcessBuilder("cmd", "/c", "start", url).start();
            } else if (os.contains("mac")) {
                new ProcessBuilder("open", url).start();
            } else {
                new ProcessBuilder("xdg-open", url).start();
            }
        } catch (Exception ignored) {
        }
    }

    private static SessionUser getSession(HttpExchange exchange) {
        List<String> cookies = exchange.getRequestHeaders().get("Cookie");
        if (cookies == null) return null;
        for (String header : cookies) {
            for (String part : header.split(";")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && "MEDCORE_SID".equals(kv[0])) {
                    return SESSIONS.get(kv[1]);
                }
            }
        }
        return null;
    }

    private static boolean isValidCsrf(SessionUser user, Map<String, String> form) {
        return user != null && user.csrfToken().equals(form.getOrDefault("csrf_token", ""));
    }

    private static void handleRoot(HttpExchange exchange) throws IOException {
        SessionUser user = getSession(exchange);
        if (user == null) {
            renderAuthPage(exchange);
            return;
        }
        if ("director".equals(user.role())) {
            renderDirectorDashboard(exchange, user);
        } else {
            renderPatientPortal(exchange, user);
        }
    }

    private static void handleLogin(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            redirect(exchange, "/");
            return;
        }
        Map<String, String> form = parseForm(readBody(exchange));
        String username = form.getOrDefault("username", "").trim().toLowerCase();
        String password = form.getOrDefault("password", "");

        int fails = LOGIN_ATTEMPTS.getOrDefault(username, 0);
        if (fails >= 5) {
            redirect(exchange, "/?err=" + urlEncode("Слишком много неудачных попыток входа. Попробуйте позже."));
            return;
        }

        try (Connection conn = getDbConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT user_id, username, password_hash, role, patient_id, full_name FROM app_users WHERE LOWER(username) = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getString("password_hash").equals(sha256(password))) {
                    LOGIN_ATTEMPTS.remove(username);
                    long uid = rs.getLong("user_id");
                    String uname = rs.getString("username");
                    String role = rs.getString("role");
                    long pidRaw = rs.getLong("patient_id");
                    Long pid = rs.wasNull() ? null : pidRaw;
                    String fullName = rs.getString("full_name");

                    String sid = newToken();
                    SESSIONS.put(sid, new SessionUser(uid, uname, role, pid, fullName, newToken()));
                    exchange.getResponseHeaders().add("Set-Cookie", "MEDCORE_SID=" + sid + "; Path=/; HttpOnly; SameSite=Lax");
                    redirect(exchange, "/?page=home&msg=" + urlEncode("Добро пожаловать, " + fullName + "!"));
                    return;
                }
            }
        } catch (Exception e) {
            redirect(exchange, "/?err=" + urlEncode("Ошибка входа: " + e.getMessage()));
            return;
        }

        LOGIN_ATTEMPTS.put(username, fails + 1);
        redirect(exchange, "/?err=" + urlEncode("Неверный логин или пароль (попытка " + (fails + 1) + " из 5)"));
    }

    private static void handleRegister(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            redirect(exchange, "/");
            return;
        }
        Map<String, String> form = parseForm(readBody(exchange));
        String lastName = form.getOrDefault("last_name", "").trim();
        String firstName = form.getOrDefault("first_name", "").trim();
        String iin = form.getOrDefault("iin", "").trim();
        String birthDateStr = form.getOrDefault("birth_date", "").trim();
        String gender = form.getOrDefault("gender", "Male").trim();
        String phone = form.getOrDefault("phone", "").trim();
        String city = form.getOrDefault("city", "Almaty").trim();
        String username = form.getOrDefault("username", "").trim().toLowerCase();
        String password = form.getOrDefault("password", "");

        if (!iin.matches("[0-9]{12}")) {
            redirect(exchange, "/?tab=reg&err=" + urlEncode("ИИН должен состоять ровно из 12 цифр"));
            return;
        }
        if (username.length() < 3 || password.length() < 4) {
            redirect(exchange, "/?tab=reg&err=" + urlEncode("Логин минимум 3 символа, пароль минимум 4 символа"));
            return;
        }
        if ("admin".equals(username)) {
            redirect(exchange, "/?tab=reg&err=" + urlEncode("Логин admin зарезервирован для директора"));
            return;
        }

        try (Connection conn = getDbConnection()) {
            conn.setAutoCommit(false);
            try {
                long patientId = 0;
                try (PreparedStatement checkPat = conn.prepareStatement("SELECT patient_id FROM patients WHERE iin = ?")) {
                    checkPat.setString(1, iin);
                    try (ResultSet rs = checkPat.executeQuery()) {
                        if (rs.next()) patientId = rs.getLong(1);
                    }
                }

                if (patientId == 0) {
                    String insPat = "INSERT INTO patients (first_name, last_name, iin, birth_date, gender, phone, city) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING patient_id";
                    try (PreparedStatement ps = conn.prepareStatement(insPat)) {
                        ps.setString(1, firstName);
                        ps.setString(2, lastName);
                        ps.setString(3, iin);
                        ps.setDate(4, Date.valueOf(birthDateStr));
                        ps.setString(5, gender);
                        ps.setString(6, phone);
                        ps.setString(7, city.isEmpty() ? "Almaty" : city);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) patientId = rs.getLong(1);
                        }
                    }
                }

                String fullName = lastName + " " + firstName;
                String insUser = "INSERT INTO app_users (username, password_hash, role, patient_id, full_name) VALUES (?, ?, 'patient', ?, ?) RETURNING user_id";
                long newUserId;
                try (PreparedStatement ps = conn.prepareStatement(insUser)) {
                    ps.setString(1, username);
                    ps.setString(2, sha256(password));
                    ps.setLong(3, patientId);
                    ps.setString(4, fullName);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        newUserId = rs.getLong(1);
                    }
                }

                conn.commit();
                String sid = newToken();
                SESSIONS.put(sid, new SessionUser(newUserId, username, "patient", patientId, fullName, newToken()));
                exchange.getResponseHeaders().add("Set-Cookie", "MEDCORE_SID=" + sid + "; Path=/; HttpOnly; SameSite=Lax");
                redirect(exchange, "/?page=home&msg=" + urlEncode("Аккаунт создан! Добро пожаловать в MedCore Clinic."));
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (Exception e) {
            redirect(exchange, "/?tab=reg&err=" + urlEncode("Ошибка регистрации: " + e.getMessage()));
        }
    }

    private static void handleLogout(HttpExchange exchange) throws IOException {
        List<String> cookies = exchange.getRequestHeaders().get("Cookie");
        if (cookies != null) {
            for (String header : cookies) {
                for (String part : header.split(";")) {
                    String[] kv = part.trim().split("=", 2);
                    if (kv.length == 2 && "MEDCORE_SID".equals(kv[0])) SESSIONS.remove(kv[1]);
                }
            }
        }
        exchange.getResponseHeaders().add("Set-Cookie", "MEDCORE_SID=deleted; Path=/; Max-Age=0; HttpOnly");
        redirect(exchange, "/");
    }

    private static String sharedNeonCss() {
        return """
                :root {
                    --bg-deep: #04091a;
                    --bg-mid: #08132d;
                    --glass: rgba(13, 25, 56, 0.78);
                    --glass-strong: rgba(10, 20, 46, 0.92);
                    --glass-soft: rgba(255, 255, 255, 0.04);
                    --border: rgba(56, 139, 255, 0.24);
                    --border-glow: rgba(56, 189, 248, 0.55);
                    --ink: #f1f5f9;
                    --muted: #94a3b8;
                    --neon-blue: #2563eb;
                    --neon-cyan: #0ea5e9;
                    --neon-sky: #38bdf8;
                    --ok: #10b981;
                    --warn: #f59e0b;
                    --bad: #ef4444;
                    --shadow-neon: 0 12px 38px rgba(2, 8, 28, 0.65), inset 0 1px 0 rgba(255, 255, 255, 0.08);
                }
                body.light-mode {
                    --bg-deep: #eef4fc;
                    --bg-mid: #dce8fa;
                    --glass: rgba(255, 255, 255, 0.9);
                    --glass-strong: rgba(255, 255, 255, 0.97);
                    --glass-soft: rgba(15, 23, 42, 0.04);
                    --border: rgba(29, 78, 216, 0.18);
                    --border-glow: rgba(29, 78, 216, 0.45);
                    --ink: #0f172a;
                    --muted: #475569;
                    --shadow-neon: 0 10px 30px rgba(15, 23, 42, 0.08);
                }
                * { box-sizing: border-box; }
                body {
                    margin: 0;
                    font-family: 'Inter', -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Arial, sans-serif;
                    color: var(--ink);
                    background:
                        radial-gradient(circle at 12% 15%, rgba(37, 99, 235, 0.28), transparent 42%),
                        radial-gradient(circle at 88% 20%, rgba(14, 165, 233, 0.22), transparent 40%),
                        radial-gradient(circle at 55% 92%, rgba(29, 78, 216, 0.24), transparent 48%),
                        linear-gradient(145deg, var(--bg-deep), var(--bg-mid));
                    min-height: 100vh;
                    overflow-x: hidden;
                    transition: background 0.35s ease, color 0.25s ease;
                }
                @keyframes fadeSlideUp {
                    from { opacity: 0; transform: translateY(12px); }
                    to { opacity: 1; transform: translateY(0); }
                }
                @keyframes pulseGlow {
                    0%, 100% { box-shadow: 0 0 18px rgba(14, 165, 233, 0.45); }
                    50% { box-shadow: 0 0 30px rgba(56, 189, 248, 0.8); }
                }
                @keyframes ecgBeat {
                    0%, 100% { transform: scale(1); }
                    50% { transform: scale(1.06); }
                }
                .app-layout {
                    display: grid;
                    grid-template-columns: 255px 1fr;
                    min-height: 100vh;
                    transition: grid-template-columns 0.3s cubic-bezier(0.4, 0, 0.2, 1);
                }
                .app-layout.collapsed { grid-template-columns: 82px 1fr; }
                @media (max-width: 980px) {
                    .app-layout { grid-template-columns: 1fr; }
                    .sidebar { position: static !important; height: auto !important; }
                }
                .sidebar {
                    position: sticky;
                    top: 0;
                    height: 100vh;
                    background: var(--glass-strong);
                    backdrop-filter: blur(18px);
                    border-right: 1px solid var(--border);
                    padding: 20px 15px;
                    display: flex;
                    flex-direction: column;
                    justify-content: space-between;
                    z-index: 20;
                }
                .brand-wrap {
                    display: flex;
                    align-items: center;
                    justify-content: space-between;
                    gap: 10px;
                    padding: 4px 6px 18px;
                    border-bottom: 1px solid var(--border);
                }
                .brand-left { display: flex; align-items: center; gap: 12px; }
                .neon-cross {
                    width: 42px;
                    height: 42px;
                    border-radius: 13px;
                    background: linear-gradient(135deg, #2563eb, #06b6d4);
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    color: #fff;
                    font-weight: 900;
                    font-size: 20px;
                    flex-shrink: 0;
                    animation: pulseGlow 3.2s infinite ease-in-out;
                }
                .brand-title { font-size: 16px; font-weight: 800; line-height: 1.15; }
                .brand-title span { color: var(--neon-sky); display: block; font-size: 13px; font-weight: 600; }
                .app-layout.collapsed .brand-title,
                .app-layout.collapsed .nav-text { display: none; }
                .collapse-btn {
                    background: var(--glass-soft);
                    border: 1px solid var(--border);
                    color: var(--ink);
                    width: 30px;
                    height: 30px;
                    border-radius: 8px;
                    cursor: pointer;
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    padding: 0;
                }
                .side-nav {
                    display: flex;
                    flex-direction: column;
                    gap: 6px;
                    margin-top: 16px;
                }
                .side-link {
                    display: flex;
                    align-items: center;
                    gap: 12px;
                    padding: 11px 14px;
                    border-radius: 12px;
                    color: var(--muted);
                    text-decoration: none;
                    font-size: 13.5px;
                    font-weight: 600;
                    border: 1px solid transparent;
                    transition: all 0.2s ease;
                    cursor: pointer;
                    background: transparent;
                    width: 100%;
                    text-align: left;
                }
                .side-link:hover, .side-link.active {
                    color: #fff;
                    background: linear-gradient(90deg, rgba(37, 99, 235, 0.88), rgba(14, 165, 233, 0.6));
                    border-color: var(--border-glow);
                    box-shadow: 0 6px 20px rgba(37, 99, 235, 0.35);
                }
                body.light-mode .side-link:hover, body.light-mode .side-link.active { color: #fff; }
                .side-icon { font-size: 16px; width: 22px; text-align: center; flex-shrink: 0; }
                .side-bottom {
                    border-top: 1px solid var(--border);
                    padding-top: 14px;
                    display: flex;
                    flex-direction: column;
                    gap: 8px;
                }
                .main-area {
                    padding: 20px 28px 52px;
                    max-width: 1420px;
                    width: 100%;
                    margin: 0 auto;
                }
                .topbar {
                    display: flex;
                    align-items: center;
                    justify-content: space-between;
                    gap: 14px;
                    flex-wrap: wrap;
                    background: var(--glass);
                    backdrop-filter: blur(14px);
                    border: 1px solid var(--border);
                    border-radius: 16px;
                    padding: 10px 16px;
                    margin-bottom: 20px;
                    box-shadow: var(--shadow-neon);
                }
                .top-search {
                    flex: 1 1 280px;
                    max-width: 420px;
                    display: flex;
                    align-items: center;
                    gap: 8px;
                    background: var(--glass-soft);
                    border: 1px solid var(--border);
                    border-radius: 11px;
                    padding: 2px 10px;
                }
                .top-search input {
                    background: transparent !important;
                    border: none !important;
                    box-shadow: none !important;
                    color: var(--ink);
                    padding: 7px 6px;
                    font-size: 13px;
                    width: 100%;
                    outline: none;
                }
                .top-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
                .top-user-pill {
                    display: inline-flex;
                    align-items: center;
                    gap: 9px;
                    text-decoration: none;
                    color: var(--ink);
                    background: rgba(37, 99, 235, 0.22);
                    border: 1px solid var(--border-glow);
                    padding: 6px 14px 6px 8px;
                    border-radius: 999px;
                    font-size: 13px;
                    font-weight: 700;
                    transition: all 0.2s ease;
                }
                .top-user-pill:hover { transform: translateY(-1px); box-shadow: 0 0 16px rgba(56, 189, 248, 0.35); }
                .avatar-dot {
                    width: 28px;
                    height: 28px;
                    border-radius: 50%;
                    background: linear-gradient(135deg, #2563eb, #38bdf8);
                    color: #fff;
                    display: inline-flex;
                    align-items: center;
                    justify-content: center;
                    font-size: 12px;
                    font-weight: 800;
                }
                .pill-chip {
                    background: var(--glass-soft);
                    border: 1px solid var(--border);
                    color: var(--ink);
                    padding: 7px 12px;
                    border-radius: 999px;
                    font-size: 12.5px;
                    font-weight: 600;
                    cursor: pointer;
                }
                .banner {
                    background: rgba(16, 185, 129, 0.16);
                    border: 1px solid rgba(16, 185, 129, 0.45);
                    color: #6ee7b7;
                    padding: 12px 18px;
                    border-radius: 13px;
                    font-size: 13.5px;
                    font-weight: 600;
                    margin-bottom: 18px;
                    animation: fadeSlideUp 0.3s ease;
                }
                body.light-mode .banner { color: #065f46; }
                .banner-err {
                    background: rgba(239, 68, 68, 0.16);
                    border-color: rgba(239, 68, 68, 0.45);
                    color: #fca5a5;
                }
                body.light-mode .banner-err { color: #991b1b; }

                .hero-card {
                    position: relative;
                    border-radius: 22px;
                    padding: 30px 32px;
                    background:
                        radial-gradient(circle at 82% 35%, rgba(56, 189, 248, 0.34), transparent 45%),
                        linear-gradient(125deg, rgba(13, 31, 77, 0.94), rgba(18, 52, 128, 0.84) 55%, rgba(8, 22, 54, 0.96));
                    border: 1px solid var(--border-glow);
                    box-shadow: var(--shadow-neon);
                    display: grid;
                    grid-template-columns: 1.35fr 0.85fr;
                    gap: 24px;
                    align-items: center;
                    margin-bottom: 20px;
                    animation: fadeSlideUp 0.35s ease;
                }
                @media (max-width: 860px) { .hero-card { grid-template-columns: 1fr; } }
                .hero-card h2 {
                    margin: 0 0 10px;
                    font-size: 29px;
                    line-height: 1.2;
                    font-weight: 800;
                    color: #fff;
                }
                .hero-card h2 span { color: #38bdf8; }
                .hero-card p {
                    margin: 0 0 20px;
                    color: #cbd5e1;
                    font-size: 14px;
                    max-width: 520px;
                    line-height: 1.55;
                }
                .hero-visual {
                    background: rgba(6, 16, 40, 0.65);
                    border: 1px solid rgba(56, 189, 248, 0.35);
                    border-radius: 18px;
                    padding: 20px;
                    text-align: center;
                }
                .hero-building-badge {
                    display: inline-flex;
                    align-items: center;
                    gap: 8px;
                    padding: 6px 14px;
                    border-radius: 999px;
                    background: rgba(37, 99, 235, 0.35);
                    border: 1px solid rgba(56, 189, 248, 0.5);
                    color: #e0f2fe;
                    font-size: 12.5px;
                    font-weight: 700;
                    margin-bottom: 12px;
                }
                .heart-pulse {
                    width: 64px;
                    height: 64px;
                    margin: 0 auto 10px;
                    border-radius: 20px;
                    background: linear-gradient(135deg, #2563eb, #06b6d4);
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    font-size: 28px;
                    color: #fff;
                    animation: ecgBeat 2.2s infinite ease-in-out, pulseGlow 3s infinite;
                }
                .btn-neon {
                    display: inline-flex;
                    align-items: center;
                    justify-content: center;
                    gap: 8px;
                    background: linear-gradient(90deg, #2563eb, #0ea5e9);
                    color: #fff;
                    border: none;
                    border-radius: 12px;
                    padding: 11px 20px;
                    font-size: 13.5px;
                    font-weight: 700;
                    cursor: pointer;
                    text-decoration: none;
                    box-shadow: 0 8px 22px rgba(37, 99, 235, 0.45);
                    transition: transform 0.18s ease, box-shadow 0.18s ease;
                }
                .btn-neon:hover {
                    transform: translateY(-2px);
                    box-shadow: 0 12px 28px rgba(14, 165, 233, 0.6);
                }

                .kpi-grid {
                    display: grid;
                    grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
                    gap: 16px;
                    margin-bottom: 22px;
                }
                .kpi-card {
                    background: var(--glass);
                    backdrop-filter: blur(14px);
                    border: 1px solid var(--border);
                    border-radius: 18px;
                    padding: 18px 20px;
                    box-shadow: var(--shadow-neon);
                    display: flex;
                    align-items: center;
                    gap: 14px;
                    transition: transform 0.2s ease, border-color 0.2s ease;
                }
                .kpi-card:hover { transform: translateY(-3px); border-color: var(--border-glow); }
                .kpi-ico {
                    width: 46px;
                    height: 46px;
                    border-radius: 14px;
                    background: rgba(37, 99, 235, 0.22);
                    border: 1px solid rgba(56, 189, 248, 0.35);
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    font-size: 20px;
                    flex-shrink: 0;
                }
                .kpi-num { font-size: 22px; font-weight: 800; letter-spacing: -0.02em; }
                .kpi-lbl { font-size: 12.5px; color: var(--muted); margin-top: 2px; }
                .kpi-trend { font-size: 11px; font-weight: 700; color: #34d399; margin-top: 3px; }

                .grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(430px, 1fr)); gap: 20px; margin-bottom: 20px; }
                @media (max-width: 560px) { .grid-2 { grid-template-columns: 1fr; } }
                .glass-card {
                    background: var(--glass);
                    backdrop-filter: blur(16px);
                    border: 1px solid var(--border);
                    border-radius: 20px;
                    padding: 22px 24px;
                    box-shadow: var(--shadow-neon);
                    margin-bottom: 20px;
                    animation: fadeSlideUp 0.35s ease;
                }
                .card-head {
                    display: flex;
                    justify-content: space-between;
                    align-items: center;
                    flex-wrap: wrap;
                    gap: 10px;
                    margin-bottom: 16px;
                }
                .card-head h3 { margin: 0; font-size: 18px; font-weight: 700; }
                .card-head p { margin: 4px 0 0; font-size: 13px; color: var(--muted); }

                .service-grid {
                    display: grid;
                    grid-template-columns: repeat(auto-fit, minmax(215px, 1fr));
                    gap: 14px;
                }
                .service-tile {
                    background: var(--glass-soft);
                    border: 1px solid var(--border);
                    border-radius: 16px;
                    padding: 16px;
                    transition: all 0.2s ease;
                    display: flex;
                    flex-direction: column;
                    justify-content: space-between;
                }
                .service-tile:hover {
                    transform: translateY(-2px);
                    border-color: var(--border-glow);
                    background: rgba(37, 99, 235, 0.14);
                }
                .service-top { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; }
                .service-ico {
                    width: 40px;
                    height: 40px;
                    border-radius: 12px;
                    background: linear-gradient(135deg, rgba(37, 99, 235, 0.4), rgba(14, 165, 233, 0.25));
                    border: 1px solid rgba(56, 189, 248, 0.4);
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    font-size: 18px;
                }
                .service-price { font-size: 14px; font-weight: 800; color: var(--neon-sky); }

                .form-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(195px, 1fr)); gap: 12px; }
                .filter-bar { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 16px; align-items: center; }
                .filter-bar input { flex: 1 1 220px; }
                .filter-bar select, .filter-bar input[type=date] { width: auto; min-width: 205px; }
                input, select {
                    width: 100%;
                    background: rgba(6, 14, 34, 0.68);
                    color: var(--ink);
                    border: 1px solid var(--border);
                    border-radius: 11px;
                    padding: 10px 13px;
                    font-size: 13.5px;
                    outline: none;
                }
                body.light-mode input, body.light-mode select { background: #fff; }
                input:focus, select:focus {
                    border-color: var(--neon-sky);
                    box-shadow: 0 0 0 3px rgba(56, 189, 248, 0.2);
                }

                .slots-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(175px, 1fr)); gap: 10px; }
                .slot-box {
                    border-radius: 13px;
                    padding: 12px 14px;
                    border: 1px solid var(--border);
                    cursor: pointer;
                    transition: transform 0.16s ease, box-shadow 0.16s ease;
                }
                .slot-box:hover { transform: translateY(-2px); }
                .slot-box.free {
                    background: rgba(16, 185, 129, 0.14);
                    border-color: rgba(16, 185, 129, 0.45);
                    color: #6ee7b7;
                }
                .slot-box.free.selected-slot {
                    background: rgba(14, 165, 233, 0.28);
                    border-color: #38bdf8;
                    box-shadow: 0 0 16px rgba(56, 189, 248, 0.45);
                    color: #fff;
                }
                body.light-mode .slot-box.free { color: #065f46; }
                .slot-box.busy {
                    background: rgba(239, 68, 68, 0.14);
                    border-color: rgba(239, 68, 68, 0.45);
                    color: #fca5a5;
                    cursor: not-allowed;
                }
                body.light-mode .slot-box.busy { color: #991b1b; }
                .slot-time { font-weight: 800; font-size: 14px; margin-bottom: 3px; }
                .slot-desc { font-size: 12px; opacity: 0.9; }

                .table-wrap { overflow-x: auto; border: 1px solid var(--border); border-radius: 14px; }
                table { width: 100%; border-collapse: collapse; font-size: 13.5px; }
                th {
                    background: rgba(37, 99, 235, 0.14);
                    color: var(--neon-sky);
                    font-size: 11.5px;
                    font-weight: 700;
                    text-transform: uppercase;
                    letter-spacing: 0.04em;
                    padding: 11px 14px;
                    text-align: left;
                    border-bottom: 1px solid var(--border);
                }
                td { padding: 11px 14px; border-bottom: 1px solid var(--border); vertical-align: middle; }
                tr:last-child td { border-bottom: none; }
                tbody tr:hover { background: rgba(56, 189, 248, 0.06); }
                tr.row-active { background: rgba(37, 99, 235, 0.22); }
                .mono { font-variant-numeric: tabular-nums; font-weight: 600; }
                .badge { padding: 4px 10px; border-radius: 999px; font-size: 11.5px; font-weight: 700; display: inline-block; }
                .badge.completed { background: rgba(16, 185, 129, 0.22); color: #6ee7b7; border: 1px solid rgba(16, 185, 129, 0.45); }
                .badge.scheduled { background: rgba(14, 165, 233, 0.22); color: #7dd3fc; border: 1px solid rgba(14, 165, 233, 0.45); }
                .badge.no_show { background: rgba(245, 158, 11, 0.22); color: #fcd34d; border: 1px solid rgba(245, 158, 11, 0.45); }
                .badge.cancelled { background: rgba(239, 68, 68, 0.22); color: #fca5a5; border: 1px solid rgba(239, 68, 68, 0.45); }
                body.light-mode .badge.completed { color: #065f46; }
                body.light-mode .badge.scheduled { color: #1e40af; }
                body.light-mode .badge.no_show { color: #92400e; }
                body.light-mode .badge.cancelled { color: #991b1b; }
                .btn-sm {
                    padding: 6px 12px;
                    font-size: 12px;
                    border-radius: 8px;
                    background: linear-gradient(90deg, #2563eb, #0ea5e9);
                    color: #fff;
                    border: none;
                    font-weight: 700;
                    cursor: pointer;
                    text-decoration: none;
                    display: inline-block;
                }
                .inline-form { display: flex; align-items: center; gap: 6px; margin: 0; }
                .inline-form select { width: auto; min-width: 115px; padding: 6px 8px; font-size: 12px; border-radius: 8px; }

                .timeline { position: relative; padding-left: 24px; border-left: 2px solid rgba(56, 189, 248, 0.4); display: flex; flex-direction: column; gap: 14px; }
                .tl-item {
                    position: relative;
                    background: var(--glass-soft);
                    border: 1px solid var(--border);
                    border-radius: 14px;
                    padding: 13px 16px;
                }
                .tl-item::before {
                    content: '';
                    position: absolute;
                    left: -31px;
                    top: 16px;
                    width: 12px;
                    height: 12px;
                    border-radius: 50%;
                    background: #38bdf8;
                    box-shadow: 0 0 12px #38bdf8;
                }
                .chart-box { position: relative; width: 100%; height: 265px; }
                """;
    }

    // Чистый экран входа и регистрации без подсказок ролей на старте
    private static void renderAuthPage(HttpExchange exchange) throws IOException {
        String msg = escapeHtml(getQueryParam(exchange, "msg"));
        String err = escapeHtml(getQueryParam(exchange, "err"));
        String tab = getQueryParam(exchange, "tab");

        String banner = "";
        if (!msg.isEmpty()) banner = "<div class=\"banner\">✓ " + msg + "</div>";
        else if (!err.isEmpty()) banner = "<div class=\"banner banner-err\">⚠ " + err + "</div>";

        String html = """
                <!DOCTYPE html>
                <html lang="ru">
                <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>MedCore Clinic — Вход и регистрация</title>
                <style>
                __CSS__
                .auth-wrap {
                    min-height: 100vh;
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    padding: 24px;
                }
                .auth-card {
                    width: 100%;
                    max-width: 920px;
                    display: grid;
                    grid-template-columns: 0.9fr 1.15fr;
                    background: var(--glass-strong);
                    backdrop-filter: blur(22px);
                    border: 1px solid var(--border-glow);
                    border-radius: 24px;
                    overflow: hidden;
                    box-shadow: 0 24px 60px rgba(0, 0, 0, 0.7);
                    animation: fadeSlideUp 0.35s ease;
                }
                @media (max-width: 820px) { .auth-card { grid-template-columns: 1fr; } }
                .auth-left {
                    background:
                        radial-gradient(circle at 50% 35%, rgba(56, 189, 248, 0.35), transparent 55%),
                        linear-gradient(165deg, #09183a, #0e2a66 60%, #061028);
                    padding: 40px 32px;
                    display: flex;
                    flex-direction: column;
                    align-items: center;
                    justify-content: center;
                    text-align: center;
                    border-right: 1px solid var(--border);
                }
                .big-cross {
                    width: 78px;
                    height: 78px;
                    border-radius: 22px;
                    background: linear-gradient(135deg, #2563eb, #06b6d4);
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    font-size: 38px;
                    font-weight: 900;
                    color: #fff;
                    margin-bottom: 18px;
                    animation: pulseGlow 3s infinite;
                }
                .ecg-line {
                    width: 100%;
                    max-width: 250px;
                    margin: 18px 0 0;
                    opacity: 0.9;
                }
                .auth-right { padding: 36px 34px; }
                .auth-tabs {
                    display: flex;
                    gap: 8px;
                    background: rgba(255, 255, 255, 0.05);
                    padding: 5px;
                    border-radius: 13px;
                    border: 1px solid var(--border);
                    margin-bottom: 22px;
                }
                .auth-tab {
                    flex: 1;
                    padding: 10px;
                    border: none;
                    border-radius: 9px;
                    background: transparent;
                    color: var(--muted);
                    font-weight: 700;
                    font-size: 13.5px;
                    cursor: pointer;
                }
                .auth-tab.active {
                    background: linear-gradient(90deg, #2563eb, #0ea5e9);
                    color: #fff;
                    box-shadow: 0 4px 14px rgba(37, 99, 235, 0.45);
                }
                .field { margin-bottom: 13px; }
                .field label { display: block; font-size: 12px; color: var(--muted); margin-bottom: 5px; font-weight: 600; }
                .hidden { display: none; }
                </style>
                </head>
                <body>
                <div class="auth-wrap">
                    <div class="auth-card">
                        <div class="auth-left">
                            <div class="big-cross">+</div>
                            <h1 style="margin:0; font-size:26px; font-weight:800;">MedCore <span style="color:#38bdf8;">Clinic</span></h1>
                            <p style="color:#cbd5e1; font-size:14px; margin:10px 0 0;">Забота о вашем <span style="color:#38bdf8; font-weight:700;">здоровье</span> — наш главный приоритет</p>
                            <svg class="ecg-line" viewBox="0 0 280 54" fill="none">
                                <path d="M0 28 H65 L78 12 L92 44 L106 6 L120 48 L134 28 H280" stroke="#38bdf8" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/>
                            </svg>
                        </div>
                        <div class="auth-right">
                            __BANNER__
                            <div class="auth-tabs">
                                <button type="button" id="t-login" class="auth-tab active" onclick="switchAuth('login')">Вход</button>
                                <button type="button" id="t-reg" class="auth-tab" onclick="switchAuth('reg')">Регистрация</button>
                            </div>

                            <form id="f-login" method="POST" action="/login">
                                <h2 style="margin:0 0 6px; font-size:22px;">Вход в систему</h2>
                                <p style="margin:0 0 18px; font-size:13px; color:var(--muted);">Введите логин и пароль</p>
                                <div class="field"><label>Логин</label><input type="text" name="username" required></div>
                                <div class="field"><label>Пароль</label><input type="password" name="password" required></div>
                                <button type="submit" class="btn-neon" style="width:100%; margin-top:10px;">Войти →</button>
                            </form>

                            <form id="f-reg" class="hidden" method="POST" action="/register">
                                <h2 style="margin:0 0 6px; font-size:22px;">Регистрация</h2>
                                <p style="margin:0 0 16px; font-size:13px; color:var(--muted);">Создание нового аккаунта</p>
                                <div class="form-grid">
                                    <div class="field"><label>Фамилия</label><input type="text" name="last_name" required></div>
                                    <div class="field"><label>Имя</label><input type="text" name="first_name" required></div>
                                    <div class="field"><label>ИИН (12 цифр)</label><input type="text" name="iin" pattern="[0-9]{12}" required></div>
                                    <div class="field"><label>Дата рождения</label><input type="date" name="birth_date" required></div>
                                    <div class="field"><label>Пол</label><select name="gender"><option value="Male">Мужской</option><option value="Female">Женский</option></select></div>
                                    <div class="field"><label>Телефон</label><input type="text" name="phone" required></div>
                                    <div class="field"><label>Город</label><input type="text" name="city" value="Almaty" required></div>
                                    <div class="field"><label>Логин</label><input type="text" name="username" minlength="3" required></div>
                                </div>
                                <div class="field"><label>Пароль</label><input type="password" name="password" minlength="4" required></div>
                                <button type="submit" class="btn-neon" style="width:100%; margin-top:6px;">Зарегистрироваться</button>
                            </form>
                        </div>
                    </div>
                </div>
                <script>
                function switchAuth(m) {
                    document.getElementById('f-login').classList.toggle('hidden', m !== 'login');
                    document.getElementById('f-reg').classList.toggle('hidden', m !== 'reg');
                    document.getElementById('t-login').classList.toggle('active', m === 'login');
                    document.getElementById('t-reg').classList.toggle('active', m === 'reg');
                }
                if ('__TAB__' === 'reg') switchAuth('reg');
                </script>
                </body>
                </html>
                """
                .replace("__CSS__", sharedNeonCss())
                .replace("__BANNER__", banner)
                .replace("__TAB__", "reg".equals(tab) ? "reg" : "login");
        sendHtml(exchange, 200, html);
    }

    // Отдельные страницы через ?page=... — без бесконечной прокрутки всего полотна
    private static void renderPatientPortal(HttpExchange exchange, SessionUser user) throws IOException {
        if (user.patientId() == null) {
            sendText(exchange, 403, "Профиль пациента не привязан.");
            return;
        }
        long myPid = user.patientId();
        String page = getQueryParam(exchange, "page").trim();
        if (page.isEmpty()) page = "home";

        String search = getQueryParam(exchange, "q").trim();
        String depFilter = getQueryParam(exchange, "dep").trim();
        String scheduleDoctorId = getQueryParam(exchange, "sdoc").trim();
        String scheduleDate = getQueryParam(exchange, "sdate").trim();
        if (scheduleDate.isEmpty()) scheduleDate = LocalDate.now().toString();

        String statusMsg = escapeHtml(getQueryParam(exchange, "msg"));
        String errMsg = escapeHtml(getQueryParam(exchange, "err"));

        StringBuilder deptOptions = new StringBuilder("<option value=\"\">Все отделения</option>");
        StringBuilder doctorOptions = new StringBuilder();
        StringBuilder scheduleDocOptions = new StringBuilder();
        StringBuilder serviceTilesHtml = new StringBuilder();
        StringBuilder doctorsRows = new StringBuilder();
        StringBuilder doctorScheduleHtml = new StringBuilder();
        StringBuilder timelineHtml = new StringBuilder();
        StringBuilder myUnpaidOptions = new StringBuilder();

        String patIin = "", patBirth = "", patPhone = "", patCity = "";
        String nextAppointmentText = "Нет запланированных приёмов";
        long totalDoctorsCount = 0;
        int myVisits = 0;
        BigDecimal myPaidTotal = BigDecimal.ZERO;

        DateTimeFormatter dtFmt = DateTimeFormatter.ofPattern("dd.MM.yyyy • HH:mm");
        DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("HH:mm");

        try (Connection conn = getDbConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM patients WHERE patient_id = ?")) {
                ps.setLong(1, myPid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        patIin = rs.getString("iin");
                        patBirth = String.valueOf(rs.getDate("birth_date"));
                        patPhone = rs.getString("phone");
                        patCity = rs.getString("city");
                    }
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM doctors WHERE is_active = TRUE");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) totalDoctorsCount = rs.getLong(1);
            }

            String srvSql = """
                    SELECT sp.specialization_name, COUNT(d.doctor_id) AS doc_cnt, COALESCE(MIN(d.consultation_fee), 6000) AS min_fee
                    FROM specializations sp
                    LEFT JOIN doctors d ON sp.specialization_id = d.specialization_id AND d.is_active = TRUE
                    GROUP BY sp.specialization_id, sp.specialization_name
                    ORDER BY doc_cnt DESC, min_fee ASC LIMIT 8
                    """;
            String[] icons = {"🩺", "🦷", "❤️", "🔬", "🧬", "👶", "🧠", "🩻"};
            int iconIdx = 0;
            try (PreparedStatement ps = conn.prepareStatement(srvSql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String spName = rs.getString("specialization_name");
                    String ico = icons[iconIdx++ % icons.length];
                    serviceTilesHtml.append("<div class=\"service-tile\">")
                            .append("<div><div class=\"service-top\"><div class=\"service-ico\">").append(ico)
                            .append("</div><div><div style=\"font-weight:700; font-size:14px;\">").append(escapeHtml(spName))
                            .append("</div><div style=\"font-size:12px; color:var(--muted);\">Врачей: ").append(rs.getLong("doc_cnt"))
                            .append("</div></div></div></div>")
                            .append("<div style=\"display:flex; justify-content:space-between; align-items:center; margin-top:8px;\">")
                            .append("<span class=\"service-price\">от ").append(formatMoney(rs.getBigDecimal("min_fee"))).append(" ₸</span>")
                            .append("<a class=\"btn-sm\" href=\"/?page=doctors&q=").append(urlEncode(spName)).append("\">Записаться →</a>")
                            .append("</div></div>");
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT department_id, department_name FROM departments ORDER BY department_name");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("department_id");
                    String name = rs.getString("department_name");
                    String sel = String.valueOf(id).equals(depFilter) ? " selected" : "";
                    deptOptions.append("<option value=\"").append(id).append("\"").append(sel).append(">")
                            .append(escapeHtml(name)).append("</option>");
                }
            }

            long firstDocId = 0;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT d.doctor_id, d.last_name, d.first_name, sp.specialization_name, d.consultation_fee " +
                    "FROM doctors d JOIN specializations sp ON d.specialization_id = sp.specialization_id " +
                    "WHERE d.is_active = TRUE ORDER BY d.last_name, d.first_name LIMIT 120");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long did = rs.getLong("doctor_id");
                    if (firstDocId == 0) firstDocId = did;
                    String label = rs.getString("last_name") + " " + rs.getString("first_name") +
                            " • " + rs.getString("specialization_name") + " (" + formatMoney(rs.getBigDecimal("consultation_fee")) + " ₸)";
                    String selBook = String.valueOf(did).equals(scheduleDoctorId) ? " selected" : "";
                    doctorOptions.append("<option value=\"").append(did).append("\"").append(selBook).append(">").append(escapeHtml(label)).append("</option>");
                    String selS = String.valueOf(did).equals(scheduleDoctorId) ? " selected" : "";
                    scheduleDocOptions.append("<option value=\"").append(did).append("\"").append(selS).append(">").append(escapeHtml(label)).append("</option>");
                }
            }
            if (scheduleDoctorId.isEmpty() && firstDocId > 0) scheduleDoctorId = String.valueOf(firstDocId);

            StringBuilder docSql = new StringBuilder("""
                    SELECT d.doctor_id, d.last_name, d.first_name, dep.department_name,
                           sp.specialization_name, d.experience_years, d.consultation_fee
                    FROM doctors d
                    JOIN departments dep ON d.department_id = dep.department_id
                    JOIN specializations sp ON d.specialization_id = sp.specialization_id
                    WHERE d.is_active = TRUE
                    """);
            if (!depFilter.isEmpty()) docSql.append(" AND d.department_id = ?");
            if (!search.isEmpty()) {
                docSql.append(" AND (LOWER(d.last_name) LIKE LOWER(?) OR LOWER(d.first_name) LIKE LOWER(?) OR LOWER(sp.specialization_name) LIKE LOWER(?))");
            }
            docSql.append(" ORDER BY d.doctor_id LIMIT 25");
            try (PreparedStatement ps = conn.prepareStatement(docSql.toString())) {
                int idx = 1;
                if (!depFilter.isEmpty()) ps.setLong(idx++, Long.parseLong(depFilter));
                if (!search.isEmpty()) {
                    String pat = "%" + search + "%";
                    ps.setString(idx++, pat);
                    ps.setString(idx++, pat);
                    ps.setString(idx++, pat);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long did = rs.getLong("doctor_id");
                        doctorsRows.append("<tr>")
                                .append("<td><strong>").append(escapeHtml(rs.getString("last_name") + " " + rs.getString("first_name"))).append("</strong></td>")
                                .append("<td>").append(escapeHtml(rs.getString("specialization_name"))).append("</td>")
                                .append("<td>").append(escapeHtml(rs.getString("department_name"))).append("</td>")
                                .append("<td>").append(rs.getInt("experience_years")).append(" лет</td>")
                                .append("<td class=\"mono\" style=\"color:var(--neon-sky);\">").append(formatMoney(rs.getBigDecimal("consultation_fee"))).append(" ₸</td>")
                                .append("<td><a class=\"btn-sm\" href=\"/?page=book&sdoc=").append(did).append("&sdate=").append(urlEncode(scheduleDate)).append("\">Записаться</a></td>")
                                .append("</tr>");
                    }
                }
            }

            if (!scheduleDoctorId.isEmpty()) {
                long sdoc = Long.parseLong(scheduleDoctorId);
                LocalDate targetDate = LocalDate.parse(scheduleDate);
                Map<String, Boolean> busyMap = new HashMap<>();
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT appointment_at FROM appointments WHERE doctor_id = ? AND DATE(appointment_at) = ? AND status <> 'cancelled'")) {
                    ps.setLong(1, sdoc);
                    ps.setDate(2, Date.valueOf(targetDate));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) busyMap.put(rs.getTimestamp("appointment_at").toLocalDateTime().format(timeFmt), true);
                    }
                }
                String[] slots = {"09:00", "09:30", "10:00", "10:30", "11:00", "11:30", "14:00", "15:00", "16:00", "17:00"};
                StringBuilder sg = new StringBuilder("<div class=\"slots-grid\">");
                for (String s : slots) {
                    if (busyMap.containsKey(s)) {
                        sg.append("<div class=\"slot-box busy\"><div class=\"slot-time\">").append(s).append(" • Занято</div><div class=\"slot-desc\">Слот недоступен</div></div>");
                    } else {
                        sg.append("<div class=\"slot-box free\" onclick=\"pickSlot('").append(escapeHtml(scheduleDate)).append("','").append(s).append("', this)\">")
                                .append("<div class=\"slot-time\">").append(s).append(" • Свободно</div><div class=\"slot-desc\">Нажмите, чтобы выбрать время</div></div>");
                    }
                }
                sg.append("</div>");
                doctorScheduleHtml.append(sg);
            }

            String histSql = """
                    SELECT a.appointment_id, a.appointment_at, a.status, a.visit_type, a.chief_complaint,
                           d.last_name AS d_last, d.first_name AS d_first, sp.specialization_name, d.consultation_fee,
                           pay.payment_id, pay.patient_paid, pay.insurance_covered
                    FROM appointments a
                    JOIN doctors d ON a.doctor_id = d.doctor_id
                    JOIN specializations sp ON d.specialization_id = sp.specialization_id
                    LEFT JOIN payments pay ON a.appointment_id = pay.appointment_id
                    WHERE a.patient_id = ?
                    ORDER BY a.appointment_at DESC
                    """;
            try (PreparedStatement ps = conn.prepareStatement(histSql)) {
                ps.setLong(1, myPid);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        myVisits++;
                        long aid = rs.getLong("appointment_id");
                        String st = rs.getString("status");
                        Timestamp ts = rs.getTimestamp("appointment_at");
                        String when = ts != null ? ts.toLocalDateTime().format(dtFmt) : "-";
                        String docFull = rs.getString("specialization_name") + " — " + rs.getString("d_last") + " " + rs.getString("d_first");
                        if ("scheduled".equals(st)) {
                            nextAppointmentText = when + " • " + docFull;
                        }

                        long payId = rs.getLong("payment_id");
                        boolean isPaid = !rs.wasNull() && payId > 0;
                        String payBadge;
                        if (isPaid) {
                            BigDecimal pp = rs.getBigDecimal("patient_paid");
                            myPaidTotal = myPaidTotal.add(pp != null ? pp : BigDecimal.ZERO);
                            payBadge = "<span class=\"badge completed\">Оплачено: " + formatMoney(pp) + " ₸ (ОСМС: " + formatMoney(rs.getBigDecimal("insurance_covered")) + " ₸)</span>";
                        } else if ("cancelled".equals(st)) {
                            payBadge = "<span class=\"badge cancelled\">Отменено</span>";
                        } else {
                            payBadge = "<span class=\"badge no_show\">К оплате: " + formatMoney(rs.getBigDecimal("consultation_fee")) + " ₸</span>";
                            myUnpaidOptions.append("<option value=\"").append(aid).append("\">")
                                    .append(escapeHtml("#" + aid + " • " + docFull + " (" + formatMoney(rs.getBigDecimal("consultation_fee")) + " ₸)"))
                                    .append("</option>");
                        }

                        timelineHtml.append("<div class=\"tl-item\">")
                                .append("<div style=\"display:flex; justify-content:space-between; align-items:center; flex-wrap:wrap; gap:8px;\">")
                                .append("<span class=\"mono\" style=\"color:var(--neon-sky); font-size:13px;\">").append(when).append("</span>")
                                .append("<div><span class=\"badge ").append(escapeHtml(st)).append("\">").append(escapeHtml(st)).append("</span> ").append(payBadge).append("</div>")
                                .append("</div>")
                                .append("<div style=\"font-weight:700; font-size:15px; margin:6px 0 3px;\">").append(escapeHtml(docFull)).append("</div>")
                                .append("<div style=\"font-size:13px; color:var(--muted);\">Жалобы: ").append(escapeHtml(rs.getString("chief_complaint"))).append("</div>")
                                .append("</div>");
                    }
                }
            }
            if (myVisits == 0) {
                timelineHtml.append("<div style=\"color:var(--muted); font-size:13.5px;\">Записей пока нет. Перейдите в «Запись на приём», чтобы выбрать врача и время.</div>");
            }
            if (myUnpaidOptions.isEmpty()) {
                myUnpaidOptions.append("<option value=\"\">Все ваши приёмы оплачены</option>");
            }

        } catch (SQLException e) {
            sendText(exchange, 500, "Ошибка БД: " + e.getMessage());
            return;
        }

        String banner = "";
        if (!statusMsg.isEmpty()) banner = "<div class=\"banner\">✓ " + statusMsg + "</div>";
        else if (!errMsg.isEmpty()) banner = "<div class=\"banner banner-err\">⚠ " + errMsg + "</div>";

        String pageContent;
        if ("book".equals(page)) {
            pageContent = """
                    <section class="glass-card">
                        <div class="card-head">
                            <div><h3>Запись на приём</h3><p>Выберите врача и дату, нажмите на свободный слот времени, затем заполните жалобы</p></div>
                        </div>
                        <form method="GET" action="/" class="filter-bar">
                            <input type="hidden" name="page" value="book">
                            <select name="sdoc">__SDOC_OPT__</select>
                            <input type="date" name="sdate" value="__SDATE__">
                            <button type="submit" class="btn-neon">Показать слоты</button>
                        </form>
                        __DOCTOR_SCHEDULE__
                        <hr style="border:none; border-top:1px solid var(--border); margin:18px 0;">
                        <form method="POST" action="/appointments/add">
                            <input type="hidden" name="csrf_token" value="__CSRF__">
                            <div class="form-grid">
                                <select name="doctor_id" id="bookDoctorSelect" required>__DOCTORS_OPT__</select>
                                <input type="datetime-local" name="appointment_at" id="bookDatetimeInput" required>
                                <select name="visit_type">
                                    <option value="outpatient">Первичный приём</option>
                                    <option value="checkup">Чек-ап диагностика</option>
                                    <option value="follow_up">Повторный визит</option>
                                    <option value="urgent">Срочный приём</option>
                                </select>
                                <input type="text" name="chief_complaint" placeholder="Опишите ваши жалобы..." required>
                            </div>
                            <div style="margin-top:14px; display:flex; justify-content:flex-end;">
                                <button type="submit" class="btn-neon">Подтвердить запись →</button>
                            </div>
                        </form>
                    </section>
                    """;
        } else if ("services".equals(page)) {
            pageContent = """
                    <section class="glass-card">
                        <div class="card-head">
                            <div><h3>Каталог медицинских услуг и цены</h3><p>Выберите направление для перехода к врачам и записи</p></div>
                        </div>
                        <div class="service-grid">__SERVICE_TILES__</div>
                    </section>
                    """;
        } else if ("doctors".equals(page)) {
            pageContent = """
                    <section class="glass-card">
                        <div class="card-head">
                            <div><h3>Врачи и специалисты клиники</h3><p>Выберите специалиста и нажмите «Записаться» для выбора свободного времени</p></div>
                        </div>
                        <form method="GET" action="/" class="filter-bar">
                            <input type="hidden" name="page" value="doctors">
                            <input type="text" name="q" value="__SEARCH__" placeholder="Поиск врача или специализации...">
                            <select name="dep">__DEPTS__</select>
                            <button type="submit" class="btn-neon">Найти</button>
                        </form>
                        <div class="table-wrap">
                            <table>
                                <thead><tr><th>Врач</th><th>Специализация</th><th>Отделение</th><th>Стаж</th><th>Цена</th><th>Действие</th></tr></thead>
                                <tbody>__DOCTORS_ROWS__</tbody>
                            </table>
                        </div>
                    </section>
                    """;
        } else if ("medcard".equals(page)) {
            pageContent = """
                    <section class="glass-card">
                        <div class="card-head">
                            <div><h3>Медицинская карта и история посещений</h3><p>Ваши приёмы, жалобы и статусы оплаты</p></div>
                        </div>
                        <div class="timeline">__TIMELINE__</div>
                    </section>
                    """;
        } else if ("profile".equals(page)) {
            pageContent = """
                    <section class="glass-card">
                        <div class="card-head">
                            <div><h3>Профиль пользователя</h3><p>ID: #__MY_PID__ • Статус: Подтверждён</p></div>
                        </div>
                        <div class="service-grid">
                            <div class="service-tile"><span style="font-size:12px; color:var(--muted);">ФИО</span><strong>__FULL_NAME__</strong></div>
                            <div class="service-tile"><span style="font-size:12px; color:var(--muted);">ИИН</span><strong class="mono">__PAT_IIN__</strong></div>
                            <div class="service-tile"><span style="font-size:12px; color:var(--muted);">Телефон</span><strong>__PAT_PHONE__</strong></div>
                            <div class="service-tile"><span style="font-size:12px; color:var(--muted);">Дата рождения / Город</span><strong>__PAT_BIRTH__ • __PAT_CITY__</strong></div>
                        </div>
                    </section>
                    """;
        } else if ("billing".equals(page)) {
            pageContent = """
                    <section class="glass-card">
                        <div class="card-head">
                            <div><h3>Оплата и расчёт ОСМС / ДМС</h3><p>Моих визитов: __MY_VISITS__ • Оплачено: __MY_PAID__ ₸</p></div>
                        </div>
                        <form method="POST" action="/payments/add">
                            <input type="hidden" name="csrf_token" value="__CSRF__">
                            <div class="form-grid">
                                <select name="appointment_id" required>__MY_UNPAID__</select>
                                <select name="insurance_percent">
                                    <option value="0">Без страховки (0%)</option>
                                    <option value="50">ДМС Страховка (50%)</option>
                                    <option value="80">Пакет ОСМС Стандарт (80%)</option>
                                    <option value="100">Полное покрытие ОСМС (100%)</option>
                                </select>
                                <select name="payment_method">
                                    <option value="kaspi_qr">Kaspi QR</option>
                                    <option value="card">Банковская карта</option>
                                    <option value="insurance">Только страховка</option>
                                </select>
                            </div>
                            <div style="margin-top:14px; display:flex; justify-content:flex-end;">
                                <button type="submit" class="btn-neon">Оплатить приём 💳</button>
                            </div>
                        </form>
                    </section>
                    """;
        } else {
            // Главная страница: баннер, 4 KPI и популярные услуги
            pageContent = """
                    <section class="hero-card">
                        <div>
                            <h2>Забота о вашем <span>здоровье</span> — наш приоритет</h2>
                            <p>Современная медицина, опытные специалисты, прозрачные цены и быстрая онлайн-запись на приём.</p>
                            <a class="btn-neon" href="/?page=book">Записаться на приём →</a>
                        </div>
                        <div class="hero-visual">
                            <div class="hero-building-badge">🏥 MedCore Clinic</div>
                            <div class="heart-pulse">💙</div>
                            <div style="font-weight:700; font-size:14px; color:#fff;">Ваше здоровье в надёжных руках</div>
                            <div style="font-size:12px; color:#94a3b8; margin-top:4px;">Ближайшая запись: __NEXT_APP__</div>
                        </div>
                    </section>

                    <section class="kpi-grid">
                        <div class="kpi-card"><div class="kpi-ico">👥</div><div><div class="kpi-num">12 500+</div><div class="kpi-lbl">Довольных пациентов</div></div></div>
                        <div class="kpi-card"><div class="kpi-ico">🩺</div><div><div class="kpi-num">__DOC_CNT__+</div><div class="kpi-lbl">Опытных врачей</div></div></div>
                        <div class="kpi-card"><div class="kpi-ico">🛡️</div><div><div class="kpi-num">99%</div><div class="kpi-lbl">Удовлетворённость</div></div></div>
                        <div class="kpi-card"><div class="kpi-ico">🕒</div><div><div class="kpi-num">24/7</div><div class="kpi-lbl">Онлайн-запись</div></div></div>
                    </section>

                    <section class="glass-card">
                        <div class="card-head">
                            <div><h3>Популярные услуги</h3><p>Выберите направление, чтобы перейти к врачам и записи</p></div>
                            <a class="btn-sm" href="/?page=services">Все услуги →</a>
                        </div>
                        <div class="service-grid">__SERVICE_TILES__</div>
                    </section>
                    """;
        }

        String filledContent = pageContent
                .replace("__NEXT_APP__", escapeHtml(nextAppointmentText))
                .replace("__DOC_CNT__", String.valueOf(totalDoctorsCount))
                .replace("__SERVICE_TILES__", serviceTilesHtml.toString())
                .replace("__SDOC_OPT__", scheduleDocOptions.toString())
                .replace("__SDATE__", escapeHtml(scheduleDate))
                .replace("__DOCTOR_SCHEDULE__", doctorScheduleHtml.toString())
                .replace("__CSRF__", user.csrfToken())
                .replace("__DOCTORS_OPT__", doctorOptions.toString())
                .replace("__MY_PID__", String.valueOf(myPid))
                .replace("__FULL_NAME__", escapeHtml(user.fullName()))
                .replace("__PAT_IIN__", escapeHtml(patIin))
                .replace("__PAT_PHONE__", escapeHtml(patPhone))
                .replace("__PAT_BIRTH__", escapeHtml(patBirth))
                .replace("__PAT_CITY__", escapeHtml(patCity))
                .replace("__MY_VISITS__", String.valueOf(myVisits))
                .replace("__MY_PAID__", formatMoney(myPaidTotal))
                .replace("__MY_UNPAID__", myUnpaidOptions.toString())
                .replace("__TIMELINE__", timelineHtml.toString())
                .replace("__SEARCH__", escapeHtml(search))
                .replace("__DEPTS__", deptOptions.toString())
                .replace("__DOCTORS_ROWS__", doctorsRows.toString());

        String html = """
                <!DOCTYPE html>
                <html lang="ru">
                <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>MedCore Clinic</title>
                <style>__CSS__</style>
                </head>
                <body>
                <div id="layout" class="app-layout">
                    <aside class="sidebar">
                        <div>
                            <div class="brand-wrap">
                                <div class="brand-left">
                                    <div class="neon-cross">+</div>
                                    <div class="brand-title">MedCore<span>Clinic</span></div>
                                </div>
                                <button type="button" class="collapse-btn" onclick="toggleSidebar()" title="Свернуть меню">☰</button>
                            </div>
                            <nav class="side-nav">
                                <a class="side-link __ACT_HOME__" href="/?page=home"><span class="side-icon">🏠</span><span class="nav-text">Главная</span></a>
                                <a class="side-link __ACT_BOOK__" href="/?page=book"><span class="side-icon">📅</span><span class="nav-text">Запись на приём</span></a>
                                <a class="side-link __ACT_SERVICES__" href="/?page=services"><span class="side-icon">🩺</span><span class="nav-text">Услуги и цены</span></a>
                                <a class="side-link __ACT_DOCTORS__" href="/?page=doctors"><span class="side-icon">👨‍⚕️</span><span class="nav-text">Врачи клиники</span></a>
                                <a class="side-link __ACT_MEDCARD__" href="/?page=medcard"><span class="side-icon">📋</span><span class="nav-text">Мед. карта</span></a>
                                <a class="side-link __ACT_BILLING__" href="/?page=billing"><span class="side-icon">💳</span><span class="nav-text">Оплата и ОСМС</span></a>
                            </nav>
                        </div>
                        <div class="side-bottom">
                            <button type="button" class="side-link" onclick="toggleTheme()"><span class="side-icon">🌓</span><span class="nav-text">Сменить тему</span></button>
                            <a class="side-link" href="/logout"><span class="side-icon">🚪</span><span class="nav-text">Выйти</span></a>
                        </div>
                    </aside>

                    <main class="main-area">
                        <header class="topbar">
                            <form class="top-search" method="GET" action="/">
                                <input type="hidden" name="page" value="doctors">
                                <span>🔍</span>
                                <input type="text" name="q" value="__SEARCH__" placeholder="Поиск по сайту...">
                            </form>
                            <div class="top-actions">
                                <span class="pill-chip">🇰🇿 RU</span>
                                <button type="button" class="pill-chip" onclick="toggleTheme()">🌓 Тема</button>
                                <a class="top-user-pill" href="/?page=profile">
                                    <span class="avatar-dot">П</span>
                                    <span>__FULL_NAME__</span>
                                </a>
                            </div>
                        </header>

                        __BANNER__
                        __PAGE_CONTENT__
                    </main>
                </div>
                <script>
                if (localStorage.getItem('medcore_ui_theme') === 'light') document.body.classList.add('light-mode');
                function toggleTheme() {
                    document.body.classList.toggle('light-mode');
                    localStorage.setItem('medcore_ui_theme', document.body.classList.contains('light-mode') ? 'light' : 'dark');
                }
                function toggleSidebar() {
                    document.getElementById('layout').classList.toggle('collapsed');
                }
                function pickSlot(dateStr, timeStr, el) {
                    document.querySelectorAll('.slot-box.free').forEach(x => x.classList.remove('selected-slot'));
                    el.classList.add('selected-slot');
                    const dtInput = document.getElementById('bookDatetimeInput');
                    if (dtInput) dtInput.value = dateStr + 'T' + timeStr;
                }
                </script>
                </body></html>
                """
                .replace("__CSS__", sharedNeonCss())
                .replace("__ACT_HOME__", "home".equals(page) ? "active" : "")
                .replace("__ACT_BOOK__", "book".equals(page) ? "active" : "")
                .replace("__ACT_SERVICES__", "services".equals(page) ? "active" : "")
                .replace("__ACT_DOCTORS__", "doctors".equals(page) ? "active" : "")
                .replace("__ACT_MEDCARD__", "medcard".equals(page) ? "active" : "")
                .replace("__ACT_BILLING__", "billing".equals(page) ? "active" : "")
                .replace("__SEARCH__", escapeHtml(search))
                .replace("__FULL_NAME__", escapeHtml(user.fullName()))
                .replace("__BANNER__", banner)
                .replace("__PAGE_CONTENT__", filledContent);
        sendHtml(exchange, 200, html);
    }

    // Неоновая админ-панель директора по вкладкам (?page=...) с графиками сравнения
    private static void renderDirectorDashboard(HttpExchange exchange, SessionUser user) throws IOException {
        String page = getQueryParam(exchange, "page").trim();
        if (page.isEmpty()) page = "analytics";

        String search = getQueryParam(exchange, "q").trim();
        String depFilter = getQueryParam(exchange, "dep").trim();
        String patientSearch = getQueryParam(exchange, "pq").trim();
        String selectedPatientId = getQueryParam(exchange, "pid").trim();
        String scheduleDoctorId = getQueryParam(exchange, "sdoc").trim();
        String scheduleDate = getQueryParam(exchange, "sdate").trim();
        if (scheduleDate.isEmpty()) scheduleDate = LocalDate.now().toString();

        String statusMsg = escapeHtml(getQueryParam(exchange, "msg"));
        String errMsg = escapeHtml(getQueryParam(exchange, "err"));

        long totalPatients = 0, activeDoctors = 0, totalAppointments = 0;
        BigDecimal totalRevenue = BigDecimal.ZERO, insRevenue = BigDecimal.ZERO, patRevenue = BigDecimal.ZERO;

        StringBuilder deptOptions = new StringBuilder("<option value=\"\">Все отделения</option>");
        StringBuilder doctorOptions = new StringBuilder();
        StringBuilder scheduleDocOptions = new StringBuilder();
        StringBuilder patientOptions = new StringBuilder();
        StringBuilder unpaidAppOptions = new StringBuilder();
        StringBuilder patientSearchRows = new StringBuilder();
        StringBuilder patientCardHtml = new StringBuilder();
        StringBuilder doctorScheduleHtml = new StringBuilder();
        StringBuilder doctorsRows = new StringBuilder();
        StringBuilder appointmentsRows = new StringBuilder();
        StringBuilder paymentsRows = new StringBuilder();
        StringBuilder revenueRows = new StringBuilder();

        List<String> deptLabels = new ArrayList<>();
        List<Long> deptAppsData = new ArrayList<>();
        List<BigDecimal> deptRevData = new ArrayList<>();

        Map<String, Long> statusCounts = new LinkedHashMap<>();
        statusCounts.put("completed", 0L);
        statusCounts.put("scheduled", 0L);
        statusCounts.put("no_show", 0L);
        statusCounts.put("cancelled", 0L);

        List<String> trendLabels = new ArrayList<>();
        List<Long> trendCounts = new ArrayList<>();

        DateTimeFormatter dtFmt = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
        DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("HH:mm");

        try (Connection conn = getDbConnection()) {
            String kpiSql = """
                    SELECT
                        (SELECT COUNT(*) FROM patients) AS total_patients,
                        (SELECT COUNT(*) FROM doctors WHERE is_active = TRUE) AS active_doctors,
                        (SELECT COUNT(*) FROM appointments) AS total_appointments,
                        (SELECT COALESCE(SUM(total_amount), 0) FROM payments WHERE payment_status = 'paid') AS paid_revenue,
                        (SELECT COALESCE(SUM(insurance_covered), 0) FROM payments WHERE payment_status = 'paid') AS ins_revenue,
                        (SELECT COALESCE(SUM(patient_paid), 0) FROM payments WHERE payment_status = 'paid') AS pat_revenue
                    """;
            try (PreparedStatement ps = conn.prepareStatement(kpiSql);
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    totalPatients = rs.getLong("total_patients");
                    activeDoctors = rs.getLong("active_doctors");
                    totalAppointments = rs.getLong("total_appointments");
                    totalRevenue = rs.getBigDecimal("paid_revenue");
                    insRevenue = rs.getBigDecimal("ins_revenue");
                    patRevenue = rs.getBigDecimal("pat_revenue");
                }
            }

            String revSql = """
                    SELECT dep.department_name,
                           COUNT(DISTINCT a.appointment_id) AS apps_cnt,
                           COALESCE(SUM(pay.total_amount), 0) AS billed_sum
                    FROM departments dep
                    LEFT JOIN doctors d ON dep.department_id = d.department_id
                    LEFT JOIN appointments a ON d.doctor_id = a.doctor_id
                    LEFT JOIN payments pay ON a.appointment_id = pay.appointment_id
                    GROUP BY dep.department_id, dep.department_name
                    ORDER BY billed_sum DESC, apps_cnt DESC
                    """;
            try (PreparedStatement ps = conn.prepareStatement(revSql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String dName = rs.getString("department_name");
                    long cnt = rs.getLong("apps_cnt");
                    BigDecimal sum = rs.getBigDecimal("billed_sum");
                    deptLabels.add(dName);
                    deptAppsData.add(cnt);
                    deptRevData.add(sum);

                    revenueRows.append("<tr>")
                            .append("<td><strong>").append(escapeHtml(dName)).append("</strong></td>")
                            .append("<td class=\"mono\">").append(cnt).append("</td>")
                            .append("<td class=\"mono\" style=\"color:var(--neon-sky);\">").append(formatMoney(sum)).append(" ₸</td>")
                            .append("</tr>");
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("SELECT status, COUNT(*) FROM appointments GROUP BY status");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    statusCounts.put(rs.getString(1), rs.getLong(2));
                }
            }

            String trendSql = """
                    SELECT TO_CHAR(appointment_at, 'DD.MM') AS day_lbl, COUNT(*) AS cnt
                    FROM appointments
                    GROUP BY TO_CHAR(appointment_at, 'YYYY-MM-DD'), TO_CHAR(appointment_at, 'DD.MM')
                    ORDER BY TO_CHAR(appointment_at, 'YYYY-MM-DD') DESC LIMIT 10
                    """;
            List<String> tmpLabels = new ArrayList<>();
            List<Long> tmpCounts = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(trendSql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tmpLabels.add(rs.getString(1));
                    tmpCounts.add(rs.getLong(2));
                }
            }
            for (int i = tmpLabels.size() - 1; i >= 0; i--) {
                trendLabels.add(tmpLabels.get(i));
                trendCounts.add(tmpCounts.get(i));
            }
            if (trendLabels.isEmpty()) {
                trendLabels.add("Сегодня");
                trendCounts.add(0L);
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT department_id, department_name FROM departments ORDER BY department_name");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("department_id");
                    String name = rs.getString("department_name");
                    String sel = String.valueOf(id).equals(depFilter) ? " selected" : "";
                    deptOptions.append("<option value=\"").append(id).append("\"").append(sel).append(">")
                            .append(escapeHtml(name)).append("</option>");
                }
            }

            long firstDoctorId = 0;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT d.doctor_id, d.last_name, d.first_name, sp.specialization_name, d.consultation_fee " +
                    "FROM doctors d JOIN specializations sp ON d.specialization_id = sp.specialization_id " +
                    "WHERE d.is_active = TRUE ORDER BY d.last_name, d.first_name LIMIT 120");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long did = rs.getLong("doctor_id");
                    if (firstDoctorId == 0) firstDoctorId = did;
                    String label = rs.getString("last_name") + " " + rs.getString("first_name") +
                            " (" + rs.getString("specialization_name") + " • " + formatMoney(rs.getBigDecimal("consultation_fee")) + " ₸)";
                    doctorOptions.append("<option value=\"").append(did).append("\">").append(escapeHtml(label)).append("</option>");
                    String selS = String.valueOf(did).equals(scheduleDoctorId) ? " selected" : "";
                    scheduleDocOptions.append("<option value=\"").append(did).append("\"").append(selS).append(">").append(escapeHtml(label)).append("</option>");
                }
            }
            if (scheduleDoctorId.isEmpty() && firstDoctorId > 0) scheduleDoctorId = String.valueOf(firstDoctorId);

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT patient_id, last_name, first_name, iin FROM patients ORDER BY patient_id DESC LIMIT 150");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long pid = rs.getLong("patient_id");
                    String sel = String.valueOf(pid).equals(selectedPatientId) ? " selected" : "";
                    patientOptions.append("<option value=\"").append(pid).append("\"").append(sel).append(">")
                            .append(escapeHtml(rs.getString("last_name") + " " + rs.getString("first_name") + " • " + rs.getString("iin")))
                            .append("</option>");
                }
            }

            StringBuilder pSearchSql = new StringBuilder(
                    "SELECT patient_id, last_name, first_name, iin, phone, city FROM patients");
            if (!patientSearch.isEmpty()) {
                pSearchSql.append(" WHERE iin LIKE ? OR LOWER(last_name) LIKE LOWER(?) OR LOWER(first_name) LIKE LOWER(?) OR phone LIKE ?");
            }
            pSearchSql.append(" ORDER BY patient_id DESC LIMIT 10");
            try (PreparedStatement ps = conn.prepareStatement(pSearchSql.toString())) {
                if (!patientSearch.isEmpty()) {
                    String pat = "%" + patientSearch + "%";
                    ps.setString(1, pat);
                    ps.setString(2, pat);
                    ps.setString(3, pat);
                    ps.setString(4, pat);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long pid = rs.getLong("patient_id");
                        if (selectedPatientId.isEmpty()) selectedPatientId = String.valueOf(pid);
                        boolean isCur = String.valueOf(pid).equals(selectedPatientId);
                        patientSearchRows.append("<tr").append(isCur ? " class=\"row-active\"" : "").append(">")
                                .append("<td class=\"mono\">#").append(pid).append("</td>")
                                .append("<td><strong>").append(escapeHtml(rs.getString("last_name") + " " + rs.getString("first_name"))).append("</strong></td>")
                                .append("<td class=\"mono\">").append(escapeHtml(rs.getString("iin"))).append("</td>")
                                .append("<td>").append(escapeHtml(rs.getString("phone"))).append("</td>")
                                .append("<td><a class=\"btn-sm\" href=\"/?page=patients&pid=").append(pid)
                                .append("&pq=").append(urlEncode(patientSearch)).append("\">Карта</a></td>")
                                .append("</tr>");
                    }
                }
            }

            if (!selectedPatientId.isEmpty()) {
                long pid = Long.parseLong(selectedPatientId);
                try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM patients WHERE patient_id = ?")) {
                    ps.setLong(1, pid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            StringBuilder hRows = new StringBuilder();
                            String histSql = """
                                    SELECT a.appointment_at, a.status, a.chief_complaint,
                                           d.last_name AS d_last, d.first_name AS d_first, sp.specialization_name,
                                           COALESCE(pay.total_amount, 0) AS total_amt, pay.payment_status
                                    FROM appointments a
                                    JOIN doctors d ON a.doctor_id = d.doctor_id
                                    JOIN specializations sp ON d.specialization_id = sp.specialization_id
                                    LEFT JOIN payments pay ON a.appointment_id = pay.appointment_id
                                    WHERE a.patient_id = ?
                                    ORDER BY a.appointment_at DESC
                                    """;
                            try (PreparedStatement hps = conn.prepareStatement(histSql)) {
                                hps.setLong(1, pid);
                                try (ResultSet hrs = hps.executeQuery()) {
                                    while (hrs.next()) {
                                        String when = hrs.getTimestamp("appointment_at").toLocalDateTime().format(dtFmt);
                                        String st = hrs.getString("status");
                                        String pSt = hrs.getString("payment_status");
                                        String pBadge = pSt == null
                                                ? "<span class=\"badge no_show\">не оплачено</span>"
                                                : "<span class=\"badge completed\">" + formatMoney(hrs.getBigDecimal("total_amt")) + " ₸</span>";
                                        hRows.append("<tr><td class=\"mono\">").append(when).append("</td><td>")
                                                .append(escapeHtml(hrs.getString("d_last") + " (" + hrs.getString("specialization_name") + ")"))
                                                .append("</td><td>").append(escapeHtml(hrs.getString("chief_complaint")))
                                                .append("</td><td><span class=\"badge ").append(escapeHtml(st)).append("\">").append(escapeHtml(st))
                                                .append("</span></td><td>").append(pBadge).append("</td></tr>");
                                    }
                                }
                            }
                            if (hRows.isEmpty()) hRows.append("<tr><td colspan=\"5\" style=\"color:var(--muted); text-align:center;\">Записей пока нет</td></tr>");
                            patientCardHtml.append("<div style=\"background:var(--glass-soft); border:1px solid var(--border); border-radius:16px; padding:16px;\">")
                                    .append("<div style=\"margin-bottom:12px;\"><span class=\"badge scheduled\">Медкарта #").append(pid).append("</span>")
                                    .append("<h4 style=\"margin:8px 0 4px; font-size:17px;\">").append(escapeHtml(rs.getString("last_name") + " " + rs.getString("first_name"))).append("</h4>")
                                    .append("<div style=\"font-size:12.5px; color:var(--muted);\">ИИН: <b>").append(escapeHtml(rs.getString("iin"))).append("</b> • Тел: <b>")
                                    .append(escapeHtml(rs.getString("phone"))).append("</b> • Город: <b>").append(escapeHtml(rs.getString("city"))).append("</b></div></div>")
                                    .append("<div class=\"table-wrap\"><table><thead><tr><th>Дата</th><th>Врач</th><th>Жалобы</th><th>Статус</th><th>Оплата</th></tr></thead><tbody>")
                                    .append(hRows).append("</tbody></table></div></div>");
                        }
                    }
                }
            }

            if (!scheduleDoctorId.isEmpty()) {
                long sdoc = Long.parseLong(scheduleDoctorId);
                LocalDate targetDate = LocalDate.parse(scheduleDate);
                Map<String, String> busySlots = new HashMap<>();
                String slotSql = """
                        SELECT a.appointment_at, a.chief_complaint, p.last_name, p.first_name
                        FROM appointments a JOIN patients p ON a.patient_id = p.patient_id
                        WHERE a.doctor_id = ? AND DATE(a.appointment_at) = ? AND a.status <> 'cancelled'
                        """;
                try (PreparedStatement ps = conn.prepareStatement(slotSql)) {
                    ps.setLong(1, sdoc);
                    ps.setDate(2, Date.valueOf(targetDate));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String hhmm = rs.getTimestamp("appointment_at").toLocalDateTime().format(timeFmt);
                            busySlots.put(hhmm, rs.getString("last_name") + " " + rs.getString("first_name") + " — " + rs.getString("chief_complaint"));
                        }
                    }
                }
                String[] slots = {"09:00", "09:30", "10:00", "10:30", "11:00", "11:30", "14:00", "15:00", "16:00", "17:00"};
                StringBuilder sg = new StringBuilder("<div class=\"slots-grid\">");
                for (String s : slots) {
                    if (busySlots.containsKey(s)) {
                        sg.append("<div class=\"slot-box busy\"><div class=\"slot-time\">").append(s).append(" • Занято</div><div class=\"slot-desc\">")
                                .append(escapeHtml(busySlots.get(s))).append("</div></div>");
                    } else {
                        sg.append("<div class=\"slot-box free\"><div class=\"slot-time\">").append(s).append(" • Свободно</div><div class=\"slot-desc\">Окно доступно</div></div>");
                    }
                }
                sg.append("</div>");
                doctorScheduleHtml.append(sg);
            }

            String unpaidSql = """
                    SELECT a.appointment_id, p.last_name AS p_last, p.first_name AS p_first, d.last_name AS d_last, d.consultation_fee
                    FROM appointments a
                    JOIN patients p ON a.patient_id = p.patient_id
                    JOIN doctors d ON a.doctor_id = d.doctor_id
                    LEFT JOIN payments pay ON a.appointment_id = pay.appointment_id
                    WHERE pay.payment_id IS NULL AND a.status <> 'cancelled'
                    ORDER BY a.appointment_id DESC LIMIT 60
                    """;
            try (PreparedStatement ps = conn.prepareStatement(unpaidSql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long aid = rs.getLong("appointment_id");
                    String lbl = "#" + aid + " • " + rs.getString("p_last") + " " + rs.getString("p_first") +
                            " → Д-р " + rs.getString("d_last") + " (" + formatMoney(rs.getBigDecimal("consultation_fee")) + " ₸)";
                    unpaidAppOptions.append("<option value=\"").append(aid).append("\">").append(escapeHtml(lbl)).append("</option>");
                }
            }
            if (unpaidAppOptions.isEmpty()) unpaidAppOptions.append("<option value=\"\">Все приёмы оплачены</option>");

            String payListSql = """
                    SELECT pay.payment_id, pay.total_amount, pay.insurance_covered, pay.patient_paid, pay.payment_method,
                           p.last_name, p.first_name
                    FROM payments pay JOIN patients p ON pay.patient_id = p.patient_id
                    ORDER BY pay.payment_id DESC LIMIT 12
                    """;
            try (PreparedStatement ps = conn.prepareStatement(payListSql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    paymentsRows.append("<tr>")
                            .append("<td class=\"mono\">#").append(rs.getLong("payment_id")).append("</td>")
                            .append("<td>").append(escapeHtml(rs.getString("last_name") + " " + rs.getString("first_name"))).append("</td>")
                            .append("<td class=\"mono\">").append(formatMoney(rs.getBigDecimal("total_amount"))).append(" ₸</td>")
                            .append("<td class=\"mono\">").append(formatMoney(rs.getBigDecimal("insurance_covered"))).append(" ₸</td>")
                            .append("<td class=\"mono\" style=\"color:var(--neon-sky);\">").append(formatMoney(rs.getBigDecimal("patient_paid"))).append(" ₸</td>")
                            .append("<td><span class=\"badge scheduled\">").append(escapeHtml(rs.getString("payment_method"))).append("</span></td>")
                            .append("</tr>");
                }
            }

            StringBuilder docSql = new StringBuilder("""
                    SELECT d.doctor_id, d.last_name, d.first_name, dep.department_name,
                           sp.specialization_name, d.experience_years, d.consultation_fee
                    FROM doctors d
                    JOIN departments dep ON d.department_id = dep.department_id
                    JOIN specializations sp ON d.specialization_id = sp.specialization_id
                    WHERE d.is_active = TRUE
                    """);
            if (!depFilter.isEmpty()) docSql.append(" AND d.department_id = ?");
            if (!search.isEmpty()) {
                docSql.append(" AND (LOWER(d.last_name) LIKE LOWER(?) OR LOWER(d.first_name) LIKE LOWER(?) OR LOWER(sp.specialization_name) LIKE LOWER(?))");
            }
            docSql.append(" ORDER BY d.doctor_id LIMIT 25");
            try (PreparedStatement ps = conn.prepareStatement(docSql.toString())) {
                int idx = 1;
                if (!depFilter.isEmpty()) ps.setLong(idx++, Long.parseLong(depFilter));
                if (!search.isEmpty()) {
                    String pat = "%" + search + "%";
                    ps.setString(idx++, pat);
                    ps.setString(idx++, pat);
                    ps.setString(idx++, pat);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long did = rs.getLong("doctor_id");
                        doctorsRows.append("<tr>")
                                .append("<td class=\"mono\">#").append(did).append("</td>")
                                .append("<td><strong>").append(escapeHtml(rs.getString("last_name") + " " + rs.getString("first_name"))).append("</strong></td>")
                                .append("<td>").append(escapeHtml(rs.getString("department_name"))).append("</td>")
                                .append("<td>").append(escapeHtml(rs.getString("specialization_name"))).append("</td>")
                                .append("<td>").append(rs.getInt("experience_years")).append(" лет</td>")
                                .append("<td class=\"mono\" style=\"color:var(--neon-sky);\">").append(formatMoney(rs.getBigDecimal("consultation_fee"))).append(" ₸</td>")
                                .append("<td><a class=\"btn-sm\" href=\"/?page=schedule&sdoc=").append(did).append("&sdate=").append(urlEncode(scheduleDate)).append("\">Слоты</a></td>")
                                .append("</tr>");
                    }
                }
            }

            String appSql = """
                    SELECT a.appointment_id, a.appointment_at, a.status, a.visit_type,
                           p.patient_id, p.last_name AS p_last, p.first_name AS p_first,
                           d.last_name AS d_last, d.first_name AS d_first
                    FROM appointments a
                    JOIN patients p ON a.patient_id = p.patient_id
                    JOIN doctors d ON a.doctor_id = d.doctor_id
                    ORDER BY a.appointment_id DESC LIMIT 15
                    """;
            try (PreparedStatement ps = conn.prepareStatement(appSql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long appId = rs.getLong("appointment_id");
                    long pid = rs.getLong("patient_id");
                    String st = rs.getString("status");
                    String when = rs.getTimestamp("appointment_at").toLocalDateTime().format(dtFmt);
                    appointmentsRows.append("<tr>")
                            .append("<td class=\"mono\">#").append(appId).append("</td>")
                            .append("<td><a style=\"color:var(--neon-sky); font-weight:700; text-decoration:none;\" href=\"/?page=patients&pid=").append(pid).append("\">")
                            .append(escapeHtml(rs.getString("p_last") + " " + rs.getString("p_first"))).append("</a></td>")
                            .append("<td>").append(escapeHtml(rs.getString("d_last") + " " + rs.getString("d_first"))).append("</td>")
                            .append("<td class=\"mono\">").append(when).append("</td>")
                            .append("<td><span class=\"badge ").append(escapeHtml(st)).append("\">").append(escapeHtml(st)).append("</span></td>")
                            .append("<td>")
                            .append("<form method=\"POST\" action=\"/appointments/status\" class=\"inline-form\">")
                            .append("<input type=\"hidden\" name=\"csrf_token\" value=\"").append(user.csrfToken()).append("\">")
                            .append("<input type=\"hidden\" name=\"appointment_id\" value=\"").append(appId).append("\">")
                            .append("<select name=\"status\">")
                            .append(optionHtml("scheduled", st))
                            .append(optionHtml("completed", st))
                            .append(optionHtml("cancelled", st))
                            .append(optionHtml("no_show", st))
                            .append("</select>")
                            .append("<button type=\"submit\" class=\"btn-sm\">OK</button>")
                            .append("</form>")
                            .append("</td>")
                            .append("</tr>");
                }
            }

        } catch (SQLException e) {
            sendText(exchange, 500, "Ошибка БД: " + e.getMessage());
            return;
        }

        String dirPageHtml;
        if ("patients".equals(page)) {
            dirPageHtml = """
                    <div class="grid-2">
                        <section class="glass-card">
                            <div class="card-head"><div><h3>Регистрация нового пациента</h3><p>Добавление карточки в базу данных</p></div></div>
                            <form method="POST" action="/patients/add">
                                <input type="hidden" name="csrf_token" value="__CSRF__">
                                <div class="form-grid">
                                    <input type="text" name="last_name" placeholder="Фамилия" required>
                                    <input type="text" name="first_name" placeholder="Имя" required>
                                    <input type="text" name="iin" placeholder="ИИН (12 цифр)" pattern="[0-9]{12}" required>
                                    <input type="date" name="birth_date" required>
                                    <select name="gender"><option value="Male">Мужской</option><option value="Female">Женский</option></select>
                                    <input type="text" name="phone" placeholder="+7 777 000 00 00" required>
                                    <input type="text" name="city" value="Almaty" placeholder="Город">
                                </div>
                                <div style="margin-top:14px; display:flex; justify-content:flex-end;">
                                    <button type="submit" class="btn-neon">Зарегистрировать</button>
                                </div>
                            </form>
                        </section>

                        <section class="glass-card">
                            <div class="card-head"><div><h3>Запись пациента на приём</h3><p>Автоматическая проверка свободного окна</p></div></div>
                            <form method="POST" action="/appointments/add">
                                <input type="hidden" name="csrf_token" value="__CSRF__">
                                <div class="form-grid">
                                    <select name="patient_id" required>__PATIENTS__</select>
                                    <select name="doctor_id" required>__DOCTORS_OPT__</select>
                                    <input type="datetime-local" name="appointment_at" required>
                                    <select name="visit_type">
                                        <option value="outpatient">Амбулаторный</option>
                                        <option value="checkup">Чек-ап</option>
                                        <option value="follow_up">Повторный</option>
                                        <option value="urgent">Срочный</option>
                                    </select>
                                    <input type="text" name="chief_complaint" placeholder="Жалобы или причина визита" required>
                                </div>
                                <div style="margin-top:14px; display:flex; justify-content:flex-end;">
                                    <button type="submit" class="btn-neon">Записать на приём</button>
                                </div>
                            </form>
                        </section>
                    </div>

                    <section class="glass-card">
                        <div class="card-head"><div><h3>Поиск по ИИН и электронные медкарты</h3><p>Карточка пациента и история его визитов</p></div></div>
                        <form method="GET" action="/" class="filter-bar">
                            <input type="hidden" name="page" value="patients">
                            <input type="text" name="pq" value="__PSEARCH__" placeholder="Введите ИИН, фамилию или телефон...">
                            <button type="submit" class="btn-neon">Найти</button>
                        </form>
                        <div class="grid-2" style="margin-bottom:0;">
                            <div class="table-wrap"><table><thead><tr><th>ID</th><th>Пациент</th><th>ИИН</th><th>Телефон</th><th>Карта</th></tr></thead><tbody>__PSEARCH_ROWS__</tbody></table></div>
                            <div>__PATIENT_CARD__</div>
                        </div>
                    </section>
                    """;
        } else if ("schedule".equals(page)) {
            dirPageHtml = """
                    <section class="glass-card">
                        <div class="card-head"><div><h3>Расписание и слоты врачей</h3><p>Свободные и занятые окна выбранного врача</p></div></div>
                        <form method="GET" action="/" class="filter-bar">
                            <input type="hidden" name="page" value="schedule">
                            <select name="sdoc">__SDOC_OPT__</select>
                            <input type="date" name="sdate" value="__SDATE__">
                            <button type="submit" class="btn-neon">Показать слоты</button>
                        </form>
                        __DOCTOR_SCHEDULE__
                    </section>
                    """;
        } else if ("appointments".equals(page)) {
            dirPageHtml = """
                    <section class="glass-card">
                        <div class="card-head"><div><h3>Журнал приёмов и статусы</h3><p>Изменение статуса визита</p></div></div>
                        <div class="table-wrap"><table><thead><tr><th>ID</th><th>Пациент</th><th>Врач</th><th>Время</th><th>Статус</th><th>Действие</th></tr></thead><tbody>__APPOINTMENTS_ROWS__</tbody></table></div>
                    </section>
                    """;
        } else if ("billing".equals(page)) {
            dirPageHtml = """
                    <section class="glass-card">
                        <div class="card-head"><div><h3>Касса клиники и учёт страховок (ОСМС / ДМС)</h3><p>Проведение оплат и журнал чеков</p></div></div>
                        <form method="POST" action="/payments/add" class="filter-bar">
                            <input type="hidden" name="csrf_token" value="__CSRF__">
                            <select name="appointment_id" required>__UNPAID_APPS__</select>
                            <select name="insurance_percent">
                                <option value="0">Без страховки (0%)</option>
                                <option value="50">ДМС Страховка (50%)</option>
                                <option value="80">Пакет ОСМС Стандарт (80%)</option>
                                <option value="100">Полное покрытие ОСМС (100%)</option>
                            </select>
                            <select name="payment_method">
                                <option value="kaspi_qr">Kaspi QR</option>
                                <option value="card">Банковская карта</option>
                                <option value="cash">Наличные</option>
                                <option value="insurance">Страховка</option>
                            </select>
                            <button type="submit" class="btn-neon">Провести оплату</button>
                        </form>
                        <div class="table-wrap"><table><thead><tr><th>Чек</th><th>Пациент</th><th>Сумма</th><th>ОСМС</th><th>Пациент</th><th>Метод</th></tr></thead><tbody>__PAYMENTS_ROWS__</tbody></table></div>
                    </section>
                    """;
        } else if ("doctors".equals(page)) {
            dirPageHtml = """
                    <section class="glass-card">
                        <div class="card-head"><div><h3>Штат врачей клиники</h3><p>Поиск и переход к расписанию врача</p></div></div>
                        <form method="GET" action="/" class="filter-bar">
                            <input type="hidden" name="page" value="doctors">
                            <input type="text" name="q" value="__SEARCH__" placeholder="Поиск врача или специализации...">
                            <select name="dep">__DEPTS__</select>
                            <button type="submit" class="btn-neon">Фильтр</button>
                        </form>
                        <div class="table-wrap"><table><thead><tr><th>ID</th><th>ФИО врача</th><th>Отделение</th><th>Специализация</th><th>Стаж</th><th>Цена</th><th>График</th></tr></thead><tbody>__DOCTORS_ROWS__</tbody></table></div>
                    </section>
                    """;
        } else {
            // Дашборд с 4 графиками сравнения отделений и финансов
            dirPageHtml = """
                    <div class="kpi-grid">
                        <div class="kpi-card">
                            <div class="kpi-ico">👥</div>
                            <div><div class="kpi-num mono">__TOTAL_PAT__</div><div class="kpi-lbl">Пациентов в базе</div><div class="kpi-trend">+12% за месяц</div></div>
                        </div>
                        <div class="kpi-card">
                            <div class="kpi-ico">📅</div>
                            <div><div class="kpi-num mono">__TOTAL_APP__</div><div class="kpi-lbl">Всего приёмов</div><div class="kpi-trend">+8% активность</div></div>
                        </div>
                        <div class="kpi-card">
                            <div class="kpi-ico">💰</div>
                            <div><div class="kpi-num mono" style="color:var(--neon-sky);">__TOTAL_REV__ ₸</div><div class="kpi-lbl">Общий доход клиники</div><div class="kpi-trend">ОСМС: __INS_REV__ ₸</div></div>
                        </div>
                        <div class="kpi-card">
                            <div class="kpi-ico">⭐</div>
                            <div><div class="kpi-num mono">__ACTIVE_DOC__</div><div class="kpi-lbl">Активных врачей</div><div class="kpi-trend">98% рейтинг</div></div>
                        </div>
                    </div>

                    <div class="grid-2">
                        <div class="glass-card" style="margin-bottom:0;">
                            <div class="card-head"><div><h3>1. Динамика записей по дням</h3><p>Тренд количества приёмов</p></div></div>
                            <div class="chart-box"><canvas id="chartTrend"></canvas></div>
                        </div>
                        <div class="glass-card" style="margin-bottom:0;">
                            <div class="card-head"><div><h3>2. Сравнение выручки по отделениям (₸)</h3><p>Доход по отделениям клиники</p></div></div>
                            <div class="chart-box"><canvas id="chartDeptRev"></canvas></div>
                        </div>
                    </div>

                    <div class="grid-2" style="margin-top:20px;">
                        <div class="glass-card" style="margin-bottom:0;">
                            <div class="card-head"><div><h3>3. Нагрузка отделений (число приёмов)</h3><p>Сравнение потока пациентов по отделениям</p></div></div>
                            <div class="chart-box"><canvas id="chartDeptApps"></canvas></div>
                        </div>
                        <div class="grid-2" style="margin-bottom:0; gap:14px;">
                            <div class="glass-card" style="margin-bottom:0; padding:18px;">
                                <div class="card-head"><div><h3>4А. Статусы приёмов</h3><p>Доля статусов визитов</p></div></div>
                                <div class="chart-box" style="height:220px;"><canvas id="chartStatuses"></canvas></div>
                            </div>
                            <div class="glass-card" style="margin-bottom:0; padding:18px;">
                                <div class="card-head"><div><h3>4Б. Оплата: Пациент vs ОСМС</h3><p>Сравнение оплат</p></div></div>
                                <div class="chart-box" style="height:220px;"><canvas id="chartFinanceSplit"></canvas></div>
                            </div>
                        </div>
                    </div>

                    <section class="glass-card" style="margin-top:20px;">
                        <div class="card-head"><div><h3>Сводка отделений</h3><p>Сравнение приёмов и выручки</p></div></div>
                        <div class="table-wrap"><table><thead><tr><th>Отделение</th><th>Приёмов</th><th>Выручка</th></tr></thead><tbody>__REVENUE_ROWS__</tbody></table></div>
                    </section>
                    """;
        }

        String filledDirPage = dirPageHtml
                .replace("__TOTAL_PAT__", String.valueOf(totalPatients))
                .replace("__TOTAL_APP__", String.valueOf(totalAppointments))
                .replace("__TOTAL_REV__", formatMoney(totalRevenue))
                .replace("__INS_REV__", formatMoney(insRevenue))
                .replace("__ACTIVE_DOC__", String.valueOf(activeDoctors))
                .replace("__CSRF__", user.csrfToken())
                .replace("__PATIENTS__", patientOptions.toString())
                .replace("__DOCTORS_OPT__", doctorOptions.toString())
                .replace("__PSEARCH__", escapeHtml(patientSearch))
                .replace("__PSEARCH_ROWS__", patientSearchRows.toString())
                .replace("__PATIENT_CARD__", patientCardHtml.toString())
                .replace("__SDOC_OPT__", scheduleDocOptions.toString())
                .replace("__SDATE__", escapeHtml(scheduleDate))
                .replace("__DOCTOR_SCHEDULE__", doctorScheduleHtml.toString())
                .replace("__APPOINTMENTS_ROWS__", appointmentsRows.toString())
                .replace("__UNPAID_APPS__", unpaidAppOptions.toString())
                .replace("__PAYMENTS_ROWS__", paymentsRows.toString())
                .replace("__SEARCH__", escapeHtml(search))
                .replace("__DEPTS__", deptOptions.toString())
                .replace("__DOCTORS_ROWS__", doctorsRows.toString())
                .replace("__REVENUE_ROWS__", revenueRows.toString());

        String chartsScript = "analytics".equals(page) ? """
                <script src="https://cdn.jsdelivr.net/npm/chart.js@4.4.3/dist/chart.umd.min.js"></script>
                <script>
                const gridColor = 'rgba(148, 163, 184, 0.14)';
                const tickColor = '#94a3b8';

                new Chart(document.getElementById('chartTrend'), {
                    type: 'line',
                    data: {
                        labels: __JS_TREND_LABELS__,
                        datasets: [{
                            label: 'Записей на приём',
                            data: __JS_TREND_COUNTS__,
                            borderColor: '#38bdf8',
                            backgroundColor: 'rgba(56, 189, 248, 0.18)',
                            borderWidth: 3,
                            pointBackgroundColor: '#2563eb',
                            pointBorderColor: '#38bdf8',
                            pointRadius: 4,
                            fill: true,
                            tension: 0.38
                        }]
                    },
                    options: {
                        responsive: true,
                        maintainAspectRatio: false,
                        plugins: { legend: { labels: { color: tickColor } } },
                        scales: {
                            x: { grid: { color: gridColor }, ticks: { color: tickColor } },
                            y: { beginAtZero: true, grid: { color: gridColor }, ticks: { color: tickColor, precision: 0 } }
                        }
                    }
                });

                new Chart(document.getElementById('chartDeptRev'), {
                    type: 'bar',
                    data: {
                        labels: __JS_DEPT_LABELS__,
                        datasets: [{
                            label: 'Выручка (₸)',
                            data: __JS_DEPT_REV__,
                            backgroundColor: 'rgba(37, 99, 235, 0.78)',
                            borderColor: '#38bdf8',
                            borderWidth: 1.5,
                            borderRadius: 8
                        }]
                    },
                    options: {
                        responsive: true,
                        maintainAspectRatio: false,
                        plugins: { legend: { labels: { color: tickColor } } },
                        scales: {
                            x: { grid: { display: false }, ticks: { color: tickColor, maxRotation: 35, minRotation: 20 } },
                            y: { beginAtZero: true, grid: { color: gridColor }, ticks: { color: tickColor } }
                        }
                    }
                });

                new Chart(document.getElementById('chartDeptApps'), {
                    type: 'bar',
                    data: {
                        labels: __JS_DEPT_LABELS__,
                        datasets: [{
                            label: 'Количество приёмов',
                            data: __JS_DEPT_APPS__,
                            backgroundColor: 'rgba(14, 165, 233, 0.75)',
                            borderColor: '#7dd3fc',
                            borderWidth: 1,
                            borderRadius: 6
                        }]
                    },
                    options: {
                        indexAxis: 'y',
                        responsive: true,
                        maintainAspectRatio: false,
                        plugins: { legend: { labels: { color: tickColor } } },
                        scales: {
                            x: { beginAtZero: true, grid: { color: gridColor }, ticks: { color: tickColor, precision: 0 } },
                            y: { grid: { display: false }, ticks: { color: tickColor } }
                        }
                    }
                });

                new Chart(document.getElementById('chartStatuses'), {
                    type: 'doughnut',
                    data: {
                        labels: ['Завершён', 'Запланирован', 'Неявка', 'Отменён'],
                        datasets: [{
                            data: __JS_STATUS_DATA__,
                            backgroundColor: ['#10b981', '#0ea5e9', '#f59e0b', '#ef4444'],
                            borderWidth: 0
                        }]
                    },
                    options: {
                        responsive: true,
                        maintainAspectRatio: false,
                        cutout: '66%',
                        plugins: { legend: { position: 'bottom', labels: { color: tickColor, boxWidth: 11, font: { size: 11 } } } }
                    }
                });

                new Chart(document.getElementById('chartFinanceSplit'), {
                    type: 'doughnut',
                    data: {
                        labels: ['Оплатили пациенты (₸)', 'Покрыто ОСМС/ДМС (₸)'],
                        datasets: [{
                            data: __JS_FINANCE_SPLIT__,
                            backgroundColor: ['#2563eb', '#38bdf8'],
                            borderWidth: 0
                        }]
                    },
                    options: {
                        responsive: true,
                        maintainAspectRatio: false,
                        cutout: '66%',
                        plugins: { legend: { position: 'bottom', labels: { color: tickColor, boxWidth: 11, font: { size: 11 } } } }
                    }
                });
                </script>
                """ : "";

        String html = """
                <!DOCTYPE html>
                <html lang="ru">
                <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>MedCore Clinic — Админ-панель</title>
                <style>__CSS__</style>
                </head>
                <body>
                <div id="layout" class="app-layout">
                    <aside class="sidebar">
                        <div>
                            <div class="brand-wrap">
                                <div class="brand-left">
                                    <div class="neon-cross">+</div>
                                    <div class="brand-title">MedCore<span>Admin Panel</span></div>
                                </div>
                                <button type="button" class="collapse-btn" onclick="toggleSidebar()" title="Свернуть меню">☰</button>
                            </div>
                            <nav class="side-nav">
                                <a class="side-link __ACT_ANALYTICS__" href="/?page=analytics"><span class="side-icon">📊</span><span class="nav-text">Дашборд и графики</span></a>
                                <a class="side-link __ACT_PATIENTS__" href="/?page=patients"><span class="side-icon">👥</span><span class="nav-text">Пациенты и карты</span></a>
                                <a class="side-link __ACT_SCHEDULE__" href="/?page=schedule"><span class="side-icon">📅</span><span class="nav-text">Слоты врачей</span></a>
                                <a class="side-link __ACT_APPOINTMENTS__" href="/?page=appointments"><span class="side-icon">📝</span><span class="nav-text">Журнал приёмов</span></a>
                                <a class="side-link __ACT_BILLING__" href="/?page=billing"><span class="side-icon">💰</span><span class="nav-text">Касса и ОСМС</span></a>
                                <a class="side-link __ACT_DOCTORS__" href="/?page=doctors"><span class="side-icon">👨‍⚕️</span><span class="nav-text">Врачи клиники</span></a>
                            </nav>
                        </div>
                        <div class="side-bottom">
                            <button type="button" class="side-link" onclick="toggleTheme()"><span class="side-icon">🌓</span><span class="nav-text">Сменить тему</span></button>
                            <a class="side-link" href="/logout"><span class="side-icon">🚪</span><span class="nav-text">Выйти</span></a>
                        </div>
                    </aside>

                    <main class="main-area">
                        <header class="topbar">
                            <form class="top-search" method="GET" action="/">
                                <input type="hidden" name="page" value="patients">
                                <span>🔍</span>
                                <input type="text" name="pq" value="__PSEARCH__" placeholder="Поиск пациента по ИИН или ФИО...">
                            </form>
                            <div class="top-actions">
                                <button type="button" class="pill-chip" onclick="toggleTheme()">🌓 Тема</button>
                                <span class="top-user-pill">
                                    <span class="avatar-dot">A</span>
                                    <span>__FULL_NAME__</span>
                                </span>
                            </div>
                        </header>

                        __BANNER__
                        __DIR_PAGE__
                    </main>
                </div>

                __CHARTS_SCRIPT__
                <script>
                if (localStorage.getItem('medcore_ui_theme') === 'light') document.body.classList.add('light-mode');
                function toggleTheme() {
                    document.body.classList.toggle('light-mode');
                    localStorage.setItem('medcore_ui_theme', document.body.classList.contains('light-mode') ? 'light' : 'dark');
                }
                function toggleSidebar() {
                    document.getElementById('layout').classList.toggle('collapsed');
                }
                </script>
                </body></html>
                """
                .replace("__CSS__", sharedNeonCss())
                .replace("__ACT_ANALYTICS__", "analytics".equals(page) ? "active" : "")
                .replace("__ACT_PATIENTS__", "patients".equals(page) ? "active" : "")
                .replace("__ACT_SCHEDULE__", "schedule".equals(page) ? "active" : "")
                .replace("__ACT_APPOINTMENTS__", "appointments".equals(page) ? "active" : "")
                .replace("__ACT_BILLING__", "billing".equals(page) ? "active" : "")
                .replace("__ACT_DOCTORS__", "doctors".equals(page) ? "active" : "")
                .replace("__PSEARCH__", escapeHtml(patientSearch))
                .replace("__FULL_NAME__", escapeHtml(user.fullName()))
                .replace("__BANNER__", banner)
                .replace("__DIR_PAGE__", filledDirPage)
                .replace("__CHARTS_SCRIPT__", chartsScript)
                .replace("__JS_TREND_LABELS__", toJsStringArray(trendLabels))
                .replace("__JS_TREND_COUNTS__", toJsNumArray(trendCounts))
                .replace("__JS_DEPT_LABELS__", toJsStringArray(deptLabels))
                .replace("__JS_DEPT_REV__", toJsDecimalArray(deptRevData))
                .replace("__JS_DEPT_APPS__", toJsNumArray(deptAppsData))
                .replace("__JS_STATUS_DATA__", "[" + statusCounts.get("completed") + "," + statusCounts.get("scheduled") + "," +
                        statusCounts.get("no_show") + "," + statusCounts.get("cancelled") + "]")
                .replace("__JS_FINANCE_SPLIT__", "[" + (patRevenue != null ? patRevenue : BigDecimal.ZERO) + "," +
                        (insRevenue != null ? insRevenue : BigDecimal.ZERO) + "]");
        sendHtml(exchange, 200, html);
    }

    private static void handleAddPatient(HttpExchange exchange) throws IOException {
        SessionUser user = getSession(exchange);
        if (user == null || !"director".equals(user.role())) {
            sendText(exchange, 403, "Доступ запрещён.");
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            redirect(exchange, "/");
            return;
        }
        Map<String, String> form = parseForm(readBody(exchange));
        if (!isValidCsrf(user, form)) {
            sendText(exchange, 403, "CSRF validation failed.");
            return;
        }
        String sql = "INSERT INTO patients (first_name, last_name, iin, birth_date, gender, phone, city) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING patient_id";
        try (Connection conn = getDbConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, form.getOrDefault("first_name", "").trim());
            ps.setString(2, form.getOrDefault("last_name", "").trim());
            ps.setString(3, form.getOrDefault("iin", "").trim());
            ps.setDate(4, Date.valueOf(form.get("birth_date")));
            ps.setString(5, form.getOrDefault("gender", "Male"));
            ps.setString(6, form.getOrDefault("phone", "").trim());
            String city = form.getOrDefault("city", "Almaty").trim();
            ps.setString(7, city.isEmpty() ? "Almaty" : city);
            try (ResultSet rs = ps.executeQuery()) {
                long newId = rs.next() ? rs.getLong(1) : 0;
                redirect(exchange, "/?page=patients&pid=" + newId + "&msg=" + urlEncode("Пациент зарегистрирован"));
            }
        } catch (Exception e) {
            redirect(exchange, "/?page=patients&err=" + urlEncode("Ошибка регистрации: " + e.getMessage()));
        }
    }

    private static void handleAddAppointment(HttpExchange exchange) throws IOException {
        SessionUser user = getSession(exchange);
        if (user == null || !"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            redirect(exchange, "/");
            return;
        }
        Map<String, String> form = parseForm(readBody(exchange));
        if (!isValidCsrf(user, form)) {
            sendText(exchange, 403, "CSRF validation failed.");
            return;
        }
        String targetPage = "director".equals(user.role()) ? "patients" : "medcard";
        try (Connection conn = getDbConnection()) {
            long patientId = "patient".equals(user.role())
                    ? user.patientId()
                    : Long.parseLong(form.get("patient_id"));
            long doctorId = Long.parseLong(form.get("doctor_id"));
            LocalDateTime ldt = LocalDateTime.parse(form.get("appointment_at"));

            String checkSql = """
                    SELECT COUNT(*) FROM appointments
                    WHERE doctor_id = ? AND status <> 'cancelled'
                      AND ABS(EXTRACT(EPOCH FROM (appointment_at - ?))) < 1800
                    """;
            try (PreparedStatement cps = conn.prepareStatement(checkSql)) {
                cps.setLong(1, doctorId);
                cps.setTimestamp(2, Timestamp.valueOf(ldt));
                try (ResultSet crs = cps.executeQuery()) {
                    if (crs.next() && crs.getLong(1) > 0) {
                        redirect(exchange, "/?page=book&sdoc=" + doctorId + "&sdate=" + ldt.toLocalDate() +
                                "&err=" + urlEncode("Это время у врача уже занято! Выберите свободный слот."));
                        return;
                    }
                }
            }

            String sql = "INSERT INTO appointments (patient_id, doctor_id, appointment_at, status, visit_type, chief_complaint) VALUES (?, ?, ?, 'scheduled', ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, patientId);
                ps.setLong(2, doctorId);
                ps.setTimestamp(3, Timestamp.valueOf(ldt));
                ps.setString(4, form.getOrDefault("visit_type", "outpatient"));
                ps.setString(5, form.getOrDefault("chief_complaint", "").trim());
                ps.executeUpdate();
            }
            redirect(exchange, "/?page=" + targetPage + "&pid=" + patientId + "&msg=" + urlEncode("Запись на приём оформлена"));
        } catch (Exception e) {
            redirect(exchange, "/?page=book&err=" + urlEncode("Ошибка записи: " + e.getMessage()));
        }
    }

    private static void handleAddPayment(HttpExchange exchange) throws IOException {
        SessionUser user = getSession(exchange);
        if (user == null || !"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            redirect(exchange, "/");
            return;
        }
        Map<String, String> form = parseForm(readBody(exchange));
        if (!isValidCsrf(user, form)) {
            sendText(exchange, 403, "CSRF validation failed.");
            return;
        }
        String appIdStr = form.getOrDefault("appointment_id", "").trim();
        String targetPage = "director".equals(user.role()) ? "billing" : "medcard";
        if (appIdStr.isEmpty()) {
            redirect(exchange, "/?page=" + targetPage + "&err=" + urlEncode("Нет неоплаченных приёмов"));
            return;
        }
        try (Connection conn = getDbConnection()) {
            long appId = Long.parseLong(appIdStr);
            int insPercent = Integer.parseInt(form.getOrDefault("insurance_percent", "0"));
            String method = form.getOrDefault("payment_method", "card");

            String infoSql = """
                    SELECT a.patient_id, d.consultation_fee
                    FROM appointments a JOIN doctors d ON a.doctor_id = d.doctor_id
                    WHERE a.appointment_id = ?
                    """;
            long patientId;
            BigDecimal fee;
            try (PreparedStatement ps = conn.prepareStatement(infoSql)) {
                ps.setLong(1, appId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        redirect(exchange, "/?page=" + targetPage + "&err=" + urlEncode("Приём не найден"));
                        return;
                    }
                    patientId = rs.getLong("patient_id");
                    fee = rs.getBigDecimal("consultation_fee");
                }
            }

            if ("patient".equals(user.role()) && !user.patientId().equals(patientId)) {
                sendText(exchange, 403, "Нельзя оплачивать чужие приёмы.");
                return;
            }

            BigDecimal insCovered = fee.multiply(BigDecimal.valueOf(insPercent)).divide(BigDecimal.valueOf(100));
            BigDecimal patPaid = fee.subtract(insCovered);

            String insSql = """
                    INSERT INTO payments (appointment_id, patient_id, total_amount, insurance_covered, patient_paid, payment_method, payment_status)
                    VALUES (?, ?, ?, ?, ?, ?, 'paid')
                    """;
            try (PreparedStatement ps = conn.prepareStatement(insSql)) {
                ps.setLong(1, appId);
                ps.setLong(2, patientId);
                ps.setBigDecimal(3, fee);
                ps.setBigDecimal(4, insCovered);
                ps.setBigDecimal(5, patPaid);
                ps.setString(6, method);
                ps.executeUpdate();
            }

            try (PreparedStatement ups = conn.prepareStatement(
                    "UPDATE appointments SET status = 'completed' WHERE appointment_id = ? AND status = 'scheduled'")) {
                ups.setLong(1, appId);
                ups.executeUpdate();
            }

            redirect(exchange, "/?page=" + targetPage + "&msg=" + urlEncode("Оплата проведена (" + formatMoney(fee) + " ₸)"));
        } catch (Exception e) {
            redirect(exchange, "/?page=" + targetPage + "&err=" + urlEncode("Ошибка оплаты: " + e.getMessage()));
        }
    }

    private static void handleUpdateAppointmentStatus(HttpExchange exchange) throws IOException {
        SessionUser user = getSession(exchange);
        if (user == null || !"director".equals(user.role())) {
            sendText(exchange, 403, "Доступ запрещён.");
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            redirect(exchange, "/");
            return;
        }
        Map<String, String> form = parseForm(readBody(exchange));
        if (!isValidCsrf(user, form)) {
            sendText(exchange, 403, "CSRF validation failed.");
            return;
        }
        String sql = "UPDATE appointments SET status = ? WHERE appointment_id = ?";
        try (Connection conn = getDbConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, form.get("status"));
            ps.setLong(2, Long.parseLong(form.get("appointment_id")));
            ps.executeUpdate();
            redirect(exchange, "/?page=appointments&msg=" + urlEncode("Статус приёма обновлён"));
        } catch (Exception e) {
            redirect(exchange, "/?page=appointments&err=" + urlEncode("Ошибка обновления: " + e.getMessage()));
        }
    }

    private static String toJsStringArray(List<String> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            String clean = list.get(i).replace("\\", "\\\\").replace("'", "\\'");
            sb.append("'").append(clean).append("'");
        }
        return sb.append("]").toString();
    }

    private static String toJsNumArray(List<Long> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(list.get(i));
        }
        return sb.append("]").toString();
    }

    private static String toJsDecimalArray(List<BigDecimal> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(list.get(i) != null ? list.get(i).toPlainString() : "0");
        }
        return sb.append("]").toString();
    }

    private static String optionHtml(String value, String current) {
        String sel = value.equals(current) ? " selected" : "";
        return "<option value=\"" + value + "\"" + sel + ">" + value + "</option>";
    }

    private static String formatMoney(BigDecimal val) {
        if (val == null) return "0.00";
        return String.format("%,.2f", val);
    }

    private static String urlEncode(String s) {
        if (s == null) return "";
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String getQueryParam(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isEmpty()) return "";
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && URLDecoder.decode(kv[0], StandardCharsets.UTF_8).equals(key)) {
                return URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> map = new HashMap<>();
        if (body == null || body.isBlank()) return map;
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) {
                String k = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
                String v = URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static void sendHtml(HttpExchange exchange, int status, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
