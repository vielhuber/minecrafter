# ⛏️ minecrafter ⛏️

## motivation

minecraft java bot that logs into a server with a microsoft account, stays connected, reads the auction house and trades automatically. it runs as a background process and ships with a local dashboard.

## requirements

- java 25
- maven

## installation

```
cp config.example.yaml config.yaml
nano config.yaml
./minecrafter.sh start
```

on the first start the script builds the bot and prints a microsoft device link. open it, log in and confirm. the tokens are stored in `auth.json` and refreshed automatically.

## commands

```
./minecrafter.sh start
./minecrafter.sh status
./minecrafter.sh stop
tail -f logs/bot.log
```

## dashboard

the dashboard is served on `http://127.0.0.1:8095`. reach it from your machine with an ssh tunnel:

```
ssh -L 8095:127.0.0.1:8095 user@server
```

## configuration

all settings live in `config.yaml` (see `config.example.yaml`) and can be edited in the dashboard. changes to trader and notify settings apply immediately, changes to server, auth, dashboard and market need a restart. `config.yaml`, `auth.json`, `run/` and `logs/` are ignored by git.

## automation

the bot scans auctions and buy orders, buys cheap stacks, lists them just below the next offer, collects expired auctions, relists them and sells bag goods to the best buy order when space runs low or a stack lies longer than `trader.order_fallback_hours`. a single purchase is capped at `trader.max_trade_share` of the balance plus the cost of open listings.

## versions

built on mcprotocollib `26.3-4` (minecraft java 1.21.4 - 26.3). when a new minecraft version arrives, bump the version in `pom.xml`.
