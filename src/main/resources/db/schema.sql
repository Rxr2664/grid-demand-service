CREATE TABLE IF NOT EXISTS region (
    code text PRIMARY KEY CHECK (code ~ '^[A-Z][A-Z0-9_]{1,15}$')
);

-- One row per region per hour. hour_start is the beginning of the hour, in UTC.
CREATE TABLE IF NOT EXISTS demand_hourly (
    region     text             NOT NULL REFERENCES region (code),
    hour_start timestamptz      NOT NULL,
    mw         double precision NOT NULL CHECK (mw > 0),
    PRIMARY KEY (region, hour_start)
);

-- Same order as the peaks query, so the highest hours are the first entries for each region.
CREATE INDEX IF NOT EXISTS demand_hourly_peaks_idx ON demand_hourly (region, mw DESC, hour_start);

-- Rollup by local (US Eastern) calendar day, rebuilt by ingestion for the days it touches.
CREATE TABLE IF NOT EXISTS demand_daily (
    region  text             NOT NULL REFERENCES region (code),
    day     date             NOT NULL,
    hours   smallint         NOT NULL,
    min_mw  double precision NOT NULL,
    avg_mw  double precision NOT NULL,
    peak_mw double precision NOT NULL,
    PRIMARY KEY (region, day)
);

CREATE TABLE IF NOT EXISTS ingest_run (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    region      text        NOT NULL,
    actor       text        NOT NULL,
    finished_at timestamptz NOT NULL DEFAULT now(),
    rows_read   integer     NOT NULL,
    inserted    integer     NOT NULL,
    updated     integer     NOT NULL,
    unchanged   integer     NOT NULL,
    rejected    integer     NOT NULL
);
