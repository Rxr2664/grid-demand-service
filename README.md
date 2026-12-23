# Grid Demand Service

A Kotlin backend that loads hourly electricity demand for the PJM grid into PostgreSQL and serves it through a REST API with role-based and region-based access.

The dataset is 1,090,167 hourly readings in 12 PJM load files, from 1998 to 2018.

## Run it

You need Java 21 and Docker. On Windows, run these in Git Bash.

```bash
export JWT_SECRET=$(openssl rand -hex 32)
export DATABASE_PASSWORD=grid
docker compose up -d db
scripts/fetch-data.sh                      # downloads the CSV files into ./data
./gradlew run --args="ingest data"         # loads them
./gradlew run --args="serve"               # http://localhost:8080
```

In a second terminal, with the same `JWT_SECRET`:

```bash
TOKEN=$(./gradlew -q run --args="token VIEWER")
curl -H "Authorization: Bearer $TOKEN" "localhost:8080/v1/demand/PJME/peaks?top=3"
```

```json
{"region":"PJME","peaks":[{"hourStart":"2006-08-02T20:00:00Z","mw":62009.0},{"hourStart":"2006-08-02T19:00:00Z","mw":61909.0},{"hourStart":"2006-08-03T20:00:00Z","mw":61796.0}]}
```

To run the service in Docker too, use `docker compose up -d --build` instead of `serve`.

## API

| Endpoint | Role | Returns |
|---|---|---|
| `GET /health` | none | Whether the service can reach its database |
| `GET /metrics` | operator | Request counts and latency histograms, Prometheus format |
| `GET /v1/regions` | viewer | Regions the token can see |
| `GET /v1/demand/{region}?from&to&limit` | viewer | Hourly readings, paged through `next` |
| `GET /v1/demand/{region}/daily?from&to` | viewer | Daily minimum, average and peak |
| `GET /v1/demand/{region}/peaks?top` | viewer | Highest hours on record |
| `GET /v1/demand/{region}/quality` | viewer | Missing hours, listed as gaps |
| `POST /v1/ingest/{region}` | operator | Loads a CSV file and reports what changed |

A token can also be limited to some regions: `token VIEWER AEP,DOM`.

## Tests

With `JWT_SECRET` and `DATABASE_PASSWORD` set as above:

```bash
docker compose exec db createdb -U grid grid_test
TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/grid_test ./gradlew test
```

There are 16 unit tests and 15 integration tests. The integration tests run the real HTTP server against a real PostgreSQL database, and are skipped when `TEST_DATABASE_URL` is not set.

## Measurements

Taken on a laptop (Intel Core i7-1280P, 31.6 GB RAM, Windows 11, running on battery) with the load generator, the service and PostgreSQL 16 in Docker sharing the machine. Each figure is the range over three runs. Reproduce them with `ingest data` and `bench`. The full output is in [docs/bench-results.txt](docs/bench-results.txt).

| What | Result |
|---|---|
| First load of 1,090,167 rows | 23.4 to 25.1 s |
| One week of hourly data over HTTP, 8 clients | p50 10.52 to 11.15 ms, p95 18.12 to 21.63 ms |
| One year of daily data over HTTP, 8 clients | p50 9.24 to 9.86 ms, p95 13.44 to 18.66 ms |
| Top 3 peaks of a region over HTTP, 8 clients | p50 5.96 to 6.98 ms, p95 7.55 to 14.56 ms |
| The same without the [index](docs/DESIGN.md#the-index-for-peaks) | p50 72.60 to 78.88 ms, p95 121.57 to 139.21 ms |
| One year of daily totals, query only, from the rollup | p50 0.67 to 1.49 ms |
| The same totals computed from hourly rows | p50 7.55 to 7.94 ms |

[docs/DESIGN.md](docs/DESIGN.md) explains the main decisions.

## Deploy to Google Cloud Run

Copy `env.example.yaml` to `env.yaml` and fill it in. It is ignored by Git. Then:

```bash
gcloud run deploy grid-demand-service --source . --region us-east4 --allow-unauthenticated --env-vars-file env.yaml --memory 1Gi --max-instances 1
```

`--allow-unauthenticated` lets requests reach the service, which then checks its own tokens.

## Data source

PJM hourly load, published on [Kaggle](https://www.kaggle.com/robikscube/hourly-energy-consumption) and mirrored on [GitHub](https://github.com/panambY/Hourly_Energy_Consumption). The files are downloaded, not stored in this repository.

## License

[MIT](LICENSE)
