# Multi-stage build: Node only builds the static files; the image that runs is nginx serving them.
# Base images are pinned by tag (readable, and what Dependabot bumps) and by digest (a tag can be re-pushed;
# the digest can't, so a rebuild gets exactly the same base).

# ---- Build stage ----
# Node 22.22.2 or later: jsdom and React Router declare that minimum
FROM node:22.24.0-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400 AS build
WORKDIR /app

# Dependencies first, so this layer is cached until package-lock.json changes.
# .npmrc sets ignore-scripts too; the flag repeats it so no dependency install hook can run in the build.
COPY package.json package-lock.json .npmrc ./
RUN npm ci --ignore-scripts

COPY index.html vite.config.js ./
COPY src/ src/
# No VITE_API_BASE_URL is set here, and .dockerignore keeps every .env* file out of the build context, so the
# bundle calls the API on its own origin (/api/...). nginx below proxies that to the backend: no CORS involved.
RUN npm run build

# ---- Runtime stage ----
# The unprivileged nginx variant runs as uid 101 and listens on 8080, so the container never needs root.
# Mainline (1.31.x), not stable: the stable 1.30.6 image carried critical nginx CVEs fixed in 1.30.7, which
# wasn't published as an unprivileged image yet; 1.31.7 has those fixes.
FROM nginxinc/nginx-unprivileged:1.31.7-alpine@sha256:b5047b9b76845eac124358373c6852377c52e4b05834a47647e955dd91cb8f1e

# Take Alpine's security fixes that are newer than the base image (Trivy: 1 critical and 32 high in its OS
# packages before, 0 after). Root for this one step only, then back to the image's unprivileged user.
# Tradeoff: the digest still pins the base, but the upgraded packages depend on the day of the build.
USER root
RUN apk upgrade --no-cache
USER 101

COPY nginx/default.conf /etc/nginx/conf.d/default.conf
COPY nginx/snippets/ /etc/nginx/snippets/
COPY --from=build /app/dist/ /usr/share/nginx/html/

EXPOSE 8080
