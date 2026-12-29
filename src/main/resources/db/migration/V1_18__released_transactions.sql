-- When a bank transaction went back among the unmatched ones because the payment it was matched to was undone. The 90 days an
-- unmatched transaction is kept (product spec 7) count from then, and not from the import.
ALTER TABLE bank_transaction
    ADD COLUMN released_at DATETIME(6) NULL;

-- Undoing a payment used to leave its transaction matched to nothing, where the treasurer could not see it. Undoing is the only
-- thing that takes a payment from a matched transaction and leaves the transaction, so these are free to be matched again.
UPDATE bank_transaction t
SET t.status = 'UNMATCHED', t.released_at = UTC_TIMESTAMP(6)
WHERE t.status = 'MATCHED' AND NOT EXISTS (SELECT 1 FROM payment p WHERE p.transaction_pk = t.pk);
