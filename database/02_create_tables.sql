-- =====================================================================
-- 02_create_tables.sql
-- 7 кесте және байланыстар (PRIMARY KEY, FOREIGN KEY, CHECK, UNIQUE)
--
-- Орындау: pgAdmin-де алдымен "hospital_db" қорын таңдап (Query Tool сол қорда ашылсын),
-- содан кейін осы файлды іске қосыңыз.
-- =====================================================================

SET search_path TO public;

-- Қайта орындау үшін ескі кестелерді өшіреміз (балалар кестесінен бастап)
DROP TABLE IF EXISTS app_users      CASCADE;
DROP TABLE IF EXISTS payments       CASCADE;
DROP TABLE IF EXISTS appointments   CASCADE;
DROP TABLE IF EXISTS patients       CASCADE;
DROP TABLE IF EXISTS doctors        CASCADE;
DROP TABLE IF EXISTS specializations CASCADE;
DROP TABLE IF EXISTS departments    CASCADE;

-- 1. Бөлімшелер
CREATE TABLE departments (
    department_id   SERIAL PRIMARY KEY,
    department_name VARCHAR(120) NOT NULL UNIQUE,
    floor_number    INT DEFAULT 1
);

-- 2. Мамандықтар
CREATE TABLE specializations (
    specialization_id   SERIAL PRIMARY KEY,
    specialization_name VARCHAR(120) NOT NULL UNIQUE
);

-- 3. Дәрігерлер
CREATE TABLE doctors (
    doctor_id         SERIAL PRIMARY KEY,
    department_id     INT REFERENCES departments(department_id),
    specialization_id INT REFERENCES specializations(specialization_id),
    first_name        VARCHAR(60) NOT NULL,
    last_name         VARCHAR(60) NOT NULL,
    experience_years  INT DEFAULT 5 CHECK (experience_years >= 0),
    consultation_fee  NUMERIC(12,2) DEFAULT 8000.00 CHECK (consultation_fee >= 0),
    is_active         BOOLEAN DEFAULT TRUE
);

-- 4. Науқастар
CREATE TABLE patients (
    patient_id SERIAL PRIMARY KEY,
    first_name VARCHAR(60) NOT NULL,
    last_name  VARCHAR(60) NOT NULL,
    iin        VARCHAR(12) NOT NULL UNIQUE CHECK (iin ~ '^[0-9]{12}$'),
    birth_date DATE NOT NULL,
    gender     VARCHAR(10) NOT NULL,
    phone      VARCHAR(30) NOT NULL,
    city       VARCHAR(60) DEFAULT 'Almaty'
);

-- 5. Қабылдауға жазылулар
CREATE TABLE appointments (
    appointment_id  SERIAL PRIMARY KEY,
    patient_id      INT REFERENCES patients(patient_id),
    doctor_id       INT REFERENCES doctors(doctor_id),
    appointment_at  TIMESTAMP NOT NULL,
    status          VARCHAR(20) DEFAULT 'scheduled'
                    CHECK (status IN ('scheduled', 'completed', 'cancelled', 'no_show')),
    visit_type      VARCHAR(30) DEFAULT 'outpatient'
                    CHECK (visit_type IN ('outpatient', 'checkup', 'follow_up', 'urgent')),
    chief_complaint TEXT
);

-- 6. Төлемдер (ОСМС / ДМС есебімен)
CREATE TABLE payments (
    payment_id        SERIAL PRIMARY KEY,
    appointment_id    INT REFERENCES appointments(appointment_id),
    patient_id        INT REFERENCES patients(patient_id),
    total_amount      NUMERIC(12,2) DEFAULT 0,
    insurance_covered NUMERIC(12,2) DEFAULT 0,
    patient_paid      NUMERIC(12,2) DEFAULT 0,
    payment_method    VARCHAR(20) DEFAULT 'card',
    payment_status    VARCHAR(20) DEFAULT 'paid'
);

-- 7. Жүйе пайдаланушылары (директор / науқас)
CREATE TABLE app_users (
    user_id       SERIAL PRIMARY KEY,
    username      VARCHAR(60) NOT NULL UNIQUE,
    password_hash VARCHAR(128) NOT NULL,
    role          VARCHAR(20) NOT NULL CHECK (role IN ('director', 'patient')),
    patient_id    INT REFERENCES patients(patient_id) ON DELETE SET NULL,
    full_name     VARCHAR(120) NOT NULL,
    created_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- Іздеуді жылдамдататын индекстер
CREATE INDEX idx_doctors_department   ON doctors(department_id);
CREATE INDEX idx_appointments_doctor  ON appointments(doctor_id, appointment_at);
CREATE INDEX idx_appointments_patient ON appointments(patient_id);
CREATE INDEX idx_payments_appointment ON payments(appointment_id);
CREATE INDEX idx_payments_patient     ON payments(patient_id);
