CREATE TABLE receipts (id TEXT PRIMARY KEY, day TEXT NOT NULL, fingerprint TEXT NOT NULL);
CREATE INDEX receipts_by_day ON receipts(day);
CREATE TABLE volume (day TEXT PRIMARY KEY, n INTEGER NOT NULL);
CREATE TABLE totals (day TEXT NOT NULL, metric TEXT NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(day, metric));

-- Every accepted report increments its counters once. Only the two hashes and UTC day are retained for retry detection.
CREATE VIEW intake(day, id, fingerprint, counts) AS SELECT NULL, NULL, NULL, NULL WHERE 0;
CREATE TRIGGER count_report INSTEAD OF INSERT ON intake
WHEN NOT EXISTS (SELECT 1 FROM receipts WHERE id = NEW.id)
 AND COALESCE((SELECT n FROM volume WHERE day = NEW.day), 0) < 5000
BEGIN
  INSERT INTO receipts(id, day, fingerprint) VALUES (NEW.id, NEW.day, NEW.fingerprint);
  INSERT INTO volume(day, n) VALUES (NEW.day, 1)
    ON CONFLICT(day) DO UPDATE SET n = n + 1;
  INSERT INTO totals(day, metric, n)
    SELECT NEW.day, key, value FROM json_each(NEW.counts) WHERE true
    ON CONFLICT(day, metric) DO UPDATE SET n = totals.n + excluded.n;
END;
