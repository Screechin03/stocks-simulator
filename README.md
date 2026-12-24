# Tilt: a practice stock exchange

A small but real stock exchange, built step by step to learn Java, Spring Boot, Maven and microservices from the
ground up. Orders go through a matching engine with price-time priority, money is reserved and settled in a ledger,
and everything travels over Kafka. On top sits **Tilt**, a web app where you trade with pretend money on a 3D chart:
drag the price up or down and watch what it does to your shares.

Every login gets **its own market**. Your RELIANCE, TCS, INFY and HDFCBANK are copies only you trade in, with their
own order books and bots, so a shock you set off in the Lab moves your market and nobody else's. Real indices
(NIFTY 50, S&P 500, NASDAQ) follow public prices and are the same for everyone.

Nothing here is investment advice, and no real money is involved.

## Contents

- [What you can do](#what-you-can-do)
- [Your own market](#your-own-market)
- [Architecture](#architecture)
- [How an order travels](#how-an-order-travels)
- [Run it](#run-it)
- [Put it online](#put-it-online)
- [Tests](#tests)
- [Security](#security)
- [What each module teaches](#what-each-module-teaches)
- [Known limits](#known-limits)

## What you can do

**Trade.** A candle chart lying on a table. Tilt it to see volume as depth, drag the amber slider to push the price,
buy and sell, borrow and sell short, and set stop-loss and target clamps.

**Options.** Every NIFTY 50 call and put as a landscape of blocks, priced with Black-Scholes. Ask "what if" the index
moves, see the payoff at expiry, read your book's Greeks (delta, gamma, theta, vega), a stress table, the volatility
smile and the chain with put-call parity checked line by line.

**Strategies.** Try every setting of a trading rule on years of real past prices at once, read its risk report
(growth per year, Sharpe, Sortino, Calmar, deepest fall, beta) against just holding, then let the best one trade live.

**Rewind.** The order book over time, rebuilt from the stored orders. Drag back to any moment and see what you owned.

**Analytics**, in five views from beginner to quant:

| View | What it shows |
| --- | --- |
| You | Your wealth against NIFTY 50, drawdown, Sharpe, value at risk, a report card of round trips (win rate, profit factor, expectancy, Kelly), implementation shortfall, alpha and beta with confidence intervals, and a skills tracker. |
| Portfolio | The efficient frontier of your markets, each holding's share of risk, and a Monte Carlo fan of the day ahead. |
| Market | Returns against the bell curve, skewness, kurtosis, Jarque-Bera, autocorrelation, variance ratio, rolling volatility, spread, order book imbalance, microprice, Roll, Amihud, Kyle's lambda, correlations and the cost of any order size against the live book. |
| Lab | Dials for your own markets (uncertainty, trend, liquidity, spread, crowd) and your economy (interest rate, fear), news shocks, and scenarios that move every market by sector: an RBI rate rise, inflation, a liquidity crunch, a falling rupee, a rate cut. |
| Exchange | How long an order takes, where it waits, Little's law and the load tests. |

**Agents.** Gemini agents written with Spring AI. They use the exchange through the same API as you, with your login,
every step they take is shown, and code checks what they claim.

- *Researcher and skeptic.* The researcher runs real backtests through tool calls and picks a trading rule, seeing
  only the first 70% of the history. The skeptic checks the pick (neighbouring settings, both halves, enough trades)
  and can send it back twice. Then code, not an agent, judges the rule on the hidden 30%.
- *Planner and risk officer.* The planner turns an economic event you describe into a timed plan for your markets.
  The risk officer compares each step with how the share really moved lately. Nothing changes until you approve; code
  runs the plan, measures every market, puts everything back, and a debrief compares expectation with result.
- *Research memory.* Past research runs are stored as embeddings in Cassandra, and agents may only look up what was
  knowable before their own hidden period.
- *Coach.* Reads how you trade and proposes new skills. Code checks every skill against your real orders and trades.

Agents need `GEMINI_API_KEY` in the shell that runs `./dev.sh`. Optional: `GEMINI_MODEL` (default `gemini-3.6-flash`)
and `GEMINI_EMBEDDING_MODEL` (default `gemini-embedding-001`). Without a key the rest of the exchange works as usual.

Every table and chart with numbers worth keeping has a download button: plain CSV, rupees with two decimals, times in
ISO 8601.

## Your own market

A copy's symbol is the share's plus a tag made from your username: alice trades `TCS~K3F9A2X`. The tag is seven
characters of a SHA-256 of the name, so any service can check who owns a market from the login in the token alone,
without a table of copies or a call to another service. The browser never shows the tag: `web/src/personal.ts`
renames `TCS` to your copy on the way out and back on the way in.

| Where | What it does with copies |
| --- | --- |
| `contracts/Personal.java` | Makes tags and answers "may this trader trade this symbol?" |
| order-service | Accepts orders in your copies only (and from the bots). Someone else's copy answers like a market that doesn't exist. Lists your copies instead of the shared shares. |
| simulator | Opens your copies when the web app starts, runs bots in them while you are around, and takes the bots' quotes out after 30 minutes without a sign of you. Dials and shocks change only your own copies. |
| market-data | Sends each browser the shared markets plus its own copies, not every trader's. |
| options-service | Keeps an economy (rate and fear) per trader. |
| strategy-service, agent-service | Backtest your copy on the real company's past; agents plan on your markets. |

The engine, the ledger and the candles know nothing about any of this: to them `TCS~K3F9A2X` is just another symbol.
That is multi-tenancy by namespacing, kept at the edges.

## Architecture

```
web (React, three.js)
  └─> gateway-service :8080   JWT check, rate limits, one address for the browser
        ├─> auth-service      :8084   users, signs JWTs (RSA), publishes its public key
        ├─> order-service     :8081   orders, triggers, instruments; outbox to Kafka
        ├─> market-data       :8085   candles, quotes, WebSocket stream
        ├─> history-service   :8087   trades in Cassandra, rewind
        ├─> strategy-service  :8088   backtests, live strategies
        ├─> options-service   :8089   option prices, a dealer
        ├─> agent-service     :8090   Gemini agents (Spring AI), act with your token
        └─> simulator         :8086   bots, your own markets, real index prices

order-service ──> Kafka ──> engine-service :8082   matching engine, in memory
                    └────> ledger-service  :8083   money and shares, holds, settlement
```

- **Kafka** carries commands to the engine and its results back. One partition per market keeps the order of arrival.
- **MySQL** holds orders, the ledger, users, strategies and options, one database per service.
- **Cassandra** holds the trade history and the agents' research memory.
- The engine keeps the books in memory and rebuilds them after a crash by replaying Kafka from its last snapshot.

## How an order travels

1. The browser sends `POST /api/orders` to the gateway with its JWT. The gateway checks the token and the rate limit.
2. order-service checks the symbol, the price band and the tick size, and asks the ledger to **hold** the money (or
   the shares). Only then does it save the order and an outbox row in one MySQL transaction.
3. A relay publishes the outbox row to Kafka. If the service dies in between, the row is still there after restart:
   the order is sent at least once, and the engine ignores a repeat.
4. engine-service matches it against the book (best price first, then first come) and publishes the trades.
5. The ledger settles each trade from the holds; market-data turns trades into candles and pushes them over the
   WebSocket; history-service stores them in Cassandra.

## Run it

You need Java 21, Maven, Node 22 or newer, and Docker.

```sh
docker compose up -d          # Kafka, MySQL, Cassandra (and optional Kafka UI, Jaeger, Prometheus)
mvn -q install -DskipTests    # build every module once
(cd web && npm install)
./dev.sh up                   # starts every service and the web app
```

Then open http://localhost:5173, choose **New here**, and pick any name and password.

```sh
./dev.sh status               # what is running
./dev.sh restart order-service
./dev.sh logs order-service   # also in .run/<service>.log
./dev.sh down
./dev.sh reset                # wipes all data
```

## Put it online

One Linux server with Docker runs everything behind Caddy, which gets the HTTPS certificate by itself:

```sh
./deploy.sh init tilt.example.com   # writes .env with random passwords
./deploy.sh up
```

[DEPLOY.md](DEPLOY.md) has the whole walk-through: server size, DNS, firewall, updates and backups.

## Tests

```sh
mvn verify                    # every Java test; Testcontainers needs Docker
cd web && npx vitest run      # the web app's logic
bench/run.sh engine           # the matching engine alone
bench/run.sh exchange 100,200,400 20   # the whole path, on a separate copy of the exchange
```

## Security

- Everything listens on 127.0.0.1 only: the services, the web app and the Docker ports.
- Every service checks the JWT again itself; the gateway is not trusted to have done it.
- The bots' password is random, made by `dev.sh` on first start and kept in `.run/bot-password`, which git ignores.
  Names starting with `bot-` can't be registered.
- Rate limits match the decoded path, so `%72esearch` counts as `research`.
- Online, agent runs have a daily budget for everyone together and for each user (see DEPLOY.md).
- Sign-in is limited per address, so guessing passwords is slow.
- Nobody can steer a real index, and nobody can steer someone else's market.
- The Gemini key lives only in the server's environment, never in the browser or in git.

## What each module teaches

| Module | Concepts |
| --- | --- |
| `engine` | Price-time priority, order books as sorted maps, plain Java with no framework. |
| `contracts` | Message formats shared between services, and what belongs in a shared library (very little). |
| `replay`, `engine-service` | Kafka consumers, partitions, snapshots and replay for crash recovery. |
| `order-service` | REST with validation, the transactional outbox, idempotency, price bands. |
| `ledger-service` | Double-entry bookkeeping, holds, settlement, row locks taken in a fixed order so two transfers can't deadlock. |
| `auth-service`, `gateway-service` | JWT with RSA keys and JWKS, Spring Security resource servers, rate limiting. |
| `market-data` | Aggregating a stream into candles, WebSocket fan-out, slow clients. |
| `history-service` | Cassandra data modelling around the query. |
| `strategy-service` | Backtesting without lookahead, risk ratios, running a strategy live. |
| `options-service` | Black-Scholes, Greeks, a volatility surface, cash settlement. |
| `agent-service` | Spring AI tool calling, generator and critic agents, a vector store, judging an LLM with code. |
| `simulator` | Market making, a fair price with dials, multi-tenancy by namespacing. |
| `bench` | Load tests, latency percentiles, Little's law. |

## Known limits

- The database passwords in the configuration are for a local machine only. Set real ones anywhere else.
- Short selling has an unlimited lender and no borrowing fee.
- Options come from a dealer with a made-up volatility surface, only on NIFTY 50, cash settled at the first price after expiry.
- Real index prices come from an unofficial public endpoint and may stop working at any time.
- Order IDs are timestamps, so there is one order service. The engine has no hot standby.
- Your market's dials, its fair price and your economy are kept in memory: a simulator or options restart puts them back to normal. Your orders, shares and money are stored and stay.
