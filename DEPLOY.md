# Deploying Tilt on one server

The whole exchange (11 services, Kafka, MySQL, Cassandra and the web app) runs on one Linux server with Docker
Compose. Caddy sits in front, gets an HTTPS certificate by itself, and is the only thing the internet can reach.

```
internet ──443──> caddy ──> the web app (static files)
                    └─────> gateway-service ──> the other services ──> kafka, mysql, cassandra
                            (a private Docker network: nothing behind Caddy has a public port)
```

## What you need

- **A Linux server** with Docker. Ubuntu 24.04 or newer is the easiest.
  - Memory: **8 GB at least, 16 GB to be comfortable**. Java services are capped at 640 MB (order-service 896 MB), Cassandra at 2 GB,
    Kafka at 1 GB and MySQL at 768 MB. With 8 GB, add swap (below).
  - 2 or more CPU cores, 30 GB of disk.
  - Intel or ARM both work: every image used here is built for both.
- **A domain name**, or a free subdomain from a dynamic DNS service, pointing at the server.
- Ports **80 and 443** open to the internet. Caddy needs both to get its certificate.

## For free: Oracle Cloud and DuckDNS

Oracle's Always Free tier includes Ampere A1 (ARM) servers with enough memory for the whole stack. DuckDNS gives a
free `yourname.duckdns.org` name. Caddy gets a real certificate for it like for any other domain.

Know these first:

- **The allowance.** Oracle's documents say 4 cores and 24 GB in total. Reports from mid 2026 say new free accounts
  get 2 cores and 12 GB. Either is enough: the stack uses about 5.6 GB. Check your account's limits page.
- **A card is needed to sign up.** It verifies you; Always Free resources are not charged.
- **The home region can't be changed later**, and popular regions often say "Out of capacity" for A1. Pick a less busy
  region, or try again at another time of day.
- **Idle servers may be stopped.** Oracle may reclaim an Always Free server that looks idle for 7 days (low CPU, and
  for A1 also low memory and network). This stack keeps about half the memory in use, but check your e-mail for
  warnings. Upgrading the account to Pay As You Go removes the idle rule and still costs nothing within the free
  limits. Set a budget alert of 1 if you do.

**A. Make the server.** In the Oracle console: Compute, Instances, Create instance.

- Image: **Ubuntu 24.04** (the aarch64 one). Shape: **VM.Standard.A1.Flex**, as many cores and as much memory as
  your free limit allows.
- Networking: keep "assign a public IPv4 address". Add your SSH public key.
- Boot volume: 100 GB (the free total is 200 GB).

**B. Open ports 80 and 443. Oracle needs this twice:**

1. In the console: the instance's subnet, its security list, **Add ingress rules**: source `0.0.0.0/0`, TCP, ports
   `80,443`; and one more for UDP port `443`.
2. On the server itself, Oracle's Ubuntu image has its own iptables rules that block everything but SSH. Don't use
   `ufw` here. Instead:

```sh
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 80 -j ACCEPT
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 443 -j ACCEPT
sudo iptables -I INPUT 6 -p udp --dport 443 -j ACCEPT
sudo netfilter-persistent save
```

**C. Get the name.** Sign in at duckdns.org, add a subdomain, and type the server's public IP address next to it.

**D. Continue with the steps below**: skip step 3 (the firewall is done), and run
`./deploy.sh init yourname.duckdns.org`.

## Steps

**1. Point the domain at the server.** In your DNS provider, add an `A` record from the name you want (for example
`tilt.example.com`) to the server's public IP address. Wait until `ping tilt.example.com` answers with that address.

**2. Install Docker** on the server (log in with SSH):

```sh
curl -fsSL https://get.docker.com | sh
sudo usermod -aG docker $USER     # then log out and back in, so docker works without sudo
```

**3. Open the firewall** for SSH, HTTP and HTTPS:

```sh
sudo ufw allow 22/tcp && sudo ufw allow 80/tcp && sudo ufw allow 443/tcp && sudo ufw allow 443/udp
sudo ufw enable
```

