-- The Ed25519 seed that signs what the current actor writes. A retired actor keeps none.
ALTER TABLE device ADD COLUMN signing_key VARBINARY(32);
