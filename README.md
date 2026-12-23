# Grid Demand Service

A Kotlin backend for hourly electricity demand on the PJM grid. It will load the published CSV files into PostgreSQL and serve them through a REST API.

## Build

You need Java 21. This compiles the code and runs the tests:

```bash
./gradlew build
```

## Data source

PJM hourly load, published on [Kaggle](https://www.kaggle.com/robikscube/hourly-energy-consumption) and mirrored on [GitHub](https://github.com/panambY/Hourly_Energy_Consumption). The files are downloaded, not stored in this repository.

## License

[MIT](LICENSE)
