-- Есеп 4: Төлем әдістері бойынша есеп (Kaspi QR, карта, қолма-қол, сақтандыру)
SELECT payment_method,
       COUNT(*)               AS payments_cnt,
       SUM(total_amount)      AS total_amount,
       SUM(insurance_covered) AS insurance_covered,
       SUM(patient_paid)      AS patient_paid
FROM payments
WHERE payment_status = 'paid'
GROUP BY payment_method
ORDER BY total_amount DESC;
