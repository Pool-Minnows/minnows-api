# minnows-api

Backend for Minnows: stores match results, runs the confirmation flow, and
calculates official ratings with [rating-engine](https://github.com/Pool-Minnows/rating-engine).

## How results become ratings

1. A player submits a result (`POST /results`). It is `PENDING`, unless the opponent already
   reported the same game (mirror-image score, played within 30 minutes): then the two reports
   agree and it is `CONFIRMED` immediately. Clients send every game as a single game.

   **One game at a time:** while a result between two players is unanswered, neither can report
   another (409). The submitter is told they're waiting; the opponent can only report the same
   outcome (which confirms it) or must confirm or dispute it first. Other opponents aren't affected.
2. The opponent confirms (`POST /results/{id}/confirm`) or disputes it (`POST /results/{id}/dispute`).
   Only the opponent can do either. Disputed results never count.
3. A confirmation wakes the rating worker, which replays **every confirmed result in played order**
   through `RatingReplayer` and rewrites `player_ratings` and `rating_changes` in one transaction.

The worker also groups games into **sessions**: games between the same two players, each within
60 minutes of that pair's previous game, form one session (e.g. a night at the bar: 2–1). The
window restarts with every game, and the session ends early as soon as either player records a
game against someone else. Nobody declares a session up front. Ratings are per game, so sessions only shape the record
(sessions won/lost/tied, games won/lost).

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
./gradlew run                 # API on localhost:8080
./gradlew runDev              # or: API with a throwaway embedded Postgres, no setup
./gradlew test                # uses an embedded Postgres, no Docker needed
```

Configuration (environment variables): `PORT`, `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD`, `AUTH_MODE`,
and for password reset emails `MAIL_PROVIDER` (`resend`, `log` or `none`, the default), `RESEND_API_KEY` and
`MAIL_FROM` (e.g. `Minnows <noreply@brgdev.xyz>`). `runDev` uses `log`: reset codes are printed in the server log.

## Authentication

Username and password. The username is the player id: 3–32 lowercase letters, numbers, `-` or `_`
(input is lowercased, so `Sam` and `sam` are the same account). Passwords are 8–128 characters and stored
as Argon2id hashes.

Signing up or logging in returns a token; send it as `Authorization: Bearer <token>`. Tokens are random,
stored only as SHA-256 hashes, and expire after 180 days without use. Logging out revokes that token;
changing the password revokes all the player's other tokens. After 10 wrong passwords in 15 minutes a
username is locked for the rest of that window (in memory, per server).

### Password reset

Players can add an email address, at sign-up or later (changing it needs the password). It's optional, not
unique and not verified: it's only where reset codes go. `POST /auth/reset` emails a 6-digit code that's valid
for 15 minutes and 5 tries; asking again replaces it. The answer is the same whether or not the account exists
or has an email, and the email is sent in the background so timing doesn't tell either. At most 3 requests per
username per hour (in memory). Using the code sets the new password, logs out every device and logs this one in.
Without a mail provider, `/auth/reset` answers 503.

`AUTH_MODE=password` is the default. `AUTH_MODE=dev` (used by `runDev` and the tests) also trusts an
`X-Player-Id` header (and optional `X-Player-Name`), creating the player on first use. **Anyone can claim
to be anyone** with it, so never use it on a reachable server.

## Endpoints

All except `/health`, `/auth/signup`, `/auth/login` and `/auth/reset*` need authentication.

| Method | Path | |
|---|---|---|
| GET | `/health` | Liveness check |
| POST | `/auth/signup` | `{username, password, displayName?, email?}` → 201 `{token, playerId, displayName}`; 409 if taken |
| POST | `/auth/login` | `{username, password}` → `{token, playerId, displayName}`; 401 if wrong, 429 if locked |
| POST | `/auth/reset` | `{username}` → 202; emails a code if the account has an email. 429 if asked too often, 503 if mail isn't set up |
| POST | `/auth/reset/confirm` | `{username, code, newPassword}` → `{token, playerId, displayName}`; 400 if the code is wrong or expired |
| POST | `/auth/logout` | Revokes the token used |
| GET | `/me` | `{playerId, displayName, email}` |
| PUT | `/me/email` | `{email, currentPassword}`; a blank or null email removes it |
| PUT | `/me` | Change the display name: `{displayName}` (at most 40 characters) |
| POST | `/me/password` | `{currentPassword, newPassword}`; logs out other devices |
| POST | `/results` | Submit `{opponentId, myGames, opponentGames, playedAt}` (ISO-8601). A single game is `1`–`0`. 201 if pending, 200 if it matched the opponent's report. 409 while a result between the two is unanswered (one game at a time) |
| GET | `/results/awaiting-me` | Pending results you need to confirm or dispute |
| GET | `/results/submitted` | Pending results you submitted |
| POST | `/results/{id}/confirm` | Opponent confirms |
| POST | `/results/{id}/dispute` | Opponent disputes |
| POST | `/results/confirm` | Confirm several: `{resultIds: [...]}`, all or nothing |
| POST | `/results/dispute` | Dispute several, all or nothing |
| GET | `/players/{id}` | Rating, games played and record |
| GET | `/players/{id}/history` | Rating before/after each confirmed result |
| GET | `/players/{id}/sessions` | Sessions, newest first, from that player's side, with the session's `ratingChange` |
| GET | `/leaderboard?limit=50` | Rated players, highest first |
| GET | `/events` | Live updates (Server-Sent Events); see below |

### Live updates

`GET /events` is a Server-Sent Events stream that says *what changed*, never the data
itself; the app re-fetches with the endpoints above.

- `hello`: the stream is listening. Re-fetch everything, since anything that changed while
  you were disconnected was missed.
- `results`: your pending results changed (someone reported a game against you, or
  confirmed or disputed one of yours).
- `ratings`: ratings were recalculated or someone changed their name. Re-fetch the
  leaderboard and your own standing, history and sessions.

A comment line is sent every 15 seconds so proxies (Cloudflare) keep the connection open.
The stream ends within a minute of its token being revoked. Events are fanned out in
memory, which only works with a single API replica.

## CI

`.github/workflows/ci.yml` runs the tests on every pull request (against the rating-engine
branch of the same name, or `main`). `test` must pass to merge to `main`. A push to `main`
then publishes `ghcr.io/pool-minnows/minnows-api:main`, and talos deploys it within
5 minutes (`minnows/auto-deploy.yaml` in homelab-k8s). Database migrations run when the
new server starts.
