-- Есеп 6: Төленбеген (болашақ және өткен) қабылдаулар
SELECT a.appointment_id,
       p.last_name || ' ' || p.first_name AS patient,
       d.last_name AS doctor,
       a.appointment_at,
       a.status,
       d.consultation_fee AS to_pay
FROM appointments a
JOIN patients p ON p.patient_id = a.patient_id
JOIN doctors d  ON d.doctor_id = a.doctor_id
LEFT JOIN payments pay ON pay.appointment_id = a.appointment_id
WHERE pay.payment_id IS NULL
  AND a.status <> 'cancelled'
ORDER BY a.appointment_at;
