# minnows-api

Backend for Minnows: stores match results, runs the confirmation flow, and
calculates official ratings with [rating-engine](https://github.com/Pool-Minnows/rating-engine).

## How results become ratings

1. A player submits a result (`POST /results`). It is `PENDING`.
2. The opponent confirms (`POST /results/{id}/confirm`) or disputes it (`POST /results/{id}/dispute`).
   Only the opponent can do either. Disputed results never count.
3. A confirmation wakes the rating worker, which replays **every confirmed result in played order**
   through `RatingReplayer` and rewrites `player_ratings` and `rating_changes` in one transaction.

`match_results` is the source of truth. The rating tables are derived and can be rebuilt at any time,
so late confirmations, corrections, and changes to the rating formula are all handled by a replay.

## Running locally

Needs JDK 21 and a checkout of `rating-engine` next to this repo (it is pulled in as a Gradle composite build):

```
Minnows/
├── rating-engine/
└── minnows-api/
```

```
docker compose up -d          # Postgres on localhost:5432
AUTH_MODE=dev ./gradlew run   # API on localhost:8080
./gradlew runDev              # or: API with a throwaway embedded Postgres, no setup
./gradlew test                # uses an embedded Postgres, no Docker needed
```

Configuration (environment variables): `PORT`, `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD`, `AUTH_MODE`.

## Authentication

Real login is not built yet. `AUTH_MODE=dev` trusts an `X-Player-Id` header (and optional `X-Player-Name`),
creating the player on first use. **Anyone can claim to be anyone**, so this mode is for development only;
the server refuses to start without it until real auth exists.

## Endpoints

All except `/health` need authentication.

| Method | Path | |
|---|---|---|
| GET | `/health` | Liveness check |
| POST | `/results` | Submit `{opponentId, myGames, opponentGames, playedAt}` (ISO-8601). A single casual game is `1`–`0`. |
| GET | `/results/awaiting-me` | Pending results you need to confirm or dispute |
| GET | `/results/submitted` | Pending results you submitted |
| POST | `/results/{id}/confirm` | Opponent confirms |
| POST | `/results/{id}/dispute` | Opponent disputes |
| GET | `/players/{id}` | Rating, games played and record |
| GET | `/players/{id}/history` | Rating before/after each confirmed result |
| GET | `/leaderboard?limit=50` | Rated players, highest first |
