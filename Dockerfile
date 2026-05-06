# syntax=docker/dockerfile:1
#
# LakeView container image (issue #67).
#
# Build stages:
#   1. `build`   -- Clojure tools-deps + Node, produces the uberjar.
#                   Caches Maven and npm deps in a separate layer so
#                   subsequent rebuilds skip the slow first download.
#   2. `runtime` -- minimal Temurin JRE that runs target/lakeview-uber.jar.
#
# The shadow-cljs UI bundle is built inside `build` (npx shadow-cljs
# release app) and ends up in resources/public/js, which the uberjar
# copies onto the classpath via the :build alias in deps.edn.

FROM clojure:temurin-21-tools-deps-bookworm AS build

# Node 20 for shadow-cljs. nodesource setup_20.x is the upstream-blessed
# path on Debian-based images; the Clojure base is bookworm.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl ca-certificates gnupg \
 && curl -fsSL https://deb.nodesource.com/setup_20.x | bash - \
 && apt-get install -y --no-install-recommends nodejs \
 && rm -rf /var/lib/apt/lists/*

WORKDIR /build

# Pre-warm Maven + npm caches with the manifest files only, so a source
# edit does not invalidate the (large) dep download layer.
COPY deps.edn build.clj shadow-cljs.edn package.json ./
RUN clojure -P -X:cljs \
 && clojure -P -T:build \
 && npm install --no-audit --no-fund

# Bring in source + resources (CSS, index.html, migrations, grants).
COPY src ./src
COPY resources ./resources

# Stage 1: ClojureScript release bundle into resources/public/js so the
# uberjar in the next step includes it on the classpath.
RUN npx shadow-cljs release app

# Stage 2: AOT-compile lakeview.main and roll an uberjar.
RUN clojure -T:build uber


FROM eclipse-temurin:21-jre-noble AS runtime

# Run as a non-root user. JRE images do not ship one, so we create it.
RUN groupadd --system --gid 1001 lakeview \
 && useradd --system --uid 1001 --gid lakeview --shell /usr/sbin/nologin lakeview

WORKDIR /app
COPY --from=build /build/target/lakeview-uber.jar /app/lakeview-uber.jar
RUN chown -R lakeview:lakeview /app
USER lakeview

EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/lakeview-uber.jar"]
