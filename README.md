# Grid Demand Service

A Kotlin backend that loads hourly electricity demand for the PJM grid into PostgreSQL. A REST API to serve it comes next.

The dataset is 1,090,167 hourly readings in 12 PJM load files, from 1998 to 2018.

## Run it

You need Java 21 and Docker. On Windows, run these in Git Bash.

```bash
export DATABASE_PASSWORD=grid
docker compose up -d db
scripts/fetch-data.sh                      # downloads the CSV files into ./data
./gradlew run --args="ingest data"         # loads them
```

## Tests

```bash
./gradlew test
```

## Data source

PJM hourly load, published on [Kaggle](https://www.kaggle.com/robikscube/hourly-energy-consumption) and mirrored on [GitHub](https://github.com/panambY/Hourly_Energy_Consumption). The files are downloaded, not stored in this repository.

## License

[MIT](LICENSE)
