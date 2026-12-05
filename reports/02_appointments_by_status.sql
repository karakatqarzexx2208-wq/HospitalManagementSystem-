-- Есеп 2: Қабылдау статустары бойынша бөліну (үлесі %-бен)
SELECT status,
       COUNT(*) AS cnt,
       ROUND(100.0 * COUNT(*) / SUM(COUNT(*)) OVER (), 1) AS percent
FROM appointments
GROUP BY status
ORDER BY cnt DESC;
