# The web app: built once into plain files, then served by Caddy, which also puts HTTPS in front of everything.
# Context is the repository root (it needs web/ and infra/caddy/).

FROM node:22-alpine AS build
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM caddy:2-alpine
COPY infra/caddy/Caddyfile /etc/caddy/Caddyfile
COPY --from=build /web/dist /srv
