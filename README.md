# Tilt: a practice stock exchange

A small but real stock exchange, built step by step to learn Java, Spring Boot, Maven and microservices from the
ground up. Orders go through a matching engine with price-time priority, money is reserved and settled in a ledger,
and everything travels over Kafka. On top of it sits a web app where you trade with play money on a 3D chart: drag
the price up or down and watch what it does to your shares.

All prices on our own markets are made up by bots. Real indices (NIFTY 50, S&P 500, ...) follow public prices, but
nothing here is investment advice, and no real money is involved.

## What you can do

| Page | What it is |
| --- | --- |
| Trade | A candle chart lying on a table. Tilt it to see volume as depth, drag the amber slider to push the price, buy and sell, borrow and sell short, set stop-loss and target clamps. |
| Options | Every NIFTY 50 call and put as a landscape of blocks, priced with Black-Scholes. Buy and sell, ask "what if" the index moves, see the payoff at expiry, your options as one book (delta, gamma, theta, vega and a stress table of index moves against fear), the volatility smile and the chain with put-call parity checked line by line. |
| Strategies | Try every setting of a trading rule on years of past prices at once, read its risk report (growth per year, Sharpe, Sortino, Calmar, deepest fall, beta) against just holding, then let the best one trade live. |
| Rewind | The order book over time, rebuilt from the stored orders. Drag the bar back to any moment and see what you owned then. |
| Analytics | Five views from beginner to quant. **You**: your wealth against NIFTY 50, drawdown, Sharpe, value at risk, a report card of round trips (win rate, profit factor, expectancy, Kelly), a skills tracker (twelve basics plus skills an AI coach writes for you from how you trade, each with steps to follow; agent-service checks every skill against your real orders and trades, never against what the browser says, and keeps your profile in Cassandra so a skill once done stays done), implementation shortfall per order, and alpha and beta against the index with confidence intervals. **Portfolio**: the efficient frontier of your markets, each holding's share of risk, and a Monte Carlo fan of a trading day ahead. **Market**: return distribution against the bell curve, skewness, kurtosis, Jarque-Bera, autocorrelation, variance ratio, rolling volatility, depth, spread, order book imbalance, microprice, Roll, Amihud, Kyle's lambda, a correlation matrix, and the cost of any order size against the live book. **Lab**: dials for our own markets (uncertainty, trend, liquidity, spread, crowd) and the economy (interest rate, fear), news shocks, economic scenarios that move every market by sector (RBI rate rise, inflation, liquidity crunch, falling rupee, rate cut), and live charts of what they change. **Exchange**: how long an order takes, where it waits, Little's law and the load tests. |
| Agents | Four AI agents on Gemini in two teams, written with Spring AI in `agent-service`. Each team is a generator and a critic: the second agent reviews the first one's work with its own tools and can send it back, and the first must answer. **Strategy researcher and skeptic**: the researcher forms ideas, runs real backtests through tool calls and chooses a rule, seeing only the first 70% of the history. The skeptic checks the choice (neighbouring settings, the two halves of the research period, enough trades) and may object twice; the researcher gets extra tries to answer with evidence. Code, not an agent, judges the final rule on the hidden 30% and says who was right. **Planner and risk officer**: the planner turns an economic event into a timed plan; code checks every value, then the risk officer compares each step with how the share really moved lately and sends disproportionate or unasked-for steps back. Open concerns go to you with the plan: nothing changes until you approve. Code runs the plan, measures every market and puts everything back, and a debrief compares expectation with result. **Research memory**: past research runs are stored as embeddings in Cassandra (Spring AI vector store, SAI index) and the agents can look them up, but only what was knowable before their own hidden period. **Coach**: reads your profile and trading habits and proposes three new skills; code checks every goal against a fixed list it can measure. Needs `GEMINI_API_KEY` in the shell that runs `./dev.sh` (optional `GEMINI_MODEL`, default gemini-3.6-flash, and `GEMINI_EMBEDDING_MODEL`, default gemini-embedding-001); a full free-tier minute is waited out, not failed on. |

Every table and chart with numbers worth keeping has a download button: plain CSV, rupees with two decimals, times in ISO 8601.

## Architecture

```
web (React, three.js) ──> gateway-service :8080 ──> auth-service :8084      users, JWT
                                                ├─> order-service :8081     orders, outbox ──> Kafka ──> engine-service :8082
                                                │        │                                        matching engine (in memory)
                                                │        └─> ledger-service :8083   money and shares, holds, settlement
                                                ├─> market-data :8085       candles, quotes, WebSocket
                                                ├─> history-service :8087   trades in Cassandra, rewind
                                                ├─> strategy-service :8088  backtests, live strategies
                                                └─> options-service :8089   option prices, dealer
                                                └─> agent-service   :8090   Gemini agents (Spring AI), act with your token
simulator :8086   bots that trade all the time, and real index prices
```

- **Kafka** carries commands to the engine and its results back. One partition per market keeps the order of arrival.
- **MySQL** holds orders, the ledger, users, strategies and options, one database per service.
- **Cassandra** holds the trade history.
- The engine keeps the books in memory and rebuilds them after a crash by replaying Kafka from its last snapshot.

## Run it

You need Java 21, Maven, Node 22 or newer, and Docker.

```sh
docker compose up -d          # Kafka, MySQL, Cassandra (and optional Kafka UI, Jaeger, Prometheus)
mvn -q install -DskipTests    # build every module once
(cd web && npm install)
./dev.sh up                   # starts all services and the web app
```

Then open http://localhost:5173 and pick any name and password.

```sh
./dev.sh status               # what is running
./dev.sh restart order-service
./dev.sh down
./dev.sh reset                # wipes all data
```

Logs go to `.run/<service>.log`.

Everything listens on 127.0.0.1 only: the services, the web app and the Docker ports. The bots' password is random,
made by `dev.sh` on first start and kept in `.run/bot-password`, which git ignores. Start the services with `dev.sh`,
or set `BOT_PASSWORD` yourself; without it the simulator can't log in.

## Tests

```sh
mvn verify                    # every Java test; Testcontainers needs Docker
cd web && npx vitest run      # the web app's logic
bench/run.sh engine           # the matching engine alone
bench/run.sh exchange 100,200,400 20   # the whole path, on a separate copy of the exchange
```

## Known limits

- The database passwords in the configuration are for a local machine only. Set real ones anywhere else.
- Short selling has an unlimited lender and no borrowing fee.
- Options come from a dealer with a made-up volatility surface, only on NIFTY 50, cash settled at the first price after expiry.
- Real index prices come from an unofficial public endpoint and may stop working at any time.
- Order IDs are timestamps, so there is one order service. The engine has no hot standby.
