-- Есеп 3: Дәрігерлердің жүктемесі және табысы
SELECT d.last_name || ' ' || d.first_name AS doctor,
       sp.specialization_name,
       COUNT(a.appointment_id) FILTER (WHERE a.status = 'completed') AS completed_visits,
       COUNT(a.appointment_id) FILTER (WHERE a.status = 'scheduled') AS upcoming_visits,
       COALESCE(SUM(pay.total_amount), 0) AS revenue
FROM doctors d
JOIN specializations sp   ON sp.specialization_id = d.specialization_id
LEFT JOIN appointments a  ON a.doctor_id = d.doctor_id
LEFT JOIN payments pay    ON pay.appointment_id = a.appointment_id
GROUP BY d.doctor_id, d.last_name, d.first_name, sp.specialization_name
ORDER BY revenue DESC, completed_visits DESC;
