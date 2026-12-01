-- Real phones (OwnTracks) post over HTTPS, so positions can now have source 'http'.
ALTER TABLE positions DROP CONSTRAINT IF EXISTS positions_source_check;
ALTER TABLE positions ADD CONSTRAINT positions_source_check CHECK (source IN ('mqtt', 'batch', 'sms', 'http'));
