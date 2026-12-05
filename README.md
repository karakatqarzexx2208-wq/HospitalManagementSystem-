# Hospital Management System (MedCore Clinic)

- **Студент:** Қайырбек Қарақат Қайратқызы
- **Университет:** ALT University
- **Топ:** ПИИТ-25-1К
- **ДҚБЖ:** PostgreSQL + pgAdmin
- **Тіл / технология:** Java 17, Maven, JDBC (PostgreSQL драйвері)

Жоба — клиниканың веб-жүйесі: науқастар тіркеледі, дәрігер таңдап қабылдауға жазылады және төлем жасайды (ОСМС / ДМС есебімен), ал директор админ-панельде графиктер мен есептерді көреді.

## Құрылымы

```
HospitalManagementSystem/
├── database/
│   ├── 01_create_database.sql   -- деректер қорын құру
│   ├── 02_create_tables.sql     -- 7 кесте, PRIMARY KEY, FOREIGN KEY, CHECK, индекстер
│   └── 03_insert_data.sql       -- тестілік мәліметтер
├── erd/
│   └── hospital_erd.png         -- ERD диаграммасы
├── reports/                     -- SQL есептер (6 сұраныс)
├── src/main/java/Main.java      -- негізгі код (HTTP сервер + JDBC)
├── pom.xml
└── README.md
```

## ERD

![ERD](erd/hospital_erd.png)

## Кестелер (7)

| Кесте | Мақсаты |
|---|---|
| `departments` | бөлімшелер |
| `specializations` | дәрігер мамандықтары |
| `doctors` | дәрігерлер (бөлімше, мамандық, консультация бағасы) |
| `patients` | науқастар (ИИН бірегей, 12 сан) |
| `appointments` | қабылдауға жазылулар (статус: scheduled / completed / cancelled / no_show) |
| `payments` | төлемдер (жалпы сома, сақтандыру үлесі, науқас төлегені) |
| `app_users` | жүйеге кіру аккаунттары (director / patient) |

Байланыстар: `doctors → departments, specializations`; `appointments → patients, doctors`; `payments → appointments, patients`; `app_users → patients`.

## Іске қосу

1. pgAdmin-де `postgres` қорына қосылып, `database/01_create_database.sql` орындаңыз (құрылады `hospital_db`).
2. `hospital_db` қорын таңдап, ретімен орындаңыз: `02_create_tables.sql`, содан соң `03_insert_data.sql`.
3. `Main.java` ішіндегі `DB_URL` өзіңіздің портыңызға сай екенін тексеріңіз (әдепкі: `localhost:5433`). Құпиясөзді `DB_PASSWORD` орта айнымалысы арқылы беруге болады.
4. Жобаны іске қосыңыз (`Main.main`), браузерде `http://localhost:8080` ашылады.

## Демо аккаунттар

| Логин | Құпиясөз | Рөл |
|---|---|---|
| `admin` | `1234` | директор |
| `patient1`, `patient2` | `1234` | науқас |

## SQL есептер (`reports/`)

1. Бөлімшелер бойынша түсім
2. Қабылдау статустары бойынша бөліну
3. Дәрігерлердің жүктемесі мен табысы
4. Төлем әдістері бойынша есеп
5. Науқастың қабылдау тарихы
6. Төленбеген қабылдаулар