On a cloud provider, also allow ports 80 and 443 in its own firewall (security group, security list or network
rules). On Oracle Cloud that is the VCN's security list, and Ubuntu images there also have their own iptables rules.

**4. Only with 8 GB of memory: add swap**, so a busy minute slows down instead of stopping a service:

```sh
sudo fallocate -l 4G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

**5. Get the code and make the secrets:**

```sh
git clone https://github.com/Screechin03/stocks-simulator.git tilt && cd tilt
./deploy.sh init tilt.example.com
```

This writes `.env` with random passwords for every database user and the bots. Only you can read it, and git ignores
it. To use the agents, add your key to `.env` on the server (`GEMINI_API_KEY=...`). Never put it anywhere else.

**6. Start it:**

```sh
./deploy.sh up        # the first build takes 5 to 15 minutes
./deploy.sh status    # wait until every service says "healthy"
```

Then open `https://tilt.example.com` (or your duckdns.org name).

## Every day

| Task | Command |
| --- | --- |
| See what is running | `./deploy.sh status` |
| Follow a service's log | `./deploy.sh logs order-service` |
| Update to the latest code | `git pull && ./deploy.sh up` |
| Stop everything (data stays) | `./deploy.sh down` |
| Back up the databases | `docker compose -f compose.prod.yaml exec mysql sh -c 'mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --all-databases' > backup.sql` |
| Wipe everything and start over | `docker compose -f compose.prod.yaml down -v` |

## Try it on your own machine first

```sh
./dev.sh down                 # the dev stack and this one would compete for memory
./deploy.sh init local        # plain HTTP on http://localhost:8800, no domain needed
./deploy.sh up
```

Delete `.env` afterwards, before you run `init` for a real domain.

## How it is put together

| File | What it does |
| --- | --- |
| `Dockerfile` | Builds every Java module once with Maven, then makes one small image per service with only a Java runtime and that service's jar, running as a non-root user. |
| `infra/web.Dockerfile` | Builds the web app into static files and puts them in a Caddy image. |
| `infra/caddy/Caddyfile` | HTTPS, security headers, `/api`, `/auth` and `/ws` to the gateway, everything else to the web app. |
| `compose.prod.yaml` | Every container, its memory limit, its health check and what it waits for. |
| `infra/mysql-prod/users.sh` | Creates one database and one user per service, with passwords from `.env`. Runs on every start, so a changed password takes effect. |
| `deploy.sh` | Makes `.env`, and starts, stops and shows the stack. |

The same jars run on your laptop and on the server. Each `application.yml` says `localhost`, and
`compose.prod.yaml` overrides it with environment variables: Spring maps `spring.datasource.url` to
`SPRING_DATASOURCE_URL`, `ledger.base-url` to `LEDGER_BASEURL`, and so on. Environment variables come before
`application.yml` in Spring's order of property sources.

## What changes in public

- **Agents are capped per day:** 100 runs for everyone together and 10 per user, set in `.env`
  (`AGENT_RUNS_PER_DAY`, `AGENT_RUNS_PER_USER_PER_DAY`). Anyone can create accounts, and every run spends your key.
- **Sign-in limits count each real visitor:** Caddy passes the caller's address on, and the gateway trusts it only
  from a private address.
- **The live stream accepts only your own page:** the gateway checks the Origin header against `PUBLIC_URL`.
- **No database, Kafka or service port is published.**
- **Real index prices may stop:** they come from an unofficial endpoint that sometimes refuses cloud servers. The
  practice markets work regardless.

## When something is wrong

- **No certificate, or the browser can't connect:** the DNS record doesn't point here yet, or port 80 or 443 is
  closed. See `./deploy.sh logs caddy`.
- **A service stays "unhealthy":** `./deploy.sh logs <service>`. "Killed" or exit code 137 means it ran out of
  memory: use a bigger server or add swap.
- **Logging in hangs:** check that `mysql` and `auth-service` are healthy.
