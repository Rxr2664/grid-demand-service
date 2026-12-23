# Design notes

## Time is the hard part

The source files use US Eastern wall-clock time and label each hour by when it ends. That causes two problems, both handled in `PjmCsv.kt`.

**Hour-ending labels.** A row stamped 13:00 covers 12:00 to 13:00. The service stores the start of the hour in UTC, so it subtracts an hour before converting. The data confirms this reading: the label missing each spring is 03:00, and the hour that starts at 02:00 is the one the clock change skips.

**The repeated hour.** Each autumn one wall-clock hour happens twice. From 2014 to 2017 that label appears twice with different values, and both are real. The parser gives the first to daylight time and the second to standard time. The files do not say which row is which, so this assumes they are in time order. If they are not, two neighbouring hours are swapped, but the daily totals stay the same.

Before 2014, the repeated hour is missing altogether. The quality endpoint reports it as a two-hour gap each year.

## Loading

Each load runs in one transaction:

1. Parse the file and count rejected rows by reason.
2. `COPY` the readings into a temporary table.
3. Upsert into `demand_hourly`, skipping values that did not change.
4. Rebuild the daily rollup for the days the file covers.
5. Record the run in `ingest_run`: who loaded it, and how many rows were added, changed or rejected.

Loading the same file again changes nothing. If any step fails, nothing is kept.

**Why there is a lock.** Two loads for the same region can cover different hours of the same day. Without a lock, each one rebuilds that day's rollup without seeing the other's uncommitted rows, and the last to finish writes a wrong total. A PostgreSQL advisory lock per region makes them take turns, and loads for different regions still run in parallel. The test `parallel loads of different hours all reach the rollup` fails if the lock is removed.

## The daily rollup

On the laptop described in the README, a year of daily totals takes 7.55 to 7.94 ms to compute from hourly rows and 0.67 to 1.49 ms to read from the rollup (median query, range over three runs). The cost is extra work on each load and a second table that has to stay correct, so a test compares the rollup with the hourly rows. Days follow Eastern time, which gives 23 hours in one spring day and 25 in one autumn day.

## The index for peaks

`peaks` returns the highest hours of a region, and the earlier hour comes first when two are equal. The index on `(region, mw DESC, hour_start)` is in exactly that order, so PostgreSQL reads only the rows it returns. Without it, each request read and sorted all of a region's rows, up to 145,366 of them.

With 8 clients, the median request for the top 3 takes 5.96 to 6.98 ms with the index and 72.60 to 78.88 ms without it. The cost is 56 MB of disk and slower loads: loading all the files into an empty database takes 23.4 to 25.1 s instead of 19.5 to 20.9 s (ranges over three runs).

## Access control

Callers send a signed token (JWT, HS256) with a role and, optionally, a list of regions. The service checks the signature, expiry, role and region, in that order. The region check runs before any database lookup, so a caller without access gets the same 403 whether or not the region exists.

HS256 uses one shared secret. With several services, asymmetric keys from an identity provider would be the better choice.

## Known limits

- An upload is held in memory and capped at 16 MB.
- One bad reading of 0 MW (region FE) is rejected. Implausible but positive values are kept, because the service has no rule for them yet.
- When the database is down, `/health` waits out the 5-second connection timeout and then returns a plain 500.
- The schema is created at startup. `CREATE INDEX IF NOT EXISTS` takes a lock even when the index is already there, so a starting service waits for any load in progress. A migration tool such as Flyway would avoid that, and would be needed anyway once the schema changes.
- Metrics are held in memory and reset on restart.
