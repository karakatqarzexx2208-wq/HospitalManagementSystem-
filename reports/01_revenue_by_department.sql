-- Есеп 1: Бөлімшелер бойынша түсім және қабылдаулар саны
SELECT dep.department_name,
       COUNT(DISTINCT a.appointment_id)      AS appointments_cnt,
       COALESCE(SUM(pay.total_amount), 0)    AS total_billed,
       COALESCE(SUM(pay.insurance_covered), 0) AS insurance_part,
       COALESCE(SUM(pay.patient_paid), 0)    AS patient_part
FROM departments dep
LEFT JOIN doctors d       ON d.department_id = dep.department_id
LEFT JOIN appointments a  ON a.doctor_id = d.doctor_id
LEFT JOIN payments pay    ON pay.appointment_id = a.appointment_id
GROUP BY dep.department_id, dep.department_name
ORDER BY total_billed DESC;
