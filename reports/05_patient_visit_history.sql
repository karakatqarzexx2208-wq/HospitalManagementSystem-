-- Есеп 5: Науқастың қабылдау тарихы (мысал: patient_id = 1; басқа ID қоюға болады)
SELECT p.last_name || ' ' || p.first_name AS patient,
       a.appointment_at,
       d.last_name AS doctor,
       sp.specialization_name,
       a.status,
       a.chief_complaint,
       COALESCE(pay.patient_paid, 0) AS patient_paid
FROM patients p
JOIN appointments a      ON a.patient_id = p.patient_id
JOIN doctors d           ON d.doctor_id = a.doctor_id
JOIN specializations sp  ON sp.specialization_id = d.specialization_id
LEFT JOIN payments pay   ON pay.appointment_id = a.appointment_id
WHERE p.patient_id = 1
ORDER BY a.appointment_at DESC;
